import os, re, sys, json, collections, zlib
sys.path.insert(0, "/tmp/survey")
import gles
ROOT = sys.argv[1]
OUT = sys.argv[2]

def parse_kv(path, seen=None):
    """Parse a .glslp with #reference support. Returns dict, list of files, errors."""
    seen = seen or set()
    kv, refs, errs = {}, [], []
    path = os.path.normpath(path)
    if path in seen: errs.append("reference loop"); return kv, refs, errs
    seen.add(path)
    try: text = open(path, encoding="utf-8", errors="replace").read()
    except OSError as e: errs.append(f"missing preset {path}"); return kv, refs, errs
    base = os.path.dirname(path)
    for line in text.splitlines():
        s = line.strip()
        if s.startswith("#reference"):
            m = re.match(r'#reference\s+"?([^"]+)"?', s)
            rp = os.path.normpath(os.path.join(base, m.group(1).strip()))
            refs.append(rp)
            k2, r2, e2 = parse_kv(rp, seen)
            # referenced values are resolved relative to the referenced file
            kv.update(k2); refs += r2; errs += e2
            continue
        if not s or s.startswith("#") or s.startswith("//"): continue
        m = re.match(r'([A-Za-z0-9_]+)\s*=\s*(.*)$', s)
        if not m: continue
        k, v = m.group(1), m.group(2).strip()
        v = re.split(r'\s+#|\s+//', v)[0].strip() if not v.startswith('"') else v
        v = v.strip('"').strip()
        # Paths resolve relative to the file they were written in.
        if re.fullmatch(r'shader\d+', k) or (k not in ("shaders","textures","parameters") and kv.get("__tex_names__") and k in kv["__tex_names__"]):
            v = ("@", base, v)
        if k == "textures":
            kv["__tex_names__"] = [t.strip() for t in v.split(";") if t.strip()]
        kv[k] = v if not isinstance(v, tuple) else os.path.normpath(os.path.join(v[1], v[2]))
        if k not in ("shaders","textures","parameters") and not re.fullmatch(r'shader\d+', k) and not k.startswith("__"):
            kv["__base_" + k] = base
    return kv, refs, errs

COMMENT = re.compile(r'/\*.*?\*/|//[^\n]*', re.S)
FEATURES = {
    "history(PrevN)": r'\bPrev[1-6]?(Texture|TexCoord|TextureSize|InputSize)\b',
    "PassPrevN": r'\bPassPrev\d+(Texture|TexCoord)\b',
    "PassN": r'\bPass\d+(Texture|TexCoord)\b',
    "Orig*": r'\bOrig(Texture|InputSize|TextureSize|TexCoord)\b',
    "Feedback": r'Feedback',
    "derivatives": r'\b(dFdx|dFdy|fwidth)\s*\(',
    "textureLod/Grad": r'\b(texture2DLod|textureLod|textureGrad|texture2DGrad)\w*\s*\(',
    "#extension": r'#extension',
    "texelFetch/textureSize": r'\b(texelFetch|textureSize)\s*\(',
    "bitwise/uint": r'\buint\b|\buvec\d\b|<<|>>|\^(?!=)',
}
def versions(src):
    m = re.search(r'#version\s+(\d+)(\s+es)?', src)
    return (m.group(1) + (" es" if m.group(2) else "")) if m else "none"

