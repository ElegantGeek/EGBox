#!/usr/bin/env python3
# container-install.py — EGBox 通用 CLI 安装引擎（在 Debian proot 容器内运行）。
# 用法：
#   container-install.py <recipe.json> [result.json]            # 安装/更新
#   container-install.py <recipe.json> uninstall <id>            # 卸载
#
# recipe 类型（type）：npm-global / npm-tarball / pipx / pip / apt /
#                       curl-sh / binary / git / custom
# 结果 JSON：{"ok":bool,"id","version","bins":{name:path},"installDir","message","error"}
import json
import os
import shutil
import subprocess
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import eg_qemu_compat

APPS_DIR = "/opt/egbox/apps"
NPM_PREFIX = "/opt/egbox-npm"
USR_BIN = "/usr/local/bin"
TMP_ROOT = "/tmp/egbox-install"

DEFAULT_REGISTRY = "https://registry.npmmirror.com"
FALLBACK_REGISTRY = "https://registry.npmjs.org"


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
            "命令退出码 %d: %s\n%s" % (proc.returncode, cmd, (proc.stderr or "")[-800:])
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
            last = (e.stderr or "")[-400:]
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
    env["PATH"] = "/opt/egnode/bin:/opt/egbox-npm/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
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
        self.version = recipe.get("version") or ""
        os.makedirs(APPS_DIR, exist_ok=True)
        os.makedirs(os.path.join(APPS_DIR, self.id), exist_ok=True)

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
        os.makedirs(os.path.dirname(self.result_path), exist_ok=True)
        with open(self.result_path, "w", encoding="utf-8") as f:
            json.dump(out, f, ensure_ascii=False, indent=2)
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
        }
        if extra:
            meta.update(extra)
        with open(self.meta_path(), "w", encoding="utf-8") as f:
            json.dump(meta, f, ensure_ascii=False, indent=2)

    # ---------- 包装器 ----------
    def link_bin(self, name, target):
        """在 /usr/local/bin 下建包装（符号链接或包装脚本）。"""
        link = os.path.join(USR_BIN, name)
        if os.path.lexists(link):
            os.remove(link)
        os.symlink(target, link)
        self.bins[name] = link

    def write_wrapper(self, name, lines):
        link = os.path.join(USR_BIN, name)
        if os.path.lexists(link):
            os.remove(link)
        with open(link, "w", encoding="utf-8") as f:
            f.write("#!/usr/bin/env bash\nset -u\n" + "\n".join(lines) + "\n")
        os.chmod(link, 0o755)
        self.bins[name] = link

    # ---------- 校验 ----------
    def verify(self):
        vcmd = self.r.get("versionCmd")
        if not vcmd:
            return
        rc, out, err = run(vcmd, env=self.env, shell=True, check=False)
        if rc != 0:
            raise RuntimeError("versionCmd 校验失败: %s\n%s" % (vcmd, err[-400:]))
        log("versionCmd 校验通过: %s" % out.strip().splitlines()[0] if out.strip() else "ok")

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
        try:
            handlers[t]()
            self.verify()
            self.write_meta()
        except Exception as e:
            self.cleanup_staging()
            raise e
        return self.write_result(True, message="已安装 %s" % self.r.get("name", self.id))

    def cleanup_staging(self):
        if os.path.isdir(TMP_ROOT):
            shutil.rmtree(TMP_ROOT, ignore_errors=True)

    # ---------- npm-global ----------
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
        run(["tar", "-xzf", asset, "-C", stage])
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
        qemu = "/usr/bin/qemu-x86_64-static"
        if not os.path.exists("/lib64/ld-linux-x86-64.so.2"):
            raise RuntimeError("缺少 x86_64 运行库（/lib64/ld-linux-x86-64.so.2），请重新初始化容器或安装 libc6:amd64 / libgnutls30:amd64 / libgcrypt20:amd64")
        eg_qemu_compat.ensure_shim()
        ok, detail = eg_qemu_compat.ensure_amd64_deps()
        if not ok:
            raise RuntimeError("x86_64 网络库安装失败: %s" % detail)
        binary = os.path.join(self.install_dir, "doubao")
        self.write_wrapper(bin_name, eg_qemu_compat.doubao_wrapper_lines(self.install_dir, binary))
        # 兼容原名入口
        if bin_name != "doubao":
            self.write_wrapper("doubao", eg_qemu_compat.doubao_wrapper_lines(self.install_dir, binary))
        shutil.rmtree(tmp, ignore_errors=True)

    # ---------- pipx ----------
    def install_pipx(self):
        pkg = self.r["pkg"]
        args = self.r.get("pipArgs") or []
        log("pipx 安装 %s" % pkg)
        run(["pipx", "install"] + args + [pkg], env=self.env)
        self.install_dir = os.path.join(APPS_DIR, self.id)
        for name in self.r.get("bins") or []:
            self.link_bin(name, os.path.join("/root/.local/bin", name))

    # ---------- pip ----------
    def install_pip(self):
        pkg = self.r["pkg"]
        log("pip 安装 %s" % pkg)
        run([sys.executable, "-m", "pip", "install", "--break-system-packages", pkg], env=self.env)
        self.install_dir = os.path.join(APPS_DIR, self.id)
        for name in self.r.get("bins") or []:
            self.link_bin(name, os.path.join("/usr/local/bin", name))

    # ---------- apt ----------
    def install_apt(self):
        pkg = self.r["pkg"]
        log("apt 安装 %s" % pkg)
        self.env["DEBIAN_FRONTEND"] = "noninteractive"
        run(["apt-get", "update", "-y"], env=self.env)
        run(["apt-get", "install", "-y", pkg], env=self.env)
        self.install_dir = os.path.join(APPS_DIR, self.id)
        for name in self.r.get("bins") or []:
            self.link_bin(name, os.path.join("/usr/bin", name))

    # ---------- curl-sh ----------
    def install_curl_sh(self):
        url = self.r.get("url") or self.r.get("scriptUrl")
        if not url:
            raise RuntimeError("curl-sh 类型缺少 url")
        tmp = tempfile.mkdtemp(prefix="egbox-curlsh-", dir="/tmp")
        script = os.path.join(tmp, "install.sh")
        download(url, script, timeout=120)
        os.chmod(script, 0o755)
        args = self.r.get("args") or []
        log("执行官方安装脚本: %s %s" % (url, " ".join(args)))
        run(["bash", script] + args, env=self.env, timeout=900)
        self.install_dir = os.path.join(APPS_DIR, self.id)
        for name in self.r.get("bins") or []:
            candidates = [
                os.path.join("/usr/local/bin", name),
                os.path.join("/root/.local/bin", name),
                os.path.join("/opt/egbox/bun/bin", name),
                os.path.join("/opt/egbox-npm/bin", name),
            ]
            target = next((c for c in candidates if os.path.exists(c)), None)
            if target:
                self.link_bin(name, target)
            else:
                self.bins[name] = name
        shutil.rmtree(tmp, ignore_errors=True)

    # ---------- binary ----------
    def install_binary(self):
        version = self.version or "latest"
        url = self.r["urlTemplate"]
        url = (url.replace("{{version}}", version)
                  .replace("{{arch}}", "arm64")
                  .replace("{{os}}", "linux"))
        log("下载二进制: %s" % url)
        tmp = tempfile.mkdtemp(prefix="egbox-bin-", dir="/tmp")
        asset = os.path.join(tmp, "asset")
        download(url, asset, timeout=600)

        sha = self.r.get("sha256")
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
        if archive:
            stage = os.path.join(tmp, "stage")
            os.makedirs(stage)
            if archive == ".zip":
                run(["unzip", "-o", asset, "-d", stage])
            else:
                run(["tar", "-xf", asset, "-C", stage])
            strip = int(self.r.get("strip", 1))
            entries = os.listdir(stage)
            if strip > 0 and len(entries) == 1:
                src = os.path.join(stage, entries[0])
            else:
                src = stage
            bin_path = self.r.get("binPath")
            if bin_path:
                src = os.path.join(src, bin_path)
            shutil.copy(src, self.install_dir) if os.path.isfile(src) else shutil.copytree(
                src, self.install_dir, dirs_exist_ok=True)
        else:
            shutil.copy(asset, os.path.join(self.install_dir, self.r.get("binPath") or self.r["bins"][0]))

        for name in self.r.get("bins") or []:
            bin_path = os.path.join(self.install_dir, self.r.get("binPath") or name)
            if os.path.isfile(bin_path):
                os.chmod(bin_path, 0o755)
            self.link_bin(name, bin_path)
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
    def uninstall(self):
        meta = self.read_meta()
        pkg = meta.get("pkg") or self.r.get("pkg")
        t = meta.get("type") or self.r.get("type")
        # 反向卸载
        try:
            if t == "npm-global" and pkg:
                run(["npm", "uninstall", "-g", "--prefix", NPM_PREFIX, pkg], env=self.env, check=False)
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

        for name in (meta.get("bins") or {}):
            link = os.path.join(USR_BIN, name)
            if os.path.lexists(link):
                os.remove(link)
        app_dir = os.path.join(APPS_DIR, self.id)
        if os.path.isdir(app_dir):
            shutil.rmtree(app_dir)
        return self.write_result(True, message="已卸载 %s" % self.r.get("name", self.id))


