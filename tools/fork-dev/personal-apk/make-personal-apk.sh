#!/usr/bin/env bash
# Makes Andrew's PERSONAL slot. APK: a CI test build with his own BIOS files
# packed in (assets/bios/), re-signed with the fork's test key so it installs
# over the other test builds. NEVER upload or publish the result.
#
# Why this exists: the fork is public, so the BIOS can't go through GitHub
# Actions. The CI build (no BIOS) is downloaded, the BIOS added locally,
# then the APK is zip-aligned and signed (APK Signature Scheme v2) here.
#
# Wallpaper (assets/personal/wallpaper.png) and pocket labels (assets/personal/labels/) are NOT
# in the CI APK either: set PERSONAL_FROM=<an earlier personal APK> to carry them over.
#
# Needs: python3, pip packages `cryptography`, `repro-apk` (zipalign),
# `apksigtool` (verify only), a JDK (keytool), and `gh` for the download.
#
# Optional Cloud Saves preset: if a cloud.json exists it is packed as
# assets/personal/cloud.json so the app opens with the server address and user
# filled in (and the password, if the file has one). The file is {"url": "https://host.tailnet.ts.net",
# "user": "...", "deviceName": "optional", "password": "optional"}; the password makes the APK
# sensitive: never publish or share a build made with it. The file is never committed (see .gitignore here). Looked up, in order: the 4th argument, $PERSONAL_CLOUD_JSON,
# /mnt/e/Projects/slot-for-kpa/personal/cloud.json (that is E:\Projects\slot-for-kpa\personal\cloud.json).
# None found = no preset (fine).
#
# Optional koko-aio shader bundle (docs/koko-runner-plan.md 4.2): packed under
# assets/shaders/koko/ by add_bios.py --koko. Looked up: $KOKO_BUNDLE, then
# /mnt/e/Projects/slot-for-kpa/koko-bundle/current, E:/Projects/slot-for-kpa/koko-bundle/current
# (a plain copy of a bundle dir, not a symlink). KOKO_BUNDLE=none skips it.
# A bundle dir without manifest.json is refused (the script stops). CI never sees the bundle.
#
# Usage:
#   make-personal-apk.sh <source> <bios folder> <out.apk> [cloud.json]
# <source> is one of
#   <release tag>   the APK of a published release (the original mode)
#   run:<run id>    the artifact slot-test-debug-apk of a Test APK run (dispatch with
#                   publish=false builds and uploads it without releasing); falls
#                   back to the draft route below if the artifact host is blocked
#   draft:<tag>     the first asset of a DRAFT release with that tag (gh api
#                   releases/tags/<tag> does not return drafts; this lists them)
#   file:<path>     a local CI APK (e.g. one fetched by hand)
#   e.g. make-personal-apk.sh test-v2.2.2-mac-lab-357-run12 "/path/F/Curated ROMS/bios" personal.apk
#        make-personal-apk.sh run:123456789 "/mnt/f/Curated ROMS/bios" personal.apk
# The bios folder should hold only the files to bundle (the app keeps those
# it recognises: scph*.bin, syscard1-3.pce, gb/gbc/gba_bios.bin).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
tag="$1"; bios="$2"; out="$3"
cloud="${4:-${PERSONAL_CLOUD_JSON:-}}"
if [ -z "$cloud" ]; then
  for c in "/mnt/e/Projects/slot-for-kpa/personal/cloud.json" "E:/Projects/slot-for-kpa/personal/cloud.json"; do
    [ -f "$c" ] && { cloud="$c"; break; }
  done
fi
cloud_args=()
if [ -n "$cloud" ]; then
  [ -f "$cloud" ] || { echo "cloud.json not found: $cloud" >&2; exit 1; }
  cloud_args=(--cloud-json "$cloud")
  echo "Cloud Saves preset: $cloud"
else
  echo "Cloud Saves preset: none (no cloud.json found)"
fi

koko="${KOKO_BUNDLE:-}"
if [ -z "$koko" ]; then
  for c in "/mnt/e/Projects/slot-for-kpa/koko-bundle/current" "E:/Projects/slot-for-kpa/koko-bundle/current"; do
    [ -d "$c" ] && { koko="$c"; break; }
  done
fi
koko_args=()
if [ -n "$koko" ] && [ "$koko" != none ]; then
  [ -f "$koko/manifest.json" ] || { echo "koko bundle has no manifest.json: $koko" >&2; exit 1; }
  koko_args=(--koko "$koko")
  echo "koko: $(python3 -c 'import json,sys; print(json.load(open(sys.argv[1])).get("bundle_id","?"))' "$koko/manifest.json")"
else
  echo "koko: none"
fi
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT

REPO=andrewjose/slot-for-kpa
# From a draft release (listed: the tag endpoint hides drafts).
draft_apk() {
  local dtag="$1" aid
  aid=$(gh api --paginate "repos/$REPO/releases" -q ".[] | select(.tag_name == \"$dtag\") | .assets[] | select(.name | endswith(\".apk\")) | .id" | head -1)
  [ -n "$aid" ] || { echo "no draft/release with tag $dtag and an .apk asset" >&2; return 1; }
  gh api -H "Accept: application/octet-stream" "repos/$REPO/releases/assets/$aid" > "$work/ci.apk"
}

