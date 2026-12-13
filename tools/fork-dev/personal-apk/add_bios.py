"""Copy an APK's entries (dropping its signing block) and add BIOS files
under assets/bios/, lowercase names. Output is unaligned and unsigned.

Optionally also adds assets/personal/cloud.json (the Cloud Saves preset: server
address, user and optional password: personal APK only, never published) from --cloud-json FILE. The file is checked
first: https address (http only to loopback), a user; a password key is allowed.

Usage: python3 add_bios.py [--cloud-json FILE] <in.apk> <out.apk> <bios file>...
"""
import json
import os
import sys
import zipfile


def check_cloud_json(path):
    with open(path, "rb") as f:
        data = json.loads(f.read().decode("utf-8"))
    url = str(data.get("url", "")).strip()
    user = str(data.get("user", "")).strip()
    if not user or not url:
        sys.exit("cloud.json needs url and user")
    low = url.lower()
    loop = low.startswith(("http://127.", "http://localhost", "http://[::1]"))
    if not (low.startswith("https://") or loop):
        sys.exit("cloud.json url must be https:// (or http:// to this device)")
    if "@" in url.split("//", 1)[-1].split("/", 1)[0]:
        sys.exit("cloud.json url must not contain a user or password")
    if str(data.get("password", "")):
        print("note: cloud.json carries a password; it will be readable inside this APK (personal use only)")
    print("cloud.json ok for", url.split("//", 1)[-1].split("/", 1)[0])


def main(src, dst, files, cloud_json=None):
    with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, "w") as zout:
        names = set()
        for info in zin.infolist():
            if info.filename.startswith("assets/bios/") or (cloud_json and info.filename == "assets/personal/cloud.json"):
                continue
            data = zin.read(info)
            out = zipfile.ZipInfo(info.filename, info.date_time)
            out.compress_type = info.compress_type
            out.external_attr = info.external_attr
            out.create_system = info.create_system
            zout.writestr(out, data)
            names.add(info.filename)
        for path in files:
            name = "assets/bios/" + os.path.basename(path).lower()
            assert name not in names, name
            info = zipfile.ZipInfo(name, (2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            zout.writestr(info, open(path, "rb").read(), compresslevel=9)
            names.add(name)
            print("added", name)
        if cloud_json:
            info = zipfile.ZipInfo("assets/personal/cloud.json", (2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            zout.writestr(info, open(cloud_json, "rb").read(), compresslevel=9)
            print("added assets/personal/cloud.json")


if __name__ == "__main__":
    args = sys.argv[1:]
    cloud = None
    if args and args[0] == "--cloud-json":
        cloud = args[1]
        args = args[2:]
        check_cloud_json(cloud)
    main(args[0], args[1], args[2:], cloud)