def main(argv):
    recipe_path = argv[1]
    result_path = argv[2] if len(argv) > 2 else None
    mode = argv[3] if len(argv) > 3 else "install"
    target_id = argv[4] if len(argv) > 4 else None

    recipe = load_recipe(recipe_path)
    if mode == "uninstall":
        recipe["id"] = target_id or recipe.get("id")
        engine = Engine(recipe, result_path)
        out = engine.uninstall()
    else:
        engine = Engine(recipe, result_path)
        out = engine.install()
    print(json.dumps(out, ensure_ascii=False))
    return 0 if out["ok"] else 1


def _write_error_result(argv, exc):
    import traceback
    recipe_path = argv[1] if len(argv) > 1 else ""
    result_path = argv[2] if len(argv) > 2 and argv[2] else None
    mode = argv[3] if len(argv) > 3 else "install"
    target_id = argv[4] if len(argv) > 4 else None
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
        "traceback": traceback.format_exc()[-2000:],
    }
    try:
        os.makedirs(os.path.dirname(result_path), exist_ok=True)
        with open(result_path, "w", encoding="utf-8") as f:
            json.dump(out, f, ensure_ascii=False, indent=2)
    except Exception:
        pass
    return out


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv))
    except SystemExit:
        raise
    except Exception as e:
        _write_error_result(sys.argv, e)
        traceback = __import__("traceback")
        traceback.print_exc()
        sys.exit(1)
