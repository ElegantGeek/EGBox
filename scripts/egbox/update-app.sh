#!/usr/bin/env bash
# update-app.sh — 按 recipe 重新安装最新版本（旧版本目录保留为 backup-<旧版本>）。
# 与 install-app.sh 等价：容器内引擎负责备份旧版本目录（mode 走默认 install/upsert 语义）。
# 用法：update-app.sh [result.json] [recipe.json]
#   $1 result.json：可选，容器内结果 JSON 路径。
#   $2 recipe.json：可选，容器内 recipe 路径，默认 /mnt/egbox/tmp/recipe.json。
#   - $1 非空：container-install.py "$RECIPE" "$RESULT"
#   - $1 为空：container-install.py "$RECIPE"（绝不传空字符串占位导致位置左移）
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=common.sh
source "$SCRIPT_DIR/common.sh"

RESULT="${1:-}"
RECIPE="${2:-/mnt/egbox/tmp/recipe.json}"
eg_init_login_args

if [ -n "$RESULT" ]; then
    exec "$(eg_proot_distro)" login "$DEBIAN_DISTRO" "${EG_LOGIN_ARGS[@]}" -- \
        python3 /mnt/egbox/bin/container-install.py "$RECIPE" "$RESULT"
else
    exec "$(eg_proot_distro)" login "$DEBIAN_DISTRO" "${EG_LOGIN_ARGS[@]}" -- \
        python3 /mnt/egbox/bin/container-install.py "$RECIPE"
fi
