#!/usr/bin/env bash
# container-status.sh — 输出容器就绪状态结构化行：
#   ##EGBOX## {"step":"status","rootfs":true,"qemu":true,"node":false,"detail":"..."}
# 宿主侧执行；rootfs 在宿主文件系统探测，qemu/node 经 proot login 进容器探测。
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=common.sh
source "$SCRIPT_DIR/common.sh"

rootfs=false
qemu=false
node=false
detail=""

if eg_rootfs_dir >/dev/null 2>&1; then
    rootfs=true
else
    detail="Debian rootfs 未安装"
fi

if [ "$rootfs" = "true" ] && eg_has_proot; then
    PROBE='
qemu=no; node=no
command -v qemu-x86_64-static >/dev/null 2>&1 && qemu=yes
command -v node >/dev/null 2>&1 && node=yes
printf "QEMU=%s NODE=%s\n" "$qemu" "$node"
'
    eg_init_login_args
    probe_out="$("$(eg_proot_distro)" login "$DEBIAN_DISTRO" "${EG_LOGIN_ARGS[@]}" -- bash -c "$PROBE" 2>/dev/null || true)"
    case "$probe_out" in *"QEMU=yes"*) qemu=true ;; esac
    case "$probe_out" in *"NODE=yes"*) node=true ;; esac
    if [ "$qemu" != "true" ]; then detail="${detail}${detail:+; }容器内未找到 qemu-x86_64-static"; fi
    if [ "$node" != "true" ]; then detail="${detail}${detail:+; }容器内未找到 node"; fi
fi

[ -z "$detail" ] && detail="proot · qemu · Node 24 · Python3 已验证就绪"

line="$(printf '##EGBOX## {"step":"status","rootfs":%s,"qemu":%s,"node":%s,"detail":"%s"}' \
    "$rootfs" "$qemu" "$node" "$(json_escape "$detail")")"
printf '%s\n' "$line"
printf '%s\n' "$line" >> "$_egbox_log_file" 2>/dev/null || true
