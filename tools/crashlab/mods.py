"""The broken mods crashlab plants, made from the installed game's own files. Each is a VPK set for one addons slot:
{"dir": bytes of pakNN_dir.vpk} and, for a chunked set, {"000": bytes of pakNN_000.vpk}.

python3 mods.py <game folder> <mod> <out folder> [slot]
"""
import random
import struct
import sys
from pathlib import Path

import vpk

LASH = "models/heroes_wip/lash/lash.vmdl_c"
HUD = "panorama/layout/hud.vxml_c"
HEROES = "scripts/heroes.vdata_c"
SKELETON = "models/heroes_wip/lash/lash.vnmskel_c"
ANIMGRAPH = "animgraphs/animgraph2/hero/hero.vnmgraph+lash.vnmgraph_c"
MATERIAL = "models/heroes_wip/lash/materials/lash_body.vmat_c"


def scrambled(original, seed):
    """The resource's header and block table kept, every byte after them random: it opens, then its contents fail."""
    assert struct.unpack_from("<I", original, 0)[0] == len(original), "not a resource file"
    keep = max(64, 8 + struct.unpack_from("<I", original, 8)[0] + 12 * struct.unpack_from("<I", original, 12)[0])
    return original[:keep] + garbage(len(original) - keep, seed)


def garbage(n, seed):
    rng = random.Random(seed)
    return bytes(rng.getrandbits(8) for _ in range(n))


def flipped(data, seed):
    """Every 4096th byte inverted: same length, wrong CRC and MD5."""
    out = bytearray(data)
    for i in range(seed % 4096, len(out), 4096):
        out[i] ^= 0xFF
    return bytes(out)


