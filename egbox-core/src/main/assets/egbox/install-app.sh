#!/usr/bin/env bash
# install-app.sh — 通用安装引擎宿主包装器。
# 用法：install-app.sh [result.json]
# Kotlin 把 recipe JSON 写到 $EGBOX_DIR/tmp/recipe.json（容器内 /mnt/egbox/tmp/recipe.json），
# 再调用本脚本；结果 JSON 写到 /mnt/egbox/tmp/result-<id>.json（宿主即 $EGBOX_DIR/tmp/）。
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=common.sh
source "$SCRIPT_DIR/common.sh"

RESULT="${1:-}"
EXTRA=()
if [ -n "$RESULT" ]; then EXTRA+=("$RESULT"); fi

# shellcheck disable=SC2086
exec "$(eg_proot_distro)" login "$DEBIAN_DISTRO" $(eg_login_args) -- \
    python3 /mnt/egbox/bin/container-install.py "/mnt/egbox/tmp/recipe.json" "${EXTRA[@]}"
