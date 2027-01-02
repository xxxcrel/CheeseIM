#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODULE_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
OUT_DIR="${1:-${MODULE_DIR}/dist/ios}"
FRAMEWORK_PATH="${OUT_DIR}/CheeseIMCore.xcframework"
MANIFEST_PATH="${OUT_DIR}/CheeseIMCore.xcframework.sha256"

if ! command -v gomobile >/dev/null 2>&1; then
  echo "error: gomobile not found in PATH" >&2
  echo "install: go install golang.org/x/mobile/cmd/gomobile@latest && gomobile init" >&2
  exit 1
fi

mkdir -p "${OUT_DIR}"
rm -rf "${FRAMEWORK_PATH}"

cd "${MODULE_DIR}"
gomobile bind \
  -target=ios,iossimulator \
  -iosversion=18.0 \
  -o "${FRAMEWORK_PATH}" \
  ./binding

(
  cd "${OUT_DIR}"
  find "CheeseIMCore.xcframework" -type f | sort | xargs shasum -a 256
) > "${MANIFEST_PATH}"

echo "built: ${FRAMEWORK_PATH}"
echo "manifest: ${MANIFEST_PATH}"
