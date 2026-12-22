#!/usr/bin/env bash
# update-app.sh — 按 recipe 重新安装最新版本（旧版本目录保留为 backup-<旧版本>）。
# 与 install-app.sh 等价：容器内引擎负责备份旧版本目录；宿主包装器复用同一入口。
# 用法：update-app.sh [result.json]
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
