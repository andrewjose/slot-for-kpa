#!/usr/bin/env python3
"""Manifest-driven reference renderer for the koko bundle (Mode S), the Python twin of the Rust KokoChain.

  render_ref.py --bundle B --preset slotmask --mode-s --vp 960 640 [--in 256 224] [--warmup 32] [--frames 8]
                [--png out.png] [--sig out.sig.json] [--param K=V ...] [--time]
  render_ref.py --bundle B --time-all [--vp 1920 1080] --update-manifest     # llvmpipe ratio vs crt-pi per preset
  render_ref.py --from-slangp KOKO_CLONE --conv-dir DIR --preset-file Presets-ng/X.slangp ...   # old prototype path

Conventions (Rust must match for the goldens): total chain runs = warmup + frames; run k uses FrameCount = k
(0-based; --first-frame-count shifts it); parity (feedback ping-pong) = k & 1; FrameTimeDelta = round(1e6 / 60);
OriginalFPS 60; CurrentSubFrame = TotalSubFrames = 1; FrameDirection 1; Rotation 0; OriginalAspect = in_w / in_h
(--aspect overrides); LUT textures are one blank 1x1 RGBA (0,0,0,0) so LutSize = (1,1,1,1); input frame = test frame
(plan 5.1) with alpha 255; output = last pass RGBA8, row 0 = image top, written to the PNG as is (upright).
Value precedence: pragma default -> preset.params -> --param -> mode_s.force.
"""
import argparse
import ctypes as C
import json
import os
import struct
import sys
import time

import numpy as np
from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import gl_env  # noqa: E402
import sig as sigmod  # noqa: E402

gles = gl_env.gles
G = gles.gles
VP = C.c_void_p
UI, I, F = C.c_uint, C.c_int, C.c_float


def _argtypes():
    t = {
        "glGetUniformLocation": [UI, C.c_char_p], "glGetUniformBlockIndex": [UI, C.c_char_p],
        "glUniform1f": [I, F], "glUniform4f": [I, F, F, F, F], "glUniform1i": [I, I], "glUniform1ui": [I, UI],
        "glUniformMatrix4fv": [I, I, C.c_ubyte, VP], "glUniformBlockBinding": [UI, UI, UI],
        "glVertexAttribPointer": [UI, I, UI, C.c_ubyte, I, VP],
        "glTexImage2D": [UI] + [I] * 5 + [UI, UI, VP], "glTexStorage2D": [UI, I, UI, I, I],
        "glTexSubImage2D": [UI, I, I, I, I, I, UI, UI, VP],
        "glReadPixels": [I] * 4 + [UI, UI, VP], "glBufferData": [UI, C.c_ssize_t, VP, UI],
        "glBufferSubData": [UI, C.c_ssize_t, C.c_ssize_t, VP], "glBindBufferBase": [UI, UI, UI],
        "glClearBufferfv": [UI, I, VP], "glSamplerParameteri": [UI, UI, I], "glBindSampler": [UI, UI],
        "glBindAttribLocation": [UI, UI, C.c_char_p],
    }
    for k, v in t.items():
        getattr(G, k).argtypes = v
    G.glGetUniformBlockIndex.restype = UI


_argtypes()
TEX2D, FBO, UBO = 0x0DE1, 0x8D40, 0x8A11
WRAP = {"clamp_to_edge": 0x812F, "repeat": 0x2901, "mirrored_repeat": 0x8370}
RGBA16F, RGBA8 = 0x881A, 0x8058