def main():
    print(gles.context(3, 0))
    presets = sorted(os.path.join(dp, f) for dp, _, fs in os.walk(ROOT) for f in fs if f.endswith(".glslp") and ".git" not in dp)
    compiled = {}   # (glsl path, alias_define) -> (ok, log)
    compiled100 = {}
    results = []
    feat_count = collections.Counter(); blockers = collections.Counter()
    versions_c = collections.Counter(); err_kinds = collections.Counter()
    for p in presets:
        rel = os.path.relpath(p, ROOT)
        kv, refs, errs = parse_kv(p)
        r = {"preset": rel, "errors": list(errs), "features": set(), "files": set(), "refs": [os.path.relpath(x, ROOT) for x in refs]}
        r["files"].add(p); r["files"].update(x for x in refs if os.path.exists(x))
        try: n = int(kv.get("shaders", "0"))
        except ValueError: n = 0; r["errors"].append("bad shaders count")
        r["passes"] = n
        aliases = [kv.get(f"alias{i}", "") for i in range(n)]
        alias_define = "".join(f"#define {a}_ALIAS\n" for a in aliases if a)
        if n == 0: r["errors"].append("no passes")
        if n > 4: r["features"].add(">4 passes")
        if n > 8: r["features"].add(">8 passes")
        for i in range(n):
            sp = kv.get(f"shader{i}")
            if not sp or not os.path.exists(sp):
                r["errors"].append(f"missing shader{i}: {sp}"); continue
            if not sp.endswith(".glsl"):
                r["errors"].append(f"non-glsl shader{i}"); continue
            r["files"].add(sp)
            src = open(sp, encoding="utf-8", errors="replace").read()
            versions_c[versions(src)] += 1
            body = COMMENT.sub("", src)
            for f, rx in FEATURES.items():
                if re.search(rx, body): r["features"].add(f)
            for a in aliases:
                if a and re.search(r'\b' + re.escape(a) + r'(Texture|TexCoord|InputSize|TextureSize)\b', body):
                    r["features"].add("alias refs")
            if re.search(r'#include', body): r["features"].add("#include")
            st = kv.get(f"scale_type{i}") or kv.get(f"scale_type_x{i}") or kv.get(f"scale_type_y{i}")
            for axis in ("", "_x", "_y"):
                t = kv.get(f"scale_type{axis}{i}")
                if t: r["features"].add(f"scale:{t}")
            if kv.get(f"float_framebuffer{i}") == "true": r["features"].add("float_framebuffer")
            if kv.get(f"srgb_framebuffer{i}") == "true": r["features"].add("srgb_framebuffer")
            if kv.get(f"mipmap_input{i}") == "true": r["features"].add("mipmap_input")
            if kv.get(f"frame_count_mod{i}"): r["features"].add("frame_count_mod")
            w = kv.get(f"wrap_mode{i}")
            if w: r["features"].add(f"wrap:{w}")
            key = (sp, alias_define)
            if key not in compiled: compiled[key] = gles.build(src, alias_define, es3=True)
            ok, log = compiled[key]
            if not ok:
                r["errors"].append(f"compile pass{i} {os.path.relpath(sp, ROOT)}: {log.strip()[:300]}")
                first = log.strip().splitlines()[0] if log.strip() else "?"
                err_kinds[re.sub(r'\d+:\d+(\(\d+\))?', '', first)[:90]] += 1
            if key not in compiled100: compiled100[key] = gles.build(src, alias_define, es3=False)
            if not compiled100[key][0]: r["features"].add("not-ES2")
        texnames = [t.strip() for t in kv.get("textures", "").split(";") if t.strip()]
        if texnames: r["features"].add("LUT")
        for t in texnames:
            tp = kv.get(t)
            if not tp or not os.path.exists(tp): r["errors"].append(f"missing LUT {t}: {tp}"); continue
            r["files"].add(tp)
            if kv.get(f"{t}_mipmap") == "true": r["features"].add("LUT mipmap")
            if not tp.lower().endswith(".png"): r["features"].add("LUT non-png:" + os.path.splitext(tp)[1].lower())
        if kv.get("parameters"): r["features"].add("param overrides")
        for f in r["features"]: feat_count[f] += 1
        results.append(r)
    # sizes
    def fsize(f): return os.path.getsize(f)
    def zsize(f): return len(zlib.compress(open(f, "rb").read(), 9))
    zc = {}
    for r in results:
        for f in r["files"]:
            if f not in zc: zc[f] = (fsize(f), zsize(f))
        r["raw"] = sum(zc[f][0] for f in r["files"]); r["z"] = sum(zc[f][1] for f in r["files"])
        r["ok"] = not r["errors"]
    json.dump({"results": [dict(r, features=sorted(r["features"]), files=sorted(os.path.relpath(f, ROOT) for f in r["files"])) for r in results],
               "zc": {os.path.relpath(k, ROOT): v for k, v in zc.items()},
               "feat": feat_count, "versions": versions_c, "err_kinds": err_kinds.most_common(40),
               "compiled_unique": len(compiled), "compiled_fail": sum(1 for v in compiled.values() if not v[0]),
               "compiled100_fail": sum(1 for v in compiled100.values() if not v[0])},
              open(OUT, "w"), indent=1, default=list)
    ok = [r for r in results if r["ok"]]
    print("presets", len(results), "clean (parse+all passes compile on GLES3)", len(ok))
    print("unique (glsl,alias) compiled", len(compiled), "failed ES3", sum(1 for v in compiled.values() if not v[0]),
          "failed ES2(#version 100)", sum(1 for v in compiled100.values() if not v[0]))
    print("versions", versions_c.most_common())
    print("features:"); [print(f"  {k}: {v}") for k, v in feat_count.most_common()]
    print("error kinds:"); [print(f"  {v} {k}") for k, v in err_kinds.most_common(25)]
main()
