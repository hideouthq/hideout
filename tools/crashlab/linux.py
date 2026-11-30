"""Crash the real Deadlock under Proton on purpose and record everything it leaves behind.

Needs the hv test harness, whose script CRASHLAB_HV names, a `hv up --mode live --steam real` run and the live-game lock. Each run plants at most one mod set as
game/citadel/addons/pakNN_dir.vpk, launches through the run's Steam, triggers the scenario, waits for the game to end,
collects artifacts into build/crashlab/<run-id>/ and puts the game folder back.

python3 tools/crashlab/linux.py run <scenario> [--repeat N] [--hv-run ID]
python3 tools/crashlab/linux.py list
"""
import argparse
import datetime
import hashlib
import importlib.machinery
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import threading
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
sys.path.insert(0, str(HERE))
import minidump  # noqa: E402
import mods  # noqa: E402


os.environ.setdefault("HV_REPO", str(REPO))
if not os.environ.get("CRASHLAB_HV"):
    raise SystemExit("set CRASHLAB_HV to the path of the hv test-harness script")
hv = importlib.machinery.SourceFileLoader("hv", os.environ["CRASHLAB_HV"]).load_module()

STEAM = Path.home() / ".steam/debian-installation"
GAME = STEAM / "steamapps/common/Deadlock"
PFX = STEAM / "steamapps/compatdata/1422450"
CITADEL = GAME / "game/citadel"
ADDONS = CITADEL / "addons"
GAMEINFO = CITADEL / "gameinfo.gi"
CONSOLE = CITADEL / "console.log"
OUT = REPO / "build/crashlab"
MAP = r"Host activate: Loading \(new_player_basics\)"

SNAPSHOT_ROOTS = [(GAME, 99, ()), (PFX, 99, ()), (STEAM, 99, ("steamapps", "appcache/httpcache", "config/htmlcache", "shadercache", "ubuntu12_32", "ubuntu12_64", "linux32", "linux64", "steamrt64", "steamrt32", "package", "steamui", "clientui", "public", "resource", "tenfoot", "friends", "graphics")),
                  (Path("/tmp"), 3, ()), (Path("/var/crash"), 2, ()), (Path.home(), 1, ()), (Path.home() / ".local/share", 2, ())]
WATCH = [GAME / "game/bin/win64/*.mdmp", GAME / "game/bin/win64/*.dmp", CITADEL / "*.mdmp", GAME / "*.mdmp", GAME / "game/*.mdmp",
         STEAM / "dumps/*", Path("/tmp/dumps/*"), Path("/tmp/*.dmp"), Path("/tmp/*.mdmp"), Path("/var/crash/*"),
         PFX / "pfx/drive_c/users/steamuser/AppData/Local/CrashDumps/*", PFX / "pfx/drive_c/users/steamuser/AppData/Local/Temp/*.dmp",
         PFX / "pfx/drive_c/users/steamuser/AppData/Local/Temp/*.mdmp", STEAM / "logs/gameprocess_log.txt", CONSOLE,
         Path.home() / "steam-1422450.log"]
LOGS = ["gameprocess_log.txt", "console_log.txt", "content_log.txt", "console-linux.txt", "compat_log.txt", "stats_log.txt", "cloud_log.txt"]


def now():
    return time.time()


def walk(root, depth, skip):
    found = {}
    if not root.exists():
        return found
    base_depth = len(root.parts)
    for dirpath, dirnames, filenames in os.walk(root):
        rel_parts = Path(dirpath).parts[base_depth:]
        dirnames[:] = [d for d in dirnames if "/".join((*rel_parts, d)) not in skip and not Path(dirpath, d).is_symlink()]
        if len(rel_parts) >= depth:
            dirnames[:] = []
        for name in filenames:
            p = Path(dirpath, name)
            try:
                st = p.lstat()
            except OSError:
                continue
            found[str(p)] = (st.st_size, st.st_mtime_ns)
    return found


