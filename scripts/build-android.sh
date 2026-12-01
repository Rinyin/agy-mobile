#!/usr/bin/env bash
set -euo pipefail

# Local Android build & unit-test helper for agy-mobile.
# Checks JDK 17+, Android SDK, and Gradle / gradlew gracefully before building.
#
# Optional release signing environment variables:
#   ANDROID_KEYSTORE_PATH (or ANDROID_KEYSTORE_BASE64)
#   ANDROID_KEYSTORE_PASSWORD
#   ANDROID_KEY_ALIAS
#   ANDROID_KEY_PASSWORD

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
ANDROID_DIR="${REPO_ROOT}/agy-mobile"
OUT_DIR="${OUT_DIR:-${REPO_ROOT}/dist}"
VARIANT="debug"
RUN_TESTS=true

usage() {
  cat <<EOF
Usage: $(basename "$0") [debug|release|test|all] [options]

Targets:
  debug             Run JVM unit tests and build dist/agy-mobile-debug.apk (default)
  release           Run JVM unit tests and build release APK (signed if signing env vars are set)
  test              Run JVM unit tests only (testDebugUnitTest)
  all               Run JVM unit tests and build both debug and release APKs

Options:
  --skip-tests      Skip testDebugUnitTest when building APKs
  --out-dir <dir>   Output directory (default: ${REPO_ROOT}/dist)
  -h, --help        Show this help message
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    debug|release|test|all)
      VARIANT="$1"
      shift
      ;;
    --skip-tests)
      RUN_TESTS=false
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
      echo "Unknown argument: $1" >&2
      usage >&2
      exit 1
      ;;
  esac
done

# 1. Check JDK 17+
JAVA_BIN=""
if [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/java" ]]; then
  JAVA_BIN="${JAVA_HOME}/bin/java"
elif command -v java >/dev/null 2>&1; then
  JAVA_BIN="$(command -v java)"
fi

if [[ -z "${JAVA_BIN}" ]]; then
  cat >&2 <<'EOF'
Error: Java / JDK 17+ not found on this machine.
To build agy-mobile locally on Ubuntu:
  sudo apt-get update && sudo apt-get install -y openjdk-17-jdk
Or push/trigger the GitHub Actions workflow (.github/workflows/ci.yml).
EOF
  exit 1
fi

JAVA_VER_LINE="$("${JAVA_BIN}" -version 2>&1 | head -n 1)"
JAVA_MAJOR="$(printf '%s' "${JAVA_VER_LINE}" | sed -nE 's/.*version "([0-9]+).*/\1/p')"
echo "Detected Java: ${JAVA_VER_LINE}"
if [[ -n "${JAVA_MAJOR}" && "${JAVA_MAJOR}" -lt 17 ]]; then
  echo "Error: JDK 17 or newer is required (detected major version ${JAVA_MAJOR})." >&2
  exit 1
fi

# 2. Check Android SDK
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "${SDK_ROOT}" && -f "${ANDROID_DIR}/local.properties" ]]; then
  SDK_ROOT="$(awk -F= '/^sdk\.dir=/{print $2}' "${ANDROID_DIR}/local.properties" | tr -d '\r')"
fi
if [[ -z "${SDK_ROOT}" ]]; then
  for candidate in "${HOME}/Android/Sdk" "/opt/android-sdk" "/usr/lib/android-sdk"; do
    if [[ -d "${candidate}" ]]; then
      SDK_ROOT="${candidate}"
      break
    fi
  done
fi

if [[ -z "${SDK_ROOT}" || ! -d "${SDK_ROOT}" ]]; then
  cat >&2 <<'EOF'
Error: Android SDK not found (ANDROID_HOME / ANDROID_SDK_ROOT unset and no local SDK detected).
Install Android SDK Platform 35 & Build-Tools (e.g. via Android Studio or cmdline-tools) and set:
  export ANDROID_HOME="$HOME/Android/Sdk"
Or trigger GitHub Actions (.github/workflows/ci.yml / release.yml) to build APKs in CI.
EOF
  exit 1
fi
export ANDROID_HOME="${SDK_ROOT}"
export ANDROID_SDK_ROOT="${SDK_ROOT}"
echo "Detected Android SDK: ${ANDROID_HOME}"

# 3. Resolve Gradle command (prefer ./gradlew when wrapper jar is also present)
GRADLE_CMD=""
if [[ -f "${ANDROID_DIR}/gradlew" && -f "${ANDROID_DIR}/gradle/wrapper/gradle-wrapper.jar" ]]; then
  chmod +x "${ANDROID_DIR}/gradlew"
  GRADLE_CMD="./gradlew"
elif command -v gradle >/dev/null 2>&1; then
  GRADLE_CMD="gradle"
else
  cat >&2 <<'EOF'
Error: Neither complete Gradle wrapper (agy-mobile/gradlew + gradle/wrapper/gradle-wrapper.jar) nor system 'gradle' was found.
Install Gradle 8.11.1 (or run 'gradle wrapper --gradle-version 8.11.1' inside agy-mobile/),
or build via GitHub Actions (.github/workflows/ci.yml).
EOF
  exit 1
fi
echo "Using Gradle command: ${GRADLE_CMD}"

# 4. Compute Gradle tasks
TASKS=()
if [[ "${VARIANT}" == "test" ]]; then
  TASKS+=("testDebugUnitTest")
else
  if [[ "${RUN_TESTS}" == "true" ]]; then
    TASKS+=("testDebugUnitTest")
  fi
  if [[ "${VARIANT}" == "debug" || "${VARIANT}" == "all" ]]; then
    TASKS+=("assembleDebug")
  fi
  if [[ "${VARIANT}" == "release" || "${VARIANT}" == "all" ]]; then
    TASKS+=("assembleRelease")
  fi
