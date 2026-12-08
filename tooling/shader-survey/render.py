"""Reference RetroArch-GLSL preset renderer (prototype of the slot-gfx loader).
python3 -I render.py <root> <out.jsonl> <png_dir> <preset rel>...  """
import os, re, sys, json, time, ctypes as C
sys.path.insert(0, "/tmp/survey"); import gles
from PIL import Image
import numpy as np
G = gles.gles
for f, a in {"glGetUniformLocation": [C.c_uint, C.c_char_p], "glGetAttribLocation": [C.c_uint, C.c_char_p]}.items():
    getattr(G, f).argtypes = a
G.glUniform1f.argtypes=[C.c_int, C.c_float]; G.glUniform2f.argtypes=[C.c_int, C.c_float, C.c_float]
G.glUniform1i.argtypes=[C.c_int, C.c_int]; G.glUniformMatrix4fv.argtypes=[C.c_int, C.c_int, C.c_ubyte, C.c_void_p]
G.glVertexAttribPointer.argtypes=[C.c_uint, C.c_int, C.c_uint, C.c_ubyte, C.c_int, C.c_void_p]
G.glTexImage2D.argtypes=[C.c_uint]+[C.c_int]*5+[C.c_uint, C.c_uint, C.c_void_p]
G.glReadPixels.argtypes=[C.c_int]*4+[C.c_uint, C.c_uint, C.c_void_p]
TEX2D, RGBA, UBYTE = 0x0DE1, 0x1908, 0x1401
WRAP = {"clamp_to_border": 0x812D, "clamp_to_edge": 0x812F, "edge": 0x812F, "repeat": 0x2901, "mirrored_repeat": 0x8370}
def strip(v): return v.strip().strip('"').strip()
def parse_preset(path, kv=None, base_of=None, depth=0):
    kv = {} if kv is None else kv; base_of = {} if base_of is None else base_of
    base = os.path.dirname(path)
    for line in open(path, encoding="utf-8", errors="replace"):
        s = line.strip()
        if s.startswith("#reference"):
            parse_preset(os.path.normpath(os.path.join(base, strip(s[10:]))), kv, base_of, depth+1); continue
        if not s or s[0] == "#": continue
        m = re.match(r'([A-Za-z0-9_]+)\s*=\s*("[^"]*"|[^#\s]*)', s)
        if m: kv[m.group(1)] = strip(m.group(2)); base_of[m.group(1)] = base
    return kv, base_of
def params_of(src):
    out = {}
    for m in re.finditer(r'#pragma\s+parameter\s+(\w+)\s+"[^"]*"\s+([-\d.eE+]+)', src):
        out.setdefault(m.group(1), float(m.group(2)))
    return out
def source(program, stage, alias_define):
    s = gles.retroarch_source(program, stage, alias_define, True)
    head, rest = (s.split("\n", 1) if s.startswith("#version") else ("", s))
    head = head + "\n" if head else ""
    inj = ""
    if stage == "FRAGMENT":
        if "300 es" not in head: inj += "#extension GL_OES_standard_derivatives : enable\n"
        inj += "precision highp float;\n"
    return head + inj + rest
def program(src, alias_define):
    vs, vl = gles.compile_stage(0x8B31, source(src, "VERTEX", alias_define))
    if vs is None: raise RuntimeError("VS " + vl[:200])
    fs, fl = gles.compile_stage(0x8B30, source(src, "FRAGMENT", alias_define))
    if fs is None: raise RuntimeError("FS " + fl[:200])
    p = G.glCreateProgram(); G.glAttachShader(p, vs); G.glAttachShader(p, fs)
    for k, n in enumerate([b"VertexCoord", b"TexCoord", b"Color", b"LUTTexCoord"]): G.glBindAttribLocation(p, k, n)
    G.glLinkProgram(p); ok = C.c_int(); G.glGetProgramiv(p, 0x8B82, C.byref(ok))
    if not ok.value: raise RuntimeError("LINK")
    return p
def texture(w, h, data=None, fmt=(RGBA, RGBA, UBYTE)):
    t = C.c_uint(); G.glGenTextures(1, C.byref(t)); G.glBindTexture(TEX2D, t)
    G.glTexImage2D(TEX2D, 0, fmt[0], w, h, 0, fmt[1], fmt[2], data)
    return t.value
