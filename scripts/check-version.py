#!/usr/bin/env python3
"""OWC 版本一致性检查（2026-12-26；「版本变更联动」门禁）。

背景（用户 2026-12-26 指令）：后续较大变化先评估是否变更版本；**一旦版本变化**，所有文档内容与
发布成果都要相应修订。本脚本把「版本变更联动」变成可执行检查，纳入 `ci-gates.py` 基础门禁。

检查项：
  1. 版本号来源：根 `pom.xml` 的 <version> ↔ `owc-core/.../Version.java`（MAJOR/MINOR/PATCH/SUFFIX）
     ↔ 全部 pom（根 + `owc-*/pom.xml` 含 owc-demos + `owc-demos/*/pom.xml`）。
  2. 关键文档/门户含当前版本：门户 `owc-home.html` / `CHANGELOG.md` /
     `docs/releases/compat-matrix-<base>.md`；README 含 base 版本；
     全仓 `compat-matrix-<ver>.md` 引用一律指向当前 base 版本（版本变更后改文件名+所有链接）。
  3. docker/Dockerfile · docker/docker-compose.yml · docker/k8s/owc.yaml 的镜像 tag
     含当前版本。
  4. `dist/` 发布产物（若已构建）：
     - 文件名/`SHA256SUMS`/`external/MANIFEST.json`/`sbom` 对应当前版本；无旧版本残留文件；
     - 三套 `SHA256SUMS` 重新计算校验一致；
     - 每个发布 sha256 的 8 位前缀已回写到 `CHANGELOG.md`。
  5. git tag `v<version>` 存在且指向 HEAD（缺失/滞后 → WARN，不阻断；发布/快照提交时须移动 tag）。

用法（项目根）：
  python3 scripts/check-version.py [--verbose]
退出码：0 = 无 FAIL（WARN 不阻断）；1 = 存在 FAIL。
"""
import argparse
import ast
import hashlib
import io
import json
import pathlib
import re
import subprocess
import sys
import tokenize
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parent.parent
DIST = ROOT / "dist"
PORTAL = ROOT / "owc-demos" / "root-demo" / "src" / "main" / "webapp" / "WEB-INF" / "owc-home.html"
VERSION_JAVA = ROOT / "owc-core" / "src" / "main" / "java" / "com" / "openweb" / "owc" / "core" / "Version.java"
DOC_SHAS = ("CHANGELOG.md",)
DOCKER_FILES = ("docker/Dockerfile", "docker/docker-compose.yml", "docker/k8s/owc.yaml")


class Checks:
    def __init__(self, verbose=False):
        self.verbose = verbose
        self.fails = []
        self.warns = []
        self.passes = []

    def ok(self, msg):
        self.passes.append(msg)
        print(f"[PASS] {msg}")

    def fail(self, msg):
        self.fails.append(msg)
        print(f"[FAIL] {msg}")

    def warn(self, msg):
        self.warns.append(msg)
        print(f"[WARN] {msg}")

    def info(self, msg):
        if self.verbose:
            print(f"[INFO] {msg}")


def pom_version(path):
    """返回 pom 声明的版本：project/<version>，否则 <parent>/<version>（模块继承父版本）；都无→None。"""
    try:
        tree = ET.parse(path)
    except ET.ParseError as e:
        return f"__PARSE_ERROR__:{e}"
    root = tree.getroot()
    v = root.find("{*}version")
    if v is None:
        v = root.find("{*}parent/{*}version")
    return v.text.strip() if v is not None and v.text else None


def read(path, encoding="utf-8"):
    try:
        return pathlib.Path(path).read_text(encoding=encoding, errors="replace")
    except OSError:
        return ""


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def parse_sha256sums(path):
    """返回 [(hex, name)]；忽略空行/注释。"""
    out = []
    for line in read(path).splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        m = re.match(r"^([0-9a-fA-F]{64})\s+\*?(.+)$", line)
        if m:
            out.append((m.group(1).lower(), m.group(2).strip()))
    return out