def snapshot():
    files = {}
    for root, depth, skip in SNAPSHOT_ROOTS:
        files.update(walk(root, depth, set(skip)))
    return files


def sha256(path):
    with open(path, "rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def addons_listing():
    if not ADDONS.exists():
        return "addons absent"
    return "\n".join(f"{p.name} {p.stat().st_size} {sha256(p) if p.is_file() else 'dir'}" for p in sorted(ADDONS.iterdir())) or "addons empty"


def patched_gameinfo(text):
    """Hideout's block: addons first, with Mod and Write kept on citadel so console.log, rpt and the MOD path stay put."""
    line = "\t\t\tGame\t\t\t\tcitadel\r\n"
    if "citadel/addons" in text:
        return text
    if line not in text:
        raise SystemExit("gameinfo.gi has no 'Game citadel' search path to put addons above")
    block = "\t\t\t// Hideout start\r\n\t\t\tGame\t\t\t\tcitadel/addons\r\n\t\t\tMod\t\t\t\tcitadel\r\n\t\t\tWrite\t\t\t\tcitadel\r\n\t\t\t// Hideout end\r\n"
    return text.replace(line, block + line, 1)


class Sampler(threading.Thread):
    """Every 0.25 s: the processes Steam started for the game (any SteamGameId=1422450 in their environment), their state and
    CPU time, and the watched artifact paths, kept as one event per change."""

    def __init__(self, folder):
        super().__init__(daemon=True)
        self.folder, self.stop, self.lock = folder, threading.Event(), threading.Lock()
        self.events, self.procs, self.files = [], {}, {}
        self.cpu = {}
        self.primed = False

    def emit(self, kind, **data):
        with self.lock:
            self.events.append({"t": now(), "kind": kind, **data})

    def game_tree(self):
        seen = {}
        for pid, comm, env, cmd in hv.scan_procs():
            if b"SteamGameId=1422450" not in env and not ("1422450" in cmd and comm in ("reaper", "pressure-vessel", "steam-launch-wr")):
                continue
            try:
                stat = Path(f"/proc/{pid}/stat").read_text()
                fields = stat[stat.rindex(")") + 2:].split()
                seen[pid] = {"comm": comm, "cmd": cmd[:300], "ppid": int(fields[1]), "state": fields[0], "cpu": int(fields[11]) + int(fields[12])}
            except (OSError, ValueError):
                continue
        return seen

    def run(self):
        while not self.stop.is_set():
            current = self.game_tree()
            for pid, info in current.items():
                if pid not in self.procs:
                    self.emit("proc-start", pid=pid, comm=info["comm"], ppid=info["ppid"], cmd=info["cmd"])
                elif info["state"] != self.procs[pid]["state"]:
                    self.emit("proc-state", pid=pid, comm=info["comm"], state=info["state"])
            for pid, info in self.procs.items():
                if pid not in current:
                    self.emit("proc-end", pid=pid, comm=info["comm"])
            self.procs = current
            main = next((p for p, i in current.items() if i["comm"] == "MainThrd" and "deadlock.exe" in i["cmd"].lower()), None)
            if main:
                self.cpu.setdefault(main, []).append((now(), current[main]["cpu"]))
            for pattern in WATCH:
                for p in pattern.parent.glob(pattern.name):
                    try:
                        st = p.stat()
                    except OSError:
                        continue
                    key = str(p)
                    if key not in self.files:
                        if self.primed:
                            self.emit("file-seen", path=key, size=st.st_size, mtime=st.st_mtime)
                    elif self.files[key][1] != st.st_mtime and p != CONSOLE:
                        self.emit("file-changed", path=key, size=st.st_size)
                    self.files[key] = (st.st_size, st.st_mtime)
            self.primed = True
            time.sleep(0.25)


def log_offsets():
    return {name: (STEAM / "logs" / name).stat().st_size if (STEAM / "logs" / name).exists() else 0 for name in LOGS}


def state_flags():
    return re.search(r'"StateFlags"\s+"(\d+)"', (STEAM / "steamapps/appmanifest_1422450.acf").read_text())[1]


def ensure_validated(env):
    """A content-corrupt crash leaves StateFlags 132 (Files Corrupt), and Steam then validates before the next launch,
    putting back gameinfo.gi. Validate now so the next run starts from a clean install with its own edits intact."""
    if state_flags() == "4":
        return None
    print(f"  StateFlags {state_flags()}: validating the install first")
    started = now()
    subprocess.run([hv.STEAM_BIN, "steam://validate/1422450"], env=env, capture_output=True, timeout=60)
    wait_for(lambda: state_flags() == "4" and not re.search(r"Running Update|Verifying", (STEAM / "logs/content_log.txt").read_text(errors="replace").splitlines()[-1]), 600, 3)
    time.sleep(5)
    return round(now() - started, 1)


def game_alive(state):
    return bool(hv.game_main(state))


def wait_for(cond, timeout, step=1.0):
    deadline = now() + timeout
    while now() < deadline:
        if cond():
            return True
        time.sleep(step)
    return cond()


def type_console(state, *commands):
    try:
        hv.set_console(state, True)
        for c in commands:
            hv.xdo(state, "type", "--delay", "70", "--", c)
            hv.xdo(state, "key", "Return")
            time.sleep(1)
        return True
    except (hv.Fail, subprocess.SubprocessError) as e:
        print(f"  console: {e}")
        return False


def main_pid(state):
    m = hv.game_main(state)
    return m[0] if m else None


def menu_reached(state):
    return bool(hv.log_hits(state, "Received S2C_CONNECTION"))


def signal_game(sig):
    def act(ctx):
        pid = main_pid(ctx.state)
        ctx.mark("trigger", detail=f"kill -{sig.name} {pid} (MainThrd)")
        os.kill(pid, sig)
    return act


def console_cmd(*commands, map_first=True):
    def act(ctx):
        if map_first:
            enter_map(ctx)
        ctx.mark("trigger", detail="console: " + "; ".join(commands))
        type_console(ctx.state, *commands)
    return act


def enter_map(ctx):
    ctx.mark("map", detail="map new_player_basics")
    type_console(ctx.state, "map new_player_basics")
    wait_for(lambda: hv.log_hits(ctx.state, "ChangeGameState: GameInProgress", MAP) or not game_alive(ctx.state), 120)


def play_mod(ctx, then="quit"):
    """A mod's crash may come at boot, in the menu, on the map or with the hero: walk the game through each until it ends.
    A game the mod did not crash gets `then` typed: quit, or crash to see what a dump says with the mod mounted."""
    if not game_alive(ctx.state):
        return
    enter_map(ctx)
    if not game_alive(ctx.state):
        return
    ctx.mark("trigger", detail="selecthero hero_lash")
    type_console(ctx.state, "selecthero hero_lash")
    wait_for(lambda: hv.log_hits(ctx.state, "hero_lash respawned", MAP) or not game_alive(ctx.state), 90)
    wait_for(lambda: not game_alive(ctx.state), 20)
    if game_alive(ctx.state):
        ctx.mark("survived", detail=f"the mod did not crash the game; typing {then}")
        type_console(ctx.state, then)


def quit_console(ctx):
    ctx.mark("trigger", detail="console: quit")
    type_console(ctx.state, "quit")


def net_close_window(display, wid):
    """_NET_CLOSE_WINDOW to the root window: the request a taskbar's Close sends, which KWin turns into WM_DELETE_WINDOW."""
    import ctypes
    x = ctypes.CDLL("libX11.so.6")
    x.XOpenDisplay.restype = ctypes.c_void_p
    x.XOpenDisplay.argtypes = [ctypes.c_char_p]
    x.XInternAtom.restype = ctypes.c_ulong
    x.XInternAtom.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_int]
    x.XDefaultRootWindow.restype = ctypes.c_ulong
    x.XDefaultRootWindow.argtypes = [ctypes.c_void_p]
    x.XSendEvent.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_int, ctypes.c_long, ctypes.c_void_p]
    x.XFlush.argtypes = x.XCloseDisplay.argtypes = [ctypes.c_void_p]

    class ClientMessage(ctypes.Structure):
        _fields_ = [("type", ctypes.c_int), ("serial", ctypes.c_ulong), ("send_event", ctypes.c_int), ("display", ctypes.c_void_p),
                    ("window", ctypes.c_ulong), ("message_type", ctypes.c_ulong), ("format", ctypes.c_int), ("data", ctypes.c_long * 5),
                    ("pad", ctypes.c_long * 12)]

    d = x.XOpenDisplay(display.encode())
    if not d:
        raise RuntimeError(f"could not open display {display}")
    ev = ClientMessage(type=33, send_event=1, display=d, window=int(wid, 16), message_type=x.XInternAtom(d, b"_NET_CLOSE_WINDOW", 0), format=32)
    ev.data[0], ev.data[1] = 0, 2
    x.XSendEvent(d, x.XDefaultRootWindow(d), 0, (1 << 19) | (1 << 20), ctypes.byref(ev))
    x.XFlush(d)
    x.XCloseDisplay(d)


