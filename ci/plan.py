"""Select test suites from a Git diff. Run from the repository root."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys


APP_MODULES = ("shared", "desktopApp", "desktopTools")
SHARED_SOURCE = "app/shared/src/gg/hideouthq/"


def suites_for(path):
    if path in ("README.md", "AGENTS.md", "tools/link/ingame/README.md") or path.startswith("docs/readme/"):
        return ()
    if path.startswith(("release-notes/", "tools/release/")):
        return ("release",)
    if path.startswith("tools/link/ingame/dist/"):
        return ("link", "ingame")
    if path.startswith("tools/link/"):
        return ("link",)
    if path.startswith("ingame/fixtures/"):
        return ("ingame", "shared")
    if path.startswith("ingame/"):
        return ("ingame",)
    if path.startswith(("core/test/", "core/test@jvm/")):
        return ("core",)
    if path.startswith(("app/shared/test/", "app/shared/test@jvm/")):
        return ("shared",)
    if path.startswith(SHARED_SOURCE) and path.endswith(".kt"):
        source = path[len(SHARED_SOURCE):]
        # The Go helper reads InGameWire.kt, and the Panorama tests share its wire fixtures.
        if source.startswith("feature/ingame/"):
            return ("--all",)
        if source.startswith(("feature/", "core/crash/", "core/designsystem/", "core/ui/")):
            return APP_MODULES
    if path.startswith("app/shared/composeResources/values/") and path.endswith(".xml"):
        return APP_MODULES
    if path.startswith("app/desktopApp/src/test/"):
        return ("desktopApp",)
    if path.startswith(("app/desktopTools/src/", "app/desktopTools/test/", "app/desktopTools/resources/")):
        return ("desktopTools",)
    if path.startswith("app/desktopApp/src/main/"):
        # desktopTools consumes desktopApp. PatientClipboardTest in shared scans desktop source.
        if path == "app/desktopApp/src/main/kotlin/gg/hideouthq/customgames/GamesFolder.kt":
            return (*APP_MODULES, "link")
        return APP_MODULES
    return ("--all",)


def output(*args):
    return subprocess.check_output(args)


def select(base):
    commit = output("git", "rev-parse", "--verify", "--end-of-options", base + "^{commit}").decode().strip()
    diff = ("git", "diff", "--name-only", "-z", "--no-renames")
    # Keep index and worktree changes separate, even when one undoes the other.
    paths = (output(*diff, commit, "HEAD", "--") + output(*diff, "--cached", "HEAD", "--")
             + output(*diff, "--") + output("git", "ls-files", "--others", "--exclude-standard", "-z"))
    suites = {suite for path in paths.split(b"\0") if path for suite in suites_for(os.fsdecode(path))}
    return ["--all"] if "--all" in suites else sorted(suites) or ["none"]


def push_base():
    if os.environ["GITHUB_EVENT_NAME"] != "push":
        return None
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())
    if event["created"] or event["forced"] or event["deleted"]:
        return None
    before = event["before"]
    # A canceled or failed run may have left changes that this push doesn't touch.
    result = output("gh", "run", "list", "--workflow", "ci.yml", "--branch", os.environ["GITHUB_REF_NAME"],
                    "--event", "push", "--commit", before, "--limit", "1",
                    "--json", "conclusion", "--jq", ".[0].conclusion").strip()
    if result != b"success":
        return None
    subprocess.run(["git", "fetch", "--no-tags", "--depth=1", "origin", before], check=True)
    return before


def caches_for(suites):
    caches = []
    if set(suites) - {"none", "release", "link", "ingame"}:
        caches.append("kotlin")
    if set(suites).intersection(("--all", "link", "ingame")):
        caches.append("go")
    return " ".join(caches) or "none"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", nargs="?", default="HEAD")
    parser.add_argument("--ci", action="store_true", help="use the last push as base only if its tests passed")
    args = parser.parse_args()
    try:
        base = push_base() if args.ci else args.base
        if base is None:
            print("No verified push base. Running all tests.", file=sys.stderr)
        suites = select(base) if base else ["--all"]
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as error:
        print(f"Cannot plan the diff ({error}). Running all tests.", file=sys.stderr)
        suites = ["--all"]
    print(" ".join(suites))
    if args.ci:
        with open(os.environ["GITHUB_OUTPUT"], "a") as out:
            print("suites=" + " ".join(suites), "cache=" + caches_for(suites), sep="\n", file=out)


if __name__ == "__main__":
    main()
