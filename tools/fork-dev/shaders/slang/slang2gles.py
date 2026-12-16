"""Offline slang -> GLSL ES 3.00 converter mirroring RetroArch glslang_util.c + shader_gl3.c (glcore).

Pipeline per .slang pass: RetroArch-style preprocess (#include / #pragma include_optional, #pragma stage split)
-> glslangValidator (Vulkan SPIR-V) -> spirv-cross --es --version 300 with RARCH_VARYING_<loc> renames -> small
text fix-ups (mediump -> highp, strip noperspective).

Library use (build_koko_bundle.py):  convert_pass(slang_path, workdir, optional_text=None) -> dict
CLI:  slang2gles.py <pass.slang> <outdir> [--define NAME ...]

`optional_text` maps the basename of an `#pragma include_optional` target (e.g. "config-user-optional.txt") to
the text that replaces it ("#define DISABLE_LAST_FEEDBACK_PASS"); that is how the GLSL sets are produced.
"""
import json
import os
import re
import subprocess
import sys

FEATURES = ["#define _HAS_ORIGINALASPECT_UNIFORMS", "#define _HAS_FRAMETIME_UNIFORMS",
            "#define _HAS_SENSOR_UNIFORMS", "#define _HAS_SWAPCOUNT_UNIFORM"]


def load(path, root=True, optional_text=None, opened=None):
    """Return the preprocessed source lines. `opened` (set) collects every real file that was read."""
    out = []
    if opened is not None:
        opened.add(os.path.realpath(path))
    lines = open(path, encoding="utf-8", errors="replace").read().replace("\r", "").split("\n")
    for i, line in enumerate(lines):
        s = line.strip()
        if root and i == 0:
            assert s.startswith("#version"), path
            out.append(s)
            out += FEATURES
            continue
        m = re.match(r'#(include|pragma include_optional)\s+"([^"]+)"', s)
        if m:
            p = os.path.normpath(os.path.join(os.path.dirname(path), m.group(2)))
            if m.group(1) != "include" and optional_text and os.path.basename(p) in optional_text:
                out += optional_text[os.path.basename(p)].split("\n")
                continue
            if not os.path.exists(p):
                if m.group(1) == "include":
                    raise FileNotFoundError(p)
                continue
            out += load(p, False, optional_text, opened)
            continue
        out.append(line)
    return out


def stage_src(lines, stage):
    buf = [lines[0]]
    active = True
    for l in lines[1:]:
        s = l.strip()
        if s.startswith("#pragma"):
            if s.startswith("#pragma stage "):
                active = (s == "#pragma stage " + stage)
                continue
            if s.startswith("#pragma name ") or s.startswith("#pragma format "):
                continue
            if s.startswith("#pragma parameter"):
                if active:
                    buf.append("// " + s)  # glslang ignores unknown pragmas anyway
                continue
        if active:
            buf.append(l)
    return "\n".join(buf) + "\n"


def run(cmd, inp=None):
    r = subprocess.run(cmd, capture_output=True, text=True, input=inp)
    return r.returncode, r.stdout + r.stderr


def tool_versions():
    """Return (glslang, spirv_cross) version strings, e.g. ('15.1.0', '2021.01.15')."""
    code, log = run(["glslangValidator", "--version"])
    m = re.search(r"Glslang Version:\s*\S+:(\S+)", log)
    gl = m.group(1) if m else "unknown"
    sc = "unknown"
    for cmd in (["spirv-cross", "--revision"], ["dpkg-query", "-W", "-f=${Version}", "spirv-cross"]):
        try:
            code, log = run(cmd)
        except OSError:
            continue
        m = re.search(r"(\d{4}\.\d{2}\.\d{2})", log)  # the Debian build prints no revision: fall back to the package
        if m:
            sc = m.group(1)
            break
    return gl, sc


def _highp_blocks(t):
    """Give every float/vec/mat member of `struct Push` and `uniform UBO` an explicit highp.
    The fragment stage already has them (spirv-cross emits highp there); the vertex stage had
    none. Mesa treats both as the same precision, but Adreno (GLES 3.2, V@0800) refuses the link
    with "Uniform params precision mismatch with other stage". Make the two stages textually equal."""
    def fix(m):
        body = re.sub(r"^(\s+)((?:mat\d(?:x\d)?|vec\d|float)\s)", r"\1highp \2", m.group(2), flags=re.M)
        return m.group(1) + body + m.group(3)
    t = re.sub(r"(struct Push\s*\{)(.*?)(\n\};)", fix, t, flags=re.S)
    t = re.sub(r"(uniform UBO\s*\{)(.*?)(\n\};)", fix, t, flags=re.S)
    return t


