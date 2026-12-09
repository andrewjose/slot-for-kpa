"""Re-stamp an APK's versionCode and versionName without rebuilding it.

Usage:
  python3 restamp_apk.py <in.apk> <out.apk> --code N --name "3.0.5 (rollback from 3.0.7)"
  python3 restamp_apk.py --show <in.apk>

Only AndroidManifest.xml changes (binary XML): the versionCode attribute's
integer is overwritten in place, and versionName is pointed at a NEW string
appended to the manifest's string pool (so no other attribute that happens to
share the old string is touched). Every other entry is copied byte for byte
with its compression method. The output carries NO signature (the old v2/v3
block is dropped with the central-directory rewrite, any v1 META-INF entries
are skipped): zipalign it, then sign it with the same key as the original,
exactly as .github/workflows/rollback-apk.yml does.

Pure standard library; nothing to install.
"""
import argparse
import struct
import sys
import zipfile

RES_XML = 0x0003
RES_STRING_POOL = 0x0001
RES_XML_START_ELEMENT = 0x0102
TYPE_STRING = 0x03
TYPE_INT_DEC = 0x10
UTF8_FLAG = 0x100


def _read_pool(data, off):
    """Return (strings as raw entry bytes, flags, chunk end)."""
    ctype, hsize, size, count, styles, flags, strings_start, styles_start = \
        struct.unpack_from("<HHIIIIII", data, off)
    assert ctype == RES_STRING_POOL, "string pool expected"
    if styles:
        raise ValueError("manifest string pool has styles: not supported")
    offsets = struct.unpack_from("<%dI" % count, data, off + hsize)
    base = off + strings_start
    end = off + size
    ordered = sorted(set(offsets)) + [end - base]
    entries = []
    for o in offsets:
        nxt = ordered[ordered.index(o) + 1]
        entries.append(bytes(data[base + o: base + nxt]))
    return entries, flags, end


def _decode(entry, flags):
    if flags & UTF8_FLAG:
        i = 0
        n = entry[i]
        i += 2 if n & 0x80 else 1          # skip char length
        n = entry[i]
        if n & 0x80:
            n = ((n & 0x7F) << 8) | entry[i + 1]
            i += 2
        else:
            i += 1
        return entry[i:i + n].decode("utf-8", "replace")
    n = struct.unpack_from("<H", entry, 0)[0]
    i = 2
    if n & 0x8000:
        n = ((n & 0x7FFF) << 16) | struct.unpack_from("<H", entry, 2)[0]
        i = 4
    return entry[i:i + 2 * n].decode("utf-16-le", "replace")


def _encode(text, flags):
    if flags & UTF8_FLAG:
        raw = text.encode("utf-8")
        def length(v):
            return bytes([v]) if v < 0x80 else bytes([0x80 | (v >> 8), v & 0xFF])
        return length(len(text)) + length(len(raw)) + raw + b"\0"
    units = text.encode("utf-16-le")
    n = len(text.encode("utf-16-le")) // 2
    head = struct.pack("<H", n) if n < 0x8000 else \
        struct.pack("<HH", 0x8000 | (n >> 16), n & 0xFFFF)
    return head + units + b"\0\0"


def _build_pool(entries, flags):
    body = b"".join(entries)
    offsets, pos = [], 0
    for e in entries:
        offsets.append(pos)
        pos += len(e)
    pad = (-len(body)) % 4
    body += b"\0" * pad
    hsize = 28
    strings_start = hsize + 4 * len(entries)
    size = strings_start + len(body)
    head = struct.pack("<HHIIIIII", RES_STRING_POOL, hsize, size, len(entries), 0,
                       flags, strings_start, 0)
    return head + struct.pack("<%dI" % len(offsets), *offsets) + body


def _manifest_attrs(data, pool_end, strings, flags):
    """Yield (attr_offset, name) for the <manifest> element's attributes."""
    off = pool_end
    while off + 8 <= len(data):
        ctype, hsize, size = struct.unpack_from("<HHI", data, off)
        if size < 8:
            raise ValueError("corrupt chunk at %d" % off)
        if ctype == RES_XML_START_ELEMENT:
            name_idx = struct.unpack_from("<I", data, off + 20)[0]
            if _decode(strings[name_idx], flags) == "manifest":
                attr_start, attr_size, attr_count = struct.unpack_from("<HHH", data, off + 24)
                first = off + 16 + attr_start
                for k in range(attr_count):
                    a = first + k * attr_size
                    yield a, _decode(strings[struct.unpack_from("<I", data, a + 4)[0]], flags)
                return
        off += size
    raise ValueError("no <manifest> element")


