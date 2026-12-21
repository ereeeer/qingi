#!/usr/bin/env bash
set -euo pipefail

REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)"
KS="$REPO_DIR/keystore/qingyi-release.p12"

if [ ! -f "$KS" ]; then
  echo "ERROR: Keystore not found at $KS" >&2
  exit 1
fi

echo "=== GitHub Actions Secrets Configuration Guide ==="
echo "1. QINGYI_KEY_ALIAS     = qingyi"
echo "2. QINGYI_KEYSTORE_PASS = (your keystore password)"
echo "3. QINGYI_KEY_PASS      = (your key password)"
echo "4. QINGYI_KEYSTORE_B64  ="
base64 -w 0 "$KS"
echo ""
echo "=================================================="
echo "Pinned Certificate SHA-256:"
cat "$REPO_DIR/keystore/CERT-SHA256.txt"
