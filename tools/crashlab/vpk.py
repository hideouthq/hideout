"""Just enough of Valve's VPK v2 to list a game directory file and to write single-file mod sets."""
import struct
import sys
import zlib
from pathlib import Path

SIGNATURE = 0x55AA1234
EMBEDDED = 0x7FFF


def entries(path):
    """Yields (path, crc, archive_index, offset, length) for every file the directory names."""
    data = Path(path).read_bytes()
    sig, version, tree_size = struct.unpack_from("<3I", data)
    if sig != SIGNATURE or version not in (1, 2):
        raise ValueError(f"{path}: not a VPK v1/v2 directory")
    i = 12 if version == 1 else 28

    def cstr():
        nonlocal i
        end = data.index(b"\0", i)
        s = data[i:end].decode("utf-8", "replace")
        i = end + 1
        return s

    while ext := cstr():
        while folder := cstr():
            while name := cstr():
                crc, preload, archive, offset, length, _ = struct.unpack_from("<IHHIIH", data, i)
                i += 18 + preload
                rel = f"{name}.{ext}" if folder == " " else f"{folder}/{name}.{ext}"
                yield rel, crc, archive, offset, length


def read(dir_path, rel):
    """The bytes of one file in a game VPK set, from its chunk archive."""
    dir_path = Path(dir_path)
    for name, _, archive, offset, length in entries(dir_path):
        if name == rel:
            if archive == EMBEDDED:
                raise ValueError("embedded payloads are not needed here")
            chunk = dir_path.with_name(dir_path.name.replace("_dir.vpk", f"_{archive:03d}.vpk"))
            with open(chunk, "rb") as f:
                f.seek(offset)
                return f.read(length)
    raise KeyError(rel)


def build_set(files, chunked=False):
    """A v2 set as the vpk tool writes one: {"dir": directory bytes} with payloads after the tree, or with chunked=True,
    payloads in {"000": chunk bytes} and the archive and other MD5 sections filled in."""
    import hashlib
    tree, blob = bytearray(), bytearray()
    by_ext = {}
    for rel, payload in sorted(files.items()):
        folder, _, leaf = rel.rpartition("/")
        name, _, ext = leaf.rpartition(".")
        by_ext.setdefault(ext, {}).setdefault(folder or " ", []).append((name, payload))
    for ext, folders in by_ext.items():
        tree += ext.encode() + b"\0"
        for folder, items in folders.items():
            tree += folder.encode() + b"\0"
            for name, payload in items:
                tree += name.encode() + b"\0" + struct.pack("<IHHIIH", zlib.crc32(payload), 0, 0 if chunked else EMBEDDED, len(blob), len(payload), 0xFFFF)
                blob += payload
            tree += b"\0"
        tree += b"\0"
    tree += b"\0"
    if not chunked:
        return {"dir": struct.pack("<7I", SIGNATURE, 2, len(tree), len(blob), 0, 0, 0) + bytes(tree) + bytes(blob)}
    archive_md5 = struct.pack("<III", 0, 0, len(blob)) + hashlib.md5(blob).digest()
    header = struct.pack("<7I", SIGNATURE, 2, len(tree), 0, len(archive_md5), 48, 0)
    other = hashlib.md5(tree).digest() + hashlib.md5(archive_md5).digest()
    other += hashlib.md5(header + bytes(tree) + archive_md5 + other).digest()
    return {"dir": header + bytes(tree) + archive_md5 + other, "000": bytes(blob)}


if __name__ == "__main__":
    for rel, *_ in entries(sys.argv[1]):
        if len(sys.argv) < 3 or sys.argv[2] in rel:
            print(rel)
