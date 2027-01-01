#!/usr/bin/env python3
"""OWC 发行包装配脚本：从已构建产物 + 发行模板生成可运行发行目录与 tar.gz/zip。

产出（默认 dist/）：
  dist/owc-<version>/            （解压即可用；tar.gz/zip 的顶层目录）
    bin/    owc (sh) / owc.bat / owc.ps1 / owc-cli (sh) / owc-cli.bat
    runtime/ 内置精简 Java 21 运行时（jlink；当前构建平台；无需系统 JDK/JAVA_HOME/PATH）
    conf/   server.json + service/{systemd,launchd,windows} 样例
    lib/    全部运行时依赖 jar（owc-* 模块 + 第三方）
    examples/ hello.war（示例应用：context /hello + 默认映射 / → GET /hello/ → Hello from OpenWeb Container）
    apps/ logs/ work/ temp/  VERSION  README.md  LICENSE  NOTICE  THIRD-PARTY-NOTICES.md
  dist/owc-<version>.tar.gz、dist/owc-<version>.zip、dist/SHA256SUMS

用法：
  cd owc && source scripts/setup-env.sh
  python3 scripts/build-distribution.py            # 必要时自动 mvn install -DskipTests；默认含 runtime/
  python3 scripts/build-distribution.py --no-build # 复用已构建产物
  python3 scripts/build-distribution.py --no-runtime   # 不内置运行时（退回外部 JDK 21；旧行为）
  python3 scripts/build-distribution.py --runtime-dir DIR  # 使用预构建 runtime 目录（同平台 jlink 产物）

内置运行时由 `scripts/build-runtime.py`（jlink）生成到 `target/owc-runtime/` 后拷入 `runtime/`；
`bin/owc`/`bin/owc-cli` 与 Windows `owc.ps1`/`owc-cli.bat` 均优先使用它（OWC_JAVA_HOME 可显式覆盖）。
注意：jlink 产物是**平台相关**的（在哪个平台构建，runtime/ 就是该平台）；其它平台可用外部 Java 21，
或在该平台重跑 build-runtime.py / build-distribution.py。
"""
import argparse
import fnmatch
import hashlib
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tarfile
import time
import zipfile

from owc_platform import PLATFORMS, validate_runtime_for_host, validate_runtime_for_tag

ROOT = pathlib.Path(__file__).resolve().parent.parent
DIST = ROOT / "dist"
TEMPLATE = ROOT / "owc-distribution" / "src" / "main" / "dist"
RUNTIME_CACHE = ROOT / "target" / "owc-runtime"

# iCloud/FileProvider 会在同步目录里生成「name 2.ext」冲突副本；也会对无扩展名文件生成
# 「name 3」（如 runtime/lib/modules 3、legal/.../LICENSE 3、bin/java 3）。打包/拷贝时一律忽略，
# 避免把重复 jar/class/脚本/runtime 模块混进发行包（也避免误把同名副本当独立文件）。
_DUPE_RE = re.compile(r" \d+(\.[A-Za-z0-9]+)?$")


def _is_sync_noise(name: str) -> bool:
    return name == ".DS_Store" or name.startswith("._") or bool(_DUPE_RE.search(name))

WEB_XML = '''<?xml version="1.0" encoding="UTF-8"?>
<web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
  <servlet>
    <servlet-name>hello</servlet-name>
    <servlet-class>com.openweb.owc.examples.HelloServlet</servlet-class>
  </servlet>
  <servlet-mapping><servlet-name>hello</servlet-name><url-pattern>/</url-pattern></servlet-mapping>
</web-app>
'''


def run(cmd, timeout=900):
    return subprocess.run(cmd, cwd=str(ROOT), capture_output=True, text=True, timeout=timeout)


def mvn_cmd() -> list[str]:
    """定位 Maven；Windows 上 shutil.which 返回 mvn.cmd，需经 cmd /c 启动。"""
    exe = shutil.which("mvn") or "mvn"
    if sys.platform == "win32" and exe.lower().endswith((".cmd", ".bat")):
        return ["cmd", "/c", exe]
    return [exe]


