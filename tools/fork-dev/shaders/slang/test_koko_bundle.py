"""Tests for the koko converter / manifest / reference renderer (docs/koko-runner-plan.md 5.2).

  KOKO_SRC=/path/to/koko-aio-slang python3 -m unittest test_koko_bundle -v      (from this directory)

The koko tests build a bundle into a temp dir from the clone and are skipped without KOKO_SRC (or without
glslangValidator/spirv-cross); GL tests also skip without an EGL ES 3 context. Pure unit tests always run.
Nothing koko-derived is written outside the temp dir.
"""
import glob
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import koko_manifest as km  # noqa: E402
import sig as sigmod  # noqa: E402

KOKO = os.environ.get("KOKO_SRC")
HAVE_TOOLS = shutil.which("glslangValidator") and shutil.which("spirv-cross")
REPO = os.path.normpath(os.path.join(HERE, "..", "..", "..", ".."))
MINI = os.path.join(REPO, "crates", "slot-gfx", "tests", "fixtures", "koko-mini")


def need_koko(cls):
    return unittest.skipUnless(KOKO and os.path.isdir(KOKO) and HAVE_TOOLS,
                               "set KOKO_SRC to a koko-aio-slang clone (and install glslang/spirv-cross)")(cls)


_ctx = None


def gl_context():
    """One surfaceless ES 3 context per process; None when unavailable."""
    global _ctx
    if _ctx is None:
        try:
            import gl_env
            gl_env.gles.context(3, 0)
            _ctx = True
        except Exception:  # noqa: BLE001
            _ctx = False
    return _ctx


class UnitNoKoko(unittest.TestCase):
    """Pure unit tests on tiny hand-written inputs."""

    def test_parameters_defaults_steps_headers(self):
        p = km.parse_parameters(['A "label a" 5.0 0.0 1.0 0.1', 'B "b b" 0.5 0.0 2.0', 'L " " 0 0 0 1',
                                 'A "dup" 0.1 0.0 1.0 0.1'])
        self.assertEqual(list(p), ["A", "B", "L"])
        self.assertEqual(p["A"]["default"], 1.0)               # clamped into [min, max]
        self.assertAlmostEqual(p["B"]["step"], 0.02)           # missing step -> (max-min)/100
        self.assertTrue(p["L"]["header"] and not p["A"]["header"])

    def test_std140_offsets(self):
        g = "layout(std140) uniform UBO\n{\n    highp mat4 MVP;\n    vec4 v;\n    float a;\n    uint b;\n    vec4 w;\n};\n"
        members, end = km.parse_ubo(g)
        self.assertEqual([(n, o) for _, n, o in members], [("MVP", 0), ("v", 64), ("a", 80), ("b", 84), ("w", 96)])
        self.assertEqual(end, 112)

    def test_wrap_and_semantics(self):
        self.assertEqual(km.WRAP_MAP["clamp_to_border"], "clamp_to_edge")
        al = {"in_glow_pass": 4}
        self.assertEqual(km.member_src("in_glow_passSize", al, {}, {}), {"semantic": "AliasSize", "pass": 4})
        self.assertEqual(km.member_src("in_glow_passFeedbackSize", al, {}, {}), {"semantic": "FeedbackSize", "pass": 4})
        self.assertEqual(km.member_src("lutSize", al, {"lut": {}}, {}), {"semantic": "LutSize", "lut": "lut"})
        self.assertIsNone(km.member_src("placeholder", al, {}, {}))
        with self.assertRaises(km.ManifestError):
            km.member_src("OriginalHistorySize3", al, {}, {})

    def test_sampler_state_rules(self):
        passes = [{"alias": "a", "filter": "linear", "wrap": "mirrored_repeat", "mipmap": False},
                  {"alias": "b", "filter": "nearest", "wrap": "repeat", "mipmap": True},
                  {"alias": "c", "filter": "linear", "wrap": "clamp_to_edge", "mipmap": False}]
        binds, fb, mip = km.build_binds(passes, {}, [["Source"], ["a", "bFeedback"], ["b", "Source"]])
        self.assertEqual(binds[1][0]["src"], {"kind": "PassOutput", "pass": 0})
        self.assertEqual((binds[1][0]["filter"], binds[1][0]["wrap"], binds[1][0]["mipmap"]), ("nearest", "repeat", True))
        self.assertEqual((binds[1][1]["filter"], binds[1][1]["wrap"], binds[1][1]["mipmap"]), ("nearest", "repeat", False))
        self.assertEqual((binds[2][0]["filter"], binds[2][0]["wrap"]), ("linear", "clamp_to_edge"))  # N+1 state
        self.assertEqual(fb, [False, True, False])
        self.assertEqual(mip, [True, False, False])

    def test_sig_shape_and_compare(self):
        import numpy as np
        a = np.zeros((48, 64, 3), np.uint8)
        a[:, 32:] = 200
        s = sigmod.sig(a)
        self.assertEqual((len(s["blocks"]), len(s["row_luma"]), len(s["col_luma"])), (768, 48, 64))
        b = a.copy()
        b[10:12, 5:7] = 1
        self.assertTrue(sigmod.within(sigmod.compare(s, sigmod.sig(b))))
        self.assertFalse(sigmod.within(sigmod.compare(s, sigmod.sig(np.full((48, 64, 3), 90, np.uint8)))))


