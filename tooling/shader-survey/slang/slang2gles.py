"""Offline slang -> GLSL ES converter mirroring RetroArch glslang_util.c + shader_gl3.c (glcore).
usage: slang2gles.py <pass.slang> <outdir> [es_version=300]"""
import os, re, sys, subprocess, json, tempfile
FEATURES = ["#define _HAS_ORIGINALASPECT_UNIFORMS", "#define _HAS_FRAMETIME_UNIFORMS",
            "#define _HAS_SENSOR_UNIFORMS", "#define _HAS_SWAPCOUNT_UNIFORM"]
def load(path, root=True, seen=None):
    out = []
    lines = open(path, encoding="utf-8", errors="replace").read().replace("\r", "").split("\n")
    for i, line in enumerate(lines):
        s = line.strip()
        if root and i == 0:
            assert s.startswith("#version"), path
            out.append(s); out += FEATURES; continue
        m = re.match(r'#(include|pragma include_optional)\s+"([^"]+)"', s)
        if m:
            p = os.path.normpath(os.path.join(os.path.dirname(path), m.group(2)))
            if not os.path.exists(p):
                if m.group(1) == "include": raise FileNotFoundError(p)
                continue
            out += load(p, False); continue
        out.append(line)
    return out
def stage_src(lines, stage):
    buf = [lines[0]]; active = True
    for l in lines[1:]:
        s = l.strip()
        if s.startswith("#pragma"):
            if s.startswith("#pragma stage "): active = (s == "#pragma stage " + stage); continue
            if s.startswith("#pragma name ") or s.startswith("#pragma format "): continue
            if s.startswith("#pragma parameter"): 
                if active: buf.append("// " + s)  # glslang ignores unknown pragmas anyway
                continue
        if active: buf.append(l)
    return "\n".join(buf) + "\n"
def run(cmd, inp=None):
    r = subprocess.run(cmd, capture_output=True, text=True, input=inp)
    return r.returncode, r.stdout + r.stderr
def convert(slang, outdir, ver=300):
    os.makedirs(outdir, exist_ok=True)
    base = os.path.splitext(os.path.basename(slang))[0]
    lines = load(slang)
    meta = {"pass": slang, "params": [], "format": None, "name": None}
    for l in lines:
        s = l.strip()
        if s.startswith("#pragma parameter"): meta["params"].append(s[len("#pragma parameter"):].strip())
        if s.startswith("#pragma format "): meta["format"] = s.split()[2]
        if s.startswith("#pragma name "): meta["name"] = s.split()[2]
    res = {}
    spv = {}
    for stage, ext in (("vertex", "vert"), ("fragment", "frag")):
        src = stage_src(lines, stage)
        sp = os.path.join(outdir, f"{base}.{ext}")
        open(sp, "w").write(src)
        code, log = run(["glslangValidator", "-V", "--target-env", "vulkan1.0", "-o", sp + ".spv", sp])
        res[stage + "_glslang"] = (code == 0, log.strip()[-2000:])
        if code: return meta, res
        spv[stage] = sp + ".spv"
    # rename varyings by location like RetroArch (RARCH_VARYING_n) and attributes
    cmds = {}
    for stage in ("vertex", "fragment"):
        code, refl = run(["spirv-cross", spv[stage], "--reflect"])
        r = json.loads(refl)
        args = []
        for io, key in (("in", "inputs"), ("out", "outputs")):
            for v in r.get(key, []):
                if stage == "vertex" and io == "in": continue  # keep attribute names (Position/TexCoord)
                if stage == "fragment" and io == "out": continue
                args += ["--rename-interface-variable", io, str(v["location"]), f"RARCH_VARYING_{v['location']}"]
        res[stage + "_reflect"] = {k: r.get(k) for k in ("inputs", "outputs", "textures", "ubos", "push_constants")}
        cmds[stage] = args
    for stage, ext in (("vertex", "vert"), ("fragment", "frag")):
        out = os.path.join(outdir, f"{base}.{ext}.es{ver}.glsl")
        cmd = ["spirv-cross", spv[stage], "--es", "--version", str(ver), "--output", out] + cmds[stage]
        if ver == 100: cmd += ["--flatten-ubo"]
        code, log = run(cmd)
        res[stage + "_spvc"] = (code == 0, log.strip()[-1500:])
        if code == 0 and os.environ.get("SLOT_FIXUPS", "1") == "1":
            t = open(out).read()
            # RetroArch sets SPVC ES_DEFAULT_FLOAT_PRECISION_HIGHP; CLI 2021 lacks the flag
            t = t.replace("precision mediump float;", "precision highp float;")
            # full-screen quad with w=1: noperspective == smooth; avoids GL_NV_shader_noperspective_interpolation
            t = t.replace("#extension GL_NV_shader_noperspective_interpolation : require\n", "")
            t = re.sub(r"\bnoperspective\s+", "", t)
            open(out, "w").write(t)
    return meta, res
if __name__ == "__main__":
    meta, res = convert(sys.argv[1], sys.argv[2], int(sys.argv[3]) if len(sys.argv) > 3 else 300)
    print(json.dumps({"meta": {k: (v if k != "params" else len(v)) for k, v in meta.items()},
                      "res": {k: (v if not k.endswith("reflect") else "...") for k, v in res.items()}}, indent=1))
