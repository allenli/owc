#!/usr/bin/env python3
"""构建 OWC 内置精简 Java 运行时（jlink），供发行包 `runtime/` 随包分发。

目的：发行包「解压即用」——不依赖操作系统的 JDK / JAVA_HOME / PATH。`bin/owc`、`bin/owc-cli`
（以及 Windows 的 `owc.ps1` / `owc-cli.bat`）优先使用 `$OWC_HOME/runtime/bin/java`。

产出（默认 `target/owc-runtime/`）：
  bin/java, conf/, legal/, lib/ (modules、server/libjvm…), release, owc-runtime.json
  由 jlink 从当前构建机 JDK 21 生成，**平台相关**（Darwin arm64 / Linux x86_64 / Windows x64 …）：
  在哪个平台构建发行包，就把该平台对应的运行时装进 `runtime/`；其它平台仍可用外部 Java 21（JAVA_HOME/PATH）
  或在该平台重新执行 `python3 scripts/build-runtime.py && python3 scripts/build-distribution.py --no-build`。

  交叉构建（2026-12-28 起）：`--target linux-x64|windows-x64|macos-arm64|macos-x64 --jmods-dir <目标JDK>/jmods`
  可在构建机用目标平台 JDK 的 jmods 生成目标平台 runtime（配 build-distribution.py --platform-tag 打平台发行包，
  使 Linux/Windows 生产也无需安装 JDK）。

模块清单（`MODULES`）说明：
  - java.base / java.logging / java.xml / java.naming / java.sql / java.management / java.net.http /
    java.compiler / java.desktop / java.instrument：jdeps 对 lib/*.jar 的模块依赖 + OWC 运行期使用；
  - **java.rmi**：LegacyApp（Quartz/Spring 定时任务 Job 接口）等应用会引用 `java.rmi.Remote`（实测 LegacyApp 缺它
    会导致 5 个 Quartz 定时任务初始化失败 → 补入；jlink 会解析其传递依赖）；
  - **jdk.compiler**：JSP 编译用 `javax.tools.ToolProvider.getSystemJavaCompiler()`（仅 java.compiler API 不够）；
  - jdk.crypto.ec：HTTPS/TLS 的 ECDHE 套件；jdk.charsets：GBK/GB2312 等中文编码；
    jdk.localedata：完整 locale（中文日期/数字格式）；jdk.unsupported：sun.misc.Unsafe（部分依赖库用）；
    jdk.zipfs / jdk.net / jdk.management / jdk.naming.dns：常用扩展能力（体积小）。
  - 不含：javac 之外的 jdk.* 开发工具、jshell、jfr、desktop 的 AWT 本机库按需保留（java.desktop 模块被
    jakarta.el/expressly/owc-jsp 引用，无法省）。
  - 简化：--strip-debug、--no-man-pages、--no-header-files、--compress zip-9；
    删除 `lib/ct.sym`（javac 的跨版本 API 符号表，~10MB；OWC 的 JSP 编译不使用 --release，实测可删）。

用法：
  cd owc && source scripts/setup-env.sh
  python3 scripts/build-runtime.py                # → target/owc-runtime
  python3 scripts/build-runtime.py --out DIR --force
"""
import argparse
import json
import os
import platform
import pathlib
import re
import shutil
import subprocess
import sys
import time

ROOT = pathlib.Path(__file__).resolve().parent.parent
DEFAULT_OUT = ROOT / "target" / "owc-runtime"


def exe_name(name: str) -> str:
    """JDK 可执行文件名：Windows 带 .exe，其余平台不带。"""
    return name + ".exe" if os.name == "nt" else name

# 见模块说明；如需更小体积可自行删减并用 scripts/smoke-distribution.py / JSP 页面验证。
MODULES = [
    "java.base",
    "java.logging",
    "java.xml",
    "java.naming",
    "java.sql",
    "java.management",
    "java.net.http",
    # 2026-12-28 LegacyApp 8.5.7.2 实测：Oracle JDBC (oracle.net.ano.Ano) 需要 org.ietf.jgss.GSSException；
    # 精简 runtime 缺 java.security.jgss → 数据源初始化 NoClassDefFoundError（仅 SQL Server 路径未暴露）。补 jgss + sasl。
    "java.security.jgss",
    "java.security.sasl",
    # 2026-12-28 LegacyApp 8.5.7.2：javax.script.ScriptException（java.scripting）、Oracle 可能的 javax.sql.rowset
    "java.scripting",
    "java.sql.rowset",
    "java.compiler",
    "java.desktop",
    "java.instrument",
    "java.rmi",
    "jdk.compiler",
    "jdk.crypto.ec",
    "jdk.charsets",
    "jdk.localedata",
    "jdk.unsupported",
    "jdk.zipfs",
    "jdk.net",
    "jdk.management",
    "jdk.naming.dns",
]
COMPRESS = "zip-9"

