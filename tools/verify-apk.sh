#!/usr/bin/env bash
set -euo pipefail

REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)"
APK_PATH="${1:-$REPO_DIR/app/build/outputs/apk/release/app-release.apk}"
EXPECTED_SHA_FILE="$REPO_DIR/keystore/CERT-SHA256.txt"

if [ ! -f "$APK_PATH" ]; then
  echo "ERROR: APK not found at $APK_PATH" >&2
  exit 1
fi

if [ -f /tmp/kf273/env ]; then
  # shellcheck disable=SC1091
  . /tmp/kf273/env
fi

APKSIGNER_JAR="${ANDROID_HOME:-/tmp/kf273/sdk}/build-tools/35.0.0/lib/apksigner.jar"
CERT_OUT="$(java -jar "$APKSIGNER_JAR" verify --verbose --print-certs "$APK_PATH")"
echo "$CERT_OUT"

NORM_EXPECTED="$(tr -d '[:space:]:' < "$EXPECTED_SHA_FILE" | tr '[:lower:]' '[:upper:]')"
NORM_ACTUAL="$(echo "$CERT_OUT" | awk '/certificate SHA-256 digest:/{print toupper($NF); exit}' | tr -d ':')"

if [ "$NORM_EXPECTED" != "$NORM_ACTUAL" ]; then
  echo "ERROR: APK SHA-256 certificate mismatch! Expected $NORM_EXPECTED, got $NORM_ACTUAL" >&2
  exit 1
fi
echo "OK: Solidified certificate verified ($NORM_ACTUAL)"

# Verify arm64-v8a native libs only (no x86/armeabi bloat)
python3 - "$APK_PATH" <<'PY'
import sys, zipfile
apk = sys.argv[1]
with zipfile.ZipFile(apk, 'r') as zf:
    names = zf.namelist()
    libs = [n for n in names if n.startswith('lib/')]
    bad = [n for n in libs if not n.startswith('lib/arm64-v8a/')]
    if bad:
        raise SystemExit(f"ERROR: Non-arm64 native libraries found: {bad[:5]}")
    arm64 = [n for n in libs if n.startswith('lib/arm64-v8a/')]
    print(f"OK: Native ABI check passed ({len(arm64)} arm64-v8a .so files, 0 foreign ABIs)")
PY
