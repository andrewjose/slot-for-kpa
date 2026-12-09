"""Build the "Previous versions" rollback APKs and publish them.

Run by .github/workflows/rollback-apk.yml (needs gh, Android build-tools, the
fork's test keystore). What it does:

 1. Lists the fork's releases (tag vX.Y.Z or vX.Y.Z-fork.N, the tags the app's
    SlotUpdatePolicy accepts), newest first. The newest is the LATEST; the next
    --count are the PREVIOUS ones.
 2. For the previous releases and the latest one, downloads the release APK,
    checks it against the release's SHA256SUMS.txt, re-stamps AndroidManifest
    (restamp_apk.py: higher versionCode, versionName suffix), zipaligns, signs
    with the same key and verifies package, version and signer.
 3. Uploads the APKs and an index (rollbacks.json) to the stable release
    "rollbacks" and removes assets the new index no longer lists.

Only releases from MIN_STAMPABLE (3.0.12) on are offered: older apps cannot
parse the "(rollback from ...)" versionName (their update check would never
offer anything again) and have no Previous Versions screen.

versionCode scheme (docs/previous-versions.md): real releases use
3000000 + 1000 x CI run; rollback APKs use the 999 codes above the latest
release's code, handed out above everything an earlier index used:
    base = max(latest code, highest code in the old index) + 1
    latest re-stamp = base + count (the TOP code of the batch),
    previous release k (1 = newest) = base + count - k
so a user who rolled back can always step forward again (the latest and every
newer entry out-rank the installed one), and the next real release (>= the
next multiple of 1000) out-ranks all. Going further back than the installed
rollback needs a fresh batch (Force run).

--dry-run does steps 1 and the code/index maths only (no downloads, no upload).
"""
import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import datetime
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import restamp_apk  # noqa: E402

REPO = os.environ.get("GITHUB_REPOSITORY", "andrewjose/slot-for-kpa")
ROLLBACK_TAG = "rollbacks"
INDEX_NAME = "rollbacks.json"
PACKAGE = "fyi.slot.konkr.diag"
# Same rule as SlotUpdatePolicy.TAG in the app.
TAG_RE = re.compile(r"^v((?:[3-9]|[1-9]\d+)\.\d+\.\d+|\d+\.\d+\.\d+-fork\.\d+)$")
SCHEMA = 1
# Oldest release whose app understands stamped versionNames and has the
# Previous Versions screen (3.0.12). Older ones are never offered.
MIN_STAMPABLE = (3, 0, 12)


def version_tuple(version):
    """(major, minor, patch) of a plain X.Y.Z version, None for fork tags."""
    m = re.match(r"^(\d+)\.(\d+)\.(\d+)$", version)
    return tuple(int(x) for x in m.groups()) if m else None


def stampable(version):
    t = version_tuple(version)
    return t is not None and t >= MIN_STAMPABLE


def sh(*cmd, check=True, capture=True, **kw):
    r = subprocess.run(cmd, check=check, text=True,
                       stdout=subprocess.PIPE if capture else None, **kw)
    return r.stdout if capture else ""


def gh_json(*args):
    return json.loads(sh("gh", *args))


def apk_names(version):
    return ["slot-aj-%s-arm64.apk" % version, "slot-for-android-%s-arm64.apk" % version]


def select_releases(releases):
    """Fork releases, newest first: [(version, release json)]."""
    out = []
    for r in releases:
        m = TAG_RE.match(r.get("tag_name", ""))
        if not m or r.get("draft"):
            continue
        version = m.group(1)
        if not any(a["name"] in apk_names(version) for a in r.get("assets", [])):
            continue
        out.append((version, r))
    out.sort(key=lambda t: t[1].get("published_at") or t[1].get("created_at") or "", reverse=True)
    return out


