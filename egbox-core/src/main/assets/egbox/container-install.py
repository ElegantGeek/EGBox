#!/usr/bin/env python3
# container-install.py — EGBox 通用 CLI 安装引擎（在 Debian proot 容器内运行）。
# 统一 CLI 契约：
#   container-install.py <recipe.json> [result.json] [mode] [target_id]
#     mode 默认 install（update 同样走 install/upsert）；卸载传 mode="uninstall" 与 target_id。
#     例：
#       container-install.py recipe.json result.json install myid
#       container-install.py recipe.json result.json uninstall myid
#       container-install.py recipe.json                         # 省略 result 走默认路径
#   防呆兼容旧错位调用：container-install.py <recipe.json> uninstall <id>
#     自动纠正为 mode="uninstall"、target_id=<id>、result_path=默认路径，绝不把 "uninstall" 当结果路径。
#
# recipe 类型（type）：npm-global / npm-tarball / pipx / pip / apt /
#                       curl-sh / binary / git / custom
# 结果 JSON：{"ok":bool,"id","version","bins":{name:path},"installDir","message","error"}
# 退出码：结果 ok=True 为 0，否则非 0；stdout 末尾始终打印完整结果 JSON。
import json
import os
import platform
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import traceback

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import eg_qemu_compat

APPS_DIR = "/opt/egbox/apps"
NPM_PREFIX = "/opt/egbox-npm"
USR_BIN = "/usr/local/bin"
TMP_ROOT = "/tmp/egbox-install"

DEFAULT_REGISTRY = "https://registry.npmmirror.com"
FALLBACK_REGISTRY = "https://registry.npmjs.org"

# 本引擎托管的目录根（卸载兜底判定软链归属用；命中即认为是本引擎写入，可安全清理）
MANAGED_ROOTS = [
    APPS_DIR,
    NPM_PREFIX,
    "/root/.local/share/uv",
    "/root/.local/share/pipx",
    "/root/.local/pipx",
    "/root/.local/bin",
    "/root/.opencode",
    "/opt/egbox",
]

_VERSION_RE_3 = re.compile(r'(?<![\d.])(\d+\.\d+\.\d+(?:[-+][0-9A-Za-z.-]+)?)(?![\d.])')
_VERSION_RE_2 = re.compile(r'(?<![\d.])(\d+\.\d+)(?![\d.])')
# 含复合 shell 语法时才回退 shell=True
_SHELL_SYNTAX_RE = re.compile(r'[|;&<>$`]')


def log(msg):
    print("[install] %s" % msg, flush=True)


def run(cmd, cwd=None, env=None, shell=False, check=True, timeout=1800):
    """执行命令，返回 (rc, stdout, stderr)。check=True 时 rc!=0 抛异常。"""
    proc = subprocess.run(
        cmd if shell else cmd,
        cwd=cwd,
        env=env,
        shell=shell,
        capture_output=True,
        text=True,
        timeout=timeout,
    )
    if check and proc.returncode != 0:
        raise RuntimeError(
            "命令退出码 %d: %s\n%s" % (proc.returncode, cmd, (proc.stderr or "")[-3000:])
        )
    return proc.returncode, proc.stdout or "", proc.stderr or ""


def download(url, dest, timeout=900):
    """curl 下载，带重试；失败抛异常。"""
    last = ""
    for attempt in range(3):
        try:
            subprocess.run(
                ["curl", "-fL", "--retry", "2", "-m", str(timeout), url, "-o", dest],
                capture_output=True, text=True, check=True,
            )
            return
        except subprocess.CalledProcessError as e:
            last = (e.stderr or "")[-1000:]
            log("下载失败（第 %d 次）: %s" % (attempt + 1, last))
    raise RuntimeError("下载失败: %s (%s)" % (url, last))


def sha256_file(path):
    import hashlib
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def load_recipe(path):
    with open(path, "r", encoding="utf-8") as f:
        return json.load(f)


