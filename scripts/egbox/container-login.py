#!/usr/bin/env python3
# container-login.py — 应用登录流程（在 Debian proot 容器内运行）。
# 用法：container-login.py <recipe.json>
# login.type:
#   qr        — 豆包 CLI 二维码登录（官方 doubao login --qr=png，前端会自动拉起 backend）
#   terminal  — 输出在终端执行的登录命令（login.cmd）
#   url       — 输出登录 URL（login.url）
# 结果 JSON：{"ok":bool,"pending":bool,"id","qrPath":"","message":"","error":"","logTail":""}
# 每次登录尝试拥有独立 workDir 与世代号 _gen；一旦世代过期（用户点了重新获取），
# 脚本会立刻终止自己的子进程并退出，绝不覆盖新一轮登录的结果。
import json
import os
import re
import signal
import shutil
import subprocess
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import eg_qemu_compat

APPS_DIR = "/opt/egbox/apps"
PRIVATE_TMP = "/mnt/egbox/tmp"
CURRENT_DIR = "/mnt/egbox/tmp"


def load_recipe(path):
    with open(path, "r", encoding="utf-8") as f:
        return json.load(f)


def read_meta(app_id):
    p = os.path.join(APPS_DIR, app_id, "meta.json")
    if os.path.exists(p):
        with open(p, encoding="utf-8") as f:
            return json.load(f)
    return {}


def tail_text(path, limit=12000):
    try:
        with open(path, "rb") as f:
            f.seek(0, os.SEEK_END)
            size = f.tell()
            f.seek(max(0, size - limit), os.SEEK_SET)
            return f.read().decode("utf-8", "replace")
    except Exception:
        return ""


def extract_error(text, rc=0, default=""):
    lines = [ln.strip() for ln in (text or "").splitlines() if ln.strip()]
    lines = [ln for ln in lines if not ln.startswith("QR_IMAGE=")]
    keys = ("auth_unavailable", "login_required", "invalid_arguments", "error", "failed",
            "失败", "错误", "无法", "超时", "未登录", "unavailable")
    for ln in reversed(lines):
        low = ln.lower()
        if any(k.lower() in low for k in keys):
            return ln[:220]
    if lines:
        return lines[-1][:220]
    return default or ("登录进程异常退出（rc=%s）" % rc)


def find_qr_path(text):
    for ln in (text or "").splitlines():
        ln = ln.strip()
        if ln.startswith("QR_IMAGE="):
            p = ln.split("=", 1)[1].strip().strip('"').strip("'")
            if p and os.path.isfile(p):
                return p
    m = re.findall(r"(/[^\s'\"]+\.png)", text or "")
    for p in reversed(m):
        if os.path.isfile(p):
            return p
    return ""