def sampler(tex, linear, wrap, mip=False):
    G.glBindTexture(TEX2D, tex)
    if mip: G.glGenerateMipmap(TEX2D)
    mn = (0x2703 if linear else 0x2700) if mip else (0x2601 if linear else 0x2600)
    G.glTexParameteri(TEX2D, 0x2801, mn); G.glTexParameteri(TEX2D, 0x2800, 0x2601 if linear else 0x2600)
    G.glTexParameteri(TEX2D, 0x2802, wrap); G.glTexParameteri(TEX2D, 0x2803, wrap)
def fbo_for(tex):
    f = C.c_uint(); G.glGenFramebuffers(1, C.byref(f)); G.glBindFramebuffer(0x8D40, f)
    G.glFramebufferTexture2D(0x8D40, 0x8CE0, TEX2D, tex, 0)
    st = G.glCheckFramebufferStatus(0x8D40)
    if st != 0x8CD5: raise RuntimeError(f"fbo incomplete {st:#x}")
    return f.value
MVP = (C.c_float*16)(2,0,0,0, 0,2,0,0, 0,0,-1,0, -1,-1,0,1)
VERT = (C.c_float*16)(0,0,0,1, 1,0,0,1, 0,1,0,1, 1,1,0,1)
COL = (C.c_float*16)(*([1.0]*16))
G.glGetActiveUniform.argtypes=[C.c_uint, C.c_uint, C.c_int, C.c_void_p, C.c_void_p, C.c_void_p, C.c_char_p]
_types = {}
def utypes(p):
    if p in _types: return _types[p]
    n = C.c_int(); G.glGetProgramiv(p, 0x8B86, C.byref(n)); d = {}
    for k in range(n.value):
        nm = C.create_string_buffer(256); sz = C.c_int(); ty = C.c_uint(); ln = C.c_int()
        G.glGetActiveUniform(p, k, 256, C.byref(ln), C.byref(sz), C.byref(ty), nm); d[nm.value.decode()] = ty.value
    _types[p] = d; return d
def setnum(p, name, v):
    t = utypes(p).get(name)
    if t is None: return
    loc = G.glGetUniformLocation(p, name.encode())
    if t == 0x1406: G.glUniform1f(loc, float(v))
    else: G.glUniform1i(loc, int(v))