class PrepareOut(unittest.TestCase):
    def setUp(self):
        import build_koko_bundle as b
        self.b = b
        self.tmp = tempfile.mkdtemp(prefix="koko-out-")
        self.addCleanup(shutil.rmtree, self.tmp, True)

    def test_force_removes_only_a_previous_bundle(self):
        out = os.path.join(self.tmp, "o")
        os.makedirs(out)
        open(os.path.join(out, "manifest.json"), "w").write("{}")
        self.b.prepare_out(out, True)
        self.assertEqual(os.listdir(out), [])

    def test_force_refuses_a_foreign_directory(self):
        out = os.path.join(self.tmp, "o")
        os.makedirs(out)
        open(os.path.join(out, "precious.txt"), "w").write("x")
        with self.assertRaises(km.ManifestError):
            self.b.prepare_out(out, True)
        self.assertTrue(os.path.exists(os.path.join(out, "precious.txt")))

    def test_nonempty_without_force_refused(self):
        out = os.path.join(self.tmp, "o")
        os.makedirs(out)
        open(os.path.join(out, "manifest.json"), "w").write("{}")
        with self.assertRaises(km.ManifestError):
            self.b.prepare_out(out, False)

    def test_inside_a_git_work_tree_refused(self):
        subprocess.run(["git", "init", "-q", self.tmp], check=True)
        for out in (os.path.join(self.tmp, "new"), os.path.join(self.tmp, "a", "b")):
            with self.assertRaises(km.ManifestError):
                self.b.prepare_out(out, True)
            self.assertFalse(os.path.exists(out))