# --------------------------------------------------------------------------------------------- test frame
def test_frame(w=256, h=224):
    """Plan 5.1 test frame, uint8 (h, w, 3)."""
    a = np.zeros((h, w, 3), np.uint8)
    pal = [(0, 0, 0), (255, 255, 255), (228, 0, 88), (0, 120, 248), (0, 184, 0), (248, 184, 0), (104, 68, 252),
           (252, 160, 68)]
    for k, c in enumerate(pal):
        a[8:56, 8 + 30 * k:8 + 30 * k + 26] = c
    a[64:96, :, :] = np.linspace(0, 255, w).astype(np.uint8)[None, :, None]
    a[104:160:2, 8:120] = 255
    yy, xx = np.mgrid[104:min(160, h), 136:min(248, w)]
    a[104:min(160, h), 136:min(248, w)] = (((yy // 4 + xx // 4) % 2) * 255).astype(np.uint8)[..., None]
    return a


# --------------------------------------------------------------------------------------------- manifest helpers
def load_manifest(bundle):
    return json.load(open(os.path.join(bundle, "manifest.json")))


def resolve_values(man, preset, user=None, mode_s=True):
    vals = {p["id"]: p["default"] for p in man["parameters"]}
    vals.update(preset["params"])
    vals.update(user or {})
    if mode_s:
        vals.update(man["mode_s"]["force"])
    return vals


def pass_sizes(man, preset, inp, v):
    sizes, prev = [], inp
    for p in man["passes"]:
        sc = preset["pass_overrides"].get(str(p["index"]), {}).get("scale", p["scale"])
        dims = []
        for ax, i in (("x", 0), ("y", 1)):
            s = sc[ax]
            if s["type"] == "source":
                d = prev[i] * s["factor"]
            elif s["type"] == "viewport":
                d = v[i] * s["factor"]
            else:
                d = s["factor"]
            dims.append(max(1, int(np.floor(d + 0.5))))
        sizes.append(tuple(dims))
        prev = sizes[-1]
    return sizes


def vec4(w, h):
    return (float(w), float(h), 1.0 / w, 1.0 / h)


MVP = [2, 0, 0, 0, 0, 2, 0, 0, 0, 0, 1, 0, -1, -1, 0, 1]
FRAME_TIME_DELTA = int(round(1e6 / 60))


def semantic_value(src, ctx):
    """Value of a manifest SRC for the pass being drawn (ctx = dict)."""
    if "param" in src:
        return ctx["vals"][src["param"]]
    if "constant" in src:
        return src["constant"]
    s = src["semantic"]
    if s == "MVP":
        return MVP
    if s == "SourceSize":
        return vec4(*ctx["source"])
    if s == "OriginalSize":
        return vec4(*ctx["inp"])
    if s == "OutputSize":
        return vec4(*ctx["out"])
    if s == "FinalViewportSize":
        return vec4(*ctx["v"])
    if s == "FrameCount":
        return ctx["fc"]
    if s == "FrameDirection":
        return 1
    if s == "Rotation":
        return 0
    if s == "OriginalFPS":
        return 60.0
    if s == "FrameTimeDelta":
        return FRAME_TIME_DELTA
    if s in ("CurrentSubFrame", "TotalSubFrames"):
        return 1
    if s in ("OriginalAspect", "OriginalAspectRotated"):
        return ctx["aspect"]
    if s in ("AliasSize", "FeedbackSize"):
        return vec4(*ctx["sizes"][src["pass"]])
    if s == "LutSize":
        return (1.0, 1.0, 1.0, 1.0)
    raise ValueError("semantic " + s)


def pack_member(m, val):
    t = m["type"]
    if t == "float":
        return struct.pack("<f", float(val[0] if isinstance(val, (list, tuple)) else val))
    if t == "uint":
        return struct.pack("<I", int(val[0] if isinstance(val, (list, tuple)) else val) & 0xFFFFFFFF)
    if t == "int":
        return struct.pack("<i", int(val[0] if isinstance(val, (list, tuple)) else val))
    if t == "vec4":
        v = list(val) + [0] * (4 - len(val))
        return struct.pack("<4f", *map(float, v[:4]))
    if t == "mat4":
        return struct.pack("<16f", *map(float, val))
    raise ValueError(t)


# ------------------------------------------------------------------------------------------------ GL helpers
def gen(fn):
    x = C.c_uint()
    getattr(G, fn)(1, C.byref(x))
    return x.value


def make_tex(w, h, fmt, levels=1):
    t = gen("glGenTextures")
    G.glBindTexture(TEX2D, t)
    G.glTexStorage2D(TEX2D, levels, fmt, w, h)
    return t


def make_fbo(tex):
    f = gen("glGenFramebuffers")
    G.glBindFramebuffer(FBO, f)
    G.glFramebufferTexture2D(FBO, 0x8CE0, TEX2D, tex, 0)
    st = G.glCheckFramebufferStatus(FBO)
    if st != 0x8CD5:
        raise RuntimeError(f"FBO incomplete {st:#x}")
    z = (C.c_float * 4)(0, 0, 0, 0)
    G.glClearBufferfv(0x1800, 0, C.cast(z, VP))
    return f


class SamplerCache:
    def __init__(self):
        self.c = {}

    def get(self, filt, wrap, mip):
        k = (filt, wrap, mip)
        if k not in self.c:
            s = gen("glGenSamplers")
            lin = filt == "linear"
            G.glSamplerParameteri(s, 0x2801, (0x2703 if lin else 0x2700) if mip else (0x2601 if lin else 0x2600))
            G.glSamplerParameteri(s, 0x2800, 0x2601 if lin else 0x2600)
            G.glSamplerParameteri(s, 0x2802, WRAP[wrap])
            G.glSamplerParameteri(s, 0x2803, WRAP[wrap])
            self.c[k] = s
        return self.c[k]


def build_program(vsrc, fsrc, name):
    vs, vl = gles.compile_stage(0x8B31, vsrc)
    if vs is None:
        raise RuntimeError(f"{name} vertex: {vl[:500]}")
    fs, fl = gles.compile_stage(0x8B30, fsrc)
    if fs is None:
        raise RuntimeError(f"{name} fragment: {fl[:500]}")
    p = G.glCreateProgram()
    G.glAttachShader(p, vs)
    G.glAttachShader(p, fs)
    G.glBindAttribLocation(p, 0, b"Position")
    G.glBindAttribLocation(p, 1, b"TexCoord")
    G.glLinkProgram(p)
    ok = C.c_int()
    G.glGetProgramiv(p, 0x8B82, C.byref(ok))
    if not ok.value:
        raise RuntimeError(f"{name} link: " + gles._log(G.glGetProgramiv, G.glGetProgramInfoLog, p)[:500])
    G.glDeleteShader(vs)
    G.glDeleteShader(fs)
    return p


def set_uniform(loc, m, val):
    t = m["type"]
    if t == "float":
        G.glUniform1f(loc, float(val[0] if isinstance(val, (list, tuple)) else val))
    elif t == "uint":
        G.glUniform1ui(loc, int(val[0] if isinstance(val, (list, tuple)) else val))
    elif t == "int":
        G.glUniform1i(loc, int(val))
    elif t == "vec4":
        G.glUniform4f(loc, *map(float, val))
    elif t == "mat4":
        G.glUniformMatrix4fv(loc, 1, 0, C.cast((C.c_float * 16)(*val), VP))


# ------------------------------------------------------------------------------------------------ the chain
class Chain:
    def __init__(self, bundle, preset_id, v, inp=(256, 224), user=None, aspect=None, frame=None, mode_s=True,
                 first_fc=0):
        self.man = man = load_manifest(bundle)
        self.preset = next(p for p in man["presets"] if p["id"] == preset_id)
        self.v, self.inp, self.fc0 = tuple(v), tuple(inp), first_fc
        self.vals = resolve_values(man, self.preset, user, mode_s)
        self.sizes = pass_sizes(man, self.preset, self.inp, self.v)
        self.aspect = aspect or inp[0] / inp[1]
        self.passes = man["passes"]
        n = len(self.passes)
        self.samplers = SamplerCache()
        setdir = os.path.join(bundle, "glsl", self.preset["glsl_set"])
        # input texture (game frame) + blank LUT
        frame = test_frame(*inp) if frame is None else frame
        rgba = np.dstack([frame, np.full(frame.shape[:2], 255, np.uint8)])
        self.orig = gen("glGenTextures")
        G.glBindTexture(TEX2D, self.orig)
        G.glTexImage2D(TEX2D, 0, RGBA8, inp[0], inp[1], 0, 0x1908, 0x1401, rgba.tobytes())
        self.blank = gen("glGenTextures")
        G.glBindTexture(TEX2D, self.blank)
        G.glTexImage2D(TEX2D, 0, RGBA8, 1, 1, 0, 0x1908, 0x1401, bytes(4))
        # targets
        self.tex, self.fbo, self.levels = [], [], []
        for i, p in enumerate(self.passes):
            w, h = self.sizes[i]
            lv = int(np.floor(np.log2(max(w, h)))) + 1 if p["mip_levels_output"] else 1
            fmt = RGBA16F if p["format"] == "RGBA16F" else RGBA8
            texs = [make_tex(w, h, fmt, lv) for _ in range(2 if p["feedback"] else 1)]
            self.tex.append(texs)
            self.fbo.append([make_fbo(t) for t in texs])
            self.levels.append(lv)
        # programs
        self.prog, self.push_locs, self.bind_units = [], [], []
        for p in self.passes:
            pr = build_program(open(os.path.join(setdir, p["vert"])).read(), open(os.path.join(setdir, p["frag"])).read(),
                               p["name"])
            self.prog.append(pr)
            self.push_locs.append([(m, G.glGetUniformLocation(pr, ("params." + m["name"]).encode()))
                                   for m in man["push"]["members"]])
            units = []
            G.glUseProgram(pr)
            for b in p["samplers"]:
                loc = G.glGetUniformLocation(pr, b["name"].encode())
                if loc >= 0:
                    G.glUniform1i(loc, len(units))
                    units.append(b)
            self.bind_units.append(units)
            bi = G.glGetUniformBlockIndex(pr, b"UBO")
            if bi != 0xFFFFFFFF:
                G.glUniformBlockBinding(pr, bi, 0)
        # UBO image
        self.ubuf = gen("glGenBuffers")
        self.parity = 0
        self.runs = 0
        pos = (C.c_float * 16)(0, 0, 0, 1, 1, 0, 0, 1, 0, 1, 0, 1, 1, 1, 0, 1)
        tc = (C.c_float * 8)(0, 0, 1, 0, 0, 1, 1, 1)
        self.pos, self.tc = pos, tc  # keep alive
        G.glDisable(0x0BE2)
        G.glDisable(0x0B71)
        self.write_ubo()

    def ctx(self, i, fc):
        src = self.inp if i == 0 else self.sizes[i - 1]
        return {"vals": self.vals, "source": src, "inp": self.inp, "out": self.sizes[i], "v": self.v, "fc": fc,
                "aspect": self.aspect, "sizes": self.sizes}

    def write_ubo(self):
        u = self.man["ubo"]
        img = bytearray(u["size"])
        ctx = self.ctx(0, 0)
        for m in u["members"]:
            b = pack_member(m, semantic_value(m["src"], ctx))
            img[m["offset"]:m["offset"] + len(b)] = b
        G.glBindBuffer(UBO, self.ubuf)
        buf = (C.c_ubyte * len(img)).from_buffer(img)
        G.glBufferData(UBO, len(img), C.cast(buf, VP), 0x88E8)

    def tex_of(self, src, i, cur):
        k = src["kind"]
        if k == "Source":
            return self.orig if i == 0 else self.tex[i - 1][cur[i - 1]]
        if k == "Original":
            return self.orig
        if k == "PassOutput":
            return self.tex[src["pass"]][cur[src["pass"]]]
        if k == "PassFeedback":
            return self.tex[src["pass"]][1 - self.parity]
        if k == "Lut":
            return self.blank
        raise ValueError(k)

    def run(self, perpass=None):
        """One chain run with FrameCount = fc0 + runs. Returns nothing; last output via output()."""
        fc = self.fc0 + self.runs
        n = len(self.passes)
        cur = [self.parity if p["feedback"] else 0 for p in self.passes]
        G.glBindBuffer(UBO, self.ubuf)
        G.glBindBufferBase(UBO, 0, self.ubuf)
        for loc, data, comps in ((0, self.pos, 4), (1, self.tc, 2)):
            G.glEnableVertexAttribArray(loc)
            G.glVertexAttribPointer(loc, comps, 0x1406, 0, 0, C.cast(data, VP))
        for i, p in enumerate(self.passes):
            t0 = time.perf_counter() if perpass is not None else 0
            w, h = self.sizes[i]
            G.glBindFramebuffer(FBO, self.fbo[i][cur[i]])
            G.glViewport(0, 0, w, h)
            G.glUseProgram(self.prog[i])
            ctx = self.ctx(i, fc)
            for m, loc in self.push_locs[i]:
                if loc >= 0:
                    set_uniform(loc, m, semantic_value(m["src"], ctx))
            for u, b in enumerate(self.bind_units[i]):
                G.glActiveTexture(0x84C0 + u)
                G.glBindTexture(TEX2D, self.tex_of(b["src"], i, cur))
                G.glBindSampler(u, self.samplers.get(b["filter"], b["wrap"], b["mipmap"]))
            G.glDrawArrays(5, 0, 4)
            if self.levels[i] > 1:
                G.glActiveTexture(0x84C0)
                G.glBindTexture(TEX2D, self.tex[i][cur[i]])
                G.glGenerateMipmap(TEX2D)
            if perpass is not None:
                G.glFinish()
                perpass.setdefault(i, []).append(time.perf_counter() - t0)
        for u in range(16):
            G.glBindSampler(u, 0)
        G.glActiveTexture(0x84C0)
        self.last_cur = cur[n - 1]
        self.parity ^= 1
        self.runs += 1

    def output(self):
        w, h = self.sizes[-1]
        buf = (C.c_ubyte * (w * h * 4))()
        G.glBindFramebuffer(FBO, self.fbo[-1][self.last_cur])
        G.glReadPixels(0, 0, w, h, 0x1908, 0x1401, C.cast(buf, VP))
        return np.frombuffer(buf, np.uint8).reshape(h, w, 4)[..., :3].copy()

    def pass_stats(self):
        out = []
        for i, p in enumerate(self.passes):
            w, h = self.sizes[i]
            G.glBindFramebuffer(FBO, self.fbo[i][self.last_cur if i == len(self.passes) - 1 else (self.parity ^ 1 if p["feedback"] else 0)])
            if p["format"] == "RGBA16F":
                b = (C.c_float * (w * h * 4))()
                G.glReadPixels(0, 0, w, h, 0x1908, 0x1406, C.cast(b, VP))
                a = np.frombuffer(b, np.float32).reshape(h, w, 4)
            else:
                b = (C.c_ubyte * (w * h * 4))()
                G.glReadPixels(0, 0, w, h, 0x1908, 0x1401, C.cast(b, VP))
                a = np.frombuffer(b, np.uint8).reshape(h, w, 4) / 255.0
            out.append((p["name"], w, h, float(a[..., :3].mean()), float(a[..., :3].max()), float(a[..., 3].mean())))
        return out

    def fbo_bytes(self):
        tot = 0
        for i, p in enumerate(self.passes):
            w, h = self.sizes[i]
            b = w * h * (8 if p["format"] == "RGBA16F" else 4) * (2 if p["feedback"] else 1)
            tot += b * 4 // 3 if self.levels[i] > 1 else b
        return tot

    def destroy(self):
        for i in range(len(self.passes)):
            for f in self.fbo[i]:
                G.glDeleteFramebuffers(1, C.byref(C.c_uint(f)))
            for t in self.tex[i]:
                G.glDeleteTextures(1, C.byref(C.c_uint(t)))
            G.glDeleteProgram(self.prog[i])
        for t in (self.orig, self.blank):
            G.glDeleteTextures(1, C.byref(C.c_uint(t)))
        for s in self.samplers.c.values():
            G.glDeleteSamplers(1, C.byref(C.c_uint(s)))
        G.glDeleteBuffers(1, C.byref(C.c_uint(self.ubuf)))


def render(bundle, preset, v, inp=(256, 224), warmup=32, frames=8, user=None, aspect=None, first_fc=0, frame=None,
           debug=False):
    ch = Chain(bundle, preset, v, inp, user, aspect, frame, True, first_fc)
    for _ in range(warmup + frames):
        ch.run()
    G.glFinish()
    err = G.glGetError()
    img = ch.output()
    info = {"preset": preset, "vp": list(v), "inp": list(inp), "runs": warmup + frames,
            "frame_count_last": first_fc + warmup + frames - 1, "gl_error": err, "fbo_bytes": ch.fbo_bytes(),
            "sizes": [list(s) for s in ch.sizes]}
    if debug:
        for st in ch.pass_stats():
            print("pass %-26s %4dx%-4d rgb mean %.3f max %.3f a %.3f" % st, file=sys.stderr)
    ch.destroy()
    return img, info


# ------------------------------------------------------------------------------------------------ timing
def trimmed(ts, k=4):
    ts = sorted(ts)[:k]
    return sum(ts) / len(ts)


def time_chain(bundle, preset, v, inp=(256, 224), warmup=32, runs=8, perpass=False):
    ch = Chain(bundle, preset, v, inp)
    for _ in range(warmup):
        ch.run()
    G.glFinish()
    ts, pp = [], {} if perpass else None
    for _ in range(runs):
        G.glFinish()
        t0 = time.perf_counter()
        ch.run(pp)
        G.glFinish()
        ts.append(time.perf_counter() - t0)
    ch.destroy()
    res = {"ms": round(1000 * trimmed(ts), 2), "all_ms": [round(1000 * t, 1) for t in ts]}
    if pp:
        res["pass_ms"] = [round(1000 * sorted(pp[i])[len(pp[i]) // 2], 2) for i in sorted(pp)]
    return res


def time_crtpi(v, reps=3):
    import render as r  # tooling/shader-survey/render.py (RetroArch GLSL preset renderer)
    root = os.environ.get("GLSL_SHADERS")  # clone of libretro/glsl-shaders (crt/crt-pi.glslp)
    if not root:
        raise SystemExit("set GLSL_SHADERS to a libretro/glsl-shaders clone for the crt-pi baseline")
    frame = Image.fromarray(test_frame())
    t = []
    for _ in range(reps):
        _, times, _, _ = r.run(root, "crt/crt-pi.glslp", frame, v)
        t += times[1:]
    return {"ms": round(1000 * trimmed(t), 2)}


# --------------------------------------------------------------------------------------- old prototype path
def render_from_slangp(koko, conv, preset_file, v, inp, frames, user, force_mode_s=True):
    """Prototype slang_render.py logic (no manifest) in Mode S: default config GLSL from `conv` (<stem>.{vert,frag}.es300.glsl),
    preset parsed from the .slangp with RetroArch rules, blank LUTs, forced Mode-S parameters. Independent of the manifest."""
    import re
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    import koko_manifest as km
    kv, base, _, _ = km.parse_preset(os.path.join(koko, preset_file))
    n = int(float(kv["shaders"]))
    params = {}
    for m in re.finditer(r'#pragma\s+parameter\s+(\w+)\s+"[^"]*"\s+([-\d.eE+]+)', open(koko + "/shaders-ng/config.inc").read()):
        params.setdefault(m.group(1), float(m.group(2)))
    for k in list(params):
        if k in kv:
            params[k] = float(kv[k])
    params.update({k: float(x) for k, x in (user or {}).items()})
    if force_mode_s:
        params.update({k: float(x) for k, x in km.MODE_S_FORCE.items()})
    frame = test_frame(*inp)
    rgba = np.dstack([frame, np.full(frame.shape[:2], 255, np.uint8)])
    orig = gen("glGenTextures")
    G.glBindTexture(TEX2D, orig)
    G.glTexImage2D(TEX2D, 0, RGBA8, inp[0], inp[1], 0, 0x1908, 0x1401, rgba.tobytes())
    blank = gen("glGenTextures")
    G.glBindTexture(TEX2D, blank)
    G.glTexImage2D(TEX2D, 0, RGBA8, 1, 1, 0, 0x1908, 0x1401, bytes(4))
    luts = [t.strip() for t in kv.get("textures", "").split(";") if t.strip()]
    passes, pw, ph = [], inp[0], inp[1]
    for i in range(n):
        st = kv.get(f"scale_type{i}", "viewport" if i == n - 1 else "source")
        stx, sty = kv.get(f"scale_type_x{i}", st), kv.get(f"scale_type_y{i}", st)
        sx = float(kv.get(f"scale_x{i}", kv.get(f"scale{i}", 1)))
        sy = float(kv.get(f"scale_y{i}", kv.get(f"scale{i}", 1)))

        def dim(t, s, prev, vpd):
            return int(round(prev * s)) if t == "source" else (int(round(vpd * s)) if t == "viewport" else int(s))
        w, h = dim(stx, sx, pw, v[0]), dim(sty, sy, ph, v[1])
        fl = kv.get(f"float_framebuffer{i}", "false") == "true"
        t0, t1 = [make_tex(w, h, RGBA16F if fl else RGBA8) for _ in range(2)]
        # prototype allocated mutable textures; mip chains are produced by GenerateMipmap on a mutable level 0
        for t in (t0, t1):
            G.glDeleteTextures(1, C.byref(C.c_uint(t)))
        t0, t1 = [gen("glGenTextures") for _ in range(2)]
        for t in (t0, t1):
            G.glBindTexture(TEX2D, t)
            if fl:
                G.glTexImage2D(TEX2D, 0, RGBA16F, w, h, 0, 0x1908, 0x140B, None)
            else:
                G.glTexImage2D(TEX2D, 0, RGBA8, w, h, 0, 0x1908, 0x1401, None)
        stem = os.path.splitext(os.path.basename(kv[f"shader{i}"]))[0]
        pr = build_program(open(f"{conv}/{stem}.vert.es300.glsl").read(), open(f"{conv}/{stem}.frag.es300.glsl").read(), stem)
        passes.append(dict(w=w, h=h, fl=fl, alias=kv.get(f"alias{i}", ""), tex=[t0, t1],
                           fbo=[make_fbo(t0), make_fbo(t1)], p=pr, stem=stem,
                           lin=kv.get(f"filter_linear{i}", "false") == "true",
                           wrap=WRAP[km.WRAP_MAP[kv.get(f"wrap_mode{i}", "clamp_to_edge")]],
                           mip=kv.get(f"mipmap_input{i}", "false") == "true"))
        pw, ph = w, h
    ubuf = gen("glGenBuffers")
    G.glDisable(0x0B71)
    G.glDisable(0x0BE2)
    pos = (C.c_float * 16)(0, 0, 0, 1, 1, 0, 0, 1, 0, 1, 0, 1, 1, 1, 0, 1)
    tc = (C.c_float * 8)(0, 0, 1, 0, 0, 1, 1, 1)
    alias_idx = {ps["alias"]: i for i, ps in enumerate(passes) if ps["alias"]}
    GLT = {0x1406: "float", 0x1405: "uint", 0x1404: "int", 0x8B52: "vec4", 0x8B5C: "mat4"}

    def uniforms(p):
        bi = G.glGetUniformBlockIndex(p, b"UBO")
        sz = C.c_int()
        offs = {}
        if bi != 0xFFFFFFFF:
            G.glGetActiveUniformBlockiv(p, bi, 0x8A40, C.byref(sz))
            G.glUniformBlockBinding(p, bi, 0)
        nact = C.c_int()
        G.glGetProgramiv(p, 0x8B86, C.byref(nact))
        uni = {}
        for k in range(nact.value):
            nm = C.create_string_buffer(256)
            s_, ty, ln = C.c_int(), C.c_uint(), C.c_int()
            G.glGetActiveUniform(p, k, 256, C.byref(ln), C.byref(s_), C.byref(ty), nm)
            idx = (C.c_uint * 1)(k)
            blk, o = (C.c_int * 1)(), (C.c_int * 1)()
            G.glGetActiveUniformsiv(p, 1, idx, 0x8A3A, blk)
            G.glGetActiveUniformsiv(p, 1, idx, 0x8A3B, o)
            name = nm.value.decode()
            if bi != 0xFFFFFFFF and blk[0] == bi:
                offs[name.split(".")[-1]] = (o[0], ty.value)
            else:
                loc = G.glGetUniformLocation(p, name.encode())
                if loc >= 0:
                    uni[name] = (loc, ty.value)
        return sz.value, offs, uni
    for ps in passes:
        ps["u"] = uniforms(ps["p"])
    aspect = inp[0] / inp[1]
    cur_last = 0
    for fc in range(frames):
        cur = fc % 2
        cur_last = cur
        G.glBindBuffer(UBO, ubuf)
        for i, ps in enumerate(passes):
            G.glBindFramebuffer(FBO, ps["fbo"][cur])
            G.glViewport(0, 0, ps["w"], ps["h"])
            G.glUseProgram(ps["p"])
            src = (orig, inp[0], inp[1]) if i == 0 else (passes[i - 1]["tex"][cur], passes[i - 1]["w"], passes[i - 1]["h"])
            sem = {"MVP": MVP, "SourceSize": vec4(src[1], src[2]), "OriginalSize": vec4(*inp),
                   "OutputSize": vec4(ps["w"], ps["h"]), "FinalViewportSize": vec4(*v), "FrameCount": fc,
                   "FrameDirection": 1, "Rotation": 0, "CurrentSubFrame": 1, "TotalSubFrames": 1, "OriginalFPS": 60.0,
                   "FrameTimeDelta": FRAME_TIME_DELTA, "OriginalAspect": aspect, "OriginalAspectRotated": aspect}
            for a_, j in alias_idx.items():
                sem[a_ + "Size"] = vec4(passes[j]["w"], passes[j]["h"])
                sem[a_ + "FeedbackSize"] = sem[a_ + "Size"]
            for j in range(n):
                sem[f"PassOutputSize{j}"] = vec4(passes[j]["w"], passes[j]["h"])
            for nm in luts:
                sem[nm + "Size"] = vec4(1, 1)

            def value(name):
                return sem[name] if name in sem else params.get(name)
            size, offs, uni = ps["u"]
            if offs:
                buf = bytearray(size)
                for name, (o, ty) in offs.items():
                    val = value(name)
                    if val is None:
                        continue
                    b = pack_member({"type": GLT[ty]}, val)
                    buf[o:o + len(b)] = b
                bb = (C.c_ubyte * size).from_buffer(buf)
                G.glBufferData(UBO, size, C.cast(bb, VP), 0x88E8)
                G.glBindBufferBase(UBO, 0, ubuf)
            unit = 0
            for name, (loc, ty) in uni.items():
                if ty == 0x8B5E:
                    t, lin, wrap, mip = None, True, 0x812F, False
                    if name == "Source":
                        t, lin, wrap, mip = src[0], ps["lin"], ps["wrap"], ps["mip"]
                    elif name == "Original":
                        t = orig
                    elif name in luts:
                        t = blank
                    elif name.endswith("Feedback") and name[:-8] in alias_idx:
                        j = alias_idx[name[:-8]]
                        t, lin, wrap = passes[j]["tex"][1 - cur], passes[j]["lin"], passes[j]["wrap"]
                    elif name in alias_idx:
                        j = alias_idx[name]
                        t = passes[j]["tex"][cur]
                        if j + 1 < n:
                            lin, wrap, mip = passes[j + 1]["lin"], passes[j + 1]["wrap"], passes[j + 1]["mip"]
                    if t is None:
                        continue
                    G.glActiveTexture(0x84C0 + unit)
                    G.glBindTexture(TEX2D, t)
                    G.glTexParameteri(TEX2D, 0x2801, (0x2703 if lin else 0x2700) if mip else (0x2601 if lin else 0x2600))
                    G.glTexParameteri(TEX2D, 0x2800, 0x2601 if lin else 0x2600)
                    G.glTexParameteri(TEX2D, 0x2802, wrap)
                    G.glTexParameteri(TEX2D, 0x2803, wrap)
                    G.glUniform1i(loc, unit)
                    unit += 1
                elif name.startswith("params."):
                    val = value(name[7:])
                    if val is not None:
                        set_uniform(loc, {"type": GLT[ty]}, val)
            for loc, data, comps in ((0, pos, 4), (1, tc, 2)):
                G.glEnableVertexAttribArray(loc)
                G.glVertexAttribPointer(loc, comps, 0x1406, 0, 0, C.cast(data, VP))
            G.glDrawArrays(5, 0, 4)
            if i + 1 < n and passes[i + 1]["mip"]:
                G.glBindTexture(TEX2D, ps["tex"][cur])
                G.glGenerateMipmap(TEX2D)
    w, h = passes[-1]["w"], passes[-1]["h"]
    buf = (C.c_ubyte * (w * h * 4))()
    G.glBindFramebuffer(FBO, passes[-1]["fbo"][cur_last])
    G.glReadPixels(0, 0, w, h, 0x1908, 0x1401, C.cast(buf, VP))
    return np.frombuffer(buf, np.uint8).reshape(h, w, 4)[..., :3].copy()


# ------------------------------------------------------------------------------------------------------ CLI
def parse_kv(lst):
    return {k: float(v) for k, v in (a.split("=", 1) for a in lst or [])}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--bundle")
    ap.add_argument("--preset")
    ap.add_argument("--mode-s", action="store_true", help="Mode S (the only mode; accepted for clarity)")
    ap.add_argument("--vp", nargs=2, type=int, default=[960, 640])
    ap.add_argument("--in", dest="inp", nargs=2, type=int, default=[256, 224])
    ap.add_argument("--warmup", type=int, default=32)
    ap.add_argument("--frames", type=int, default=8)
    ap.add_argument("--first-frame-count", type=int, default=0)
    ap.add_argument("--aspect", type=float)
    ap.add_argument("--png")
    ap.add_argument("--sig")
    ap.add_argument("--param", action="append")
    ap.add_argument("--debug-passes", action="store_true")
    ap.add_argument("--time", action="store_true", help="time the chain and crt-pi at --vp")
    ap.add_argument("--time-all", action="store_true")
    ap.add_argument("--update-manifest", action="store_true")
    ap.add_argument("--from-slangp")
    ap.add_argument("--conv-dir")
    ap.add_argument("--preset-file")
    ap.add_argument("--frame-png", help="use this RGB image as the input frame instead of the test frame")
    a = ap.parse_args()
    print(gles.context(3, 0)[2], file=sys.stderr)
    v, inp = tuple(a.vp), tuple(a.inp)
    user = parse_kv(a.param)
    frame = np.array(Image.open(a.frame_png).convert("RGB")) if a.frame_png else None
    if frame is not None:
        inp = (frame.shape[1], frame.shape[0])
    if a.time_all:
        man = load_manifest(a.bundle)
        base = time_crtpi(v)
        print("crt-pi", v, base, file=sys.stderr)
        out = {"vp": list(v), "crtpi_ms": base["ms"], "presets": {}}
        for p in man["presets"]:
            t = time_chain(a.bundle, p["id"], v, inp, perpass=True)
            ratio = round(t["ms"] / base["ms"], 2)
            out["presets"][p["id"]] = {"ms": t["ms"], "ratio": ratio, "pass_ms": t.get("pass_ms")}
            print(p["id"], t["ms"], "ms ratio", ratio, file=sys.stderr)
            p["llvmpipe_x_crtpi_mode_s"] = ratio
        if a.update_manifest:
            import koko_manifest as km
            open(os.path.join(a.bundle, "manifest.json"), "w").write(km.dumps(man))
        print(json.dumps(out))
        return
    if a.from_slangp:
        img = render_from_slangp(a.from_slangp, a.conv_dir, a.preset_file, v, inp, a.warmup + a.frames, user)
        info = {"path": "from-slangp", "preset_file": a.preset_file, "vp": list(v)}
    else:
        if a.time:
            t = time_chain(a.bundle, a.preset, v, inp, perpass=True)
            base = time_crtpi(v)
            print(json.dumps({"preset": a.preset, "vp": list(v), "chain": t, "crtpi": base,
                              "ratio": round(t["ms"] / base["ms"], 2)}))
        img, info = render(a.bundle, a.preset, v, inp, a.warmup, a.frames, user, a.aspect, a.first_frame_count, frame,
                           a.debug_passes)
    if a.png:
        os.makedirs(os.path.dirname(os.path.abspath(a.png)), exist_ok=True)
        Image.fromarray(img).save(a.png)
    s = sigmod.sig(img)
    s.update({k: info[k] for k in ("preset", "frame_count_last") if k in info})
    if a.sig:
        os.makedirs(os.path.dirname(os.path.abspath(a.sig)), exist_ok=True)
        json.dump(s, open(a.sig, "w"))
    info.update({"mean": s["mean"], "black": bool(img.max() < 8)})
    print(json.dumps(info))


if __name__ == "__main__":
    main()
