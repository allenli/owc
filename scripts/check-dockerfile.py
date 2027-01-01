#!/usr/bin/env python3
"""OWC Docker 交付物静态校验（无 docker 也能跑；CI 的 verify job 可用）。

检查范围（只读，不构建镜像、不修改任何文件）：
  1) docker/Dockerfile：多阶段（maven→temurin JRE）、镜像 tag 固定（非 :latest）、非 root uid 1000、
     WORKDIR/ENV/EXPOSE/VOLUME/HEALTHCHECK/ENTRYPOINT/CMD、COPY --chown、COPY 源存在；
  2) `.dockerignore` 一致性：dist/ 被排除（→ 构建阶段必须自行构建演示 WAR，Dockerfile 必须调用
     build-demo-wars.py 且早于 build-distribution.py）；构建所需输入（pom.xml、scripts/、owc-demos/ 等）未被排除；
  3) 构建脚本链：build-demo-wars.py → build-distribution.py（其内部调用 generate-sbom.py）→ build-runtime.py；
  4) 发行模板：bin/owc、bin/owc-cli 为 POSIX sh 且 `sh -n` 通过；CliMain 确有 `health` 子命令；
     conf/server.json 默认 8080 / 管理面 127.0.0.1:9080 与 HEALTHCHECK 参数一致；
  5) docker-entrypoint.sh：`sh -n` 通过、exec 进 bin/owc、参数归一化（无参数→run、`--port`→run --port）；
  6) docker/docker-compose.yml 与 docker/k8s/owc.yaml 结构一致性（PyYAML 或 Ruby YAML 解析；都没有则降级为文本级
     检查并给出 WARN）：镜像版本、端口、健康检查、JAVA_OPTS、stop_grace_period/terminationGracePeriodSeconds
     覆盖 shutdownGracePeriodSec=30、非 root、探针命令等；
  7) scripts/smoke-docker.py 存在且可被 ast 解析（含 --require-docker / --dry-run）。

用法：
  python3 scripts/check-dockerfile.py            # 全部检查；退出码 0=通过 / 1=有失败
  python3 scripts/check-dockerfile.py --quiet    # 只打印失败项 + 汇总
退出码：0=全部通过；1=至少一项失败。
"""
from __future__ import annotations

import argparse
import ast
import fnmatch
import json
import pathlib
import re
import shutil
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
DOCKERFILE = ROOT / "docker" / "Dockerfile"
ENTRYPOINT = ROOT / "docker" / "docker-entrypoint.sh"
COMPOSE = ROOT / "docker" / "docker-compose.yml"
K8S = ROOT / "docker" / "k8s" / "owc.yaml"
DOCKERIGNORE = ROOT / ".dockerignore"


def project_version() -> str:
    """从根 pom.xml 取项目版本（R9-TEST-03：不再硬编码 dist/owc-<ver>）。"""
    m = re.search(r"<artifactId>owc-parent</artifactId>\s*<version>([^<]+)</version>", read(ROOT / "pom.xml"))
    if not m:
        raise SystemExit("无法从根 pom.xml 解析 owc-parent 版本")
    return m.group(1).strip()


TEMPLATE = ROOT / "owc-distribution" / "src" / "main" / "dist"
SERVER_JSON = TEMPLATE / "conf" / "server.json"
SMOKE_DOCKER = ROOT / "scripts" / "smoke-docker.py"


class Report:
    def __init__(self, quiet: bool = False):
        self.quiet = quiet
        self.passed = 0
        self.failed = 0
        self.skipped = 0
        self.warned = 0
        self.failures: list[str] = []

    def ok(self, cond: bool, name: str, detail: str = "") -> bool:
        cond = bool(cond)
        if cond:
            self.passed += 1
            if not self.quiet:
                print(f"[PASS] {name}" + (f" — {detail}" if detail else ""))
        else:
            self.failed += 1
            self.failures.append(name + (f" — {detail}" if detail else ""))
            print(f"[FAIL] {name}" + (f" — {detail}" if detail else ""))
        return cond

    def warn(self, name: str, detail: str = ""):
        self.warned += 1
        print(f"[WARN] {name}" + (f" — {detail}" if detail else ""))

    def skip(self, name: str, detail: str = ""):
        self.skipped += 1
        if not self.quiet:
            print(f"[SKIP] {name}" + (f" — {detail}" if detail else ""))

    def section(self, title: str):
        if not self.quiet:
            print(f"\n== {title} ==")


def read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8", errors="replace")


