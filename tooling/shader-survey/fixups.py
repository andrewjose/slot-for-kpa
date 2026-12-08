import json, sys, re, os, collections
sys.path.insert(0, "/tmp/survey"); import gles
ROOT="/home/claude/libretro/glsl-shaders"
d=json.load(open("/tmp/survey/out.json"))
gles.context(3,0)
def fix_source(program, stage, alias_define, mode):
    src = gles.retroarch_source(program, stage, alias_define, True)
    lines = src.split("\n", 1)
    has_ver = lines[0].startswith("#version")
    head, rest = (lines[0]+"\n", lines[1]) if has_ver else ("", src)
    inj = ""
    es100 = (not has_ver) or "100" in head
    if es100 and stage=="FRAGMENT": inj += "#extension GL_OES_standard_derivatives : enable\n"
    if stage=="FRAGMENT": inj += "precision highp float;\nprecision highp int;\n"
    if mode=="noparam": rest = rest.replace("#define PARAMETER_UNIFORM\n","",1)
    return head+inj+rest
def build(program, alias_define, mode):
    vs,vl=gles.compile_stage(0x8B31, fix_source(program,"VERTEX",alias_define,mode))
    if vs is None: return False, "VS "+vl
    fs,fl=gles.compile_stage(0x8B30, fix_source(program,"FRAGMENT",alias_define,mode))
    if fs is None: return False, "FS "+fl
    return True, ""
fails=collections.Counter(); fixed={"fixup":0,"noparam":0}; still=[]
stat={}
for r in d["results"]:
    comp=[e for e in r["errors"] if e.startswith("compile")]
    other=[e for e in r["errors"] if not e.startswith("compile")]
    if not comp: stat[r["preset"]]="ok" if not other else "parse"; continue
    if other: stat[r["preset"]]="parse"; continue
    # recompile each failing pass with fixups
    res="fixup"
    for e in comp:
        rel=e.split()[2].rstrip(":")
        src=open(os.path.join(ROOT,rel),encoding="utf-8",errors="replace").read()
        ok,_=build(src,"","fixup")
        if not ok:
            ok2,l=build(src,"","noparam")
            if ok2: res="noparam" if res!="fail" else res
            else: res="fail"; fails[l.strip().splitlines()[0][:90] if l.strip() else "?"]+=1
    stat[r["preset"]]=res
c=collections.Counter(stat.values()); print(c)
print("still failing presets:", [p for p,s in stat.items() if s=="fail"][:60])
print("parse errs:", [(r["preset"], r["errors"][:2]) for r in d["results"] if stat[r["preset"]]=="parse"])
print(fails.most_common(10))
json.dump(stat, open("/tmp/survey/stat.json","w"))

# Tier 3: promote GLSL ES 1.00 sources to 300 es with compat macros, then noparam.
def promo_source(program, stage, mode):
    i = program.find("#version")
    if i >= 0:
        j = program.find("\n", i); program = program[j+1:]
    pre = "#version 300 es\n#define " + stage + "\n"
    if mode != "noparam": pre += "#define PARAMETER_UNIFORM\n"
    if stage == "VERTEX": pre += "#define attribute in\n#define varying out\n#define texture2D texture\n"
    else: pre += ("precision highp float;\nprecision highp int;\n#define varying in\n#define texture2D texture\n"
                  "#define texture2DLod textureLod\nout vec4 slot_FragColor;\n#define gl_FragColor slot_FragColor\n")
    return pre + program
def build_promo(program, mode):
    vs,vl=gles.compile_stage(0x8B31, promo_source(program,"VERTEX",mode))
    if vs is None: return False, "VS "+vl
    fs,fl=gles.compile_stage(0x8B30, promo_source(program,"FRAGMENT",mode))
    if fs is None: return False, "FS "+fl
    return True, ""
promo=collections.Counter(); fails2=collections.Counter(); final={}
for r in d["results"]:
    p=r["preset"]
    if stat[p]!="fail": final[p]=stat[p]; continue
    res="promote"
    for e in r["errors"]:
        if not e.startswith("compile"): continue
        rel=e.split()[2].rstrip(":")
        src=open(os.path.join(ROOT,rel),encoding="utf-8",errors="replace").read()
        if build(src,"","fixup")[0] or build(src,"","noparam")[0]: continue
        if build_promo(src,"param")[0]: continue
        ok,l=build_promo(src,"noparam")
        if ok: res = res if res=="fail" else "promote-noparam"; continue
        res="fail"; fails2[l.strip().splitlines()[0][:100] if l.strip() else "?"]+=1
    final[p]=res
print("FINAL", collections.Counter(final.values()))
print("final fails:", [p for p,s in final.items() if s=="fail"])
print(fails2.most_common(12))
json.dump(final, open("/tmp/survey/final.json","w"))
