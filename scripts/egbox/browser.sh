#!/usr/bin/env bash
# browser.sh — EGBox 容器内 Chromium 浏览器管理（同一 profile 无头 / 有头登录）。
# 宿主侧（Termux uid）入口；install / uninstall / status / stop 经 proot-distro 进容器执行，
# start-headless / start-headed 以常驻进程方式 exec 进入容器，进程存活期 = 浏览器存活期。
#
# 子命令：
#   browser.sh install          容器内安装 Chromium + 中文字体 + Xvfb + x11vnc + noVNC + websockify
#   browser.sh uninstall        停止浏览器并 purge 上述包，清理 profile 与日志
#   browser.sh status           输出最后一行 ##EGBOX## {"installed":..,"version":..,"running":..,"cdpReady":..}
#   browser.sh stop             停止容器内 chromium / Xvfb / x11vnc / websockify
#   browser.sh start-headless   常驻：headless=new，CDP 监听 127.0.0.1:19222
#   browser.sh start-headed     常驻：Xvfb + x11vnc + noVNC + Chromium，WebView 经 6080 访问登录画面
#   browser.sh __in <sub>       内部入口（宿主脚本经 proot login 自调，不要直接使用）
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# ---------------------------------------------------------------------------
# 容器内常量（__in 段使用，不依赖宿主 common.sh）
# ---------------------------------------------------------------------------
CG_PROFILE_DIR="${CG_PROFILE_DIR:-/root/.egbox-chromium/profile}"
CG_LOG_DIR="${CG_LOG_DIR:-/root/.egbox-chromium}"
CDP_PORT="${CDP_PORT:-19222}"
DISPLAY_NUM="${DISPLAY_NUM:-:99}"
VNC_PORT="${VNC_PORT:-5900}"
NOVNC_PORT="${NOVNC_PORT:-6080}"
WINDOW="1280,800"
CG_PKGS="chromium fonts-noto-cjk xvfb x11vnc novnc websockify"

cg_log() { printf '[browser] %s\n' "$*"; }
XSOCKET="/tmp/.X11-unix/X${DISPLAY_NUM#:}"

# 端口连通性探测（bash /dev/tcp，无 nc/ss 依赖）。
cg_port_open() {
    local port="$1"
    if (exec 3<>"/dev/tcp/127.0.0.1/${port}") 2>/dev/null; then
        exec 3>&- 3<&-
        return 0
    fi
    return 1
}

# 等待容器内某端口出现（最多 secs 秒），返回是否成功。
cg_wait_port() {
    local port="$1" secs="$2" i=0
    while [ "$i" -lt "$secs" ]; do
        cg_port_open "$port" && return 0
        sleep 1
        i=$((i + 1))
    done
    return 1
}

# 等待 X11 socket 出现（Xvfb 就绪判定）。
cg_wait_xsocket() {
    local secs="$1" i=0
    while [ "$i" -lt "$secs" ]; do
        [ -S "$XSOCKET" ] && return 0
        sleep 1
        i=$((i + 1))
    done
    return 1
}

# 清理容器内浏览器相关进程（按 profile 路径 / 显示号 / 命令特征精确匹配，不误杀其它 chromium）。
cg_stop_internal() {
    cg_log "停止浏览器相关进程"
    pkill -TERM -f "$CG_PROFILE_DIR" 2>/dev/null || true
    pkill -TERM -f "Xvfb $DISPLAY_NUM" 2>/dev/null || true
    pkill -TERM -f "x11vnc -display" 2>/dev/null || true
    pkill -TERM -f "websockify --web=/usr/share/novnc" 2>/dev/null || true

    local i=0
    while [ "$i" -lt 16 ]; do
        if ! pgrep -f "$CG_PROFILE_DIR" >/dev/null 2>&1; then break; fi
        sleep 0.5
        i=$((i + 1))
    done
    pgrep -f "$CG_PROFILE_DIR" >/dev/null 2>&1 && pkill -KILL -f "$CG_PROFILE_DIR" 2>/dev/null || true

    rm -f \
        "$CG_LOG_DIR/chromium.pid" "$CG_LOG_DIR/xvfb.pid" \
        "$CG_LOG_DIR/x11vnc.pid" "$CG_LOG_DIR/websockify.pid" 2>/dev/null || true
}

# 容器内 apt 源回退（与 container-bootstrap.sh 同策略：默认源 → 清华 → 阿里云 → 恢复原始源）。
cg_apt_update() {
    local APT_OPTS="-o Acquire::Retries=2 -o Acquire::http::Timeout=20 -o Acquire::https::Timeout=20"
    local orig_sources="/tmp/.egbox-browser-orig-sources.list"
    [ -f /etc/apt/sources.list ] && cp -f /etc/apt/sources.list "$orig_sources" 2>/dev/null || true

    if apt-get update -y $APT_OPTS; then return 0; fi

    local deb sec
    for pair in \
        "https://mirrors.tuna.tsinghua.edu.cn/debian/|https://mirrors.tuna.tsinghua.edu.cn/debian-security/" \
        "https://mirrors.aliyun.com/debian/|https://mirrors.aliyun.com/debian-security/" \
        "orig|"; do
        deb="${pair%%|*}"; sec="${pair##*|}"
        if [ "$deb" = "orig" ]; then
            [ -f "$orig_sources" ] && cp -f "$orig_sources" /etc/apt/sources.list
            cg_log "回退官方 Debian 源"
        else
            cat > /etc/apt/sources.list <<SRC
deb $deb trixie main contrib non-free non-free-firmware
deb $deb trixie-updates main contrib non-free non-free-firmware
deb $sec trixie-security main contrib non-free non-free-firmware
SRC
            cg_log "回退镜像源：$deb"
        fi
        if apt-get update -y $APT_OPTS; then return 0; fi
    done
    return 1
}

