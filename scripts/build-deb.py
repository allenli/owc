#!/usr/bin/env python3
"""OWC Debian (.deb) 安装包构建器 —— 纯 Python 标准库，无需 dpkg-deb / fpm / rpmbuild。

当前构建环境（macOS）没有 dpkg-deb / fpm / docker，因此直接按 Debian binary package
format 2.0 规范组装归档：

    ar 归档：debian-binary("2.0\\n") + control.tar.gz + data.tar.gz
    control.tar.gz：./control、./md5sums、./postinst
    data.tar.gz：./opt/owc/...（完整发行树，排除 runtime/、.DS_Store 与 iCloud 重名副本）
                  + ./usr/bin/owc、./usr/bin/owc-cli（wrapper 脚本，exec /opt/owc/bin/owc）

为什么无内置 runtime：Linux 的 jlink 运行时须在 Linux 上构建（当前构建环境是 macOS arm64），
.deb 依赖系统 Java 21（建议 default-jre-headless >= 21 / openjdk-21-jre-headless）。
Linux 自包含 runtime 版建议在有 Linux 的 CI 上执行 `scripts/build-runtime.py` 后打
tar.gz/deb（见 docs/deployment/operations.md「安装器」章节）。

用法（项目根目录执行）：
    python3 scripts/build-deb.py
    python3 scripts/build-deb.py --version <version> --out-dir dist/installers
    python3 scripts/build-deb.py --no-verify

退出码：0=成功（含结构校验通过）；1=失败。
"""
from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
import os
import pathlib
import re
import shutil
import socket
import stat
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
DIST = ROOT / "dist"
DEFAULT_OUT = DIST / "installers"

PACKAGE = "owc"
PREFIX = "opt/owc"
MAINTAINER = "OpenWeb Container Project <allenli@users.noreply.github.com>"
HOMEPAGE = "https://github.com/allenli/owc"
SECTION = "web"
PRIORITY = "optional"
# Debian/Ubuntu 实际包名：default-jre-headless（>=21 的发行版，如 Ubuntu 24.04 / Debian trixie）
# 或直接 openjdk-21-jre-headless；java21-runtime-headless 是 openjdk-21-jre-headless 的 Provides 虚拟包。
# 默认不安装 recommends，故显式 Depends；不依赖特定的 java 命令路径（bin/owc 回退 JAVA_HOME/PATH）。
DEPENDS = "default-jre-headless (>= 21) | openjdk-21-jre-headless | java21-runtime-headless"
DESCRIPTION_SHORT = "OpenWeb Container (OWC) - lightweight Jakarta Servlet 6.0 web container"
DESCRIPTION_LONG = """\
 OpenWeb Container is a lightweight Java web container implementing Jakarta
 Servlet 6.0 with JSP, WebSocket, TLS, a management API/CLI, security
 self-check and WAF.
 .
 This package installs the platform-independent OWC distribution (without
 a bundled Java runtime) to /opt/owc and provides /usr/bin/owc and
 /usr/bin/owc-cli. A Java 21 runtime is required at run time."""

# 默认固定时间戳（2026-12-26T00:00:00Z），使重复构建可复现；可用 SOURCE_DATE_EPOCH 覆盖。
DEFAULT_EPOCH = 1798243200

DUP_RE = re.compile(r"^(.*) ([0-9]+)(\.[^.]*)?$")
STATE_DIRS = ("logs", "work", "temp")

DEB_OWC_WRAPPER = """#!/bin/sh
# OWC launcher wrapper installed by the .deb package (payload: /opt/owc).
OWC_HOME=/opt/owc
export OWC_HOME
exec /opt/owc/bin/owc "$@"
"""

DEB_CLI_WRAPPER = """#!/bin/sh
# OWC CLI wrapper installed by the .deb package (payload: /opt/owc).
OWC_HOME=/opt/owc
export OWC_HOME
cd "$OWC_HOME" || exit 1   # owc-cli 的 --baseDir 默认是当前目录（user-add/check/deploy 相对路径）
exec /opt/owc/bin/owc-cli "$@"
"""

POSTINST = """#!/bin/sh
# OWC .deb postinst: ensure launcher bits are executable (payload lives in /opt/owc).
set -e
case "$1" in
  configure)
    chmod 755 /opt/owc/bin/owc /opt/owc/bin/owc-cli /usr/bin/owc /usr/bin/owc-cli 2>/dev/null || true
    echo "OWC installed to /opt/owc (use: owc version | owc check | owc start). A Java 21 runtime is required."
    ;;
esac
exit 0
"""


