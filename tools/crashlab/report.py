"""One compact block per crashlab run, or a table across runs.

python3 tools/crashlab/report.py [build/crashlab/<run-id> ...]      (default: every run)
python3 tools/crashlab/report.py --table
"""
import json
import re
import sys
from pathlib import Path

OUT = Path(__file__).resolve().parent.parent.parent / "build/crashlab"
TRACK = re.compile(r"no longer tracking PID (\d+), exit code (-?\d+)")


def signals(run):
    info = json.loads((run / "summary.json").read_text())
    s = info["summary"]
    gp = s.get("gameprocess_log") or []
    codes = [int(m[2]) for line in gp if (m := TRACK.search(line))]
    last = codes[-1] if codes else None
    dumps = info.get("dumps") or []
    reason = None
    fatal = None
    for d in dumps:
        c = d.get("comment") or d.get("comment_w") or ""
        reason = reason or (c.splitlines()[0] if c else None)
        m = re.search(r"AbortMessage\(\{(.*?)\}\)", c, re.S)
        fatal = fatal or (m[1].strip()[:200] if m else None)
    markers = s.get("console_clean_markers") or {}
    return {
        "run": run.name, "scenario": info["scenario"], "kind": info["kind"],
        "main_exit_s": s.get("main_exit_s"), "exit_code": s.get("exit_code"),
        "steam_last_exit": last, "steam_nonzero": sorted({c for c in codes if c not in (-1, 0)}),
        "dumps": [f"{Path(d.get('path') or d.get('file') or '?').name} {d.get('exception', {}).get('code', '')} {d.get('exception', {}).get('module', '')}" for d in dumps],
        "dump_reason": reason, "fatal": fatal,
        "clean_markers": "".join("Y" if markers.get(k) else "-" for k in ("ShutdownSource2Logging", "Source2Shutdown", "Host activate: Quitting", "MainLoop returning")) if markers else "n/a",
        "console_tail": (s.get("console_last_lines") or [""])[-1][:160],
        "files": [f"{t:+.1f}s {Path(p).name} {size}" for t, p, size in s.get("files_seen", []) if not p.endswith(("console.log", "gameprocess_log.txt"))][:8],
        "responding": s.get("responding"), "restored": info.get("restored", info.get("restore")),
        "dialogs": info.get("dialogs"), "flags": f"{info.get('state_flags_before')}->{info.get('state_flags_after')}", "validated_first_s": info.get("validated_first_s"),
        "suspicious": [line[15:200] for line in (s.get("console_suspicious") or []) if re.search(r"FATAL|corrupt|Parsing error|Unable to load|minidump|crash", line, re.I)][-6:],
    }


def main():
    runs = [Path(a) for a in sys.argv[1:] if not a.startswith("--")] or sorted(p for p in OUT.iterdir() if (p / "summary.json").exists())
    rows = [signals(r) for r in runs]
    if "--table" in sys.argv:
        for r in rows:
            print(f"{r['scenario']:26} exit={r['main_exit_s']!s:>6}s code={r['exit_code']!s:12} steam={r['steam_last_exit']!s:5} {r['steam_nonzero']!s:12} "
                  f"markers={r['clean_markers']} dlg={len(r['dialogs'] or [])} flags={r['flags']} dumps={len(r['dumps'])} reason={r['dump_reason']!s:8} {(r['fatal'] or '')[:70]}")
        return
    for r in rows:
        print(json.dumps(r, indent=1))


if __name__ == "__main__":
    main()