# ---- 3.5 版本字面量扫描（R9-TEST-03）的常量与辅助函数 ----
VERSION_LITERAL_RE = re.compile(r"(?<![\d.])(\d+\.\d+\.\d+)(?![\d.])")
# 非 OWC 产品版本的合法字面量（第三方依赖/工具版本、jpackage bundle 版本）；新增条目须带理由。
VERSION_LITERAL_ALLOWLIST = {
    "1.0.0": "jpackage macOS bundle 版本（BUNDLE_VERSION；首数字 ≥1，非 OWC 产品版本）",
    "4.0.0": "Maven POM XML namespace",
    "21.0.13": "工作区 JDK 21.0.13 工具路径（build-runtime.py/soak-test.py 探测）",
    "10.1.63": "Tomcat 10.1.63 benchmark fixture",
    "11.0.9": "Tomcat 11.0.9 benchmark fixture",
    "11.0.30": "Tomcat 11.0.30 benchmark fixture",
    "2.9.0": "JavaMelody 2.9.0（外部真实 WAR 冒烟）",
    "2.1.7": "JavaMelody WAR 内 iText 2.1.7（说明）",
    "4.25.2": "OWASP CRS 规则版本（第三方规则包版本，非 OWC 产品版本）",
    "6.0.2": "Jakarta Servlet 6.0 TCK 版本（scripts/fetch-tck.py，第三方 TCK 版本号，非 OWC 产品版本）",
    "3.1.0": "Jakarta Pages 3.1 TCK 版本（scripts/fetch-tck.py，第三方 TCK 版本号）",
    "2.1.0": "Jakarta WebSocket 2.1 TCK 版本（scripts/fetch-tck.py，第三方 TCK 版本号）",
    "3.0.1": "Jakarta Authentication 3.0 TCK 版本（scripts/fetch-tck.py，第三方 TCK 版本号）",
    "5.0.0": "Jakarta Expression Language 5.0 TCK 版本（scripts/fetch-tck.py，第三方 TCK 版本号）",
    "0.8.6": "R7/R7.1 冻结证据与 closeout 历史快照版本（scripts/check-tck.py 校验历史证据；产品版本已 0.9.0）",
}
# 扫描范围：脚本/CI/打包规格/发行 bin 模板 + k8s 清单；文档（*.md）与基准 raw 不在内。
VERSION_SCAN_DIRS = ("scripts", ".github/workflows", "packaging", "owc-distribution/src/main/dist/bin")
VERSION_SCAN_EXTS = {".py", ".yml", ".yaml", ".spec", ".sh", ".bash", ".bat", ".ps1", ".service", ".plist"}
VERSION_SCAN_EXTRA = ("docker/k8s/owc.yaml",)


def version_scan_files(root):
    """返回需做版本字面量扫描的文件列表（排除 __pycache__ / 文档 / 基准 raw）。"""
    files = []
    for rel in VERSION_SCAN_DIRS:
        base = root / rel
        if not base.is_dir():
            continue
        for fp in sorted(base.rglob("*")):
            if not fp.is_file() or "__pycache__" in fp.parts:
                continue
            if fp.suffix.lower() in VERSION_SCAN_EXTS:
                files.append(fp)
    for rel in VERSION_SCAN_EXTRA:
        fp = root / rel
        if fp.is_file():
            files.append(fp)
    return files


