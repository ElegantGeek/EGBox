#!/usr/bin/env bash
# Cross-compile the egbox-log EGLC bridge cdylib for Android arm64 and copy the
# resulting libegbox_log.so into egbox-core's jniLibs.
#
# Overridable environment variables (defaults match this machine):
#   EGBOX_CRATE_DIR   Cargo crate directory
#   EGBOX_JNI_DIR     Destination jniLibs directory
#   EGLC_SDK_PATH     Path to the EGLC SDK Cargo crate (default: /home/user/eglc/SDK).
#                     When different from Cargo.toml's pinned path, Cargo.toml is
#                     patched temporarily and restored on exit via trap.
#   NDK_CLANG         aarch64 Android clang (linker + C compiler); auto-detected
#                     from local.properties / ANDROID_SDK_ROOT / ANDROID_HOME when omitted.
#   CARGO_TARGET_DIR  cargo target directory (optional)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
EGBOX_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

: "${EGBOX_CRATE_DIR:=$EGBOX_ROOT/rust/egbox-log}"
: "${EGBOX_JNI_DIR:=$EGBOX_ROOT/egbox-core/src/main/jniLibs/arm64-v8a}"

# --- 探测 SDK / NDK（支持 local.properties 的 sdk.dir、环境变量与常见路径） ---
read_prop() {
    local key="$1" file="$2"
    [[ -f "$file" ]] || return 0
    sed -n "s/^[[:space:]]*${key}[[:space:]]*=[[:space:]]*//p" "$file" | tail -n 1 | tr -d '\r'
}

SDK_DIR="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
LP_SDK="$(read_prop 'sdk.dir' "$EGBOX_ROOT/local.properties")"
if [[ -n "$LP_SDK" && -d "$LP_SDK" ]]; then
    SDK_DIR="$LP_SDK"
fi
NDK_VER="$(read_prop 'ndkVersion' "$EGBOX_ROOT/gradle.properties")"
: "${NDK_VER:=28.2.13676358}"

if [[ -z "${NDK_CLANG:-}" ]]; then
    for candidate in \
        "${ANDROID_NDK_HOME:+$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang}" \
        "${NDK_HOME:+$NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang}" \
        "${SDK_DIR:+$SDK_DIR/ndk/$NDK_VER/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang}" \
        "/home/user/Android/Sdk/ndk/$NDK_VER/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang" \
        "/home/user/android-sdk/ndk/$NDK_VER/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang"; do
        [[ -z "$candidate" ]] && continue
        if [[ -x "$candidate" ]]; then
            NDK_CLANG="$candidate"
            break
        fi
    done
fi
NDK_CLANG="${NDK_CLANG:-/home/user/Android/Sdk/ndk/$NDK_VER/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang}"

TARGET="aarch64-linux-android"
PROFILE="release"
LIB_NAME="libegbox_log.so"

if [[ ! -x "$NDK_CLANG" ]]; then
    echo "error: NDK clang not found or not executable: $NDK_CLANG (set NDK_CLANG explicitly)" >&2
    exit 1
fi
if [[ ! -f "$EGBOX_CRATE_DIR/Cargo.toml" ]]; then
    echo "error: crate Cargo.toml not found: $EGBOX_CRATE_DIR/Cargo.toml" >&2
    exit 1
fi

# --- 可选 EGLC SDK 路径覆盖（带 trap 恢复原文件，绝不残留改动） ---
EGLC_SDK_PATH="${EGLC_SDK_PATH:-$(read_prop 'eglc.sdk.path' "$EGBOX_ROOT/local.properties")}"
: "${EGLC_SDK_PATH:=/home/user/eglc/SDK}"
MANIFEST="$EGBOX_CRATE_DIR/Cargo.toml"
TMP_MANIFEST_BAK=""

cleanup_manifest() {
    if [[ -n "$TMP_MANIFEST_BAK" && -f "$TMP_MANIFEST_BAK" ]]; then
        cp -p "$TMP_MANIFEST_BAK" "$MANIFEST"
        rm -f "$TMP_MANIFEST_BAK"
        TMP_MANIFEST_BAK=""
    fi
}
trap cleanup_manifest EXIT INT TERM

if [[ ! -f "$EGLC_SDK_PATH/Cargo.toml" ]]; then
    echo "error: EGLC SDK Cargo.toml not found at: $EGLC_SDK_PATH (set EGLC_SDK_PATH)" >&2
    exit 1
fi

CURRENT_EGLC_PATH="$(python3 - "$MANIFEST" <<'PY'
import re, sys
text = open(sys.argv[1], encoding="utf-8").read()
m = re.search(r'^eglc\s*=\s*\{\s*path\s*=\s*"([^"]+)"', text, re.M)
print(m.group(1) if m else "")
PY
)"

if [[ "$CURRENT_EGLC_PATH" != "$EGLC_SDK_PATH" ]]; then
    TMP_MANIFEST_BAK="$(mktemp /tmp/egbox-log-cargotoml-XXXXXX.toml)"
    cp -p "$MANIFEST" "$TMP_MANIFEST_BAK"
    python3 - "$MANIFEST" "$EGLC_SDK_PATH" <<'PY'
import re, sys
path, sdk = sys.argv[1], sys.argv[2]
text = open(path, encoding="utf-8").read()
new_text, count = re.subn(
    r'(^eglc\s*=\s*\{\s*path\s*=\s*")[^"]+("\s*\})',
    lambda m: m.group(1) + sdk.replace("\\", "\\\\") + m.group(2),
    text, count=1, flags=re.M,
)
if count != 1:
    raise SystemExit("failed to rewrite eglc path in Cargo.toml")
with open(path, "w", encoding="utf-8") as f:
    f.write(new_text)
PY
    echo "[build] using EGLC SDK override: $EGLC_SDK_PATH (original Cargo.toml restored on exit)"
fi

export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK_CLANG"
# 16 KiB page-size alignment for devices with 16 KB pages.
export RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"

echo "[build] crate:  $EGBOX_CRATE_DIR"
echo "[build] target: $TARGET ($PROFILE)"
echo "[build] linker: $NDK_CLANG"

cargo build \
    --manifest-path "$MANIFEST" \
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
