import os, re, sys, json
def parse(path, kv, files, depth=0):
    base = os.path.dirname(path); files.add(os.path.realpath(path))
    for line in open(path, encoding="utf-8", errors="replace"):
        s = line.strip()
        m = re.match(r'#reference\s+"([^"]+)"', s)
        if m:
            p = os.path.normpath(os.path.join(base, m.group(1)))
            if os.path.exists(p): parse(p, kv, files, depth+1)
            continue
        s = re.sub(r'//.*', '', s)
        if not s or s[0] == '#' or '=' not in s: continue
        k, v = s.split('=', 1); kv[k.strip()] = (v.strip().strip('"').strip(), base)
    return kv
K = "/home/claude/ext/koko-aio-slang"
shader_files = set()
for dp, dn, fn in os.walk(K + "/shaders-ng"):
    for f in fn: shader_files.add(os.path.realpath(os.path.join(dp, f)))
for f in os.listdir(K + "/config"):
    p = os.path.join(K, "config", f)
    if os.path.isfile(p): shader_files.add(os.path.realpath(p))
def closure(presets):
    files = set(); tex = set()
    for p in presets:
        kv = parse(p, {}, files)
        for t in kv.get("textures", ("", ""))[0].split(";"):
            t = t.strip()
            if t: tex.add(os.path.realpath(os.path.normpath(os.path.join(kv[t][1], kv[t][0]))))
    sz = lambda S: sum(os.path.getsize(f) for f in S)
    return dict(presets=len(presets), preset_files=len(files), preset_bytes=sz(files), shader_bytes=sz(shader_files),
                textures=len(tex), texture_bytes=sz(tex), total=sz(files)+sz(shader_files)+sz(tex), tex_list=sorted(tex))
sets = json.load(open(sys.argv[1]))
for name, presets in sets.items():
    r = closure(presets)
    print(name, {k: (round(v/1e6, 2) if k.endswith("bytes") or k == "total" else v) for k, v in r.items() if k != "tex_list"})
    if len(sys.argv) > 2: print("   ", [os.path.relpath(t, "/home/claude/ext") + " %.2fMB" % (os.path.getsize(t)/1e6) for t in r["tex_list"]])
