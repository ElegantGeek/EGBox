#!/usr/bin/env bash
# install-app.sh — 通用安装引擎宿主包装器。
# 脚本自身入参顺序（与容器内 Python 位置不同，注意转换）：
#   $1 result.json：可选，容器内结果 JSON 路径；非空时才作为结果文件传给 container-install.py。
#   $2 recipe.json：可选，容器内 recipe 路径，默认 /mnt/egbox/tmp/recipe.json。
# 传给容器内 container-install.py 时位置为 `<recipe> [result]`：
#   - $1 非空：container-install.py "$RECIPE" "$RESULT"（recipe 在前、result 在后）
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
