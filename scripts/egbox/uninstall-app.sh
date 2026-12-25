#!/usr/bin/env bash
# uninstall-app.sh — 卸载已装应用：删除容器内安装目录与 /usr/local/bin 包装。
# 最终契约：uninstall-app.sh <id> [result.json] [recipe.json]
#   $1 ID        ：必填，应用 id（缺省报错 exit 2）。
#   $2 result    ：可选，容器内结果 JSON 路径，默认 /mnt/egbox/tmp/result-${ID}-uninstall.json。
#   $3 recipe    ：可选，容器内 recipe 路径；默认若 /mnt/egbox/tmp/recipe-${ID}.json 存在则用它，
#                 否则回退 /mnt/egbox/tmp/recipe.json。
# 固定调用：python3 /mnt/egbox/bin/container-install.py "$RECIPE" "$RESULT" "uninstall" "$ID"
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=common.sh
source "$SCRIPT_DIR/common.sh"

ID="${1:-}"
[ -z "$ID" ] && { echo "[egbox] 缺少应用 id" >&2; exit 2; }

RESULT="${2:-/mnt/egbox/tmp/result-${ID}-uninstall.json}"
RECIPE="${3:-}"
if [ -z "$RECIPE" ]; then
    # 宿主侧 $EGBOX_DIR 挂载到容器 /mnt/egbox；两侧路径都探测，兼容宿主调用与容器内测试
    if [ -f "$EGBOX_DIR/tmp/recipe-${ID}.json" ] || [ -f "/mnt/egbox/tmp/recipe-${ID}.json" ]; then
        RECIPE="/mnt/egbox/tmp/recipe-${ID}.json"
    else
        RECIPE="/mnt/egbox/tmp/recipe.json"
    fi
fi

eg_init_login_args
exec "$(eg_proot_distro)" login "$DEBIAN_DISTRO" "${EG_LOGIN_ARGS[@]}" -- \
    python3 /mnt/egbox/bin/container-install.py "$RECIPE" "$RESULT" "uninstall" "$ID"
