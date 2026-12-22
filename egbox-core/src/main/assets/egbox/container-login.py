#!/usr/bin/env python3
# container-login.py — 应用登录流程（在 Debian proot 容器内运行）。
# 用法：container-login.py <recipe.json>
# login.type:
#   qr        — 豆包 CLI 二维码登录（移植自 phone qr-once.sh：service 预启动 + login --qr=png）
#   terminal  — 输出在终端执行的登录命令（login.cmd）
#   url       — 输出登录 URL（login.url）
# 结果 JSON：{"ok":bool,"id","qrPath":"","message":"","error":"","logTail":""}
import json
import os
import subprocess
import sys
import time

APPS_DIR = "/opt/egbox/apps"
TMP = "/tmp"


def load_recipe(path):
    with open(path, "r", encoding="utf-8") as f:
        return json.load(f)


def read_meta(app_id):
    p = os.path.join(APPS_DIR, app_id, "meta.json")
    if os.path.exists(p):
        with open(p, encoding="utf-8") as f:
            return json.load(f)
    return {}


def run(cmd, shell=False, check=False, timeout=70):
    return subprocess.run(
        cmd if shell else cmd, shell=shell, capture_output=True, text=True, timeout=timeout
    )


class Login:
    def __init__(self, recipe):
        self.r = recipe
        self.id = recipe["id"]
        self.login = recipe.get("login") or {}
        self.result_path = "/mnt/egbox/tmp/result-%s.json" % self.id

    def write_result(self, ok, message="", error="", qr_path="", log_tail=""):
        out = {"ok": ok, "id": self.id, "qrPath": qr_path,
               "message": message, "error": error, "logTail": log_tail}
        os.makedirs(os.path.dirname(self.result_path), exist_ok=True)
        with open(self.result_path, "w", encoding="utf-8") as f:
            json.dump(out, f, ensure_ascii=False, indent=2)
        print(json.dumps(out, ensure_ascii=False))
        return out

    def qr(self):
        meta = read_meta(self.id)
        install_dir = meta.get("installDir")
        if not install_dir or not os.path.isdir(install_dir):
            return self.write_result(False, error="应用未安装，无法发起登录")
        qemu = "/usr/bin/qemu-x86_64-static"
        binary = os.path.join(install_dir, "doubao")
        if not os.path.exists(binary):
            return self.write_result(False, error="未找到可执行文件: %s" % binary)

        # 清理旧 qemu 进程（同一时刻只保留一个 service）
        run(["pkill", "-9", "-f", "qemu-x86_64-static"], check=False)
        time.sleep(1)
        os.makedirs("/tmp/dcli-0", exist_ok=True)

        env = dict(os.environ)
        env["HOME"] = "/root"
        env["LD_LIBRARY_PATH"] = install_dir

        # 预启动 service，等待 js-service.sock
        svc_log = open("/tmp/svc-login.log", "w")
        subprocess.Popen([qemu, binary, "--type=service"], env=env,
                         stdout=svc_log, stderr=subprocess.STDOUT)
        sock = "/tmp/dcli-0/js-service.sock"
        for _ in range(300):
            if os.path.exists(sock):
                break
            time.sleep(0.1)
        else:
            tail = ""
            try:
                svc_log.close()
                with open("/tmp/svc-login.log", encoding="utf-8", errors="replace") as f:
                    tail = f.read()[-800:]
            except Exception:
                pass
            return self.write_result(False, error="service 启动超时", log_tail=tail)

        # 跑 login --qr=png，解析 QR_IMAGE= 路径
        out = open("/tmp/login.out", "w")
        err = open("/tmp/login.err", "w")
        proc = subprocess.Popen([qemu, binary, "login", "--qr=png"], env=env,
                                stdout=out, stderr=err)
        qr_path = ""
        for _ in range(30):
            time.sleep(1)
            try:
                with open("/tmp/login.out", encoding="utf-8", errors="replace") as f:
                    for line in f:
                        if line.startswith("QR_IMAGE="):
                            qr_path = line.strip().split("=", 1)[1]
            except Exception:
                pass
            if qr_path and os.path.exists(qr_path):
                break

        if not qr_path or not os.path.exists(qr_path):
            tail_err = ""
            try:
                err.close()
                with open("/tmp/login.err", encoding="utf-8", errors="replace") as f:
                    tail_err = f.read()[-400:]
            except Exception:
                pass
            return self.write_result(False, error="二维码生成失败: %s" % tail_err)

        # 唯一二维码文件：/sdcard/Pictures/qrcode_login.png；不可写则落容器内挂载目录
        targets = ["/sdcard/Pictures/qrcode_login.png",
                   "/mnt/egbox/qrcode_login.png",
                   "/root/.egbox/qrcode_login.png"]
        saved = ""
        for t in targets:
            try:
                os.makedirs(os.path.dirname(t), exist_ok=True)
                tmp = t + ".tmp"
                subprocess.run(["cp", qr_path, tmp], check=True)
                os.replace(tmp, t)
                saved = t
                break
            except Exception:
                continue

        proc.terminate()
        try:
            proc.wait(timeout=5)
        except Exception:
            proc.kill()
        return self.write_result(
            True, message="二维码已生成，60 秒内扫码确认", qr_path=saved,
            log_tail="二维码有效期约 60 秒，过期请重新发起登录")

    def terminal(self):
        cmd = self.login.get("cmd") or ""
        return self.write_result(True, message="请在终端执行: %s" % cmd)

    def url(self):
        url = self.login.get("url") or self.login.get("cmd") or ""
        return self.write_result(True, message=url)


def main(argv):
    recipe = load_recipe(argv[1])
    kind = (recipe.get("login") or {}).get("type", "terminal")
    handler = {"qr": Login.qr, "terminal": Login.terminal, "url": Login.url}.get(kind, Login.terminal)
    out = handler(Login(recipe))
    return 0 if out["ok"] else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
