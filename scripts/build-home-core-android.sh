#!/usr/bin/env bash
# Reproducible arm64 builds of the NES, SNES, Mega Drive, PlayStation,
# TurboGrafx-CD, Neo Geo, Neo Geo Pocket and WonderSwan libretro cores, each from a pinned upstream commit with the core's own
# Android recipe (jni/Android.mk). No BIOS or ROMs.
# Usage: build-home-core-android.sh CORE
#   fceumm nestopia snes9x bsnes genesis_plus_gx picodrive pcsx_rearmed mednafen_pce_fast geolith
#   mednafen_ngp race mednafen_wswan
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
NDK="${ANDROID_NDK_HOME:-${ANDROID_SDK_ROOT:?Set ANDROID_NDK_HOME or ANDROID_SDK_ROOT}/ndk/27.2.12479018}"
[ -x "$NDK/ndk-build" ] || { echo "Android NDK ndk-build not found in $NDK" >&2; exit 1; }
LLVM="$(echo "$NDK"/toolchains/llvm/prebuilt/*/bin)"
CORE="${1:?core name}"
SUBMODULES=0
# Extra compiler flags for ndk-build (APP_CFLAGS), empty for most cores.
EXTRA_CFLAGS=""
# name | upstream repository | pinned commit | jni folder | licence file
case "$CORE" in
  fceumm)          REPO=libretro-fceumm;  PIN=ac0d00a7fc01166f84c7bac01d1084ebfd2b865e; JNI=jni;                         LICENCE=Copying ;;
  nestopia)        REPO=nestopia;         PIN=f1e02d12664834536edbf7352995a3d0cd1caef4; JNI=libretro/jni;                LICENCE=COPYING ;;
  snes9x)          REPO=snes9x;           PIN=fae2fea08f74180759ef540ee94259213f503480; JNI=libretro/jni;                LICENCE=LICENSE ;;
  bsnes)           REPO=bsnes;            PIN=63ee22f7af8f5d1ada295c2c98fd7bf261fa62a7; JNI=bsnes/target-libretro/jni;  LICENCE=LICENSE.txt ;;
  genesis_plus_gx) REPO=Genesis-Plus-GX;  PIN=f27655b592ef43f317272d79883bcaa10d3ac8ad; JNI=libretro/jni;                LICENCE=LICENSE.txt ;;
  picodrive)       REPO=picodrive;        PIN=1890c2932234c9d30f4cd3851d02228baae8f09e; JNI=jni;                         LICENCE=COPYING; SUBMODULES=1 ;;
  # ARM64 dynarec + NEON GPU; its deps are vendored, not submodules.
  pcsx_rearmed)    REPO=pcsx_rearmed;     PIN=7b0e8f8fadfbce3d170d195b9d9eecaabfa08c8e; JNI=jni;                         LICENCE=COPYING ;;
  # Beetle PCE Fast (TurboGrafx-CD), with its own CHD reader.
  mednafen_pce_fast) REPO=beetle-pce-fast-libretro; PIN=2de1ce1c3f237b161c126c54ba407990bb86d1e9; JNI=jni; LICENCE=COPYING ;;
  # Neo Geo (Geolith, BSD-3). Geolith runs its CPUs in lockstep, ten times
  # FinalBurn Neo's work: -O3 as its own Makefile builds it everywhere but Android.
  geolith)         REPO=geolith-libretro;      PIN=f91bfdee1e821c4078cea68187f72d7ee0f59d1b; JNI=libretro/jni; LICENCE=LICENSE
                   EXTRA_CFLAGS='-O3' ;;
  # Neo Geo Pocket (Beetle NeoPop default, RACE alternate) and WonderSwan (Beetle Cygne).
  mednafen_ngp)    REPO=beetle-ngp-libretro;   PIN=a50d5ac288a81f2104ddf43195a4efdd15c72227; JNI=jni;          LICENCE=COPYING ;;
  race)            REPO=RACE;                  PIN=c660d9ab5aafb47aefff90182ca90d319ad9b077; JNI=jni;          LICENCE=license.txt ;;
  mednafen_wswan)  REPO=beetle-wswan-libretro; PIN=4b01295838ea89e3f1355bbe4cb5cf98aa6108cd; JNI=jni;          LICENCE=COPYING ;;
  *) echo "Unknown home console core: $CORE" >&2; exit 1 ;;
