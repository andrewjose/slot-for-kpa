#!/usr/bin/env python3
"""Build the koko-aio bundle (converted GLSL ES 3.00 + manifest.json, schema 1) for slot's Mode S chain runner.

  build_koko_bundle.py --koko <koko-aio-slang clone> --out <bundle dir> \
        [--expect-commit c175a679...] [--presets koko-presets.json] [--force] [--jobs N]

Refuses a clone whose HEAD differs from --expect-commit or whose tree is dirty. Output (plan section 1.1):
manifest.json, glsl/{std,nolastfb}/<pass>.{vert,frag}.glsl, src/ (slang sources actually compiled + preset files),
LICENSE (koko, verbatim), NOTICE.txt.  NOTHING from this output may be committed to the slot repo.
"""
import argparse
import concurrent.futures as cf
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import koko_manifest as km  # noqa: E402
import slang2gles  # noqa: E402

DEFAULT_COMMIT = "c175a679525d59c30685b0543ebf888c11367b8a"


def git(cwd, *a):
    r = subprocess.run(["git", "-C", cwd] + list(a), capture_output=True, text=True)
    if r.returncode:
        raise km.ManifestError(f"git {' '.join(a)} failed in {cwd}: {r.stderr.strip()}")
    return r.stdout.strip()


def slot_commit():
    try:
        sha = git(HERE, "rev-parse", "HEAD")
        dirty = git(HERE, "status", "--porcelain", "--", HERE)
        return sha + ("+dirty" if dirty else "")
    except km.ManifestError:
        return "unknown"


def _convert_task(args):
    set_name, slang, optional_text, work = args
    r = slang2gles.convert_pass(slang, work, optional_text)
    r["opened"] = sorted(r["opened"])
    return set_name, slang, r


def convert_all(koko, passes, work, jobs):
    """Convert both GLSL sets. Returns {set: [result per pass]} and the opened source files."""
    tasks = []
    for set_name, defines in km.GL_SETS.items():
        opt = {"config-user-optional.txt": "\n".join(f"#define {d}" for d in defines)} if defines else None
        for i, p in enumerate(passes):
            tasks.append((set_name, p["shader"], opt, os.path.join(work, set_name, str(i))))
    out = {s: [None] * len(passes) for s in km.GL_SETS}
    idx = {(s, p["shader"]): i for s in km.GL_SETS for i, p in enumerate(passes)}
    with cf.ProcessPoolExecutor(max_workers=jobs) as ex:
        for set_name, slang, r in ex.map(_convert_task, tasks):
            if r["errors"]:
                raise km.ManifestError("conversion failed: " + "; ".join(r["errors"]))
            out[set_name][idx[(set_name, slang)]] = r
    return out


def check_decls(conv):
    """The UBO + Push declarations must be identical in all stages of all passes of both sets (plan section 0 fact 1)."""
    ref = None
    ubo = push = None
    for s, lst in conv.items():
        for i, r in enumerate(lst):
            for ext in ("vert", "frag"):
                g = r["glsl"][ext]
                d = km.decl_text(g)
                if ref is None:
                    ref = d
                    ubo = km.parse_ubo(g)
                    push = km.parse_push(g)
                    if ubo is None or push is None:
                        raise km.ManifestError("no UBO/Push in " + r["meta"]["pass"])
                elif d != ref:
                    raise km.ManifestError(f"UBO/Push differs in set {s} pass {i} {ext}")
                rb = [u for u in (r["reflect"][ext].get("ubos") or []) if u["name"] == "UBO"]
                if not rb or rb[0]["block_size"] != ubo[1]:
                    raise km.ManifestError(f"UBO block_size mismatch in set {s} pass {i} {ext}: {rb} vs {ubo[1]}")
    return ubo, push


