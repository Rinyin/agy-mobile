#!/usr/bin/env bash
set -euo pipefail

# Local cross-build script for agy-bridge (linux/amd64 & linux/arm64).
# Produces:
#   dist/agy-bridge-linux-amd64
#   dist/agy-bridge-linux-arm64
#   dist/SHA256SUMS

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
BRIDGE_DIR="${REPO_ROOT}/agy-bridge"
OUT_DIR="${OUT_DIR:-${REPO_ROOT}/dist}"
RUN_TESTS=false

usage() {
  cat <<EOF
Usage: $(basename "$0") [options]

Options:
  --test            Run 'go test -race ./...' before building
  --out-dir <dir>   Output directory (default: ${REPO_ROOT}/dist)
  -h, --help        Show this help message
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --test)
      RUN_TESTS=true
      shift
      ;;
    --out-dir)
      if [[ $# -lt 2 ]]; then
        echo "Error: --out-dir requires a path argument" >&2
        exit 1
      fi
      OUT_DIR="$2"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      usage >&2
      exit 1
      ;;
  esac
done

if ! command -v go >/dev/null 2>&1; then
  echo "Error: Go toolchain not found in PATH. Install Go 1.23+ first." >&2
  exit 1
fi

if [[ ! -f "${BRIDGE_DIR}/go.mod" ]]; then
  echo "Error: ${BRIDGE_DIR}/go.mod not found." >&2
  exit 1
fi

GO_VER="$(go env GOVERSION 2>/dev/null || go version | awk '{print $3}')"
echo "Using Go: ${GO_VER}"

mkdir -p "${OUT_DIR}"
OUT_DIR="$(cd "${OUT_DIR}" && pwd)"

if [[ "${RUN_TESTS}" == "true" ]]; then
  echo "[1/3] Running Go tests with race detector..."
  (
    cd "${BRIDGE_DIR}"
    timeout -k 15 240 go test -race -timeout 180s ./...
  )
fi

build_target() {
  local arch="$1"
  local out_file="${OUT_DIR}/agy-bridge-linux-${arch}"
  echo "Building linux/${arch} -> ${out_file}"
  (
    cd "${BRIDGE_DIR}"
    CGO_ENABLED=0 GOOS=linux GOARCH="${arch}" \
      timeout -k 15 300 go build \
      -trimpath \
      -ldflags="-s -w" \
      -o "${out_file}" \
      ./cmd/agy-bridge
  )
  chmod 0755 "${out_file}"
}

echo "[2/3] Cross-compiling agy-bridge (CGO_ENABLED=0)..."
build_target amd64
build_target arm64

echo "[3/3] Generating SHA256SUMS..."
(
  cd "${OUT_DIR}"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum agy-bridge-linux-amd64 agy-bridge-linux-arm64 > SHA256SUMS
    sha256sum -c SHA256SUMS
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 agy-bridge-linux-amd64 agy-bridge-linux-arm64 > SHA256SUMS
    shasum -a 256 -c SHA256SUMS
  else
    echo "Warning: neither sha256sum nor shasum found; skipping checksum file." >&2
  fi
)

ls -lh "${OUT_DIR}/agy-bridge-linux-amd64" "${OUT_DIR}/agy-bridge-linux-arm64"
if command -v file >/dev/null 2>&1; then
  file "${OUT_DIR}/agy-bridge-linux-amd64" "${OUT_DIR}/agy-bridge-linux-arm64"
fi
echo "Done. Artifacts written to ${OUT_DIR}"