def assign_codes(latest_code, old_max, count):
    """(base, [codes]) : codes[0] is the latest's re-stamp (the top code),
    codes[k] previous release k (older = lower).

    Raises when the 999 codes above the latest release are used up."""
    base = max(latest_code, old_max) + 1
    cap = (latest_code // 1000 + 1) * 1000 - 1
    top = base + count
    codes = [top] + [top - k for k in range(1, count + 1)]
    if top > cap:
        raise SystemExit("versionCode room above %d is used up (%d needed, cap %d): "
                         "publish a normal release first" % (latest_code, top, cap))
    return base, codes


def stamped_name(version, latest_version, is_latest):
    if is_latest:
        return "%s (re-stamped)" % version
    return "%s (rollback from %s)" % (version, latest_version)


def first_note(body):
    """The first change line of a release body ('- subject'), if any."""
    for line in (body or "").splitlines():
        line = line.strip()
        if line.startswith("- "):
            return line[2:].strip()[:140]
    return ""


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def cert_sha256(apksigner, apk):
    out = sh(apksigner, "verify", "--print-certs", apk)
    m = re.search(r"certificate SHA-256 digest: ([0-9a-f]{64})", out)
    if not m:
        raise SystemExit("no signer in %s" % apk)
    return m.group(1)


def badging(aapt, apk):
    head = sh(aapt, "dump", "badging", apk).splitlines()[0]
    pkg = re.search(r"name='([^']*)'", head).group(1)
    code = int(re.search(r"versionCode='(\d+)'", head).group(1))
    name = re.search(r"versionName='([^']*)'", head).group(1)
    return pkg, code, name


def old_index():
    r = subprocess.run(["gh", "release", "view", ROLLBACK_TAG, "--json", "assets", "-R", REPO],
                       text=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    if r.returncode != 0:
        return None, {}
    assets = {a["name"]: a for a in json.loads(r.stdout)["assets"]}
    if INDEX_NAME not in assets:
        return {}, assets
    with tempfile.TemporaryDirectory() as d:
        sh("gh", "release", "download", ROLLBACK_TAG, "-p", INDEX_NAME, "-D", d, "-R", REPO)
        try:
            return json.load(open(os.path.join(d, INDEX_NAME))), assets
        except ValueError:
            return {}, assets


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--count", type=int, default=5)
    ap.add_argument("--force", action="store_true", help="rebuild even if the index is for the latest release")
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--keystore", default=".github/test-signing/debug.keystore")
    ap.add_argument("--build-tools", default=os.environ.get("ANDROID_BUILD_TOOLS", ""))
    ap.add_argument("--extra-tag", default="", help="also build this release, even if older than --count")
    a = ap.parse_args()

    releases = select_releases(gh_json("api", "repos/%s/releases?per_page=100" % REPO))
    if not releases:
        raise SystemExit("no fork releases found")
    latest_version, latest = releases[0]
    older = [t for t in releases[1:] if stampable(t[0])]
    previous = older[:a.count]
    if a.extra_tag and all(r["tag_name"] != a.extra_tag for _, r in previous):
        extra = [t for t in older if t[1]["tag_name"] == a.extra_tag]
        if not extra:
            raise SystemExit("tag %s is not a previous release from %s on"
                             % (a.extra_tag, ".".join(map(str, MIN_STAMPABLE))))
        previous = previous + extra

    index, existing_assets = old_index()
    if index and index.get("basedOn") == latest["tag_name"] and not a.force and not a.extra_tag:
        print("rollbacks already built for %s (use --force to mint new codes)" % latest["tag_name"])
        return 0
    old_max = max([e.get("versionCode", 0) for e in (index or {}).get("entries", [])] or [0])

    bt = a.build_tools
    apksigner, zipalign, aapt = (os.path.join(bt, n) if bt else n for n in ("apksigner", "zipalign", "aapt"))
    work = tempfile.mkdtemp(prefix="rollbacks-")

    def download(rel, version):
        tag = rel["tag_name"]
        names = [n for n in apk_names(version) if any(x["name"] == n for x in rel["assets"])]
        dst = os.path.join(work, "dl-" + tag)
        os.makedirs(dst, exist_ok=True)
        sh("gh", "release", "download", tag, "-p", names[0], "-p", "SHA256SUMS.txt", "-D", dst,
           "-R", REPO, check=True)
        path = os.path.join(dst, names[0])
        sums = os.path.join(dst, "SHA256SUMS.txt")
        want = None
        if os.path.exists(sums):
            for line in open(sums):
                parts = line.split()
                if len(parts) == 2 and parts[1].lstrip("*") == names[0]:
                    want = parts[0].lower()
        if want is None:
            raise SystemExit("%s has no checksum for %s: refusing to re-stamp it" % (tag, names[0]))
        if sha256_file(path) != want:
            raise SystemExit("%s: SHA-256 mismatch" % names[0])
        return path

    # Latest first so its original code is known for the code maths.
    latest_apk = None if a.dry_run else download(latest, latest_version)
    if latest_apk:
        latest_code = restamp_apk.read_version(
            zipfile.ZipFile(latest_apk).read("AndroidManifest.xml"))[0]
    else:
        latest_code = 3000000
    base, codes = assign_codes(latest_code, old_max, len(previous))
    jobs = [(latest_version, latest, codes[0], True)] + \
           [(v, r, codes[i + 1], False) for i, (v, r) in enumerate(previous)]
    print("latest %s code %d, old index max %d, new codes %s" % (latest_version, latest_code, old_max, codes))

    entries = []
    if not a.dry_run:
        ks = os.path.abspath(a.keystore)
        key_cert = None
        for version, rel, code, is_latest in jobs:
            src = latest_apk if is_latest else download(rel, version)
            with zipfile.ZipFile(src) as z:
                if any(n.startswith(("assets/bios/", "assets/personal/")) for n in z.namelist()):
                    raise SystemExit("%s holds BIOS or personal files: refusing" % src)
            orig_cert = cert_sha256(apksigner, src)
            name = stamped_name(version, latest_version, is_latest)
            out_name = "slot-aj-%s-rb%d.apk" % (version, code)
            raw = os.path.join(work, "raw-%d.apk" % code)
            aligned = os.path.join(work, "aligned-%d.apk" % code)
            final = os.path.join(work, out_name)
            restamp_apk.restamp(src, raw, code, name)
            sh(zipalign, "-f", "-P", "16", "4", raw, aligned)
            sh(apksigner, "sign", "--ks", ks, "--ks-pass", "pass:android", "--ks-key-alias",
               "androiddebugkey", "--key-pass", "pass:android", "--v1-signing-enabled", "false",
               "--v2-signing-enabled", "true", "--v3-signing-enabled", "true",
               "--out", final, aligned)
            sh(apksigner, "verify", final)
            new_cert = cert_sha256(apksigner, final)
            if new_cert != orig_cert:
                print("::warning::%s was signed by another key; its rollback would not install over "
                      "the current build: skipped" % rel["tag_name"])
                os.remove(final)
                continue
            pkg, got_code, got_name = badging(aapt, final)
            if (pkg, got_code, got_name) != (PACKAGE, code, name):
                raise SystemExit("badging mismatch for %s: %s %s %s" % (out_name, pkg, got_code, got_name))
            entries.append({
                "versionName": version,
                "originalTag": rel["tag_name"],
                "stampedName": name,
                "versionCode": code,
                "latest": is_latest,
                "apk": out_name,
                "sha256": sha256_file(final),
                "size": os.path.getsize(final),
                "date": (rel.get("published_at") or "")[:10],
                "note": first_note(rel.get("body")),
            })
            print("built", out_name)
    else:
        for version, rel, code, is_latest in jobs:
            entries.append({"versionName": version, "originalTag": rel["tag_name"], "versionCode": code,
                            "latest": is_latest, "apk": "slot-aj-%s-rb%d.apk" % (version, code)})

    doc = {"schema": SCHEMA, "package": PACKAGE, "basedOn": latest["tag_name"],
           "generated": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
           "entries": entries}
    index_path = os.path.join(work, INDEX_NAME)
    json.dump(doc, open(index_path, "w"), indent=2)
    print(json.dumps(doc, indent=2))
    if a.dry_run:
        return 0

    notes = ("Rollback APKs for slot AJ: older releases re-stamped with a higher versionCode and signed "
             "with the same key, so Android installs them over the current build. Built by "
             "rollback-apk.yml; listed in rollbacks.json; offered in slot. > About > Previous Versions. "
             "Not releases: do not tag against them.")
    if index is None:
        sh("gh", "release", "create", ROLLBACK_TAG, "-R", REPO, "--prerelease", "--latest=false",
           "--title", "Rollback APKs", "--notes", notes, "--target", os.environ.get("GITHUB_SHA") or sh("git", "rev-parse", "HEAD").strip())
    keep = {e["apk"] for e in entries} | {INDEX_NAME}
    for e in entries:
        sh("gh", "release", "upload", ROLLBACK_TAG, os.path.join(work, e["apk"]), "--clobber", "-R", REPO)
    sh("gh", "release", "upload", ROLLBACK_TAG, index_path, "--clobber", "-R", REPO)
    for name in existing_assets:
        if name not in keep:
            sh("gh", "release", "delete-asset", ROLLBACK_TAG, name, "-y", "-R", REPO)
    shutil.rmtree(work, ignore_errors=True)
    print("published %d rollback APKs" % len(entries))
    return 0


if __name__ == "__main__":
    sys.exit(main())
