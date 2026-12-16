"""koko-aio manifest generation: RetroArch preset resolution, pass/sampler metadata, semantic map, parameters.

Pure Python, no GL. Follows docs/koko-runner-plan.md section 1 (schema 1) exactly.
Used by build_koko_bundle.py; unit-tested by test_koko_bundle.py.
"""
import hashlib
import json
import os
import re

SCHEMA = 1
WRAP_MAP = {"clamp_to_border": "clamp_to_edge",   # RetroArch GLES3 parity (shader_gl3.c address_to_gl)
            "clamp_to_edge": "clamp_to_edge", "edge": "clamp_to_edge",
            "repeat": "repeat", "mirrored_repeat": "mirrored_repeat"}
SEMANTICS = {"MVP", "SourceSize", "OriginalSize", "OutputSize", "FinalViewportSize", "FrameCount", "FrameDirection",
             "Rotation", "OriginalFPS", "FrameTimeDelta", "CurrentSubFrame", "TotalSubFrames", "OriginalAspect",
             "OriginalAspectRotated"}
INTERNAL_CONSTANTS = {"placeholder", "LedDriveState"}  # fillers koko declares but nothing feeds


def classify_constant(name, plugin_params):
    """Why a UBO member has no source: 'internal' (placeholder, LedDriveState), 'plugin' (parameter declared only by a
    disabled koko plugin file: RetroArch leaves the member 0), 'legacy' (declared in the UBO, no #pragma anywhere)."""
    if name in INTERNAL_CONSTANTS:
        return "internal"
    return "plugin" if name in plugin_params else "legacy"

MODE_S_FORCE = {"DO_BEZEL": 0, "DO_BG_IMAGE": 0, "DO_AMBILIGHT": 0, "DO_BACKDROP": 0,
                "DO_GLOBAL_SHZO": 0, "DO_GAME_GEOM_OVERRIDE": 0, "DO_TILT": 0,
                "ASPECT_X": -9}  # -9 = StretchedAspect: koko fills the viewport (0 would letterbox to 4:3)
SIZES = {"mat4": 64, "vec4": 16, "float": 4, "uint": 4, "int": 4}
ALIGN = {"mat4": 16, "vec4": 16, "float": 4, "uint": 4, "int": 4}
GL_SETS = {"std": [], "nolastfb": ["DISABLE_LAST_FEEDBACK_PASS"]}


class ManifestError(Exception):
    pass


def strip_val(v):
    return v.strip().strip('"').strip()


def as_bool(v):
    return str(v).strip().lower() in ("true", "1")


# ----------------------------------------------------------------------------------------------- preset parsing
def parse_preset(path, kv=None, base=None, files=None, warnings=None, depth=0):
    """RetroArch .slangp rules: #reference relative to the file (missing = warning + skip), later keys override,
    values lose quotes (a stray trailing quote is tolerated), `//` comments dropped. Returns (kv, base, files, warnings);
    base[key] = directory of the file that defined the key."""
    kv = {} if kv is None else kv
    base = {} if base is None else base
    files = [] if files is None else files
    warnings = [] if warnings is None else warnings
    if depth > 16:
        raise ManifestError("#reference nesting too deep: " + path)
    here = os.path.dirname(path)
    files.append(os.path.realpath(path))
    for line in open(path, encoding="utf-8", errors="replace"):
        s = line.strip()
        m = re.match(r'#reference\s+"?([^"]+?)"?\s*$', s)
        if m:
            p = os.path.normpath(os.path.join(here, m.group(1)))
            if not os.path.exists(p):
                warnings.append("missing #reference (skipped like RetroArch): " + p)
                continue
            parse_preset(p, kv, base, files, warnings, depth + 1)
            continue
        s = re.sub(r"//.*", "", s)
        if not s or s[0] == "#" or "=" not in s:
            continue
        k, v = s.split("=", 1)
        k = k.strip()
        kv[k] = strip_val(v)
        base[k] = here
    return kv, base, files, warnings


