#!/usr/bin/env bash
# common.sh — EGBox 宿主侧（Termux/proot 启动前）公共环境与日志辅助
# 被 init-container.sh / container-status.sh / enter-container.sh / install-app.sh /
# update-app.sh / uninstall-app.sh / login-app.sh 等 source。
# 约定：
#   - 结构化进度行前缀 `##EGBOX## `，Kotlin 侧解析后写 state.json；
#   - 普通进度行 `[egbox] ...`，同时追加到 $EGBOX_DIR/logs/container.log；
#   - 宿主侧状态由 Kotlin 落盘，脚本自身不写 JSON（避免 Termux 无 python3/awk 依赖问题）。
set -u

# ---------- 路径与环境变量 ----------
: "${PREFIX:?PREFIX 未设置（须由 Kotlin ShellRunner 注入）}"
: "${HOME:?HOME 未设置（须由 Kotlin ShellRunner 注入）}"

export EGBOX_DIR="${EGBOX_DIR:-$HOME/.egbox}"
export EGBOX_BIN_DIR="$EGBOX_DIR/bin"
export EGBOX_LOG_DIR="$EGBOX_DIR/logs"
export EGBOX_TMP_DIR="$EGBOX_DIR/tmp"
export EGBOX_APPS_DIR="$EGBOX_DIR/apps"

export PATH="$PREFIX/bin:$HOME/.egbox/bin:/system/bin:/system/xbin${PATH:+:$PATH}"
export LD_LIBRARY_PATH="${LD_LIBRARY_PATH:-$PREFIX/lib}"
export TERM="${TERM:-xterm-256color}"
export LANG="${LANG:-en_US.UTF-8}"

mkdir -p "$EGBOX_BIN_DIR" "$EGBOX_LOG_DIR" "$EGBOX_TMP_DIR" "$EGBOX_APPS_DIR" 2>/dev/null || true

# 容器内挂载点：$EGBOX_DIR -> /mnt/egbox，$HOME -> /root
EGBOX_MNT="/mnt/egbox"
DEBIAN_DISTRO="debian"

# ---------- 日志 ----------
_egbox_log_file="$EGBOX_LOG_DIR/container.log"

# eglog "消息文本" —— 打印 [egbox] 进度行并追加日志
eglog() {
    printf '[egbox] %s\n' "$*"
    printf '[egbox] %s\n' "$*" >> "$_egbox_log_file" 2>/dev/null || true
}

# egstep <step> <state> [detail]
# 输出结构化进度行：##EGBOX## {"step":"...","state":"...","detail":"..."}
egstep() {
    local step="${1:-}" state="${2:-}" detail="${3:-}"
    local line
    line="$(printf '##EGBOX## {"step":"%s","state":"%s","detail":"%s"}' \
        "$(json_escape "$step")" "$(json_escape "$state")" "$(json_escape "$detail")")"
    printf '%s\n' "$line"
    printf '%s\n' "$line" >> "$_egbox_log_file" 2>/dev/null || true
}

# 极简 JSON 字符串转义（仅转义反斜杠/引号/控制字符；输入为单参数字符串）
json_escape() {
    local s="$1"
    s="${s//\\/\\\\}"
    s="${s//\"/\\\"}"
    s="${s//$'\n'/\\n}"
    s="${s//$'\r'/\\r}"
    s="${s//$'\t'/\\t}"
    printf '%s' "$s"
}

# ---------- proot-distro 探测 ----------
# 已安装的 Debian rootfs 路径（新旧 proot-distro 布局都兜底）
eg_rootfs_dir() {
    local p
    for p in \
        "$PREFIX/var/lib/proot-distro/containers/$DEBIAN_DISTRO/rootfs" \
        "$PREFIX/var/lib/proot-distro/installed-rootfs/$DEBIAN_DISTRO"; do
        if [ -d "$p" ]; then printf '%s' "$p"; return 0; fi
    done
    return 1
}

# EGBox 自带的 proot-distro shim（不依赖 Termux pkg/apt：见 scripts/egbox/proot-distro 头注释）
eg_proot_distro() {
    if [ -x "$EGBOX_BIN_DIR/proot-distro" ]; then
        printf '%s' "$EGBOX_BIN_DIR/proot-distro"
    else
        command -v proot-distro 2>/dev/null || printf '%s' "proot-distro"
    fi
}

eg_has_proot() {
    [ -x "$EGBOX_BIN_DIR/proot-distro" ] && return 0
    command -v proot-distro >/dev/null 2>&1
}

# 把一段失败日志完整追加进 container.log（不做截断），返回应展示给 UI 的简短摘要
eg_persist_failure() {
    local tag="${1:-failure}" file="${2:-}" summary=""
    if [ -n "$file" ] && [ -f "$file" ]; then
        {
            printf -- '----- [%s] %s (完整输出 %s 字节) -----\n' "$tag" "$(date '+%Y-%m-%d %H:%M:%S %z' 2>/dev/null || true)" "$(stat -c %s "$file" 2>/dev/null || echo '?')"
            cat "$file" 2>/dev/null
            printf -- '\n----- [/ %s] -----\n' "$tag"
        } >> "$_egbox_log_file" 2>/dev/null || true
        summary="$(grep -v '^[[:space:]]*$' "$file" 2>/dev/null | tail -n 4 | tr '\n' ' ' | cut -c 1-480)"
    fi
    printf '%s' "${summary:-$tag}"
}

# proot login 公共挂载参数（旧版兼容输出：空格分隔串，仅保留给潜在外部调用；
# 内部脚本一律走 EG_LOGIN_ARGS 数组，避免路径含空格时被词拆分）
eg_login_args() {
    printf -- '--bind %s:%s --bind %s:/root' "$EGBOX_DIR" "$EGBOX_MNT" "$HOME"
}

# 数组版挂载参数：`--bind` 与其绑定项为两个独立 argv 元素（proot-distro 按 argv 解析），
# 绑定项整体作为一个参数，路径中的空格/特殊字符不会被拆开。
EG_LOGIN_ARGS=()
eg_init_login_args() {
    EG_LOGIN_ARGS=(--bind "${EGBOX_DIR}:${EGBOX_MNT}" --bind "${HOME}:/root")
}

# 在容器内执行一段命令（宿主侧包装器调用）
# 用法：eg_proot_exec "bash -c '...'"
eg_proot_exec() {
    local cmd="$1"
    eg_init_login_args
    exec "$(eg_proot_distro)" login "$DEBIAN_DISTRO" "${EG_LOGIN_ARGS[@]}" -- bash -c "$cmd"
}

# 取日志尾部（字符数截断），供 Kotlin 写入 state.json 的 logTail
eg_log_tail() {
    local n="${1:-4000}"
    if [ -f "$_egbox_log_file" ]; then
        tail -c "$n" "$_egbox_log_file" 2>/dev/null || true
    fi
}