# --------------------------------------------------------------------------- #
# 基础工具：版本、iCloud 重名副本过滤、干净 payload staging
# --------------------------------------------------------------------------- #
def project_version() -> str:
    pom = ROOT / "pom.xml"
    if pom.is_file():
        m = re.search(r"<artifactId>owc-parent</artifactId>\s*<version>([^<]+)</version>",
                      pom.read_text(encoding="utf-8"))
        if m:
            return m.group(1).strip()
    for vf in sorted(DIST.glob("owc-*/VERSION")):
        text = vf.read_text(encoding="utf-8").strip()
        if "/" in text:
            return text.split("/", 1)[1].strip()
    raise SystemExit("无法确定项目版本：根 pom.xml 缺失/无法解析，且 dist/owc-*/VERSION 不存在")


def debian_version(version: str) -> str:
    """<version> → <version>~snapshot（Debian 版本合法且排序在正式版之前）。"""
    if version.upper().endswith("-SNAPSHOT"):
        return version[: -len("-SNAPSHOT")] + "~snapshot"
    return version


def is_icloud_duplicate(dirpath: str, name: str) -> bool:
    """iCloud/FileProvider 重名副本：`README 3.md`、`lib/foo 2.jar`、`.keep 3` 等。

    仅当去掉 ` N` 后的基础文件在同一目录存在时才判定为副本（避免误删合法文件名）。
    """
    if name == ".DS_Store" or name.startswith("._"):
        return True
    m = DUP_RE.match(name)
    if not m:
        return False
    base = m.group(1) + (m.group(3) or "")
    return os.path.lexists(os.path.join(dirpath, base))


def copy_clean_tree(dist_home: pathlib.Path, dst: pathlib.Path, include_runtime: bool = False) -> None:
    """复制发行树到 dst：过滤 iCloud 重名副本 / .DS_Store / 运行态文件，并规范化权限位。

    规范化：目录 755；可执行文件 755；其它文件 644（发行树中部分文件是 600/711，
    系统级安装后非属主用户必须仍可读/可执行）。
    """
    dst.mkdir(parents=True, exist_ok=True)
    os.chmod(dst, 0o755)
    for dirpath, dirnames, filenames in os.walk(dist_home):
        rel = os.path.relpath(dirpath, dist_home)
        rel = "" if rel == "." else rel.replace(os.sep, "/")
        keep_dirs = []
        for d in sorted(dirnames):
            if is_icloud_duplicate(dirpath, d):
                continue
            if rel == "" and d == "runtime" and not include_runtime:
                continue
            keep_dirs.append(d)
        dirnames[:] = keep_dirs
        for d in keep_dirs:
            target_dir = dst / (f"{rel}/{d}" if rel else d)
            target_dir.mkdir(parents=True, exist_ok=True)
            os.chmod(target_dir, 0o755)
        for fn in sorted(filenames):
            if is_icloud_duplicate(dirpath, fn):
                continue
            if rel in STATE_DIRS and fn != ".keep":
                continue  # 不带入日志 / PID / work / temp 运行态
            if rel == "conf" and (fn == "mgmt-users" or fn.startswith("mgmt-users.")
                                  or ".bak" in fn):
                continue  # 不带入管理面用户/口令与配置备份
            src = pathlib.Path(dirpath) / fn
            target = dst / (f"{rel}/{fn}" if rel else fn)
            if src.is_symlink():
                os.symlink(os.readlink(src), target)
                continue
            shutil.copyfile(src, target)
            mode = src.stat().st_mode
            os.chmod(target, 0o755 if (mode & 0o111) else 0o644)


# --------------------------------------------------------------------------- #
# 归档原语
# --------------------------------------------------------------------------- #
def _tarinfo(arcname: str, kind: str, mode: int, size: int, epoch: int) -> tarfile.TarInfo:
    ti = tarfile.TarInfo(arcname)
    ti.uid = ti.gid = 0
    ti.uname = ti.gname = "root"
    ti.mtime = epoch
    if kind == "dir":
        ti.type = tarfile.DIRTYPE
        ti.mode = 0o755
    elif kind == "symlink":
        ti.type = tarfile.SYMTYPE
        ti.mode = 0o777
    else:
        ti.type = tarfile.REGTYPE
        ti.mode = mode
        ti.size = size
    return ti


def collect_stage_entries(stage: pathlib.Path):
    """返回 [(arcname, path, kind)]：目录在前、文件在后，稳定排序；含根目录 `./`。"""
    entries = [("./", stage, "dir")]

    def walk(d: str) -> None:
        names = sorted(os.listdir(d))
        dirs = [n for n in names
                if not os.path.islink(os.path.join(d, n)) and os.path.isdir(os.path.join(d, n))]
        rest = [n for n in names if n not in dirs]
        for n in dirs:
            p = os.path.join(d, n)
            rel = os.path.relpath(p, stage).replace(os.sep, "/") + "/"
            entries.append(("./" + rel, pathlib.Path(p), "dir"))
            walk(p)
        for n in rest:
            p = os.path.join(d, n)
            rel = os.path.relpath(p, stage).replace(os.sep, "/")
            kind = "symlink" if os.path.islink(p) else "file"
            entries.append(("./" + rel, pathlib.Path(p), kind))

    walk(str(stage))
    return entries