PASS_KEY = re.compile(r"^(shader|alias|scale_type|scale_type_x|scale_type_y|scale|scale_x|scale_y|filter_linear|wrap_mode|"
                      r"mipmap_input|float_framebuffer|srgb_framebuffer|frame_count_mod)(\d+)$")


def _scale_axis(kv, i, ax, last):
    st = kv.get(f"scale_type_{ax}{i}", kv.get(f"scale_type{i}", "viewport" if last else "source"))
    sc = kv.get(f"scale_{ax}{i}", kv.get(f"scale{i}", "1.0"))
    if st not in ("source", "viewport", "absolute"):
        raise ManifestError(f"pass {i}: bad scale_type {st}")
    f = float(sc)
    if st == "absolute":
        f = int(round(f))
    return {"type": st, "factor": f}


def resolve_preset(path, param_ids):
    """Resolve a preset file into passes/luts/params. `param_ids` = set of #pragma parameter ids."""
    kv, base, files, warnings = parse_preset(path)
    n = int(float(kv.get("shaders", "0") or 0))
    if n <= 0:
        raise ManifestError("no shaders in " + path)
    luts_names = [t.strip() for t in kv.get("textures", "").split(";") if t.strip()]
    lut_keys = set()
    for nm in luts_names:
        for suf in ("", "_linear", "_wrap_mode", "_mipmap"):
            lut_keys.add(nm + suf)
    passes = []
    for i in range(n):
        if f"shader{i}" not in kv:
            raise ManifestError(f"missing shader{i} in {path}")
        last = i == n - 1
        fmt = "RGBA16F" if as_bool(kv.get(f"float_framebuffer{i}", "false")) else "RGBA8"
        if as_bool(kv.get(f"srgb_framebuffer{i}", "false")):
            raise ManifestError(f"pass {i}: srgb_framebuffer unsupported (koko has none)")
        if f"frame_count_mod{i}" in kv:
            raise ManifestError(f"pass {i}: frame_count_mod unsupported")
        passes.append({
            "shader": os.path.normpath(os.path.join(base[f"shader{i}"], kv[f"shader{i}"])),
            "alias": kv.get(f"alias{i}", ""),
            "scale": {"x": _scale_axis(kv, i, "x", last), "y": _scale_axis(kv, i, "y", last)},
            "format": fmt,
            "filter": "linear" if as_bool(kv.get(f"filter_linear{i}", "false")) else "nearest",
            "wrap": WRAP_MAP[kv.get(f"wrap_mode{i}", "clamp_to_edge")],
            "mipmap": as_bool(kv.get(f"mipmap_input{i}", "false")),
        })
    luts = {}
    for nm in luts_names:
        if nm not in kv:
            raise ManifestError(f"texture {nm} has no path in {path}")
        luts[nm] = {"path": os.path.normpath(os.path.join(base[nm], kv[nm])),
                    "filter": "linear" if as_bool(kv.get(nm + "_linear", "false")) else "nearest",
                    "wrap": WRAP_MAP[kv.get(nm + "_wrap_mode", "clamp_to_edge")],
                    "mipmap": as_bool(kv.get(nm + "_mipmap", "false"))}
    params = {}
    unknown = []
    dropped = []
    for k, v in kv.items():
        if k == "shaders" or k == "textures" or k in lut_keys:
            continue
        m = PASS_KEY.match(k)
        if m:
            if int(m.group(2)) >= n:
                unknown.append(k)
            continue
        if k in param_ids:
            params[k] = float(v)
            continue
        if re.fullmatch(r"[A-Z][A-Z0-9_]+", k):
            dropped.append(k)  # stale parameter id no pass declares: RetroArch ignores it as well
            continue
        unknown.append(k)
    if unknown:
        raise ManifestError(f"{path}: unknown preset keys {unknown}")
    if dropped:
        warnings.append(f"{os.path.basename(path)}: ignored undeclared parameters {dropped}")
    return {"n": n, "passes": passes, "luts": luts, "params": params, "files": files, "warnings": warnings}


