#!/usr/bin/env python3
"""OWC 安装器构建器（macOS .dmg + .pkg；.deb 委托 scripts/build-deb.py）。

方案（2026-12-26，发布前置 P0）
--------------------------------
不再使用旧的 jpackage app-image（dist/jpackage/OWC.app 是 2026-12-24 的旧树），而是直接从
当前发行树 `dist/owc-<version>/` 出发：

1. 干净 staging（/tmp，避开 iCloud FileProvider 的 FinderInfo/xattr）：
   - 过滤 iCloud 重名副本（`README 3.md`、`lib/foo 2.jar` 等）、`.DS_Store`、日志/PID/work/temp
     运行态、`conf/mgmt-users*` 与配置备份；
   - 权限规范化：目录 755、可执行文件 755、其它文件 644（原树部分是 600/711，系统级安装后
     非属主用户需要可读/可执行）。
2. 组装自包含的 `OWC.app`（shell 启动器 + 发行树 + 发行树内置的 macOS arm64 jlink runtime）：
   - `Contents/MacOS/OWC` → `Contents/app/bin/owc`（支持 run/start/stop/status/check/version/…）；
   - `Contents/Info.plist`（CFBundleIdentifier=com.openweb.owc；产品版本见 OWCProductVersion）；
   - ad-hoc 签名：`codesign --force --sign -`（仅签外层 bundle，保留 JDK 运行时的厂商签名；
     `codesign --verify --deep --strict` 通过）。**未做 Developer ID 签名 / 公证**。
3. `.dmg`：`hdiutil create`（UDZO/HFS+），含 OWC.app + Applications 软链 + README.txt；
   挂载后验证结构/可执行位/`--version`/codesign，再 detach。
4. `.pkg`：`pkgbuild` 组件包（payload：/Applications/OWC.app + /usr/local/bin/{owc,owc-cli}
   wrapper）+ `productbuild` 产品包；postinstall 将 app 数据目录（logs/work/temp/apps/conf）
   交给当前登录用户；`pkgutil --expand-full` + `lsbom` 验证 payload/BOM/脚本；可选
   `installer -pkg ... -target CurrentUserHomeDirectory` 非特权实装测试（装到 ~/Applications，
   测完清理；`--install-test` 开启）。
5. 冒烟（默认开启，`--skip-smoke` 关闭）：把 app 复制到 /tmp，改用动态空闲端口（默认
   HTTP 18080 段 / 管理面 19080 段，避免与正在运行的 8080/9080 冲突），`OWC start` →
   `/api/v1/health` 200 UP → 部署 examples/hello.war → `GET /hello/` 200 → `OWC stop`。
6. `dist/installers/SHA256SUMS` + `dist/installers/verify-macos.log`。

用法（项目根目录执行，可重复）：
    python3 scripts/build-installers.py                     # macOS: dmg+pkg+smoke；再构建 .deb
    python3 scripts/build-installers.py --platform macos    # 仅 macOS 安装器
    python3 scripts/build-installers.py --platform linux    # 仅 .deb
    python3 scripts/build-installers.py --skip-smoke --install-test
    python3 scripts/build-installers.py --no-verify

依赖（仅 macOS 安装器）：/usr/bin/hdiutil、/usr/bin/pkgbuild、/usr/bin/productbuild、
/usr/bin/pkgutil、/usr/bin/codesign、/usr/bin/installer、/usr/bin/lsbom、/usr/bin/xattr。
.deb 为纯 Python 构造（scripts/build-deb.py），无需 dpkg-deb/fpm。
"""
from __future__ import annotations

import argparse
import importlib.util
import json
import os
import pathlib
import plistlib
import re
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
DIST = ROOT / "dist"
OUT_DIR = DIST / "installers"
APP_NAME = "OWC"
BUNDLE_ID = "com.openweb.owc"
PRODUCT_ID = "com.openweb.owc.pkg"
DMG_ARCH = "macos-arm64"
MIN_MACOS = "11.0"