def close_wm(ctx):
    wid = hv.game_window(ctx.state)
    ctx.mark("trigger", detail=f"_NET_CLOSE_WINDOW {wid}, as a taskbar's Close")
    net_close_window(ctx.state["display"], wid)


def steam_shutdown(ctx):
    ctx.mark("trigger", detail="steam -shutdown")
    subprocess.run([hv.STEAM_BIN, "-shutdown"], env=ctx.steam_env(), capture_output=True, timeout=60)


def hang(ctx):
    pid = main_pid(ctx.state)
    ctx.mark("trigger", detail=f"kill -STOP {pid}: every thread of the game frozen")
    os.kill(pid, signal.SIGSTOP)
    time.sleep(45)
    hv.capture(ctx.state, "crashlab-hang")
    ctx.mark("hang-end", detail=f"kill -KILL {pid} after 45 s frozen, as a user's force quit")
    os.kill(pid, signal.SIGKILL)


SCENARIOS = {
    "quit-console": dict(act=quit_console, kind="clean", note="`quit` typed in the console at the menu"),
    "quit-console-map": dict(act=lambda c: (enter_map(c), quit_console(c)), kind="clean", note="`quit` from inside new_player_basics"),
    "steam-shutdown": dict(act=steam_shutdown, kind="clean", note="Steam told to shut down while the game runs"),
    "close-wm": dict(act=close_wm, kind="clean", note="the window manager closes the game's window, as a taskbar's Close does"),
    "close-wm-map": dict(act=lambda c: (enter_map(c), close_wm(c)), kind="clean", note="a taskbar's Close from inside new_player_basics"),
    "sigterm": dict(act=signal_game(signal.SIGTERM), kind="terminated", note="SIGTERM to MainThrd, as a session logout does"),
    "sigkill": dict(act=signal_game(signal.SIGKILL), kind="terminated", note="SIGKILL to MainThrd, as the OOM killer does"),
    "sigsegv": dict(act=signal_game(signal.SIGSEGV), kind="crash", note="SIGSEGV to MainThrd"),
    "sigabrt": dict(act=signal_game(signal.SIGABRT), kind="crash", note="SIGABRT to MainThrd"),
    "hang": dict(act=hang, kind="hang", note="SIGSTOP for 45 s, then SIGKILL"),
    "console-crash": dict(act=console_cmd("crash"), kind="crash", note="the engine's own `crash` command in new_player_basics"),
    "console-crash-error": dict(act=console_cmd("crash_error"), kind="crash", note="`crash_error`: Plat_FatalError on the main thread"),
    **{f"mod-{m}": dict(act=play_mod, kind="crash?", mod=m, note=f"addons/pakNN_dir.vpk = {m}") for m in mods.MODS},
    "order-broken-in-pak10": dict(act=play_mod, kind="crash?", mods={10: "panorama-garbage-lash-marker", 20: "panorama-intact"},
                                  note="pak10 has a broken hud layout and a broken Lash model, pak20 an intact hud layout"),
    "order-broken-in-pak20": dict(act=play_mod, kind="crash?", mods={10: "panorama-intact", 20: "panorama-garbage-lash-marker"},
                                  note="pak10 has an intact hud layout, pak20 a broken hud layout and a broken Lash model"),
    "mod-model-intact-then-crash": dict(act=lambda c: play_mod(c, "crash"), kind="crash", mod="model-intact",
                                        note="a working Lash model mod mounted, Lash spawned, then the engine's `crash`"),
}