def version_scan_lines(fp, text):
    """返回 [(lineno, line)]：剔除注释/docstring/%changelog 历史后待扫描的代码行。"""
    lines = text.splitlines()
    suffix = fp.suffix.lower()
    if suffix == ".py":
        doc_lines = set()
        try:
            tree = ast.parse(text)
            for node in ast.walk(tree):
                if isinstance(node, (ast.Module, ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
                    body = getattr(node, "body", None) or []
                    first = body[0] if body else None
                    if (isinstance(first, ast.Expr) and isinstance(getattr(first, "value", None), ast.Constant)
                            and isinstance(first.value.value, str)):
                        end = getattr(first, "end_lineno", None) or first.lineno
                        doc_lines.update(range(first.lineno, end + 1))
        except SyntaxError:
            pass
        try:
            for tok in tokenize.generate_tokens(io.StringIO(text).readline):
                if tok.type == tokenize.COMMENT:
                    ln = tok.start[0] - 1
                    if 0 <= ln < len(lines):
                        lines[ln] = lines[ln][:tok.start[1]]
        except (tokenize.TokenError, IndentationError):
            pass
        return [(i + 1, lines[i]) for i in range(len(lines)) if (i + 1) not in doc_lines]
    out = []
    in_changelog = False
    for i, line in enumerate(lines, 1):
        stripped = line.lstrip()
        if suffix == ".spec" and stripped.startswith("%changelog"):
            in_changelog = True
        if in_changelog:
            continue
        if stripped.startswith("#") or stripped.startswith("::") or stripped.lower().startswith("rem "):
            continue
        if suffix in (".yml", ".yaml"):
            # 剔除行尾 ` # 注释`（不处理引号内 #；当前清单无此情况）
            line = re.sub(r"\s+#.*$", "", line)
        out.append((i, line))
    return out


def main():
    ap = argparse.ArgumentParser(description="OWC 版本一致性检查（版本变更联动门禁）")
    ap.add_argument("--verbose", action="store_true")
    args = ap.parse_args()
    c = Checks(args.verbose)

    # ---- 1. 版本来源 ----
    full = pom_version(ROOT / "pom.xml")
    if not full or full.startswith("__PARSE_ERROR__"):
        c.fail(f"无法解析根 pom.xml 版本: {full}")
        return finish(c)
    base = full.split("-", 1)[0]
    if not re.match(r"^\d+\.\d+\.\d+$", base):
        c.fail(f"根 pom 版本非语义化形式: {full}")
        return finish(c)
    c.ok(f"根 pom.xml 版本 = {full}（base {base}）")

    # Version.java 一致性
    vj = read(VERSION_JAVA)
    if not vj:
        c.fail(f"缺少版本源文件: {VERSION_JAVA.relative_to(ROOT)}")
    else:
        def _num(name):
            m = re.search(rf"\b{name}\s*=\s*(\d+)\s*;", vj)
            return int(m.group(1)) if m else None

        major, minor, patch = _num("MAJOR"), _num("MINOR"), _num("PATCH")
        ms = re.search(r'\bSUFFIX\s*=\s*"([^"]*)"\s*;', vj)
        suffix = ms.group(1) if ms else None
        if None in (major, minor, patch) or suffix is None:
            c.fail("Version.java 中 MAJOR/MINOR/PATCH/SUFFIX 常量缺失或无法解析")
        else:
            java_ver = f"{major}.{minor}.{patch}" + (f"-{suffix}" if suffix else "")
            if java_ver != full:
                c.fail(f"Version.java 版本 {java_ver} != 根 pom {full}")
            else:
                c.ok(f"Version.java = {java_ver}（MAJOR={major} MINOR={minor} PATCH={patch} SUFFIX={suffix!r}）")
            if suffix == "" and '"-" + SUFFIX' in vj:
                c.fail("Version.java 的 VERSION 仍拼接 \"-\" + SUFFIX：正式版（空 SUFFIX）会得到尾部 '-' → 需改拼接逻辑")
            elif suffix == "":
                c.warn("SUFFIX 为空（正式版）：确认 Version.VERSION 拼接通配（无多余 '-'）")

    # 全部 pom
    poms = [ROOT / "pom.xml"] + sorted(ROOT.glob("owc-*/pom.xml")) + sorted(ROOT.glob("owc-demos/*/pom.xml"))
    bad = []
    checked = 0
    for p in poms:
        v = pom_version(p)
        if v is None:  # 继承父版本
            continue
        checked += 1
        if v != full:
            bad.append((str(p.relative_to(ROOT)), v))
    if bad:
        for rel, v in bad:
            c.fail(f"pom 版本不一致: {rel} = {v}（期望 {full}）")
    else:
        c.ok(f"{checked} 个 pom.xml 版本一致 = {full}（根 + 模块 + owc-demos + demo 子模块）")

    # ---- 2. 关键文档 / 门户 / 兼容矩阵 ----
    key_docs = [
        "CHANGELOG.md",
        "owc-demos/root-demo/src/main/webapp/WEB-INF/owc-home.html",
        f"docs/releases/compat-matrix-{base}.md",
    ]
    miss = [rel for rel in key_docs if full not in read(ROOT / rel)]
    if miss:
        c.fail(f"以下关键文档/门户未含当前版本 {full}: {', '.join(miss)}")
    else:
        c.ok(f"关键文档/门户含当前版本 {full}（{len(key_docs)} 个：CHANGELOG、门户、兼容矩阵）")
    if base in read(ROOT / "README.md"):
        c.ok(f"README.md 含 base 版本 {base}")
    else:
        c.fail(f"README.md 未含 base 版本 {base}")

    # compat-matrix 引用一律指向当前 base
    pat = re.compile(r"compat-matrix-([0-9]+(?:\.[0-9]+)+)\.md")
    ref_bad = []
    ref_ok = 0
    for p in list(ROOT.glob("*.md")) + list(ROOT.glob("*.html")) + list((ROOT / "docs").rglob("*.md")) + list((ROOT / ".github").rglob("*.yml")):
        txt = read(p)
        for m in pat.finditer(txt):
            if m.group(1) != base:
                ref_bad.append(f"{p.relative_to(ROOT)} → compat-matrix-{m.group(1)}.md")
            else:
                ref_ok += 1
    if ref_bad:
        c.fail("存在指向旧版本兼容矩阵的引用（版本变更后需重命名文件并改全部链接）: " + "; ".join(sorted(set(ref_bad))[:8]))
    else:
        c.ok(f"全部 compat-matrix 引用指向当前版本（{ref_ok} 处 → compat-matrix-{base}.md）")
    if not (ROOT / f"docs/releases/compat-matrix-{base}.md").is_file():
        c.fail(f"缺少 docs/releases/compat-matrix-{base}.md（版本变更需新增/重命名）")
    else:
        c.ok(f"docs/releases/compat-matrix-{base}.md 存在")

    # ---- 3. docker/k8s 版本字面量 ----
    dmiss = [rel for rel in DOCKER_FILES if full not in read(ROOT / rel)]
    if dmiss:
        c.fail(f"docker/k8s 文件未含当前版本 {full}: {', '.join(dmiss)}")
    else:
        c.ok(f"docker/k8s 镜像 tag/文档含当前版本 {full}（{len(DOCKER_FILES)} 文件）")

    # ---- 3.5 版本字面量扫描（R9-TEST-03：脚本/CI/spec/bin 不得残留旧版本硬编码） ----
    scan_files = version_scan_files(ROOT)
    lit_bad = []
    lit_total = 0
    lit_allow = {}
    for fp in scan_files:
        rel = str(fp.relative_to(ROOT))
        for lineno, line in version_scan_lines(fp, read(fp)):
            for m in VERSION_LITERAL_RE.finditer(line):
                ver = m.group(1)
                lit_total += 1
                if ver in (base, full):
                    continue
                if ver in VERSION_LITERAL_ALLOWLIST:
                    lit_allow[ver] = lit_allow.get(ver, 0) + 1
                    continue
                lit_bad.append(f"{rel}:{lineno} → {ver}")
    if lit_bad:
        c.fail(f"构建/发行脚本/CI/packaging/k8s/bin 中残留非当前版本 {base} 的版本字面量（共 {len(lit_bad)} 处；"
               "改为从 pom/--version 派生，或把第三方版本登记到 VERSION_LITERAL_ALLOWLIST）: "
               + "; ".join(lit_bad[:12]) + (" …" if len(lit_bad) > 12 else ""))
    else:
        allow_note = ("；白名单第三方/工具版本 " + ", ".join(f"{k}×{v}" for k, v in sorted(lit_allow.items()))
                      if lit_allow else "")
        c.ok(f"版本字面量扫描：{len(scan_files)} 个脚本/CI/packaging/k8s/bin 文件共 {lit_total} 处均为当前版本 {base}"
             f"（或白名单第三方版本{allow_note}；注释/docstring/RPM %changelog 历史已排除）")

    # ---- 4. dist 发布产物（若已构建） ----
    if not DIST.is_dir() or not any(DIST.glob("owc-*")):
        c.warn("dist/ 无发布产物（未构建）→ 跳过发布产物一致性/SHA 回写/旧版本残留检查（构建后重跑本脚本）")
    else:
        doc_text = "\n".join(read(ROOT / rel) for rel in DOC_SHAS)

        def check_manifest(label, sums_path, name_must_contain):
            entries = parse_sha256sums(sums_path)
            if not entries:
                c.fail(f"{label}: SHA256SUMS 缺失或为空 ({sums_path.relative_to(ROOT)})")
                return
            badname = [n for _, n in entries if name_must_contain not in n]
            if badname:
                c.fail(f"{label}: SHA256SUMS 含非当前版本文件名: {', '.join(badname[:5])}（期望含 {name_must_contain}）")
            files_bad = []
            hash_bad = []
            for h, name in entries:
                fp = sums_path.parent / name
                if not fp.is_file():
                    files_bad.append(name)
                    continue
                if sha256_file(fp) != h:
                    hash_bad.append(name)
            if files_bad:
                c.fail(f"{label}: SHA256SUMS 列出但文件不存在: {', '.join(files_bad[:5])}")
            if hash_bad:
                c.fail(f"{label}: sha256 与文件实际不符（需重算 SHA256SUMS）: {', '.join(hash_bad[:5])}")
            undocumented = [name for h, name in entries if h[:8] not in doc_text]
            if undocumented:
                c.fail(f"{label}: 以下 sha256 的 8 位前缀未回写到 CHANGELOG.md: {', '.join(undocumented[:8])}")
            if not (badname or files_bad or hash_bad or undocumented):
                c.ok(f"{label}: {len(entries)} 个文件名为当前版本、sha256 校验一致、sha 前缀均已回写文档")

        check_manifest("dist/", DIST / "SHA256SUMS", f"owc-{full}")
        check_manifest("dist/external/", DIST / "external" / "SHA256SUMS", f"owc-{full}-")
        check_manifest("dist/installers/", DIST / "installers" / "SHA256SUMS", f"owc-{full}")

        # MANIFEST / sbom
        mf = DIST / "external" / "MANIFEST.json"
        if mf.is_file():
            try:
                mv = json.loads(read(mf)).get("version")
                if mv == full:
                    c.ok(f"dist/external/MANIFEST.json version = {full}")
                else:
                    c.fail(f"dist/external/MANIFEST.json version = {mv} != {full}（需重建 external 交付）")
            except json.JSONDecodeError as e:
                c.fail(f"dist/external/MANIFEST.json 解析失败: {e}")
        else:
            c.warn("dist/external/MANIFEST.json 不存在（未构建 external?）")
        sbom = DIST / "sbom" / f"owc-{full}.cdx.json"
        if sbom.is_file() and full in read(sbom):
            c.ok(f"dist/sbom/owc-{full}.cdx.json 存在且含版本")
        elif sbom.is_file():
            c.fail(f"dist/sbom/owc-{full}.cdx.json 存在但未含版本 {full}")
        else:
            c.warn(f"dist/sbom/owc-{full}.cdx.json 不存在（未生成 SBOM?）")
        if DIST.joinpath("external", "README.md").is_file() and full in read(DIST / "external" / "README.md"):
            c.ok(f"dist/external/README.md 含当前版本 {full}")
        else:
            c.warn("dist/external/README.md 不存在或未含当前版本")
        ddir = DIST / f"owc-{full}"
        if ddir.is_dir() and full in read(ddir / "VERSION"):
            c.ok(f"dist/owc-{full}/VERSION 含当前版本（发行目录与 VERSION 文件一致）")
        elif ddir.is_dir():
            c.fail(f"dist/owc-{full}/VERSION 缺失或未含 {full}（需重建发行目录）")
        else:
            c.warn(f"dist/owc-{full}/ 发行目录不存在（未构建?）")

        # 旧版本残留：dist 产物文件名里的 owc-<ver>（正式版 0.8.6 下 `owc-0.8.6-base` 的 base 不是版本的一部分）
        vpat = re.compile(r"owc-(\d+\.\d+\.\d+(?:-[A-Za-z0-9]+)?)")
        stale = []
        scan_dirs = [DIST, DIST / "external", DIST / "installers", DIST / "sbom", DIST / "jpackage"]
        for d in scan_dirs:
            if not d.is_dir():
                continue
            for fp in d.iterdir():
                if fp.name in ("SHA256SUMS", "README.md", "MANIFEST.json"):
                    continue
                m = vpat.search(fp.name)
                if m and not fp.name.startswith(f"owc-{full}"):
                    stale.append(str(fp.relative_to(ROOT)))
        if stale:
            c.fail(f"dist/ 存在旧版本命名的产物（版本变更后需清理/重建）: {', '.join(stale[:8])}")
        else:
            c.ok("dist/ 无旧版本命名的残留产物（文件名版本 = 当前版本）")

    # ---- 4.5 发行模板必须入库（2026-12-26 R6 审查 F-B1：.gitignore 的 dist/ 曾吞掉 owc-distribution/src/main/dist） ----
    template_required = [
        "README.md", "bin/owc", "bin/owc.ps1", "bin/owc.bat", "bin/owc-cli", "bin/owc-cli.bat",
        "conf/server.json", "conf/service/launchd/com.openweb.owc.plist",
        "conf/service/systemd/owc.service", "conf/service/windows/owc-service.xml",
        "examples/README.md",
    ]
    try:
        ls = subprocess.run(["git", "ls-files", "--", "owc-distribution/src/main/dist"],
                            cwd=ROOT, capture_output=True, text=True, timeout=10)
        if ls.returncode != 0:
            c.warn(f"发行模板入库检查跳过（git ls-files 失败: {ls.stderr.strip()[:120]}）")
        else:
            tracked = set(ls.stdout.splitlines())
            missing_tpl = [rel for rel in template_required
                           if f"owc-distribution/src/main/dist/{rel}" not in tracked]
            if missing_tpl:
                c.fail("发行模板未入库（干净检出将缺 bin/conf/examples；检查 .gitignore 并 git add -f）: "
                        + ", ".join(missing_tpl[:8]))
            else:
                c.ok(f"发行模板 11 项均已入库跟踪（owc-distribution/src/main/dist）")
    except (OSError, subprocess.SubprocessError) as e:
        c.warn(f"发行模板入库检查跳过（{e}）")

    # ---- 5. git tag ----
    try:
        tags = subprocess.run(["git", "tag", "--list", f"v{full}"], cwd=ROOT, capture_output=True, text=True, timeout=10)
        if tags.returncode != 0 or not tags.stdout.strip():
            c.warn(f"git tag v{full} 不存在（版本变更后请创建/更新附注 tag）")
        else:
            tag_commit = subprocess.run(["git", "rev-list", "-n", "1", f"v{full}"], cwd=ROOT, capture_output=True, text=True, timeout=10)
            head = subprocess.run(["git", "rev-parse", "HEAD"], cwd=ROOT, capture_output=True, text=True, timeout=10)
            tc, hc = tag_commit.stdout.strip(), head.stdout.strip()
            if tc and hc and tc == hc:
                c.ok(f"git tag v{full} 存在且指向 HEAD（{hc[:9]}）")
            else:
                c.warn(f"git tag v{full} 存在但未指向 HEAD（tag={tc[:9]} head={hc[:9]}；提交/快照后请移动 tag）")
    except (OSError, subprocess.SubprocessError) as e:
        c.warn(f"git tag 检查跳过（{e}）")

    return finish(c)


def finish(c):
    print()
    total = len(c.passes) + len(c.fails) + len(c.warns)
    if c.fails:
        print(f"VERSION CHECKS FAILED: {len(c.fails)} failed / {total} checks, {len(c.warns)} warnings")
        return 1
    print(f"VERSION CHECKS PASSED: {total} checks, {len(c.warns)} warnings")
    return 0


if __name__ == "__main__":
    sys.exit(main())