# 平台标签 → (java `os.name`, java `os.arch`) 期望；与发行包 runtime/owc-runtime.json 对齐（用于校验平台匹配）。
# 交叉构建：在任意平台用目标平台 JDK 的 jmods 做 jlink（--module-path <target-jdk>/jmods）。
TARGETS = {
    "linux-x64": ("Linux", "amd64"),
    "windows-x64": ("Windows", "amd64"),
    "macos-arm64": ("Mac OS X", "aarch64"),
    "macos-x64": ("Mac OS X", "x86_64"),
}


def _arch_matches(release_arch: str, expected: str) -> bool:
    """release 文件的 OS_ARCH（x86_64/amd64、aarch64/arm64）与期望 arch 的宽松比较。"""
    norm = {"x86_64": "amd64", "x64": "amd64", "arm64": "aarch64", "amd64": "amd64", "aarch64": "aarch64"}
    return norm.get(release_arch.strip().lower(), release_arch.strip().lower()) == norm.get(expected, expected)


def binary_ok(java_bin: pathlib.Path, target: str) -> bool:
    """交叉构建产物不能在本机执行 → 校验目标 java 二进制魔数（ELF / PE / Mach-O）。"""
    try:
        head = java_bin.read_bytes()[:4]
    except OSError:
        return False
    if target.startswith("linux"):
        return head[:4] == b"\x7fELF"
    if target.startswith("windows"):
        return head[:2] == b"MZ"
    if target.startswith("macos"):
        return head in (b"\xcf\xfa\xed\xfe", b"\xce\xfa\xed\xfe", b"\xfe\xed\xfa\xcf", b"\xfe\xed\xfa\xce")
    return False


def find_jdk_home() -> pathlib.Path:
    """定位含 jlink 的 JDK 21（OWC_JAVA_HOME → JAVA_HOME → PATH → 常见路径）。"""
    cands = []
    if os.environ.get("OWC_JAVA_HOME"):
        cands.append(pathlib.Path(os.environ["OWC_JAVA_HOME"]))
    if os.environ.get("JAVA_HOME"):
        cands.append(pathlib.Path(os.environ["JAVA_HOME"]))
    w = shutil.which("jlink")
    if w:
        cands.append(pathlib.Path(w).resolve().parent.parent)
    cands += [
        ROOT.parent / ".owc-tools" / "jdk-21.0.13+9" / "Contents" / "Home",
        pathlib.Path("/Library/Java/JavaVirtualMachines"),
    ]
    for c in cands:
        try:
            if (c / "bin" / exe_name("jlink")).is_file() and (c / "bin" / exe_name("java")).is_file():
                return c
        except OSError:
            pass
    raise SystemExit("未找到 JDK 21（需要 jlink）：请 source scripts/setup-env.sh 或设置 JAVA_HOME/OWC_JAVA_HOME")


def run(cmd, **kw):
    return subprocess.run(cmd, capture_output=True, text=True, **kw)


def read_release(runtime: pathlib.Path) -> dict:
    out = {}
    rel = runtime / "release"
    if rel.is_file():
        for line in rel.read_text(encoding="utf-8", errors="replace").splitlines():
            if "=" in line:
                k, v = line.split("=", 1)
                out[k.strip()] = v.strip().strip('"')
    return out


def java_props(java_bin: pathlib.Path) -> dict:
    """从 `java -XshowSettings:properties -version` 取 os.name/os.arch/vendor/runtime 版本（release 文件不含）。"""
    r = run([str(java_bin), "-XshowSettings:properties", "-version"])
    out = {}
    for line in ((r.stderr or "") + (r.stdout or "")).splitlines():
        m = re.match(r"\s*([A-Za-z0-9_.]+) = (.*)$", line)
        if m:
            out[m.group(1)] = m.group(2).strip()
    return out