def fixups(t, ext=None):
    # RetroArch sets SPVC ES_DEFAULT_FLOAT_PRECISION_HIGHP; the CLI of 2021 lacks the flag
    t = t.replace("precision mediump float;", "precision highp float;")
    # full-screen quad with w=1: noperspective == smooth; avoids GL_NV_shader_noperspective_interpolation
    t = t.replace("#extension GL_NV_shader_noperspective_interpolation : require\n", "")
    t = re.sub(r"\bnoperspective\s+", "", t)
    t = _highp_blocks(t)
    if ext == "vert" and "precision highp float;" not in t:
        t = t.replace("#version 300 es\n", "#version 300 es\nprecision highp float;\nprecision highp int;\n", 1)
    return t


def convert_pass(slang, workdir, optional_text=None, ver=300):
    """Convert one .slang. Returns dict(meta, glsl={'vert','frag'}, reflect={'vert','frag'}, opened=set, errors=[])."""
    os.makedirs(workdir, exist_ok=True)
    base = os.path.splitext(os.path.basename(slang))[0]
    opened = set()
    lines = load(slang, True, optional_text, opened)
    meta = {"pass": slang, "params": [], "format": None, "name": None}
    for l in lines:
        s = l.strip()
        if s.startswith("#pragma parameter"):
            meta["params"].append(s[len("#pragma parameter"):].strip())
        if s.startswith("#pragma format "):
            meta["format"] = s.split()[2]
        if s.startswith("#pragma name "):
            meta["name"] = s.split()[2]
    res = {"meta": meta, "glsl": {}, "reflect": {}, "opened": opened, "errors": []}
    spv = {}
    for stage, ext in (("vertex", "vert"), ("fragment", "frag")):
        src = stage_src(lines, stage)
        sp = os.path.join(workdir, f"{base}.{ext}")
        open(sp, "w").write(src)
        code, log = run(["glslangValidator", "-V", "--target-env", "vulkan1.0", "-o", sp + ".spv", sp])
        if code:
            res["errors"].append(f"{base} {stage} glslang: {log.strip()[-1500:]}")
            return res
        spv[stage] = sp + ".spv"
    cmds = {}
    for stage, ext in (("vertex", "vert"), ("fragment", "frag")):
        code, refl = run(["spirv-cross", spv[stage], "--reflect"])
        if code:
            res["errors"].append(f"{base} {stage} reflect: {refl[-800:]}")
            return res
        r = json.loads(refl)
        args = []
        for io, key in (("in", "inputs"), ("out", "outputs")):
            for v in r.get(key, []):
                if stage == "vertex" and io == "in":
                    continue  # keep attribute names (Position/TexCoord)
                if stage == "fragment" and io == "out":
                    continue
                args += ["--rename-interface-variable", io, str(v["location"]), f"RARCH_VARYING_{v['location']}"]
        res["reflect"][ext] = {k: r.get(k) for k in ("inputs", "outputs", "textures", "ubos", "push_constants")}
        cmds[stage] = args
    for stage, ext in (("vertex", "vert"), ("fragment", "frag")):
        out = os.path.join(workdir, f"{base}.{ext}.es{ver}.glsl")
        code, log = run(["spirv-cross", spv[stage], "--es", "--version", str(ver), "--output", out] + cmds[stage])
        if code:
            res["errors"].append(f"{base} {stage} spirv-cross: {log.strip()[-800:]}")
            return res
        res["glsl"][ext] = fixups(open(out).read(), ext)
    return res


if __name__ == "__main__":
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("slang")
    ap.add_argument("outdir")
    ap.add_argument("--define", action="append", default=[], help="define injected via config-user-optional.txt")
    a = ap.parse_args()
    opt = {"config-user-optional.txt": "\n".join(f"#define {d}" for d in a.define)} if a.define else None
    r = convert_pass(a.slang, a.outdir, opt)
    for e in r["errors"]:
        print("ERROR", e)
    for ext, t in r["glsl"].items():
        p = os.path.join(a.outdir, os.path.splitext(os.path.basename(a.slang))[0] + f".{ext}.glsl")
        open(p, "w").write(t)
        print(p, len(t))
    sys.exit(1 if r["errors"] else 0)