cg_install() {
    export HOME=/root
    mkdir -p "$CG_PROFILE_DIR" "$CG_LOG_DIR"
    local APT_OPTS="-o Acquire::Retries=2 -o Acquire::http::Timeout=20 -o Acquire::https::Timeout=20"

    cg_log "apt-get update"
    if ! cg_apt_update; then
        cg_log "apt-get update 失败（所有 Debian 源均不可用）" >&2
        return 10
    fi

    DEBIAN_FRONTEND=noninteractive dpkg --configure -a >/dev/null 2>&1 || true

    cg_log "安装浏览器组件：$CG_PKGS"
    if ! DEBIAN_FRONTEND=noninteractive apt-get install -y $APT_OPTS $CG_PKGS; then
        cg_log "首次安装失败，修复 dpkg 状态后重试一次"
        DEBIAN_FRONTEND=noninteractive dpkg --configure -a >/dev/null 2>&1 || true
        DEBIAN_FRONTEND=noninteractive apt-get -f install -y $APT_OPTS || true
        if ! DEBIAN_FRONTEND=noninteractive apt-get install -y $APT_OPTS $CG_PKGS; then
            cg_log "浏览器组件安装失败" >&2
            return 11
        fi
    fi

    local version=""
    version="$(chromium --version 2>/dev/null | head -1 || true)"
    if [ -z "$version" ]; then
        cg_log "chromium 安装后仍不可用" >&2
        return 12
    fi

    cat > "$CG_LOG_DIR/installed.json" <<JSON
{"version":"$version","installedAt":"$(date -Is 2>/dev/null || date)","packages":"$CG_PKGS"}
JSON
    cg_log "Chromium 安装完成：$version"
    return 0
}

cg_uninstall() {
    export HOME=/root
    cg_stop_internal
    local APT_OPTS="-o Acquire::Retries=2"
    DEBIAN_FRONTEND=noninteractive apt-get purge -y --auto-remove $APT_OPTS \
        chromium xvfb x11vnc novnc websockify fonts-noto-cjk || true
    rm -rf "$CG_LOG_DIR"
    cg_log "Chromium 浏览器已卸载"
    return 0
}

cg_status() {
    local installed=false version="" running="none" cdpReady=false
    if command -v chromium >/dev/null 2>&1; then
        installed=true
        version="$(chromium --version 2>/dev/null | head -1 || true)"
    fi

    if pgrep -f "$CG_PROFILE_DIR" >/dev/null 2>&1; then
        if pgrep -f "Xvfb $DISPLAY_NUM" >/dev/null 2>&1; then
            running="headed"
        else
            running="headless"
        fi
    fi

    cg_port_open "$CDP_PORT" && cdpReady=true

    version="${version//\\/\\\\}"; version="${version//\"/\\\"}"
    printf '##EGBOX## {"installed":%s,"version":"%s","running":"%s","cdpReady":%s}\n' \
        "$installed" "$version" "$running" "$cdpReady"
}

cg_start_headless() {
    export HOME=/root
    cg_stop_internal
    mkdir -p "$CG_PROFILE_DIR" "$CG_LOG_DIR"
    rm -f "$CG_PROFILE_DIR/SingletonLock" "$CG_PROFILE_DIR/SingletonSocket" "$CG_PROFILE_DIR/SingletonCookie"

    # exec 常驻：外层 proot / Kotlin 进程存活期即浏览器存活期；输出追加到容器内日志。
    exec chromium \
        --headless=new \
        --no-sandbox \
        --disable-dev-shm-usage \
        --disable-gpu \
        --disable-software-rasterizer \
        --no-first-run \
        --no-default-browser-check \
        --user-data-dir="$CG_PROFILE_DIR" \
        --remote-debugging-address=127.0.0.1 \
        --remote-debugging-port="$CDP_PORT" \
        --window-size="$WINDOW" \
        about:blank \
        >>"$CG_LOG_DIR/chromium.log" 2>&1
}