def jdk_version(java_home: pathlib.Path) -> str:
    r = run([str(java_home / "bin" / exe_name("java")), "-version"])
    text = (r.stderr or "") + (r.stdout or "")
    m = re.search(r'version "([^"]+)"', text)
    return m.group(1) if m else "unknown"


def main():
    ap = argparse.ArgumentParser(description="构建 OWC 内置精简 Java 运行时（jlink）")
    ap.add_argument("--out", default=None,
                    help="输出目录（默认 current: target/owc-runtime；交叉: target/owc-runtime-<target>）")
    ap.add_argument("--force", action="store_true", help="即使已存在也重建")
    ap.add_argument("--keep-ct-sym", action="store_true", help="保留 lib/ct.sym（默认删除以节省 ~10MB）")
    ap.add_argument("--compress", default=COMPRESS, help="jlink --compress 值（默认 zip-9）")
    ap.add_argument("--target", default="current", choices=["current"] + sorted(TARGETS),
                    help="目标平台（默认 current=本机；非 current 需 --jmods-dir，在构建机交叉 jlink 出平台 runtime）")
    ap.add_argument("--jmods-dir", default=None,
                    help="交叉构建时目标平台 JDK 的 jmods 目录（例如 <target-jdk>/jmods；需与目标 JDK 同版本）")
    ap.add_argument("--jdk-release", default=None,
                    help="交叉构建时目标 JDK 的 release 文件（默认取 <jmods-dir>/../release）")
    args = ap.parse_args()
    cross = args.target != "current"
    default_out = (ROOT / "target" / f"owc-runtime-{args.target}") if cross else DEFAULT_OUT
    out = pathlib.Path(args.out) if args.out else default_out
    if out.is_absolute() is False:
        out = (ROOT / out).resolve()
    jmods_dir = None
    target_rel = {}
    if cross:
        if not args.jmods_dir:
            raise SystemExit(f"[runtime] --target {args.target} 需要 --jmods-dir <目标平台 JDK>/jmods（交叉 jlink）")
        jmods_dir = pathlib.Path(args.jmods_dir).expanduser().resolve()
        if not (jmods_dir / "java.base.jmod").is_file():
            raise SystemExit(f"[runtime] 无效 jmods 目录（缺 java.base.jmod）: {jmods_dir}")
        rel_file = pathlib.Path(args.jdk_release).expanduser().resolve() if args.jdk_release else jmods_dir.parent / "release"
        target_rel = read_release(rel_file.parent) if rel_file.is_file() else {}
        if not target_rel:
            sys.stderr.write(f"[runtime] 警告：未找到目标 JDK release 文件（{rel_file}）；osName/osArch 将从平台标签推断\n")
    jdk = find_jdk_home()
    if out.exists():
        reusable = False
        meta_path = out / "owc-runtime.json"
        bin_java = out / "bin" / ("java.exe" if args.target.startswith("windows") else "java")
        if not args.force and meta_path.is_file() and bin_java.is_file():
            try:
                meta = json.loads(meta_path.read_text(encoding="utf-8"))
                same_target = (meta.get("target") == args.target) or (
                    args.target == "current" and meta.get("target") in (None, "current"))
                reusable = (meta.get("modules") == MODULES and meta.get("compress") == args.compress
                            and same_target)
            except Exception:  # noqa: BLE001
                reusable = False
        if reusable:
            print(f"[runtime] 复用已有运行时（模块清单/目标平台未变）: {out}")
            return
        shutil.rmtree(out)
    jlink = jdk / "bin" / exe_name("jlink")
    jv = jdk_version(jdk)
    if not jv.startswith("21"):
        sys.stderr.write(f"[runtime] 警告：jlink 来自 JDK {jv}（OWC 适配 21）\n")
    tmp = out.parent / (out.name + ".building")
    if tmp.exists():
        shutil.rmtree(tmp)
    tmp.parent.mkdir(parents=True, exist_ok=True)
    t0 = time.time()
    cmd = [str(jlink)]
    if cross:
        # 交叉 jlink：用目标平台 JDK 的 jmods 生成目标平台 runtime（jlink 在构建机运行）。
        cmd += ["--module-path", str(jmods_dir)]
    cmd += ["--add-modules", ",".join(MODULES), "--strip-debug", "--no-man-pages",
            "--no-header-files", "--compress", args.compress, "--output", str(tmp)]
    tag_note = f" target={args.target}" if cross else ""
    print(f"[runtime] jlink ({jv}){tag_note} … modules={len(MODULES)} compress={args.compress}", flush=True)
    r = run(cmd)
    if r.returncode != 0:
        sys.stderr.write((r.stdout or "")[-1500:] + (r.stderr or "")[-1500:])
        raise SystemExit("[runtime] jlink 失败")
    removed_ct = False
    ct = tmp / "lib" / "ct.sym"
    if ct.exists() and not args.keep_ct_sym:
        ct.unlink()
        removed_ct = True
    # 元数据（供 owc version/排障/文档引用；不参与运行）
    rel = read_release(tmp)
    resolved = rel.get("MODULES", "").split()
    if cross:
        tos, tarch = TARGETS[args.target]
        java_bin = tmp / "bin" / ("java.exe" if args.target.startswith("windows") else "java")
        if not java_bin.is_file() or not binary_ok(java_bin, args.target):
            raise SystemExit(f"[runtime] 交叉产物不符合目标平台 {args.target}（{java_bin} 缺失或魔数不符）")
        rel_os = target_rel.get("OS_NAME", tos)
        rel_arch = target_rel.get("OS_ARCH", tarch)
        if rel_os != tos or not _arch_matches(rel_arch, tarch):
            raise SystemExit(f"[runtime] --target {args.target} 与 jmods 平台不符："
                             f"release os={rel_os}/{rel_arch}；期望 {tos}/{tarch}")
        meta = {
            "name": "owc-runtime",
            "description": f"OWC 内置精简 Java 运行时（jlink 交叉生成；目标平台 {args.target}；随发行包分发，无需系统 JDK）",
            "jdkVersion": target_rel.get("JAVA_VERSION", rel.get("JAVA_VERSION", "unknown")),
            "javaVersion": rel.get("JAVA_VERSION", target_rel.get("JAVA_VERSION", "unknown")),
            "javaRuntimeVersion": target_rel.get("JAVA_RUNTIME_VERSION", rel.get("JAVA_VERSION", "unknown")),
            "vendor": target_rel.get("IMPLEMENTOR", "unknown"),
            "osName": rel_os,
            "osArch": rel_arch,
            "target": args.target,
            "crossBuilt": True,
            "buildHost": f"{platform.system()} {platform.machine()} / jlink {jv}",
            "modules": MODULES,
            "resolvedModules": resolved,
            "compress": args.compress,
            "stripped": ["debug", "man-pages", "header-files"] + (["ct.sym"] if removed_ct else []),
            "builtAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        }
        (tmp / "owc-runtime.json").write_text(json.dumps(meta, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    else:
        props = java_props(tmp / "bin" / exe_name("java"))
        meta = {
            "name": "owc-runtime",
            "description": "OWC 内置精简 Java 运行时（jlink 生成；随发行包分发，无需系统 JDK）",
            "jdkVersion": jv,
            "javaVersion": rel.get("JAVA_VERSION", "unknown"),
            "javaRuntimeVersion": props.get("java.runtime.version", "unknown"),
            "vendor": props.get("java.vendor", "unknown"),
            "osName": props.get("os.name", "unknown"),
            "osArch": props.get("os.arch", "unknown"),
            "target": "current",
            "modules": MODULES,
            "resolvedModules": resolved,
            "compress": args.compress,
            "stripped": ["debug", "man-pages", "header-files"] + (["ct.sym"] if removed_ct else []),
            "builtAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        }
        (tmp / "owc-runtime.json").write_text(json.dumps(meta, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        # 自检：二进制可执行 + 版本
        v = run([str(tmp / "bin" / exe_name("java")), "-version"])
        if v.returncode != 0:
            sys.stderr.write((v.stderr or "")[-800:])
            raise SystemExit("[runtime] 生成的 java 不可执行")
    tmp.rename(out)
    size_mb = sum(p.stat().st_size for p in out.rglob("*") if p.is_file()) / 1048576
    print(f"[runtime] {out.relative_to(ROOT) if out.is_relative_to(ROOT) else out}  "
          f"({size_mb:.0f} MB, modules={len(MODULES)}, {time.time() - t0:.1f}s)")
    print(f"[runtime] platform={meta['osName']}/{meta['osArch']} java={meta['javaVersion']}"
          + (f" (cross target={args.target})" if cross else ""))


if __name__ == "__main__":
    main()
