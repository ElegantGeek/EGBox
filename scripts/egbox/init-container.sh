#!/usr/bin/env bash
# init-container.sh — 幂等一键初始化：Termux 侧装 proot-distro → 装 Debian rootfs →
# 容器内装通用运行时（qemu-user-static / Node LTS 24 arm64 / Python3 / git / curl / 解压工具）。
# 宿主侧执行（Termux uid）；进度走 `##EGBOX## {...}` 结构化行，Kotlin 解析落盘。
set -u
# 注意：不用 `set -e`，每步自行判错并给出明确退出码。

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=common.sh
source "$SCRIPT_DIR/common.sh"

RC_OK=0
RC_PKG_FAIL=10
RC_PROOT_INSTALL_FAIL=11
RC_DISTRO_INSTALL_FAIL=12
RC_BOOTSTRAP_FAIL=13

egstep "init" "start" "开始初始化 EGBox 容器"

# 1) 基础工具：bash / proot-distro ------------------------------------------
if ! command -v bash >/dev/null 2>&1; then
    egstep "init" "error" "宿主环境缺少 bash"
    exit "$RC_PKG_FAIL"
fi

if ! eg_has_proot; then
    egstep "init" "progress" "更新 Termux 源并安装 proot-distro"
    if ! pkg update -y >/dev/null 2>"$EGBOX_TMP_DIR/pkg-update.err"; then
        egstep "init" "error" "pkg update 失败（源不可用？）：$(tail -n 3 "$EGBOX_TMP_DIR/pkg-update.err" 2>/dev/null | tr '\n' ' ')"
        exit "$RC_PKG_FAIL"
    fi
    if ! pkg install -y proot-distro >/dev/null 2>"$EGBOX_TMP_DIR/pkg-install.err"; then
        egstep "init" "error" "proot-distro 安装失败：$(tail -n 3 "$EGBOX_TMP_DIR/pkg-install.err" 2>/dev/null | tr '\n' ' ')"
        exit "$RC_PROOT_INSTALL_FAIL"
    fi
    egstep "init" "progress" "proot-distro 安装完成"
else
    egstep "init" "progress" "proot-distro 已存在，跳过安装"
fi

# 2) Debian rootfs（已装则跳过）---------------------------------------------
if eg_rootfs_dir >/dev/null 2>&1; then
    egstep "init" "progress" "Debian rootfs 已存在，跳过下载"
else
    egstep "init" "progress" "下载 Debian rootfs（proot-distro install debian）"
    if ! proot-distro install "$DEBIAN_DISTRO" >"$EGBOX_TMP_DIR/distro-install.log" 2>&1; then
        egstep "init" "error" "Debian rootfs 安装失败：$(tail -n 5 "$EGBOX_TMP_DIR/distro-install.log" 2>/dev/null | tr '\n' ' ')"
        exit "$RC_DISTRO_INSTALL_FAIL"
    fi
    if ! eg_rootfs_dir >/dev/null 2>&1; then
        egstep "init" "error" "Debian rootfs 安装结束但未找到 rootfs 目录"
        exit "$RC_DISTRO_INSTALL_FAIL"
    fi
    egstep "init" "progress" "Debian rootfs 安装完成"
fi

# 3) 容器内运行时引导 ---------------------------------------------------------
egstep "init" "progress" "容器内安装通用运行时（qemu / Node 24 / Python3 / git / curl …）"
BOOTSTRAP="$EGBOX_MNT/bin/container-bootstrap.sh"
if ! proot-distro login "$DEBIAN_DISTRO" $(eg_login_args) -- bash "$BOOTSTRAP"; then
    egstep "init" "error" "容器内运行时引导失败（见 container-bootstrap 输出）"
    exit "$RC_BOOTSTRAP_FAIL"
fi

# 4) 就绪校验（容器内命令探测）----------------------------------------------
egstep "init" "progress" "校验运行时版本"
CHECK='
set -u
fail=0
for c in qemu-x86_64-static node npm python3 pipx git curl; do
    if ! command -v "$c" >/dev/null 2>&1; then echo "MISSING:$c"; fail=1; fi
done
[ "$fail" -eq 0 ] || exit 1
node -v; npm -v; python3 -V; pipx --version; git --version; curl --version | head -1
qemu-x86_64-static --version | head -1
'
if ! proot-distro login "$DEBIAN_DISTRO" $(eg_login_args) -- bash -c "$CHECK"; then
    egstep "init" "error" "运行时校验未通过（缺少关键命令）"
    exit "$RC_BOOTSTRAP_FAIL"
fi

egstep "init" "ready" "容器初始化完成，通用运行时就绪"
exit "$RC_OK"
