#!/bin/sh
# Usage: ci/test.sh [--all | --changed [base] | suite ...]
set -eu
repo=$(cd "$(dirname "$0")/.." && pwd)
cd "$repo"
usage() {
    echo 'Usage: ci/test.sh [--changed [base] | --all | suite ...]' >&2
    exit 2
}

[ "$#" -gt 0 ] || set -- --changed
if [ "$1" = --changed ]; then
    shift
    [ "$#" -le 1 ] || usage
    case "${1:-}" in -*) usage ;; esac
    suites=$(python3 -B ci/plan.py "$@")
    # plan.py prints a space-separated list of suite names.
    # shellcheck disable=SC2086
    set -- $suites
fi
echo "Test suites: $*"
case "$*" in
    none) exit 0 ;;
    --all) set -- kotlin link release ingame planner ;;
esac
modules=
seen=
for suite do
    case " $seen " in *" $suite "*) echo "Duplicate suite: $suite" >&2; exit 2 ;; esac
    case "$suite" in
        core|shared|desktopApp|desktopTools) modules="$modules -m $suite" ;;
        kotlin|link|release|ingame|planner) ;;
        *) usage ;;
    esac
    seen="$seen $suite"
done
if [ -n "$modules" ]; then
    case " $seen " in *" kotlin "*) echo "Choose kotlin or individual modules" >&2; exit 2 ;; esac
    set -- "$@" kotlin
fi
logs=$(mktemp -d)
trap 'rm -rf "$logs"' EXIT

report() {
    if [ "$2" = passed ]; then
        echo "::group::$1"
        cat "$logs/$1.log"
        echo "::endgroup::"
    else
        cat "$logs/$1.log"
    fi
    cat "$logs/$1.result"
}

part() {
    name=$1
    shift
    echo "$name: started"
    began=$(date +%s)
    if "$@" > "$logs/$name.log" 2>&1; then
        echo "$name: passed in $(( $(date +%s) - began )) s" > "$logs/$name.result"
        (flock 9; report "$name" passed) 9> "$logs/print.lock"
    else
        echo "$name: FAILED after $(( $(date +%s) - began )) s" > "$logs/$name.result"
        (flock 9; report "$name" failed) 9> "$logs/print.lock"
        return 1
    fi
}

python_tests() {
    podman run --rm --network=none --userns=keep-id --user "$(id -u):$(id -g)" -v "$repo:$repo" -w "$repo" \
        docker.io/library/python@sha256:ac25e5afbfdb4a94ff99cc24b0345719210133144481480bcba6085efa36a341 \
        python3 -B -m unittest discover -s "$1" -p 'test_*.py'
}

ingame_tests() {
    packaging/linux/container.sh sh -c 'cd ingame && go test -count=1 ./compile' &&
    podman run --rm --network=none --userns=keep-id --user "$(id -u):$(id -g)" -v "$repo:$repo" -w "$repo/ingame" \
        docker.io/library/node@sha256:116b800c3754b440ee0aa3ed2f20f5bf3d99a554bfd9adeea09ea8017f6e85f5 \
        node --test 'test/*.test.ts'
}

# Prepare the shared image before Kotlin and Go can try to build it concurrently.
case " $* " in
    *" kotlin "*|*" link "*|*" ingame "*) packaging/linux/container.sh true ;;
esac
pids=
for suite do
    # Module flags above consist only of the supported module names.
    # shellcheck disable=SC2086
    case "$suite" in
        kotlin) part kotlin packaging/linux/build.sh test $modules & ;;
        link) part link packaging/linux/container.sh tools/link/test.sh & ;;
        release) part release python_tests tools/release & ;;
        ingame) part ingame ingame_tests & ;;
        planner) part planner python3 -B -m unittest discover -s ci & ;;
        *) continue ;;
    esac
    pids="$pids $suite:$!"
done

failed=no
for entry in $pids; do
    name=${entry%%:*}
    if ! wait "${entry#*:}" || [ ! -s "$logs/$name.result" ]; then
        failed=yes
        [ -s "$logs/$name.result" ] || echo "$name: FAILED, it ended without a result"
    fi
done
echo "Summary:"
cat "$logs"/*.result
[ $failed = no ]
