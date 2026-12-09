#!/usr/bin/env bash
# CI entry point shared by rollback-apk.yml and the rollbacks job of
# test-apk.yml. Env: GH_TOKEN, ANDROID_SDK_ROOT; optional COUNT (5), FORCE
# (true/false), EXTRA_TAG. Run from the repository root.
set -euo pipefail
BT="$ANDROID_SDK_ROOT/build-tools/35.0.0"
if [ ! -x "$BT/apksigner" ]; then
  MANAGER="$(find "$ANDROID_SDK_ROOT/cmdline-tools" -maxdepth 3 -type f -name sdkmanager | sort -V | tail -1)"
  { yes || true; } | "$MANAGER" --sdk_root="$ANDROID_SDK_ROOT" --install "build-tools;35.0.0" >/dev/null
fi
args=(--count "${COUNT:-5}" --build-tools "$BT")
[ "${FORCE:-false}" = "true" ] && args+=(--force)
[ -n "${EXTRA_TAG:-}" ] && args+=(--extra-tag "$EXTRA_TAG")
python3 tools/fork-dev/rollback/test_rollback.py
python3 tools/fork-dev/rollback/build_rollbacks.py "${args[@]}"
