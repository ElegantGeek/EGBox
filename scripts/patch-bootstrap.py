#!/usr/bin/env python3
"""Patch the official Termux aarch64 bootstrap so it targets eg.box.app.

The official bootstrap hardcodes /data/data/com.termux in ~624 files (ELF
RUNPATH, shebangs, SYMLINKS.txt, scripts). Both "com.termux" and "eg.box.app"
are 10 ASCII bytes, so a byte-level replace is length-preserving and safe for
binaries as well as text.

Usage:
  python3 scripts/patch-bootstrap.py [--input <official.zip>] [--output <out.zip>]

If --input is missing, the official zip is downloaded from GitHub (version
pinned below). Prints the SHA-256 of the produced zip.
"""
import argparse
import hashlib
import io
import os
import sys
import urllib.request
import zipfile

OLD = b"com.termux"
NEW = b"eg.box.app"
BOOTSTRAP_VERSION = "2026.02.12-r1%2Bapt.android-7"
DEFAULT_URL = (
    "https://github.com/termux/termux-packages/releases/download/"
    f"bootstrap-{BOOTSTRAP_VERSION}/bootstrap-aarch64.zip"
)
OFFICIAL_SHA256 = "ea2aeba8819e517db711f8c32369e89e7c52cee73e07930ff91185e1ab93f4f3"
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEFAULT_OUTPUT = os.path.join(ROOT, "app", "src", "main", "cpp", "bootstrap-aarch64.zip")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--input", default=None, help="official bootstrap-aarch64.zip")
    ap.add_argument("--output", default=DEFAULT_OUTPUT)
    ap.add_argument("--download-to", default="/tmp/bootstrap-aarch64.zip")
    ap.add_argument("--allow-unverified-input", action="store_true",
                    help="Skip official SHA-256 verification for --input (debug only)")
    args = ap.parse_args()

    src = args.input
    if not src:
        src = args.download_to
        if not os.path.exists(src):
            print(f"downloading {DEFAULT_URL} -> {src}")
            urllib.request.urlretrieve(DEFAULT_URL, src)
    with open(src, "rb") as f:
        raw = f.read()
    digest = hashlib.sha256(raw).hexdigest()
    if digest != OFFICIAL_SHA256 and not args.allow_unverified_input:
        raise SystemExit(f"unexpected official zip sha256: {digest} (expected {OFFICIAL_SHA256})")
    else:
        print(f"input: {src} sha256={digest}")

    os.makedirs(os.path.dirname(args.output), exist_ok=True)
    total_files = 0
    replaced_files = 0
    replaced_bytes = 0
    with zipfile.ZipFile(io.BytesIO(raw), "r") as zin, zipfile.ZipFile(
        args.output, "w"
    ) as zout:
        for info in zin.infolist():
            data = zin.read(info.filename)
            total_files += 1
            count = data.count(OLD)
            if count:
                replaced_files += 1
                replaced_bytes += count
                data = data.replace(OLD, NEW)
            new_info = zipfile.ZipInfo(info.filename, date_time=info.date_time)
            new_info.external_attr = info.external_attr
            new_info.internal_attr = info.internal_attr
            new_info.create_system = info.create_system
            new_info.compress_type = zipfile.ZIP_STORED if info.is_dir() else zipfile.ZIP_DEFLATED
            zout.writestr(new_info, data)

    with open(args.output, "rb") as f:
        out_raw = f.read()
    out_hash = hashlib.sha256(out_raw).hexdigest()
    print(
        f"output: {args.output}\nentries={total_files} patched_entries={replaced_files} "
        f"replaced_occurrences={replaced_bytes} size={len(out_raw)} sha256={out_hash}"
    )
    # sanity: remaining references in the patched archive
    with zipfile.ZipFile(args.output) as z:
        left = sum(z.read(i.filename).count(OLD) for i in z.infolist())
    print(f"remaining 'com.termux' occurrences: {left}")
    return 0


if __name__ == "__main__":
    sys.exit(main())