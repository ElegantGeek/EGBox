#!/usr/bin/env bash
# Cross-compile the egbox-log EGLC bridge cdylib for Android arm64 and copy the
# resulting libegbox_log.so into egbox-core's jniLibs.
#
# Overridable environment variables (defaults match this machine):
#   EGBOX_CRATE_DIR   Cargo crate directory
#   EGBOX_JNI_DIR     Destination jniLibs directory
#   NDK_CLANG         aarch64 Android clang (linker + C compiler)
#   CARGO_TARGET_DIR  cargo target directory (optional)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
EGBOX_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

: "${EGBOX_CRATE_DIR:=$EGBOX_ROOT/rust/egbox-log}"
: "${EGBOX_JNI_DIR:=$EGBOX_ROOT/egbox-core/src/main/jniLibs/arm64-v8a}"
: "${NDK_CLANG:=/home/user/Android/Sdk/ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang}"

TARGET="aarch64-linux-android"
PROFILE="release"
LIB_NAME="libegbox_log.so"

if [[ ! -x "$NDK_CLANG" ]]; then
    echo "error: NDK clang not found or not executable: $NDK_CLANG" >&2
    exit 1
fi
if [[ ! -f "$EGBOX_CRATE_DIR/Cargo.toml" ]]; then
    echo "error: crate Cargo.toml not found: $EGBOX_CRATE_DIR/Cargo.toml" >&2
    exit 1
fi

export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK_CLANG"
# 16 KiB page-size alignment for devices with 16 KB pages.
export RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"

echo "[build] crate:  $EGBOX_CRATE_DIR"
echo "[build] target: $TARGET ($PROFILE)"
echo "[build] linker: $NDK_CLANG"

cargo build \
    --manifest-path "$EGBOX_CRATE_DIR/Cargo.toml" \
    --target "$TARGET" \
    --profile "$PROFILE"

SRC_SO="${CARGO_TARGET_DIR:-$EGBOX_CRATE_DIR/target}/$TARGET/$PROFILE/$LIB_NAME"
if [[ ! -f "$SRC_SO" ]]; then
    echo "error: built shared object not found: $SRC_SO" >&2
    exit 1
fi

mkdir -p "$EGBOX_JNI_DIR"
cp -f "$SRC_SO" "$EGBOX_JNI_DIR/$LIB_NAME"

echo "[build] installed: $EGBOX_JNI_DIR/$LIB_NAME"
echo "[build] done."