class Login:
    def __init__(self, recipe):
        self.r = recipe
        self.id = recipe["id"]
        self.login = recipe.get("login") or {}
        self.gen = recipe.get("_gen")
        self.work_dir = recipe.get("_workDir") or PRIVATE_TMP
        self.result_path = os.path.join(self.work_dir, "result.json")
        os.makedirs(self.work_dir, exist_ok=True)

    def is_current(self):
        if self.gen is None:
            return True
        try:
            with open(os.path.join(CURRENT_DIR, "login-current-%s.txt" % self.id), encoding="utf-8") as f:
                return f.read().strip() == str(self.gen)
        except Exception:
            return True

    def write_result(self, ok, pending=False, message="", error="", qr_path="", log_tail=""):
        out = {
            "ok": ok,
            "pending": pending,
            "id": self.id,
            "qrPath": qr_path,
            "message": message,
            "error": error,
            "logTail": log_tail,
        }
        os.makedirs(os.path.dirname(self.result_path), exist_ok=True)
        tmp = self.result_path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(out, f, ensure_ascii=False, indent=2)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, self.result_path)
        print(json.dumps(out, ensure_ascii=False), flush=True)
        return out

    def kill_child(self, proc):
        if proc is None:
            return
        try:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=3)
                except Exception:
                    proc.kill()
        except Exception:
            pass

    @staticmethod
    def is_expired_tail(text):
        t = text or ""
        low = t.lower()
        return ("二维码已过期" in t) or ("expired" in low and ("qr" in low or "auth" in low))

    @staticmethod
    def friendly_error(raw, rc=0):
        t = (raw or "").strip()
        low = t.lower()
        if "二维码已过期" in t or ("expired" in low and "qr" in low):
            return "二维码已过期，请点击「重新获取」"
        if "auth_unavailable" in low:
            return "登录授权服务暂不可用或二维码已过期，请点「重新获取」重试"
        if "service_unavailable" in low:
            return "登录后台服务启动异常，请点击「重新获取」重试"
        return t or ("登录未完成（退出码 %s），请点击「重新获取」重试" % rc)

    def auth_confirmed(self, cmd_base, env, install_dir):
        try:
            chk = subprocess.run(
                cmd_base + ["auth", "status"],
                env=env, cwd=install_dir, stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=40,
            )
            raw = chk.stdout or b""
            out = raw.decode("utf-8", "replace") if isinstance(raw, bytes) else str(raw)
            low = out.lower()
            if "未登录" in out or "login_required" in low or "not logged" in low:
                return False
            return chk.returncode == 0 or "已登录" in out or "logged in" in low
        except Exception:
            return False

    def qr(self):
        meta = read_meta(self.id)
        install_dir = meta.get("installDir")
        if not install_dir or not os.path.isdir(install_dir):
            return self.write_result(False, error="应用未安装（installDir 缺失）")
        binary = os.path.join(install_dir, "doubao")
        if not os.path.isfile(binary):
            return self.write_result(False, error="未找到可执行文件: %s" % binary)

        try:
            eg_qemu_compat.ensure_doubao_runtime(
                install_dir, bin_name="dcli",
                progress=lambda msg: self.write_result(False, message=msg),
            )
        except Exception as e:
            return self.write_result(False, error="运行环境适配失败：%s" % e)

        qemu = eg_qemu_compat.QEMU_BIN
        wrapper = "/usr/local/bin/doubao"
        if os.path.isfile(wrapper) and os.access(wrapper, os.X_OK):
            cmd = [wrapper, "login", "--qr=png"]
        else:
            cmd = [qemu, binary, "login", "--qr=png"]

        env = dict(os.environ)
        env["HOME"] = "/root"
        env["TMPDIR"] = "/tmp"
        env["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:" + env.get("PATH", "")
        prev_ld = env.get("LD_LIBRARY_PATH", "")
        env["LD_LIBRARY_PATH"] = install_dir + (":" + prev_ld if prev_ld else "")
        if cmd[0] == qemu and os.path.isfile(eg_qemu_compat.SHIM_DST):
            env["LD_PRELOAD"] = eg_qemu_compat.SHIM_DST
            env["EG_QEMU_BIN"] = qemu
            env["EG_QEMU_TARGET_EXE"] = binary

        cmd_base = [wrapper] if cmd[0] == wrapper else [qemu, binary]
        overall_start = time.time()
        overall_deadline = overall_start + 360  # 总预算 6 分钟（小于 Kotlin 8 分钟超时）
        max_qr_rounds = 6
        qr_count = 0
        service_retries = 0
        prev_qr_file = ""
        last_msg = "请用豆包 App 扫码并在手机上确认（约 60 秒有效）"
        proc = None
        log_fh = None

        try:
            while True:
                if not self.is_current():
                    return {"ok": False, "cancelled": True}
                if time.time() > overall_deadline or qr_count >= max_qr_rounds:
                    err = "二维码多次过期未完成登录，请点击「重新获取」"
                    return self.write_result(False, error=err, log_tail="等待扫码超时")

                attempt = qr_count + 1
                if qr_count == 0:
                    init_msg = "登录服务正在启动，正在请求二维码…（已等待 0 秒）"
                elif service_retries > 0 and attempt == qr_count + 1:
                    init_msg = "登录服务响应异常，正在自动重试…"
                else:
                    init_msg = "二维码已过期，正在自动换新二维码…"
                # qrPath 置空并确保 error 为空，让弹窗显示干净的加载提示而非旧图或红字
                self.write_result(False, pending=False, qr_path="", message=init_msg, error="")

                log_path = os.path.join(self.work_dir, "login-r%d.log" % attempt)
                qr_dst = os.path.join(self.work_dir, "qrcode-%s-r%d.png" % (self.id, attempt))
                for p in (log_path, qr_dst):
                    try:
                        if os.path.exists(p):
                            os.remove(p)
                    except Exception:
                        pass

                # 非首轮重启前稍等，确保上一轮后台服务已完全退出并释放 socket / monitor 锁
                if time.time() - overall_start > 0.5 and (qr_count > 0 or service_retries > 0):
                    time.sleep(2.0)
                if not self.is_current():
                    return {"ok": False, "cancelled": True}

                log_fh = open(log_path, "w")
                try:
                    proc = subprocess.Popen(
                        cmd, env=env, cwd=install_dir,
                        stdin=subprocess.DEVNULL, stdout=log_fh, stderr=subprocess.STDOUT,
                    )
                except Exception as e:
                    log_fh.close()
                    log_fh = None
                    return self.write_result(False, error="启动登录进程失败: %s" % e)

                started = time.time()
                last_progress = started
                qr_src = ""
                transient_retry = False
                while time.time() - started < 90:
                    if not self.is_current():
                        self.kill_child(proc)
                        return {"ok": False, "cancelled": True}
                    text = tail_text(log_path, 40000)
                    qr_src = find_qr_path(text)
                    if qr_src:
                        break
                    rc = proc.poll()
                    if rc is not None:
                        log_fh.flush()
                        time.sleep(0.2)
                        text = tail_text(log_path, 40000)
                        qr_src = find_qr_path(text)
                        if qr_src:
                            break
                        if rc == 0 and ("已登录" in text or "登录成功" in text or self.auth_confirmed(cmd_base, env, install_dir)):
                            log_fh.close()
                            log_fh = None
                            return self.write_result(True, pending=False, message="当前已登录，无需重复扫码")
                        low = text.lower()
                        transient = ("service_unavailable" in low or "共享服务" in text or "timeout" in low or "超时" in text)
                        if transient and service_retries < 3:
                            service_retries += 1
                            self.kill_child(proc)
                            log_fh.close()
                            log_fh = None
                            time.sleep(2)
                            transient_retry = True
                            break
                        log_fh.close()
                        log_fh = None
                        return self.write_result(
                            False, error=self.friendly_error(extract_error(text, rc), rc),
                            log_tail=text[-1200:],
                        )
                    now = time.time()
                    if now - last_progress >= 8:
                        last_progress = now
                        self.write_result(
                            False, pending=False, qr_path="",
                            message="正在生成登录二维码…（已等待 %d 秒）" % int(now - started),
                        )
                    time.sleep(1.0)

                if transient_retry:
                    continue

                # 正常启动后超时未出码且进程仍活着：杀掉并按瞬态错误自动重试
                if not qr_src and proc.poll() is None:
                    self.kill_child(proc)
                    log_fh.close()
                    log_fh = None
                    if service_retries < 3:
                        service_retries += 1
                        continue
                    return self.write_result(False, error="二维码生成超时：网络或服务响应超时，请点击「重新获取」重试")

                if not qr_src:
                    # 上面瞬态重试已 continue；到这里兜底退出
                    log_fh.close()
                    log_fh = None
                    return self.write_result(False, error="二维码生成超时，请点击「重新获取」重试")

                # 拿到新二维码：用独立新文件名复制，确保 Compose 重新加载图片
                tmp_qr = qr_dst + ".tmp"
                shutil.copyfile(qr_src, tmp_qr)
                os.replace(tmp_qr, qr_dst)
                if prev_qr_file and prev_qr_file != qr_dst and os.path.exists(prev_qr_file):
                    try:
                        os.remove(prev_qr_file)
                    except Exception:
                        pass
                prev_qr_file = qr_dst
                qr_count += 1
                if qr_count == 1:
                    last_msg = "请用豆包 App 扫码并在手机上确认（约 60 秒有效）"
                else:
                    last_msg = "二维码已自动换新，请尽快扫码确认（约 60 秒有效）"
                service_retries = 0
                self.write_result(
                    False, pending=True, qr_path=qr_dst,
                    message=last_msg, error="", log_tail="二维码已生成",
                )

                qr_shown_at = time.time()
                timed_out = False
                while time.time() - qr_shown_at < 66:
                    if not self.is_current():
                        self.kill_child(proc)
                        return {"ok": False, "cancelled": True}
                    if proc.poll() is not None:
                        break
                    time.sleep(0.5)
                else:
                    timed_out = True

                rc = proc.poll()
                if timed_out or rc is None:
                    self.kill_child(proc)
                    rc = 124
                try:
                    log_fh.close()
                except Exception:
                    pass
                log_fh = None
                time.sleep(0.2)
                tail = tail_text(log_path, 20000)

                if "登录成功" in tail or (rc == 0 and self.auth_confirmed(cmd_base, env, install_dir)):
                    return self.write_result(
                        True, pending=False, qr_path=qr_dst,
                        message="登录成功", log_tail="扫码确认完成",
                    )

                expired = timed_out or self.is_expired_tail(tail)
                if expired:
                    # 外层循环会用 qr_count+1 新文件名自动生成新二维码
                    continue

                low = tail.lower()
                if ("service_unavailable" in low or "共享服务" in tail) and service_retries < 3:
                    service_retries += 1
                    continue

                raw_err = extract_error(tail, rc, default="登录未完成，请点击「重新获取」")
                return self.write_result(
                    False, pending=False, qr_path="",
                    error=self.friendly_error(raw_err, rc), log_tail=tail[-1200:],
                )
        finally:
            try:
                if proc is not None and proc.poll() is None:
                    self.kill_child(proc)
            except Exception:
                pass
            try:
                if log_fh is not None:
                    log_fh.close()
            except Exception:
                pass

    def terminal(self):
        cmd = self.login.get("cmd") or ""
        return self.write_result(True, pending=False, message="请在终端执行: %s" % cmd)

    def url(self):
        url = self.login.get("url") or self.login.get("cmd") or ""
        return self.write_result(True, pending=False, message=url)


def _sig_exit(signum, frame):
    raise SystemExit(0)


def main(argv):
    try:
        signal.signal(signal.SIGTERM, _sig_exit)
        signal.signal(signal.SIGINT, _sig_exit)
    except Exception:
        pass
    recipe = None
    try:
        recipe = load_recipe(argv[1])
        kind = (recipe.get("login") or {}).get("type", "terminal")
        handler = {"qr": Login.qr, "terminal": Login.terminal, "url": Login.url}.get(kind, Login.terminal)
        out = handler(Login(recipe))
    except Exception as e:
        if recipe is not None:
            try:
                out = Login(recipe).write_result(False, error="登录流程异常: %s" % e)
            except Exception:
                out = {"ok": False}
        else:
            print("登录流程异常: %s" % e, flush=True)
            out = {"ok": False}
    if out.get("cancelled"):
        return 0
    return 0 if out["ok"] else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
