"""Crash the real Deadlock on a Windows VM on purpose and record everything it leaves behind.

Needs the hw Windows test harness, whose script CRASHLAB_HW names, the VM up with the Arc, Steam signed in, Deadlock's
launch options with -condebug (`hw steam-setup`), no deadlock.exe running, and the live-game lock. Hideout is not involved.
Each run plants at most one mod set as addons\\pakNN_dir.vpk, launches through Steam, triggers the scenario, waits,
collects into build/crashlab/<run-id>/ and puts the game folder back.

~/dev-win/venv/bin/python tools/crashlab/windows.py run <scenario> [--repeat N]
"""
import argparse
import datetime
import importlib.machinery
import json
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
sys.path.insert(0, str(HERE))
import minidump  # noqa: E402
import mods  # noqa: E402


os.environ.setdefault("HW_REPO", str(REPO))
if not os.environ.get("CRASHLAB_HW"):
    raise SystemExit("set CRASHLAB_HW to the path of the hw Windows test-harness script")
hw = importlib.machinery.SourceFileLoader("hw", os.environ["CRASHLAB_HW"]).load_module()

SHARE = Path.home() / "dev-win/shared/crashlab"
SHARE_UNC = r"\\host.lan\Data\crashlab"
VMDIR = r"C:\crashlab"
OUT = REPO / "build/crashlab"
MAP = r"Host activate: Loading \(new_player_basics\)"
LINUX_GAME = Path.home() / ".steam/debian-installation/steamapps/common/Deadlock"


def ps(command, *args, timeout=300, check=True):
    SHARE.mkdir(parents=True, exist_ok=True)
    shutil.copy2(HERE / "crashlab.ps1", SHARE / "crashlab.ps1")
    remote = "Set-ExecutionPolicy -Scope Process Bypass -Force; & " + hw.psquote(SHARE_UNC + r"\crashlab.ps1") + " " + " ".join(hw.psquote(a) for a in (command, *args))
    proc = subprocess.run(hw.SSH + [remote], capture_output=True, text=True, timeout=timeout)
    out = proc.stdout.replace("\r", "")
    if check and proc.returncode:
        raise RuntimeError(f"crashlab.ps1 {command} failed ({proc.returncode}): {out}{proc.stderr}")
    return [line for line in out.split("\n") if line]


def vm_now():
    before = time.time()
    t = float(subprocess.run(hw.SSH + ["[DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()/1000.0"], capture_output=True, text=True).stdout.strip())
    after = time.time()
    return t - (before + after) / 2


def ensure_validated():
    """As on Linux: after a content-corrupt crash Steam validates before the next launch. Validate first, so a run's own
    gameinfo.gi edit is not undone under it."""
    if ps("flags")[0] == "4":
        return None
    started = time.time()
    print(f"  StateFlags {ps('flags')[0]}: validating the install first")
    hw.vm("gui", r"C:\Program Files (x86)\Steam\steam.exe", "steam://validate/1422450")
    wait_for(lambda: ps("flags")[0] == "4", 900, 5)
    time.sleep(10)
    return round(time.time() - started, 1)


def game():
    return hw.game_state()


def alive():
    return bool(game().get("running"))