def patch_manifest(data, code=None, name=None):
    """Return the manifest bytes with versionCode / versionName replaced."""
    data = bytearray(data)
    ctype, hsize, size = struct.unpack_from("<HHI", data, 0)
    assert ctype == RES_XML and size == len(data), "not a binary manifest"
    strings, flags, pool_end = _read_pool(data, hsize)
    new_idx = None
    if name is not None:
        strings.append(_encode(name, flags))
        new_idx = len(strings) - 1
    attrs = list(_manifest_attrs(data, pool_end, [e for e in strings], flags))
    seen = set()
    for a, attr_name in attrs:
        if attr_name == "versionCode" and code is not None:
            raw, vsize, res0, vtype, value = struct.unpack_from("<IHBBI", data, a + 8)
            assert vtype == TYPE_INT_DEC, "versionCode is not a plain integer"
            struct.pack_into("<I", data, a + 16, code)
            seen.add("code")
        elif attr_name == "versionName" and name is not None:
            raw, vsize, res0, vtype, value = struct.unpack_from("<IHBBI", data, a + 8)
            assert vtype == TYPE_STRING, "versionName is not a string"
            struct.pack_into("<I", data, a + 8, new_idx)    # raw value
            struct.pack_into("<I", data, a + 16, new_idx)   # typed value
            seen.add("name")
    want = ({"code"} if code is not None else set()) | ({"name"} if name is not None else set())
    if seen != want:
        raise ValueError("manifest lacks %s" % ", ".join(sorted(want - seen)))
    if name is None:
        return bytes(data)
    pool = _build_pool(strings, flags)
    out = bytearray(data[:hsize]) + pool + data[pool_end:]
    struct.pack_into("<I", out, 4, len(out))
    return bytes(out)


def read_version(data):
    """(versionCode, versionName) of a binary manifest."""
    ctype, hsize, size = struct.unpack_from("<HHI", data, 0)
    strings, flags, pool_end = _read_pool(data, hsize)
    code = name = None
    for a, attr_name in _manifest_attrs(data, pool_end, strings, flags):
        raw, vsize, res0, vtype, value = struct.unpack_from("<IHBBI", data, a + 8)
        if attr_name == "versionCode":
            code = value
        elif attr_name == "versionName":
            name = _decode(strings[value], flags)
    return code, name


def restamp(src, dst, code, name):
    with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, "w") as zout:
        for info in zin.infolist():
            fn = info.filename
            # The old signature: v1 files (none at minSdk 31) are dropped, the
            # v2/v3 block is outside the entries and does not survive a rewrite.
            if fn.startswith("META-INF/") and fn.upper().endswith((".SF", ".RSA", ".DSA", ".EC", ".MF")):
                continue
            payload = zin.read(info)
            if fn == "AndroidManifest.xml":
                payload = patch_manifest(payload, code, name)
            out = zipfile.ZipInfo(fn, info.date_time)
            out.compress_type = info.compress_type
            out.external_attr = info.external_attr
            out.create_system = info.create_system
            zout.writestr(out, payload)


def main(argv):
    p = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    p.add_argument("apk")
    p.add_argument("out", nargs="?")
    p.add_argument("--code", type=int)
    p.add_argument("--name")
    p.add_argument("--show", action="store_true")
    a = p.parse_args(argv)
    if a.show:
        with zipfile.ZipFile(a.apk) as z:
            print("versionCode=%s versionName=%r" % read_version(z.read("AndroidManifest.xml")))
        return 0
    if not a.out or a.code is None or not a.name:
        p.error("out, --code and --name are required")
    restamp(a.apk, a.out, a.code, a.name)
    with zipfile.ZipFile(a.out) as z:
        code, name = read_version(z.read("AndroidManifest.xml"))
    assert code == a.code and name == a.name, (code, name)
    print("re-stamped: versionCode=%d versionName=%r (unsigned: zipalign and sign next)" % (code, name))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