cg_start_headed() {
    export HOME=/root
    cg_stop_internal
    mkdir -p "$CG_PROFILE_DIR" "$CG_LOG_DIR"
    rm -f "$CG_PROFILE_DIR/SingletonLock" "$CG_PROFILE_DIR/SingletonSocket" "$CG_PROFILE_DIR/SingletonCookie"
    export DISPLAY="$DISPLAY_NUM"

    # 1) Xvfb 虚拟显示
    Xvfb "$DISPLAY_NUM" -screen 0 1280x800x24 -nolisten tcp \
        >>"$CG_LOG_DIR/xvfb.log" 2>&1 &
    local xvfb_pid=$!
    echo "$xvfb_pid" > "$CG_LOG_DIR/xvfb.pid"
    if ! cg_wait_xsocket 10; then
        cg_log "Xvfb 启动超时（/tmp/.X11-unix/X99 未出现）" >&2
        kill "$xvfb_pid" 2>/dev/null || true
        return 13
    fi

    # 2) x11vnc 绑定回环
    x11vnc -display "$DISPLAY_NUM" -localhost -rfbport "$VNC_PORT" \
        -forever -shared -nopw -quiet \
        >>"$CG_LOG_DIR/x11vnc.log" 2>&1 &
    local vnc_pid=$!
    echo "$vnc_pid" > "$CG_LOG_DIR/x11vnc.pid"
    if ! cg_wait_port "$VNC_PORT" 10; then
        cg_log "x11vnc 启动超时（端口 $VNC_PORT 未监听）" >&2
        kill "$vnc_pid" "$xvfb_pid" 2>/dev/null || true
        return 14
    fi

    # 3) noVNC（websockify）；websockify 命令缺失时回退 python3 -m websockify
    if command -v websockify >/dev/null 2>&1; then
        websockify --web=/usr/share/novnc "127.0.0.1:${NOVNC_PORT}" "127.0.0.1:${VNC_PORT}" \
            >>"$CG_LOG_DIR/websockify.log" 2>&1 &
    else
        python3 -m websockify --web=/usr/share/novnc "127.0.0.1:${NOVNC_PORT}" "127.0.0.1:${VNC_PORT}" \
            >>"$CG_LOG_DIR/websockify.log" 2>&1 &
    fi
    local ws_pid=$!
    echo "$ws_pid" > "$CG_LOG_DIR/websockify.pid"
    if ! cg_wait_port "$NOVNC_PORT" 10; then
        cg_log "noVNC 启动超时（端口 $NOVNC_PORT 未监听）" >&2
        kill "$ws_pid" "$vnc_pid" "$xvfb_pid" 2>/dev/null || true
        return 15
    fi

    # 4) Chromium（同 profile，CDP 一并开启）
    chromium \
        --no-sandbox \
        --disable-dev-shm-usage \
        --disable-gpu \
        --no-first-run \
        --no-default-browser-check \
        --user-data-dir="$CG_PROFILE_DIR" \
        --remote-debugging-address=127.0.0.1 \
        --remote-debugging-port="$CDP_PORT" \
        --window-size="$WINDOW" \
        about:blank \
        >>"$CG_LOG_DIR/chromium.log" 2>&1 &
    local chrome_pid=$!
    echo "$chrome_pid" > "$CG_LOG_DIR/chromium.pid"

    local cleaned=0
    cleanup() {
        [ "$cleaned" -eq 1 ] && return
        cleaned=1
        kill "$chrome_pid" 2>/dev/null || true
        kill "$ws_pid" "$vnc_pid" "$xvfb_pid" 2>/dev/null || true
        wait 2>/dev/null || true
        exit 143
    }
    trap cleanup EXIT TERM INT

    cg_log "有头浏览器已启动（Chromium PID $chrome_pid，noVNC 端口 $NOVNC_PORT）"
    wait "$chrome_pid"
    cleanup
}

# ---------------------------------------------------------------------------
# 容器内入口（宿主脚本经 proot-distro login 自调）
# ---------------------------------------------------------------------------
case "${1:-}" in
    __in)
        shift
        case "${1:-}" in
            install) cg_install ;;
            uninstall) cg_uninstall ;;
            status) cg_status ;;
            stop) cg_stop_internal ;;
            start-headless) cg_start_headless ;;
            start-headed) cg_start_headed ;;
            *)
                printf 'unknown __in subcommand: %s\n' "${1:-}" >&2
                exit 2
                ;;
        esac
        exit $?
        ;;
esac

# ---------------------------------------------------------------------------
# 宿主侧入口
# ---------------------------------------------------------------------------
# shellcheck source=common.sh
source "$SCRIPT_DIR/common.sh"

eg_init_login_args
PD="$(eg_proot_distro)"
SUB="${1:-}"

case "$SUB" in
    install|uninstall|status|stop)
        "$PD" login "$DEBIAN_DISTRO" "${EG_LOGIN_ARGS[@]}" -- \
            bash /mnt/egbox/bin/browser.sh "__in" "$SUB"
        exit $?
        ;;
    start-headless|start-headed)
        exec "$PD" login "$DEBIAN_DISTRO" "${EG_LOGIN_ARGS[@]}" -- \
            bash /mnt/egbox/bin/browser.sh "__in" "$SUB"
        ;;
    *)
        printf '用法: browser.sh <install|uninstall|status|stop|start-headless|start-headed>\n' >&2
        exit 2
        ;;
esac