class Run:
    def __init__(self, state, scenario, launch, slot, dialog_answer, menu_wait=None, hold=0):
        self.state, self.scenario, self.spec, self.launch, self.slot = state, scenario, SCENARIOS[scenario], launch, slot
        self.dialog_answer, self.menu_wait, self.hold = dialog_answer, menu_wait, hold
        self.id = f"linux-{scenario}-{datetime.datetime.now():%m%d-%H%M%S}"
        self.dir = OUT / self.id
        self.dir.mkdir(parents=True)
        self.sampler = Sampler(self.dir)
        self.marks = []

    def mark(self, kind, **data):
        self.sampler.emit(kind, **data)
        print(f"  {datetime.datetime.now():%H:%M:%S} {kind} {data.get('detail', '')}")

    def steam_env(self):
        return dict(hv.x_env(self.state), DBUS_SESSION_BUS_ADDRESS=self.state["dbus"], HV_RUN_ID=self.state["id"])

    def execute(self):
        if hv.game_procs():
            raise SystemExit("a Deadlock is already running")
        info = {"run": self.id, "scenario": self.scenario, "note": self.spec["note"], "kind": self.spec["kind"], "launch": self.launch, "dialog_answer": self.dialog_answer,
                "addons_before": addons_listing(), "gameinfo_before": sha256(GAMEINFO), "console_log_before": CONSOLE.exists() and CONSOLE.stat().st_size}
        info["validated_first_s"] = ensure_validated(self.steam_env())
        info["state_flags_before"] = state_flags()
        gameinfo_text = GAMEINFO.read_bytes()
        before, offsets = snapshot(), log_offsets()
        addons_existed = ADDONS.exists()
        planted = []
        by_slot = self.spec.get("mods") or ({self.slot: self.spec["mod"]} if self.spec.get("mod") else {})
        try:
            for slot, mod in by_slot.items():
                mod_set, what = mods.build(GAME, mod)
                mods.plant(ADDONS, mod_set, slot, planted)
                info.setdefault("mods", {})[f"pak{slot:02d}"] = what
            if planted:
                GAMEINFO.write_bytes(patched_gameinfo(gameinfo_text.decode()).encode())
                info["mod"] = "; ".join(f"{k}: {v}" for k, v in info["mods"].items())
                info["planted"] = [p.name for p in planted]
            self.sampler.start()
            self.mark("launch", detail=self.launch)
            subprocess.run([hv.STEAM_BIN, self.launch], env=self.steam_env(), capture_output=True, timeout=60)
            started = wait_for(lambda: game_alive(self.state), 240)
            info["started"] = started
            if started:
                self.play(info)
            time.sleep(25)
            try:
                hv.capture(self.state, f"crashlab-{self.scenario}-after")
            except Exception as e:  # noqa: BLE001 - a screenshot is evidence, not a step that may stop the run
                print(f"  screenshot: {e}")
        finally:
            if self.sampler.is_alive():
                self.sampler.stop.set()
                self.sampler.join()
            for p in planted:
                p.unlink(missing_ok=True)
            if not addons_existed and ADDONS.is_dir() and not any(ADDONS.iterdir()):
                ADDONS.rmdir()
            if GAMEINFO.read_bytes() != gameinfo_text:
                GAMEINFO.write_bytes(gameinfo_text)
            if not hv.steam_procs(self.state["id"]):
                print("  Steam is gone; starting the run's Steam again")
                hv.start_steam(self.state, self.steam_env())
        info["state_flags_after"] = state_flags()
        info["addons_after"] = addons_listing()
        info["gameinfo_after"] = sha256(GAMEINFO)
        info["restored"] = info["addons_after"] == info["addons_before"] and info["gameinfo_after"] == info["gameinfo_before"]
        after = snapshot()
        self.collect(info, before, after, offsets)

    def dialog(self):
        """The game's own message box: a window of the game's class titled Error, as Plat_FatalError shows. Its X window
        outlives a killed game for a moment, so it counts only while the game runs."""
        if not game_alive(self.state):
            return None
        found = [w for w in hv.x_tree(self.state) if w["class"] == hv.GAME_WINDOW_CLASS and w["name"] == "Error" and w["size"][0] > 100]
        return found[0] if found else None

    def answer_dialog(self, info):
        d = self.dialog()
        if not d:
            return
        self.mark("dialog", detail=f"{d['name']} {d['size']}; game alive {game_alive(self.state)}")
        shot = self.dir / f"dialog-{len(info.setdefault('dialogs', []))}.png"
        try:
            subprocess.run(["import", "-window", d["wid"], str(shot)], env=hv.x_env(self.state), capture_output=True, timeout=20, cwd=self.dir)
        except subprocess.TimeoutExpired:
            print("  dialog screenshot timed out")
        info["dialogs"].append(shot.name)
        time.sleep(10)
        self.mark("dialog-held-10s", detail=f"game alive {game_alive(self.state)}")
        if self.dialog_answer == "kill":
            pid = main_pid(self.state)
            self.mark("dialog-kill", detail=f"SIGKILL {pid} with the dialog up")
            os.kill(pid, signal.SIGKILL)
            return
        geo = subprocess.run(["xwininfo", "-id", d["wid"]], env=hv.x_env(self.state), capture_output=True, text=True).stdout
        x, y = (int(re.search(rf"Absolute upper-left {a}:\s+(-?\d+)", geo)[1]) for a in "XY")
        w, h = d["size"]
        self.mark("dialog-ok", detail="click OK")
        hv.xdo(self.state, "mousemove", str(x + w - 54), str(y + h - 23), "click", "1")

    def play(self, info):
        self.mark("game-up", detail=f"pid {main_pid(self.state)}")
        if self.menu_wait:
            wait_for(lambda: not game_alive(self.state) or self.dialog(), self.menu_wait, 2)
        else:
            wait_for(lambda: menu_reached(self.state) or not game_alive(self.state) or self.dialog(), 300, 2)
        if self.dialog():
            self.answer_dialog(info)
        elif game_alive(self.state) and (self.menu_wait or menu_reached(self.state)):
            self.mark("menu")
            time.sleep(5)
            try:
                hv.front_game(self.state)
                hv.xdo(self.state, "key", "space")
                time.sleep(4)
                if self.hold:
                    self.mark("hold", detail=f"{self.hold} s in the hideout first")
                    time.sleep(self.hold)
                self.spec["act"](self)
            except Exception as e:  # noqa: BLE001 - the game may die under the step; what it left is the point
                self.mark("act-error", detail=str(e)[:200])
        elif game_alive(self.state):
            self.mark("no-menu-in-300s")
        deadline = now() + 150
        while hv.game_procs(self.state["id"]) and now() < deadline:
            if self.dialog():
                self.answer_dialog(info)
                deadline = max(deadline, now() + 30)
            time.sleep(1)
        ended = not hv.game_procs(self.state["id"])
        self.mark("game-procs-gone" if ended else "still-running-after-150s")
        if not ended:
            hv.capture(self.state, f"crashlab-{self.scenario}-stuck")
            left = [pid for pid, _, _ in hv.game_procs(self.state["id"])]
            hv.stop_pids(left)
            self.mark("killed-leftovers", detail=str(left))

    def collect(self, info, before, after, offsets):
        events = self.sampler.events
        (self.dir / "timeline.jsonl").write_text("".join(json.dumps(e) + "\n" for e in events))
        changed = sorted(p for p in after if before.get(p) != after[p])
        gone = sorted(set(before) - set(after))
        (self.dir / "files-changed.txt").write_text("".join(f"{'new' if p not in before else 'changed'} {after[p][0]} {p}\n" for p in changed)
                                                    + "".join(f"gone {p}\n" for p in gone))
        art = self.dir / "artifacts"
        art.mkdir()
        dumps = []
        for p in map(Path, changed):
            if p.suffix.lower() in (".mdmp", ".dmp") or "dumps" in p.parts or "CrashDumps" in p.parts or p.parent == Path("/var/crash"):
                if p.is_file():
                    shutil.copy2(p, art / p.name)
                    dumps.append(art / p.name)
                    if p.parent == GAME / "game/bin/win64" and p.suffix == ".mdmp" and str(p) not in before:
                        p.unlink()
                        info.setdefault("removed_from_game", []).append(p.name)
        if CONSOLE.exists():
            shutil.copy2(CONSOLE, art / "console.log")
        steam_logs = art / "steam-logs"
        steam_logs.mkdir()
        for name, off in offsets.items():
            path = STEAM / "logs" / name
            if path.exists() and path.stat().st_size != off:
                with open(path, "rb") as f:
                    f.seek(off if path.stat().st_size >= off else 0)
                    (steam_logs / name).write_bytes(f.read())
        for p in (Path.home() / "steam-1422450.log",):
            if str(p) in changed:
                shutil.copy2(p, art / p.name)
        info["dumps"] = []
        for d in dumps:
            try:
                parsed = minidump.parse(d)
                (art / f"{d.name}.json").write_text(json.dumps(parsed, indent=1))
                info["dumps"].append({k: parsed.get(k) for k in ("file", "bytes", "exception", "comment", "misc")})
            except Exception as e:  # noqa: BLE001 - not every .dmp is a minidump; record what it was
                info["dumps"].append({"file": d.name, "error": str(e)})
        cpu = self.sampler.cpu
        info["main_cpu_ticks"] = {str(pid): [[round(t - events[0]["t"], 2), c] for t, c in samples[::8]] for pid, samples in cpu.items()}
        info["summary"] = summarize(events, art)
        (self.dir / "summary.json").write_text(json.dumps(info, indent=1))
        print(json.dumps(info["summary"], indent=1))
        print(f"  restored: {info['restored']}; dumps: {[d.get('file') for d in info['dumps']]}; folder {self.dir}")


