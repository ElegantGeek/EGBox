#!/usr/bin/env python3
# eg_qemu_compat.py — EGBox 容器内 x86_64 程序（如豆包 CLI）兼容适配模块。
# 解决三类在 ARM64 proot 容器内运行 x86_64 CLI 的真实问题：
#   1) 子进程 execve x86_64 ELF 被 proot loader 直接映射到 ARM64 CPU 导致 SIGILL：
#      通过 LD_PRELOAD=/usr/local/lib/libegbox-qemu-exec.so 拦截 exec*/posix_spawn*，
#      自动转发给 ARM64 原生 qemu-x86_64-static。
#   2) TTNet 网络库（libsscronet.so）依赖的 x86_64 库缺失（libnss3 / libnspr4 / libglib-2.0）：
#      检测缺失并自动 apt-get install 对应 :amd64 包。
#   3) 后端 Chromium 共享内存写 /dev/shm EACCES：
#      由宿主 proot-distro 脚本把 $EGBOX_TMP_DIR/dev-shm（777）挂载到容器 /dev/shm（本模块只校验可写性并提示）。
# 幂等：已适配的环境重复调用只读校验，毫秒级返回。
import json
import os
import platform
import shutil
import subprocess
import sys

SHIM_SRC = "/mnt/egbox/bin/libegbox-qemu-exec.so"
SHIM_DST = "/usr/local/lib/libegbox-qemu-exec.so"
QEMU_BIN = "/usr/bin/qemu-x86_64-static"
AMD64_LIBDIR = "/usr/lib/x86_64-linux-gnu"
REQUIRED_AMD64_LIBS = [
    os.path.join(AMD64_LIBDIR, "libnss3.so"),
    os.path.join(AMD64_LIBDIR, "libnspr4.so"),
    os.path.join(AMD64_LIBDIR, "libglib-2.0.so.0"),
    os.path.join(AMD64_LIBDIR, "libgobject-2.0.so.0"),
]
APT_OPTS = [
    "-o", "Acquire::Retries=2",
    "-o", "Acquire::http::Timeout=20",
    "-o", "Acquire::https::Timeout=20",
]


def log(msg):
    print("[compat] %s" % msg, flush=True)


def is_native_x86_64():
    """宿主/容器本身就是 x86_64：豆包 x64 资产可原生直跑，无需 qemu shim 与 amd64 补库。"""
    return platform.machine().lower() in ("x86_64", "amd64")


def ensure_shim():
    """把随 APK 释放的 x86_64 shim 复制到容器 /usr/local/lib/（rootfs 真实路径持久化）。"""
    if not os.path.isfile(SHIM_SRC):
        raise RuntimeError("未找到 qemu 转发组件 %s（请先更新 EGBox 脚本资源）" % SHIM_SRC)
    need_copy = True
    if os.path.isfile(SHIM_DST):
        try:
            with open(SHIM_SRC, "rb") as a, open(SHIM_DST, "rb") as b:
                need_copy = (a.read() != b.read())
        except Exception:
            need_copy = True
    if need_copy:
        os.makedirs(os.path.dirname(SHIM_DST), exist_ok=True)
        tmp = SHIM_DST + ".tmp"
        shutil.copyfile(SHIM_SRC, tmp)
        os.chmod(tmp, 0o755)
        os.replace(tmp, SHIM_DST)
        log("已部署 qemu-exec 转发组件 -> %s" % SHIM_DST)
    else:
        os.chmod(SHIM_DST, 0o755)
    return True


def missing_amd64_libs():
    return [p for p in REQUIRED_AMD64_LIBS if not os.path.isfile(p)]


