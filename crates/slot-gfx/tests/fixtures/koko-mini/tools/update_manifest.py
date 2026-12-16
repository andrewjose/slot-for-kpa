import json, hashlib, os, sys
root = sys.argv[1]
p = os.path.join(root, "manifest.json")
m = json.load(open(p))
force = ["DO_BEZEL","DO_BG_IMAGE","DO_AMBILIGHT","DO_BACKDROP","DO_GLOBAL_SHZO","DO_GAME_GEOM_OVERRIDE","DO_TILT"]
ids = {q["id"] for q in m["parameters"]}
for f in force:
    if f not in ids:
        m["parameters"].append({"id": f, "label": f + " (fixture, unused)", "default": 1.0, "min": 0.0, "max": 1.0, "step": 1.0, "header": False})
m["mode_s"]["force"] = {f: 0 for f in force}
for pr in m["presets"]:
    if pr["id"] == "mini-nofb":
        pr["params"] = {"PARAM_B": 0.5}
files = []
for d, _, fs in os.walk(os.path.join(root, "glsl")):
    for f in fs:
        full = os.path.join(d, f); rel = os.path.relpath(full, root)
        b = open(full, "rb").read()
        files.append({"path": rel, "bytes": len(b), "sha256": hashlib.sha256(b).hexdigest()})
files.sort(key=lambda x: x["path"])
m["files"] = files
m["sha256"] = hashlib.sha256("".join(f"{f['path']}\0{f['sha256']}\n" for f in files).encode()).hexdigest()
json.dump(m, open(p, "w"), indent=1)
open(p, "a").write("\n")