def project_version() -> str:
    text = (ROOT / "pom.xml").read_text(encoding="utf-8")
    m = re.search(r"<artifactId>owc-parent</artifactId>\s*<version>([^<]+)</version>", text)
    if not m:
        m = re.search(r"<version>([^<]+)</version>", text)
    if not m:
        raise SystemExit("cannot detect project version from pom.xml")
    return m.group(1).strip()


def ensure_build(version: str):
    need = (not (ROOT / "owc-bootstrap" / "target" / "classes").is_dir()
            or not (ROOT / "owc-examples" / "target" / "classes").is_dir()
            or not (ROOT / "owc-cli" / "target" / "classes").is_dir())
    if need:
        print("[dist] building modules: mvn -B -q install -DskipTests …", flush=True)
        r = run([*mvn_cmd(), "-B", "-q", "install", "-DskipTests"], timeout=1200)
        if r.returncode != 0:
            sys.stderr.write(r.stdout[-2000:] + r.stderr[-2000:])
            raise SystemExit("mvn install -DskipTests failed")


def build_classpath_files(version: str):
    """生成 bootstrap 与 cli 两个运行时 classpath 文件（绝对路径，分号/冒号分隔）。"""
    boot_cp = ROOT / "target" / "runtime-classpath.txt"
    cli_cp = ROOT / "target" / "cli-classpath.txt"
    # 始终重建（版本升级后旧 classpath 指向旧版本 jar）
    r = run([*mvn_cmd(), "-B", "-q", "-pl", "owc-bootstrap", "dependency:build-classpath",
             "-DincludeScope=runtime", "-Dmdep.outputFile=" + str(boot_cp)], timeout=600)
    if r.returncode != 0 or not boot_cp.exists():
        sys.stderr.write(r.stdout[-1500:] + r.stderr[-1500:])
        raise SystemExit("bootstrap dependency:build-classpath failed")
    r = run([*mvn_cmd(), "-B", "-q", "-pl", "owc-cli", "dependency:build-classpath",
             "-DincludeScope=runtime", "-Dmdep.outputFile=" + str(cli_cp)], timeout=600)
    if r.returncode != 0 or not cli_cp.exists():
        sys.stderr.write(r.stdout[-1500:] + r.stderr[-1500:])
        raise SystemExit("cli dependency:build-classpath failed")
    return boot_cp, cli_cp


def collect_jars(version: str, boot_cp: pathlib.Path, cli_cp: pathlib.Path):
    jars = {}
    for cp_file in (boot_cp, cli_cp):
        for entry in cp_file.read_text().strip().split(os.pathsep):
            if entry.endswith(".jar") and pathlib.Path(entry).is_file():
                jars[pathlib.Path(entry).name] = pathlib.Path(entry)
    # 2026-12-28 修复：dependency:build-classpath 会解析到 ~/.m2 中的 owc-* 模块 jar；`mvn verify` 不 install，
    # 因此 `--no-build` 直接打包会混入旧 jar（曾导致 owc-waf 的 W-06 权限修复未进包）。所有自研模块一律优先
    # 使用本次构建的 target/<module>-<version>.jar（仅覆盖运行时 classpath 已包含的自研 jar 及本体/CLI/发行模块）。
    self_modules = {"owc-bootstrap", "owc-cli", "owc-distribution"}
    for target_jar in sorted(ROOT.glob(f"owc-*/target/owc-*-{version}.jar")):
        module = target_jar.parent.parent.name
        if target_jar.name in jars or module in self_modules:
            jars[target_jar.name] = target_jar
    # 自研模块 jar（非依赖列表中的本体）
    for module in ("owc-bootstrap", "owc-cli", "owc-distribution"):
        jar = ROOT / module / "target" / f"{module}-{version}.jar"
        if not jar.is_file():
            # 回退：用 classes 目录打包
            raise SystemExit(f"missing built jar: {jar} (run mvn install -DskipTests first)")
        jars[jar.name] = jar
    return dict(sorted(jars.items()))


