#!/usr/bin/env bash
# container-bootstrap.sh — 在 Debian(proot) 容器内执行：安装通用运行时。
# 被 init-container.sh 经 `proot-distro login debian -- bash /mnt/egbox/bin/container-bootstrap.sh` 调用。
# 运行时清单：qemu-user-static(x86_64)、Node LTS 24 arm64(/opt/egnode)、Python3/pip/pipx、
# git、curl、xz/unzip/tar/gzip/bzip2/file、ca-certificates。
set -u

export HOME=/root
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

APT_PACKAGES="qemu-user-static ca-certificates curl xz-utils git python3 python3-pip python3-venv unzip tar gzip bzip2 file libc6:amd64 libgnutls30:amd64 libgcrypt20:amd64 libstdc++6:amd64"

log() { printf '[bootstrap] %s\n' "$*"; }
fail() { printf '[bootstrap][error] %s\n' "$*" >&2; exit 1; }

# ---------- 1) apt 基础包 ----------
APT_OPTS="-o Acquire::Retries=2 -o Acquire::http::Timeout=20 -o Acquire::https::Timeout=20"

write_debian_sources() { # write_debian_sources <debian-base> <security-base>
    cat > /etc/apt/sources.list <<SRC
deb $1 trixie main contrib non-free non-free-firmware
deb $1 trixie-updates main contrib non-free non-free-firmware
deb $2 trixie-security main contrib non-free non-free-firmware
SRC
}

apt_update_ok() { apt-get update -y $APT_OPTS; }

dpkg --add-architecture amd64 >/dev/null 2>&1 || true
log "apt-get update"
if ! apt_update_ok; then
    log "当前 Debian 源 update 失败，依次回退镜像重试"
    updated=0
    for pair in \
        "https://mirrors.tuna.tsinghua.edu.cn/debian/|https://mirrors.tuna.tsinghua.edu.cn/debian-security/" \
        "https://mirrors.aliyun.com/debian/|https://mirrors.aliyun.com/debian-security/" \
        "orig|"; do
        deb="${pair%%|*}"; sec="${pair##*|}"
        if [ "$deb" = "orig" ]; then
            [ -f /etc/apt/sources.list.egbox-orig ] || continue
            cp -f /etc/apt/sources.list.egbox-orig /etc/apt/sources.list
            log "回退官方 Debian 源（sources.list.egbox-orig）"
        else
            write_debian_sources "$deb" "$sec"
            log "回退镜像源：$deb"
        fi
        if apt_update_ok; then updated=1; break; fi
    done
    [ "$updated" -eq 1 ] || fail "apt-get update 失败（所有 Debian 源均不可用：USTC / 清华 / 阿里云 / 官方）"
fi

# 修复可能的中断状态（上次 apt/dpkg 被杀留下的半配置包）
DEBIAN_FRONTEND=noninteractive dpkg --configure -a >/dev/null 2>&1 || true

log "安装 apt 基础包：$APT_PACKAGES"
if ! DEBIAN_FRONTEND=noninteractive apt-get install -y $APT_OPTS $APT_PACKAGES; then
    log "首次 apt install 失败，修复 dpkg 状态后重试一次"
    DEBIAN_FRONTEND=noninteractive dpkg --configure -a >/dev/null 2>&1 || true
    DEBIAN_FRONTEND=noninteractive apt-get -f install -y $APT_OPTS || true
    if ! DEBIAN_FRONTEND=noninteractive apt-get install -y $APT_OPTS $APT_PACKAGES; then
        fail "apt 基础包安装失败（完整输出见 /data/data/eg.box.app/files/home/.egbox/logs/container.log）"
    fi
fi

# x86_64 TTNet 网络库（libsscronet.so 依赖）与 qemu 子进程转发 shim（豆包 CLI 等 x86_64 程序）
if ! DEBIAN_FRONTEND=noninteractive apt-get install -y $APT_OPTS libnss3:amd64 libnspr4:amd64 libglib2.0-0t64:amd64; then
    DEBIAN_FRONTEND=noninteractive apt-get install -y $APT_OPTS libnss3:amd64 libnspr4:amd64 libglib2.0-0:amd64 || \
        log "警告：部分 x86_64 网络库预装失败（登录/运行时会自动重试补齐）"
fi
if [ -f /mnt/egbox/bin/eg_qemu_compat.py ]; then
    python3 /mnt/egbox/bin/eg_qemu_compat.py --ensure-only || log "警告：qemu 转发组件预置未完成（登录时会自动重试）"
fi

# pipx：优先 apt 包，失败则 pip 兜底（不阻断，后面校验会报）
if ! DEBIAN_FRONTEND=noninteractive apt-get install -y $APT_OPTS pipx 2>/dev/null; then
    log "apt 无 pipx 包，尝试 pip 安装 pipx"
    python3 -m pip install --break-system-packages --quiet pipx 2>/dev/null || \
        log "警告：pipx 安装失败，pipx 类配方将不可用"
