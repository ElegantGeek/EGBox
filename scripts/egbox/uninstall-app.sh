#!/usr/bin/env bash
# uninstall-app.sh — 卸载已装应用：删除容器内安装目录与 /usr/local/bin 包装，
# 结果 JSON 写到 /mnt/egbox/tmp/result-<id>.json。
# 用法：uninstall-app.sh <id>
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=common.sh
source "$SCRIPT_DIR/common.sh"

ID="${1:-}"
[ -z "$ID" ] && { echo "[egbox] 缺少应用 id" >&2; exit 2; }

# shellcheck disable=SC2086
exec "$(eg_proot_distro)" login "$DEBIAN_DISTRO" $(eg_login_args) -- \
    python3 /mnt/egbox/bin/container-install.py "/mnt/egbox/tmp/recipe.json" "uninstall" "$ID"
