import sys, glob, os, json, ctypes as C
sys.path.insert(0, "/home/claude/wt-320/tooling/shader-survey")
import gles
print(gles.context(3, 0))
g = gles.gles
d = sys.argv[1]
res = {}
for vs in sorted(glob.glob(d + "/*.vert.es300.glsl")):
    base = os.path.basename(vs)[:-len(".vert.es300.glsl")]
    fs = vs.replace(".vert.", ".frag.")
    v, vl = gles.compile_stage(0x8B31, open(vs).read())
    f, fl = gles.compile_stage(0x8B30, open(fs).read())
    ok = v is not None and f is not None
    link = ""
    if ok:
        p = g.glCreateProgram(); g.glAttachShader(p, v); g.glAttachShader(p, f); g.glLinkProgram(p)
        st = C.c_int(); g.glGetProgramiv(p, 0x8B82, C.byref(st))
        if not st.value: ok = False; link = gles._log(g.glGetProgramiv, g.glGetProgramInfoLog, p)
        else:
            n = C.c_int(); g.glGetProgramiv(p, 0x8B86, C.byref(n)); nu = n.value
            g.glGetProgramiv(p, 0x8A36, C.byref(n)); nb = n.value
            link = f"active_uniforms={nu} active_blocks={nb}"
    res[base] = dict(ok=ok, vs=vl[:400], fs=fl[:400], link=link[:400],
                     fs_lines=open(fs).read().count("\n"))
    print(base, "OK" if ok else "FAIL", link, vl[:200], fl[:300])
json.dump(res, open(d + "/../compile-es300.json", "w"), indent=1)