def parse_dockerfile(text: str):
    """把 Dockerfile 解析成逻辑行 + 阶段列表（处理反斜杠续行、注释）。"""
    logical: list[str] = []
    buf = ""
    for raw in text.splitlines():
        s = raw.strip()
        if not s or s.startswith("#"):
            continue
        if s.endswith("\\"):
            buf += s[:-1] + " "
            continue
        buf += s
        logical.append(buf.strip())
        buf = ""
    if buf.strip():
        logical.append(buf.strip())
    stages = []
    cur = None
    for line in logical:
        m = re.match(r"(?i)^FROM\s+(\S+)(?:\s+AS\s+(\S+))?", line)
        if m:
            cur = {"from": m.group(1), "name": (m.group(2) or "").lower(), "lines": []}
            stages.append(cur)
        elif cur is not None:
            cur["lines"].append(line)
    return stages


def ignored(path: str, patterns: list[str]) -> bool:
    """近似 Docker .dockerignore 匹配（足够校验本仓库这些模式：dist/、**/target/、*.zip…）。"""
    path = path.lstrip("./").lstrip("/")
    for raw in patterns:
        p = raw.strip()
        if not p or p.startswith("#") or p.startswith("!"):
            continue
        p = p.lstrip("/").rstrip("/")
        # Docker .dockerignore 模式相对 context 根（无 / 的模式只匹配根层级；**/x 才匹配任意层级）。
        if fnmatch.fnmatch(path, p) or fnmatch.fnmatch(path, p + "/*"):
            return True
    return False


def load_yaml_docs(path: pathlib.Path):
    """返回 (docs, backend)。优先 PyYAML，其次 ruby -ryaml；都不可用返回 (None, None)。"""
    try:
        import yaml  # type: ignore

        with path.open(encoding="utf-8") as fh:
            docs = [d for d in yaml.safe_load_all(fh) if d is not None]
        return docs, "pyyaml"
    except ImportError:
        pass
    except Exception:  # noqa: BLE001
        return None, "pyyaml-error"
    ruby = shutil.which("ruby")
    if ruby:
        try:
            r = subprocess.run(
                [ruby, "-ryaml", "-rjson", "-e",
                 "puts JSON.generate(YAML.load_stream(File.read(ARGV[0])))", str(path)],
                capture_output=True, text=True, timeout=30)
            if r.returncode == 0:
                docs = [d for d in json.loads(r.stdout or "[]") if d is not None]
                return docs, "ruby-yaml"
        except Exception:  # noqa: BLE001
            pass
    return None, None


def parse_duration_sec(value) -> float | None:
    """'40s' / '1m' / 40 → 秒。"""
    if isinstance(value, (int, float)):
        return float(value)
    if not isinstance(value, str):
        return None
    m = re.fullmatch(r"\s*(\d+(?:\.\d+)?)\s*(s|m|h)?\s*", value)
    if not m:
        return None
    n = float(m.group(1))
    return n * {"s": 1, "m": 60, "h": 3600, None: 1}[m.group(2)]


def parse_memory_bytes(value) -> int | None:
    """K8s 内存量（1Gi / 768Mi / 512M / 1G）→ 字节。"""
    if isinstance(value, (int, float)):
        return int(value)
    if not isinstance(value, str):
        return None
    m = re.fullmatch(r"\s*(\d+)\s*(Ki|Mi|Gi|K|M|G|k|m|g)?\s*", value)
    if not m:
        return None
    n = int(m.group(1))
    mult = {"": 1, "Ki": 1024, "Mi": 1024 ** 2, "Gi": 1024 ** 3,
            "K": 1000, "M": 1000 ** 2, "G": 1000 ** 3,
            "k": 1000, "m": 1000 ** 2, "g": 1000 ** 3}[m.group(2) or ""]
    return n * mult


