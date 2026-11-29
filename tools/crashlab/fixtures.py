"""Turns a crashlab run into small, privacy-safe test fixtures under app/shared/testResources/crash/<name>/:
console.log's last lines, each minidump's comment and metadata (never its memory), Steam's gameprocess_log lines and, on
Windows, the Application events. Player names, Steam ids, account ids, host names and SIDs are replaced.

python3 tools/crashlab/fixtures.py <build/crashlab/run-id> <fixture name>
"""
import getpass
import json
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent.parent
DEST = REPO / "app/shared/testResources/crash"

SCRUB = [
    (re.compile(r"7656119\d{10}"), "76561190000000000"),
    (re.compile(r"/home/[^/\s\"']+"), "/home/user"),
    (re.compile(r"(?i)([A-Z]:\\{1,2}Users\\{1,2})[^\\\s\"']+"), r"\1user"),
    (re.compile(r"\[U:1:\d+\]"), "[U:1:0]"),
    (re.compile(r"(?i)(userdata[\\/]|cache_)\d{5,}"), r"\g<1>0"),
    (re.compile(r"(?i)S-1-5-21-[\d-]+"), "S-1-5-21-0"),
    (re.compile(r"<Computer>[^<]*</Computer>"), "<Computer>host</Computer>"),
    (re.compile(r"(?m)^(\s*(?:name|hostname|cl_clanid|steamid|persona\w*|password|sv_password)\s{2,})\S.*$"), r"\1(scrubbed)"),
    (re.compile(r"(?i)(account(?:\s*id)?[\s:=]+)\d{5,}"), r"\g<1>0"),
    (re.compile(r"(?i)(Disconnect(?:ed)?\b.*?(?:client|player)?\s*')[^']*'"), r"\1(player)'"),
    (re.compile(r"(?i)(persona(?:\s*name)?[\s:=\"']+)[^\r\n\"']+"), r"\1(player)"),
]


def scrub(text, extra=()):
    for pattern, repl in SCRUB:
        text = pattern.sub(repl, text)
    for word in extra:
        text = re.sub(re.escape(word), "(scrubbed)", text, flags=re.I)
    return text


def identities(texts):
    """The player's own names, from the dump's convar table and Steam's sign-in line, so they can be scrubbed anywhere."""
    found = set()
    for text in texts:
        found |= {m.strip() for m in re.findall(r"(?m)^\s*(?:name|hostname)\s{2,}(\S.*?)\s{2,}", text)}
    return sorted(w for w in found if w and w not in ("unnamed",))


def trimmed(comment):
    """The comment's header up to its convar table, then the newest 120 lines of its console history."""
    lines = comment.split("\n")
    head = next((i for i, line in enumerate(lines) if line.startswith("ConVars (non-default)")), 60)
    hist = next((i for i, line in enumerate(lines) if line.startswith("Console History")), None)
    kept = lines[:head] + (["(convars omitted)", ""] + lines[hist:hist + 122] if hist is not None else [])
    return "\n".join(kept) + "\n"


def main():
    run, name = Path(sys.argv[1]), sys.argv[2]
    out = DEST / name
    out.mkdir(parents=True, exist_ok=True)
    info = json.loads((run / "summary.json").read_text())
    art = run / "artifacts"
    extra = sys.argv[3:] + [getpass.getuser()] + identities(json.loads(p.read_text()).get("comment") or "" for p in art.glob("*dmp.json"))
    console = next((p for p in art.glob("*console.log")), None)
    if console:
        lines = console.read_text(encoding="utf-8-sig", errors="replace").splitlines()
        (out / "console.log.tail").write_text(scrub("\n".join(lines[-150:]) + "\n", extra))
    for i, meta in enumerate(sorted(art.glob("*.mdmp.json")) + sorted(art.glob("*.dmp.json"))):
        d = json.loads(meta.read_text())
        comment = d.pop("comment", None) or d.pop("comment_w", None)
        if comment:
            (out / f"dump{i}.comment.txt").write_text(scrub(trimmed(comment), extra))
        keep = {k: d.get(k) for k in ("file", "bytes", "streams", "exception", "modules", "thread_names")}
        keep["misc"] = {k: v for k, v in (d.get("misc") or {}).items() if k != "pid"}
        keep["paths_in_memory"] = [p for p in d.get("paths_in_memory", []) if not re.search(r"(?i)users[\\/]", p)]
        (out / f"dump{i}.json").write_text(scrub(json.dumps(keep, indent=1), extra) + "\n")
    for gp in [*art.glob("steam-logs/gameprocess_log.txt"), *art.glob("*gameprocess_log.txt")]:
        tail = gp.read_text(errors="replace").splitlines()[-40:]
        (out / "gameprocess_log.txt").write_text(scrub("\n".join(tail) + "\n", extra))
    events = art / "events.xml"
    if events.exists():
        text = events.read_text(encoding="utf-8-sig", errors="replace")
        kept = re.findall(r"<Event .*?</Event>", text, re.S)
        kept = [e for e in kept if re.search(r"<EventID[^>]*>(1000|1001|1002|1005|1026)</EventID>", e) or "deadlock" in e.lower()]
        (out / "events.xml").write_text(scrub("<Events>\n" + "\n".join(kept) + "\n</Events>\n", extra))
    summary = {k: info.get(k) for k in ("scenario", "note", "kind", "mod", "planted", "launch")}
    summary["signals"] = {k: v for k, v in info["summary"].items() if k not in ("console_last_lines",)}
    summary["dumps"] = [{k: v for k, v in d.items() if k not in ("comment", "comment_w", "misc", "path")} for d in info.get("dumps", [])]
    (out / "run.json").write_text(scrub(json.dumps(summary, indent=1), extra) + "\n")
    print(out)
    for p in sorted(out.iterdir()):
        print(f"  {p.name} {p.stat().st_size}")


if __name__ == "__main__":
    main()