# --------------------------------------------------------------------------------------------- parameters
PRAGMA = re.compile(r'^#pragma\s+parameter\s+(\w+)\s+"([^"]*)"\s+(\S+)\s+(\S+)\s+(\S+)(?:\s+(\S+))?')


def parse_parameters(pragma_lines):
    """pragma_lines: the text after '#pragma parameter' of each line, in order (first definition wins)."""
    out = {}
    for ln in pragma_lines:
        m = PRAGMA.match("#pragma parameter " + ln.strip())
        if not m:
            raise ManifestError("unparsable #pragma parameter: " + ln)
        pid, label = m.group(1), m.group(2)
        if pid in out:
            continue
        d, lo, hi = float(m.group(3)), float(m.group(4)), float(m.group(5))
        step = float(m.group(6)) if m.group(6) is not None else 0.0
        if step <= 0:
            step = (hi - lo) / 100.0
        d = min(max(d, lo), hi)
        out[pid] = {"id": pid, "label": label, "default": d, "min": lo, "max": hi, "step": step, "header": lo == hi}
    return out


# ------------------------------------------------------------------------------------------ GLSL members
def _decl_body(text, start_re):
    m = re.search(start_re, text)
    if not m:
        return None
    i = text.index("{", m.end() - 1 if text[m.end() - 1] == "{" else m.start())
    j = text.index("}", i)
    return text[i + 1:j]


def _members(body):
    out = []
    for ln in body.split(";"):
        ln = re.sub(r"//.*", "", ln).strip()
        if not ln:
            continue
        ln = re.sub(r"\b(highp|mediump|lowp)\s+", "", ln)
        t, nm = ln.split()
        out.append((t, nm))
    return out


def parse_ubo(glsl):
    """std140 members of `uniform UBO {...}` -> (list of (type,name,offset), end offset)."""
    body = _decl_body(glsl, r"uniform\s+UBO\s*\{")
    if body is None:
        return None
    off = 0
    res = []
    for t, nm in _members(body):
        a = ALIGN[t]
        off = (off + a - 1) // a * a
        res.append((t, nm, off))
        off += SIZES[t]
    return res, off


def parse_push(glsl):
    body = _decl_body(glsl, r"struct\s+Push\s*\{")
    if body is None:
        return None
    return [(t, nm) for t, nm in _members(body)]


def decl_text(glsl):
    """Normalised text of the UBO + Push declarations (identity check across stages)."""
    out = []
    for rx in (r"layout\(std140\)\s*uniform\s+UBO\s*\{", r"struct\s+Push\s*\{"):
        b = _decl_body(glsl, rx)
        out.append(" ".join(f"{t} {n};" for t, n in _members(b)) if b is not None else "")
    return "\n".join(out)


# ------------------------------------------------------------------------------------------- semantics
def member_src(name, aliases, luts, params):
    """Return the SRC object (plan 1.3) for a UBO/push member name or None (-> constant)."""
    if name in SEMANTICS:
        return {"semantic": name}
    m = re.fullmatch(r"PassOutputSize(\d+)", name)
    if m:
        return {"semantic": "AliasSize", "pass": int(m.group(1))}
    m = re.fullmatch(r"PassFeedbackSize(\d+)", name)
    if m:
        return {"semantic": "FeedbackSize", "pass": int(m.group(1))}
    cands = []
    if name.endswith("FeedbackSize") and name[:-12] in aliases:
        cands.append({"semantic": "FeedbackSize", "pass": aliases[name[:-12]]})
    if name.endswith("Size") and name[:-4] in aliases:
        cands.append({"semantic": "AliasSize", "pass": aliases[name[:-4]]})
    if name.endswith("Size") and name[:-4] in luts:
        cands.append({"semantic": "LutSize", "lut": name[:-4]})
    if name in params:
        cands.append({"param": name})
    if len(cands) > 1:
        raise ManifestError(f"member {name} is ambiguous: {cands}")
    if cands:
        return cands[0]
    if re.fullmatch(r"OriginalHistorySize\d+", name):
        raise ManifestError("OriginalHistorySize unsupported in v1: " + name)
    return None