def sampler_names(r):
    """Ordered unique sampler names of a converted pass (both stages), sorted by Vulkan binding then name."""
    seen = {}
    for ext in ("vert", "frag"):
        for t in r["reflect"][ext].get("textures") or []:
            seen.setdefault(t["name"], t.get("binding", 0))
    return [n for n, _ in sorted(seen.items(), key=lambda kv: (kv[1], kv[0]))]


def inside_git_work_tree(path):
    """True when path (or its nearest existing parent) is inside a git work tree."""
    d = os.path.realpath(path)
    while not os.path.isdir(d):
        parent = os.path.dirname(d)
        if parent == d:
            return False
        d = parent
    r = subprocess.run(["git", "-C", d, "rev-parse", "--is-inside-work-tree"], capture_output=True, text=True)
    return r.returncode == 0 and r.stdout.strip() == "true"


def prepare_out(out, force):
    """Create an empty bundle dir. Never writes into a git work tree; --force only replaces a previous bundle
    (a dir holding manifest.json), never an arbitrary directory."""
    if inside_git_work_tree(out):
        raise km.ManifestError(f"{out} is inside a git work tree: koko-derived files must never be committable")
    if os.path.exists(out):
        if not os.path.isdir(out):
            raise km.ManifestError(f"{out} is not a directory")
        if os.listdir(out):
            if not force:
                raise km.ManifestError(f"{out} not empty (use --force)")
            if not os.path.isfile(os.path.join(out, "manifest.json")):
                raise km.ManifestError(f"{out} is not empty and holds no manifest.json: not a previous bundle, refusing to delete")
        shutil.rmtree(out)
    os.makedirs(out)


