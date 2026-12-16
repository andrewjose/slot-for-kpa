"""Prototype slang(-converted) multipass renderer: feedback, aliases, LUTs, UBO by offsets, push struct.
python3 -I slang_render.py <koko_root> <conv_es300_dir> <preset rel> <vw> <vh> <frames> <out.png> [KEY=VAL overrides...]"""
import os, re, sys, json, time, ctypes as C
sys.path.insert(0, "/home/claude/wt-320/tooling/shader-survey"); import gles
from PIL import Image
import numpy as np
G = gles.gles
vp_ = C.c_void_p
for f, a in {"glGetUniformLocation": [C.c_uint, C.c_char_p], "glGetUniformBlockIndex": [C.c_uint, C.c_char_p]}.items():
    getattr(G, f).argtypes = a
G.glGetUniformBlockIndex.restype = C.c_uint
G.glUniform1f.argtypes=[C.c_int, C.c_float]; G.glUniform4f.argtypes=[C.c_int]+[C.c_float]*4
G.glUniform1i.argtypes=[C.c_int, C.c_int]; G.glUniform1ui.argtypes=[C.c_int, C.c_uint]
G.glUniformMatrix4fv.argtypes=[C.c_int, C.c_int, C.c_ubyte, vp_]
G.glVertexAttribPointer.argtypes=[C.c_uint, C.c_int, C.c_uint, C.c_ubyte, C.c_int, vp_]
G.glTexImage2D.argtypes=[C.c_uint]+[C.c_int]*5+[C.c_uint, C.c_uint, vp_]
G.glReadPixels.argtypes=[C.c_int]*4+[C.c_uint, C.c_uint, vp_]
G.glBufferData.argtypes=[C.c_uint, C.c_ssize_t, vp_, C.c_uint]
G.glBindBufferBase.argtypes=[C.c_uint, C.c_uint, C.c_uint]
G.glUniformBlockBinding.argtypes=[C.c_uint, C.c_uint, C.c_uint]
G.glGetActiveUniformBlockiv.argtypes=[C.c_uint, C.c_uint, C.c_uint, vp_]
G.glGetActiveUniformsiv.argtypes=[C.c_uint, C.c_int, vp_, C.c_uint, vp_]
G.glGetActiveUniform.argtypes=[C.c_uint, C.c_uint, C.c_int, vp_, vp_, vp_, C.c_char_p]
TEX2D=0x0DE1
WRAP={"clamp_to_border":0x812F,  # RetroArch glcore on GLES3 maps border->edge (shader_gl3.c address_to_gl)
      "clamp_to_edge":0x812F,"repeat":0x2901,"mirrored_repeat":0x8370}
def strip(v): return v.strip().strip('"').strip()
def parse(path, kv, depth=0):
    base = os.path.dirname(path)
    for line in open(path, encoding="utf-8", errors="replace"):
        s = line.strip()
        m = re.match(r'#reference\s+"([^"]+)"', s)
        if m:
            p = os.path.normpath(os.path.join(base, m.group(1)))
            if not os.path.exists(p): print('WARN missing #reference (skipped like RetroArch):', p, file=sys.stderr); continue
            parse(p, kv, depth+1); continue
        s = re.sub(r'//.*', '', s)
        if not s or s[0] == '#' or '=' not in s: continue
        k, v = s.split('=', 1); k = k.strip(); v = strip(v)
        if re.match(r'shader\d+$', k): v = os.path.normpath(os.path.join(base, v))
        kv[k] = v; kv.setdefault('__base', {})[k] = base
    return kv
def tex(w, h, fl):
    t = C.c_uint(); G.glGenTextures(1, C.byref(t)); G.glBindTexture(TEX2D, t)
    if fl: G.glTexImage2D(TEX2D, 0, 0x881A, w, h, 0, 0x1908, 0x140B, None)  # RGBA16F, HALF_FLOAT
    else: G.glTexImage2D(TEX2D, 0, 0x8058, w, h, 0, 0x1908, 0x1401, None)   # RGBA8
    return t.value
