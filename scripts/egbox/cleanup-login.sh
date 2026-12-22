#!/usr/bin/env bash
# cleanup-login.sh — 清理遗留的「登录会话」进程，防止两个登录进程同时抢占容器后台服务。
# 只杀属主为 u0_*（普通应用用户，内核同时限制只能杀本 App UID）且命令行包含
#   login-app.sh / container-login.py / "doubao login"
# 的进程；绝不匹配无头运行的 `dcli --service-start` 或 `sleep 86400`，绝不触碰其他用户进程。
set -u

kill_login_procs() {
    local sig="$1"
    ps -A -o PID,USER,ARGS 2>/dev/null | while read -r pid user args; do
        case "$user" in u0_*) ;; *) continue ;; esac
        case "${pid:-}" in ''|*[!0-9]*) continue ;; esac
        case "$args" in *cleanup-login.sh*) continue ;; esac
        case "$args" in
            *login-app.sh*|*container-login.py*|*"doubao login"*)
                if [ "$sig" = "KILL" ]; then
                    kill -9 "$pid" 2>/dev/null || true
                else
                    kill -TERM "$pid" 2>/dev/null || true
                fi
                ;;
        esac
    done
}

kill_login_procs TERM
sleep 2
kill_login_procs KILL
exit 0
