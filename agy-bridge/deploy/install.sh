#!/usr/bin/env bash
set -euo pipefail

# Ubuntu 24.04 user-level systemd installer for agy-bridge (no root required).

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

INSTALL_BIN_DIR="${HOME}/.local/bin"
CONFIG_DIR="${HOME}/.config/agy-bridge"
CONFIG_FILE="${CONFIG_DIR}/config.yaml"
DATA_DIR="${HOME}/.local/share/agy-bridge"
UPLOAD_DIR="${TMPDIR:-/tmp}/agy-bridge-uploads"
SYSTEMD_USER_DIR="${HOME}/.config/systemd/user"
SERVICE_DEST="${SYSTEMD_USER_DIR}/agy-bridge.service"

BINARY_SRC=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --binary)
      BINARY_SRC="$2"
      shift 2
      ;;
    *)
      echo "Unknown option: $1" >&2
      echo "Usage: $0 [--binary /path/to/agy-bridge]" >&2
      exit 1
      ;;
  esac
done

mkdir -p "${INSTALL_BIN_DIR}" "${CONFIG_DIR}" "${DATA_DIR}" "${UPLOAD_DIR}" "${SYSTEMD_USER_DIR}"
chmod 700 "${CONFIG_DIR}" "${DATA_DIR}" "${UPLOAD_DIR}"

if [[ -n "${BINARY_SRC}" ]]; then
  echo "[1/5] Installing prebuilt binary from ${BINARY_SRC}..."
  install -m 0755 "${BINARY_SRC}" "${INSTALL_BIN_DIR}/agy-bridge"
else
  echo "[1/5] Building agy-bridge from source..."
  if ! command -v go >/dev/null 2>&1; then
    echo "Error: Go toolchain not found in PATH. Install Go 1.23+ or pass --binary." >&2
    exit 1
  fi
  (
    cd "${REPO_ROOT}"
    RAW_VERSION="${VERSION:-$(git -C "${REPO_ROOT}" describe --tags --exact-match 2>/dev/null || git -C "${REPO_ROOT}" rev-parse --short HEAD 2>/dev/null || echo dev)}"
    BRIDGE_VERSION="${RAW_VERSION#v}"
    timeout 300 go build -trimpath -ldflags="-s -w -X agy-bridge/internal/server.BridgeVersion=${BRIDGE_VERSION}" -o "${INSTALL_BIN_DIR}/agy-bridge" ./cmd/agy-bridge
  )
  chmod 0755 "${INSTALL_BIN_DIR}/agy-bridge"
fi

echo "[2/5] Preparing configuration..."
if [[ ! -f "${CONFIG_FILE}" ]]; then
  AGY_BIN="$(command -v agy || true)"
  if [[ -z "${AGY_BIN}" && -x "${HOME}/.local/bin/agy" ]]; then
    AGY_BIN="${HOME}/.local/bin/agy"
  elif [[ -z "${AGY_BIN}" && -x "/usr/local/bin/agy" ]]; then
    AGY_BIN="/usr/local/bin/agy"
  elif [[ -z "${AGY_BIN}" ]]; then
    AGY_BIN="${HOME}/.local/bin/agy"
  fi
  TS_IP=""
  if command -v tailscale >/dev/null 2>&1; then
    TS_IP="$(timeout 5 tailscale ip -4 2>/dev/null | head -n1 || true)"
  fi
  if [[ -z "${TS_IP}" ]]; then
    TS_IP="127.0.0.1"
    echo "  Warning: Tailscale IPv4 not detected; defaulting listen to ${TS_IP}:8787."
    echo "           Edit ${CONFIG_FILE} with your Tailscale IP before mobile pairing."
  fi

  HOST_NAME="$(hostname 2>/dev/null || echo "ubuntu-dev-01")"
  TOKEN_OUTPUT="$("${INSTALL_BIN_DIR}/agy-bridge" token --plain)"
  RAW_TOKEN="$(printf '%s\n' "${TOKEN_OUTPUT}" | awk -F= '/^token=/{print $2}')"
  TOKEN_HASH="$(printf '%s\n' "${TOKEN_OUTPUT}" | awk -F= '/^sha256=/{print $2}')"

  DEFAULT_PROJ="${HOME}/projects"
  mkdir -p "${DEFAULT_PROJ}"
  umask 077
  cat > "${CONFIG_FILE}" <<EOF
server:
  name: "${HOST_NAME}"
  listen: "${TS_IP}:8787"
  token_sha256: "${TOKEN_HASH}"

agy:
  binary_path: "${AGY_BIN}"
  extra_env: []
  disable_telemetry: false

storage:
  data_dir: "${DATA_DIR}"
  upload_dir: "${UPLOAD_DIR}"
  max_upload_mb: 20
  attachment_ttl_hours: 168

projects:
  - id: "projects"
    name: "Projects"
    path: "${DEFAULT_PROJ}"
EOF
  chmod 0600 "${CONFIG_FILE}"
  echo "  Created ${CONFIG_FILE} (mode 0600)."
  echo "  IMPORTANT: Save your initial bearer token (shown once):"
  echo "    ${RAW_TOKEN}"
  echo "  Edit ${CONFIG_FILE} to configure your whitelisted projects."
else
  chmod 0600 "${CONFIG_FILE}"
  echo "  Existing ${CONFIG_FILE} preserved (verified mode 0600)."
fi

echo "[3/5] Installing user-level systemd service..."
install -m 0644 "${SCRIPT_DIR}/agy-bridge.service" "${SERVICE_DEST}"

echo "[4/5] Enabling user linger and systemd service..."
if command -v loginctl >/dev/null 2>&1; then
  if ! timeout 10 loginctl enable-linger "${USER}" 2>/dev/null; then
    echo "  Note: Could not enable linger automatically. Run manually if needed:"
    echo "        loginctl enable-linger ${USER}"
  fi
fi

if command -v systemctl >/dev/null 2>&1 && timeout 10 systemctl --user show-environment >/dev/null 2>&1; then
  timeout 15 systemctl --user daemon-reload
  timeout 15 systemctl --user enable --now agy-bridge.service
  echo "  systemd user service agy-bridge.service enabled and started."
else
  echo "  Note: User systemd bus is not active in this shell."
  echo "        Run: systemctl --user daemon-reload && systemctl --user enable --now agy-bridge"
fi

echo "[5/5] Next steps:"
echo "  1. Run preflight diagnostics: ${INSTALL_BIN_DIR}/agy-bridge doctor --config ${CONFIG_FILE}"
echo "  2. Display pairing QR code:   ${INSTALL_BIN_DIR}/agy-bridge pair --config ${CONFIG_FILE}"