@need_koko
class KokoBundle(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.mkdtemp(prefix="koko-test-")
        cls.out = os.path.join(cls.tmp, "bundle")
        r = subprocess.run([sys.executable, os.path.join(HERE, "build_koko_bundle.py"), "--koko", KOKO, "--out", cls.out,
                            "--expect-commit", ""], capture_output=True, text=True)
        if r.returncode:
            raise RuntimeError("bundle build failed: " + r.stderr[-2000:])
        cls.m = json.load(open(os.path.join(cls.out, "manifest.json")))

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.tmp, ignore_errors=True)

    def glsl(self, s="std"):
        for p in self.m["passes"]:
            for ext in ("vert", "frag"):
                yield p, ext, open(os.path.join(self.out, "glsl", s, p[ext])).read()

    def test_seventeen_passes_five_feedback(self):
        ps = self.m["passes"]
        self.assertEqual(len(ps), 17)
        self.assertEqual([p["index"] for p in ps], list(range(17)))
        self.assertEqual([p["index"] for p in ps if p["feedback"]], [0, 7, 14, 15, 16])
        self.assertEqual(self.m["requires"]["texture_units"], 15)

    def test_ubo_and_push_identical_in_all_stages(self):
        ref = None
        for s in self.m["glsl_sets"]:
            for p, ext, g in self.glsl(s):
                d = km.decl_text(g)
                ref = ref or d
                self.assertEqual(d, ref, f"{s}/{p['name']}.{ext}")
        members, end = km.parse_ubo(next(self.glsl())[2])
        self.assertEqual(end, self.m["ubo"]["size"])
        self.assertEqual([(n, o) for _, n, o in members], [(x["name"], x["offset"]) for x in self.m["ubo"]["members"]])

    def test_every_ubo_member_has_a_source(self):
        pids = {p["id"] for p in self.m["parameters"]}
        luts = {l["name"] for l in self.m["luts"]}
        for mem in self.m["ubo"]["members"] + self.m["push"]["members"]:
            src = mem["src"]
            self.assertEqual(len(src), len({k for k in ("semantic", "param", "constant") if k in src}) + ("pass" in src) + ("lut" in src))
            if "param" in src:
                self.assertIn(src["param"], pids)
            elif "semantic" in src:
                s = src["semantic"]
                self.assertTrue(s in km.SEMANTICS or s in ("AliasSize", "FeedbackSize", "LutSize"), s)
                if "pass" in src:
                    self.assertTrue(0 <= src["pass"] < 17)
                if "lut" in src:
                    self.assertIn(src["lut"], luts)
            else:
                self.assertIn("constant", src)

    def test_unmapped_constants_are_only_placeholder_and_leddrivestate(self):
        # plan 0.3: only `placeholder` and `LedDriveState` are fillers. The converter additionally found members whose
        # #pragma parameter exists only in a disabled plugin file (or nowhere): RetroArch leaves them 0 -> constants.
        un = set(self.m["unmapped_constants"])
        self.assertTrue({"placeholder", "LedDriveState"} <= un)
        plugin = set()
        for f in glob.glob(os.path.join(KOKO, "config", "plugins", "disabled", "*.txt")):
            with open(f, errors="replace") as fh:
                plugin |= set(re.findall(r"#pragma\s+parameter\s+(\w+)", fh.read()))
        active = {p["id"] for p in self.m["parameters"]}
        for n in un - {"placeholder", "LedDriveState"}:
            self.assertNotIn(n, active)                         # never shadows a live parameter
            kind = km.classify_constant(n, plugin)
            self.assertIn(kind, ("plugin", "legacy"))
        const_members = {m["name"] for m in self.m["ubo"]["members"] if "constant" in m["src"]}
        self.assertEqual(const_members, un)
        self.assertEqual(sorted(un - plugin), sorted(["placeholder", "LedDriveState"] + [n for n in un if km.classify_constant(n, plugin) == "legacy"]))

    def test_every_sampler_has_one_binding(self):
        for s in self.m["glsl_sets"]:
            for p, ext, g in self.glsl(s):
                names = re.findall(r"^uniform\s+(?:highp\s+)?sampler2D\s+(\w+);", g, re.M)
                binds = [b["name"] for b in p["samplers"]]
                self.assertEqual(len(binds), len(set(binds)), p["name"])
                for n in names:
                    self.assertEqual(binds.count(n), 1, f"{s}/{p['name']}.{ext}: {n}")

    def test_alias_reads_use_next_pass_state(self):
        root = km.resolve_preset(os.path.join(KOKO, "koko-aio-ng.slangp"), {p["id"] for p in self.m["parameters"]})
        rp = root["passes"]
        alias = {p["alias"]: p["index"] for p in self.m["passes"]}
        for p in self.m["passes"]:
            for b in p["samplers"]:
                k = b["src"]["kind"]
                if k == "PassOutput":
                    n = b["src"]["pass"]
                    exp = ("linear", "clamp_to_edge", False) if n == 16 else (rp[n + 1]["filter"], rp[n + 1]["wrap"], rp[n + 1]["mipmap"])
                elif k == "PassFeedback":
                    n = b["src"]["pass"]
                    exp = (rp[n]["filter"], rp[n]["wrap"], False)
                elif k == "Source":
                    exp = (rp[p["index"]]["filter"], rp[p["index"]]["wrap"], rp[p["index"]]["mipmap"])
                else:
                    continue
                self.assertEqual((b["filter"], b["wrap"], b["mipmap"]), exp, f"{p['name']}.{b['name']}")
        self.assertEqual(alias["avglum_pass"], 7)

    def test_border_maps_to_edge(self):
        text = json.dumps(self.m)
        self.assertNotIn("clamp_to_border", text)
        bind = [b for b in self.m["passes"][0]["samplers"] if b["name"] == "avglum_passFeedback"][0]
        self.assertEqual(bind["wrap"], "clamp_to_edge")            # pass 7 uses clamp_to_border upstream
        for l in self.m["luts"]:
            self.assertIn(l["wrap"], ("clamp_to_edge", "repeat", "mirrored_repeat"))

    def test_pass0_output_needs_mips(self):
        self.assertTrue(self.m["passes"][0]["mip_levels_output"])
        b = [b for b in self.m["passes"][1]["samplers"] if b["name"] == "colortools_and_ntsc_pass"][0]
        self.assertTrue(b["mipmap"])
        self.assertEqual(b["src"], {"kind": "PassOutput", "pass": 0})

    def test_preset_params_are_known_ids(self):
        pids = {p["id"]: p for p in self.m["parameters"]}
        for pr in self.m["presets"]:
            for k, v in pr["params"].items():
                self.assertIn(k, pids, pr["id"])
                self.assertNotEqual(v, pids[k]["default"], f"{pr['id']}.{k} equals the default")

    def test_presets_differ_only_in_scale1_and_params(self):
        for pr in self.m["presets"]:
            self.assertLessEqual(set(pr["pass_overrides"]), {"1"})
            for ov in pr["pass_overrides"].values():
                self.assertEqual(set(ov), {"scale"})
            self.assertIn(pr["glsl_set"], self.m["glsl_sets"])
        by = {p["id"]: p for p in self.m["presets"]}
        self.assertEqual(by["light"]["pass_overrides"]["1"]["scale"]["x"], {"type": "source", "factor": 1.0})
        self.assertEqual(by["slotmask"]["pass_overrides"], {})
        self.assertEqual([p["id"] for p in self.m["presets"]], [r["id"] for r in json.load(open(os.path.join(HERE, "koko-presets.json")))])

    def test_mode_s_force_has_required(self):
        f = self.m["mode_s"]["force"]
        for k in ("DO_BEZEL", "DO_BG_IMAGE", "DO_AMBILIGHT"):
            self.assertEqual(f[k], 0)
        pids = {p["id"] for p in self.m["parameters"]}
        self.assertTrue(set(f) <= pids)
        self.assertEqual(f["ASPECT_X"], -9)                       # koko fills the viewport (ASPECT_X 0 = 4:3 letterbox)
        self.assertEqual(self.m["mode_s"]["lut_policy"], "blank")
        self.assertTrue(all(l["file"] is None for l in self.m["luts"]))

    def test_no_mediump_no_noperspective(self):
        for s in self.m["glsl_sets"]:
            for p, ext, g in self.glsl(s):
                self.assertNotIn("mediump", g)
                self.assertNotIn("noperspective", g)
                self.assertTrue(g.startswith("#version 300 es"))
                if ext == "frag":
                    self.assertIn("precision highp float;", g)

    def test_sha256_matches_files(self):
        self.assertEqual(len(self.m["files"]), 68)
        for f in self.m["files"]:
            b = open(os.path.join(self.out, f["path"]), "rb").read()
            self.assertEqual(hashlib.sha256(b).hexdigest(), f["sha256"])
            self.assertEqual(len(b), f["bytes"])
        self.assertEqual(km.top_sha(self.m["files"]), self.m["sha256"])
        for n in ("LICENSE", "NOTICE.txt"):
            self.assertTrue(os.path.getsize(os.path.join(self.out, n)) > 100)
        self.assertEqual(self.m["source"]["commit"], subprocess.run(["git", "-C", KOKO, "rev-parse", "HEAD"], capture_output=True, text=True).stdout.strip())

    @unittest.skipUnless(os.environ.get("KOKO_SRC"), "needs KOKO_SRC")
    def test_manifest_render_matches_slangp_render(self):
        if not gl_context():
            self.skipTest("no EGL ES 3 context")
        import render_ref as rr
        conv = os.path.join(self.tmp, "conv")
        os.makedirs(conv)
        for p in self.m["passes"]:                              # prototype naming: <stem>.{vert,frag}.es300.glsl
            for ext in ("vert", "frag"):
                shutil.copyfile(os.path.join(self.out, "glsl", "std", p[ext]), os.path.join(conv, f"{p['name']}.{ext}.es300.glsl"))
        files = {"light": "Presets_HiresGames_Fast/Presets-ng/Monitor-Screen_Hmask-Screen_SlotMask.slangp",
                 "slotmask": "Presets-ng/Monitor-Screen_Hmask-Screen_SlotMask.slangp",
                 "tv-ntsc": "Presets-ng/TV/Tv-NTSC-Generic.slangp"}
        v, runs = (480, 320), 12
        for pid, rel in files.items():
            extra = next(p for p in json.load(open(os.path.join(HERE, "koko-presets.json"))) if p["id"] == pid)["params"]
            a, _ = rr.render(self.out, pid, v, warmup=runs - 4, frames=4)
            b = rr.render_from_slangp(KOKO, conv, rel, v, (256, 224), runs, extra)
            d = sigmod.compare(sigmod.sig(a), sigmod.sig(b))
            self.assertTrue(all(x <= 0.5 for x in d.values()), f"{pid}: {d}")


class MiniFixture(unittest.TestCase):
    def test_mini_fixture_sigs_match_committed(self):
        exp = sorted(glob.glob(os.path.join(MINI, "expected", "*.sig.json")))
        if not exp:
            self.skipTest("no committed koko-mini expected sigs yet")
        if not gl_context():
            self.skipTest("no EGL ES 3 context")
        import render_ref as rr
        for f in exp:
            m = re.match(r"(.+)-(\d+)x(\d+)\.sig\.json$", os.path.basename(f))
            pid, w, h = m.group(1), int(m.group(2)), int(m.group(3))
            img, _ = rr.render(MINI, pid, (w, h))
            d = sigmod.compare(json.load(open(f)), sigmod.sig(img))
            self.assertTrue(sigmod.within(d), f"{os.path.basename(f)}: {d}")


if __name__ == "__main__":
    unittest.main()
