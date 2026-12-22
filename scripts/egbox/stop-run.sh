#!/usr/bin/env bash
# stop-run.sh — 停止指定应用的后台无头运行（在 Android 宿主 bash 中运行，不在 proot 内运行）。
# 用法: bash stop-run.sh <token|-> <appId> <cleanDaemon:0|1> <javaPid>
# 安全边界：
#   - 仅处理属主为当前有效 UID 的 /proc/<pid>（bash -O 判定），内核同时拒绝跨 UID 发信号；
#   - 绝不杀 EGBox 主进程 / MCP 桥、登录会话进程（login-app.sh / container-login.py / doubao login）
#     以及包管理进程（apt/dpkg）；
#   - cleanDaemon=1 时额外清理未带 token 的旧无头守护（如旧版本拉起的 dcli/豆包后台与 sleep 86400 保活）。
set -u
export LC_ALL=C

TOKEN="${1:--}"
APP_ID="${2:-}"
CLEAN_DAEMON="${3:-0}"
JAVA_PID="${4:-0}"
SELF_PID="$$"
PARENT_PID="$PPID"

read_cmd() {
    tr '\0' ' ' < "/proc/$1/cmdline" 2>/dev/null || true
}

env_has_token() {
    [ "$TOKEN" != "-" ] || return 1
    [ -r "/proc/$1/environ" ] || return 1
    tr '\0' '\n' < "/proc/$1/environ" 2>/dev/null | grep -qxF "EGBOX_RUN_TOKEN=$TOKEN"
}

is_protected() {
    local pid="$1" cmd="$2"
    case "$pid" in "$SELF_PID"|"$PARENT_PID"|"$JAVA_PID") return 0 ;; esac
    case "$cmd" in
        eg.box.app|eg.box.app:*) return 0 ;;
        *stop-run.sh*|*cleanup-login.sh*) return 0 ;;
        *login-app.sh*|*container-login.py*|*"doubao login"*) return 0 ;;
        *apt-get*|*dpkg*) return 0 ;;
    esac
    return 1
}

should_kill() {
    local pid="$1" cmd="$2"
    is_protected "$pid" "$cmd" && return 1
    if [ "$TOKEN" != "-" ]; then
        case "$cmd" in *"$TOKEN"*) return 0 ;; esac
        env_has_token "$pid" && return 0
    fi
    if [ "$CLEAN_DAEMON" = "1" ]; then
        if [ "$APP_ID" = "doubao-cli" ]; then
            case "$cmd" in
                *dcli*|*/doubao*|*"/doubao "*|*"doubao --service"*|*sleep\ 86400*) return 0 ;;
            esac
        elif [ -n "$APP_ID" ]; then
            case "$cmd" in *"/opt/egbox/apps/$APP_ID"*) return 0 ;; esac
        fi
    fi
    return 1
}

# 收集命中 PID 以及它们的 proot 父进程（便于一并收掉外层 proot 壳）
collect_pids() {
    local p pid cmd ppid line
    local pids=" "
    for p in /proc/[0-9]*; do
        [ -O "$p" ] || continue
        pid="${p#/proc/}"
        case "$pid" in ''|*[!0-9]*) continue ;; esac
        [ "$pid" != "$SELF_PID" ] || continue
        cmd="$(read_cmd "$pid")"
        [ -n "$cmd" ] || continue
        if should_kill "$pid" "$cmd"; then
            case "$pids" in *" $pid "*) ;; *) printf '%s\n' "$pid" ;; esac
            ppid=""
            while IFS= read -r line; do
                case "$line" in
                    PPid:*) ppid="${line#PPid:}"; ppid="${ppid//[[:space:]]/}"; break ;;
                esac
            done < "$p/status" 2>/dev/null || true
            case "$ppid" in ''|0|*[!0-9]*) ;; *)
                case "$ppid" in "$SELF_PID"|"$PARENT_PID"|"$JAVA_PID") ;; *)
                    pcmd="$(read_cmd "$ppid")"
                    case "$pcmd" in
                        *bin/proot*|*"proot "*)
                            if ! is_protected "$ppid" "$pcmd"; then
                                printf '%s\n' "$ppid"
                            fi
                            ;;
                    esac
                    ;;
                esac
            ;;
            esac
        fi
    done
}

sweep() {
    local sig="$1"
    local list
    list="$(collect_pids | sort -un)"
    [ -n "$list" ] || return 0
    for pid in $list; do
        case "$sig" in
            TERM) kill -TERM "$pid" 2>/dev/null || true ;;
            KILL) kill -9 "$pid" 2>/dev/null || true ;;
        esac
    done
}

sweep TERM
sleep 1
sweep KILL
sleep 1
# 第二轮清扫：防止守护退出间隙里重生子进程
sweep TERM
sleep 1
sweep KILL

left="$(collect_pids | sort -un | tr '\n' ' ')"
left="$(echo "$left" | sed 's/[[:space:]]//g')"
if [ -z "$left" ]; then
    echo "STOP_RUN_CLEAN"
    exit 0
else
    echo "STOP_RUN_LEFT=$left"
    exit 2
fi