fi

# ---------- 2) Node LTS 24 arm64 -> /opt/egnode ----------
NODE_DIR=/opt/egnode
NODE_VERSION_MAJOR=24

node_url_ok() {
    curl -fsSL -m 20 -r 0-1023 -o /dev/null "$1" >/dev/null 2>&1
}

fetch_node_tarball() {
    # 输出 tarball 文件名到 stdout；先列出候选版本，再对真实文件做 range 探测，403/404 立即换源
    local index name url ver
    for index in \
        "https://npmmirror.com/mirrors/node/latest-v${NODE_VERSION_MAJOR}.x/" \
        "https://mirrors.aliyun.com/nodejs-release/latest-v${NODE_VERSION_MAJOR}.x/" \
        "https://nodejs.org/dist/latest-v${NODE_VERSION_MAJOR}.x/"; do
        name="$(curl -fsSL -m 20 "$index" 2>/dev/null \
            | grep -oE "node-v${NODE_VERSION_MAJOR}\.[0-9]+\.[0-9]+-linux-arm64\.tar\.xz" \
            | head -1 || true)"
        [ -n "$name" ] || continue
        url="${index}${name}"
        if node_url_ok "$url"; then
            printf '%s' "$url"
            return 0
        fi
        case "$index" in
            https://npmmirror.com/mirrors/node/*)
                ver="${name#node-}"; ver="${ver%%-*}"
                url="https://cdn.npmmirror.com/binaries/node/${ver}/${name}"
                if node_url_ok "$url"; then
                    printf '%s' "$url"
                    return 0
                fi
                ;;
        esac
        log "Node 镜像不可用，换下一个：$url" >&2
    done
    return 1
}

if ! command -v node >/dev/null 2>&1; then
    log "下载 Node LTS ${NODE_VERSION_MAJOR} arm64"
    NODE_URL="$(fetch_node_tarball)" || fail "无法解析 Node ${NODE_VERSION_MAJOR} arm64 tarball 地址"
    log "Node URL: $NODE_URL"
    NODE_TGZ=/tmp/node-arm64.tar.xz
    curl -fL --retry 3 --retry-delay 2 -C - --connect-timeout 20 -m 900 "$NODE_URL" -o "$NODE_TGZ" || fail "Node tarball 下载失败"

    rm -rf "$NODE_DIR"
    mkdir -p "$NODE_DIR"
    tar -xJf "$NODE_TGZ" -C "$NODE_DIR" --strip-components=1 || fail "Node tarball 解压失败"
    rm -f "$NODE_TGZ"

    ln -sf "$NODE_DIR/bin/node" /usr/local/bin/node
    ln -sf "$NODE_DIR/bin/npm" /usr/local/bin/npm
    ln -sf "$NODE_DIR/bin/npx" /usr/local/bin/npx
    [ -x "$NODE_DIR/bin/corepack" ] && ln -sf "$NODE_DIR/bin/corepack" /usr/local/bin/corepack
    log "Node 已装到 $NODE_DIR"
else
    log "node 已存在，跳过 Node 安装"
fi

# npm 全局前缀（与容器安装引擎约定）
mkdir -p /opt/egbox-npm/bin
npm config set prefix /opt/egbox-npm 2>/dev/null || true

# ---------- 3) 版本校验与标记文件 ----------
versions="{}"
record() { # record <key> <command...>
    local key="$1"; shift
    local out
    out="$("$@" 2>/dev/null | head -1 || true)"
    log "$key = $out"
    versions="$(printf '%s' "$versions" | VK="$key" VV="$out" python3 -c '
import sys,json,os
d=json.load(sys.stdin)
d[os.environ["VK"]]=os.environ["VV"]
print(json.dumps(d))')"
}

missing=0
for c in qemu-x86_64-static node npm python3 git curl; do
    command -v "$c" >/dev/null 2>&1 || { log "缺少关键命令: $c"; missing=1; }
done
[ "$missing" -eq 0 ] || fail "关键运行时缺失，终止"

record "node" node -v
record "npm" npm -v
record "python3" python3 -V
record "pip" pip --version
record "git" git --version
record "curl" curl --version
record "qemu-x86_64-static" qemu-x86_64-static --version
if command -v pipx >/dev/null 2>&1; then
    record "pipx" pipx --version
else
    log "pipx 不可用（仅影响 pipx 类配方）"
fi

printf '%s\n' "$versions" > /root/.egbox-runtimes.json
log "运行时标记文件已写入 /root/.egbox-runtimes.json"
log "bootstrap 完成"