def env_for(recipe):
    env = dict(os.environ)
    # /usr/local/bin（引擎刚 link 的入口）必须置于 /opt/egnode/bin 等宿主既有工具之前，
    # 避免宿主同名工具遮蔽新安装的 wrapper，被 verify 误判通过。
    env["PATH"] = ("/usr/local/bin:/opt/egnode/bin:/opt/egbox-npm/bin:/usr/local/sbin:"
                   "/root/.opencode/bin:/root/.local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
    env.setdefault("NPM_CONFIG_REGISTRY", recipe.get("registry") or DEFAULT_REGISTRY)
    for k, v in (recipe.get("env") or {}).items():
        env[k] = str(v)
    # 代理透传
    for k in ("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy", "NO_PROXY", "no_proxy"):
        if k in os.environ:
            env[k] = os.environ[k]
    return env


class Engine:
    def __init__(self, recipe, result_path=None):
        self.r = recipe
        self.id = recipe["id"]
        self.result_path = result_path or "/mnt/egbox/tmp/result-%s.json" % self.id
        self.env = env_for(recipe)
        self.install_dir = ""
        self.bins = {}
        self.version = self._opt("version") or ""
        self.version_estimated = False
        # 本次安装托管的目录 / 文件（卸载时精确清理）
        self.whole_dirs = []        # 整个目录属于本应用，卸载直接 rmtree（如 BUN_INSTALL）
        self.managed_dirs = []      # 只清理其中二进制与空目录（如 ~/.opencode/bin）
        self.managed_files = []
        # 失败回滚快照
        self._pre_existing = {}      # name -> 安装前 link 是否已存在
        self._pre_existing_target = {}  # name -> 安装前 symlink 原始目标（若为软链）
        self._app_dir_existed = False
        # 注意：不在 __init__ 中创建 APPS_DIR/<id>，避免卸载或初始化未安装应用时留下空目录；
        # 目录仅在 install()/write_meta()/install_binary 等真正执行安装的路径创建。

    # ---------- 字段读取（顶层优先，source 子对象回退） ----------
    def _opt(self, key, default=None):
        v = self.r.get(key)
        if v is None or v == "":
            src = self.r.get("source")
            if isinstance(src, dict):
                sv = src.get(key)
                if sv is not None and sv != "":
                    return sv
        return default if v is None else v

    # ---------- 结果落盘 ----------
    def write_result(self, ok, message="", error=""):
        out = {
            "ok": ok,
            "id": self.id,
            "version": self.version,
            "bins": self.bins,
            "installDir": self.install_dir,
            "message": message,
            "error": error,
        }
        result_dir = os.path.dirname(os.path.abspath(self.result_path))
        os.makedirs(result_dir, exist_ok=True)
        tmp = "%s.tmp-%d" % (self.result_path, os.getpid())
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(out, f, ensure_ascii=False, indent=2)
        os.replace(tmp, self.result_path)
        return out

    # ---------- 元数据 ----------
    def meta_path(self):
        return os.path.join(APPS_DIR, self.id, "meta.json")

    def read_meta(self):
        p = self.meta_path()
        if os.path.exists(p):
            with open(p, "r", encoding="utf-8") as f:
                return json.load(f)
        return {}

    def write_meta(self, extra=None):
        meta = {
            "id": self.id,
            "name": self.r.get("name", self.id),
            "version": self.version,
            "installDir": self.install_dir,
            "bins": self.bins,
            "runtime": self.r.get("runtime", "native"),
            "type": self.r.get("type"),
            "pkg": self.r.get("pkg"),
            "versionEstimated": bool(self.version_estimated),
            "wholeDirs": self.whole_dirs,
            "managedDirs": self.managed_dirs,
            "managedFiles": self.managed_files,
        }
        if extra:
            meta.update(extra)
        os.makedirs(os.path.join(APPS_DIR, self.id), exist_ok=True)
        with open(self.meta_path(), "w", encoding="utf-8") as f:
            json.dump(meta, f, ensure_ascii=False, indent=2)

    # ---------- 包装器 ----------
    @staticmethod
    def _snapshot_link(name):
        link = os.path.join(USR_BIN, name)
        exists = os.path.lexists(link)
        target = None
        if exists and os.path.islink(link):
            try:
                target = os.readlink(link)
            except OSError:
                target = None
        return exists, target

    def link_bin(self, name, target):
        """在 /usr/local/bin 下建立符号链接（原子替换，绝不自环或先删后建）。"""
        if not target:
            return
        link = os.path.join(USR_BIN, name)
        # 同路径判定：字符串绝对路径相同，或 realpath 相同（如 link 已是指向 target 的软链）。
        # 命中时绝不删除/覆盖 link —— 否则 pip 装到 /usr/local/bin/<name> 的真实脚本会被自环软链毁掉。
        if (os.path.abspath(link) == os.path.abspath(target)
                or os.path.realpath(link) == os.path.realpath(target)):
            if os.path.exists(target):
                self.bins[name] = link
            return
        if name not in self._pre_existing:
            self._pre_existing[name], self._pre_existing_target[name] = self._snapshot_link(name)
        os.makedirs(os.path.dirname(link), exist_ok=True)
        tmp = "%s.tmp-%d" % (link, os.getpid())
        if os.path.lexists(tmp):
            os.remove(tmp)
        try:
            os.symlink(target, tmp)
            os.replace(tmp, link)
        finally:
            if os.path.lexists(tmp):
                os.remove(tmp)
        self.bins[name] = link

    def write_wrapper(self, name, lines):
        """写 bash wrapper；内容/权限无变化则不动文件（幂等），原子替换。"""
        link = os.path.join(USR_BIN, name)
        content = "#!/usr/bin/env bash\nset -u\n" + "\n".join(lines) + "\n"
        if name not in self._pre_existing:
            self._pre_existing[name], self._pre_existing_target[name] = self._snapshot_link(name)
        if os.path.isfile(link):
            try:
                with open(link, encoding="utf-8") as f:
                    old = f.read()
                old_mode = os.stat(link).st_mode
                if old == content and (old_mode & 0o777) == 0o755:
                    self.bins[name] = link
                    return
            except OSError:
                pass
        os.makedirs(os.path.dirname(link), exist_ok=True)
        tmp = "%s.tmp-%d" % (link, os.getpid())
        with open(tmp, "w", encoding="utf-8") as f:
            f.write(content)
        os.chmod(tmp, 0o755)
        os.replace(tmp, link)
        self.bins[name] = link

    # ---------- 版本号解析 ----------
    @staticmethod
    def _extract_version(text):
        """从命令输出中提取真实版本号；返回 (version|None, estimated)。"""
        if not text:
            return None, True
        m = _VERSION_RE_3.search(text)
        if m:
            return m.group(1), False
        m = _VERSION_RE_2.search(text)
        if m:
            return m.group(1), False
        return None, True

    def _resolve_verify_argv(self, vcmd):
        argv = shlex.split(vcmd)
        if not argv:
            return argv
        argv0 = argv[0]
        if argv0 in self.bins:
            argv[0] = self.bins[argv0]
        elif argv0.startswith("/"):
            pass
        else:
            base = os.path.basename(argv0)
            if base in self.bins:
                argv[0] = self.bins[base]
            elif self.install_dir:
                p = os.path.join(self.install_dir, argv0)
                if os.path.isfile(p) and os.access(p, os.X_OK):
                    argv[0] = p
        return argv

    # ---------- 校验 ----------
    def verify(self):
        vcmd = self.r.get("versionCmd")
        if not vcmd:
            return
        argv = self._resolve_verify_argv(vcmd)
        shell = bool(_SHELL_SYNTAX_RE.search(vcmd))
        cwd = self.install_dir if (self.install_dir and os.path.isdir(self.install_dir)) else None
        try:
            if shell:
                proc = subprocess.run(
                    vcmd, env=self.env, cwd=cwd, shell=True,
                    capture_output=True, text=True, timeout=60,
                )
            else:
                proc = subprocess.run(
                    argv, env=self.env, cwd=cwd,
                    capture_output=True, text=True, timeout=60,
                )
        except OSError as e:
            # ENOENT / ENOEXEC 等一律判失败，绝不 fallback 到 PATH 代考或 sh 重跑
            raise RuntimeError("versionCmd 无法执行: %s (%s)" % (vcmd, e))
        rc, out, err = proc.returncode, proc.stdout or "", proc.stderr or ""
        if rc != 0:
            raise RuntimeError("versionCmd 校验失败: %s\n%s" % (vcmd, err[-2000:]))
        ver, estimated = self._extract_version(out + "\n" + err)
        if ver:
            self.version = ver
            self.version_estimated = False
        else:
            self.version_estimated = True
        head = (out or err).strip().splitlines()
        log("versionCmd 校验通过: %s" % (head[0] if head else "ok"))

    # ---------- 备份旧版本 ----------
    def backup_old(self):
        cur = os.path.join(APPS_DIR, self.id, "current")
        if os.path.isdir(cur):
            old = self.read_meta().get("version") or "old"
            bak = os.path.join(APPS_DIR, self.id, "backup-%s" % old)
            if os.path.exists(bak):
                shutil.rmtree(bak)
            shutil.move(cur, bak)
            log("旧版本备份到 %s" % bak)

    # ---------- 失败回滚 ----------
    def rollback(self):
        # 1) 仅回滚本次新建/改写的入口；安装前已存在的一律不动
        for name in list(self.bins.keys()):
            link = os.path.join(USR_BIN, name)
            existed = self._pre_existing.get(name, False)
            if not os.path.lexists(link):
                continue
            if not existed:
                try:
                    os.remove(link)
                except OSError as e:
                    log("回滚入口 %s 失败: %s" % (link, e))
            elif os.path.islink(link) and self._pre_existing_target.get(name):
                # 安装前是软链且被本次覆盖：恢复原始目标
                try:
                    os.remove(link)
                    os.symlink(self._pre_existing_target[name], link)
                except OSError as e:
                    log("恢复软链 %s 失败: %s" % (link, e))
        # 2) 半成品 app 目录（安装前不存在才删；npm-global 的 NPM_PREFIX 是共享前缀，不动）
        if not self._app_dir_existed and self.install_dir:
            app_dir = os.path.join(APPS_DIR, self.id)
            if self.install_dir.startswith(APPS_DIR) and os.path.isdir(app_dir):
                shutil.rmtree(app_dir, ignore_errors=True)
        self.cleanup_staging()

    # =====================================================================
    # 各类型安装器
    # =====================================================================
    def install(self):
        t = self.r.get("type")
        handlers = {
            "npm-global": self.install_npm_global,
            "npm-tarball": self.install_npm_tarball,
            "pipx": self.install_pipx,
            "pip": self.install_pip,
            "apt": self.install_apt,
            "curl-sh": self.install_curl_sh,
            "binary": self.install_binary,
            "git": self.install_git,
            "custom": self.install_custom,
        }
        if t not in handlers:
            raise RuntimeError("未知 recipe 类型: %s" % t)
        self._app_dir_existed = os.path.isdir(os.path.join(APPS_DIR, self.id))
        try:
            handlers[t]()
            self.verify()
            self.write_meta()
        except Exception:
            self.rollback()
            raise
        return self.write_result(True, message="已安装 %s" % self.r.get("name", self.id))

    def cleanup_staging(self):
        if os.path.isdir(TMP_ROOT):
            shutil.rmtree(TMP_ROOT, ignore_errors=True)

    # ---------- npm-global ----------
    def _npm_pkg_dir(self, pkg):
        return os.path.join(NPM_PREFIX, "lib/node_modules", pkg)

    def _read_npm_pkg_version(self, pkg):
        p = os.path.join(self._npm_pkg_dir(pkg), "package.json")
        try:
            with open(p, encoding="utf-8") as f:
                return json.load(f).get("version") or ""
        except Exception:
            return ""

    def install_npm_global(self):
        pkg = self.r["pkg"]
        spec = "%s@%s" % (pkg, self.version) if self.version else pkg
        log("npm 全局安装 %s" % spec)
        run(["npm", "i", "-g", "--prefix", NPM_PREFIX, spec], env=self.env)
        bin_dir = os.path.join(NPM_PREFIX, "bin")
        for name in self.r.get("bins") or []:
            target = os.path.join(bin_dir, name)
            if not os.path.exists(target):
                raise RuntimeError("npm 包未提供入口命令: %s" % name)
            self.link_bin(name, target)
        # 回填 package.json 中声明的真实版本
        pv = self._read_npm_pkg_version(pkg)
        if pv:
            self.version = pv
            self.version_estimated = False
        self.install_dir = NPM_PREFIX

    # ---------- npm-tarball（豆包 CLI 专用解析） ----------
    def install_npm_tarball(self):
        pkg = self.r["pkg"]
        registry = self.env["NPM_CONFIG_REGISTRY"]
        meta_url = "%s/%s/latest" % (registry, pkg)
        try:
            download(meta_url, "/tmp/egbox-npm-latest.json", timeout=30)
        except Exception:
            meta_url = "%s/%s/latest" % (FALLBACK_REGISTRY, pkg)
            download(meta_url, "/tmp/egbox-npm-latest.json", timeout=30)

        with open("/tmp/egbox-npm-latest.json", encoding="utf-8") as f:
            meta = json.load(f)
        self.version = meta.get("version") or self.version
        tarball = meta["dist"]["tarball"]

        tmp = tempfile.mkdtemp(prefix="egbox-tarball-", dir="/tmp")
        npm_tgz = os.path.join(tmp, "pkg.tgz")
        download(tarball, npm_tgz, timeout=120)

        # 小包内 artifacts.json：platforms.linux-x64 {url, sha256, root}
        _, art_out, _ = run(
            ["tar", "-xzOf", npm_tgz, "package/artifacts.json"], check=False
        )
        if not art_out.strip():
            raise RuntimeError("包内缺少 artifacts.json")
        art = json.loads(art_out)
        platform = self.r.get("artifact") or "linux-x64"
        plat = art.get("platforms", {}).get(platform)
        if not plat:
            raise RuntimeError("artifacts.json 缺少平台: %s" % platform)
        url, sha, root = plat["url"], plat["sha256"], plat["root"]

        log("下载 %s 资产: %s" % (platform, url))
        asset = os.path.join(tmp, "asset.tar.gz")
        download(url, asset, timeout=900)
        got = sha256_file(asset)
        if sha and got.lower() != sha.lower():
            raise RuntimeError("sha256 校验失败: %s != %s" % (got, sha))

        stage = os.path.join(tmp, "stage")
        os.makedirs(stage)
        run(["tar", "--no-same-owner", "-xzf", asset, "-C", stage])
        src = os.path.join(stage, root)
        if not os.path.isdir(src):
            raise RuntimeError("解压后未找到根目录: %s" % root)

        # 校验清单版本
        man = os.path.join(src, "manifest.json")
        if os.path.exists(man):
            with open(man, encoding="utf-8") as f:
                mv = json.load(f).get("version")
            if mv and self.version and mv != self.version:
                raise RuntimeError("资产版本不符: %s != %s" % (mv, self.version))

        self.backup_old()
        self.install_dir = os.path.join(APPS_DIR, self.id, self.version)
        if os.path.exists(self.install_dir):
            shutil.rmtree(self.install_dir)
        shutil.move(src, self.install_dir)

        # 兜底补 libgcc_s.so.1（官方包偶有缺失，见 phone 适配记录 §7.13）
        lg = os.path.join(self.install_dir, "libgcc_s.so.1")
        if not os.path.exists(lg):
            for cand in ("/lib/x86_64-linux-gnu/libgcc_s.so.1", "/usr/lib/x86_64-linux-gnu/libgcc_s.so.1"):
                if os.path.exists(cand):
                    shutil.copy(cand, lg)
                    break

        bin_name = (self.r.get("bins") or ["doubao"])[0]
        # 原生 x86_64 直跑：无需 qemu shim 与 amd64 补库；仅 ARM64 走 qemu 适配链
        if not eg_qemu_compat.is_native_x86_64():
            if not os.path.exists("/lib64/ld-linux-x86-64.so.2"):
                raise RuntimeError("缺少 x86_64 运行库（/lib64/ld-linux-x86-64.so.2），请重新初始化容器或安装 libc6:amd64 / libgnutls30:amd64 / libgcrypt20:amd64")
            eg_qemu_compat.ensure_shim()
            ok, detail = eg_qemu_compat.ensure_amd64_deps()
            if not ok:
                raise RuntimeError("x86_64 网络库安装失败: %s" % detail)
        written = eg_qemu_compat.write_doubao_wrappers(self.install_dir, bin_name=bin_name)
        for n in written:
            self.bins[n] = os.path.join(USR_BIN, n)
        shutil.rmtree(tmp, ignore_errors=True)

    # ---------- pipx ----------
    def _pipx_bin_target(self, name):
        candidates = []
        env_dir = self.env.get("PIPX_BIN_DIR")
        if env_dir:
            candidates.append(os.path.join(env_dir, name))
        candidates.append(os.path.join("/root/.local/bin", name))
        # pipx list --json 中各 venv 的真实 bin 落点
        try:
            rc, out, _ = run(["pipx", "list", "--json"], check=False, timeout=60)
            if rc == 0 and out.strip():
                data = json.loads(out)
                for v in (data.get("venvs") or {}).values():
                    vp = v.get("venv_path")
                    if vp:
                        candidates.append(os.path.join(vp, "bin", name))
        except Exception:
            pass
        # 兜底：常见 PIPX_HOME 下的 venvs
        for home in ("/root/.local/share/pipx", "/root/.local/pipx"):
            venvs = os.path.join(home, "venvs")
            if os.path.isdir(venvs):
                for pkg_dir in os.listdir(venvs):
                    candidates.append(os.path.join(venvs, pkg_dir, "bin", name))
        for c in candidates:
            if os.path.isfile(c) and os.access(c, os.X_OK):
                return c
        raise RuntimeError("pipx 安装后未找到可执行入口 %s；已探测: %s" % (name, candidates))

    def install_pipx(self):
        pkg = self.r["pkg"]
        args = self.r.get("pipArgs") or []
        log("pipx 安装 %s" % pkg)
        run(["pipx", "install"] + args + [pkg], env=self.env)
        self.install_dir = os.path.join(APPS_DIR, self.id)
        for name in self.r.get("bins") or []:
            target = self._pipx_bin_target(name)
            self.link_bin(name, target)

    # ---------- pip ----------
    def install_pip(self):
        pkg = self.r["pkg"]
        log("pip 安装 %s" % pkg)
        run([sys.executable, "-m", "pip", "install", "--break-system-packages", pkg], env=self.env)
        self.install_dir = os.path.join(APPS_DIR, self.id)
        for name in self.r.get("bins") or []:
            self.link_bin(name, os.path.join(USR_BIN, name))

    # ---------- apt ----------
    def _apt_bin_target(self, pkg, name):
        candidates = []
        which = shutil.which(name, path=self.env.get("PATH"))
        if which:
            candidates.append(which)
        candidates.append(os.path.join("/usr/bin", name))
        # dpkg -L 查包内真实可执行文件（宿主 dpkg 查不到沙箱解包包时靠 which 兜底）
        try:
            rc, out, _ = run(["dpkg", "-L", pkg], check=False, timeout=30)
            if rc == 0:
                for line in out.splitlines():
                    line = line.strip()
                    if line.endswith("/" + name) and os.path.isfile(line) and os.access(line, os.X_OK):
                        candidates.append(line)
        except Exception:
            pass
        for c in candidates:
            if os.path.isfile(c) and os.access(c, os.X_OK):
                return c
        return os.path.join("/usr/bin", name)

    def install_apt(self):
        pkg = self.r["pkg"]
        log("apt 安装 %s" % pkg)
        self.env["DEBIAN_FRONTEND"] = "noninteractive"
        run(["apt-get", "update", "-y"], env=self.env)
        run(["apt-get", "install", "-y", pkg], env=self.env)
        self.install_dir = os.path.join(APPS_DIR, self.id)
        for name in self.r.get("bins") or []:
            self.link_bin(name, self._apt_bin_target(pkg, name))

    # ---------- curl-sh ----------
    def install_curl_sh(self):
        url = self._opt("url") or self._opt("scriptUrl")
        if not url:
            raise RuntimeError(
                "curl-sh 类型缺少 url/scriptUrl（配方 id=%s，期望顶层或 source.url / source.scriptUrl）" % self.id
            )
        tmp = tempfile.mkdtemp(prefix="egbox-curlsh-", dir="/tmp")
        try:
            script = os.path.join(tmp, "install.sh")
            download(url, script, timeout=120)
            os.chmod(script, 0o755)
            args = self._opt("args") or []
            log("执行官方安装脚本: %s %s" % (url, " ".join(str(a) for a in args)))
            run(["bash", script] + [str(a) for a in args], env=self.env, timeout=900)
            self.install_dir = self._opt("installDir") or os.path.join(APPS_DIR, self.id)
            home = self.env.get("HOME") or "/root"

            # bun：BUN_INSTALL 整个目录属于本应用，卸载时整个删除
            bun_install = self.env.get("BUN_INSTALL")
            if bun_install:
                self.whole_dirs.append(bun_install)

            # 候选目录优先级：配方显式 binDir/installDir > BUN_INSTALL > opencode/local/bun/npm 标准目录 > /usr/local/bin
            raw_dirs = []
            for d in (self._opt("binDir"), self._opt("installDir")):
                if d:
                    raw_dirs.append(str(d).replace("$HOME", home))
            if bun_install:
                raw_dirs.append(os.path.join(bun_install, "bin"))
            raw_dirs += [
                os.path.join(home, ".opencode", "bin"),
                "/root/.opencode/bin",
                os.path.join(home, ".local", "bin"),
                "/root/.local/bin",
                "/opt/egbox/bun/bin",
                "/opt/egbox-npm/bin",
                USR_BIN,
            ]
            dirs = []
            for d in raw_dirs:
                if d and d not in dirs:
                    dirs.append(d)

            for name in self.r.get("bins") or []:
                candidates = [os.path.join(d, name) for d in dirs]
                target = next((c for c in candidates if os.path.exists(c) and not os.path.isdir(c)), None)
                if target:
                    self.link_bin(name, target)
                    # 记录二进制所在的应用专属目录（卸载时清理二进制并 prune 空目录）
                    parent = os.path.dirname(target)
                    if parent not in self.managed_dirs and parent not in (USR_BIN, "/opt/egbox-npm/bin"):
                        self.managed_dirs.append(parent)
                    self.managed_files.append(target)
                else:
                    self.bins[name] = name
                    raise RuntimeError(
                        "curl-sh 安装后未找到命令 %s 的可执行文件；已搜索目录: %s。"
                        "如官方脚本安装到非标准位置，请在配方 binDir 指定安装目录"
                        % (name, ", ".join(dirs))
                    )
            # opencode 遗留兼容 shim（脚本自行生成 opencode2），卸载时一并清理
            oc_bin = os.path.join(home, ".opencode", "bin")
            if os.path.isdir(oc_bin):
                legacy = os.path.join(oc_bin, "opencode2")
                if os.path.isfile(legacy):
                    self.managed_files.append(legacy)
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

    # ---------- binary ----------
    @staticmethod
    def _resolve_arch():
        m = platform.machine().lower()
        default = {"x86_64": "amd64", "amd64": "amd64",
                   "aarch64": "arm64", "arm64": "arm64"}
        return default.get(m, m), m

    def install_binary(self):
        version = self.version or self._opt("version") or "latest"
        self.version = version
        url_tmpl = self._opt("urlTemplate")
        raw_url = self._opt("url")
        tpl = url_tmpl or raw_url
        if not tpl:
            raise RuntimeError(
                "binary 类型缺少 urlTemplate 或 url（配方 id=%s，期望顶层或 source.urlTemplate / source.url）" % self.id
            )
        tag = str(self._opt("tag") or version)
        arch_map = self._opt("archMap") or {}
        arch_raw, machine = self._resolve_arch()
        arch = str(arch_map.get(machine) or arch_map.get("arch") or arch_raw)
        os_name = str(self._opt("os") or "linux")
        url = str(tpl)
        for token, val in (
            ("{{version}}", version), ("{version}", version),
            ("{{tag}}", tag), ("{tag}", tag),
            ("{{arch}}", arch), ("{arch}", arch),
            ("{{machine}}", machine), ("{machine}", machine),
            ("{{os}}", os_name), ("{os}", os_name),
        ):
            url = url.replace(token, str(val))
        log("下载二进制: %s" % url)
        tmp = tempfile.mkdtemp(prefix="egbox-bin-", dir="/tmp")
        try:
            asset = os.path.join(tmp, "asset")
            download(url, asset, timeout=600)

            sha = self._opt("sha256")
            if sha:
                if sha256_file(asset).lower() != sha.lower():
                    raise RuntimeError("sha256 校验失败")
            else:
                log("警告: 未提供 sha256，跳过完整性校验")

            self.install_dir = os.path.join(APPS_DIR, self.id, version)
            os.makedirs(self.install_dir, exist_ok=True)

            archive = None
            for suf in (".tar.gz", ".tgz", ".tar.xz", ".tar", ".zip"):
                if url.endswith(suf):
                    archive = suf
                    break
            bin_rel = self._opt("binPath")
            if archive:
                stage = os.path.join(tmp, "stage")
                os.makedirs(stage)
                if archive == ".zip":
                    run(["unzip", "-o", asset, "-d", stage])
                else:
                    run(["tar", "--no-same-owner", "-xf", asset, "-C", stage])
                strip = int(self._opt("strip", 1))
                entries = os.listdir(stage)
                src = os.path.join(stage, entries[0]) if (strip > 0 and len(entries) == 1) else stage
                if bin_rel and not os.path.isfile(src):
                    src = os.path.join(src, bin_rel)
                if os.path.isfile(src):
                    dest_name = bin_rel or os.path.basename(src)
                    shutil.copy(src, os.path.join(self.install_dir, dest_name))
                else:
                    shutil.copytree(src, self.install_dir, dirs_exist_ok=True)
            else:
                dest_name = bin_rel or (self.r.get("bins") or ["binary"])[0]
                shutil.copy(asset, os.path.join(self.install_dir, dest_name))

            for name in self.r.get("bins") or []:
                bin_path = os.path.join(self.install_dir, bin_rel or name)
                if os.path.isfile(bin_path):
                    os.chmod(bin_path, 0o755)
                self.link_bin(name, bin_path)
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

    # ---------- git ----------
    def install_git(self):
        repo = self.r["repo"]
        self.install_dir = os.path.join(APPS_DIR, self.id)
        if os.path.exists(self.install_dir):
            shutil.rmtree(self.install_dir)
        run(["git", "clone", "--depth", "1", repo, self.install_dir], env=self.env)
        if self.r.get("buildCmd"):
            run(self.r["buildCmd"], cwd=self.install_dir, env=self.env, shell=True)
        run_cmd = self.r.get("runCmd")
        for name in self.r.get("bins") or []:
            if run_cmd:
                self.write_wrapper(name, ["cd \"%s\"" % self.install_dir, "exec %s \"$@\"" % run_cmd])
            else:
                self.link_bin(name, os.path.join(self.install_dir, name))

    # ---------- custom ----------
    def install_custom(self):
        cmd = self.r.get("installCmd")
        if not cmd:
            raise RuntimeError("custom 类型缺少 installCmd")
        log("执行自定义安装命令")
        run(cmd, env=self.env, shell=True, timeout=900)
        self.install_dir = os.path.join(APPS_DIR, self.id)
        run_cmd = self.r.get("runCmd") or (self.r.get("bins") or [""])[0]
        self.bins[self.r["bins"][0] if self.r.get("bins") else "custom"] = run_cmd

    # =====================================================================
    # 卸载
    # =====================================================================
    @staticmethod
    def _is_managed_link(link):
        if not os.path.islink(link):
            return False
        if not os.path.exists(link):
            return True  # 断链，必为残留
        rp = os.path.realpath(link)
        for root in MANAGED_ROOTS:
            root = root.rstrip("/")
            if rp == root or rp.startswith(root + "/"):
                return True
        return False

    def _cleanup_npm_scope_dirs(self):
        """npm uninstall 后清理空的 scope 目录与空包目录；绝不删非空目录。"""
        nm = os.path.join(NPM_PREFIX, "lib/node_modules")
        if not os.path.isdir(nm):
            return
        for entry in sorted(os.listdir(nm)):
            p = os.path.join(nm, entry)
            if not os.path.isdir(p):
                continue
            if entry.startswith("@"):
                for sub in sorted(os.listdir(p)):
                    sp = os.path.join(p, sub)
                    if os.path.isdir(sp) and not os.listdir(sp):
                        os.rmdir(sp)
                if os.path.isdir(p) and not os.listdir(p):
                    os.rmdir(p)
            elif not os.listdir(p):
                os.rmdir(p)

    def _prune_empty_dirs(self, base):
        """自底向上删除 base 下的空目录；base 自身为空时一并删除；非空目录保留。"""
        base = base.rstrip("/")
        if not os.path.isdir(base):
            return
        for root, dirs, files in os.walk(base, topdown=False):
            if root != base and not os.listdir(root):
                try:
                    os.rmdir(root)
                except OSError:
                    pass
        if os.path.isdir(base) and not os.listdir(base):
            try:
                os.rmdir(base)
            except OSError:
                pass

    def uninstall(self):
        meta = self.read_meta()
        pkg = meta.get("pkg") or self.r.get("pkg")
        t = meta.get("type") or self.r.get("type")
        # 反向卸载
        try:
            if t == "npm-global" and pkg:
                run(["npm", "uninstall", "-g", "--prefix", NPM_PREFIX, pkg], env=self.env, check=False)
                self._cleanup_npm_scope_dirs()
            elif t == "pipx" and pkg:
                run(["pipx", "uninstall", pkg], env=self.env, check=False)
            elif t == "pip" and pkg:
                run([sys.executable, "-m", "pip", "uninstall", "-y", "--break-system-packages", pkg],
                    env=self.env, check=False)
            elif t == "apt" and pkg:
                self.env["DEBIAN_FRONTEND"] = "noninteractive"
                run(["apt-get", "remove", "-y", pkg], env=self.env, check=False)
        except Exception as e:
            log("反向卸载告警: %s" % e)

        # 入口清理：meta.bins 为主，配方 bins 兜底；无 meta 也清本引擎托管的软链
        meta_bins = meta.get("bins") or {}
        fallback_names = list(self.r.get("bins") or [])
        for name in list(meta_bins.keys()) + [n for n in fallback_names if n not in meta_bins]:
            link = os.path.join(USR_BIN, name)
            if not os.path.lexists(link):
                continue
            if meta_bins or self._is_managed_link(link):
                try:
                    os.remove(link)
                except OSError as e:
                    log("卸载入口 %s 失败: %s" % (link, e))

        # 应用专属目录清理（meta 记录 + 配方 env 兜底）
        whole_dirs = list(meta.get("wholeDirs") or []) + self.whole_dirs
        managed_dirs = list(meta.get("managedDirs") or []) + self.managed_dirs
        managed_files = list(meta.get("managedFiles") or []) + self.managed_files
        if self.env.get("BUN_INSTALL") and self.env["BUN_INSTALL"] not in whole_dirs:
            whole_dirs.append(self.env["BUN_INSTALL"])
        for d in whole_dirs:
            if d and os.path.isdir(d):
                log("卸载专属目录: %s" % d)
                shutil.rmtree(d, ignore_errors=True)
        for f in managed_files:
            if f and os.path.isfile(f):
                try:
                    os.remove(f)
                except OSError:
                    pass
        for d in managed_dirs:
            if d and os.path.isdir(d):
                self._prune_empty_dirs(os.path.dirname(d))
                if os.path.isdir(d) and not os.listdir(d):
                    try:
                        os.rmdir(d)
                    except OSError:
                        pass

        app_dir = os.path.join(APPS_DIR, self.id)
        if os.path.isdir(app_dir):
            shutil.rmtree(app_dir)
        # 若 APPS_DIR 已空，清理空的根目录（其他应用共存时不受影响）
        if os.path.isdir(APPS_DIR) and not os.listdir(APPS_DIR):
            try:
                os.rmdir(APPS_DIR)
            except OSError:
                pass
        return self.write_result(True, message="已卸载 %s" % self.r.get("name", self.id))


def _parse_cli(argv):
    """解析统一 CLI 参数，并兼容旧错位调用 `<recipe> uninstall <id>`。"""
    recipe_path = argv[1] if len(argv) > 1 else ""
    result_path = None
    mode = "install"
    target_id = None
    a2 = argv[2] if len(argv) > 2 else None
    if a2 == "uninstall":
        # 旧错位兼容：绝不把 "uninstall" 当作结果文件路径
        mode = "uninstall"
        target_id = argv[3] if len(argv) > 3 and argv[3] else None
    else:
        result_path = a2 if a2 else None
        if len(argv) > 3 and argv[3]:
            mode = argv[3]
        if len(argv) > 4 and argv[4]:
            target_id = argv[4]
    return recipe_path, result_path, mode, target_id


def main(argv):
    if len(argv) < 2:
        raise ValueError("用法: container-install.py <recipe.json> [result.json] [mode] [target_id]")
    recipe_path, result_path, mode, target_id = _parse_cli(argv)
    recipe = load_recipe(recipe_path)
    if mode == "uninstall":
        recipe["id"] = target_id or recipe.get("id")
        if not recipe["id"]:
            raise RuntimeError("uninstall 模式缺少目标应用 id")
        engine = Engine(recipe, result_path)
        out = engine.uninstall()
    else:
        engine = Engine(recipe, result_path)
        out = engine.install()
    print(json.dumps(out, ensure_ascii=False), flush=True)
    return 0 if out.get("ok") is True else 1


def _write_error_result(argv, exc):
    recipe_path, result_path, mode, target_id = _parse_cli(argv)
    recipe = {}
    try:
        if recipe_path:
            recipe = load_recipe(recipe_path)
    except Exception:
        pass
    rid = (target_id if mode == "uninstall" and target_id else None) or recipe.get("id") or "unknown"
    if not result_path:
        result_path = "/mnt/egbox/tmp/result-%s.json" % rid
    out = {
        "ok": False,
        "id": rid,
        "version": "",
        "bins": {},
        "installDir": "",
        "message": "",
        "error": "%s: %s" % (type(exc).__name__, exc),
        "traceback": traceback.format_exc()[-3000:],
    }
    try:
        os.makedirs(os.path.dirname(os.path.abspath(result_path)), exist_ok=True)
        tmp = "%s.tmp-%d" % (result_path, os.getpid())
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(out, f, ensure_ascii=False, indent=2)
        os.replace(tmp, result_path)
    except Exception:
        pass
    traceback.print_exc()
    print(json.dumps(out, ensure_ascii=False), flush=True)
    return out


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv))
    except SystemExit:
        raise
    except Exception as e:
        _write_error_result(sys.argv, e)
        sys.exit(1)