FATAL = re.compile(r"FATAL|fatal error|Plat_FatalError|crash|minidump|exception|Unable to load|Parsing error|ERROR|Assert", re.I)
CLEAN = ("ShutdownSource2Logging", "Source2Shutdown", "Host activate: Quitting", "MainLoop returning")


def summarize(events, art):
    t0 = next((e["t"] for e in events if e["kind"] == "trigger"), None) or next((e["t"] for e in events if e["kind"] == "launch"), events[0]["t"])
    rel = lambda t: round(t - t0, 2)  # noqa: E731
    main_end = next((e for e in events if e["kind"] == "proc-end" and e["comm"] == "MainThrd"), None)
    out = {"t0": t0, "main_exit_s": rel(main_end["t"]) if main_end else None,
           "procs_gone_s": next((rel(e["t"]) for e in events if e["kind"] == "game-procs-gone"), None),
           "files_seen": [(rel(e["t"]), e["path"], e["size"]) for e in events if e["kind"] in ("file-seen", "file-changed") and e["t"] > t0 - 1],
           "procs": sorted({e["comm"] for e in events if e["kind"] == "proc-start"})}
    log = art / "console.log"
    if log.exists():
        lines = log.read_text(encoding="utf-8-sig", errors="replace").splitlines()
        out["console_last_lines"] = lines[-12:]
        out["console_clean_markers"] = {m: any(m in line for line in lines) for m in CLEAN}
        out["console_suspicious"] = [line for line in lines if FATAL.search(line)][-25:]
    gp = art / "steam-logs/gameprocess_log.txt"
    if gp.exists():
        out["gameprocess_log"] = gp.read_text(errors="replace").splitlines()[-40:]
    return out