def verify_default_root_war(war: pathlib.Path):
    """守卫：默认部署的 apps/ROOT.war 必须是 OWC 软件介绍/使用说明（root-demo）——不是其它应用。
    其它应用（demo / LegacyApp 等）用各自的 war 名部署到同名上下文（文件名=上下文路径），不得改名为 ROOT.war。"""
    if not war.is_file():
        raise SystemExit(f"missing default ROOT.war: {war}")
    names = set(zipfile.ZipFile(war).namelist())
    has_root_servlet = any(n.endswith("demos/root/RootServlet.class") for n in names)
    has_home = "WEB-INF/owc-home.html" in names
    if not (has_root_servlet and has_home):
        raise SystemExit(
            f"默认 ROOT.war 必须是 OWC 软件介绍/使用说明（root-demo：RootServlet + WEB-INF/owc-home.html），"
            f"但 {war} 不包含这些内容。其它应用请用各自的 war 名（servlet-demo.war / waf-demo.war / other-app.war …）"
            f"部署到同名上下文，不要改名为 ROOT.war。")


def build_example_war(target: pathlib.Path):
    classes = ROOT / "owc-examples" / "target" / "classes"
    if not classes.is_dir():
        raise SystemExit("owc-examples/target/classes missing (build first)")
    target.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("WEB-INF/web.xml", WEB_XML)
        for f in sorted(classes.rglob("*")):
            if f.is_file() and f.suffix == ".class" and not _is_sync_noise(f.name):
                z.write(f, "WEB-INF/classes/" + f.relative_to(classes).as_posix())
        z.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nImplementation-Title: OWC Example\n")
    print(f"[dist] example war: {target}", flush=True)


def copy_tree(src: pathlib.Path, dst: pathlib.Path, ignore_noise: bool = True):
    for item in src.rglob("*"):
        rel = item.relative_to(src)
        if ignore_noise and any(_is_sync_noise(part) for part in rel.parts):
            continue
        out = dst / rel
        if item.is_dir():
            out.mkdir(parents=True, exist_ok=True)
        else:
            out.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(item, out)


def normalize_permissions(home: pathlib.Path):
    """规范化发行树权限，不依赖构建机 checkout 权限 / umask。

    目录 755；带执行位的文件 755；其余文件 644。2026-12-29 实机验证发现：模板文件在
    权限较紧的工作区检出下为 600，旧实现仅做 `mode | 0o111`，导致归档里 bin/owc 为 711、
    conf/server.json / README / 服务样例为 600；以 root 解压到 /opt/owc 后非 root 运行用户
    读不到配置/脚本。这里显式归一化，保证任意源检出权限下产物一致。
    """
    home.chmod(0o755)
    exec_rel = {"bin/owc", "bin/owc-cli"}  # 即使源检出未带执行位也必须可执行
    for p in sorted(home.rglob("*")):
        if p.is_symlink():
            continue
        rel = p.relative_to(home).as_posix()
        if p.is_dir():
            p.chmod(0o755)
        elif p.is_file():
            p.chmod(0o755 if (rel in exec_rel or (p.stat().st_mode & 0o111)) else 0o644)


def _link_or_copy(src: str, dst: str):
    """优先硬链接（同卷时几乎零成本、内容只读不改），跨卷/不支持时回退为普通复制。"""
    try:
        os.link(os.path.realpath(src), dst)
    except OSError:
        shutil.copy2(src, dst)


