import sys, os, json, glob
sys.path.insert(0, "/home/claude/kscripts")
from slang2gles import convert
root, outroot = sys.argv[1], sys.argv[2]
passes = sys.argv[3:]
summary = {}
for ver in (300, 100):
    for p in passes:
        meta, res = convert(os.path.join(root, p), f"{outroot}/es{ver}", ver)
        summary[f"{ver}:{p}"] = {k: (v[0] if isinstance(v, tuple) else None) for k, v in res.items() if not k.endswith("reflect")}
        bad = {k: v[1] for k, v in res.items() if isinstance(v, tuple) and not v[0]}
        if bad: summary[f"{ver}:{p}"]["log"] = bad
        if ver == 300:
            json.dump({"meta": meta, "reflect": {k: v for k, v in res.items() if k.endswith("reflect")}},
                      open(f"{outroot}/es300/{os.path.basename(p)}.json", "w"), indent=1)
json.dump(summary, open(f"{outroot}/convert-summary.json", "w"), indent=1)
for k, v in summary.items(): print(k, {a: b for a, b in v.items() if a != "log"}, (str(v.get("log"))[:300] if "log" in v else ""))
