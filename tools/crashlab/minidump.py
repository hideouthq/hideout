"""Reads what a crash handler wrote into a Windows minidump: the exception, the faulting module, the comment Valve's
handler adds, handle names, thread names, and resource or addon paths anywhere in the captured memory.

python3 -I minidump.py <file.mdmp> [--json]
"""
import json
import re
import struct
import sys
from pathlib import Path

STREAMS = {3: "ThreadList", 4: "ModuleList", 5: "MemoryList", 6: "Exception", 7: "SystemInfo", 9: "Memory64List",
           10: "CommentA", 11: "CommentW", 12: "HandleData", 15: "MiscInfo", 16: "MemoryInfoList", 21: "SystemMemoryInfo",
           22: "ProcessVmCounters", 24: "ThreadNames", 0x47670001: "BreakpadInfo", 0x47670002: "AssertionInfo"}

CODES = {0xC0000005: "EXCEPTION_ACCESS_VIOLATION", 0xC0000409: "STATUS_STACK_BUFFER_OVERRUN (fail fast)",
         0x80000003: "EXCEPTION_BREAKPOINT", 0xC00000FD: "EXCEPTION_STACK_OVERFLOW", 0xE06D7363: "C++ exception",
         0xC0000374: "STATUS_HEAP_CORRUPTION", 0x40010005: "DBG_CONTROL_C", 0xC000001D: "EXCEPTION_ILLEGAL_INSTRUCTION",
         0x80000101: "wine assertion (SIGABRT)"}

# Paths that point at a mod or the asset being loaded. Account names and Steam ids never match these.
EVIDENCE = re.compile(rb"(?:[A-Za-z]:[\\/][^\0\r\n\"<>|]{0,200})?(?:citadel[\\/](?:addons|hideout_[a-z0-9_]+)[\\/][^\0\r\n\"<>|]{1,120}"
                      rb"|(?:models|materials|particles|panorama|scripts|sounds|soundevents|maps|shaders)/[A-Za-z0-9_./-]{3,160}"
                      rb"\.(?:vmdl_c|vmat_c|vtex_c|vpcf_c|vxml_c|vcss_c|vjs_c|vts_c|vdata_c|vsndevts_c|vsnd_c|vmap_c|vpk|vfx_c|vsvg_c|vnmskel_c|vnmgraph_c|vmesh_c|vanim_c))")


def utf16(data, rva):
    n = struct.unpack_from("<I", data, rva)[0]
    return data[rva + 4:rva + 4 + n].decode("utf-16-le", "replace")


def parse(path):
    data = Path(path).read_bytes()
    sig, version, count, dir_rva, _, stamp, flags = struct.unpack_from("<IIIIIIQ", data)
    if sig != 0x504D444D:
        raise ValueError(f"{path}: not a minidump")
    out = {"file": Path(path).name, "bytes": len(data), "timestamp": stamp, "flags": hex(flags), "streams": []}
    modules, exc = [], None
    for k in range(count):
        kind, size, rva = struct.unpack_from("<III", data, dir_rva + 12 * k)
        out["streams"].append({"type": kind, "name": STREAMS.get(kind, f"0x{kind:x}"), "size": size})
        if kind == 4:
            n = struct.unpack_from("<I", data, rva)[0]
            for m in range(n):
                base, msize, _, mstamp, name_rva = struct.unpack_from("<QIIII", data, rva + 4 + 108 * m)
                modules.append({"base": base, "size": msize, "name": utf16(data, name_rva)})
        elif kind == 6:
            tid, _, code, eflags, _, addr, nparams = struct.unpack_from("<IIIIQQI", data, rva)
            params = struct.unpack_from(f"<{min(nparams, 15)}Q", data, rva + 40)
            exc = {"thread": tid, "code": f"0x{code:08X}", "meaning": CODES.get(code, ""), "address": f"0x{addr:X}",
                   "params": [f"0x{p:X}" for p in params]}
        elif kind == 10:
            out["comment"] = data[rva:rva + size].split(b"\0")[0].decode("utf-8", "replace")
        elif kind == 11:
            out["comment_w"] = data[rva:rva + size].decode("utf-16-le", "replace").split("\0")[0]
        elif kind == 15:
            fields = struct.unpack_from("<IIIIII", data, rva)
            out["misc"] = {"size": fields[0], "flags": hex(fields[1]), "pid": fields[2], "process_create_time": fields[3],
                           "user_time": fields[4], "kernel_time": fields[5]}
        elif kind == 12:
            hdr, desc, n = struct.unpack_from("<III", data, rva)
            names = []
            for h in range(n):
                type_rva, obj_rva = struct.unpack_from("<II", data, rva + hdr + desc * h + 8)
                if obj_rva:
                    names.append(utf16(data, obj_rva))
            out["handles"] = sorted({x for x in names if x})
        elif kind == 24:
            n = struct.unpack_from("<I", data, rva)[0]
            out["thread_names"] = [utf16(data, struct.unpack_from("<IQ", data, rva + 4 + 12 * t)[1]) for t in range(n)]
    if exc:
        addr = int(exc["address"], 16)
        hit = next((m for m in modules if m["base"] <= addr < m["base"] + m["size"]), None)
        exc["module"] = f"{Path(hit['name'].replace(chr(92), '/')).name}+0x{addr - hit['base']:X}" if hit else "(no module)"
        out["exception"] = exc
    out["modules"] = len(modules)
    out["module_names"] = sorted({Path(m["name"].replace("\\", "/")).name.lower() for m in modules})
    ascii_hits = {m.decode("latin-1") for m in EVIDENCE.findall(data)}
    wide = data.decode("utf-16-le", "replace").encode("latin-1", "replace") if len(data) % 2 == 0 else b""
    wide_hits = {m.decode("latin-1") for m in EVIDENCE.findall(wide)}
    out["paths_in_memory"] = sorted(ascii_hits | wide_hits)[:400]
    return out


if __name__ == "__main__":
    info = parse(sys.argv[1])
    if "--json" in sys.argv:
        print(json.dumps(info, indent=1))
    else:
        for key in ("file", "bytes", "exception", "misc", "comment", "comment_w"):
            if key in info:
                print(f"{key}: {info[key]}")
        print("streams:", ", ".join(s["name"] for s in info["streams"]))
        print(f"modules: {info['modules']}; handles: {len(info.get('handles', []))}; paths in memory: {len(info['paths_in_memory'])}")
        for p in info["paths_in_memory"][:60]:
            print("  ", p)
