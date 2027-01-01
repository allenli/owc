#!/usr/bin/env python3
"""jpackage 应用镜像/安装器构建（Phase 8）。

- 在当前平台构建 `--type app-image`（macOS 实测：`dist/jpackage/OWC.app` + `owc-<ver>-macos-app-image.tar.gz`）；
- 写出跨平台安装器（.dmg/.pkg/.msi/.deb/.rpm）的 jpackage 命令说明（jpackage 只能在目标平台构建安装器）；
- macOS 冒烟：--version、从任意 cwd 启动、health 200、部署 hello.war → /hello/、停止、日志落位。

环境说明：工作区位于 macOS FileProvider 目录时，新建 .app 的 FinderInfo 扩展属性会导致 jpackage 的
ad-hoc codesign 失败 → 本脚本在 /tmp 下构建（自签成功）后再复制回 dist/jpackage（签名保持有效）。
"""
import argparse
import os
import pathlib
import re
import shutil
import socket
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
DIST = ROOT / "dist"
JP = DIST / "jpackage"

# jpackage 的 macOS bundle 版本要求首数字 ≥1（不能直接用 0.x）；产品版本仍由 VERSION/--version 给出。
# 1.0.0 是 jpackage 的 bundle 版本（非 OWC 产品版本）；check-version.py 的版本字面量白名单已登记。
BUNDLE_VERSION = "1.0.0"

INSTALLER_COMMANDS = """# jpackage 安装器构建命令（须在目标平台执行；jpackage 不支持跨平台交叉构建安装器）

# 通用前置：先构建发行目录
#   python3 scripts/build-distribution.py --no-build      → dist/owc-<version>/
# 变量：OWC_HOME=dist/owc-<version>；MAIN_JAR=lib/owc-bootstrap-<version>.jar；MAIN_CLASS=com.openweb.owc.bootstrap.Bootstrap
# 版本由根 pom.xml 派生（scripts/project-version.py）；本文件在构建时按实际 version 填充。
# 说明：jpackage 的 bundle 版本（--app-version）在 macOS 要求首数字 ≥1，这里用 1.0.0；产品版本见 VERSION。

## macOS：.dmg / .pkg（未签名；对外分发需 Developer ID 签名 + notarization）
jpackage --type dmg --name OWC --input dist/owc-__VERSION__ \\
  --main-jar lib/owc-distribution-__VERSION__.jar --main-class com.openweb.owc.distribution.DistributionLauncher \\
  --app-version 1.0.0 --mac-package-identifier com.openweb.owc \\
  --java-options '-Xms256m' --java-options '-Xmx512m' \\
  --dest dist/jpackage
# .pkg：同上，--type pkg（可选 --mac-package-name "OpenWeb Container"）

## Windows：.msi（WiX Toolset 3.x 需在 PATH；建议以管理员构建）
jpackage --type msi --name OWC --input dist\\owc-__VERSION__ \\
  --main-jar lib\\owc-distribution-__VERSION__.jar --main-class com.openweb.owc.distribution.DistributionLauncher \\
  --app-version __VERSION__ --win-menu --win-shortcut --win-dir-chooser \\
  --java-options "-Xms256m" --java-options "-Xmx512m" \\
  --dest dist\\jpackage

## Linux：.deb / .rpm（需 fakeroot/dpkg-deb 或 rpmbuild）
jpackage --type deb --name owc --input dist/owc-__VERSION__ \\
  --main-jar lib/owc-distribution-__VERSION__.jar --main-class com.openweb.owc.distribution.DistributionLauncher \\
  --app-version __VERSION__ --linux-menu-group "Web Server" --linux-shortcut \\
  --java-options '-Xms256m' --java-options '-Xmx512m' \\
  --dest dist/jpackage
# .rpm：同上，--type rpm

## 备注
- 应用镜像（app-image）已在 macOS 实测：`dist/jpackage/OWC.app`（`OWC.app/Contents/MacOS/OWC --version`）；
- 数据目录：app-image 的 `$APPDIR`（macOS 为 `OWC.app/Contents/app`）含 conf/ apps/ logs/ work/；
  系统级安装建议用 tar.gz 发行包部署到 /opt/owc，或由安装器配合 `--baseDir`；
- 安装器/跨平台形态（.dmg/.pkg/.msi/.deb/.rpm）未在本环境实测（仅 macOS app-image）；需在对应平台 + 签名流程中验证。
"""