def fbo(t):
    f = C.c_uint(); G.glGenFramebuffers(1, C.byref(f)); G.glBindFramebuffer(0x8D40, f)
    G.glFramebufferTexture2D(0x8D40, 0x8CE0, TEX2D, t, 0)
    st = G.glCheckFramebufferStatus(0x8D40); assert st == 0x8CD5, hex(st)
    return f.value
def samp(t, lin, wrap, mip):
    G.glBindTexture(TEX2D, t)
    G.glTexParameteri(TEX2D, 0x2801, (0x2703 if lin else 0x2700) if mip else (0x2601 if lin else 0x2600))
    G.glTexParameteri(TEX2D, 0x2800, 0x2601 if lin else 0x2600)
    G.glTexParameteri(TEX2D, 0x2802, wrap); G.glTexParameteri(TEX2D, 0x2803, wrap)
def load_img(path):
    im = Image.open(path).convert("RGBA"); w, h = im.size  # Vulkan convention: row 0 = top, no flip
    t = C.c_uint(); G.glGenTextures(1, C.byref(t)); G.glBindTexture(TEX2D, t)
    b = im.tobytes(); G.glTexImage2D(TEX2D, 0, 0x8058, w, h, 0, 0x1908, 0x1401, b)
    return t.value, w, h
def program(conv, slang):
    b = os.path.splitext(os.path.basename(slang))[0]
    vs, vl = gles.compile_stage(0x8B31, open(f"{conv}/{b}.vert.es300.glsl").read()); assert vs, vl
    fs, fl = gles.compile_stage(0x8B30, open(f"{conv}/{b}.frag.es300.glsl").read()); assert fs, fl
    p = G.glCreateProgram(); G.glAttachShader(p, vs); G.glAttachShader(p, fs)
    G.glBindAttribLocation(p, 0, b"Position"); G.glBindAttribLocation(p, 1, b"TexCoord")
    G.glLinkProgram(p); ok = C.c_int(); G.glGetProgramiv(p, 0x8B82, C.byref(ok)); assert ok.value
    # UBO layout
    bi = G.glGetUniformBlockIndex(p, b"UBO"); ubo = None
    if bi != 0xFFFFFFFF:
        sz = C.c_int(); G.glGetActiveUniformBlockiv(p, bi, 0x8A40, C.byref(sz))
        G.glUniformBlockBinding(p, bi, 0)
        n = C.c_int(); G.glGetProgramiv(p, 0x8B86, C.byref(n)); offs = {}
        for k in range(n.value):
            nm = C.create_string_buffer(256); s_ = C.c_int(); ty = C.c_uint(); ln = C.c_int()
            G.glGetActiveUniform(p, k, 256, C.byref(ln), C.byref(s_), C.byref(ty), nm)
            idx = (C.c_uint*1)(k); o = (C.c_int*1)(); blk = (C.c_int*1)()
            G.glGetActiveUniformsiv(p, 1, idx, 0x8A3A, blk)
            G.glGetActiveUniformsiv(p, 1, idx, 0x8A3B, o)
            if blk[0] == bi: offs[nm.value.decode().split('.')[-1]] = (o[0], ty.value)
        ubo = (sz.value, offs)
    # push struct + samplers
    n = C.c_int(); G.glGetProgramiv(p, 0x8B86, C.byref(n)); uni = {}
    for k in range(n.value):
        nm = C.create_string_buffer(256); s_ = C.c_int(); ty = C.c_uint(); ln = C.c_int()
        G.glGetActiveUniform(p, k, 256, C.byref(ln), C.byref(s_), C.byref(ty), nm)
        name = nm.value.decode(); loc = G.glGetUniformLocation(p, name.encode())
        if loc >= 0: uni[name] = (loc, ty.value)
    return p, ubo, uni
def pragma_defaults(root):
    d = {}
    for m in re.finditer(r'#pragma\s+parameter\s+(\w+)\s+"[^"]*"\s+([-\d.eE+]+)', open("/home/claude/ext/koko-aio-slang/shaders-ng/config.inc").read()):
        d.setdefault(m.group(1), float(m.group(2)))
    return d
