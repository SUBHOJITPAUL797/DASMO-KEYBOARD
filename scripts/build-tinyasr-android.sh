#!/usr/bin/env bash
set -euo pipefail

TINYASR_REPO="${TINYASR_REPO:-https://github.com/dkaraush/tinyasr.git}"
TINYASR_COMMIT="${TINYASR_COMMIT:-82df8aaa266baacd80f54f80459028dd24e55b31}"
ANDROID_PLATFORM="${ANDROID_PLATFORM:-21}"
WORK_DIR="${TINYASR_WORK_DIR:-/tmp/tinyasr-src}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
OUT_BASE="${REPO_ROOT}/app/src/main/jni/tinyasr"

echo "==> Building Telegram TinyASR (${TINYASR_COMMIT}) for Android API ${ANDROID_PLATFORM}"

if [ ! -d "${WORK_DIR}/.git" ]; then
    git clone "${TINYASR_REPO}" "${WORK_DIR}"
fi

cd "${WORK_DIR}"
if [ "$(git rev-parse HEAD)" != "${TINYASR_COMMIT}" ]; then
    git fetch origin "${TINYASR_COMMIT}" --depth 1 || git fetch origin
    git checkout --detach "${TINYASR_COMMIT}"
fi

# Ensure cargo-ndk is available
if ! command -v cargo-ndk >/dev/null 2>&1; then
    echo "ERROR: cargo-ndk is not installed. Install with: cargo install cargo-ndk"
    exit 1
fi

# Build all 4 ABIs matching app/build.gradle.kts abiFilters
declare -A ABI_MAP=(
    ["arm64-v8a"]="aarch64-linux-android"
    ["armeabi-v7a"]="armv7-linux-androideabi"
    ["x86"]="i686-linux-android"
    ["x86_64"]="x86_64-linux-android"
)

# Allow overriding ABIs via env (comma- or space-separated)
REQUESTED_ABIS="${TINYASR_ABIS:-arm64-v8a armeabi-v7a x86 x86_64}"

mkdir -p "${OUT_BASE}/include"
cp -f "${WORK_DIR}/include/tinyasr.h" "${OUT_BASE}/include/tinyasr.h"
cp -f "${WORK_DIR}/include/tinylid.h" "${OUT_BASE}/include/tinylid.h"
cp -f "${WORK_DIR}/LICENSE" "${OUT_BASE}/LICENSE"

# tinyasr's ARMv7 inline asm kernels require NEON (default on modern NDK armeabi-v7a)
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS="${CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS:--C target-feature=+neon}"

CARGO_NDK_ARGS=()
for abi in ${REQUESTED_ABIS}; do
    CARGO_NDK_ARGS+=(-t "${abi}")
done

cargo ndk "${CARGO_NDK_ARGS[@]}" --platform "${ANDROID_PLATFORM}" build --release --features c-api

for abi in ${REQUESTED_ABIS}; do
    rust_target="${ABI_MAP[${abi}]}"
    src_lib="${WORK_DIR}/target/${rust_target}/release/libtinyasr.a"
    dst_dir="${OUT_BASE}/libs/${abi}"
    if [ ! -f "${src_lib}" ]; then
        echo "ERROR: Missing compiled static library: ${src_lib}"
        exit 1
    fi
    mkdir -p "${dst_dir}"
    cp -f "${src_lib}" "${dst_dir}/libtinyasr.a"
    ls -lh "${dst_dir}/libtinyasr.a"
done

echo "==> TinyASR Android static libraries installed into ${OUT_BASE}/libs/"