def installer_commands(version: str) -> str:
    """把模板中的 __VERSION__ 替换为当前项目版本（R9-TEST-03：不再硬编码版本字面量）。"""
    return INSTALLER_COMMANDS.replace("__VERSION__", version)


def project_version() -> str:
    text = (ROOT / "pom.xml").read_text(encoding="utf-8")
    m = re.search(r"<artifactId>owc-parent</artifactId>\s*<version>([^<]+)</version>", text)
    if not m:
        raise SystemExit("无法从根 pom.xml 解析 owc-parent 版本")
    return m.group(1).strip()


def http_get(url, timeout=3):
    try:
        with urllib.request.urlopen(url, timeout=timeout) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except Exception as e:  # noqa: BLE001
        return None, str(e)


def locate_app(build_dir: pathlib.Path, app_name: str):
    if sys.platform == "darwin":
        return (build_dir / f"{app_name}.app" / "Contents" / "MacOS" / app_name,
                build_dir / f"{app_name}.app" / "Contents" / "app")
    if sys.platform == "win32":
        return build_dir / app_name / f"{app_name}.exe", build_dir / app_name / "app"
    return build_dir / app_name / "bin" / app_name, build_dir / app_name / "lib" / "app"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--version", default=None)
    ap.add_argument("--skip-smoke", action="store_true")
    args = ap.parse_args()
    version = args.version or project_version()
    dist_home = DIST / f"owc-{version}"
    if not dist_home.is_dir():
        print("[jpackage] dist home missing; running build-distribution.py …", flush=True)
        r = subprocess.run([sys.executable, str(ROOT / "scripts" / "build-distribution.py")],
                           cwd=str(ROOT), capture_output=True, text=True)
        if r.returncode != 0:
            sys.stderr.write(r.stdout[-1500:] + r.stderr[-1500:])
            raise SystemExit("build-distribution failed")

    JP.mkdir(parents=True, exist_ok=True)
    (JP / "jpackage-commands.txt").write_text(installer_commands(version), encoding="utf-8")

    jp = shutil.which("jpackage")
    if not jp:
        print("[jpackage] jpackage not found (need JDK 21 with jpackage); wrote command notes only:", flush=True)
        print("  " + str(JP / "jpackage-commands.txt"))
        return 0

    platform = sys.platform
    app_name = "OWC"
    # 非 macOS（msi/deb/rpm）用产品版本（去掉 -SNAPSHOT/+build 等后缀）；macOS bundle 版本须首数字 ≥1。
    app_version = BUNDLE_VERSION if platform == "darwin" else re.sub(r"[-+~].*$", "", version)
    # macOS：在 /tmp（非 FileProvider）构建，避免 FinderInfo xattr 使 jpackage 的 ad-hoc codesign 失败
    build_dir = pathlib.Path(tempfile.mkdtemp(prefix="owc-jpackage-", dir="/tmp")) if platform == "darwin" else JP
    print(f"[jpackage] platform={platform} building app-image '{app_name}' (bundle version {app_version}) → {build_dir}", flush=True)

    cmd = [jp, "--type", "app-image", "--name", app_name, "--dest", str(build_dir),
           "--input", str(dist_home),
           "--main-jar", f"lib/owc-distribution-{version}.jar",
           "--main-class", "com.openweb.owc.distribution.DistributionLauncher",
           "--app-version", app_version,
           "--java-options", "-Xms256m", "--java-options", "-Xmx512m"]
    if platform == "darwin":
        cmd += ["--mac-package-identifier", "com.openweb.owc"]
    r = subprocess.run(cmd, cwd=str(ROOT), capture_output=True, text=True)
    sys.stdout.write(r.stdout[-800:])
    sys.stderr.write(r.stderr[-800:])
    if r.returncode != 0:
        raise SystemExit("jpackage app-image failed")

    exe, app_home = locate_app(build_dir, app_name)
    if not exe.is_file():
        raise SystemExit(f"jpackage output executable not found: {exe}")

    lines = [f"=== OWC jpackage app-image smoke ({version}) @ {time.strftime('%Y-%m-%d %H:%M:%S')} ===",
             f"platform={platform} build_dir={build_dir}",
             f"exe={exe}"]
    ver = subprocess.run([str(exe), "--version"], cwd="/", capture_output=True, text=True, timeout=60)
    lines.append(f"--version → {ver.stdout.strip() or ver.stderr.strip()}")
    ok = "OpenWeb Container/" in ver.stdout

    if not args.skip_smoke:
        tmp_cwd = pathlib.Path(tempfile.mkdtemp(prefix="owc-jpackage-cwd-"))
        log_path = app_home / "logs" / "owc.log"
        proc = subprocess.Popen([str(exe)], cwd=str(tmp_cwd), stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            health = None
            deadline = time.time() + 30
            while time.time() < deadline:
                st, body = http_get("http://127.0.0.1:9080/api/v1/health")
                if st == 200 and "UP" in body:
                    health = body
                    break
                time.sleep(0.3)
            lines.append(f"health → {'200 UP' if health else 'TIMEOUT'} {health[:90] if health else ''}")
            ok = ok and health is not None
            shutil.copy(dist_home / "examples" / "hello.war", app_home / "apps" / "hello.war")
            hello = None
            deadline = time.time() + 30
            while time.time() < deadline:
                st, body = http_get("http://127.0.0.1:8080/hello/")
                if st == 200 and "Hello from OpenWeb Container" in body:
                    hello = body
                    break
                time.sleep(0.5)
            lines.append(f"GET /hello/ → {'200 Hello from OpenWeb Container' if hello else 'TIMEOUT'}")
            ok = ok and hello is not None
            lines.append(f"logs written to $APPDIR/logs: {log_path.is_file()}")
            ok = ok and log_path.is_file()
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=30)
            except Exception:
                proc.kill()
        # 清理冒烟产生的运行态文件
        for p in [app_home / "apps" / "hello.war"]:
            try:
                p.unlink()
            except FileNotFoundError:
                pass
        for p in list((app_home / "logs").glob("*.log")) + list((app_home / "logs").glob("*.log.*")):
            try:
                p.unlink()
            except FileNotFoundError:
                pass
        for p in list((app_home / "work").rglob("*")):
            if p.is_file() and not p.name.startswith("."):
                try:
                    p.unlink()
                except FileNotFoundError:
                    pass
        shutil.rmtree(tmp_cwd, ignore_errors=True)

    if build_dir != JP:
        # 复制 app-image 回 dist/jpackage（签名保持有效）并归档 tar.gz（保留 symlink）
        target_app = JP / f"{app_name}.app"
        if target_app.exists():
            shutil.rmtree(target_app)
        shutil.copytree(build_dir / f"{app_name}.app", target_app, symlinks=True)
        archive = JP / f"owc-{version}-macos-app-image.tar.gz"
        with tarfile.open(archive, "w:gz") as tf:
            tf.add(build_dir / f"{app_name}.app", arcname=f"{app_name}.app")
        lines.append(f"app-image copied → {target_app}")
        lines.append(f"archive → {archive.name} ({archive.stat().st_size / 1048576:.1f} MB)")
        v = subprocess.run([str(target_app / "Contents" / "MacOS" / app_name), "--version"],
                           cwd="/", capture_output=True, text=True, timeout=60)
        lines.append(f"dist app --version → {v.stdout.strip() or v.stderr.strip()}")
        ok = ok and "OpenWeb Container/" in v.stdout
        if shutil.which("codesign"):
            cs = subprocess.run(["codesign", "--verify", str(target_app)], capture_output=True, text=True)
            lines.append(f"codesign --verify → {'OK' if cs.returncode == 0 else 'FAIL'}")
            ok = ok and cs.returncode == 0
        shutil.rmtree(build_dir, ignore_errors=True)

    lines.append(f"RESULT: {'PASS' if ok else 'FAIL'}")
    out = ROOT / "docs" / "release" / "jpackage-smoke.log"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print("\n".join(lines))
    print(f"[jpackage] commands → {JP / 'jpackage-commands.txt'}")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
