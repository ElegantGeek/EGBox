#!/usr/bin/env python3
# validate_catalog.py — 校验 EGBox catalog.json 结构与 recipe 字段完整性。
# 用法：python3 validate_catalog.py [catalog.json]
# 退出码：0=通过；1=有错误。
import json
import os
import sys

ALLOWED_TYPES = {
    "npm-global", "npm-tarball", "pipx", "pip", "apt",
    "curl-sh", "binary", "git", "custom",
}
ALLOWED_RUNTIMES = {"node", "python", "native", "qemu-x64", "script"}
ALLOWED_LOGIN = {"qr", "terminal", "url", "none"}

# 各类型必填字段（支持顶层或 source.* 两种布局，校验逻辑见 _check_required）
REQUIRED_BY_TYPE = {
    "npm-global": ["pkg"],
    "npm-tarball": ["pkg"],
    "pipx": ["pkg"],
    "pip": ["pkg"],
    "apt": ["pkg"],
    "curl-sh": ["url|scriptUrl"],
    "binary": ["urlTemplate|url"],
    "git": ["repo"],
    "custom": ["installCmd"],
}


def dig(obj, dotted):
    cur = obj
    for part in dotted.split("."):
        if not isinstance(cur, dict) or part not in cur:
            return None
        cur = cur[part]
    return cur


def opt_field(app, key):
    """与安装器 Engine._opt 对齐：顶层非空优先，其次 source[key] 非空。"""
    v = app.get(key)
    if v is None or v == "":
        src = app.get("source")
        if isinstance(src, dict):
            sv = src.get(key)
            if sv is not None and sv != "":
                return sv
    return v


def _looks_like_url_or_path(u):
    return isinstance(u, str) and ("://" in u or u.startswith("/"))


def validate(catalog):
    errors, warnings = [], []
    if not isinstance(catalog, dict):
        return ["catalog 根节点必须是对象"], warnings
    if catalog.get("schema") != 1:
        errors.append("schema 必须为 1")
    apps = catalog.get("apps")
    if not isinstance(apps, list) or not apps:
        errors.append("apps 必须为非空数组")
        return errors, warnings

    seen = set()
    for i, app in enumerate(apps):
        prefix = "apps[%d]" % i
        if not isinstance(app, dict):
            errors.append("%s 不是对象" % prefix)
            continue
        aid = app.get("id")
        if not aid:
            errors.append("%s 缺少 id" % prefix)
        elif aid in seen:
            errors.append("%s id 重复: %s" % (prefix, aid))
        else:
            seen.add(aid)
        for f in ("name", "type", "runtime"):
            if not app.get(f):
                errors.append("%s 缺少字段 %s" % (prefix, f))
        t = app.get("type")
        if t and t not in ALLOWED_TYPES:
            errors.append("%s 未知 type: %s" % (prefix, t))
        rt = app.get("runtime")
        if rt and rt not in ALLOWED_RUNTIMES:
            errors.append("%s 未知 runtime: %s" % (prefix, rt))
        bins = app.get("bins")
        if bins is not None and not isinstance(bins, list):
            errors.append("%s bins 必须为数组" % prefix)
        login = app.get("login") or {}
        if not isinstance(login, dict):
            errors.append("%s login 必须为对象" % prefix)
        elif login.get("type") and login["type"] not in ALLOWED_LOGIN:
            errors.append("%s 未知 login.type: %s" % (prefix, login["type"]))
        for spec in REQUIRED_BY_TYPE.get(t or "", []):
            keys = spec.split("|")
            val = next((opt_field(app, k) for k in keys if opt_field(app, k) not in (None, "")), None)
            if val is None:
                label = " 或 ".join(keys)
                errors.append("%s (%s) 缺少必填字段 %s（顶层或 source 下均可）" % (prefix, t, label))
        if t == "curl-sh":
            u = opt_field(app, "url") or opt_field(app, "scriptUrl")
            if u and not _looks_like_url_or_path(u):
                errors.append("%s (curl-sh) url 不是合法 URL 或路径: %r" % (prefix, u))
        elif t == "binary":
            u = opt_field(app, "urlTemplate") or opt_field(app, "url")
            if u and not _looks_like_url_or_path(u):
                errors.append("%s (binary) urlTemplate/url 不是合法 URL: %r" % (prefix, u))
        if t in ("curl-sh", "binary") and (not isinstance(bins, list) or not bins):
            errors.append("%s (%s) 缺少非空 bins 数组（用于链接可执行入口）" % (prefix, t))
        # 可选字段类型校验（不破坏原有必填规则）
        opt_type_checks = {
            "archMap": dict, "args": list, "pipArgs": list, "env": dict,
        }
        for k, typ in opt_type_checks.items():
            if app.get(k) is not None and not isinstance(app.get(k), typ):
                errors.append("%s 字段 %s 必须为 %s" % (prefix, k, typ.__name__))
        for k in ("binPath", "tag", "strip", "sha256", "installDir", "binDir", "version"):
            v = app.get(k)
            if v is not None and not isinstance(v, (str, int)):
                errors.append("%s 字段 %s 必须为字符串或数字" % (prefix, k))
        if t == "binary":
            tpl = opt_field(app, "urlTemplate") or opt_field(app, "url")
            if tpl is not None and not isinstance(tpl, str):
                errors.append("%s (binary) urlTemplate/url 必须为字符串" % prefix)
        src = app.get("source")
        if src is not None and not isinstance(src, dict):
            errors.append("%s source 必须为对象" % prefix)
        if app.get("verified") not in (True, False, "partial", None):
            warnings.append("%s verified 取值非常规: %s" % (prefix, app.get("verified")))
    return errors, warnings


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    default = os.path.join(here, "..", "egbox-core", "src", "main", "assets", "catalog.json")
    path = sys.argv[1] if len(sys.argv) > 1 else default
    with open(path, "r", encoding="utf-8") as f:
        catalog = json.load(f)
    errors, warnings = validate(catalog)
    for w in warnings:
        print("WARN:", w)
    if errors:
        for e in errors:
            print("ERROR:", e)
        print("校验失败: %d 个错误" % len(errors))
        return 1
    print("校验通过: %d 个配方" % len(catalog["apps"]))
    return 0


if __name__ == "__main__":
    sys.exit(main())