def copy_runtime(src: pathlib.Path, dst: pathlib.Path):
    """拷贝 jlink 运行时到发行目录（deref 符号链接：legal/ 下是指向公共许可文本的链接；过滤同步副本）。"""
    def _ignore(dir_path, names):
        return {n for n in names if _is_sync_noise(n)}
    try:
        shutil.copytree(src, dst, symlinks=False, ignore=_ignore, copy_function=_link_or_copy)
    except Exception:  # noqa: BLE001 - 回退到标准复制，保证跨卷等场景可用
        shutil.rmtree(dst, ignore_errors=True)
        shutil.copytree(src, dst, symlinks=False, ignore=_ignore)


def build_runtime(force: bool, runtime_dir: str | None) -> pathlib.Path:
    """返回运行时目录：--runtime-dir 指定，或由 scripts/build-runtime.py（jlink）生成。"""
    if runtime_dir:
        src = pathlib.Path(runtime_dir).expanduser().resolve()
        # POSIX 平台为 bin/java，Windows 平台为 bin/java.exe（平台包交叉构建时允许传入任一）。
        if not any((src / "bin" / name).is_file() for name in ("java", "java.exe")):
            raise SystemExit(f"--runtime-dir 缺少 bin/java 或 bin/java.exe: {src}")
        return src
    script = ROOT / "scripts" / "build-runtime.py"
    if not script.is_file():
        raise SystemExit(f"missing {script}")
    cmd = [sys.executable, str(script), "--out", str(RUNTIME_CACHE)]
    if force:
        cmd.append("--force")
    print("[dist] building bundled runtime (jlink) …", flush=True)
    r = subprocess.run(cmd, cwd=str(ROOT), capture_output=True, text=True)
    sys.stdout.write(r.stdout)
    if r.returncode != 0:
        sys.stderr.write(r.stderr[-2000:])
        raise SystemExit("build-runtime.py failed (use --no-runtime to build a jars-only dist)")
    return RUNTIME_CACHE


def make_archive_tar(home: pathlib.Path, archive: pathlib.Path):
    def _filter(ti):
        # 归档期再过滤一层：即使 iCloud 在拷贝后、打包前于 home 内新建了冲突副本，也不进 tar。
        return None if _is_sync_noise(pathlib.Path(ti.name).name) else ti
    with tarfile.open(archive, "w:gz") as tf:
        tf.add(home, arcname=home.name, filter=_filter)


def make_archive_zip(home: pathlib.Path, archive: pathlib.Path):
    with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as z:
        for f in sorted(home.rglob("*")):
            rel = f.relative_to(home.parent)
            if any(_is_sync_noise(part) for part in rel.parts):
                continue
            z.write(f, rel.as_posix())


