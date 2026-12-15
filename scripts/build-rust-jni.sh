#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JNI_MANIFEST="${ROOT_DIR}/kotp-encoder-jni/Cargo.toml"
ANDROID_OUT_DIR="${ROOT_DIR}/app/src/main/jniLibs"
HOST_OUT_DIR="${ROOT_DIR}/app/build/rust-host-libs"

BUILD_ANDROID=true
BUILD_HOST=true

if [[ "${1:-}" == "--android" ]]; then
  BUILD_HOST=false
elif [[ "${1:-}" == "--host" ]]; then
  BUILD_ANDROID=false
elif [[ -n "${1:-}" ]]; then
  echo "Usage: $0 [--android | --host]" >&2
  exit 1
fi

resolve_ndk_home() {
  if [[ -n "${ANDROID_NDK_HOME:-}" && -d "${ANDROID_NDK_HOME}" ]]; then
    echo "${ANDROID_NDK_HOME}"
    return 0
  fi
  if [[ -n "${ANDROID_NDK_LATEST_HOME:-}" && -d "${ANDROID_NDK_LATEST_HOME}" ]]; then
    echo "${ANDROID_NDK_LATEST_HOME}"
    return 0
  fi
  if [[ -n "${ANDROID_NDK_ROOT:-}" && -d "${ANDROID_NDK_ROOT}" ]]; then
    echo "${ANDROID_NDK_ROOT}"
    return 0
  fi
  local sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  if [[ -n "${sdk_root}" && -d "${sdk_root}/ndk" ]]; then
    local latest
    latest="$(ls -1d "${sdk_root}/ndk/"* 2>/dev/null | sort -V | tail -n 1 || true)"
    if [[ -n "${latest}" && -d "${latest}" ]]; then
      echo "${latest}"
      return 0
    fi
  fi
  return 1
}

if [[ "${BUILD_ANDROID}" == "true" ]]; then
  if ! command -v cargo-ndk >/dev/null 2>&1; then
    echo "Error: cargo-ndk is not installed. Install with: cargo install cargo-ndk" >&2
    exit 1
  fi

  NDK_PATH="$(resolve_ndk_home || true)"
  if [[ -z "${NDK_PATH}" ]]; then
    echo "Error: Android NDK not found. Set ANDROID_NDK_HOME or install NDK via sdkmanager." >&2
    exit 1
  fi
  export ANDROID_NDK_HOME="${NDK_PATH}"
  echo "[rust-jni] Using ANDROID_NDK_HOME=${ANDROID_NDK_HOME}"

  mkdir -p "${ANDROID_OUT_DIR}"
  (
    cd "${ROOT_DIR}/kotp-encoder-jni"
    cargo ndk \
      -t arm64-v8a \
      -t x86_64 \
      --platform 24 \
      -o "${ANDROID_OUT_DIR}" \
      build --release
  )

  for abi in arm64-v8a x86_64; do
    so_file="${ANDROID_OUT_DIR}/${abi}/libkotp_encoder_jni.so"
    if [[ ! -f "${so_file}" ]]; then
      echo "Error: Expected Android native library missing: ${so_file}" >&2
      exit 1
    fi
    echo "[rust-jni] Built ${so_file} ($(du -h "${so_file}" | cut -f1))"
    if command -v readelf >/dev/null 2>&1; then
      readelf -l "${so_file}" | grep -E "LOAD" | head -n 4 || true
    fi
  done
fi

if [[ "${BUILD_HOST}" == "true" ]]; then
  echo "[rust-jni] Building host JNI library for JVM / Robolectric unit tests..."
  (
    cd "${ROOT_DIR}/kotp-encoder-jni"
    cargo build --release
  )
  mkdir -p "${HOST_OUT_DIR}"

  copied=false
  for candidate in \
    "${ROOT_DIR}/kotp-encoder-jni/target/release/libkotp_encoder_jni.so" \
    "${ROOT_DIR}/kotp-encoder-jni/target/release/libkotp_encoder_jni.dylib" \
    "${ROOT_DIR}/kotp-encoder-jni/target/release/kotp_encoder_jni.dll"; do
    if [[ -f "${candidate}" ]]; then
      cp "${candidate}" "${HOST_OUT_DIR}/"
      echo "[rust-jni] Copied host library $(basename "${candidate}") to ${HOST_OUT_DIR}/ ($(du -h "${candidate}" | cut -f1))"
      copied=true
    fi
  done

  if [[ "${copied}" != "true" ]]; then
    echo "Error: Host Rust JNI shared library was not produced." >&2
    exit 1
  fi
fi