def body_flipped(original, seed):
    """Header and block table intact, then about 64 bytes spread through the blocks inverted: the resource opens and
    decodes partly, as a file damaged in transit or built for another game version might."""
    keep = max(64, 8 + struct.unpack_from("<I", original, 8)[0] + 12 * struct.unpack_from("<I", original, 12)[0])
    out = bytearray(original)
    stride = max(64, (len(out) - keep) // 64)
    for i in range(keep + seed % stride, len(out), stride):
        out[i] ^= 0xFF
    return bytes(out)


def build(game, mod):
    """Returns ({"dir": ..., "000"?: ...}, what it is)."""
    pak = Path(game) / "game/citadel/pak01_dir.vpk"
    real = lambda rel: vpk.read(pak, rel)  # noqa: E731
    if mod == "vpk-garbage":
        return {"dir": garbage(65536, 1)}, "64 KiB of random bytes as the directory file"
    if mod == "vpk-truncated":
        d = vpk.build_set({HEROES: real(HEROES)})["dir"]
        return {"dir": d[:40]}, f"a VPK holding {HEROES}, cut to its first 40 bytes: the tree ends mid-entry"
    if mod == "vpk-tree-scrambled":
        d = vpk.build_set({HEROES: real(HEROES)})["dir"]
        tree = struct.unpack_from("<I", d, 8)[0]
        return {"dir": d[:28] + garbage(tree, 8) + d[28 + tree:]}, f"a VPK holding {HEROES} with header intact and its {tree}-byte tree random"
    if mod == "vpk-payload-short":
        d = vpk.build_set({HEROES: real(HEROES)})["dir"]
        return {"dir": d[:len(d) // 2]}, f"a VPK whose tree names {HEROES} after it, cut in half: the payload is short"
    if mod == "payload-crc-bad":
        b = real(HEROES)
        d = vpk.build_set({HEROES: b})["dir"]
        return {"dir": d[:len(d) - len(b)] + flipped(b, 9)}, f"a whole VPK holding {HEROES}, the payload's bytes flipped: CRC32 no longer matches"
    if mod.startswith("chunk-"):
        b = real(HEROES)
        s = vpk.build_set({HEROES: b}, chunked=True)
        what = {"chunk-ok": "a correct two-file set (control)",
                "chunk-missing": "the directory file alone: its _000 chunk is absent",
                "chunk-truncated": "the _000 chunk cut to half its length",
                "chunk-crc-bad": "the _000 chunk full length with bytes flipped: CRC32 and MD5 no longer match",
                "chunk-md5-bad": "the data intact, the archive MD5 section's digest wrong"}[mod]
        if mod == "chunk-missing":
            del s["000"]
        elif mod == "chunk-truncated":
            s["000"] = s["000"][:len(s["000"]) // 2]
        elif mod == "chunk-crc-bad":
            s["000"] = flipped(s["000"], 10)
        elif mod == "chunk-md5-bad":
            d = bytearray(s["dir"])
            tree = struct.unpack_from("<I", d, 8)[0]
            at = 28 + tree + 12
            d[at:at + 16] = bytes(16)
            s["dir"] = bytes(d)
        return s, f"{HEROES} in a chunked set: {what}"
    if mod == "panorama-garbage-lash-marker":
        files = {HUD: garbage(len(real(HUD)), 4), LASH: garbage(len(real(LASH)), 2)}
        return vpk.build_set(files), f"{HUD} broken (crashes at boot if it wins) and {LASH} broken (logs an error at hero select, does not crash)"
    sources = {"model-intact": (LASH, lambda b: b),
               "panorama-intact": (HUD, lambda b: b),
               "model-flipped": (LASH, lambda b: body_flipped(b, 11)),
               "skeleton-flipped": (SKELETON, lambda b: body_flipped(b, 12)),
               "animgraph-flipped": (ANIMGRAPH, lambda b: body_flipped(b, 13)),
               "material-flipped": (MATERIAL, lambda b: body_flipped(b, 14)),
               "vdata-flipped": (HEROES, lambda b: flipped(b, 10)),
               "model-garbage": (LASH, lambda b: garbage(len(b), 2)),
               "model-scrambled": (LASH, lambda b: scrambled(b, 3)),
               "model-truncated": (LASH, lambda b: b[:len(b) // 3]),
               "panorama-garbage": (HUD, lambda b: garbage(len(b), 4)),
               "panorama-scrambled": (HUD, lambda b: scrambled(b, 5)),
               "vdata-garbage": (HEROES, lambda b: garbage(len(b), 6)),
               "vdata-scrambled": (HEROES, lambda b: scrambled(b, 7))}
    rel, make = sources[mod]
    payload = make(real(rel))
    return vpk.build_set({rel: payload}), f"a well-formed VPK whose {rel} is {mod.split('-')[1]} ({len(payload)} bytes)"


MODS = ("vpk-garbage", "vpk-truncated", "vpk-tree-scrambled", "vpk-payload-short", "payload-crc-bad",
        "chunk-ok", "chunk-missing", "chunk-truncated", "chunk-crc-bad", "chunk-md5-bad",
        "panorama-intact", "panorama-garbage-lash-marker", "model-intact", "model-flipped", "skeleton-flipped", "animgraph-flipped", "material-flipped", "vdata-flipped",
        "model-garbage", "model-scrambled", "model-truncated", "panorama-garbage", "panorama-scrambled", "vdata-garbage", "vdata-scrambled")


def plant(addons, mod_set, slot, written):
    """Writes the set as addons/pak<slot>_dir.vpk (+ _000.vpk), adding each path to `written` before its write starts."""
    paths = {part: addons / f"pak{slot:02d}_{part}.vpk" for part in mod_set}
    for path in paths.values():
        if path.exists():
            raise SystemExit(f"{path} exists; crashlab plants only into an empty slot")
    addons.mkdir(exist_ok=True)
    for part, path in paths.items():
        written.append(path)
        path.write_bytes(mod_set[part])
    return written


if __name__ == "__main__":
    s, what = build(sys.argv[1], sys.argv[2])
    out = Path(sys.argv[3])
    out.mkdir(parents=True, exist_ok=True)
    print(what, plant(out, s, int(sys.argv[4]) if len(sys.argv) > 4 else 11, []))
