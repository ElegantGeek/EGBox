#!/usr/bin/env bash
# login-app.sh — 应用登录流程包装器。
# 用法：login-app.sh
# Kotlin 把 recipe JSON 写到 $EGBOX_DIR/tmp/recipe.json 后调用；
# 容器内 container-login.py 按 login.type 分发：qr / terminal / url，结果 JSON 落盘。
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=common.sh
source "$SCRIPT_DIR/common.sh"

RECIPE="${1:-/mnt/egbox/tmp/recipe.json}"

# shellcheck disable=SC2086
exec "$(eg_proot_distro)" login "$DEBIAN_DISTRO" $(eg_login_args) -- \
    python3 /mnt/egbox/bin/container-login.py "$RECIPE"
