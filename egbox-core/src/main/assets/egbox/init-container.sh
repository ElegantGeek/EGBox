#!/usr/bin/env bash
# init-container.sh — 幂等一键初始化：安装随包 proot 运行环境 → 解包 Debian trixie rootfs →
# 容器内装通用运行时（qemu-user-static / Node LTS 24 arm64 / Python3 / git / curl / 解压工具）。
# 宿主侧执行（Termux uid）；进度走 `##EGBOX## {...}` 结构化行，Kotlin 解析落盘。
#
# v1.0.1 起不再调用 Termux `pkg install proot-distro`：改包名 eg.box.app 后，Termux 官方 .deb
# 内硬编码 ./data/data/com.termux/...，dpkg 解包会去 stat /data/data/com.termux（别的 uid）→
# Permission denied。这里全部走 scripts/egbox/proot-distro shim（自带已改前缀的 proot + 官方 rootfs）。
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

PD="$(eg_proot_distro)"
LOG="$_egbox_log_file"

egstep "init" "start" "开始初始化 EGBox 容器"

# 1) 基础工具：bash + 随包 proot 运行环境 ------------------------------------
if ! command -v bash >/dev/null 2>&1; then
    egstep "init" "error" "宿主环境缺少 bash"
    exit "$RC_PKG_FAIL"
fi
if [ ! -x "$PD" ]; then
    egstep "init" "error" "缺少内置 proot-distro 执行器（$PD），请确认 APK 资源完整 / 重新安装"
    exit "$RC_PROOT_INSTALL_FAIL"
fi

egstep "init" "progress" "准备 proot 运行环境（内置 proot 二进制）"
PREP_OUT="$EGBOX_TMP_DIR/proot-prepare.log"
if ! "$PD" prepare >"$PREP_OUT" 2>&1; then
    eglog "proot 运行环境准备失败，完整输出已追加到 $LOG："
    DETAIL="$(eg_persist_failure "proot prepare" "$PREP_OUT")"
    egstep "init" "error" "proot 运行环境准备失败：$DETAIL"
    exit "$RC_PROOT_INSTALL_FAIL"
fi
egstep "init" "progress" "proot 运行环境就绪"

# 2) Debian rootfs（已装则跳过）---------------------------------------------
if eg_rootfs_dir >/dev/null 2>&1; then
    egstep "init" "progress" "Debian rootfs 已存在，跳过下载"
else
    egstep "init" "progress" "下载并解包 Debian trixie rootfs（内置 proot-distro）"
    DISTRO_OUT="$EGBOX_TMP_DIR/distro-install.log"
    if ! "$PD" install "$DEBIAN_DISTRO" >"$DISTRO_OUT" 2>&1; then
        tail -n 20 "$DISTRO_OUT" 2>/dev/null | while IFS= read -r l; do eglog "$l"; done
        DETAIL="$(eg_persist_failure "rootfs install" "$DISTRO_OUT")"
        egstep "init" "error" "Debian rootfs 安装失败：$DETAIL"
        exit "$RC_DISTRO_INSTALL_FAIL"
    fi
    if ! eg_rootfs_dir >/dev/null 2>&1; then
        egstep "init" "error" "Debian rootfs 安装结束但未找到 rootfs 目录（$(eg_rootfs_dir 2>/dev/null || echo "$PREFIX/var/lib/proot-distro/installed-rootfs/$DEBIAN_DISTRO")）"
        exit "$RC_DISTRO_INSTALL_FAIL"
    fi
    egstep "init" "progress" "Debian rootfs 安装完成"
fi

# 3) 容器内运行时引导 ---------------------------------------------------------
egstep "init" "progress" "容器内安装通用运行时（qemu / Node 24 / Python3 / git / curl …）"
eg_init_login_args
BOOTSTRAP="$EGBOX_MNT/bin/container-bootstrap.sh"
BOOT_OUT="$EGBOX_TMP_DIR/container-bootstrap.log"
"$PD" login "$DEBIAN_DISTRO" "${EG_LOGIN_ARGS[@]}" -- bash "$BOOTSTRAP" >"$BOOT_OUT" 2>&1
BOOT_RC=$?
tail -n 30 "$BOOT_OUT" 2>/dev/null | while IFS= read -r l; do printf '[egbox] %s\n' "$l"; done
if [ "$BOOT_RC" -ne 0 ]; then
    DETAIL="$(eg_persist_failure "container-bootstrap" "$BOOT_OUT")"
    egstep "init" "error" "容器内运行时引导失败（rc=$BOOT_RC）：$DETAIL"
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
CHECK_OUT="$EGBOX_TMP_DIR/container-check.log"
"$PD" login "$DEBIAN_DISTRO" "${EG_LOGIN_ARGS[@]}" -- bash -c "$CHECK" >"$CHECK_OUT" 2>&1
CHECK_RC=$?
if [ "$CHECK_RC" -ne 0 ]; then
    tail -n 10 "$CHECK_OUT" 2>/dev/null | while IFS= read -r l; do eglog "$l"; done
    DETAIL="$(eg_persist_failure "runtime check" "$CHECK_OUT")"
    egstep "init" "error" "运行时校验未通过（rc=$CHECK_RC）：$DETAIL"
    exit "$RC_BOOTSTRAP_FAIL"
fi
tail -n 10 "$CHECK_OUT" 2>/dev/null | while IFS= read -r l; do eglog "$l"; done

egstep "init" "ready" "容器初始化完成，通用运行时就绪"
exit "$RC_OK"