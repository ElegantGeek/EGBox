#!/usr/bin/env bash
# enter-container.sh — 进入 Debian 容器（交互终端用）。
# 附加参数原样透传给 proot-distro login。
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=common.sh
source "$SCRIPT_DIR/common.sh"

if ! eg_rootfs_dir >/dev/null 2>&1; then
    echo "[egbox] Debian rootfs 未安装，请先初始化容器" >&2
    exit 2
fi

# shellcheck disable=SC2086
exec "$(eg_proot_distro)" login "$DEBIAN_DISTRO" $(eg_login_args) -- "$@"