def sha256(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--no-build", action="store_true", help="skip mvn install -DskipTests")
    ap.add_argument("--no-runtime", action="store_true",
                    help="不内置 jlink 运行时（需外部 Java 21；旧行为）")
    ap.add_argument("--runtime-dir", default=None,
                    help="使用已构建的 jlink runtime 目录（同平台）而非重新生成")
    ap.add_argument("--force-runtime", action="store_true", help="强制重新 jlink 生成 runtime（忽略缓存）")
    ap.add_argument("--platform-tag", default=None,
                    help="生成平台发行包（需 --runtime-dir 指向匹配该平台的 runtime）："
                         "输出 dist/platforms/<tag>/owc-<ver>-<tag>.{tar.gz,zip}；"
                         "支持: " + ", ".join(sorted(PLATFORMS)))
    args = ap.parse_args()
    tag = args.platform_tag

    # 2026-12-26 R6 审查 F-B1（Blocker）：模板目录曾被 .gitignore 的 dist/ 吞掉 → 干净检出静默缺 bin/conf/examples。
    # 构建前显式校验模板完整（rglob 对不存在目录返回空迭代，旧实现不会报错）。
    required_template = [
        "README.md", "bin/owc", "bin/owc.ps1", "bin/owc.bat", "bin/owc-cli", "bin/owc-cli.bat",
        "conf/server.json", "conf/server.reference.jsonc", "conf/README.md",
        "conf/examples/server.https.jsonc", "conf/examples/server.management-remote.jsonc",
        "conf/examples/server.session-jdbc.jsonc", "conf/examples/server.dev-hot-reload.jsonc",
        "conf/examples/server.waf-block.jsonc", "conf/waf/README.md",
        "conf/waf/examples/exclusions.example.jsonc", "conf/waf/examples/blocklist.example.jsonc",
        "conf/realm.properties.example",
        "conf/service/launchd/com.openweb.owc.plist",
        "conf/service/systemd/owc.service", "conf/service/windows/owc-service.xml",
        "examples/README.md",
    ]
    missing_template = [rel for rel in required_template if not (TEMPLATE / rel).is_file()]
    if missing_template:
        raise SystemExit("[dist] distribution template incomplete (check .gitignore / git checkout): "
                + ", ".join(missing_template))
    # 2026-12-28 裸机跨平台修复（Windows 10 zh-CN / PowerShell 5.1）：
    # 无 BOM UTF-8 的 owc.ps1 在非 UTF-8 代码页（如 CP936）会被按 ANSI 解码，中文注释里的字节被误读成
    # 反引号/花括号等 → "Missing closing '}'" 解析失败（owc.bat 连 version 都跑不了）。必须 UTF-8 with BOM。
    ps1_template = TEMPLATE / "bin" / "owc.ps1"
    if not ps1_template.read_bytes().startswith(b"\xef\xbb\xbf"):
        raise SystemExit("[dist] bin/owc.ps1 必须为 UTF-8 with BOM（PowerShell 5.1 在 zh-CN 等非 UTF-8 locale "
                         "下解析含中文注释的脚本需要 BOM；否则 owc.bat 报 Missing closing '}'）")
    svc_template = TEMPLATE / "conf" / "service" / "windows" / "owc-service.xml"
    if "-Dowc.home" not in svc_template.read_text(encoding="utf-8"):
        raise SystemExit("[dist] Windows 服务样例 conf/service/windows/owc-service.xml 缺少 -Dowc.home"
                         "（与 POSIX bin/owc 一致；WAF 演示等读 owc.home 的组件依赖它）")

    version = project_version()
    print(f"[dist] OWC version: {version}", flush=True)
    if not args.no_build:
        ensure_build(version)
    else:
        for m in ("owc-bootstrap", "owc-cli", "owc-examples"):
            if not (ROOT / m / "target" / "classes").is_dir():
                raise SystemExit(f"{m}/target/classes missing; run without --no-build")
    # 需要 jar（mvn install 的 package 阶段产出）
    for m in ("owc-bootstrap", "owc-cli"):
        if not (ROOT / m / "target" / f"{m}-{version}.jar").is_file():
            r = run([*mvn_cmd(), "-B", "-q", "install", "-DskipTests"], timeout=1200)
            if r.returncode != 0:
                raise SystemExit("mvn install -DskipTests failed")
            break

    boot_cp, cli_cp = build_classpath_files(version)
    jars = collect_jars(version, boot_cp, cli_cp)

    if tag:
        if args.no_runtime:
            raise SystemExit("[dist] --platform-tag 需要内置平台 runtime，不能与 --no-runtime 同用")
        if not args.runtime_dir:
            raise SystemExit(f"[dist] --platform-tag {tag} 需要 --runtime-dir <平台 runtime>；"
                             f"可用 scripts/build-runtime.py --target {tag} --jmods-dir <目标JDK>/jmods 生成")
        validate_runtime_for_tag(args.runtime_dir, tag)
        out_dir = DIST / "platforms" / tag
        home = out_dir / f"owc-{version}"
    else:
        if args.runtime_dir and not args.no_runtime:
            validate_runtime_for_host(args.runtime_dir)
        out_dir = DIST
        home = DIST / f"owc-{version}"
    if home.exists():
        shutil.rmtree(home)
    home.mkdir(parents=True)
    # 1) 模板（bin/conf/examples）
    copy_tree(TEMPLATE, home)
    # 1.5) 内置精简 Java 运行时 runtime/（jlink；默认随包分发 → 无需系统 JDK / JAVA_HOME / PATH）
    runtime_meta = None
    if args.no_runtime:
        print("[dist] runtime: skipped (--no-runtime → 需要外部 Java 21 + JAVA_HOME/PATH)")
    else:
        runtime_src = build_runtime(args.force_runtime, args.runtime_dir)
        copy_runtime(runtime_src, home / "runtime")
        meta_file = home / "runtime" / "owc-runtime.json"
        if meta_file.is_file():
            try:
                runtime_meta = json.loads(meta_file.read_text(encoding="utf-8"))
            except Exception:  # noqa: BLE001
                runtime_meta = None
        rt_mb = sum(p.stat().st_size for p in (home / "runtime").rglob("*") if p.is_file()) / 1048576
        plat = ""
        if runtime_meta:
            plat = f" {runtime_meta.get('osName', '?')}/{runtime_meta.get('osArch', '?')} java {runtime_meta.get('javaVersion', '?')}"
        print(f"[dist] runtime: runtime/ ({rt_mb:.0f} MB,{plat})")
    # 2) 空运行目录
    for d in ("apps", "logs", "work", "temp"):
        (home / d).mkdir(parents=True, exist_ok=True)
        (home / d / ".keep").write_text("", encoding="utf-8")
    # 3) lib
    lib = home / "lib"
    lib.mkdir()
    for name, src in jars.items():
        shutil.copy2(src, lib / name)
    # 4) 示例 WAR
    build_example_war(home / "examples" / "hello.war")
    # 4.1) 演示 WAR（scripts/build-demo-wars.py → dist/demo-wars/*.war）→ examples/demos/
    demo_src = DIST / "demo-wars"
    demo_wars = sorted(w for w in demo_src.glob("*.war") if not _is_sync_noise(w.name)) \
        if demo_src.is_dir() else []
    if demo_wars:
        demos_dir = home / "examples" / "demos"
        demos_dir.mkdir(parents=True, exist_ok=True)
        for w in demo_wars:
            shutil.copy2(w, demos_dir / w.name)
        print(f"[dist] demos: {len(demo_wars)} WARs → examples/demos/")
        # 4.2) 默认部署的 ROOT 应用（欢迎 / 演示导航 / 使用说明）→ apps/ROOT.war
        root_war = demos_dir / "ROOT.war"
        if root_war.is_file():
            verify_default_root_war(root_war)  # 必须 root-demo（OWC 介绍/使用说明），拒绝其它应用冒充 ROOT
            shutil.copy2(root_war, home / "apps" / "ROOT.war")
            print("[dist] root app: apps/ROOT.war（root-demo：OWC 介绍/使用说明 → http://127.0.0.1:8080/）")
        else:
            raise SystemExit("missing examples/demos/ROOT.war（应由 build-demo-wars.py 的 root-demo 生成）")
    else:
        raise SystemExit("missing dist/demo-wars/ROOT.war；请先构建 owc-demos（root-demo → ROOT.war）")
    # 5) VERSION / LICENSE / NOTICE / THIRD-PARTY-NOTICES / README
    (home / "VERSION").write_text(f"OpenWeb Container/{version}\n", encoding="utf-8")
    license_src = ROOT / "LICENSE"
    if not license_src.is_file():
        raise SystemExit("missing LICENSE at repository root")
    shutil.copy2(license_src, home / "LICENSE")
    # Apache-2.0 合规：发行包必须随附 NOTICE 与第三方声明（缺失即失败，避免产生不合规发行物）
    for notice_name in ("NOTICE", "THIRD-PARTY-NOTICES.md"):
        notice_src = ROOT / notice_name
        if not notice_src.is_file():
            raise SystemExit(f"missing {notice_name} at repository root; cannot build compliant distribution")
        shutil.copy2(notice_src, home / notice_name)
    readme = ROOT / "owc-distribution" / "src" / "main" / "dist" / "README.md"
    if readme.is_file():
        shutil.copy2(readme, home / "README.md")
    # 5.1) 全面配置参考：随发行包根目录发布 CONFIGURATION.md（与 docs/deployment/configuration.md 同源）
    config_ref = ROOT / "docs" / "deployment" / "configuration.md"
    if not config_ref.is_file():
        raise SystemExit("missing docs/deployment/configuration.md (run scripts/check-config-docs.py)")
    shutil.copy2(config_ref, home / "CONFIGURATION.md")
    if tag:
        rp = home / "README.md"
        if rp.is_file():
            rp.write_text(rp.read_text(encoding="utf-8").rstrip("\n")
                          + f"\n\n## 平台发行包\n\n本包为平台发行包 `{tag}`：`runtime/` 内置 {tag} 平台 Java 21 运行时"
                            "（jlink 精简；解压即用，无需安装 JDK/JAVA_HOME/PATH）。\n", encoding="utf-8")
    # 6) 权限规范化（目录 755；可执行文件 755；其余 644；不依赖源检出权限/umask）
    normalize_permissions(home)

    # 6.5) SBOM（CycloneDX 1.5）—— 必须在归档前生成，确保 sbom/ 随 tar/zip 分发
    sbom_script = ROOT / "scripts" / "generate-sbom.py"
    if sbom_script.is_file():
        r = subprocess.run([sys.executable, str(sbom_script), "--version", version],
                           cwd=str(ROOT), capture_output=True, text=True)
        sys.stdout.write(r.stdout)
        if r.returncode != 0:
            sys.stderr.write(r.stderr)
            raise SystemExit("generate-sbom failed")
        sbom_file = DIST / "sbom" / f"owc-{version}.cdx.json"
        if not sbom_file.is_file():
            raise SystemExit(f"missing SBOM after generation: {sbom_file}")
        # 平台包（--platform-tag）的 home 在 dist/platforms/<tag>/ 下，必须显式复制 SBOM；
        # generate-sbom.py 只写 dist/sbom/ 与主发行目录 dist/owc-<version>/sbom/。
        (home / "sbom").mkdir(exist_ok=True)
        shutil.copy2(sbom_file, home / "sbom" / sbom_file.name)
        os.chmod(home / "sbom" / sbom_file.name, 0o644)

    # 7) 归档 + 校验
    out_dir.mkdir(parents=True, exist_ok=True)
    suffix = f"-{tag}" if tag else ""
    base_name = f"owc-{version}{suffix}"
    tar_path = out_dir / f"{base_name}.tar.gz"
    zip_path = out_dir / f"{base_name}.zip"
    make_archive_tar(home, tar_path)
    make_archive_zip(home, zip_path)
    sums = out_dir / "SHA256SUMS"
    lines = [f"{sha256(tar_path)}  {tar_path.name}", f"{sha256(zip_path)}  {zip_path.name}"]
    sums.write_text("\n".join(lines) + "\n", encoding="utf-8")

    jar_mb = sum(p.stat().st_size for p in lib.iterdir() if p.is_file()) / 1048576
    rt_mb = sum(p.stat().st_size for p in (home / "runtime").rglob("*") if p.is_file()) / 1048576 \
        if (home / "runtime").is_dir() else 0.0
    print(f"[dist] home : {home.relative_to(ROOT)}  ({len(jars)} jars {jar_mb:.1f} MB"
          + (f", runtime {rt_mb:.0f} MB" if rt_mb else ", no runtime") + ")")
    print(f"[dist] tar  : {tar_path.relative_to(ROOT)}  ({tar_path.stat().st_size / 1048576:.1f} MB)")
    print(f"[dist] zip  : {zip_path.relative_to(ROOT)}  ({zip_path.stat().st_size / 1048576:.1f} MB)")
    print(f"[dist] sums : {sums.relative_to(ROOT)}")
    print(f"[dist] artifacts:\n" + "\n".join("  " + l for l in lines))


if __name__ == "__main__":
    main()