def sampler_src(name, aliases, luts):
    """Classify a top-level sampler name -> (TSRC, rule) with rule in source|original|out|fb|lut."""
    if name == "Source":
        return {"kind": "Source"}, "source"
    if name == "Original":
        return {"kind": "Original"}, "original"
    if re.fullmatch(r"OriginalHistory\d+", name):
        raise ManifestError("OriginalHistory unsupported in v1: " + name)
    m = re.fullmatch(r"PassOutput(\d+)", name)
    if m:
        return {"kind": "PassOutput", "pass": int(m.group(1))}, "out"
    m = re.fullmatch(r"PassFeedback(\d+)", name)
    if m:
        return {"kind": "PassFeedback", "pass": int(m.group(1))}, "fb"
    if name in aliases:
        return {"kind": "PassOutput", "pass": aliases[name]}, "out"
    if name.endswith("Feedback") and name[:-8] in aliases:
        return {"kind": "PassFeedback", "pass": aliases[name[:-8]]}, "fb"
    if name in luts:
        return {"kind": "Lut", "lut": name}, "lut"
    raise ManifestError("sampler without a source: " + name)


def build_binds(passes, luts, sampler_names):
    """passes: resolved passes (root preset). sampler_names[i] = ordered unique sampler names of pass i.
    Implements the sampler-state rules of plan 1.6. Returns (samplers per pass, feedback flags, mip_levels_output)."""
    n = len(passes)
    aliases = {p["alias"]: i for i, p in enumerate(passes) if p["alias"]}
    binds, fbflag, mipout = [], [False] * n, [False] * n
    for i, names in enumerate(sampler_names):
        lst = []
        for nm in names:
            src, rule = sampler_src(nm, aliases, luts)
            if rule == "source":
                p = passes[i]
                st = (p["filter"], p["wrap"], p["mipmap"])
                if i > 0:
                    if p["mipmap"]:
                        mipout[i - 1] = True
                elif p["mipmap"]:
                    raise ManifestError("mipmap_input0 on the Original texture is unsupported")
            elif rule == "original":
                p = passes[0]
                st = (p["filter"], p["wrap"], False)
            elif rule == "out":
                j = src["pass"]
                if j + 1 < n:
                    p = passes[j + 1]
                    st = (p["filter"], p["wrap"], p["mipmap"])
                else:
                    st = ("linear", "clamp_to_edge", False)
                if st[2]:
                    mipout[j] = True
            elif rule == "fb":
                j = src["pass"]
                p = passes[j]
                st = (p["filter"], p["wrap"], False)
                fbflag[j] = True
            else:  # lut
                L = luts[src["lut"]]
                st = (L["filter"], L["wrap"], L["mipmap"])
            lst.append({"name": nm, "src": src, "filter": st[0], "wrap": st[1], "mipmap": bool(st[2])})
        binds.append(lst)
    return binds, fbflag, mipout


# --------------------------------------------------------------------------------------------- hashing
def file_entries(root, rel_paths):
    out = []
    for rel in sorted(rel_paths):
        b = open(os.path.join(root, rel), "rb").read()
        out.append({"path": rel, "bytes": len(b), "sha256": hashlib.sha256(b).hexdigest()})
    return out


def top_sha(files):
    h = hashlib.sha256()
    for f in sorted(files, key=lambda f: f["path"]):
        h.update(f["path"].encode() + b"\0" + f["sha256"].encode() + b"\n")
    return h.hexdigest()


def dumps(m):
    return json.dumps(m, indent=1, ensure_ascii=False) + "\n"