def run(root, rel, frame_img, viewport, frames=3):
    path = os.path.join(root, rel); kv, base_of = parse_preset(path)
    n = int(float(kv["shaders"])); aliases = [kv.get(f"alias{i}", "") for i in range(n)]
    adef = "".join(f"#define {a}_ALIAS\n" for a in aliases if a)
    srcs = [open(os.path.normpath(os.path.join(base_of[f"shader{i}"], kv[f"shader{i}"])), encoding="utf-8", errors="replace").read() for i in range(n)]
    params = {}
    for s in srcs:
        for k, v in params_of(s).items(): params.setdefault(k, v)
    for k in params:
        if k in kv:
            try: params[k] = float(kv[k])
            except ValueError: pass
    progs = [program(s, adef) for s in srcs]
    # LUTs
    luts = {}
    for name in [t.strip() for t in kv.get("textures", "").split(";") if t.strip()]:
        img = Image.open(os.path.normpath(os.path.join(base_of[name], kv[name]))).convert("RGBA")
        arr = np.ascontiguousarray(np.array(img)[::-1])  # GL bottom-up
        t = texture(img.width, img.height, arr.ctypes.data)
        sampler(t, kv.get(f"{name}_linear", "false") == "true", WRAP.get(kv.get(f"{name}_wrap_mode", "clamp_to_border"), 0x812D), kv.get(f"{name}_mipmap", "false") == "true")
        luts[name] = (t, img.width, img.height)
    fw, fh = frame_img.width, frame_img.height
    farr = np.ascontiguousarray(np.array(frame_img.convert("RGBA"))[::-1])
    orig = texture(fw, fh, farr.ctypes.data)
    hist = [texture(fw, fh, farr.ctypes.data) for _ in range(7)]
    # sizes
    sizes = []; cur = (fw, fh)
    for i in range(n):
        last = i == n - 1
        def axis(ax, inp, vp):
            t = kv.get(f"scale_type_{ax}{i}") or kv.get(f"scale_type{i}") or ("" )
            sc = kv.get(f"scale_{ax}{i}") or kv.get(f"scale{i}")
            if not t: return vp if last else inp * (float(sc) if sc else 1.0) if t == "" and not last else inp
            sc = float(sc) if sc else 1.0
            return {"source": inp * sc, "viewport": vp * sc, "absolute": sc}[t]
        if last and not (kv.get(f"scale_type{i}") or kv.get(f"scale_type_x{i}")): w, h = viewport
        else:
            w = axis("x", cur[0], viewport[0]); h = axis("y", cur[1], viewport[1])
        sizes.append((max(1, round(w)), max(1, round(h)))); cur = sizes[-1]
    targets = []
    ext_float = True
    for i in range(n):
        w, h = sizes[i] if i < n - 1 else viewport
        last = i == n - 1
        fl = kv.get(f"float_framebuffer{i}") == "true" and not last; sr = kv.get(f"srgb_framebuffer{i}") == "true" and not last
        fmt = (0x881A, RGBA, 0x140B) if fl else ((0x8C43, RGBA, UBYTE) if sr else (0x8058, RGBA, UBYTE))  # RGBA16F/HALF, SRGB8_A8, RGBA8
        t = texture(w, h, None, fmt); targets.append((t, fbo_for(t), w, h))
    vbuf = []
    def draw_pass(i, fc):
        p = progs[i]; G.glUseProgram(p)
        t, f, ow, oh = targets[i]
        G.glBindFramebuffer(0x8D40, f); G.glViewport(0, 0, ow, oh)
        inp = (orig, fw, fh) if i == 0 else (targets[i-1][0], targets[i-1][2], targets[i-1][3])
        U = lambda name: G.glGetUniformLocation(p, name.encode())
        G.glUniformMatrix4fv(U("MVPMatrix"), 1, 0, MVP)
        G.glUniform2f(U("InputSize"), inp[1], inp[2]); G.glUniform2f(U("TextureSize"), inp[1], inp[2])
        G.glUniform2f(U("OutputSize"), ow, oh)
        mod = int(float(kv.get(f"frame_count_mod{i}", "0") or 0))
        setnum(p, "FrameCount", fc % mod if mod else fc); setnum(p, "FrameDirection", 1)
        for k, v in params.items(): G.glUniform1f(U(k), v)
        unit = [0]
        def bind(tex, names, linear, wrap, mip=False):
            G.glActiveTexture(0x84C0 + unit[0]); sampler(tex, linear, wrap, mip)
            for nm in names: G.glUniform1i(U(nm), unit[0])
            unit[0] += 1
        lin = kv.get(f"filter_linear{i}", "false") == "true"; wr = WRAP.get(kv.get(f"wrap_mode{i}", "clamp_to_border"), 0x812D)
        bind(inp[0], ["Texture"], lin, wr, kv.get(f"mipmap_input{i}") == "true")
        bind(orig, ["OrigTexture", f"PassPrev{i+1}Texture"], lin, wr)
        for pre in ("Orig", f"PassPrev{i+1}"):
            G.glUniform2f(U(pre + "InputSize"), fw, fh); G.glUniform2f(U(pre + "TextureSize"), fw, fh)
        for j in range(i):
            tj = targets[j]; names = [f"Pass{j+1}Texture", f"PassPrev{i-j}Texture"] + ([f"{aliases[j]}Texture"] if aliases[j] else [])
            if any(U(nm) >= 0 for nm in names):
                bind(tj[0], names, kv.get(f"filter_linear{j+1}", "false") == "true", wr)
            for pre in [f"Pass{j+1}", f"PassPrev{i-j}"] + ([aliases[j]] if aliases[j] else []):
                G.glUniform2f(U(pre + "InputSize"), tj[2], tj[3]); G.glUniform2f(U(pre + "TextureSize"), tj[2], tj[3])
        for k, h in enumerate(hist):
            nm = "PrevTexture" if k == 0 else f"Prev{k}Texture"
            if U(nm) >= 0: bind(h, [nm], lin, wr)
            G.glUniform2f(U(nm.replace("Texture", "InputSize")), fw, fh); G.glUniform2f(U(nm.replace("Texture", "TextureSize")), fw, fh)
        for name, (lt, lw, lh) in luts.items():
            if U(name) >= 0: bind(lt, [name], kv.get(f"{name}_linear", "false") == "true", WRAP.get(kv.get(f"{name}_wrap_mode", "clamp_to_border"), 0x812D))
            G.glUniform2f(U(name + "Size"), lw, lh)
        tc = (C.c_float*8)(0,0, 1,0, 0,1, 1,1)
        for loc, data, comps in ((0, VERT, 4), (1, tc, 2), (2, COL, 4), (3, tc, 2)):
            G.glEnableVertexAttribArray(loc); G.glVertexAttribPointer(loc, comps, 0x1406, 0, 0, C.cast(data, C.c_void_p))
        G.glDrawArrays(5, 0, 4)
    G.glBindBuffer(0x8892, 0)
    times = []
    for fc in range(frames):
        t0 = time.perf_counter()
        for i in range(n): draw_pass(i, fc)
        G.glFinish(); times.append(time.perf_counter() - t0)
    err = G.glGetError()
    w, h = viewport; buf = (C.c_ubyte * (w*h*4))()
    G.glBindFramebuffer(0x8D40, targets[-1][1]); G.glReadPixels(0, 0, w, h, RGBA, UBYTE, buf)
    img = np.frombuffer(buf, np.uint8).reshape(h, w, 4)[::-1]
    # cleanup
    for t, f, _, _ in targets:
        G.glDeleteFramebuffers(1, C.byref(C.c_uint(f))); G.glDeleteTextures(1, C.byref(C.c_uint(t)))
    for p in progs: G.glDeleteProgram(p)
    for t in [orig] + hist + [l[0] for l in luts.values()]: G.glDeleteTextures(1, C.byref(C.c_uint(t)))
    return img, times, err, sizes