def wait_for(cond, timeout, step=2.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if cond():
            return True
        time.sleep(step)
    return cond()


def type_console(*commands):
    try:
        hw.set_console(True)
        with hw.Screen() as s:
            for c in commands:
                s.type(c)
                s.key("enter")
                time.sleep(1)
        return True
    except (hw.Fail, OSError) as e:
        print(f"  console: {e}")
        return False


def log_has(pattern, after=""):
    return bool(hw.game_state(pattern, after).get("match"))


def enter_map(ctx):
    ctx.mark("map", "map new_player_basics")
    type_console("map new_player_basics")
    wait_for(lambda: log_has("ChangeGameState: GameInProgress", MAP) or not alive(), 120)


def play_mod(ctx, then="quit"):
    if not alive():
        return
    enter_map(ctx)
    if not alive():
        return
    ctx.mark("trigger", "selecthero hero_lash")
    type_console("selecthero hero_lash")
    wait_for(lambda: log_has("hero_lash respawned", MAP) or not alive(), 90)
    wait_for(lambda: not alive(), 20)
    if alive():
        ctx.mark("survived", f"the mod did not crash the game; typing {then}")
        type_console(then)


def console_cmd(*commands):
    def act(ctx):
        enter_map(ctx)
        ctx.mark("trigger", "console: " + "; ".join(commands))
        type_console(*commands)
    return act


def quit_console(ctx):
    ctx.mark("trigger", "console: quit")
    type_console("quit")


def vm_action(name, detail):
    def act(ctx):
        ctx.mark("trigger", detail)
        print("  " + " ".join(ps(name)))
    return act


def hang(ctx):
    ctx.mark("trigger", "NtSuspendProcess on deadlock.exe: every thread frozen")
    print("  " + " ".join(ps("suspend")))
    time.sleep(45)
    ctx.shot("hang")
    ctx.mark("hang-end", "Process.Kill after 45 s frozen, as Task Manager's End task")
    print("  " + " ".join(ps("kill")))


SCENARIOS = {
    "quit-console": dict(act=quit_console, kind="clean", note="`quit` typed in the console at the menu"),
    "close-window": dict(act=vm_action("close", "CloseMainWindow (WM_CLOSE), as the window's close button or Alt+F4"), kind="clean", note="WM_CLOSE to the game window"),
    "close-taskbar": dict(act=vm_action("sc-close", "WM_SYSCOMMAND SC_CLOSE, as the taskbar's Close window"), kind="clean", note="the taskbar's Close window"),
    "steam-shutdown": dict(act=lambda c: (c.mark("trigger", "steam.exe -shutdown"), hw.vm("gui", r"C:\Program Files (x86)\Steam\steam.exe", "-shutdown")), kind="clean", note="Steam shut down while the game runs"),
    "kill": dict(act=vm_action("kill", "Process.Kill (TerminateProcess), as Task Manager's End task"), kind="terminated", note="TerminateProcess"),
    "hang": dict(act=hang, kind="hang", note="NtSuspendProcess for 45 s, then TerminateProcess"),
    "console-crash": dict(act=console_cmd("crash"), kind="crash", note="the engine's own `crash` command in new_player_basics"),
    "console-crash-error": dict(act=console_cmd("crash_error"), kind="crash", note="`crash_error`: Plat_FatalError on the main thread"),
    **{f"mod-{m}": dict(act=play_mod, kind="crash?", mod=m, note=f"addons\\pakNN_dir.vpk = {m}") for m in mods.MODS},
    "mod-model-intact-then-crash": dict(act=lambda c: play_mod(c, "crash"), kind="crash", mod="model-intact",
                                        note="a working Lash model mod mounted, Lash spawned, then the engine's `crash`"),
}


class Run:
    def __init__(self, scenario, slot, dialog_answer):
        self.scenario, self.spec, self.slot, self.dialog_answer = scenario, SCENARIOS[scenario], slot, dialog_answer
        self.id = f"windows-{scenario}-{datetime.datetime.now():%m%d-%H%M%S}"
        self.dir = OUT / self.id
        (self.dir / "artifacts").mkdir(parents=True)
        self.marks, self.shots = [], 0

    def mark(self, kind, detail=""):
        self.marks.append({"t": time.time() + self.offset, "kind": kind, "detail": detail})
        print(f"  {datetime.datetime.now():%H:%M:%S} {kind} {detail}")

    def shot(self, label):
        self.shots += 1
        try:
            hw.capture_png(self.dir / f"{self.shots:02d}-{label}.png")
        except Exception as e:  # noqa: BLE001 - a screenshot is evidence, not a step that may stop the run
            print(f"  shot: {e}")

    def execute(self):
        if alive():
            raise SystemExit("deadlock.exe is already running on the VM")
        validated = ensure_validated()
        self.offset = vm_now()
        info = {"run": self.id, "scenario": self.scenario, "note": self.spec["note"], "kind": self.spec["kind"], "clock_offset_s": round(self.offset, 3), "validated_first_s": validated, "state_flags_before": ps("flags")[0], "dialog_answer": self.dialog_answer,
                "before": ps("info")}
        vmrun = f"{VMDIR}\\{self.id}"
        subprocess.run(hw.SSH + [f"New-Item -ItemType Directory '{vmrun}' -Force | Out-Null"], capture_output=True)
        ps("snapshot", f"{vmrun}\\before.txt")
        sampler = None
        try:
            if self.spec.get("mod"):
                mod_set, what = mods.build(LINUX_GAME, self.spec["mod"])
                info["planted"] = [p.name for p in mods.plant(SHARE / self.id, mod_set, self.slot, [])]
                print("  " + " ".join(ps("plant", f"{SHARE_UNC}\\{self.id}")))
                info["mod"] = what
            sampler = subprocess.Popen(hw.SSH + ["Set-ExecutionPolicy -Scope Process Bypass -Force; & " + hw.psquote(SHARE_UNC + r"\crashlab.ps1")
                                                 + f" sample '{vmrun}\\samples.jsonl' '{vmrun}\\stop'"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            start = time.time() + self.offset
            time.sleep(3)
            self.mark("launch", "steam://rungameid/1422450")
            hw.vm("gui", r"C:\Program Files (x86)\Steam\steam.exe", "steam://rungameid/1422450")
            info["started"] = wait_for(alive, 240)
            if info["started"]:
                self.play(info)
            time.sleep(30)
            self.shot("after")
        finally:
            if sampler:
                subprocess.run(hw.SSH + [f"New-Item -ItemType File '{vmrun}\\stop' -Force | Out-Null"], capture_output=True)
                sampler.wait(timeout=60)
            info["restore"] = ps("restore")
            shutil.rmtree(SHARE / self.id, ignore_errors=True)
        info["after"] = ps("info")
        info["state_flags_after"] = ps("flags")[0]
        ps("snapshot", f"{vmrun}\\after.txt")
        info["events"] = ps("events", str(start - 5), f"{vmrun}\\events.xml")
        self.collect(info, vmrun)

    def dialog(self):
        """A visible window of deadlock.exe titled Error: the game's FATAL ERROR message box."""
        rows = [line.split("|") for line in ps("windows") if line.count("|") >= 3]
        return next((r for r in rows if r[2] == "Error" or r[1] == "#32770"), None)

    def answer_dialog(self, info, d):
        self.mark("dialog", f"{d[1]} {d[2]!r} {d[3]}; game alive {alive()}")
        self.shot("dialog")
        info.setdefault("dialogs", []).append("|".join(d[1:]))
        time.sleep(10)
        self.mark("dialog-held-10s", f"game alive {alive()}; windows {ps('windows')}")
        if self.dialog_answer == "kill":
            self.mark("dialog-kill", "Process.Kill with the dialog up")
            print("  " + " ".join(ps("kill")))
            return
        right, bottom = (int(v) for v in d[4].split(","))
        with hw.Screen() as s:
            s.click(right - 57, bottom - 27)
        self.mark("dialog-ok", f"click OK at {right - 57},{bottom - 27}")

    def play(self, info):
        self.mark("game-up", game().get("running"))
        deadline = time.time() + 300
        d = None
        while time.time() < deadline and alive() and not log_has("Received S2C_CONNECTION"):
            if (d := self.dialog()):
                break
            time.sleep(3)
        if d:
            self.answer_dialog(info, d)
        elif alive():
            self.mark("menu")
            time.sleep(3)
            try:
                hw.bring_front(game()["running"])
                with hw.Screen() as s:
                    s.key("space")
                time.sleep(4)
                self.spec["act"](self)
            except Exception as e:  # noqa: BLE001 - the game may die under the step; what it left is the point
                self.mark("act-error", str(e)[:200])
        deadline = time.time() + 150
        while alive() and time.time() < deadline:
            if (d := self.dialog()):
                self.answer_dialog(info, d)
                deadline = max(deadline, time.time() + 30)
            time.sleep(2)
        if alive():
            self.shot("still-running")
            self.mark("killed", " ".join(ps("kill")))
        self.mark("game-gone")

    def fetch(self, vm_path, name):
        dest = SHARE / "out" / self.id
        dest.mkdir(parents=True, exist_ok=True)
        try:
            ps("copy", vm_path, f"{SHARE_UNC}\\out\\{self.id}\\{name}")
            shutil.move(str(dest / name), str(self.dir / "artifacts" / name))
            return self.dir / "artifacts" / name
        except RuntimeError as e:
            print(f"  fetch {vm_path}: {e}")
            return None

    def collect(self, info, vmrun):
        for name in ("samples.jsonl", "before.txt", "after.txt", "events.xml"):
            self.fetch(f"{vmrun}\\{name}", name)
        art = self.dir / "artifacts"
        read = lambda n: {line.split("\t", 2)[2]: tuple(line.split("\t", 2)[:2]) for line in (art / n).read_text(encoding="utf-8-sig", errors="replace").splitlines() if line.count("\t") >= 2}  # noqa: E731
        before, after = read("before.txt"), read("after.txt")
        changed = sorted(p for p in after if before.get(p) != after[p])
        (self.dir / "files-changed.txt").write_text("".join(f"{'new' if p not in before else 'changed'} {after[p][0]} {p}\n" for p in changed)
                                                    + "".join(f"gone {p}\n" for p in sorted(set(before) - set(after))))
        info["dumps"] = []
        for p in changed:
            low = p.lower()
            wanted = low.endswith((".mdmp", ".dmp", ".wer", "console.log")) or "\\logs\\gameprocess_log" in low or "\\logs\\console_log" in low or "\\logs\\content_log" in low
            if wanted and int(after[p][0]) < 400_000_000:
                name = re.sub(r"[\\/:]+", "_", p)[-150:]
                got = self.fetch(p, name)
                if got and re.search(r"\\game\\bin\\win64\\deadlock_[^\\]+\.mdmp$", p, re.I) and p not in before:
                    ps("remove", p)
                    info.setdefault("removed_from_game", []).append(p)
                if got and got.suffix.lower() in (".mdmp", ".dmp"):
                    try:
                        parsed = minidump.parse(got)
                        (art / f"{name}.json").write_text(json.dumps(parsed, indent=1))
                        info["dumps"].append({k: parsed.get(k) for k in ("file", "bytes", "exception", "comment", "comment_w", "misc")} | {"path": p})
                    except Exception as e:  # noqa: BLE001
                        info["dumps"].append({"path": p, "error": str(e)})
        samples = [json.loads(line) for line in (art / "samples.jsonl").read_text(encoding="utf-8-sig").splitlines() if line.strip()] if (art / "samples.jsonl").exists() else []
        timeline = sorted(samples + self.marks, key=lambda e: e["t"])
        (self.dir / "timeline.jsonl").write_text("".join(json.dumps(e) + "\n" for e in timeline))
        t0 = next((e["t"] for e in timeline if e["kind"] == "trigger"), None) or next((e["t"] for e in timeline if e["kind"] == "launch"), 0)
        rel = lambda t: round(t - t0, 2)  # noqa: E731
        main_end = next((e for e in timeline if e["kind"] == "proc-end" and e.get("comm") == "deadlock"), None)
        summary = {"main_exit_s": rel(main_end["t"]) if main_end else None, "exit_code": main_end and main_end.get("exit_hex"),
                   "new_procs": sorted({e["comm"] for e in timeline if e["kind"] == "proc-start"}),
                   "files_seen": [(rel(e["t"]), e["path"], e.get("size")) for e in timeline if e["kind"] in ("file-seen", "file-changed") and e["t"] > t0 - 1],
                   "responding": [(rel(e["t"]), e.get("value")) for e in timeline if e["kind"] == "responding"],
                   "events": [line for line in info["events"] if re.search(r"\t(1000|1001|1002|1005|1026|1)\t|Error Reporting|Application Error|Hang", line)]}
        console = next(art.glob("*citadel_console.log"), None)
        if console:
            lines = console.read_text(encoding="utf-8-sig", errors="replace").splitlines()
            summary["console_last_lines"] = lines[-12:]
            summary["console_clean_markers"] = {m: any(m in line for line in lines) for m in ("ShutdownSource2Logging", "Source2Shutdown", "Host activate: Quitting", "MainLoop returning")}
            summary["console_suspicious"] = [line for line in lines if re.search(r"FATAL|fatal error|crash|minidump|exception|Unable to load|Parsing error|ERROR", line, re.I)][-25:]
        gp = next(art.glob("*gameprocess_log.txt"), None)
        if gp:
            summary["gameprocess_log"] = gp.read_text(errors="replace").splitlines()[-30:]
        info["summary"] = summary
        (self.dir / "summary.json").write_text(json.dumps(info, indent=1))
        print(json.dumps(summary, indent=1))
        print(f"  restore: {info['restore']}; dumps: {[d.get('path') for d in info['dumps']]}; folder {self.dir}")


def cmd_run(args):
    for i in range(args.repeat):
        print(f"== {args.scenario} ({i + 1}/{args.repeat})")
        Run(args.scenario, args.slot, args.dialog).execute()


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("run")
    r.add_argument("scenario", choices=sorted(SCENARIOS))
    r.add_argument("--repeat", type=int, default=1)
    r.add_argument("--dialog", choices=("ok", "kill"), default="ok", help="how to answer the game's Error message box")
    r.add_argument("--slot", type=int, default=11, help="the mod goes in addons\\pak<slot>_dir.vpk")
    r.set_defaults(func=cmd_run)
    sub.add_parser("info").set_defaults(func=lambda a: print("\n".join(ps("info"))))
    sub.add_parser("list").set_defaults(func=lambda a: print("\n".join(f"{k:28} {v['kind']:10} {v['note']}" for k, v in SCENARIOS.items())))
    args = p.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
