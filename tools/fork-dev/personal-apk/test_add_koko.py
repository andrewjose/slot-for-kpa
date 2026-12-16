"""Sandbox tests for add_koko.py / add_bios.py --koko (fake APK, fake bundle).

python3 -m unittest tools/fork-dev/personal-apk/test_add_koko.py -v
"""
import hashlib
import json
import os
import subprocess
import sys
import tempfile
import unittest
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import add_koko  # noqa: E402

PNG = b"\x89PNG\r\n\x1a\n" + b"\x00" * 64


def sha(b):
    return hashlib.sha256(b).hexdigest()


def write(root, rel, data):
    p = os.path.join(root, *rel.split("/"))
    os.makedirs(os.path.dirname(p), exist_ok=True)
    with open(p, "wb") as f:
        f.write(data)


def make_bundle(root, extra=None, with_manifest=True):
    files = {"glsl/std/a.frag.glsl": b"#version 300 es\nvoid main(){}\n" * 50,
             "glsl/std/a.vert.glsl": b"#version 300 es\n",
             "glsl/nolastfb/a.frag.glsl": b"#version 300 es\n// nolast\n",
             "img/tex.png": PNG}
    files.update(extra or {})
    entries = []
    for rel, data in files.items():
        write(root, rel, data)
        entries.append({"path": rel, "bytes": len(data), "sha256": sha(data)})
    write(root, "LICENSE", b"GPL-3.0 text")
    write(root, "NOTICE.txt", b"notice")
    write(root, "src/shaders-ng/a.slang", b"slang source")
    m = {"schema": 1, "bundle_id": "koko-test-conv1", "files": entries, "sha256": add_koko.top_sha(entries)}
    if with_manifest:
        write(root, "manifest.json", json.dumps(m).encode())
    return m


def make_apk(path, extra=()):
    with zipfile.ZipFile(path, "w") as z:
        z.writestr("AndroidManifest.xml", b"manifest")
        z.writestr("classes.dex", b"dex")
        for n in extra:
            z.writestr(n, b"old")


class AddKokoTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.bundle = os.path.join(self.tmp.name, "bundle")
        self.apk = os.path.join(self.tmp.name, "in.apk")
        self.out = os.path.join(self.tmp.name, "out.apk")
        make_apk(self.apk)

    def run_cli(self, *args):
        return subprocess.run([sys.executable, "-I", *args], capture_output=True, text=True)

    def test_injects_all_files_once(self):
        make_bundle(self.bundle)
        r = self.run_cli(os.path.join(HERE, "add_koko.py"), self.apk, self.out, self.bundle)
        self.assertEqual(r.returncode, 0, r.stderr)
        with zipfile.ZipFile(self.out) as z:
            names = z.namelist()
            self.assertEqual(len(names), len(set(names)))
            for n in ("assets/shaders/koko/manifest.json", "assets/shaders/koko/LICENSE",
                      "assets/shaders/koko/NOTICE.txt", "assets/shaders/koko/glsl/std/a.frag.glsl",
                      "assets/shaders/koko/glsl/nolastfb/a.frag.glsl", "assets/shaders/koko/src/shaders-ng/a.slang",
                      "AndroidManifest.xml", "classes.dex"):
                self.assertIn(n, names)
            self.assertEqual(z.getinfo("assets/shaders/koko/img/tex.png").compress_type, zipfile.ZIP_STORED)
            self.assertEqual(z.getinfo("assets/shaders/koko/glsl/std/a.frag.glsl").compress_type, zipfile.ZIP_DEFLATED)
            self.assertEqual(z.read("assets/shaders/koko/img/tex.png"), PNG)
            self.assertEqual(z.testzip(), None)

    def test_refuses_bundle_without_manifest(self):
        make_bundle(self.bundle, with_manifest=False)
        r = self.run_cli(os.path.join(HERE, "add_koko.py"), self.apk, self.out, self.bundle)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("manifest.json", r.stderr)
        self.assertFalse(os.path.exists(self.out))

    def test_refuses_missing_licence(self):
        make_bundle(self.bundle)
        os.remove(os.path.join(self.bundle, "NOTICE.txt"))
        r = self.run_cli(os.path.join(HERE, "add_koko.py"), self.apk, self.out, self.bundle)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("NOTICE.txt", r.stderr)

    def test_bad_sha_exits_nonzero(self):
        make_bundle(self.bundle)
        write(self.bundle, "glsl/std/a.vert.glsl", b"tampered")
        r = self.run_cli(os.path.join(HERE, "add_koko.py"), self.apk, self.out, self.bundle)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("mismatch", r.stderr)

    def test_bad_top_sha_exits_nonzero(self):
        m = make_bundle(self.bundle)
        m["sha256"] = "0" * 64
        write(self.bundle, "manifest.json", json.dumps(m).encode())
        r = self.run_cli(os.path.join(HERE, "add_koko.py"), self.apk, self.out, self.bundle)
        self.assertNotEqual(r.returncode, 0)

    def test_wrong_schema_refused(self):
        m = make_bundle(self.bundle)
        m["schema"] = 2
        write(self.bundle, "manifest.json", json.dumps(m).encode())
        self.assertNotEqual(self.run_cli(os.path.join(HERE, "add_koko.py"), self.apk, self.out, self.bundle).returncode, 0)

    def test_duimon_and_escaping_paths_refused(self):
        for bad in ("img/Duimon/x.png", "../evil.glsl", "/abs.glsl"):
            with self.subTest(bad=bad):
                b = os.path.join(self.tmp.name, "b-" + str(abs(hash(bad))))
                m = make_bundle(b)
                data = b"x"
                m["files"].append({"path": bad, "bytes": 1, "sha256": sha(data)})
                m["sha256"] = add_koko.top_sha(m["files"])
                write(b, "manifest.json", json.dumps(m).encode())
                with self.assertRaises(add_koko.BundleError):
                    add_koko.load_bundle(b)

    def test_reinject_replaces_old_koko(self):
        make_bundle(self.bundle)
        make_apk(self.apk, extra=["assets/shaders/koko/old-only.glsl", "assets/shaders/koko/manifest.json"])
        r = self.run_cli(os.path.join(HERE, "add_koko.py"), self.apk, self.out, self.bundle)
        self.assertEqual(r.returncode, 0, r.stderr)
        with zipfile.ZipFile(self.out) as z:
            names = z.namelist()
            self.assertNotIn("assets/shaders/koko/old-only.glsl", names)
            self.assertEqual(names.count("assets/shaders/koko/manifest.json"), 1)
            self.assertNotEqual(z.read("assets/shaders/koko/manifest.json"), b"old")

    def test_add_bios_koko_one_rewrite(self):
        make_bundle(self.bundle)
        bios = os.path.join(self.tmp.name, "SCPH5501.BIN")
        with open(bios, "wb") as f:
            f.write(b"b" * 16)
        r = self.run_cli(os.path.join(HERE, "add_bios.py"), "--koko", self.bundle, self.apk, self.out, bios)
        self.assertEqual(r.returncode, 0, r.stderr)
        with zipfile.ZipFile(self.out) as z:
            names = z.namelist()
            self.assertEqual(len(names), len(set(names)))
            self.assertIn("assets/bios/scph5501.bin", names)
            self.assertIn("assets/shaders/koko/manifest.json", names)
        print("\n".join(n for n in names if "shaders" in n or "bios" in n))

    def test_add_bios_without_koko_unchanged(self):
        bios = os.path.join(self.tmp.name, "gba_bios.bin")
        with open(bios, "wb") as f:
            f.write(b"b")
        r = self.run_cli(os.path.join(HERE, "add_bios.py"), self.apk, self.out, bios)
        self.assertEqual(r.returncode, 0, r.stderr)
        with zipfile.ZipFile(self.out) as z:
            self.assertFalse([n for n in z.namelist() if "shaders" in n])

    def test_add_bios_bad_bundle_writes_nothing(self):
        make_bundle(self.bundle, with_manifest=False)
        bios = os.path.join(self.tmp.name, "gba_bios.bin")
        with open(bios, "wb") as f:
            f.write(b"b")
        r = self.run_cli(os.path.join(HERE, "add_bios.py"), "--koko", self.bundle, self.apk, self.out, bios)
        self.assertNotEqual(r.returncode, 0)
        self.assertFalse(os.path.exists(self.out))


if __name__ == "__main__":
    unittest.main()