# 1. The CI build.
case "$tag" in
  run:*)
    runid="${tag#run:}"
    case "$runid" in ''|*[!0-9]*) echo "run:<id> needs a numeric run id" >&2; exit 1;; esac
    if gh run download "$runid" -R "$REPO" -n slot-test-debug-apk -D "$work/art" && [ -f "$work/art/app-debug.apk" ]; then
      cp "$work/art/app-debug.apk" "$work/ci.apk"
    else
      echo "artifact download failed (is the artifact host blocked here?)." >&2
      echo "Fetch it elsewhere and use file:<path>, or put it in a draft release and use draft:<tag>." >&2
      exit 1
    fi ;;
  draft:*) draft_apk "${tag#draft:}" ;;
  file:*)
    [ -f "${tag#file:}" ] || { echo "no such file: ${tag#file:}" >&2; exit 1; }
    cp "${tag#file:}" "$work/ci.apk" ;;
  *)
    id=$(gh api "repos/$REPO/releases/tags/$tag" -q '.assets[0].id')
    gh api -H "Accept: application/octet-stream" "repos/$REPO/releases/assets/$id" > "$work/ci.apk" ;;
esac
apksigtool verify "$work/ci.apk" | tail -1

# 2. The fork's committed test key (not a release key), as PEM + DER.
git -C "${SLOT_REPO:-$here/../../repo}" show HEAD:.github/test-signing/debug.keystore > "$work/debug.keystore" 2>/dev/null \
  || curl -sfL -o "$work/debug.keystore" https://raw.githubusercontent.com/andrewjose/slot-for-kpa/build/test-apk-v2.2.2/.github/test-signing/debug.keystore
keytool -importkeystore -srckeystore "$work/debug.keystore" -srcstorepass android -srcalias androiddebugkey \
  -srckeypass android -destkeystore "$work/k.p12" -deststoretype PKCS12 -deststorepass android \
  -destkeypass android -noprompt >/dev/null 2>&1
python3 - "$work" <<'EOF'
import sys
from cryptography.hazmat.primitives.serialization import pkcs12, Encoding, PrivateFormat, NoEncryption
w = sys.argv[1]
k, c, _ = pkcs12.load_key_and_certificates(open(f"{w}/k.p12", "rb").read(), b"android")
open(f"{w}/key.pem", "wb").write(k.private_bytes(Encoding.PEM, PrivateFormat.PKCS8, NoEncryption()))
open(f"{w}/cert.der", "wb").write(c.public_bytes(Encoding.DER))
EOF

# 3. BIOS in, align (4 bytes, .so pages 16 KiB), sign v2, verify.
python3 "$here/add_bios.py" "${cloud_args[@]}" "${koko_args[@]}" "$work/ci.apk" "$work/unaligned.apk" "$bios"/*
# Wallpaper and pocket labels carried over from an earlier personal APK (PERSONAL_FROM).
if [ -n "${PERSONAL_FROM:-}" ]; then
  python3 "$here/carry_personal.py" "$PERSONAL_FROM" "$work/unaligned.apk"
fi
# The pocket No-Intro lists, so bundled labels need no download (those carried over are kept).
# DATS_DIR=<folder with the lists> takes them from disk instead of libretro-database.
if [ "${PERSONAL_BARE:-}" != 1 ]; then
  python3 "$here/add_dats.py" "$work/unaligned.apk" ${DATS_DIR:+--from "$DATS_DIR"}
fi
# A personal build without them shipped three times (3.3.0 test20-22): refuse it. PERSONAL_BARE=1 allows it.
if [ "${PERSONAL_BARE:-}" != 1 ]; then
  names="$(unzip -Z -1 "$work/unaligned.apk")"
  for need in assets/personal/wallpaper.png assets/personal/labels/version.txt \
      assets/personal/dats/{WS,WSC,NGP,NGPC}.dat; do
    grep -Fxq "$need" <<<"$names" || { echo "personal APK lacks $need: set PERSONAL_FROM=<earlier personal apk>" >&2; exit 1; }
  done
  # Standing rule (2026-12-26): a personal APK is COMPLETE. Also required: the sync preset, the koko
  # shaders, and every BIOS in the BIOS folder.
  for need in assets/personal/cloud.json assets/shaders/koko/manifest.json; do
    grep -Fxq "$need" <<<"$names" || { echo "personal APK lacks $need (incomplete; PERSONAL_BARE=1 to override)" >&2; exit 1; }
  done
  for f in "$bios"/*; do
    n="assets/bios/$(basename "$f" | tr '[:upper:]' '[:lower:]')"
    grep -Fxq "$n" <<<"$names" || { echo "personal APK lacks $n" >&2; exit 1; }
  done
fi
repro-apk zipalign -P 16 4 "$work/unaligned.apk" "$work/aligned.apk"
python3 "$here/v2sign.py" "$work/key.pem" "$work/cert.der" "$work/aligned.apk" "$out"
apksigtool verify "$out" | tail -1
apksigtool parse "$out" | grep "X.509 SHA256"   # must match the CI build's certificate
unzip -Z -1 "$out" | grep -E "assets/(bios|personal)/"
if [ "${#koko_args[@]}" -gt 0 ]; then unzip -Z -1 "$out" | grep -Fx "assets/shaders/koko/manifest.json"; fi
