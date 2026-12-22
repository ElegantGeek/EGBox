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

# 各类型必填字段
REQUIRED_BY_TYPE = {
    "npm-global": ["pkg"],
    "npm-tarball": ["pkg"],
    "pipx": ["pkg"],
    "pip": ["pkg"],
    "apt": ["pkg"],
    "curl-sh": ["source.url"],
    "binary": ["source.urlTemplate"],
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
        for field in REQUIRED_BY_TYPE.get(t or "", []):
            if dig(app, field) in (None, ""):
                errors.append("%s (%s) 缺少必填字段 %s" % (prefix, t, field))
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