def build(koko, out, expect, presets_file, force, jobs):
    koko = os.path.realpath(koko)
    head = git(koko, "rev-parse", "HEAD")
    if expect and head != expect:
        raise km.ManifestError(f"koko clone HEAD {head} != expected {expect}")
    if git(koko, "status", "--porcelain"):
        raise km.ManifestError("koko clone is dirty")
    gl_v, sc_v = slang2gles.tool_versions()
    prepare_out(out, force)

    # ---- root preset + parameters
    root = km.resolve_preset(os.path.join(koko, "koko-aio-ng.slangp"), set())
    passes, luts = root["passes"], root["luts"]
    if len(passes) != 17:
        raise km.ManifestError(f"root preset has {len(passes)} passes, expected 17")
    aliases = {p["alias"]: i for i, p in enumerate(passes) if p["alias"]}
    work = tempfile.mkdtemp(prefix="koko-conv-")
    try:
        conv = convert_all(koko, passes, work, jobs)
    finally:
        pass
    pragma = []
    for r in conv["std"]:
        pragma += r["meta"]["params"]
    params = km.parse_parameters(pragma)
    ubo, push = check_decls(conv)

    # ---- UBO / push members
    constants = []
    kinds = {}
    plugin_params = set()
    pdir = os.path.join(koko, "config", "plugins", "disabled")
    if os.path.isdir(pdir):
        for fn in sorted(os.listdir(pdir)):
            for ln in open(os.path.join(pdir, fn), encoding="utf-8", errors="replace"):
                m = re.match(r"\s*#pragma\s+parameter\s+(\w+)", ln)
                if m:
                    plugin_params.add(m.group(1))

    def make_member(t, name, off=None):
        src = km.member_src(name, aliases, luts, params)
        if src is None:
            kinds[name] = km.classify_constant(name, plugin_params)
            src = {"constant": [0, 0, 0, 0]}
            constants.append(name)
        m = {"name": name, "type": t}
        if off is not None:
            m["offset"] = off
        m["src"] = src
        return m
    ubo_members = [make_member(t, n, o) for t, n, o in ubo[0]]
    push_members = [make_member(t, n) for t, n in push]

    # ---- sampler bindings: union of both sets (nolastfb reads Source where std reads final_passFeedback);
    # a BIND whose sampler a given set's program lacks is simply inactive at run time.
    names_std = [sampler_names(r) for r in conv["std"]]
    names_all = [list(n) + [x for x in sampler_names(conv["nolastfb"][i]) if x not in n] for i, n in enumerate(names_std)]
    binds, fbflag, mipout = km.build_binds(passes, luts, names_all)
    units = max(len(b) for b in binds)  # union of both sets: final_pass binds 15 samplers
    for s in conv:
        for i, r in enumerate(conv[s]):
            units = max(units, len(sampler_names(r)))
            for ext in ("vert", "frag"):  # every top-level sampler must have a binding (plan 1.6)
                for t in r["reflect"][ext].get("textures") or []:
                    if t["name"] not in {b["name"] for b in binds[i]}:
                        raise km.ManifestError(f"sampler {t['name']} of pass {i} has no binding")

    # ---- passes
    man_passes = []
    for i, p in enumerate(passes):
        stem = os.path.splitext(os.path.basename(p["shader"]))[0]
        man_passes.append({"index": i, "name": stem, "alias": p["alias"], "vert": stem + ".vert.glsl",
                           "frag": stem + ".frag.glsl", "scale": p["scale"], "format": p["format"],
                           "feedback": fbflag[i], "mip_levels_output": mipout[i], "samplers": binds[i]})
    if len({p["name"] for p in man_passes}) != 17:
        raise km.ManifestError("pass names not unique")

    # ---- luts
    man_luts = []
    for nm, L in luts.items():
        man_luts.append({"name": nm, "file": None, "upstream": os.path.relpath(L["path"], koko),
                         "filter": L["filter"], "wrap": L["wrap"], "mipmap": L["mipmap"]})

    # ---- mode S
    for k in km.MODE_S_FORCE:
        if k not in params:
            raise km.ManifestError("mode_s force of unknown parameter " + k)

    # ---- presets
    plist = json.load(open(presets_file))
    man_presets = []
    src_files = set()
    for row in plist:
        path = os.path.join(koko, row["upstream"])
        r = km.resolve_preset(path, set(params))
        for w in r["warnings"]:
            print("warning:", w, file=sys.stderr)
        if r["n"] != len(passes):
            raise km.ManifestError(f"{row['id']}: {r['n']} passes")
        over = {}
        for i, (a, b) in enumerate(zip(r["passes"], passes)):
            for k in a:
                if a[k] != b[k]:
                    if k == "scale" and i == 1:
                        over[str(i)] = {"scale": a["scale"]}
                    else:
                        raise km.ManifestError(f"{row['id']}: pass {i} differs from the root preset in {k}")
        for nm, L in r["luts"].items():
            b = luts[nm]
            if (L["filter"], L["wrap"], L["mipmap"]) != (b["filter"], b["wrap"], b["mipmap"]):
                # Mode S binds the 1x1 blank for every LUT, so sampler state differences are harmless: warn only
                print(f"warning: {row['id']}: lut {nm} sampler settings differ from the root preset (ignored in Mode S)",
                      file=sys.stderr)
        vals = dict(r["params"])
        for k, v in row.get("params", {}).items():
            if k not in params:
                raise km.ManifestError(f"{row['id']}: unknown parameter {k}")
            vals[k] = float(v)
        pp = {k: v for k, v in vals.items() if abs(v - params[k]["default"]) > 1e-9}
        man_presets.append({"id": row["id"], "title": row["title"], "upstream": row["upstream"],
                            "glsl_set": row["glsl_set"], "pass_overrides": over, "params": pp})
        src_files.update(r["files"])
    for s in conv.values():
        for r in s:
            src_files.update(r["opened"])
    src_files.update(os.path.realpath(os.path.join(koko, "koko-aio-ng.slangp")) for _ in [0])

    # ---- write files
    entries = []
    for set_name, lst in conv.items():
        d = os.path.join(out, "glsl", set_name)
        os.makedirs(d)
        for p, r in zip(man_passes, lst):
            for ext in ("vert", "frag"):
                open(os.path.join(d, p[ext]), "w").write(r["glsl"][ext])
    rels = [f"glsl/{s}/{p[e]}" for s in conv for p in man_passes for e in ("vert", "frag")]
    files = km.file_entries(out, rels)
    nsrc = 0
    for f in sorted(src_files):
        rel = os.path.relpath(f, koko)
        if rel.startswith(".."):
            raise km.ManifestError("source file outside the clone: " + f)
        dst = os.path.join(out, "src", rel)
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        shutil.copyfile(f, dst)
        nsrc += 1
    shutil.copyfile(os.path.join(koko, "LICENSE"), os.path.join(out, "LICENSE"))
    sc = slot_commit()
    bundle_id = f"koko-{head[:8]}-conv3"  # conv3: highp on every Push/UBO member in both stages (Adreno link fix); conv2: texture_units = 15
    open(os.path.join(out, "NOTICE.txt"), "w").write(notice(head, sc, gl_v, sc_v, bundle_id))
    manifest = {
        "schema": km.SCHEMA, "bundle_id": bundle_id,
        "source": {"repo": "https://github.com/kokoko3k/koko-aio-slang", "commit": head, "licence": "GPL-3.0"},
        "generator": {"script": "tools/fork-dev/shaders/slang/build_koko_bundle.py", "slot_commit": sc,
                      "glslang": gl_v, "spirv_cross": sc_v},
        "glsl_version": "300 es",
        "requires": {"es_major": 3, "float_targets": True, "texture_units": units},
        "glsl_sets": {k: {"defines": v} for k, v in km.GL_SETS.items()},
        "ubo": {"block": "UBO", "size": ubo[1], "binding": 0, "members": ubo_members},
        "push": {"gl_prefix": "params.", "members": push_members},
        "unmapped_constants": constants,
        "parameters": list(params.values()),
        "luts": man_luts,
        "passes": man_passes,
        "mode_s": {"force": km.MODE_S_FORCE, "lut_policy": "blank"},
        "presets": man_presets,
        "files": files,
        "sha256": km.top_sha(files),
    }
    open(os.path.join(out, "manifest.json"), "w").write(km.dumps(manifest))
    shutil.rmtree(work, ignore_errors=True)
    tot = sum(f["bytes"] for f in files)
    print(f"bundle {bundle_id}: {len(files)} glsl files ({tot} bytes), {nsrc} src files, {len(params)} parameters, "
          f"{len(man_presets)} presets, ubo {ubo[1]} bytes / {len(ubo_members)} members, push {len(push_members)}, "
          f"unmapped constants {len(constants)} "
          f"(internal {sum(k == 'internal' for k in kinds.values())}, plugin {sum(k == 'plugin' for k in kinds.values())}, "
          f"legacy {sum(k == 'legacy' for k in kinds.values())})")
    return manifest


def notice(head, slot, gl_v, sc_v, bundle_id):
    return f"""koko-aio shader bundle {bundle_id}

Upstream: koko-aio-slang, https://github.com/kokoko3k/koko-aio-slang
Commit:   {head}
Licence:  GPL-3.0 (the full text is in LICENSE next to this file)

The GLSL in glsl/ is converted from the slang sources in src/ by
tools/fork-dev/shaders/slang/build_koko_bundle.py (slot-for-kpa commit {slot}).
Tools: glslangValidator {gl_v}, spirv-cross {sc_v}.
src/ holds the corresponding source (slang shaders, includes, config and the preset files used).

Personal build only, not for distribution.
"""


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--koko", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--expect-commit", default=DEFAULT_COMMIT)
    ap.add_argument("--presets", default=os.path.join(HERE, "koko-presets.json"))
    ap.add_argument("--force", action="store_true")
    ap.add_argument("--jobs", type=int, default=os.cpu_count() or 2)
    a = ap.parse_args()
    try:
        build(a.koko, a.out, a.expect_commit, a.presets, a.force, a.jobs)
    except km.ManifestError as e:
        print("ERROR:", e, file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