def check_dockerfile(rep: Report) -> dict:
    """返回提取的上下文（JAVA_OPTS / 版本等）供后续 YAML 检查复用。"""
    ctx: dict = {}
    rep.section("docker/Dockerfile")
    if not rep.ok(DOCKERFILE.is_file(), "docker/Dockerfile 存在", str(DOCKERFILE)):
        return ctx
    text = read(DOCKERFILE)
    stages = parse_dockerfile(text)
    rep.ok(len(stages) == 2, "多阶段构建（2 个 FROM 阶段）", f"stages={[s['from'] for s in stages]}")
    if len(stages) < 2:
        return ctx
    build, runtime = stages[0], stages[-1]
    rep.ok(build["from"] == "maven:3.9-eclipse-temurin-21" and build["name"] == "build",
           "build 阶段 = maven:3.9-eclipse-temurin-21 AS build", build["from"])
    rep.ok(runtime["from"] == "eclipse-temurin:21-jre-jammy",
           "runtime 阶段 = eclipse-temurin:21-jre-jammy", runtime["from"])
    rep.ok(all(":latest" not in s["from"] and ":" in s["from"] for s in stages),
           "FROM 镜像 tag 固定（无 :latest / 无裸 tag）")

    btext = "\n".join(build["lines"])
    rtext = "\n".join(runtime["lines"])

    # --- build 阶段 ---
    rep.ok("apt-get install" in btext and "python3" in btext, "build 阶段安装 python3（供 build-*.py / sbom 脚本）")
    rep.ok(re.search(r"mvn\b[^\n]*\binstall\b", btext) is not None and "-Dmaven.test.skip=true" in btext,
           "build 阶段 mvn install 且跳过测试（maven.test.skip=true）")
    rep.ok("scripts/build-demo-wars.py" in btext, "build 阶段调用 scripts/build-demo-wars.py（生成 dist/demo-wars/ROOT.war）")
    rep.ok("scripts/build-distribution.py" in btext and "--no-build" in btext,
           "build 阶段调用 scripts/build-distribution.py --no-build")
    i_demo = btext.find("scripts/build-demo-wars.py")
    i_dist = btext.find("scripts/build-distribution.py")
    rep.ok(i_demo != -1 and i_dist != -1 and i_demo < i_dist,
           "build-demo-wars.py 在 build-distribution.py 之前执行（否则缺 ROOT.war）", f"idx {i_demo} < {i_dist}")
    rep.ok("mkdir -p /out/owc" in btext and "/out/owc/" in btext and "dist/owc-" in btext,
           "build 阶段把 dist/owc-<ver>/ 内容装配到 /out/owc/（mkdir 后 cp -a）")
    rep.ok("DIST_HOME=" in btext and "${DIST_HOME}." in btext,
           "build 阶段显式定位单个发行目录（不把 tar.gz/其它 owc-* 误当目录）")
    dist_script = ROOT / "scripts" / "build-distribution.py"
    dtext = read(dist_script) if dist_script.is_file() else ""
    rep.ok("generate-sbom.py" in dtext,
           "build-distribution.py 调用 generate-sbom.py（生成 dist/sbom 并写入发行目录 sbom/）")
    rep.ok("sbom/owc-" in btext,
           "build 阶段断言 /out/owc/sbom/owc-*.cdx.json 已产出（SBOM 随镜像；Dockerfile 无需重复调用 generate-sbom.py）")

    # --- runtime 阶段 ---
    rep.ok(re.search(r"(?m)^USER\s+owc\s*$", rtext) is not None, "runtime 阶段 USER owc（非 root）")
    users = re.findall(r"(?m)^USER\s+(\S+)", rtext)
    rep.ok(bool(users) and users[-1] == "owc", "最后一个 USER 是 owc（无后续 USER root）", f"USER 序列={users}")
    rep.ok("groupadd --gid 1000 owc" in rtext and "useradd --uid 1000 --gid owc" in rtext,
           "创建 uid/gid 1000 的 owc 用户")
    rep.ok(re.search(r"(?m)^WORKDIR\s+/opt/owc\s*$", rtext) is not None, "WORKDIR /opt/owc")
    rep.ok("COPY --from=build --chown=owc:owc /out/owc/ /opt/owc/" in rtext,
           "runtime COPY --from=build --chown=owc:owc /out/owc/ → /opt/owc/")
    rep.ok("docker-entrypoint.sh" in rtext and "--chown=owc:owc" in rtext,
           "entrypoint 以 --chown=owc:owc 拷入 /opt/owc/bin/")
    rep.ok("chmod +x /opt/owc/bin/docker-entrypoint.sh" in rtext, "chmod +x docker-entrypoint.sh")
    rep.ok(re.search(r'ENTRYPOINT\s+\["/opt/owc/bin/docker-entrypoint\.sh"\]', rtext) is not None,
           'ENTRYPOINT ["/opt/owc/bin/docker-entrypoint.sh"]')
    rep.ok(re.search(r'CMD\s+\["run"\]', rtext) is not None, 'CMD ["run"]')
    exposes = set()
    for m in re.finditer(r"(?m)^EXPOSE\s+(.+)$", rtext):
        exposes.update(int(x) for x in re.findall(r"\d+", m.group(1)))
    rep.ok({8080, 8443} <= exposes, "EXPOSE 包含 8080 与 8443（8443 为按需 TLS）", f"EXPOSE={sorted(exposes)}")
    rep.ok("VOLUME" in rtext and all(x in rtext for x in ("/opt/owc/apps", "/opt/owc/logs", "/opt/owc/work")),
           "VOLUME 声明 apps/logs/work")
    rep.ok("OWC_HOME=/opt/owc" in rtext, "ENV OWC_HOME=/opt/owc")
    env_line = next((ln for ln in runtime["lines"] if ln.startswith("ENV") and "JAVA_OPTS" in ln), "")
    mj = re.search(r'JAVA_OPTS="([^"]+)"', env_line)
    java_opts = mj.group(1) if mj else ""
    ctx["java_opts"] = java_opts
    rep.ok(java_opts == "-Xms256m -Xmx512m", "ENV JAVA_OPTS=-Xms256m -Xmx512m", java_opts)
    rep.ok(re.search(r"(?m)^HEALTHCHECK\b", rtext) is not None, "HEALTHCHECK 存在")
    hc_line = next((ln for ln in runtime["lines"] if ln.upper().startswith("HEALTHCHECK")), "")
    hc_next = ""
    if hc_line:
        idx = runtime["lines"].index(hc_line)
        hc_next = " ".join(runtime["lines"][idx:idx + 2])
    hc = hc_line + " " + hc_next
    rep.ok("owc-cli" in hc and "health" in hc and "http://127.0.0.1:9080" in hc,
           "HEALTHCHECK 调 owc-cli health --url http://127.0.0.1:9080", hc[:120])
    rep.ok('JAVA_OPTS="-Xms16m -Xmx64m"' in hc and "Xmx256m" not in hc,
           "HEALTHCHECK 探针 JVM 用小的 JAVA_OPTS（-Xms16m -Xmx64m，不继承 -Xms256m）", hc[-90:])
    rep.ok(not re.search(r"(?mi)^\s*ADD\s", text), "未使用 ADD（用 COPY）")
    rep.ok("apt-get upgrade" not in text and "apt-get dist-upgrade" not in text, "未在镜像里 apt-get upgrade")
    rep.ok(":latest" not in text, "Dockerfile 无 :latest 引用")
    ctx["health_url"] = "http://127.0.0.1:9080"

    # --- COPY 源存在性（非 --from 的 COPY） ---
    for st in stages:
        for line in st["lines"]:
            if not re.match(r"(?i)^COPY\s", line):
                continue
            toks = line.split()[1:]
            flags = [t for t in toks if t.startswith("--")]
            if any(f.startswith("--from=") for f in flags):
                continue
            args2 = [t for t in toks if not t.startswith("--")]
            if len(args2) < 2:
                continue
            for src in args2[:-1]:
                if src in (".", "./"):
                    continue
                p = (ROOT / src)
                rep.ok(p.exists(), f"COPY 源存在：{src}")

    # --- .dockerignore ---
    rep.ok(DOCKERIGNORE.is_file(), ".dockerignore 存在")
    if DOCKERIGNORE.is_file():
        pats = read(DOCKERIGNORE).splitlines()
        rep.ok(ignored(f"dist/owc-{project_version()}/VERSION", pats),
               ".dockerignore 排除 dist/（→ 构建阶段必须自行生成 demo WAR / runtime）")
        rep.ok(ignored("owc-bootstrap/target/classes", pats), ".dockerignore 排除 **/target/")
        required = [
            "pom.xml", "docker/Dockerfile", "docker/docker-entrypoint.sh",
            "scripts/build-demo-wars.py", "scripts/build-distribution.py", "scripts/build-runtime.py",
            "scripts/generate-sbom.py", "owc-demos/pom.xml", "owc-demos/root-demo/pom.xml",
            "owc-distribution/src/main/dist/bin/owc", "owc-distribution/src/main/dist/bin/owc-cli",
            "owc-bootstrap/pom.xml", "owc-cli/pom.xml", "owc-examples/pom.xml",
        ]
        for req in required:
            rep.ok(not ignored(req, pats), f".dockerignore 未排除构建输入：{req}")

    return ctx


