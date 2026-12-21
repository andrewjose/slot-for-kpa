"""Sandbox tests for add_labels.py / add_bios.py --labels (fake APK, fake scans).

python3 -m unittest tools/fork-dev/personal-apk/test_add_labels.py -v
"""
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import add_labels  # noqa: E402
from PIL import Image  # noqa: E402


def png(w, h, color):
    b = io.BytesIO()
    Image.new("RGB", (w, h), color).save(b, "PNG")
    return b.getvalue()


def scan_dir(root):
    files = {"WonderSwan/A.label.png": png(1200, 400, (200, 30, 30)),
             "WonderSwanColor/B.label.png": png(300, 100, (30, 200, 30)),
             "NeoGeoPocketColor/C.label.png": png(486, 261, (30, 30, 200)),
             "NeoGeo/mslug.box-2D.png": png(496, 680, (9, 9, 9)),
             "WonderSwan/D.cart2d.png": png(300, 300, (1, 1, 1))}
    for rel, data in files.items():
        p = os.path.join(root, *rel.split("/"))
        os.makedirs(os.path.dirname(p), exist_ok=True)
        open(p, "wb").write(data)
    manifest = {
        "dat:wonderswan/A.ws": {"status": "saved", "kind": "label", "crc": "0a1b2c3d", "file": "WonderSwan\\A.label.png"},
        "dat:wonderswancolor/B.wsc": {"status": "saved", "kind": "label", "crc": "11223344", "file": "WonderSwanColor/B.label.png"},
        "dat:ngpc/C.ngc": {"status": "saved", "kind": "label", "crc": "AABBCCDD", "file": "NeoGeoPocketColor\\C.label.png"},
        "dat:wonderswan/D.ws": {"status": "saved", "kind": "cart2d", "crc": "55555555", "file": "WonderSwan\\D.cart2d.png"},
        "dat:wonderswan/E.ws": {"status": "miss", "crc": "66666666"},
        "set:mslug": {"status": "saved", "via": "set", "files": {"box-2D": "NeoGeo/mslug.box-2D.png"}},
    }
    json.dump(manifest, open(os.path.join(root, "manifest.json"), "w"))


class T(unittest.TestCase):
    def test_packs_only_real_labels_resized(self):
        with tempfile.TemporaryDirectory() as d:
            scan_dir(d)
            entries, version = add_labels.load(d)
            self.assertEqual(sorted(entries), [
                "assets/personal/labels/ngp/AABBCCDD.webp",
                "assets/personal/labels/ws/0A1B2C3D.webp",
                "assets/personal/labels/ws/11223344.webp"])
            big = Image.open(io.BytesIO(entries["assets/personal/labels/ws/0A1B2C3D.webp"]))
            self.assertEqual(max(big.size), add_labels.MAX_SIDE)
            self.assertAlmostEqual(big.size[0] / big.size[1], 3.0, delta=0.05)
            small = Image.open(io.BytesIO(entries["assets/personal/labels/ws/11223344.webp"]))
            self.assertEqual(small.size, (300, 100))  # never enlarged
            self.assertEqual(len(version), 12)
            self.assertEqual(version, add_labels.load(d)[1])  # stable

    def test_unsafe_manifest_path_refused(self):
        with tempfile.TemporaryDirectory() as d:
            scan_dir(d)
            m = json.load(open(os.path.join(d, "manifest.json")))
            m["dat:x"] = {"status": "saved", "kind": "label", "crc": "01010101", "file": "WonderSwan/../../../etc/passwd"}
            json.dump(m, open(os.path.join(d, "manifest.json"), "w"))
            with self.assertRaises(add_labels.LabelError):
                add_labels.load(d)

    def test_nothing_to_pack_is_an_error(self):
        with tempfile.TemporaryDirectory() as d:
            json.dump({}, open(os.path.join(d, "manifest.json"), "w"))
            with self.assertRaises(add_labels.LabelError):
                add_labels.load(d)

    def test_add_bios_labels_replaces_an_older_set(self):
        with tempfile.TemporaryDirectory() as d:
            scan_dir(d)
            apk = os.path.join(d, "in.apk")
            with zipfile.ZipFile(apk, "w") as z:
                z.writestr("classes.dex", b"dex")
                z.writestr("assets/personal/labels/ws/DEADBEEF.webp", b"old")
                z.writestr("assets/personal/labels/version.txt", b"old")
            bios = os.path.join(d, "bios.bin")
            open(bios, "wb").write(b"x")
            out = os.path.join(d, "out.apk")
            r = subprocess.run([sys.executable, "-I", os.path.join(HERE, "add_bios.py"), "--labels", d, apk, out, bios],
                               capture_output=True, text=True)
            self.assertEqual(r.returncode, 0, r.stderr)
            with zipfile.ZipFile(out) as z:
                names = z.namelist()
                self.assertNotIn("assets/personal/labels/ws/DEADBEEF.webp", names)
                self.assertEqual(sum(n.endswith(".webp") for n in names), 3)
                self.assertEqual(len(z.read("assets/personal/labels/version.txt")), 12)
                self.assertTrue(all(i.compress_type == zipfile.ZIP_STORED for i in z.infolist()
                                    if i.filename.startswith("assets/personal/labels/")))
                self.assertIn("assets/bios/bios.bin", names)


if __name__ == "__main__":
    unittest.main()