# --------------------------------------------------------------------------- #
# 共享工具来自 scripts/build-deb.py（iCloud 重名副本过滤 / 干净 staging / 版本）
# --------------------------------------------------------------------------- #
def _deb():
    spec = importlib.util.spec_from_file_location("owc_build_deb", ROOT / "scripts" / "build-deb.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


DEB = _deb()

APP_LAUNCHER = """#!/bin/sh
# OWC.app launcher — delegates to the bundled distribution (Contents/app/bin/owc).
# Usage: OWC.app/Contents/MacOS/OWC [run|start|stop|restart|status|check|version|runtime|help] [options...]
# With no arguments (e.g. double-click from Finder) it runs in the foreground ("run").
CONTENTS_DIR=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
OWC_HOME="$CONTENTS_DIR/app"
export OWC_HOME
if [ "$#" -eq 0 ]; then
  set -- run
fi
exec "$OWC_HOME/bin/owc" "$@"
"""

MAC_OWC_WRAPPER = """#!/bin/sh
# OWC command-line wrapper installed by the OWC .pkg to /usr/local/bin.
# Locates OWC.app in the system or per-user Applications folder.
for app in "/Applications/OWC.app" "${HOME:-/Users/Shared}/Applications/OWC.app"; do
  if [ -x "$app/Contents/app/bin/owc" ]; then
    OWC_HOME="$app/Contents/app"
    export OWC_HOME
    exec "$OWC_HOME/bin/owc" "$@"
  fi
done
echo "owc: OWC.app not found in /Applications or ~/Applications; reinstall the OWC .pkg." >&2
exit 1
"""

MAC_CLI_WRAPPER = """#!/bin/sh
# OWC CLI wrapper installed by the OWC .pkg to /usr/local/bin.
for app in "/Applications/OWC.app" "${HOME:-/Users/Shared}/Applications/OWC.app"; do
  if [ -x "$app/Contents/app/bin/owc-cli" ]; then
    OWC_HOME="$app/Contents/app"
    export OWC_HOME
    cd "$OWC_HOME" || exit 1   # owc-cli 的 --baseDir 默认是当前目录（user-add/check/deploy 相对路径）
    exec "$OWC_HOME/bin/owc-cli" "$@"
  fi
done
echo "owc-cli: OWC.app not found in /Applications or ~/Applications; reinstall the OWC .pkg." >&2
exit 1
"""

POSTINSTALL = """#!/bin/sh
# OWC .pkg postinstall:
#  - make the app's writable data dirs (logs/work/temp/apps/conf) usable by the installing GUI user
#    (when installed system-wide as root into /Applications);
#  - make sure CLI wrappers + launchers are executable.
set -e

APPDIR=""
if [ -d "/Applications/OWC.app/Contents/app" ]; then
  APPDIR="/Applications/OWC.app/Contents/app"
elif [ -n "${HOME:-}" ] && [ -d "$HOME/Applications/OWC.app/Contents/app" ]; then
  APPDIR="$HOME/Applications/OWC.app/Contents/app"
fi

if [ -n "$APPDIR" ]; then
  mkdir -p "$APPDIR/logs" "$APPDIR/work" "$APPDIR/temp" "$APPDIR/apps" "$APPDIR/conf"
  if [ "$(id -u)" = "0" ]; then
    CONSOLE_USER=$(stat -f '%Su' /dev/console 2>/dev/null || true)
    case "$CONSOLE_USER" in
      ""|root|loginwindow|_mbsetupuser) ;;
      *)
        chown -R "$CONSOLE_USER":staff "$APPDIR/logs" "$APPDIR/work" "$APPDIR/temp" "$APPDIR/apps" "$APPDIR/conf" 2>/dev/null || true
        ;;
    esac
  fi
  chmod 755 "$APPDIR/bin/owc" "$APPDIR/bin/owc-cli" 2>/dev/null || true
  echo "OWC: installed OWC.app (data dir: $APPDIR/{logs,work,temp,apps,conf})"
fi

for w in /usr/local/bin/owc /usr/local/bin/owc-cli "${HOME:-}/usr/local/bin/owc" "${HOME:-}/usr/local/bin/owc-cli"; do
  if [ -f "$w" ]; then
    chmod 755 "$w" 2>/dev/null || true
  fi
done
exit 0
"""

DMG_README = """OWC {version} — macOS arm64
========================================

This disk image contains OWC.app — a self-contained bundle with the OWC
distribution and its bundled Java 21 runtime (arm64).

Install
-------
1. Drag "OWC.app" into the Applications folder (the "Applications" link here).
2. First launch: right-click OWC.app -> Open (the app is ad-hoc signed and
   NOT notarized; you may need to allow it in System Settings -> Privacy &
   Security).
3. CLI:
     /Applications/OWC.app/Contents/MacOS/OWC --version
     /Applications/OWC.app/Contents/MacOS/OWC check
     /Applications/OWC.app/Contents/MacOS/OWC start   # background; logs -> Contents/app/logs
     /Applications/OWC.app/Contents/MacOS/OWC status
     /Applications/OWC.app/Contents/MacOS/OWC stop
     /Applications/OWC.app/Contents/MacOS/OWC run     # foreground
4. Open http://127.0.0.1:8080/ after start. Management API: http://127.0.0.1:9080
   (create an admin token first:
      /Applications/OWC.app/Contents/app/bin/owc-cli user-add --name admin --roles admin)

Data directory
--------------
/Applications/OWC.app/Contents/app/  (conf/ apps/ logs/ work/ temp/ examples/)
Everything, including configuration and deployed apps, lives inside the app
bundle; back it up before replacing or removing the app.

Uninstall
---------
  /Applications/OWC.app/Contents/MacOS/OWC stop
  Drag OWC.app to the Trash (or: rm -rf /Applications/OWC.app)

Boundaries
----------
- ad-hoc signed (codesign --sign -): NOT Developer ID signed, NOT notarized.
- arm64 only (Apple Silicon; macOS {min_macos}+). Intel is not supported by this build.
- For a system-wide install with `owc` / `owc-cli` on PATH use the .pkg installer.
- Checksums: dist/installers/SHA256SUMS.
"""


def project_version() -> str:
    return DEB.project_version()


def sha256_file(path: pathlib.Path) -> str:
    return DEB.sha256_file(path)


def clean_output_dups(out_dir: pathlib.Path) -> list[str]:
    """清理本目录里 iCloud 重名副本（仅删除有同名基础文件的副本）与 .DS_Store。"""
    removed = []
    if not out_dir.is_dir():
        return removed
    for dirpath, dirnames, filenames in os.walk(out_dir):
        for fn in list(filenames):
            p = pathlib.Path(dirpath) / fn
            if fn == ".DS_Store":
                try:
                    p.unlink()
                    removed.append(str(p.relative_to(out_dir)))
                except OSError:
                    pass
                continue
            if DEB.is_icloud_duplicate(dirpath, fn):
                try:
                    p.unlink()
                    removed.append(str(p.relative_to(out_dir)))
                except OSError:
                    pass
        for d in list(dirnames):
            if DEB.is_icloud_duplicate(dirpath, d):
                try:
                    shutil.rmtree(pathlib.Path(dirpath) / d)
                    removed.append(str(pathlib.Path(dirpath, d).relative_to(out_dir)))
                except OSError:
                    pass
    return removed


def run(cmd, cwd=None, timeout=600, env=None):
    return subprocess.run([str(c) for c in cmd], cwd=str(cwd) if cwd else None,
                          capture_output=True, text=True, timeout=timeout, env=env)


class Checks:
    def __init__(self):
        self.lines: list[str] = []
        self.ok = True

    def section(self, title: str) -> None:
        self.lines.append("")
        self.lines.append(f"--- {title} ---")

    def chk(self, ok: bool, text: str) -> bool:
        ok = bool(ok)
        self.lines.append(f"[{'PASS' if ok else 'FAIL'}] {text}")
        self.ok = self.ok and ok
        return ok

    def info(self, text: str) -> None:
        self.lines.append(f"[INFO] {text}")

    def skip(self, text: str) -> None:
        self.lines.append(f"[SKIP] {text}")

    def text(self) -> str:
        return "\n".join(self.lines)


# --------------------------------------------------------------------------- #
# OWC.app（自包含 bundle；启动器 + 发行树）
# --------------------------------------------------------------------------- #
def info_plist(version: str) -> bytes:
    numeric = re.sub(r"[-+].*$", "", version) or version
    plist = {
        "CFBundleDevelopmentRegion": "English",
        "CFBundleDisplayName": "OpenWeb Container",
        "CFBundleExecutable": "OWC",
        "CFBundleIdentifier": BUNDLE_ID,
        "CFBundleInfoDictionaryVersion": "6.0",
        "CFBundleName": "OWC",
        "CFBundlePackageType": "APPL",
        "CFBundleShortVersionString": numeric,
        "CFBundleVersion": numeric,
        "CFBundleSignature": "????",
        "LSMinimumSystemVersion": MIN_MACOS,
        "LSApplicationCategoryType": "public.app-category.developer-tools",
        "NSHighResolutionCapable": True,
        "NSHumanReadableCopyright": "Copyright © 2026-2027 OpenWeb Container Project. Licensed under the Apache License, Version 2.0.",
        "OWCProductVersion": version,
        "OWCAppHome": "Contents/app",
    }
    return plistlib.dumps(plist, fmt=plistlib.FMT_XML)


def product_distribution(version: str, pkgver: str) -> str:
    """productbuild 的 Distribution：arm64 only（app 与 runtime 均为 arm64），并固定产品 id。"""
    return f"""<?xml version="1.0" encoding="utf-8"?>
<installer-gui-script minSpecVersion="1">
    <title>OWC {version}</title>
    <options customize="never" require-scripts="false" hostArchitectures="arm64" />
    <domains enable_anywhere="false" enable_currentUserHome="true" enable_localSystem="true" />
    <choices-outline>
        <line choice="default">
            <line choice="com.openweb.owc"/>
        </line>
    </choices-outline>
    <choice id="default"/>
    <choice id="com.openweb.owc" visible="false">
        <pkg-ref id="com.openweb.owc"/>
    </choice>
    <pkg-ref id="com.openweb.owc" version="{pkgver}" onConclusion="none">#OWC-component.pkg</pkg-ref>
    <product id="{PRODUCT_ID}" version="{pkgver}"/>
</installer-gui-script>
"""


def build_app(dist_home: pathlib.Path, work: pathlib.Path, version: str) -> tuple[pathlib.Path, list[str]]:
    lines: list[str] = []
    app = work / "OWC.app"
    contents = app / "Contents"
    macos = contents / "MacOS"
    resources = contents / "Resources"
    app_home = contents / "app"
    for d in (macos, resources, app_home):
        d.mkdir(parents=True, exist_ok=True)
        os.chmod(d, 0o755)
    lines.append(f"[app] staging clean dist tree → {app_home}")
    DEB.copy_clean_tree(dist_home, app_home, include_runtime=True)

    launcher = macos / "OWC"
    launcher.write_text(APP_LAUNCHER, encoding="utf-8")
    os.chmod(launcher, 0o755)
    (contents / "Info.plist").write_bytes(info_plist(version))
    os.chmod(contents / "Info.plist", 0o644)
    (contents / "PkgInfo").write_text("APPL????", encoding="ascii")
    os.chmod(contents / "PkgInfo", 0o644)
    (resources / "README.txt").write_text(
        DMG_README.format(version=version, min_macos=MIN_MACOS), encoding="utf-8")
    os.chmod(resources / "README.txt", 0o644)

    # ad-hoc 签名：只签外层 bundle（保留内置 JDK runtime 的厂商签名）；--verify --deep --strict 需通过
    r = run(["codesign", "--force", "--sign", "-", "--timestamp=none", app], timeout=180)
    lines.append(f"[app] codesign --force --sign - : rc={r.returncode} {r.stderr.strip()[:200]}")
    if r.returncode != 0:
        raise RuntimeError(f"codesign failed: {r.stderr.strip()}")
    r = run(["codesign", "--verify", "--deep", "--strict", "--verbose=2", app], timeout=300)
    lines.append(f"[app] codesign --verify --deep --strict : rc={r.returncode} {r.stderr.strip()[-300:]}")
    if r.returncode != 0:
        raise RuntimeError(f"codesign verify failed: {r.stderr.strip()}")
    r = run(["codesign", "-dv", "--verbose=2", app], timeout=60)
    sig = "\n".join(r.stderr.splitlines()[:8])
    lines.append("[app] codesign -dv :\n" + "\n".join("    " + x for x in sig.splitlines()))

    r = run([launcher, "--version"], cwd="/", timeout=60)
    lines.append(f"[app] OWC.app/Contents/MacOS/OWC --version → {r.stdout.strip()!r} (rc={r.returncode})")
    if r.returncode != 0 or f"OpenWeb Container/{version}" not in r.stdout:
        raise RuntimeError("app --version failed")
    r = run([app_home / "bin" / "owc", "version"], cwd="/", timeout=60)
    lines.append(f"[app] OWC.app/Contents/app/bin/owc version → {r.stdout.strip()!r} (rc={r.returncode})")
    r = run([app_home / "runtime" / "bin" / "java", "-version"], cwd="/", timeout=60)
    first = (r.stderr or r.stdout).splitlines()[:1]
    lines.append(f"[app] bundled runtime java -version → {first[0] if first else 'n/a'!r} (rc={r.returncode})")
    r = run([app_home / "bin" / "owc", "runtime"], cwd="/", timeout=60)
    lines.append("[app] bin/owc runtime → " + " | ".join(r.stdout.strip().splitlines()[:3]))
    return app, lines


# --------------------------------------------------------------------------- #
# DMG
# --------------------------------------------------------------------------- #
def build_dmg(app: pathlib.Path, work: pathlib.Path, out_path: pathlib.Path, version: str) -> list[str]:
    lines: list[str] = []
    stage = work / "dmg-stage"
    shutil.rmtree(stage, ignore_errors=True)
    stage.mkdir(parents=True)
    shutil.copytree(app, stage / "OWC.app", symlinks=True)
    os.symlink("/Applications", stage / "Applications")
    readme = stage / "README.txt"
    readme.write_text(DMG_README.format(version=version, min_macos=MIN_MACOS), encoding="utf-8")
    os.chmod(readme, 0o644)
    if shutil.which("xattr"):
        run(["xattr", "-cr", stage], timeout=120)
    volname = f"OWC {version}"
    r = run(["hdiutil", "create", "-volname", volname, "-srcfolder", stage,
             "-ov", "-format", "UDZO", "-fs", "HFS+", out_path], timeout=1200)
    lines.append(f"[dmg] hdiutil create -volname '{volname}' -format UDZO -fs HFS+ → rc={r.returncode}")
    if r.returncode != 0:
        raise RuntimeError(f"hdiutil create failed: {r.stdout[-500:]} {r.stderr[-500:]}")
    lines.append(f"[dmg] built {out_path} ({out_path.stat().st_size / 1048576:.1f} MB)")
    return lines


def verify_dmg(dmg_path: pathlib.Path, version: str, c: Checks) -> None:
    c.section(f"DMG verification: {dmg_path.name}")
    c.chk(dmg_path.is_file(), f"dmg exists ({dmg_path.stat().st_size / 1048576:.1f} MB, sha256={sha256_file(dmg_path)[:16]}…)")
    r = run(["hdiutil", "verify", dmg_path], timeout=600)
    c.chk(r.returncode == 0, f"`hdiutil verify`: rc={r.returncode}")

    mnt = pathlib.Path(tempfile.mkdtemp(prefix="owc-dmg-mnt-", dir="/tmp"))
    attached = False
    try:
        r = run(["hdiutil", "attach", "-nobrowse", "-readonly", "-mountpoint", mnt, dmg_path], timeout=300)
        attached = r.returncode == 0
        c.chk(attached, f"`hdiutil attach -nobrowse -readonly` → rc={r.returncode}")
        if not attached:
            c.info("attach stderr: " + r.stderr.strip()[:400])
            return

        names = sorted(p.name for p in mnt.iterdir())
        c.info(f"volume contents: {names}")
        c.chk("OWC.app" in names, "volume contains OWC.app")
        c.chk((mnt / "Applications").is_symlink() and os.readlink(mnt / "Applications") == "/Applications",
              "volume contains Applications -> /Applications symlink")
        c.chk((mnt / "README.txt").is_file(), "volume contains README.txt")
        app = mnt / "OWC.app"
        exe = app / "Contents" / "MacOS" / "OWC"
        app_home = app / "Contents" / "app"
        c.chk(exe.is_file() and os.access(exe, os.X_OK), "OWC.app/Contents/MacOS/OWC exists + executable")
        c.chk((app / "Contents" / "Info.plist").is_file(), "OWC.app/Contents/Info.plist exists")
        pl = plistlib.loads((app / "Contents" / "Info.plist").read_bytes())
        c.chk(pl.get("CFBundleIdentifier") == BUNDLE_ID and pl.get("CFBundleExecutable") == "OWC",
              f"Info.plist: id={pl.get('CFBundleIdentifier')} exec={pl.get('CFBundleExecutable')} version={pl.get('CFBundleShortVersionString')}")
        c.chk(pl.get("OWCProductVersion") == version, f"Info.plist OWCProductVersion={pl.get('OWCProductVersion')}")
        c.chk(os.access(app_home / "bin" / "owc", os.X_OK), "app/bin/owc executable bit preserved on mounted volume")
        c.chk(os.access(app_home / "bin" / "owc-cli", os.X_OK), "app/bin/owc-cli executable bit preserved")
        c.chk(os.access(app_home / "runtime" / "bin" / "java", os.X_OK), "app/runtime/bin/java executable bit preserved")
        c.chk(os.access(app_home / "runtime" / "bin" / "java", os.R_OK), "app/runtime/bin/java readable (mode normalized to 755)")
        c.chk((app_home / "lib" / f"owc-bootstrap-{version}.jar").is_file(), f"app/lib/owc-bootstrap-{version}.jar exists")
        c.chk((app_home / "conf" / "server.json").is_file() and (app_home / "VERSION").is_file(),
              "app/conf/server.json + app/VERSION exist")
        # 无 iCloud 重名副本 / 日志运行态
        bad = []
        for dp, dns, fns in os.walk(app_home):
            for fn in fns:
                if DEB.is_icloud_duplicate(dp, fn):
                    bad.append(os.path.relpath(os.path.join(dp, fn), app_home))
        c.chk(not bad, f"no iCloud duplicate/companion files inside OWC.app ({bad[:3]})")
        logs = [p.name for p in (app_home / "logs").iterdir() if p.name != ".keep"] if (app_home / "logs").is_dir() else []
        c.chk(not logs, f"no runtime logs shipped in app/logs ({logs[:3]})")

        r = run([exe, "--version"], cwd="/", timeout=60)
        c.chk(r.returncode == 0 and f"OpenWeb Container/{version}" in r.stdout,
              f"mounted OWC.app/Contents/MacOS/OWC --version → {r.stdout.strip()!r} (rc={r.returncode})")
        r = run(["codesign", "--verify", "--deep", "--strict", "--verbose=2", app], timeout=300)
        c.chk(r.returncode == 0, f"mounted app `codesign --verify --deep --strict` rc={r.returncode}")
        info = run(["codesign", "-dv", "--verbose=2", app], timeout=60).stderr
        sigline = next((x.strip() for x in info.splitlines() if x.startswith("Signature=")), "Signature=?")
        c.info(f"codesign: {sigline} (ad-hoc, not Developer ID / not notarized)")
    finally:
        if attached:
            r = run(["hdiutil", "detach", mnt], timeout=180)
            if r.returncode != 0:
                time.sleep(1)
                r = run(["hdiutil", "detach", mnt, "-force"], timeout=180)
            c.info(f"hdiutil detach → rc={r.returncode}")
        shutil.rmtree(mnt, ignore_errors=True)


# --------------------------------------------------------------------------- #
# PKG
# --------------------------------------------------------------------------- #
def build_pkg(app: pathlib.Path, work: pathlib.Path, out_path: pathlib.Path, version: str) -> list[str]:
    lines: list[str] = []
    pkgver = re.sub(r"[-+].*$", "", version) or version
    root = work / "pkgroot"
    shutil.rmtree(root, ignore_errors=True)
    (root / "Applications").mkdir(parents=True)
    shutil.copytree(app, root / "Applications" / "OWC.app", symlinks=True)
    bindir = root / "usr" / "local" / "bin"
    bindir.mkdir(parents=True)
    for d in (root / "usr", root / "usr" / "local", bindir):
        os.chmod(d, 0o755)
    (bindir / "owc").write_text(MAC_OWC_WRAPPER, encoding="utf-8")
    (bindir / "owc-cli").write_text(MAC_CLI_WRAPPER, encoding="utf-8")
    os.chmod(bindir / "owc", 0o755)
    os.chmod(bindir / "owc-cli", 0o755)

    scripts = work / "pkg-scripts"
    shutil.rmtree(scripts, ignore_errors=True)
    scripts.mkdir(parents=True)
    (scripts / "postinstall").write_text(POSTINSTALL, encoding="utf-8")
    os.chmod(scripts / "postinstall", 0o755)
    if shutil.which("xattr"):
        run(["xattr", "-cr", root, scripts], timeout=120)

    component = work / "OWC-component.pkg"
    r = run(["pkgbuild", "--root", root, "--identifier", BUNDLE_ID, "--version", pkgver,
             "--install-location", "/", "--scripts", scripts,
             "--ownership", "recommended", component], timeout=900)
    lines.append(f"[pkg] pkgbuild --root … --identifier {BUNDLE_ID} --version {pkgver} --install-location / --scripts … → rc={r.returncode}")
    if r.returncode != 0:
        raise RuntimeError(f"pkgbuild failed: {r.stdout[-400:]} {r.stderr[-600:]}")
    lines.append(f"[pkg] component package: {component.stat().st_size / 1048576:.1f} MB")

    dist_xml = work / "Distribution"
    dist_xml.write_text(product_distribution(version, pkgver), encoding="utf-8")
    r = run(["productbuild", "--distribution", dist_xml, "--package-path", work, out_path], timeout=900)
    lines.append(f"[pkg] productbuild --distribution Distribution --package-path <work> → rc={r.returncode} "
                 f"(product id {PRODUCT_ID}, arm64 only, version {pkgver})")
    if r.returncode != 0:
        raise RuntimeError(f"productbuild failed: {r.stdout[-400:]} {r.stderr[-600:]}")
    lines.append(f"[pkg] built {out_path} ({out_path.stat().st_size / 1048576:.1f} MB)")
    return lines


def verify_pkg(pkg_path: pathlib.Path, work: pathlib.Path, version: str, c: Checks):
    """`pkgutil --expand-full` + lsbom 校验；返回展开后的 payload app 路径（供冒烟）。"""
    c.section(f"PKG verification: {pkg_path.name}")
    c.chk(pkg_path.is_file(), f"pkg exists ({pkg_path.stat().st_size / 1048576:.1f} MB, sha256={sha256_file(pkg_path)[:16]}…)")
    r = run(["pkgutil", "--check-signature", pkg_path], timeout=120)
    sig_out = (r.stdout + r.stderr).strip()
    c.info("`pkgutil --check-signature` →\n" + "\n".join("    " + x for x in sig_out.splitlines()[:6]))
    c.chk("no signature" in sig_out.lower() or "unsigned" in sig_out.lower(),
          "pkg is unsigned (expected: ad-hoc app inside, no Developer ID installer cert)")
    r = run(["pkgutil", "--payload-files", pkg_path], timeout=120)
    payload_files = [x.strip() for x in r.stdout.splitlines() if x.strip()]
    c.info(f"`pkgutil --payload-files`: {len(payload_files)} paths; sample={payload_files[:4]}")

    exp = work / "pkg-expanded"
    if exp.exists():
        shutil.rmtree(exp)
    r = run(["pkgutil", "--expand-full", pkg_path, exp], timeout=900)
    c.chk(r.returncode == 0 and exp.is_dir(), f"`pkgutil --expand-full` rc={r.returncode}")
    if r.returncode != 0:
        return None
    # productbuild 产物是 product archive：外层含 Distribution + 内嵌组件包 OWC-component.pkg；
    # pkgutil --expand-full 会把内嵌组件展开成 <component>/Payload|Scripts|Bom|PackageInfo。
    payload_candidates = [p for p in exp.rglob("Payload") if p.is_dir()]
    payload = next((p for p in payload_candidates if (p / "Applications" / "OWC.app").is_dir()), None)
    if payload is None:
        c.chk(False, f"no component Payload with Applications/OWC.app under {exp} "
                     f"(candidates={[str(p.relative_to(exp)) for p in payload_candidates]})")
        return None
    comp_dir = payload.parent
    c.info(f"expanded product archive: {[p.name for p in sorted(exp.iterdir())]}; component dir={comp_dir.name}")
    dist_file = exp / "Distribution"
    distrib = dist_file.read_text(encoding="utf-8", errors="replace") if dist_file.is_file() else ""
    c.chk("<installer-gui-script" in distrib and 'id="com.openweb.owc"' in distrib,
          "outer Distribution references component com.openweb.owc")
    c.chk('hostArchitectures="arm64"' in distrib,
          "Distribution restricts hostArchitectures to arm64 (arm64-only app + runtime)")
    m_prod = re.search(r'<product id="([^"]+)" version="([^"]+)"', distrib)
    pkgver = re.sub(r"[-+].*$", "", version) or version
    c.chk(bool(m_prod) and m_prod.group(1) == PRODUCT_ID and m_prod.group(2) == pkgver,
          f"Distribution product id/version: {m_prod.groups() if m_prod else None} (expected {PRODUCT_ID}/{pkgver})")
    c.chk('enable_currentUserHome="true"' in distrib and 'enable_localSystem="true"' in distrib,
          "Distribution allows system (/Applications) and per-user (~/Applications) install domains")
    app = payload / "Applications" / "OWC.app"
    app_home = app / "Contents" / "app"
    c.chk((app / "Contents" / "MacOS" / "OWC").is_file() and os.access(app / "Contents" / "MacOS" / "OWC", os.X_OK),
          "payload: Applications/OWC.app/Contents/MacOS/OWC executable")
    c.chk(os.access(app_home / "bin" / "owc", os.X_OK) and os.access(app_home / "bin" / "owc-cli", os.X_OK),
          "payload: OWC.app/Contents/app/bin/{owc,owc-cli} executable")
    c.chk(os.access(app_home / "runtime" / "bin" / "java", os.X_OK), "payload: bundled runtime/bin/java executable")
    c.chk((payload / "usr" / "local" / "bin" / "owc").is_file() and os.access(payload / "usr" / "local" / "bin" / "owc", os.X_OK),
          "payload: usr/local/bin/owc wrapper executable")
    c.chk((payload / "usr" / "local" / "bin" / "owc-cli").is_file(), "payload: usr/local/bin/owc-cli wrapper present")
    post = comp_dir / "Scripts" / "postinstall"
    c.chk(post.is_file() and os.access(post, os.X_OK), "Scripts/postinstall present + executable")
    if post.is_file():
        r = run(["sh", "-n", post], timeout=30)
        c.chk(r.returncode == 0, f"`sh -n Scripts/postinstall` rc={r.returncode}")
        ptxt = post.read_text(encoding="utf-8", errors="replace")
        c.chk("logs" in ptxt and "chown" in ptxt and "Applications/OWC.app" in ptxt,
              "postinstall handles /Applications/OWC.app data dirs (logs/work/temp/apps/conf) + console-user chown")
    pkg_info = comp_dir / "PackageInfo"
    pinfo = pkg_info.read_text(encoding="utf-8", errors="replace") if pkg_info.is_file() else ""
    c.chk(f'identifier="{BUNDLE_ID}"' in pinfo and 'install-location="/"' in pinfo,
          f"PackageInfo: identifier={BUNDLE_ID}, install-location=/")
    c.chk("<payload" in pinfo and "<scripts>" in pinfo and "postinstall" in pinfo,
          "PackageInfo declares payload + postinstall script")

    bom = comp_dir / "Bom"
    c.chk(bom.is_file(), "expanded Bom exists")
    if bom.is_file():
        r = run(["lsbom", bom], timeout=120)
        bom_lines = r.stdout.splitlines()
        c.chk(r.returncode == 0 and len(bom_lines) > 100, f"`lsbom Bom`: rc={r.returncode}, {len(bom_lines)} entries")
        want = ["Applications/OWC.app/Contents/MacOS/OWC",
                "Applications/OWC.app/Contents/app/bin/owc",
                "Applications/OWC.app/Contents/app/runtime/bin/java",
                "usr/local/bin/owc", "usr/local/bin/owc-cli"]
        for w in want:
            hit = [x for x in bom_lines if x.startswith("./" + w + "\t") or x.startswith(w + "\t")]
            mode = hit[0].split("\t")[1] if hit else "?"
            c.chk(bool(hit) and mode.endswith("755"), f"lsbom: {w} mode={mode}")
        # pkgbuild 会把 com.apple.provenance 等 xattr 记为 BOM 里的 `._*` 元数据条目（不是真实文件）；
        # 真实 payload 里不应有任何 `._*` 文件。
        real_ad = [str(p.relative_to(payload)) for p in payload.rglob("._*")]
        c.chk(not real_ad, f"Payload has no real AppleDouble (._*) files ({real_ad[:3]})")
        ad_meta = [x.split("\t")[0] for x in bom_lines if "/._" in x]
        c.info(f"BOM carries {len(ad_meta)} AppleDouble xattr-metadata entries (com.apple.provenance; "
               f"no real files in Payload) — pkgbuild default, harmless")
        bad_dup = []
        for x in bom_lines:
            p = x.split("\t")[0]
            base = p.rsplit("/", 1)[-1]
            m = DEB.DUP_RE.match(base)
            if m and not base.startswith("._"):
                candidate = (p.rsplit("/", 1)[0] + "/" if "/" in p else "") + m.group(1) + (m.group(3) or "")
                if any(y.split("\t")[0] == candidate for y in bom_lines):
                    bad_dup.append(p)
        c.chk(not bad_dup, f"lsbom: no iCloud duplicate copies ({bad_dup[:3]})")

    r = run([app / "Contents" / "MacOS" / "OWC", "--version"], cwd="/", timeout=60)
    c.chk(r.returncode == 0 and f"OpenWeb Container/{version}" in r.stdout,
          f"expanded payload OWC.app --version → {r.stdout.strip()!r} (rc={r.returncode})")
    r = run(["codesign", "--verify", "--deep", "--strict", app], timeout=300)
    c.chk(r.returncode == 0, f"expanded payload app `codesign --verify --deep --strict` rc={r.returncode}")
    return app if app.is_dir() else None


def install_test(pkg_path: pathlib.Path, version: str, c: Checks, work: pathlib.Path):
    """非特权实装测试：`installer -pkg … -target CurrentUserHomeDirectory` → ~/Applications/OWC.app。

    测完清理（仅清理本次创建的路径；开始前若已存在同名路径则跳过，避免覆盖用户数据）。
    """
    c.section("PKG install test (`installer -target CurrentUserHomeDirectory`)")
    home = pathlib.Path.home()
    app_dst = home / "Applications" / "OWC.app"
    bin_dst = home / "usr" / "local" / "bin"
    created = [app_dst, bin_dst / "owc", bin_dst / "owc-cli"]
    if any(p.exists() or p.is_symlink() for p in created):
        c.skip("~/Applications/OWC.app or ~/usr/local/bin/owc* already exists — skip install test to avoid clobbering")
        return None
    installed_app = None
    try:
        r = run(["installer", "-pkg", pkg_path, "-target", "CurrentUserHomeDirectory", "-verboseR"], timeout=900)
        tail = (r.stdout + r.stderr).strip().splitlines()[-12:]
        c.info("installer output tail:\n" + "\n".join("    " + x for x in tail))
        c.chk(r.returncode == 0, f"`installer -pkg … -target CurrentUserHomeDirectory` rc={r.returncode}")
        if r.returncode != 0:
            return None
        c.chk(app_dst.is_dir(), f"installed ~/Applications/OWC.app ({app_dst})")
        c.chk((bin_dst / "owc").is_file() and (bin_dst / "owc-cli").is_file(),
              "installed ~/usr/local/bin/owc + owc-cli wrappers")
        r = run([app_dst / "Contents" / "MacOS" / "OWC", "--version"], cwd="/", timeout=60)
        c.chk(r.returncode == 0 and f"OpenWeb Container/{version}" in r.stdout,
              f"installed OWC.app --version → {r.stdout.strip()!r} (rc={r.returncode})")
        r = run([bin_dst / "owc", "--version"], cwd=str(home), timeout=60)
        c.chk(r.returncode == 0 and f"OpenWeb Container/{version}" in r.stdout,
              f"installed ~/usr/local/bin/owc wrapper --version → {r.stdout.strip()!r} (rc={r.returncode})")
        r = run([bin_dst / "owc-cli", "version"], cwd=str(home), timeout=90)
        c.chk(r.returncode == 0 and f"OpenWeb Container/{version}" in r.stdout,
              f"installed ~/usr/local/bin/owc-cli wrapper version → {r.stdout.strip()!r} (rc={r.returncode})")
        # 新装尚无 mgmt-users：`owc check` 应 exit 3 且报 M-03（证明 wrapper 的 OWC_HOME 解析正确）；
        # 建管理员后 `owc check` 应 exit 0（0 ERROR / 7 WARN，见 deb 的实测）。
        r = run([bin_dst / "owc", "check"], cwd=str(home), timeout=120)
        checker = r.stdout + r.stderr
        c.chk(r.returncode == 3 and "M-03" in checker,
              f"installed `owc check` on fresh install → rc={r.returncode} with M-03 (mgmt-users missing; expected before user-add)")
        # 数据目录可写（postinstall 之后；CurrentUserHomeDirectory 安装本就是当前用户所有）
        for d in ("logs", "work", "temp", "apps", "conf"):
            c.chk(os.access(app_dst / "Contents" / "app" / d, os.W_OK),
                  f"installed app/{d} writable by installer user")
        # 清理前把已安装 app 快照到 /tmp，供随后的运行时冒烟（真正在“已安装副本”上跑）
        snapshot = work / "installed-OWC.app"
        if snapshot.exists():
            shutil.rmtree(snapshot)
        shutil.copytree(app_dst, snapshot, symlinks=True)
        installed_app = snapshot
        c.info(f"snapshot of installed app kept for smoke: {snapshot}")
    finally:
        # 清理：停掉可能残留的进程（不会启动；仅防万一）→ 删掉本次安装的文件与收据
        for p in (app_dst, bin_dst / "owc", bin_dst / "owc-cli"):
            try:
                if p.is_dir() and not p.is_symlink():
                    shutil.rmtree(p)
                elif p.exists() or p.is_symlink():
                    p.unlink()
            except OSError as e:  # noqa: BLE001
                c.info(f"cleanup {p}: {e}")
        for d in (bin_dst, home / "usr" / "local", home / "usr"):
            try:
                d.rmdir()
            except OSError:
                pass
        receipts = home / "Library" / "Receipts"
        if receipts.is_dir():
            for f in receipts.glob("com.openweb.owc*"):
                try:
                    f.unlink()
                except OSError:
                    pass
        c.info("install-test cleanup: removed ~/Applications/OWC.app, ~/usr/local/bin/owc*, receipts")
    return installed_app


# --------------------------------------------------------------------------- #
# 冒烟（动态空闲端口；不触碰 8080/9080）
# --------------------------------------------------------------------------- #
def free_ports(n: int) -> list[int]:
    socks = []
    ports = []
    try:
        for _ in range(n):
            s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.bind(("127.0.0.1", 0))
            ports.append(s.getsockname()[1])
            socks.append(s)
    finally:
        for s in socks:
            s.close()
    return ports


def http_get(url: str, timeout: float = 3.0):
    try:
        with urllib.request.urlopen(url, timeout=timeout) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except Exception as e:  # noqa: BLE001
        return None, str(e)


def smoke_app(app_src: pathlib.Path, version: str, c: Checks, label: str = "") -> None:
    c.section(f"Runtime smoke ({label or 'app'}): start → health 200 → /hello/ 200 → stop")
    td = pathlib.Path(tempfile.mkdtemp(prefix="owc-smoke-", dir="/tmp"))
    proc_pid = None
    try:
        app = td / "OWC.app"
        shutil.copytree(app_src, app, symlinks=True)
        home = app / "Contents" / "app"
        http_port, mgmt_port = free_ports(2)
        cfg_path = home / "conf" / "server.json"
        cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
        cfg["connectors"][0]["port"] = http_port
        cfg["connectors"][0]["bind"] = "127.0.0.1"
        cfg["management"]["port"] = mgmt_port
        cfg_path.write_text(json.dumps(cfg, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        shutil.copyfile(home / "examples" / "hello.war", home / "apps" / "hello.war")
        exe = app / "Contents" / "MacOS" / "OWC"
        c.info(f"smoke uses free ports http={http_port} management={mgmt_port} (copied app to {td})")

        r = run([exe, "start"], cwd="/", timeout=120)
        c.chk(r.returncode == 0, f"`OWC start` rc={r.returncode}: {r.stdout.strip()[:160]}")
        if r.returncode != 0:
            for lf in ("console.out", "owc.log", "startup-failure.log"):
                p = home / "logs" / lf
                if p.is_file():
                    c.info(f"{lf} tail: " + " | ".join(p.read_text(encoding="utf-8", errors="replace").splitlines()[-4:]))
            return
        pid_path = home / "logs" / "owc.pid"
        if pid_path.is_file():
            try:
                proc_pid = int(pid_path.read_text().strip())
            except ValueError:
                proc_pid = None

        health = None
        deadline = time.time() + 40
        while time.time() < deadline:
            st, body = http_get(f"http://127.0.0.1:{mgmt_port}/api/v1/health")
            if st == 200 and '"status":"UP"' in body.replace(" ", ""):
                health = body
                break
            time.sleep(0.4)
        c.chk(health is not None,
              f"GET http://127.0.0.1:{mgmt_port}/api/v1/health → 200 UP" + (f" ({health[:110]})" if health else " (timeout)"))
        c.chk(health is not None and f"OpenWeb Container/{version}" in health,
              f"health payload reports OpenWeb Container/{version}")

        hello = None
        deadline = time.time() + 60
        while time.time() < deadline:
            st, body = http_get(f"http://127.0.0.1:{http_port}/hello/")
            if st == 200 and "Hello from OpenWeb Container" in body:
                hello = body
                break
            time.sleep(0.5)
        c.chk(hello is not None,
              f"GET http://127.0.0.1:{http_port}/hello/ → 200 Hello from OpenWeb Container"
              + ("" if hello else " (timeout)"))
        c.chk((home / "logs" / "owc.log").is_file() and (home / "logs" / "owc.log").stat().st_size > 0,
              "logs/owc.log written inside OWC.app/Contents/app/logs")

        r = run([exe, "stop"], cwd="/", timeout=150)
        c.chk(r.returncode == 0, f"`OWC stop` rc={r.returncode}: {r.stdout.strip()[:120]}")
        proc_pid = None
    finally:
        if proc_pid:
            try:
                os.kill(proc_pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
        shutil.rmtree(td, ignore_errors=True)


# --------------------------------------------------------------------------- #
# SHA256SUMS
# --------------------------------------------------------------------------- #
def write_sha256sums(out_dir: pathlib.Path, version: str) -> pathlib.Path:
    patterns = [f"owc-{version}-{DMG_ARCH}.dmg", f"owc-{version}-{DMG_ARCH}.pkg",
                f"owc-{version}_*.deb"]
    files = []
    for pat in patterns:
        files.extend(sorted(out_dir.glob(pat)))
    seen = set()
    uniq = []
    for f in files:
        if f.name not in seen and f.is_file():
            seen.add(f.name)
            uniq.append(f)
    lines = [f"{sha256_file(f)}  {f.name}" for f in uniq]
    p = out_dir / "SHA256SUMS"
    p.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return p


# --------------------------------------------------------------------------- #
# macOS 主流程
# --------------------------------------------------------------------------- #
def build_macos(version: str, dist_home: pathlib.Path, out_dir: pathlib.Path,
                skip_smoke: bool = False, no_verify: bool = False,
                do_install_test: bool = False, keep_work: bool = False) -> bool:
    out_dir.mkdir(parents=True, exist_ok=True)
    c = Checks()
    header = [f"=== OWC macOS installer verification ({version}) @ {time.strftime('%Y-%m-%d %H:%M:%S')} ===",
              f"host={sys.platform}/{os.uname().machine}  dist_home={dist_home}  out_dir={out_dir}",
              "signing: ad-hoc (`codesign --force --sign -`); NOT Developer ID signed / NOT notarized",
              ""]
    c.lines.extend(header)
    work = pathlib.Path(tempfile.mkdtemp(prefix="owc-installers-", dir="/tmp"))
    c.info(f"build work dir (in /tmp, avoids iCloud FileProvider xattrs): {work}")
    dmg_tmp = work / f"owc-{version}-{DMG_ARCH}.dmg"
    pkg_tmp = work / f"owc-{version}-{DMG_ARCH}.pkg"
    dmg_out = out_dir / dmg_tmp.name
    pkg_out = out_dir / pkg_tmp.name
    ok = True
    try:
        try:
            app, app_lines = build_app(dist_home, work, version)
            c.lines.extend(app_lines)
            c.lines.extend(build_dmg(app, work, dmg_tmp, version))
            c.lines.extend(build_pkg(app, work, pkg_tmp, version))
        except Exception as e:  # noqa: BLE001
            c.chk(False, f"macOS build failed: {e}")
            return False

        if no_verify:
            c.skip("verification disabled (--no-verify)")
            payload_app = app
        else:
            verify_dmg(dmg_tmp, version, c)
            payload_app = verify_pkg(pkg_tmp, work, version, c)

        installed_app = None
        if do_install_test:
            installed_app = install_test(pkg_tmp, version, c, work)
        elif not no_verify:
            c.skip("install test not requested (use --install-test for `installer -target CurrentUserHomeDirectory`)")

        if skip_smoke:
            c.skip("runtime HTTP smoke disabled (--skip-smoke)")
        else:
            smoke_target = installed_app or payload_app or app
            target_label = ("installed ~/Applications/OWC.app" if installed_app is not None
                            else "expanded pkg payload OWC.app" if payload_app and payload_app != app
                            else "built OWC.app")
            try:
                smoke_app(smoke_target, version, c, target_label)
            except Exception as e:  # noqa: BLE001
                c.chk(False, f"runtime smoke raised: {e}")

        # 产物落位到 dist/installers（copyfile：不携带 xattr）
        shutil.copyfile(dmg_tmp, dmg_out)
        shutil.copyfile(pkg_tmp, pkg_out)
        c.info(f"artifacts → {dmg_out} ({dmg_out.stat().st_size / 1048576:.1f} MB), "
               f"{pkg_out} ({pkg_out.stat().st_size / 1048576:.1f} MB)")
        ok = c.ok
    finally:
        if keep_work:
            c.info(f"kept work dir: {work}")
        else:
            shutil.rmtree(work, ignore_errors=True)

    # 清理 iCloud 重名副本（可能由同步在复制后产生）
    removed = clean_output_dups(out_dir)
    if removed:
        c.info(f"cleaned iCloud duplicate copies / .DS_Store in output dir: {removed}")
    # 写校验日志 + SHA256SUMS（即使有失败也落盘，便于诊断）
    log_path = out_dir / "verify-macos.log"
    log_path.write_text(c.text() + "\n", encoding="utf-8")
    try:
        write_sha256sums(out_dir, version)
    except Exception as e:  # noqa: BLE001
        c.info(f"write SHA256SUMS failed: {e}")
        ok = False
    print(c.text())
    print(f"\n[installers] verify log → {log_path}")
    print(f"[installers] SHA256SUMS → {out_dir / 'SHA256SUMS'}")
    return ok and c.ok


def build_linux(version: str, dist_home: pathlib.Path, out_dir: pathlib.Path,
                smoke: bool = True) -> bool:
    """委托 scripts/build-deb.py 构建 .deb 并做结构校验（可选外部 Java 21 payload 冒烟）。"""
    out_dir.mkdir(parents=True, exist_ok=True)
    cmd = [sys.executable, ROOT / "scripts" / "build-deb.py",
           "--version", version, "--out-dir", out_dir, "--dist-home", dist_home]
    if smoke:
        cmd.append("--smoke")
    r = run(cmd, timeout=1200)
    sys.stdout.write(r.stdout)
    sys.stderr.write(r.stderr)
    if r.returncode != 0:
        print(f"[installers] build-deb.py failed (rc={r.returncode})", file=sys.stderr)
        return False
    return True


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(
        description="Build OWC installers: macOS .dmg/.pkg (hdiutil/pkgbuild) + pure-Python .deb.")
    ap.add_argument("--platform", choices=["all", "macos", "linux"], default="all",
                    help="all (default): macOS installers on darwin + .deb everywhere; macos; linux (.deb)")
    ap.add_argument("--version", default=None, help="product version (default: pom.xml)")
    ap.add_argument("--out-dir", default=str(OUT_DIR), help="output dir (default: dist/installers)")
    ap.add_argument("--dist-home", default=None, help="distribution tree (default: dist/owc-<version>)")
    ap.add_argument("--skip-smoke", action="store_true", help="skip the HTTP 200 smoke (version/codesign still checked)")
    ap.add_argument("--no-verify", action="store_true", help="skip dmg/pkg structural verification + smoke")
    ap.add_argument("--install-test", action="store_true",
                    help="run non-privileged `installer -pkg … -target CurrentUserHomeDirectory` then clean up")
    ap.add_argument("--keep-work", action="store_true", help="keep the /tmp build work dir for debugging")
    args = ap.parse_args(argv)

    version = args.version or project_version()
    out_dir = pathlib.Path(args.out_dir).resolve()
    dist_home = pathlib.Path(args.dist_home).resolve() if args.dist_home else DIST / f"owc-{version}"
    if not dist_home.is_dir():
        print(f"[installers] distribution tree not found: {dist_home} (run scripts/build-distribution.py first)",
              file=sys.stderr)
        return 1
    out_dir.mkdir(parents=True, exist_ok=True)
    clean_output_dups(out_dir)

    rc = 0
    do_macos = args.platform in ("all", "macos")
    do_linux = args.platform in ("all", "linux")
    if do_macos and sys.platform != "darwin":
        if args.platform == "macos":
            print("[installers] --platform macos requires macOS (hdiutil/pkgbuild/productbuild).", file=sys.stderr)
            return 1
        print("[installers] not macOS — skipping .dmg/.pkg (they can only be built on macOS)", flush=True)
        do_macos = False
    if do_macos:
        ok = build_macos(version, dist_home, out_dir, skip_smoke=args.skip_smoke,
                         no_verify=args.no_verify, do_install_test=args.install_test,
                         keep_work=args.keep_work)
        rc = rc or (0 if ok else 1)
    if do_linux:
        ok = build_linux(version, dist_home, out_dir,
                         smoke=not args.skip_smoke and not args.no_verify)
        rc = rc or (0 if ok else 1)
    # 无论 --platform all / macos / linux 都写入校验和（CI 的 installers-linux 走 --platform linux，
    # 后续真实 dpkg 验收会执行 sha256sum -c SHA256SUMS）。
    write_sha256sums(out_dir, version)
    removed = clean_output_dups(out_dir)
    if removed:
        print(f"[installers] cleaned iCloud duplicates: {removed}")
    sums = out_dir / "SHA256SUMS"
    if sums.is_file():
        print("\n--- SHA256SUMS ---")
        print(sums.read_text(encoding="utf-8").rstrip())
    print(f"\n[installers] {'PASS' if rc == 0 else 'FAIL'} (platform={args.platform}, version={version})")
    return rc


if __name__ == "__main__":
    sys.exit(main())