def check_scripts(rep: Report) -> None:
    rep.section("构建脚本链 / 发行模板 / launchers / entrypoint")
    for rel, why in [
        ("scripts/build-demo-wars.py", "演示 WAR（dist/demo-wars/ROOT.war…）"),
        ("scripts/build-distribution.py", "发行目录 + tar.gz/zip + SHA256SUMS + SBOM"),
        ("scripts/build-runtime.py", "jlink 内置运行时 → target/owc-runtime"),
        ("scripts/generate-sbom.py", "CycloneDX SBOM"),
    ]:
        p = ROOT / rel
        rep.ok(p.is_file(), f"{rel} 存在（{why}）")
    demo_src = read(ROOT / "scripts" / "build-demo-wars.py")
    rep.ok('"ROOT.war"' in demo_src and "demo-wars" in demo_src,
           "build-demo-wars.py 产出 dist/demo-wars/ROOT.war（build-distribution 的硬前置）")
    dist_src = read(ROOT / "scripts" / "build-distribution.py")
    rep.ok('DIST / "demo-wars"' in dist_src or "demo-wars" in dist_src,
           "build-distribution.py 读取 dist/demo-wars/ROOT.war")
    rep.ok('f"owc-{version}"' in dist_src, "build-distribution.py 发行目录名 = dist/owc-<version>/")
    rt_src = read(ROOT / "scripts" / "build-runtime.py")
    rep.ok("jlink" in rt_src and "--add-modules" in rt_src, "build-runtime.py 使用 jlink（当前平台）")

    # launchers（POSIX sh）
    for rel in ("owc-distribution/src/main/dist/bin/owc", "owc-distribution/src/main/dist/bin/owc-cli"):
        p = ROOT / rel
        rep.ok(p.is_file(), f"发行模板 {rel} 存在")
        if p.is_file():
            r = subprocess.run(["sh", "-n", str(p)], capture_output=True, text=True)
            rep.ok(r.returncode == 0, f"sh -n {rel}", (r.stderr or "").strip()[:120])
    owc_bin = read(ROOT / "owc-distribution/src/main/dist/bin/owc")
    rep.ok("runtime/bin/java" in owc_bin and "OWC_JAVA_HOME" in owc_bin,
           "bin/owc 优先内置 runtime/bin/java，可用 OWC_JAVA_HOME 覆盖")
    rep.ok("cmd=${1:-run}" in owc_bin or re.search(r"cmd=\$\{1:-run\}", owc_bin) is not None,
           "bin/owc 默认命令为 run")
    rep.ok("VERSION" in owc_bin and "OpenWeb Container" in owc_bin, "bin/owc version 读取 VERSION")
    cli_bin = read(ROOT / "owc-distribution/src/main/dist/bin/owc-cli")
    rep.ok("com.openweb.owc.cli.CliMain" in cli_bin, "bin/owc-cli 入口 = com.openweb.owc.cli.CliMain")
    rep.ok("OWC_JAVA_HOME" in cli_bin and "runtime/bin/java" in cli_bin,
           "bin/owc-cli 同样优先内置 runtime（HEALTHCHECK 不依赖系统 JDK）")
    cli_main = read(ROOT / "owc-cli" / "src" / "main" / "java" / "com" / "openweb" / "owc" / "cli" / "CliMain.java")
    rep.ok('case "health"' in cli_main and "/api/v1/health" in cli_main,
           "CliMain 有 health 子命令（GET /api/v1/health；非 2xx 退出非 0）")
    rep.ok("return response.status() == 401 || response.status() == 403 ? 2 : 1;" in cli_main,
           "owc-cli health 非 2xx 时退出码非 0（HEALTHCHECK 生效）")

    # server.json 默认端口与 HEALTHCHECK 一致
    srv = json.loads(read(SERVER_JSON))
    conn_port = srv["connectors"][0]["port"]
    mgmt = srv["management"]
    rep.ok(conn_port == 8080, "server.json 默认 http connector 端口 = 8080", str(conn_port))
    rep.ok(mgmt["port"] == 9080 and mgmt["bind"] == "127.0.0.1" and mgmt.get("enabled") is True,
           "server.json 管理面 = 127.0.0.1:9080 且 enabled", f"bind={mgmt['bind']} port={mgmt['port']}")
    rep.ok(srv["server"]["shutdownGracePeriodSec"] == 30, "server.json shutdownGracePeriodSec = 30",
           str(srv["server"]["shutdownGracePeriodSec"]))
    rep.ok(srv["host"]["autoDeploy"] is True and "appBase" not in srv["host"],
           "server.json autoDeploy=true 且无 appBase（D7：应用目录固定 $OWC_HOME/apps，容器内自动部署链路）")
    rep.ok((TEMPLATE / "bin" / "owc").is_file() and (TEMPLATE / "conf" / "server.json").is_file(),
           "发行模板含 bin/owc、conf/server.json")
    hello_war = ROOT / "dist" / f"owc-{project_version()}" / "examples" / "hello.war"
    root_war = ROOT / "dist" / "demo-wars" / "ROOT.war"
    dist_name = "发行产物含 examples/hello.war 或 dist/demo-wars/ROOT.war（smoke-docker 的部署/门户断言依据）"
    if hello_war.is_file() or root_war.is_file():
        rep.ok(True, dist_name)
    elif not (ROOT / "dist").exists():
        # 全新检出（含 GitHub Actions verify job）没有 dist/；发行产物由 linux-dist / docker-smoke
        # job 与本地重建流程实际构建并冒烟。dist 存在但缺少产物仍视为失败，避免掩盖半成品构建。
        rep.skip(dist_name, "dist/ 未构建（全新检出）；由发行构建/冒烟 job 覆盖")
    else:
        rep.ok(False, dist_name, "dist/ 已存在但未见 hello.war 或 demo-wars/ROOT.war")

    # entrypoint
    rep.ok(ENTRYPOINT.is_file(), "docker/docker-entrypoint.sh 存在")
    if ENTRYPOINT.is_file():
        r = subprocess.run(["sh", "-n", str(ENTRYPOINT)], capture_output=True, text=True)
        rep.ok(r.returncode == 0, "sh -n docker/docker-entrypoint.sh", (r.stderr or "").strip()[:120])
        etext = read(ENTRYPOINT)
        rep.ok('exec "$OWC_HOME/bin/owc" "$@"' in etext, 'entrypoint 末尾 exec "$OWC_HOME/bin/owc" "$@"（PID 1 收信号）')
        rep.ok('set -eu' in etext, "entrypoint set -eu")
        rep.ok("OWC_HOME" in etext and "logs" in etext and "work" in etext and "temp" in etext and "apps" in etext,
               "entrypoint 创建可写目录 logs/work/temp/apps")
        rep.ok('set -- run' in etext and 'set -- run "$@"' in etext,
               "entrypoint 参数归一化：无参数→run；'-' 开头→补 run")
        rep.ok(re.search(r"(?m)^\s*owc\)\s*$", etext) is not None and "shift" in etext,
               "entrypoint 支持 `owc ...` 前缀去壳")
        rep.ok("no arguments" not in etext.lower(), "entrypoint 不依赖外部 GNU-only 参数")

    # smoke-docker.py 可解析
    rep.ok(SMOKE_DOCKER.is_file(), "scripts/smoke-docker.py 存在")
    if SMOKE_DOCKER.is_file():
        try:
            ast.parse(read(SMOKE_DOCKER))
            rep.ok(True, "scripts/smoke-docker.py 可被 ast 解析")
        except SyntaxError as e:
            rep.ok(False, "scripts/smoke-docker.py 可被 ast 解析", str(e))
        stext = read(SMOKE_DOCKER)
        for flag in ("--require-docker", "--dry-run", "--skip-build", "--keep", "shutil.which(\"docker\")"):
            rep.ok(flag in stext, f"smoke-docker.py 含 {flag}")