fi

echo "Running Gradle tasks: ${TASKS[*]}"
(
  cd "${ANDROID_DIR}"
  timeout -k 15 900 "${GRADLE_CMD}" --no-daemon --stacktrace "${TASKS[@]}"
)

if [[ "${VARIANT}" == "test" ]]; then
  echo "Unit tests passed."
  exit 0
fi

mkdir -p "${OUT_DIR}"
OUT_DIR="$(cd "${OUT_DIR}" && pwd)"

if [[ "${VARIANT}" == "debug" || "${VARIANT}" == "all" ]]; then
  cp "${ANDROID_DIR}/app/build/outputs/apk/debug/app-debug.apk" "${OUT_DIR}/agy-mobile-debug.apk"
  echo "Wrote ${OUT_DIR}/agy-mobile-debug.apk"
fi

if [[ "${VARIANT}" == "release" || "${VARIANT}" == "all" ]]; then
  SIGNED_APK="${ANDROID_DIR}/app/build/outputs/apk/release/app-release.apk"
  UNSIGNED_APK="${ANDROID_DIR}/app/build/outputs/apk/release/app-release-unsigned.apk"
  BUILD_TOOLS_DIR="$(find "${ANDROID_HOME}/build-tools" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort -V | tail -n 1 || true)"

  USE_GRADLE_SIGNED=false
  if [[ -n "${ANDROID_KEYSTORE_PATH:-}" && -f "${ANDROID_KEYSTORE_PATH}" && -f "${SIGNED_APK}" ]]; then
    USE_GRADLE_SIGNED=true
  elif [[ -f "${SIGNED_APK}" && ( ! -f "${UNSIGNED_APK}" || "${SIGNED_APK}" -nt "${UNSIGNED_APK}" ) ]]; then
    USE_GRADLE_SIGNED=true
  fi

  if [[ "${USE_GRADLE_SIGNED}" == "true" ]]; then
    cp "${SIGNED_APK}" "${OUT_DIR}/agy-mobile-release.apk"
    if [[ -n "${BUILD_TOOLS_DIR}" && -x "${BUILD_TOOLS_DIR}/apksigner" ]]; then
      timeout 60 "${BUILD_TOOLS_DIR}/apksigner" verify --verbose "${OUT_DIR}/agy-mobile-release.apk"
    fi
    echo "Wrote Gradle-signed release APK: ${OUT_DIR}/agy-mobile-release.apk"
  elif [[ -f "${UNSIGNED_APK}" ]]; then
    if [[ ( -n "${ANDROID_KEYSTORE_PATH:-}" || -n "${ANDROID_KEYSTORE_BASE64:-}" ) \
          && -n "${ANDROID_KEYSTORE_PASSWORD:-}" \
          && -n "${ANDROID_KEY_ALIAS:-}" \
          && -n "${ANDROID_KEY_PASSWORD:-}" ]]; then
      TMP_DIR="$(mktemp -d)"
      trap 'rm -rf "${TMP_DIR}"' EXIT

      KEYSTORE_FILE="${ANDROID_KEYSTORE_PATH:-}"
      if [[ -z "${KEYSTORE_FILE}" ]]; then
        KEYSTORE_FILE="${TMP_DIR}/release.keystore"
        umask 077
        printf '%s' "${ANDROID_KEYSTORE_BASE64}" | base64 -d > "${KEYSTORE_FILE}"
        chmod 600 "${KEYSTORE_FILE}"
      fi

      if [[ -z "${BUILD_TOOLS_DIR}" || ! -x "${BUILD_TOOLS_DIR}/zipalign" || ! -x "${BUILD_TOOLS_DIR}/apksigner" ]]; then
        echo "Error: zipalign/apksigner not found under ${ANDROID_HOME}/build-tools." >&2
        exit 1
      fi

      ALIGNED_APK="${TMP_DIR}/app-release-aligned.apk"
      timeout 120 "${BUILD_TOOLS_DIR}/zipalign" -p -f -v 4 "${UNSIGNED_APK}" "${ALIGNED_APK}"
      timeout 120 "${BUILD_TOOLS_DIR}/apksigner" sign \
        --ks "${KEYSTORE_FILE}" \
        --ks-key-alias "${ANDROID_KEY_ALIAS}" \
        --ks-pass env:ANDROID_KEYSTORE_PASSWORD \
        --key-pass env:ANDROID_KEY_PASSWORD \
        --out "${OUT_DIR}/agy-mobile-release.apk" \
        "${ALIGNED_APK}"
      timeout 60 "${BUILD_TOOLS_DIR}/apksigner" verify --verbose "${OUT_DIR}/agy-mobile-release.apk"
      echo "Wrote signed release APK: ${OUT_DIR}/agy-mobile-release.apk"
    else
      cp "${UNSIGNED_APK}" "${OUT_DIR}/agy-mobile-release-unsigned.apk"
      echo "Notice: Signing env vars not set; wrote unsigned APK to ${OUT_DIR}/agy-mobile-release-unsigned.apk"
    fi
  else
    echo "Error: Neither ${SIGNED_APK} nor ${UNSIGNED_APK} was produced by assembleRelease." >&2
    exit 1
  fi
fi

if command -v sha256sum >/dev/null 2>&1; then
  (
    cd "${OUT_DIR}"
    shopt -s nullglob
    apks=(agy-mobile-*.apk)
    if [[ ${#apks[@]} -gt 0 ]]; then
      sha256sum "${apks[@]}"
    fi
  )
fi