def test_frame():
    # 256x224 synthetic pixel-art frame: palette blocks, gradient, 1px lines, checker, diagonal.
    a = np.zeros((224, 256, 3), np.uint8)
    pal = [(0,0,0),(255,255,255),(228,0,88),(0,120,248),(0,184,0),(248,184,0),(104,68,252),(252,160,68)]
    for k, c in enumerate(pal): a[8:56, 8+k*30:8+k*30+26] = c
    a[64:96, :, :] = np.linspace(0, 255, 256, dtype=np.uint8)[None, :, None]
    a[104:160:2, 8:120] = 255
    yy, xx = np.mgrid[104:160, 136:248]; a[104:160, 136:248] = (((yy//4 + xx//4) % 2) * 255)[..., None]
    for k in range(48): a[168+k, 16+k*4:20+k*4] = (248, 56, 0)
    a[200:216, 160:240] = (0, 168, 68); a[204:212, 168:232] = (252, 252, 252)
    return Image.fromarray(a)
if __name__ == "__main__":
    root, outp, pngdir = sys.argv[1:4]
    print(gles.context(3, 0)[0], file=sys.stderr)
    os.makedirs(pngdir, exist_ok=True)
    frame = test_frame(); frame.save(os.path.join(pngdir, "_input.png"))
    vp = (1440, 1080)
    with open(outp, "a") as out:
        for rel in sys.argv[4:]:
            rec = {"preset": rel}
            try:
                img, times, err, sizes = run(root, rel, frame, vp)
                rec.update(ok=err == 0, gl_error=err, ms=[round(t*1000, 1) for t in times], sizes=sizes,
                           mean=float(img[..., :3].mean()), black=bool(img[..., :3].max() < 8))
                Image.fromarray(img[..., :3]).resize((480, 360)).save(os.path.join(pngdir, rel.replace("/", "__") + ".png"))
            except Exception as e:
                rec.update(ok=False, error=str(e)[:300])
            out.write(json.dumps(rec) + "\n"); out.flush()