def ensure_amd64_deps():
    """缺什么补什么；齐全时直接返回 (True, '')，不跑 apt。"""
    miss = missing_amd64_libs()
    if not miss:
        return True, ""
    env = dict(os.environ)
    env["DEBIAN_FRONTEND"] = "noninteractive"
    env["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
    try:
        subprocess.run(["dpkg", "--add-architecture", "amd64"], env=env,
                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=30)
        log("更新 apt 索引以补齐 x86_64 网络组件…")
        subprocess.run(["apt-get", "update"] + APT_OPTS, env=env,
                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=240)
    except Exception as e:
        return False, "apt 更新索引异常: %s" % e

    attempts = [
        ["libnss3:amd64", "libnspr4:amd64", "libglib2.0-0t64:amd64"],
        ["libnss3:amd64", "libnspr4:amd64", "libglib2.0-0:amd64"],
    ]
    last_out = ""
    for pkgs in attempts:
        for cmd in (
            ["apt-get", "install", "-y"] + APT_OPTS + pkgs,
            ["dpkg", "--configure", "-a"],
            ["apt-get", "-f", "install", "-y"] + APT_OPTS,
        ):
            try:
                p = subprocess.run(cmd, env=env, stdout=subprocess.PIPE,
                                   stderr=subprocess.STDOUT, timeout=360)
                last_out = (p.stdout or b"").decode("utf-8", "replace")
            except Exception as e:
                last_out = str(e)
        still = missing_amd64_libs()
        if not still:
            log("x86_64 网络组件已就绪")
            return True, ""
    return False, "仍缺少 x86_64 库 %s；最后安装输出：%s" % (
        ", ".join(os.path.basename(p) for p in missing_amd64_libs()), last_out[-400:])


def doubao_wrapper_lines(install_dir, binary=None):
    binary = binary or os.path.join(install_dir, "doubao")
    return [
        "export HOME=/root",
        'export LD_LIBRARY_PATH="%s${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"' % install_dir,
        # 原生 x86_64：直接 exec 二进制，不挂 shim / 不走 qemu
        'if [ "$(uname -m)" = "x86_64" ]; then',
        '  exec "%s" "$@"' % binary,
        "fi",
        # ARM64 等非原生平台：走 qemu 转发分支
        'if [ -f "%s" ]; then' % SHIM_DST,
        '  export LD_PRELOAD="%s${LD_PRELOAD:+:$LD_PRELOAD}"' % SHIM_DST,
        '  export EG_QEMU_BIN="%s"' % QEMU_BIN,
        '  export EG_QEMU_TARGET_EXE="%s"' % binary,
        "fi",
        'exec "%s" "%s" "$@"' % (QEMU_BIN, binary),
    ]


def write_doubao_wrappers(install_dir, bin_name="dcli"):
    binary = os.path.join(install_dir, "doubao")
    names = []
    for n in (bin_name, "doubao", "dcli"):
        if n and n not in names:
            # 只在确属豆包 wrapper 或首次生成时写，避免误覆盖用户自定义脚本
            target = os.path.join("/usr/local/bin", n)
            if n in ("dcli", "doubao") or not os.path.exists(target):
                names.append(n)
            elif os.path.isfile(target):
                try:
                    with open(target, encoding="utf-8", errors="ignore") as f:
                        if "doubao" in f.read(2048):
                            names.append(n)
                except Exception:
                    pass
    content = "#!/usr/bin/env bash\nset -u\n" + "\n".join(doubao_wrapper_lines(install_dir, binary)) + "\n"
    for name in names:
        path = os.path.join("/usr/local/bin", name)
        # 幂等：内容与权限均无变化时不动文件（mtime/inode 不变）
        if os.path.isfile(path):
            try:
                with open(path, encoding="utf-8") as f:
                    old = f.read()
                old_mode = os.stat(path).st_mode
                if old == content and (old_mode & 0o777) == 0o755:
                    continue
            except OSError:
                pass
        tmp = path + ".egbox.tmp"
        with open(tmp, "w", encoding="utf-8", newline="\n") as f:
            f.write(content)
        os.chmod(tmp, 0o755)
        os.replace(tmp, path)
    return names


def ensure_doubao_runtime(install_dir, bin_name="dcli", progress=None):
    # 原生 x86_64：无需部署 qemu shim，也不补 amd64 网络库
    if not is_native_x86_64():
        ensure_shim()
        if missing_amd64_libs():
            if progress:
                progress("首次适配：正在自动补齐 x86_64 网络组件（约 1 分钟）…")
            ok, detail = ensure_amd64_deps()
            if not ok:
                raise RuntimeError("x86_64 网络组件自动安装失败：%s" % detail)
    write_doubao_wrappers(install_dir, bin_name=bin_name)
    # 快速校验私有 /dev/shm 是否可写（proot-distro 已负责挂载，老脚本漏挂时提前暴露真实原因）
    shm_test = "/dev/shm/.egbox_rw_test_%d" % os.getpid()
    try:
        with open(shm_test, "w") as f:
            f.write("ok")
        os.remove(shm_test)
    except Exception as e:
        raise RuntimeError("容器 /dev/shm 不可写（共享内存受限）：%s" % e)
    return True


def find_install_dir(app_id):
    meta_p = "/opt/egbox/apps/%s/meta.json" % app_id
    if os.path.isfile(meta_p):
        try:
            with open(meta_p, encoding="utf-8") as f:
                d = json.load(f)
            p = d.get("installDir")
            if p and os.path.isdir(p):
                return p
        except Exception:
            pass
    base = "/opt/egbox/apps/%s" % app_id
    if os.path.isdir(base):
        cands = [os.path.join(base, x) for x in os.listdir(base)
                 if os.path.isfile(os.path.join(base, x, "doubao"))]
        if cands:
            return sorted(cands)[-1]
    return ""


def main(argv):
    args = argv[1:]
    ensure_only = "--ensure-only" in args
    app_id = "doubao-cli"
    if "--app-id" in args:
        i = args.index("--app-id")
        if i + 1 < len(args):
            app_id = args[i + 1]
    try:
        if not is_native_x86_64():
            ensure_shim()
            if missing_amd64_libs():
                log("正在补齐 x86_64 网络组件…")
            ok, detail = ensure_amd64_deps()
            if not ok:
                print("EG_COMPAT_FAIL: %s" % detail, flush=True)
                return 1
        else:
            ok, detail = True, ""
        if not ensure_only:
            inst = find_install_dir(app_id)
            if not inst or not os.path.isfile(os.path.join(inst, "doubao")):
                print("EG_COMPAT_FAIL: 豆包 CLI 尚未安装（%s）" % app_id, flush=True)
                return 2
            ensure_doubao_runtime(inst, bin_name="dcli")
    except Exception as e:
        print("EG_COMPAT_FAIL: %s" % e, flush=True)
        return 1
    print("EG_COMPAT_OK", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
