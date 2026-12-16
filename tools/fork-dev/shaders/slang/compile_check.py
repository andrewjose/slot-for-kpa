#!/usr/bin/env python3
"""ES 3.00 compile + link check of every GLSL stage pair of a koko bundle (Mesa surfaceless EGL, GLES 3.x).

  compile_check.py <bundle dir> [--json out.json]

Checks per program: compiles, links, has the `UBO` block, and GL-reported std140 offsets/types of the block members
equal manifest.ubo.members (the exact check the Rust runner repeats). Exit 1 on any failure.
"""
import argparse
import ctypes as C
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import gl_env
gles = gl_env.gles
G = gles.gles
G.glGetUniformBlockIndex.argtypes = [C.c_uint, C.c_char_p]
G.glGetUniformBlockIndex.restype = C.c_uint
G.glGetActiveUniformsiv.argtypes = [C.c_uint, C.c_int, C.c_void_p, C.c_uint, C.c_void_p]
G.glGetActiveUniformBlockiv.argtypes = [C.c_uint, C.c_uint, C.c_uint, C.c_void_p]
G.glGetActiveUniform.argtypes = [C.c_uint, C.c_uint, C.c_int, C.c_void_p, C.c_void_p, C.c_void_p, C.c_char_p]
GLTYPE = {"float": 0x1406, "uint": 0x1405, "int": 0x1404, "vec4": 0x8B52, "mat4": 0x8B5C}


def check(bundle):
    man = json.load(open(os.path.join(bundle, "manifest.json")))
    ubo = {m["name"]: m for m in man["ubo"]["members"]}
    res = {}
    for s in man["glsl_sets"]:
        for p in man["passes"]:
            key = f"{s}/{p['name']}"
            vs_t = open(os.path.join(bundle, "glsl", s, p["vert"])).read()
            fs_t = open(os.path.join(bundle, "glsl", s, p["frag"])).read()
            v, vl = gles.compile_stage(0x8B31, vs_t)
            f, fl = gles.compile_stage(0x8B30, fs_t)
            ok, msg = v is not None and f is not None, (vl + fl)[:400]
            if ok:
                pr = G.glCreateProgram()
                G.glAttachShader(pr, v)
                G.glAttachShader(pr, f)
                G.glLinkProgram(pr)
                st = C.c_int()
                G.glGetProgramiv(pr, 0x8B82, C.byref(st))
                if not st.value:
                    ok, msg = False, "LINK: " + gles._log(G.glGetProgramiv, G.glGetProgramInfoLog, pr)[:400]
                else:
                    msg = layout_check(pr, ubo, man["ubo"]["size"])
                    ok = msg == ""
                    msg = msg or "ok"
            res[key] = {"ok": ok, "msg": msg, "frag_lines": fs_t.count("\n")}
    return res


def layout_check(pr, ubo, size):
    bi = G.glGetUniformBlockIndex(pr, b"UBO")
    if bi == 0xFFFFFFFF:
        return "no UBO block"
    sz = C.c_int()
    G.glGetActiveUniformBlockiv(pr, bi, 0x8A40, C.byref(sz))
    if sz.value < size:
        return f"block size {sz.value} < manifest {size}"
    n = C.c_int()
    G.glGetProgramiv(pr, 0x8B86, C.byref(n))
    for k in range(n.value):
        nm = C.create_string_buffer(256)
        s_, ty, ln = C.c_int(), C.c_uint(), C.c_int()
        G.glGetActiveUniform(pr, k, 256, C.byref(ln), C.byref(s_), C.byref(ty), nm)
        idx = (C.c_uint * 1)(k)
        blk, off = (C.c_int * 1)(), (C.c_int * 1)()
        G.glGetActiveUniformsiv(pr, 1, idx, 0x8A3A, blk)
        G.glGetActiveUniformsiv(pr, 1, idx, 0x8A3B, off)
        if blk[0] != bi:
            continue
        name = nm.value.decode().split(".")[-1]
        m = ubo.get(name)
        if m is None:
            return f"block member {name} not in the manifest"
        if m["offset"] != off[0] or GLTYPE[m["type"]] != ty.value:
            return f"{name}: GL offset {off[0]} type {ty.value:#x} vs manifest {m['offset']} {m['type']}"
    return ""


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("bundle")
    ap.add_argument("--json")
    a = ap.parse_args()
    print(gles.context(3, 0))
    res = check(a.bundle)
    bad = 0
    for k, r in res.items():
        print(k, "OK" if r["ok"] else "FAIL", r["msg"] if not r["ok"] else "")
        bad += not r["ok"]
    print(f"{len(res) - bad}/{len(res)} programs ok")
    if a.json:
        json.dump(res, open(a.json, "w"), indent=1)
    sys.exit(1 if bad else 0)


if __name__ == "__main__":
    main()