def _gzip_bytes(raw: bytes, epoch: int) -> bytes:
    out = io.BytesIO()
    with gzip.GzipFile(fileobj=out, mode="wb", filename="", mtime=epoch, compresslevel=9) as gz:
        gz.write(raw)
    return out.getvalue()


def build_data_tar_gz(stage: pathlib.Path, epoch: int) -> bytes:
    raw = io.BytesIO()
    with tarfile.open(fileobj=raw, mode="w", format=tarfile.GNU_FORMAT) as tf:
        for arcname, path, kind in collect_stage_entries(stage):
            if kind == "dir":
                tf.addfile(_tarinfo(arcname, "dir", 0o755, 0, epoch))
            elif kind == "symlink":
                ti = _tarinfo(arcname, "symlink", 0o777, 0, epoch)
                ti.linkname = os.readlink(path)
                tf.addfile(ti)
            else:
                st = os.lstat(path)
                mode = 0o755 if (st.st_mode & 0o111) else 0o644
                ti = _tarinfo(arcname, "file", mode, st.st_size, epoch)
                with open(path, "rb") as fh:
                    tf.addfile(ti, fh)
    return _gzip_bytes(raw.getvalue(), epoch)


def build_control_tar_gz(control: str, md5sums: str, postinst: str, epoch: int) -> bytes:
    raw = io.BytesIO()
    with tarfile.open(fileobj=raw, mode="w", format=tarfile.GNU_FORMAT) as tf:
        tf.addfile(_tarinfo("./", "dir", 0o755, 0, epoch))
        for name, text, mode in (("./control", control, 0o644),
                                 ("./md5sums", md5sums, 0o644),
                                 ("./postinst", postinst, 0o755)):
            data = text.encode("utf-8")
            ti = _tarinfo(name, "file", mode, len(data), epoch)
            tf.addfile(ti, io.BytesIO(data))
    return _gzip_bytes(raw.getvalue(), epoch)


def write_ar(path: pathlib.Path, members, epoch: int) -> None:
    """写 GNU ar 归档（Debian 要求的 `!<arch>\\n` + 60 字节头）。members: [(name, bytes)]。"""
    with open(path, "wb") as fh:
        fh.write(b"!<arch>\n")
        for name, data in members:
            arname = name if name.endswith("/") else name + "/"
            if len(arname) > 16:
                raise ValueError(f"ar member name too long: {arname}")
            header = (f"{arname:<16}{epoch:<12}{0:<6}{0:<6}{'100644':<8}{len(data):<10}`\n").encode("ascii")
            assert len(header) == 60
            fh.write(header)
            fh.write(data)
            if len(data) % 2:
                fh.write(b"\n")


def read_ar(blob: bytes):
    """解析 ar 归档 → [(name, data)]（支持本脚本写出的短名成员）。"""
    if not blob.startswith(b"!<arch>\n"):
        raise ValueError("not an ar archive")
    pos = 8
    out = []
    while pos < len(blob):
        header = blob[pos:pos + 60]
        if len(header) < 60 or header[58:60] != b"`\n":
            raise ValueError(f"bad ar header at offset {pos}")
        pos += 60
        name = header[0:16].decode("ascii").rstrip()
        if name.endswith("/"):
            name = name[:-1]
        size = int(header[48:58].decode("ascii").strip())
        data = blob[pos:pos + size]
        pos += size
        if pos % 2:
            pos += 1
        out.append((name, data))
    return out


# --------------------------------------------------------------------------- #
# 构建
# --------------------------------------------------------------------------- #
def md5sums_for_stage(stage: pathlib.Path) -> str:
    lines = []
    for arcname, path, kind in collect_stage_entries(stage):
        if kind != "file":
            continue
        rel = arcname[2:] if arcname.startswith("./") else arcname
        h = hashlib.md5()
        with open(path, "rb") as fh:
            for chunk in iter(lambda: fh.read(1 << 20), b""):
                h.update(chunk)
        lines.append(f"{h.hexdigest()}  {rel}")
    return "\n".join(lines) + "\n"