esac
OUT="$ROOT/.build/$CORE"
SRC="$OUT/source"
mkdir -p "$OUT"
if [ ! -d "$SRC/.git" ]; then
  git init -q "$SRC"
  git -C "$SRC" remote add origin "https://github.com/libretro/$REPO.git"
fi
if [ "$(git -C "$SRC" rev-parse HEAD 2>/dev/null || true)" != "$PIN" ]; then
  git -C "$SRC" fetch --depth=1 origin "$PIN"
  git -C "$SRC" checkout --detach -q FETCH_HEAD
fi
if [ "$SUBMODULES" = 1 ]; then
  git -C "$SRC" submodule update --init --depth=1 --recursive
fi
# Patches for this core, applied strictly: never a half-patched source.
PATCHES=()
for patch_file in "$ROOT/cores/$CORE"/*.patch; do
  [ -e "$patch_file" ] || continue
  patch="$(basename "$patch_file")"
  if git -C "$SRC" apply --reverse --check "$patch_file" >/dev/null 2>&1; then
    echo "Already applied: $patch"
  elif git -C "$SRC" apply --check "$patch_file"; then
    git -C "$SRC" apply "$patch_file"
    echo "Applied: $patch"
  else
    echo "Patch mismatch (refusing to use unsafe $CORE source): $patch" >&2
    exit 1
  fi
  PATCHES+=("\"$patch\"")
done
# Only the KONKR ABI, static libc++, 16 KiB pages.
"$NDK/ndk-build" -C "$SRC/$JNI" -j"$(nproc)" \
  APP_ABI=arm64-v8a APP_PLATFORM=android-31 APP_STL=c++_static \
  APP_SUPPORT_FLEXIBLE_PAGE_SIZES=true \
  NDK_PROJECT_PATH="$SRC/$JNI/.." \
  NDK_OUT="$OUT/obj" NDK_LIBS_OUT="$OUT/libs" \
  ${EXTRA_CFLAGS:+APP_CFLAGS="$EXTRA_CFLAGS"}
LIB="$OUT/libs/arm64-v8a/libretro.so"
[ -s "$LIB" ] || { echo "Missing $CORE libretro library" >&2; exit 1; }
SYMBOLS="$("$LLVM/llvm-nm" -D --defined-only "$LIB")"
for symbol in retro_run retro_serialize retro_unserialize retro_get_system_av_info; do
  grep -q " $symbol$" <<< "$SYMBOLS" || {
    echo "Missing libretro symbol in $CORE: $symbol" >&2
    exit 1
  }
done
if "$LLVM/llvm-readelf" -d "$LIB" | grep -F 'libc++_shared.so'; then
  echo "$CORE must link libc++ statically" >&2
  exit 1
fi
DEST="$ROOT/android/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$DEST" "$ROOT/android/app/src/main/assets/licenses"
cp "$LIB" "$DEST/lib${CORE}_libretro.so"
cp "$SRC/$LICENCE" "$ROOT/android/app/src/main/assets/licenses/$CORE-$(basename "$LICENCE").txt"
PATCH_LIST="$(IFS=,; echo "${PATCHES[*]:-}")"
cat > "$ROOT/android/app/src/main/assets/core-build-$CORE.json" <<JSON
{"core":"$CORE","revision":"$PIN","patches":[$PATCH_LIST]}
JSON
echo "$CORE arm64 core: $DEST/lib${CORE}_libretro.so"