def check_yaml(rep: Report, ctx: dict) -> None:
    rep.section("docker-compose.yml / k8s/owc.yaml")
    # pom 版本（单一来源 helper）
    try:
        version = project_version()
    except SystemExit:
        version = ""
    rep.ok(bool(version), "从 pom.xml 取到项目版本", version)
    image = f"owc:{version}"
    java_opts = ctx.get("java_opts", "-Xms256m -Xmx512m")
    srv = json.loads(read(SERVER_JSON))
    grace = int(srv["server"]["shutdownGracePeriodSec"])

    # ---- compose ----
    cdocs, cbackend = load_yaml_docs(COMPOSE)
    ctext = read(COMPOSE)
    rep.ok(bool(cdocs), f"docker-compose.yml YAML 可解析（backend={cbackend or 'none'}）")
    if cdocs:
        c = cdocs[0]
        svc = (c.get("services") or {}).get("owc") or {}
        rep.ok(svc.get("build", {}).get("context") == ".." and svc.get("build", {}).get("dockerfile") == "docker/Dockerfile",
               "compose build.context=.. + dockerfile=docker/Dockerfile",
               f"{svc.get('build')}")
        rep.ok(svc.get("image") == image, f"compose image = {image}", str(svc.get("image")))
        ports = [str(p) for p in (svc.get("ports") or [])]
        rep.ok(any(p.endswith(":8080") for p in ports), "compose 发布 8080", str(ports))
        rep.ok(not any(":9080" in p for p in ports), "compose 未对外发布管理面 9080", str(ports))
        env = svc.get("environment") or {}
        if isinstance(env, list):
            env = dict(x.split("=", 1) for x in env if "=" in x)
        rep.ok(env.get("JAVA_OPTS") == java_opts, "compose JAVA_OPTS 与 Dockerfile 一致", str(env.get("JAVA_OPTS")))
        vols = [str(v) for v in (svc.get("volumes") or [])]
        for target in ("/opt/owc/apps", "/opt/owc/logs", "/opt/owc/work"):
            rep.ok(any(v.endswith(":" + target) for v in vols), f"compose 卷挂载 {target}")
        hc = svc.get("healthcheck") or {}
        hc_test = " ".join(str(x) for x in (hc.get("test") or [])) if isinstance(hc.get("test"), list) else str(hc.get("test"))
        rep.ok("owc-cli" in hc_test and "health" in hc_test and "127.0.0.1:9080" in hc_test,
               "compose healthcheck 调 owc-cli health（容器回环 9080）", hc_test[:120])
        rep.ok("JAVA_OPTS=" in hc_test and "-Xmx64m" in hc_test,
               "compose healthcheck 探针 JVM 用小的 JAVA_OPTS（不继承 -Xms256m）", hc_test[-90:])
        stop_grace = parse_duration_sec(svc.get("stop_grace_period"))
        rep.ok(stop_grace is not None and stop_grace >= grace,
               f"compose stop_grace_period ≥ shutdownGracePeriodSec（{grace}s）", f"stop_grace_period={svc.get('stop_grace_period')}")
        rep.ok("no-new-privileges:true" in [str(x) for x in (svc.get("security_opt") or [])],
               "compose security_opt no-new-privileges:true")
    else:
        rep.ok("dockerfile: docker/Dockerfile" in ctext and "8080:8080" in ctext and "owc-cli" in ctext and "stop_grace_period" in ctext,
               "compose 文本级检查（dockerfile/8080/owc-cli/stop_grace_period）")
        rep.warn("compose 结构级检查跳过", "无 PyYAML 且无 ruby；CI 建议安装 pyyaml 或 ruby")

    # ---- k8s ----
    kdocs, kbackend = load_yaml_docs(K8S)
    ktext = read(K8S)
    rep.ok(bool(kdocs), f"k8s/owc.yaml YAML 可解析（backend={kbackend or 'none'}）")
    if kdocs:
        dep = next((d for d in kdocs if d.get("kind") == "Deployment"), None)
        s = next((d for d in kdocs if d.get("kind") == "Service"), None)
        rep.ok(dep is not None and s is not None, "k8s 含 Deployment + Service 两个文档")
        if dep is not None and s is not None:
            pspec = dep["spec"]["template"]["spec"]
            cont = pspec["containers"][0]
            rep.ok(dep["spec"].get("replicas") == 1, "Deployment replicas=1（0.x 单实例）")
            rep.ok(dep["spec"].get("strategy", {}).get("type") == "Recreate",
                   "Deployment strategy=Recreate（更新期间不出现双实例）")
            rep.ok(cont.get("image") == image, f"k8s image = {image}", str(cont.get("image")))
            rep.ok(any(int(p.get("containerPort", 0)) == 8080 for p in (cont.get("ports") or [])),
                   "k8s containerPort 8080")
            sp = (s.get("spec", {}).get("ports") or [{}])[0]
            rep.ok(sp.get("port") == 80 and sp.get("targetPort") == 8080, "k8s Service 80 → 8080", str(sp))
            rep.ok(s.get("spec", {}).get("selector") == {"app": "owc"} and
                   dep["spec"]["template"]["metadata"]["labels"].get("app") == "owc",
                   "k8s Service selector 与 Pod labels 对齐")
            envs = {e.get("name"): e.get("value") for e in (cont.get("env") or [])}
            rep.ok(envs.get("JAVA_OPTS") == java_opts, "k8s JAVA_OPTS 与 Dockerfile 一致", str(envs.get("JAVA_OPTS")))
            for probe_name in ("readinessProbe", "livenessProbe"):
                probe = cont.get(probe_name) or {}
                cmd = " ".join(str(x) for x in ((probe.get("exec") or {}).get("command") or []))
                rep.ok("owc-cli" in cmd and "health" in cmd and "127.0.0.1:9080" in cmd,
                       f"k8s {probe_name} exec 调 owc-cli health（管理面仅回环 → 不能用 httpGet）", cmd[:140])
                rep.ok("JAVA_OPTS=" in cmd and "-Xmx64m" in cmd,
                       f"k8s {probe_name} 探针 JVM 用小的 JAVA_OPTS", cmd[-70:])
                for k in ("initialDelaySeconds", "periodSeconds", "timeoutSeconds", "failureThreshold"):
                    rep.ok(isinstance(probe.get(k), (int, float)), f"k8s {probe_name}.{k} 已设置", str(probe.get(k)))
            sec = pspec.get("securityContext") or {}
            rep.ok(sec.get("runAsNonRoot") is True and sec.get("runAsUser") == 1000
                   and sec.get("runAsGroup") == 1000 and sec.get("fsGroup") == 1000,
                   "k8s Pod securityContext：runAsNonRoot + uid/gid/fsGroup 1000", str(sec))
            csec = cont.get("securityContext") or {}
            rep.ok(csec.get("allowPrivilegeEscalation") is False and "ALL" in (csec.get("capabilities", {}).get("drop") or []),
                   "k8s 容器 allowPrivilegeEscalation=false + drop ALL caps")
            res = cont.get("resources") or {}
            req, lim = res.get("requests") or {}, res.get("limits") or {}
            rep.ok(bool(req.get("cpu")) and bool(req.get("memory")) and bool(lim.get("cpu")) and bool(lim.get("memory")),
                   "k8s resources requests/limits 均设置", str(res))
            mem = parse_memory_bytes(lim.get("memory"))
            rep.ok(mem is not None and mem >= 768 * 1024 ** 2,
                   "k8s memory limit ≥ 768Mi（-Xmx512m + JVM 开销/探针余量）", str(lim.get("memory")))
            tg = pspec.get("terminationGracePeriodSeconds")
            rep.ok(isinstance(tg, (int, float)) and tg >= grace,
                   f"k8s terminationGracePeriodSeconds ≥ shutdownGracePeriodSec（{grace}s）", str(tg))
            mounts = {m.get("mountPath") for m in (cont.get("volumeMounts") or [])}
            rep.ok({"/opt/owc/apps", "/opt/owc/logs", "/opt/owc/work", "/opt/owc/temp"} <= mounts,
                   "k8s volumeMounts 含 apps/logs/work/temp", str(sorted(str(x) for x in mounts)))
            rep.ok({m.get("name") for m in (cont.get("volumeMounts") or [])} <=
                   {v.get("name") for v in (pspec.get("volumes") or [])},
                   "k8s volumeMounts 与 volumes 名称对齐")
            # R9-TEST-04：emptyDir 会遮蔽镜像 apps/ROOT.war → 需要 initContainer 从镜像原路径种入 emptyDir
            seed = next((c for c in (pspec.get("initContainers") or []) if c.get("name") == "seed-apps"), None)
            seed_cmd = ""
            if seed is not None:
                seed_cmd = " ".join(str(x) for x in ((seed.get("command") or []) + (seed.get("args") or [])))
            seed_mounts = {m.get("mountPath") for m in ((seed or {}).get("volumeMounts") or [])}
            rep.ok(seed is not None and "/opt/owc/apps" in seed_cmd and "/seed/apps" in seed_cmd
                   and "hello.war" in seed_cmd and seed_mounts == {"/seed/apps"},
                   "k8s initContainer seed-apps 把镜像 /opt/owc/apps（ROOT.war）+ examples/hello.war 拷入 emptyDir"
                   "（首启 / 与 /hello/ 200；挂载点在 /seed/apps 以保留镜像源）", seed_cmd[:160])
    else:
        rep.ok("kind: Deployment" in ktext and "kind: Service" in ktext and "owc-cli" in ktext and "runAsNonRoot" in ktext,
               "k8s 文本级检查（Deployment/Service/owc-cli/runAsNonRoot）")
        rep.warn("k8s 结构级检查跳过", "无 PyYAML 且无 ruby；CI 建议安装 pyyaml 或 ruby")


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="OWC Docker 交付物静态校验（无 docker 可运行）")
    ap.add_argument("--quiet", action="store_true", help="只打印失败项 + 汇总")
    args = ap.parse_args(argv)

    rep = Report(quiet=args.quiet)
    print("=== OWC docker static checks（不构建镜像，只读校验）===")
    ctx = check_dockerfile(rep)
    check_scripts(rep)
    check_yaml(rep, ctx)
    total = rep.passed + rep.failed + rep.skipped
    print(f"\n=== RESULT: {'PASS' if rep.failed == 0 else 'FAIL'} — {rep.passed}/{total} checks passed, "
          f"{rep.failed} failed, {rep.skipped} skipped, {rep.warned} warning(s) ===")
    if rep.failed:
        print("失败项：")
        for f in rep.failures:
            print("  - " + f)
    return 0 if rep.failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