def build_deb(version: str, out_dir: pathlib.Path, dist_home: pathlib.Path,
              arch: str = "all", epoch: int = DEFAULT_EPOCH,
              verify: bool = True, smoke: bool = False) -> pathlib.Path:
    debver = debian_version(version)
    out_dir.mkdir(parents=True, exist_ok=True)
    out_path = out_dir / f"owc-{version}_{arch}.deb"

    work = pathlib.Path(tempfile.mkdtemp(prefix="owc-deb-", dir="/tmp"))
    try:
        stage = work / "stage"
        payload = stage / PREFIX
        print(f"[deb] staging clean dist tree → {payload}", flush=True)
        copy_clean_tree(dist_home, payload, include_runtime=False)

        # /usr/bin/owc、/usr/bin/owc-cli：wrapper（不用 symlink —— bin/owc 以 $0 的 dirname
        # 推导 OWC_HOME，经 /usr/bin 的 symlink 调用会把 OWC_HOME 算成 /usr，故用显式 wrapper）。
        bindir = stage / "usr" / "bin"
        bindir.mkdir(parents=True, exist_ok=True)
        os.chmod(stage / "usr", 0o755)
        os.chmod(bindir, 0o755)
        (bindir / "owc").write_text(DEB_OWC_WRAPPER, encoding="utf-8")
        (bindir / "owc-cli").write_text(DEB_CLI_WRAPPER, encoding="utf-8")
        os.chmod(bindir / "owc", 0o755)
        os.chmod(bindir / "owc-cli", 0o755)

        # Installed-Size（KiB，dpkg 约定）
        total = 0
        for arcname, path, kind in collect_stage_entries(stage):
            if kind == "file":
                total += path.stat().st_size
        installed_kib = max(1, (total + 1023) // 1024)

        md5sums = md5sums_for_stage(stage)
        control = (
            f"Package: {PACKAGE}\n"
            f"Version: {debver}\n"
            f"Architecture: {arch}\n"
            f"Maintainer: {MAINTAINER}\n"
            f"Installed-Size: {installed_kib}\n"
            f"Depends: {DEPENDS}\n"
            f"Section: {SECTION}\n"
            f"Priority: {PRIORITY}\n"
            f"Homepage: {HOMEPAGE}\n"
            f"Description: {DESCRIPTION_SHORT}\n"
            f"{DESCRIPTION_LONG}\n"
        )

        print(f"[deb] packing data.tar.gz (payload {total / 1048576:.1f} MB, Installed-Size {installed_kib} KiB) …", flush=True)
        data_tgz = build_data_tar_gz(stage, epoch)
        control_tgz = build_control_tar_gz(control, md5sums, POSTINST, epoch)

        members = [("debian-binary", b"2.0\n"),
                   ("control.tar.gz", control_tgz),
                   ("data.tar.gz", data_tgz)]
        write_ar(out_path, members, epoch)
        print(f"[deb] wrote {out_path} ({out_path.stat().st_size / 1048576:.1f} MB)", flush=True)

        if verify:
            ok, checks = verify_deb(out_path, debver=debver, product_version=version, epoch=epoch,
                                    smoke=smoke)
            log = [f"=== OWC .deb structural verification @ {time.strftime('%Y-%m-%d %H:%M:%S')} ===",
                   f"file={out_path}",
                   f"size={out_path.stat().st_size} bytes",
                   f"sha256={sha256_file(out_path)}",
                   ""] + checks
            log_path = out_dir / "verify-deb.log"
            log_path.write_text("\n".join(log) + "\n", encoding="utf-8")
            for line in checks:
                print(line, flush=True)
            print(f"[deb] verify log → {log_path}", flush=True)
            if not ok:
                raise SystemExit("[deb] verification FAILED")
        return out_path
    finally:
        shutil.rmtree(work, ignore_errors=True)


def sha256_file(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def _free_ports(n: int) -> list[int]:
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


def _http_get(url: str, timeout: float = 3.0):
    try:
        with urllib.request.urlopen(url, timeout=timeout) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except Exception as e:  # noqa: BLE001
        return None, str(e)


def _smoke_deb_payload(home: pathlib.Path, product_version: str, chk, checks) -> bool:
    """用系统 Java 21 启动解包出的 /opt/owc 载荷，验证 health 200 → /hello/ 200 → stop。

    .deb 不含内置 runtime，故用 PATH/JAVA_HOME 中的外部 Java（需 21+）；没有 java 时记为 SKIP。
    使用动态空闲端口（不占用 8080/9080），不修改真实系统目录。
    """
    java = shutil.which("java")
    if not java:
        checks.append("[SKIP] payload runtime smoke: no `java` on PATH (needs Java 21; on Ubuntu/Debian "
                      "install default-jre-headless/openjdk-21-jre-headless; CI runs `dpkg -i` + `owc check`)")
        return True
    r = subprocess.run([java, "-version"], capture_output=True, text=True)
    first = (r.stderr or r.stdout).splitlines()[:1]
    checks.append(f"[INFO] payload runtime smoke uses external java: {java} — {first[0] if first else '?'}")
    hp, mp = _free_ports(2)
    cfg_path = home / "conf" / "server.json"
    owc_bin = home / "bin" / "owc"
    started = False
    try:
        cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
        cfg["connectors"][0]["port"] = hp
        cfg["connectors"][0]["bind"] = "127.0.0.1"
        cfg["management"]["port"] = mp
        cfg_path.write_text(json.dumps(cfg, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        shutil.copyfile(home / "examples" / "hello.war", home / "apps" / "hello.war")
        r = subprocess.run([str(owc_bin), "start"], cwd="/", capture_output=True, text=True, timeout=120)
        ok = chk(r.returncode == 0,
                 f"payload `owc start` (external Java 21, ports http={hp} mgmt={mp}) rc={r.returncode}: "
                 f"{r.stdout.strip()[:100]}")
        if not ok:
            return False
        started = True
        health = None
        deadline = time.time() + 40
        while time.time() < deadline:
            st, body = _http_get(f"http://127.0.0.1:{mp}/api/v1/health")
            if st == 200 and '"status":"UP"' in body.replace(" ", ""):
                health = body
                break
            time.sleep(0.4)
        ok &= chk(health is not None and f"OpenWeb Container/{product_version}" in health,
                  f"payload GET /api/v1/health → 200 UP {health[:100] if health else '(timeout)'}")
        hello = None
        deadline = time.time() + 60
        while time.time() < deadline:
            st, body = _http_get(f"http://127.0.0.1:{hp}/hello/")
            if st == 200 and "Hello from OpenWeb Container" in body:
                hello = body
                break
            time.sleep(0.5)
        ok &= chk(hello is not None,
                  "payload GET http://127.0.0.1:<http>/hello/ (after deploying examples/hello.war) "
                  "→ 200 Hello from OpenWeb Container")
        r = subprocess.run([str(owc_bin), "stop"], cwd="/", capture_output=True, text=True, timeout=150)
        ok &= chk(r.returncode == 0, f"payload `owc stop` rc={r.returncode}")
        started = False
        return bool(ok)
    except Exception as e:  # noqa: BLE001
        checks.append(f"[FAIL] payload runtime smoke raised: {e}")
        return False
    finally:
        if started:
            try:
                subprocess.run([str(owc_bin), "stop"], cwd="/", capture_output=True, text=True, timeout=150)
            except Exception:  # noqa: BLE001
                pass


# --------------------------------------------------------------------------- #
# 结构校验（当前环境无 dpkg：纯 Python 解析 + file/ar/tar 交叉检查）
# --------------------------------------------------------------------------- #
def verify_deb(deb_path: pathlib.Path, debver: str, product_version: str,
               epoch: int, smoke: bool = False):
    checks = []

    def chk(ok: bool, text: str) -> bool:
        checks.append(f"[{'PASS' if ok else 'FAIL'}] {text}")
        return ok

    ok = True
    blob = deb_path.read_bytes()

    # 1) ar 结构
    try:
        members = read_ar(blob)
        names = [m[0] for m in members]
        ok &= chk(names == ["debian-binary", "control.tar.gz", "data.tar.gz"],
                  f"ar members (Python parser): {names}")
        d = dict(members)
        ok &= chk(d.get("debian-binary") == b"2.0\n",
                  f"debian-binary == '2.0\\n' ({d.get('debian-binary')!r})")
        ok &= chk(len(blob) == 8 + sum(60 + len(m[1]) + (len(m[1]) % 2) for m in members),
                  "ar archive has no trailing garbage")
    except Exception as e:  # noqa: BLE001
        ok &= chk(False, f"ar parse: {e}")
        return False, checks

    # 2) 外部工具交叉验证：file / ar t
    file_out = ""
    if shutil.which("file"):
        r = subprocess.run(["file", "-b", str(deb_path)], capture_output=True, text=True)
        file_out = r.stdout.strip()
        ok &= chk("Debian binary package" in file_out,
                  f"file(1): {file_out}")
    else:
        checks.append("[SKIP] file(1) not available")

    ar_ok = False
    if shutil.which("ar"):
        r = subprocess.run(["ar", "t", str(deb_path)], capture_output=True, text=True)
        listed = [x.strip().rstrip("/") for x in r.stdout.splitlines() if x.strip()]
        ar_ok = r.returncode == 0 and listed == ["debian-binary", "control.tar.gz", "data.tar.gz"]
        ok &= chk(ar_ok, f"`ar t` (BSD ar): rc={r.returncode} members={listed} stderr={r.stderr.strip()[:120]!r}")
    else:
        checks.append("[SKIP] ar(1) not available")

    # 3) control.tar.gz
    try:
        ctl_bytes = d["control.tar.gz"]
        with tarfile.open(fileobj=io.BytesIO(ctl_bytes), mode="r:gz") as tf:
            ctl_names = tf.getnames()
            ok &= chk(all(n in ctl_names for n in ("./control", "./md5sums", "./postinst")),
                      f"control.tar.gz entries: {ctl_names}")
            control = tf.extractfile("./control").read().decode("utf-8")
            md5sums_txt = tf.extractfile("./md5sums").read().decode("utf-8")
            postinst = tf.extractfile("./postinst").read().decode("utf-8")
            p_info = tf.getmember("./postinst")
            ok &= chk((p_info.mode & 0o111) == 0o111,
                      f"control.tar.gz ./postinst executable mode={oct(p_info.mode)}")
        fields = {}
        for line in control.splitlines():
            if line and not line.startswith(" ") and ":" in line:
                k, v = line.split(":", 1)
                fields[k.strip()] = v.strip()
        ok &= chk(fields.get("Package") == "owc", f"control Package: {fields.get('Package')}")
        ok &= chk(fields.get("Version") == debver, f"control Version: {fields.get('Version')} (expected {debver})")
        ok &= chk(fields.get("Architecture") == "all", f"control Architecture: {fields.get('Architecture')}")
        ok &= chk(bool(fields.get("Maintainer")), f"control Maintainer: {fields.get('Maintainer')}")
        ok &= chk(bool(re.fullmatch(r"\d+", fields.get("Installed-Size", ""))),
                  f"control Installed-Size: {fields.get('Installed-Size')} KiB")
        dep = fields.get("Depends", "")
        ok &= chk("default-jre-headless (>= 21)" in dep and "openjdk-21-jre-headless" in dep,
                  f"control Depends: {dep}")
        ok &= chk(fields.get("Description", "").startswith("OpenWeb Container"),
                  f"control Description: {fields.get('Description')}")
    except Exception as e:  # noqa: BLE001
        ok &= chk(False, f"control.tar.gz parse: {e}")
        control = md5sums_txt = postinst = ""
        ctl_names = []

    # 4) data.tar.gz
    try:
        data_bytes = d["data.tar.gz"]
        with tarfile.open(fileobj=io.BytesIO(data_bytes), mode="r:gz") as tf:
            members_data = tf.getmembers()
        names_data = [m.name for m in members_data]
        file_members = {m.name: m for m in members_data if m.isfile()}
        ok &= chk("./opt/owc/bin/owc" in file_members, "payload contains ./opt/owc/bin/owc")
        ok &= chk("./opt/owc/bin/owc-cli" in file_members, "payload contains ./opt/owc/bin/owc-cli")
        ok &= chk("./opt/owc/conf/server.json" in file_members, "payload contains ./opt/owc/conf/server.json")
        ok &= chk("./opt/owc/VERSION" in file_members, "payload contains ./opt/owc/VERSION")
        ok &= chk(f"./opt/owc/lib/owc-bootstrap-{product_version}.jar" in file_members
                  or any(n.startswith("./opt/owc/lib/owc-bootstrap-") for n in file_members),
                  "payload contains ./opt/owc/lib/owc-bootstrap-*.jar")
        ok &= chk("./usr/bin/owc" in file_members, "payload contains ./usr/bin/owc wrapper")
        ok &= chk("./usr/bin/owc-cli" in file_members, "payload contains ./usr/bin/owc-cli wrapper")
        ok &= chk(not any(n == "./opt/owc/runtime" or n.startswith("./opt/owc/runtime/") for n in names_data),
                  "payload excludes macOS-only runtime/")
        ok &= chk(not any(n.endswith(".DS_Store") or "/._" in n or n.endswith("/._") for n in names_data),
                  "payload has no .DS_Store / AppleDouble files")
        bad_dups = []
        for n in names_data:
            base = n.rsplit("/", 1)[-1]
            if base and DUP_RE.match(base):
                m = DUP_RE.match(base)
                candidate = (n.rsplit("/", 1)[0] + "/" if "/" in n else "") + m.group(1) + (m.group(3) or "")
                if candidate in names_data:
                    bad_dups.append(n)
        ok &= chk(not bad_dups, f"payload has no iCloud duplicate copies ({bad_dups[:3]})")
        ok &= chk(not any(m.isfile() and "/logs/" in m.name and not m.name.endswith("/.keep")
                          for m in members_data),
                  "payload does not ship runtime logs")
        ok &= chk((file_members["./opt/owc/bin/owc"].mode & 0o111) == 0o111,
                  f"./opt/owc/bin/owc executable mode={oct(file_members['./opt/owc/bin/owc'].mode)}")
        ok &= chk((file_members["./opt/owc/bin/owc-cli"].mode & 0o111) == 0o111,
                  f"./opt/owc/bin/owc-cli executable mode={oct(file_members['./opt/owc/bin/owc-cli'].mode)}")
        ok &= chk((file_members["./usr/bin/owc"].mode & 0o111) == 0o111,
                  f"./usr/bin/owc executable mode={oct(file_members['./usr/bin/owc'].mode)}")
        ok &= chk((file_members["./usr/bin/owc-cli"].mode & 0o111) == 0o111,
                  f"./usr/bin/owc-cli executable mode={oct(file_members['./usr/bin/owc-cli'].mode)}")
        ok &= chk(all(m.uid == 0 and m.gid == 0 for m in members_data),
                  "all data.tar entries owned by root:root (uid=0, gid=0)")
        # VERSION 内容
        with tarfile.open(fileobj=io.BytesIO(data_bytes), mode="r:gz") as tf:
            ver_txt = tf.extractfile("./opt/owc/VERSION").read().decode("utf-8").strip()
            launcher_txt = tf.extractfile("./opt/owc/bin/owc").read().decode("utf-8", "replace")
            wrapper_txt = tf.extractfile("./usr/bin/owc").read().decode("utf-8", "replace")
            cli_wrapper_txt = tf.extractfile("./usr/bin/owc-cli").read().decode("utf-8", "replace")
        ok &= chk(ver_txt == f"OpenWeb Container/{product_version}",
                  f"payload VERSION: {ver_txt!r}")
        ok &= chk("/opt/owc/bin/owc" in wrapper_txt and "OWC_HOME=/opt/owc" in wrapper_txt,
                  "/usr/bin/owc wrapper execs /opt/owc/bin/owc with OWC_HOME=/opt/owc")
        ok &= chk("/opt/owc/bin/owc-cli" in cli_wrapper_txt,
                  "/usr/bin/owc-cli wrapper execs /opt/owc/bin/owc-cli")
        ok &= chk("owc.home" in launcher_txt and "OWC_HOME" in launcher_txt,
                  "bin/owc derives OWC_HOME from its own location (works at /opt/owc)")
        ok &= chk("JAVA_HOME" in launcher_txt and "command -v java" in launcher_txt,
                  "bin/owc falls back to JAVA_HOME / PATH java (no bundled runtime in .deb)")
        ok &= chk("owc-cli" in postinst and "chmod 755" in postinst,
                  "postinst chmods launchers")

        # 5) md5sums 校验：清单 ↔ payload 完全一致且哈希正确
        listed = {}
        for line in md5sums_txt.splitlines():
            if not line.strip():
                continue
            parts = line.split("  ", 1)
            if len(parts) != 2:
                bad_dups.append("bad md5sums line: " + line)
                continue
            listed[parts[1]] = parts[0]
        with tarfile.open(fileobj=io.BytesIO(data_bytes), mode="r:gz") as tf:
            actual = {}
            for m in tf.getmembers():
                if not m.isfile():
                    continue
                rel = m.name[2:] if m.name.startswith("./") else m.name
                h = hashlib.md5()
                f = tf.extractfile(m)
                for chunk in iter(lambda: f.read(1 << 20), b""):
                    h.update(chunk)
                actual[rel] = h.hexdigest()
        ok &= chk(set(listed) == set(actual),
                  f"md5sums covers exactly the payload regular files ({len(listed)} entries; "
                  f"missing={sorted(set(actual) - set(listed))[:3]}, extra={sorted(set(listed) - set(actual))[:3]})")
        mismatch = [p for p in listed if p in actual and listed[p] != actual[p]]
        ok &= chk(not mismatch, f"md5sums hashes match payload contents (mismatch={mismatch[:3]})")
        ok &= chk("opt/owc/bin/owc" in listed and "usr/bin/owc" in listed and "usr/bin/owc-cli" in listed,
                  "md5sums lists /opt/owc/bin/owc + /usr/bin wrappers")

        # 6) 用系统 tar 交叉检查（tar tzf）
        if shutil.which("tar"):
            with tempfile.TemporaryDirectory(prefix="owc-deb-verify-") as td:
                tdp = pathlib.Path(td)
                (tdp / "control.tar.gz").write_bytes(ctl_bytes)
                (tdp / "data.tar.gz").write_bytes(data_bytes)
                for name in ("control.tar.gz", "data.tar.gz"):
                    r = subprocess.run(["tar", "-tzf", str(tdp / name)], capture_output=True, text=True)
                    lines = [x for x in r.stdout.splitlines() if x.strip()]
                    ok &= chk(r.returncode == 0 and len(lines) > 0,
                              f"`tar tzf {name}`: rc={r.returncode}, {len(lines)} entries, stderr={r.stderr.strip()[:80]!r}")
                    if name == "data.tar.gz":
                        ok &= chk("./opt/owc/bin/owc" in lines and "./usr/bin/owc" in lines,
                                  "`tar tzf data.tar.gz` lists ./opt/owc/bin/owc and ./usr/bin/owc")
                    else:
                        ok &= chk("./control" in lines and "./md5sums" in lines and "./postinst" in lines,
                                  "`tar tzf control.tar.gz` lists ./control, ./md5sums, ./postinst")
                # 解包 data.tar.gz 到临时目录，验证落盘可执行位 + 直接跑 bin/owc version
                r = subprocess.run(["tar", "-xzf", str(tdp / "data.tar.gz"), "-C", str(tdp)],
                                   capture_output=True, text=True)
                ok &= chk(r.returncode == 0, f"`tar xzf data.tar.gz`: rc={r.returncode} stderr={r.stderr.strip()[:80]!r}")
                owc_bin = tdp / "opt/owc/bin/owc"
                ok &= chk(os.access(owc_bin, os.X_OK), "extracted opt/owc/bin/owc is executable on disk")
                rv = subprocess.run([str(owc_bin), "version"], cwd="/", capture_output=True, text=True, timeout=30)
                ok &= chk(rv.returncode == 0 and f"OpenWeb Container/{product_version}" in rv.stdout,
                          f"extracted `opt/owc/bin/owc version` → {rv.stdout.strip()!r} (rc={rv.returncode})")
                for w in ("usr/bin/owc", "usr/bin/owc-cli"):
                    r = subprocess.run(["sh", "-n", str(tdp / w)], capture_output=True, text=True)
                    ok &= chk(r.returncode == 0, f"`sh -n {w}` syntax OK")
                # wrapper 内容静态检查：指向 /opt/owc
                wv = (tdp / "opt/owc/bin/owc").read_text(encoding="utf-8", errors="replace")
                ok &= chk("runtime/bin/java" in wv,
                          "bin/owc prefers bundled runtime when present, else external Java 21")
                if smoke:
                    ok &= _smoke_deb_payload(tdp / "opt" / "owc", product_version, chk, checks)
                else:
                    checks.append("[SKIP] payload runtime smoke not requested "
                                  "(pass --smoke; requires a Java 21 runtime on PATH)")
    except Exception as e:  # noqa: BLE001
        ok &= chk(False, f"data.tar.gz parse: {e}")

    if not shutil.which("dpkg-deb"):
        checks.append("[NOTE] dpkg-deb/dpkg not available on this host (macOS) — "
                      "structural checks above done in Python + file/ar/tar; on Ubuntu/Debian CI run "
                      "`sudo dpkg -i dist/installers/*.deb && owc version && owc check`")
    return ok, checks


# --------------------------------------------------------------------------- #
# CLI
# --------------------------------------------------------------------------- #
def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="Build a Debian binary package for OWC without dpkg-deb/fpm.")
    ap.add_argument("--version", default=None, help="product version (default: pom.xml)")
    ap.add_argument("--out-dir", default=str(DEFAULT_OUT), help="output directory (default: dist/installers)")
    ap.add_argument("--dist-home", default=None, help="distribution tree (default: dist/owc-<version>)")
    ap.add_argument("--arch", default="all", choices=["all", "amd64", "arm64"],
                    help="Debian Architecture field (default all; payload is arch-independent jars)")
    ap.add_argument("--dist", dest="dist_mode", action="store_true",
                    help="build a distro-packaged .deb (same as default; kept for CLI symmetry)")
    ap.add_argument("--epoch", type=int, default=None,
                    help="mtime/SOURCE_DATE_EPOCH for reproducible archives (default 2026-12-26 UTC)")
    ap.add_argument("--no-verify", action="store_true", help="skip structural verification")
    ap.add_argument("--smoke", action="store_true",
                    help="after verification, run the extracted payload with external Java 21 "
                         "(start → health 200 → /hello/ 200 → stop; dynamic free ports)")
    args = ap.parse_args(argv)

    version = args.version or project_version()
    out_dir = pathlib.Path(args.out_dir).resolve()
    dist_home = pathlib.Path(args.dist_home).resolve() if args.dist_home else DIST / f"owc-{version}"
    if not dist_home.is_dir():
        print(f"[deb] distribution tree not found: {dist_home}", file=sys.stderr)
        return 1
    epoch = args.epoch if args.epoch is not None else int(os.environ.get("SOURCE_DATE_EPOCH", DEFAULT_EPOCH))
    try:
        build_deb(version, out_dir, dist_home, arch=args.arch, epoch=epoch,
                  verify=not args.no_verify, smoke=args.smoke and not args.no_verify)
    except SystemExit as e:
        msg = str(e)
        if "verification FAILED" in msg:
            return 1
        raise
    return 0


if __name__ == "__main__":
    sys.exit(main())