PERPASS = {} if os.environ.get('PERPASS') else None
PP=[0.0]
def main():
    root, conv, rel, vw, vh, frames, outpng = sys.argv[1:8]; vw, vh, frames = int(vw), int(vh), int(frames)
    ov = dict(a.split('=', 1) for a in sys.argv[8:])
    inw, inh = int(ov.pop('INW', 256)), int(ov.pop('INH', 224))
    print(gles.context(3, 0)[0], file=sys.stderr)
    kv = parse(os.path.join(root, rel), {})
    n = int(float(kv['shaders']))
    params = pragma_defaults(root)
    for k in list(params): 
        if k in kv: params[k] = float(kv[k])
    for k, v in ov.items(): params[k] = float(v)
    luts = {}
    for name in [t.strip() for t in kv.get('textures', '').split(';') if t.strip()]:
        t, w, h = load_img(os.path.normpath(os.path.join(kv['__base'][name], kv[name])))
        mip = kv.get(f"{name}_mipmap") == "true"
        if mip: G.glBindTexture(TEX2D, t); G.glGenerateMipmap(TEX2D)
        samp(t, kv.get(f"{name}_linear") == "true", WRAP.get(kv.get(f"{name}_wrap_mode", "clamp_to_edge"), 0x812F), mip)
        luts[name] = (t, w, h)
    # input frame (same synthetic frame as the GLSL survey)
    sys.path.insert(0, "/home/claude/wt-320/tooling/shader-survey")
    a = np.zeros((inh, inw, 3), np.uint8)
    pal = [(0,0,0),(255,255,255),(228,0,88),(0,120,248),(0,184,0),(248,184,0),(104,68,252),(252,160,68)]
    for k, c in enumerate(pal): a[8:56, 8+k*30:8+k*30+26] = c
    a[64:96, :, :] = np.linspace(0, 255, inw, dtype=np.uint8)[None, :, None]
    a[104:160:2, 8:120] = 255
    x1 = min(248, inw); yy, xx = np.mgrid[104:min(160,inh), 136:x1]; a[104:min(160,inh), 136:x1] = (((yy//4 + xx//4) % 2) * 255)[..., None]
    orig = C.c_uint(); G.glGenTextures(1, C.byref(orig)); G.glBindTexture(TEX2D, orig)
    rgba = np.dstack([a, np.full((inh, inw), 255, np.uint8)]).tobytes()
    G.glTexImage2D(TEX2D, 0, 0x8058, inw, inh, 0, 0x1908, 0x1401, rgba); orig = orig.value
    passes = []; sizes = []; pw, ph = inw, inh
    for i in range(n):
        st = kv.get(f"scale_type{i}", "viewport" if i == n-1 else "source")
        stx = kv.get(f"scale_type_x{i}", st); sty = kv.get(f"scale_type_y{i}", st)
        sx = float(kv.get(f"scale_x{i}", kv.get(f"scale{i}", 1))); sy = float(kv.get(f"scale_y{i}", kv.get(f"scale{i}", 1)))
        def dim(t, s, prev, vpd): return int(round(prev*s)) if t == "source" else (int(round(vpd*s)) if t == "viewport" else int(s))
        w, h = dim(stx, sx, pw, vw), dim(sty, sy, ph, vh)
        fl = kv.get(f"float_framebuffer{i}", "false") == "true"
        alias = kv.get(f"alias{i}", "")
        t0, t1 = tex(w, h, fl), tex(w, h, fl)   # current + feedback (ping-pong)
        p, ubo, uni = program(conv, kv[f"shader{i}"])
        passes.append(dict(w=w, h=h, fl=fl, alias=alias, tex=[t0, t1], fbo=[fbo(t0), fbo(t1)], p=p, ubo=ubo, uni=uni,
                           lin=kv.get(f"filter_linear{i}", "false") == "true",
                           wrap=WRAP.get(kv.get(f"wrap_mode{i}", "clamp_to_edge"), 0x812F),
                           mip=kv.get(f"mipmap_input{i}", "false") == "true"))
        sizes.append((os.path.basename(kv[f"shader{i}"]), w, h, "RGBA16F" if fl else "RGBA8"))
        pw, ph = w, h
    ubuf = C.c_uint(); G.glGenBuffers(1, C.byref(ubuf))
    G.glDisable(0x0B71); G.glDisable(0x0BE2)
    pos = (C.c_float*16)(0,0,0,1, 1,0,0,1, 0,1,0,1, 1,1,0,1); tc = (C.c_float*8)(0,0, 1,0, 0,1, 1,1)
    MVP = [2,0,0,0, 0,2,0,0, 0,0,1,0, -1,-1,0,1]
    alias_idx = {ps['alias']: i for i, ps in enumerate(passes) if ps['alias']}
    def vec4(w, h): return (w, h, 1.0/w, 1.0/h)
    def draw(fc):
        cur = fc % 2
        G.glFinish(); PP[0]=time.perf_counter()
        for i, ps in enumerate(passes):
            G.glBindFramebuffer(0x8D40, ps['fbo'][cur]); G.glViewport(0, 0, ps['w'], ps['h'])
            G.glUseProgram(ps['p'])
            src = (orig, inw, inh) if i == 0 else (passes[i-1]['tex'][cur], passes[i-1]['w'], passes[i-1]['h'])
            sem = {"MVP": MVP, "SourceSize": vec4(src[1], src[2]), "OriginalSize": vec4(inw, inh),
                   "OutputSize": vec4(ps['w'], ps['h']), "FinalViewportSize": vec4(vw, vh),
                   "FrameCount": fc, "FrameDirection": 1, "Rotation": 0, "CurrentSubFrame": 1, "TotalSubFrames": 1,
                   "OriginalFPS": 60.0, "FrameTimeDelta": 16667, "OriginalAspect": inw/inh*1.0, "OriginalAspectRotated": inw/inh*1.0}
            for a_, j in alias_idx.items():
                sem[a_ + "Size"] = vec4(passes[j]['w'], passes[j]['h']); sem[a_ + "FeedbackSize"] = sem[a_ + "Size"]
            for j in range(len(passes)): sem[f"PassOutputSize{j}"] = vec4(passes[j]['w'], passes[j]['h'])
            for name, (_, w, h) in luts.items(): sem[name + "Size"] = vec4(w, h)
            def value(name):
                if name in sem: return sem[name]
                if name in params: return params[name]
                return None
            if ps['ubo']:
                size, offs = ps['ubo']; buf = bytearray(size)
                for name, (o, ty) in offs.items():
                    v = value(name)
                    if v is None: continue
                    if ty == 0x1406: buf[o:o+4] = np.float32(v).tobytes()
                    elif ty == 0x1405: buf[o:o+4] = np.uint32(int(v)).tobytes()
                    elif ty == 0x1404: buf[o:o+4] = np.int32(int(v)).tobytes()
                    elif ty == 0x8B52: buf[o:o+16] = np.array(v, np.float32).tobytes()
                    elif ty == 0x8B5C: buf[o:o+64] = np.array(v, np.float32).tobytes()
                G.glBindBuffer(0x8A11, ubuf); bb = (C.c_ubyte*size).from_buffer(buf)
                G.glBufferData(0x8A11, size, bb, 0x88E8); G.glBindBufferBase(0x8A11, 0, ubuf.value)
            unit = 0
            for name, (loc, ty) in ps['uni'].items():
                if ty == 0x8B5E:  # sampler2D
                    t = None; lin, wrap, mip = True, 0x812F, False
                    if name == "Source": t = src[0]; lin, wrap, mip = ps['lin'], ps['wrap'], ps['mip']
                    elif name == "Original": t = orig
                    elif name in luts: t = luts[name][0]; G.glActiveTexture(0x84C0+unit); G.glBindTexture(TEX2D, t); G.glUniform1i(loc, unit); unit += 1; continue
                    elif name.endswith("Feedback") and name[:-8] in alias_idx:
                        j = alias_idx[name[:-8]]; t = passes[j]['tex'][1-cur]
                        lin, wrap = passes[j]['lin'], passes[j]['wrap']
                    elif name in alias_idx:
                        j = alias_idx[name]; t = passes[j]['tex'][cur]
                        lin, wrap = (passes[j+1]['lin'], passes[j+1]['wrap']) if j+1 < len(passes) else (True, 0x812F)
                        mip = j+1 < len(passes) and passes[j+1]['mip']
                    if t is None: print("unbound sampler", name, file=sys.stderr); continue
                    G.glActiveTexture(0x84C0+unit); samp(t, lin, wrap, mip); G.glUniform1i(loc, unit); unit += 1
                elif name.startswith("params."):
                    v = value(name[7:])
                    if v is None: continue
                    if ty == 0x1406: G.glUniform1f(loc, float(v))
                    elif ty == 0x1405: G.glUniform1ui(loc, int(v))
                    elif ty == 0x1404: G.glUniform1i(loc, int(v))
                    elif ty == 0x8B52: G.glUniform4f(loc, *map(float, v))
                    elif ty == 0x8B5C: G.glUniformMatrix4fv(loc, 1, 0, (C.c_float*16)(*v))
            for loc, data, comps in ((0, pos, 4), (1, tc, 2)):
                G.glEnableVertexAttribArray(loc); G.glVertexAttribPointer(loc, comps, 0x1406, 0, 0, C.cast(data, vp_))
            G.glDrawArrays(5, 0, 4)
            if PERPASS is not None:
                G.glFinish(); tnow=time.perf_counter(); PERPASS.setdefault(i,[]).append(tnow-PP[0]); PP[0]=tnow
            if i+1 < n and passes[i+1]['mip']:
                G.glBindTexture(TEX2D, ps['tex'][cur]); G.glGenerateMipmap(TEX2D)
    # mipmapped alias used before mipmap gen in same frame (colortools) also needs mips for feedback; fine for prototype
    times = []
    for fc in range(frames):
        t0 = time.perf_counter(); draw(fc); G.glFinish(); times.append(time.perf_counter() - t0)
        if os.environ.get('DBGF'):
            b2=(C.c_ubyte*(vw*vh*4))(); G.glBindFramebuffer(0x8D40, passes[-1]['fbo'][fc%2]); G.glReadPixels(0,0,vw,vh,0x1908,0x1401,b2)
            print('frame', fc, np.frombuffer(b2,np.uint8).reshape(vh,vw,4)[...,:3].mean(), file=sys.stderr)
    err = G.glGetError()
    if os.environ.get('DBG'):
        for i, ps in enumerate(passes):
            G.glBindFramebuffer(0x8D40, ps['fbo'][(frames-1)%2]); w,h=ps['w'],ps['h']
            if ps['fl']:
                fb=(C.c_float*(w*h*4))(); G.glReadPixels(0,0,w,h,0x1908,0x1406,fb); arr=np.frombuffer(fb,np.float32).reshape(h,w,4)
            else:
                fb=(C.c_ubyte*(w*h*4))(); G.glReadPixels(0,0,w,h,0x1908,0x1401,fb); arr=np.frombuffer(fb,np.uint8).reshape(h,w,4)/255.0
            print(i, sizes[i][0], 'rgb mean %.3f max %.3f a %.3f'%(arr[...,:3].mean(),arr[...,:3].max(),arr[...,3].mean()), 'err', G.glGetError(), file=sys.stderr)
    last = passes[-1]; cur = (frames-1) % 2
    buf = (C.c_ubyte*(vw*vh*4))(); G.glBindFramebuffer(0x8D40, last['fbo'][cur])
    G.glReadPixels(0, 0, vw, vh, 0x1908, 0x1401, buf)
    img = np.frombuffer(buf, np.uint8).reshape(vh, vw, 4)
    Image.fromarray(img[..., :3].copy()).save(outpng)
    fb_bytes = sum(ps['w']*ps['h']*(8 if ps['fl'] else 4)*2 for ps in passes)
    print(json.dumps(dict(preset=rel, vp=[vw, vh], inp=[inw, inh], gl_error=err, ms=[round(t*1000, 1) for t in times],
        mean=float(img[..., :3].mean()), black=bool(img[..., :3].max() < 8), sizes=sizes, fbo_bytes_pingpong=fb_bytes,
        overrides=ov, perpass_ms={sizes[i][0]: round(1000*sorted(v[-12:])[len(v[-12:])//2],2) for i,v in (PERPASS or {}).items()})))
main()
