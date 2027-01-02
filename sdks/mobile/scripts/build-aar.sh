#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODULE_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
OUT_DIR="${1:-${MODULE_DIR}/dist/android}"
AAR_PATH="${OUT_DIR}/cheeseim-core.aar"
MANIFEST_PATH="${OUT_DIR}/cheeseim-core.aar.sha256"

if ! command -v gomobile >/dev/null 2>&1; then
  echo "error: gomobile not found in PATH" >&2
  echo "install: go install golang.org/x/mobile/cmd/gomobile@latest && gomobile init" >&2
  exit 1
fi

mkdir -p "${OUT_DIR}"
rm -f "${AAR_PATH}"

cd "${MODULE_DIR}"
gomobile bind \
  -target=android \
  -androidapi=26 \
  -o "${AAR_PATH}" \
  ./binding

(
  cd "${OUT_DIR}"
  shasum -a 256 "cheeseim-core.aar"
) > "${MANIFEST_PATH}"

echo "built: ${AAR_PATH}"
echo "manifest: ${MANIFEST_PATH}"