def cmd_run(args):
    state = hv.real_state(args.hv_run)
    for i in range(args.repeat):
        print(f"== {args.scenario} ({i + 1}/{args.repeat})")
        Run(state, args.scenario, args.launch, args.slot, args.dialog, args.menu_wait, args.hold).execute()


def cmd_folder_state(args):
    """addons, gameinfo.gi and a digest of every path and size in the game folder, to compare before and after a session."""
    tree = hashlib.sha256("".join(f"{p.relative_to(GAME)} {p.stat().st_size}\n" for p in sorted(GAME.rglob("*")) if p.is_file()).encode()).hexdigest()
    print(f"{datetime.datetime.now().isoformat(timespec='seconds')}\naddons: {addons_listing()}\ngameinfo.gi sha256 {sha256(GAMEINFO)}\n"
          f"paths+sizes sha256 {tree}")


def cmd_launch_options(args):
    path = hv.localconfig()
    text = path.read_text(encoding="utf-8")
    print(f"now: {hv.launch_options(text)!r}")
    if args.value is None:
        return
    if hv.steam_procs():
        raise SystemExit("Steam is running and rewrites localconfig.vdf when it exits; close it first")
    backup = OUT / "steam" / f"localconfig.{datetime.datetime.now():%Y%m%d-%H%M%S}.vdf"
    backup.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(path, backup)
    path.write_text(hv.with_launch_options(text, args.value), encoding="utf-8")
    print(f"set: {hv.launch_options(path.read_text(encoding='utf-8'))!r} (previous file kept as {backup})")


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("run")
    r.add_argument("scenario", choices=sorted(SCENARIOS))
    r.add_argument("--repeat", type=int, default=1)
    r.add_argument("--hv-run")
    r.add_argument("--slot", type=int, default=11, help="the mod goes in addons/pak<slot>_dir.vpk")
    r.add_argument("--dialog", choices=("ok", "kill"), default="ok", help="how to answer the game's Error message box")
    r.add_argument("--menu-wait", type=int, help="wait this many seconds for the menu instead of reading console.log (runs without -condebug)")
    r.add_argument("--hold", type=int, default=0, help="seconds to stay at the menu, in the hideout, before the scenario's step")
    r.add_argument("--launch", default="steam://rungameid/1422450", help="the steam:// URL the run's Steam is handed")
    r.set_defaults(func=cmd_run)
    o = sub.add_parser("launch-options", help="with Steam closed, print or set Deadlock's launch options in this machine's Steam")
    o.add_argument("value", nargs="?")
    o.set_defaults(func=cmd_launch_options)
    sub.add_parser("folder-state").set_defaults(func=cmd_folder_state)
    sub.add_parser("list").set_defaults(func=lambda a: print("\n".join(f"{k:28} {v['kind']:10} {v['note']}" for k, v in SCENARIOS.items())))
    args = p.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
