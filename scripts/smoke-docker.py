#!/usr/bin/env python3
"""OWC Docker 镜像构建 + 容器级冒烟（给 CI 的 ubuntu-latest / 有 Docker 的机器用）。

本机（开发机）没有 docker CLI 时脚本不会失败：打印 SKIP 并退出 0；CI 用 `--require-docker`
强制要求 docker 可用（缺失则退出 1，避免 CI 里静默跳过）。

有 docker 时的流程（全部真实执行，任一失败 → 退出 1）：
  1) docker build -f docker/Dockerfile -t owc:smoke .          （--skip-build 可跳过）
  2) docker run -d --name owc-smoke -p 127.0.0.1:<freeport>:8080 owc:smoke
  3) 等 GET http://127.0.0.1:<freeport>/ → 200 且含 "OpenWeb Container"（镜像自带 apps/ROOT.war）
  4) docker exec <name> /opt/owc/bin/owc-cli health --url http://127.0.0.1:9080
     → 退出 0 且 JSON status=UP（与 Dockerfile HEALTHCHECK 同一条命令；管理面只绑容器回环，
       宿主机不能直接访问 9080，所以必须 docker exec 进去探）
  5) docker exec <name> owc version | owc --version | owc runtime | owc-cli version
  6) docker exec <name> cp examples/hello.war apps/ → 等 GET /hello/ → 200 "Hello from OpenWeb Container"
     （验证容器内自动部署链路与卷权限）
  7) 等 docker inspect .State.Health.Status → healthy（验证 Dockerfile HEALTHCHECK 真正生效）
  8) docker exec id -u → 1000（非 root）；docker logs 断言启动日志
  9) docker stop -t 45 → 计时；inspect .State.ExitCode（0/143 视为优雅；137=SIGKILL 失败）
     且 OOMKilled=false；docker logs 断言 "Shutdown signal received" / "stopping" 优雅关闭日志
 10) 清理：默认 docker rm -f 容器 + docker rmi 本次构建的镜像；--keep 保留容器与镜像

退出码约定：
  0  PASS（有 docker 且全部检查通过）或 SKIP（无 docker / daemon 不可用，且未传 --require-docker）
  1  FAIL（冒烟失败；或传了 --require-docker 但 docker 不可用）
  2  argparse 用法错误（argparse 默认）

用法：
  # 本地（无 docker 时自动 SKIP，退出 0）
  python3 scripts/smoke-docker.py
  # 本地/CI 只打印将执行的命令（不调用 docker；无 docker 也可用）
  python3 scripts/smoke-docker.py --dry-run
  # CI（ubuntu-latest 自带 docker；缺失即失败）——脚本自己 build + run + 清理
  python3 scripts/smoke-docker.py --require-docker
  # 已单独 build 过镜像（例如 docker build -t owc:ci .），只跑容器冒烟
  python3 scripts/smoke-docker.py --require-docker --skip-build --image owc:ci
  # 保留容器/镜像排障
  python3 scripts/smoke-docker.py --keep

常用参数：--image owc:smoke  --name owc-smoke  --build-arg K=V（可重复）  --skip-build  --keep
          --build-timeout 2400  --startup-timeout 120  --health-timeout 90  --stop-timeout 45
"""
from __future__ import annotations

import argparse
import collections
import json
import pathlib
import re
import shlex
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
DEFAULT_IMAGE = "owc:smoke"
DEFAULT_NAME = "owc-smoke"
HEALTH_URL = "http://127.0.0.1:9080"
HEALTH_CMD = "/opt/owc/bin/owc-cli"
OWC_BIN = "/opt/owc/bin/owc"
PROBE_JAVA_OPTS = "-Xms16m -Xmx64m"


class SmokeAbort(Exception):
    """致命失败：中止后续步骤，仍执行清理与日志输出。"""


def sh_quote(cmd) -> str:
    return " ".join(shlex.quote(str(c)) for c in cmd)


def project_version() -> str:
    try:
        text = (ROOT / "pom.xml").read_text(encoding="utf-8")
        m = re.search(r"<artifactId>owc-parent</artifactId>\s*<version>([^<]+)</version>", text)
        if m:
            return m.group(1).strip()
    except OSError:
        pass
    return ""


def free_port() -> int:
    """向内核要一个当前空闲的 127.0.0.1 端口（关闭后立刻交给 docker -p；存在极小竞态，CI 可接受）。"""
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


# 本地回环探测不走环境代理（CI 若设了 http_proxy 也能直连 127.0.0.1）。
_LOCAL_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def http_get(url: str, timeout: float = 3.0):
    """返回 (status|None, body_or_error)。"""
    try:
        with _LOCAL_OPENER.open(url, timeout=timeout) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        try:
            body = e.read().decode("utf-8", "replace")
        except Exception:  # noqa: BLE001
            body = ""
        return e.code, body
    except Exception as e:  # noqa: BLE001
        return None, str(e)


def run_capture(cmd, timeout: float = 60, cwd=None):
    """运行命令并合并 stderr→stdout；超时返回 (124, 已读输出)。不抛异常。"""
    try:
        return subprocess.run(cmd, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                              text=True, errors="replace", timeout=timeout)
    except subprocess.TimeoutExpired as e:
        out = e.stdout or ""
        if isinstance(out, bytes):
            out = out.decode("utf-8", "replace")
        return subprocess.CompletedProcess(cmd, 124, out, "")
    except OSError as e:
        return subprocess.CompletedProcess(cmd, 127, "", str(e))


def run_stream(cmd, timeout: float, cwd=None):
    """实时打印输出（docker build 可能几分钟，CI 需要看到进度），同时保留末尾 100 行。返回 (rc, tail)。"""
    print("$ " + sh_quote(cmd), flush=True)
    try:
        p = subprocess.Popen(cmd, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             text=True, errors="replace", bufsize=1)
    except OSError as e:
        print(f"[error] cannot execute: {e}", flush=True)
        return 127, str(e)
    tail: collections.deque[str] = collections.deque(maxlen=100)

    def pump():
        try:
            assert p.stdout is not None
            for line in p.stdout:
                line = line.rstrip("\n")
                print("  " + line, flush=True)
                tail.append(line)
        except Exception:  # noqa: BLE001
            pass

    t = threading.Thread(target=pump, daemon=True)
    t.start()
    try:
        rc = p.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        print(f"[timeout] command exceeded {timeout:.0f}s; killing", flush=True)
        p.kill()
        try:
            p.wait(timeout=10)
        except Exception:  # noqa: BLE001
            pass
        t.join(timeout=5)
        return 124, "\n".join(tail)
    t.join(timeout=15)
    return rc, "\n".join(tail)


def health_status(text: str):
    """解析 `owc-cli health` 输出（pretty JSON）→ (是否 UP, 摘要)。"""
    try:
        data = json.loads(text)
        if isinstance(data, dict):
            return data.get("status") == "UP", f"status={data.get('status')}, liveness={data.get('liveness')}, readiness={data.get('readiness')}"
    except Exception:  # noqa: BLE001
        pass
    return ('"UP"' in text), text.strip()[:160]


def docker_daemon_ok(docker: str):
    r = run_capture([docker, "info", "--format", "{{.ServerVersion}}"], timeout=25)
    if r.returncode == 0:
        return True, (r.stdout or "").strip()
    detail = ((r.stdout or "") + (r.stderr or "")).strip().replace("\n", " ")[:300]
    return False, detail or f"docker info exit={r.returncode}"


def build_cmd(args) -> list[str]:
    cmd = ["docker", "build", "-f", args.dockerfile, "-t", args.image]
    for b in args.build_arg or []:
        cmd += ["--build-arg", b]
    cmd.append(args.context)
    return cmd


def run_cmd(args, port: int) -> list[str]:
    return ["docker", "run", "-d", "--name", args.name, "-p", f"127.0.0.1:{port}:8080", args.image]


def dry_run(args, docker) -> int:
    """只打印将执行的命令/检查，不调用 docker（本地无 docker 也能验证脚本逻辑）。"""
    print("=== OWC docker smoke — DRY RUN（不执行任何 docker 命令，不创建容器/镜像）===")
    if docker:
        print(f"docker CLI: {docker}")
    else:
        print("docker CLI: NOT FOUND（真实运行会 SKIP 并退出 0；--require-docker 则退出 1）")
    port = args.port if args.port else free_port()
    print(f"目标镜像: {args.image}   容器名: {args.name}   宿主机端口: 127.0.0.1:{port}")
    print("")
    if args.skip_build:
        print("# --skip-build：跳过 docker build，假定镜像已存在")
    else:
        print("# 1) 构建镜像（构建阶段：mvn install → build-demo-wars.py → build-distribution.py --no-build）")
        print("$ " + sh_quote(build_cmd(args)))
    print("# 2) 启动容器（entrypoint → exec /opt/owc/bin/owc run；默认 ROOT.war 自动部署）")
    print("$ " + sh_quote(run_cmd(args, port)))
    print(f"# 3) 轮询 GET http://127.0.0.1:{port}/ → 200 且含 'OpenWeb Container'（超时 {args.startup_timeout:g}s）")
    print("# 4) 管理面 health（容器回环 9080，宿主机不可达 → docker exec）：")
    print("$ " + sh_quote(["docker", "exec", args.name, HEALTH_CMD, "health", "--url", HEALTH_URL]))
    print("   # 期望 exit=0，输出 JSON status=UP / liveness=UP")
    print("# 5) 版本 + 内置运行时 + 非 root：")
    print("$ " + sh_quote(["docker", "exec", args.name, OWC_BIN, "version"]))
    print("$ " + sh_quote(["docker", "exec", args.name, OWC_BIN, "--version"]))
    print("$ " + sh_quote(["docker", "exec", args.name, OWC_BIN, "runtime"]))
    print("$ " + sh_quote(["docker", "exec", args.name, "/opt/owc/bin/owc-cli", "version"]))
    print("$ " + sh_quote(["docker", "exec", args.name, "id", "-u"]))
    print("# 6) 示例应用自动部署：")
    print("$ " + sh_quote(["docker", "exec", args.name, "cp", "/opt/owc/examples/hello.war", "/opt/owc/apps/hello.war"]))
    print(f"#    轮询 GET http://127.0.0.1:{port}/hello/ → 200 且含 'Hello from OpenWeb Container'（自动部署 ≤10s）")
    print("# 7) 等待 Dockerfile HEALTHCHECK 生效：")
    print("$ " + sh_quote(["docker", "inspect", "-f", "{{.State.Health.Status}}", args.name]) + "   # → healthy")
    print("# 8) 日志 + 优雅停止：")
    print("$ " + sh_quote(["docker", "logs", "--tail", "80", args.name]) + "   # 应含 'started in'")
    print("$ " + sh_quote(["docker", "stop", "-t", str(args.stop_timeout), args.name]))
    print("$ " + sh_quote(["docker", "inspect", "-f", "{{.State.ExitCode}} {{.State.OOMKilled}}", args.name]) + "   # 0/143 且 OOMKilled=false（137=SIGKILL 失败）")
    print("$ " + sh_quote(["docker", "logs", "--tail", "80", args.name]) + "   # 应含 'Shutdown signal received' / 'stopping'")
    print("# 9) 清理：")
    print("$ " + sh_quote(["docker", "rm", "-f", args.name]))
    if args.skip_build:
        print(f"# 不删除镜像 {args.image}（--skip-build：镜像不是本次构建的）")
    else:
        print("$ " + sh_quote(["docker", "rmi", args.image]) + "   # 本次构建的镜像；--keep 时跳过")
    print("")
    print("RESULT: DRY-RUN OK（以上命令未执行）")
    return 0


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(
        description="OWC Docker 镜像构建 + 运行冒烟（无 docker 打印 SKIP 退出 0；--require-docker 强制要求 docker）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog="退出码：0=PASS 或 SKIP（未 --require-docker）；1=FAIL 或 --require-docker 下 docker 不可用；2=用法错误",
    )
    ap.add_argument("--image", default=DEFAULT_IMAGE, help=f"镜像 tag（默认 {DEFAULT_IMAGE}）")
    ap.add_argument("--name", default=DEFAULT_NAME, help=f"容器名（默认 {DEFAULT_NAME}；同名残留会先被 docker rm -f）")
    ap.add_argument("--dockerfile", default="docker/Dockerfile", help="Dockerfile 路径（相对仓库根；默认 docker/Dockerfile）")
    ap.add_argument("--context", default=str(ROOT), help="docker build 上下文（默认仓库根）")
    ap.add_argument("--build-arg", action="append", default=[], metavar="K=V", help="传给 docker build 的 --build-arg（可重复）")
    ap.add_argument("--skip-build", action="store_true", help="跳过 docker build，直接使用已有 --image（不删除该镜像）")
    ap.add_argument("--keep", action="store_true", help="失败/成功后都保留容器与本次构建的镜像（便于排障）")
    ap.add_argument("--require-docker", action="store_true", help="要求 docker 可用（无 docker 或 daemon 不可用时退出 1；CI 用）")
    ap.add_argument("--dry-run", action="store_true", help="只打印将执行的命令与检查，不调用 docker；本地无 docker 也可用")
    ap.add_argument("--port", type=int, default=None, help="宿主机发布端口（默认自动选空闲端口）")
    ap.add_argument("--build-timeout", type=float, default=2400, help="docker build 超时秒数（默认 2400）")
    ap.add_argument("--startup-timeout", type=float, default=120, help="等待 HTTP / 与 /hello/ 就绪的秒数（默认 120）")
    ap.add_argument("--health-timeout", type=float, default=90, help="等待 HEALTHCHECK=healthy 的秒数（0=跳过该检查；默认 90）")
    ap.add_argument("--stop-timeout", type=int, default=45, help="docker stop -t 秒数（默认 45，需 > shutdownGracePeriodSec=30）")
    args = ap.parse_args(argv)

    if args.port is not None and not (1 <= args.port <= 65535):
        ap.error("--port 必须在 1..65535")

    docker = shutil.which("docker")

    if args.dry_run:
        return dry_run(args, docker)

    # ---- docker 可用性：缺失/daemon 不可用 → SKIP（默认 0）或 FAIL（--require-docker）----
    unavailable = None
    if docker is None:
        unavailable = "docker CLI not found in PATH"
    else:
        ok, detail = docker_daemon_ok(docker)
        if not ok:
            unavailable = f"docker daemon unavailable: {detail}"
    if unavailable:
        if args.require_docker:
            print(f"FAIL: {unavailable}（--require-docker：CI 必须真的构建并运行镜像）", file=sys.stderr)
            return 1
        print(f"SKIP: {unavailable}（本机无 docker；CI ubuntu job 会执行，带 --require-docker）")
        print("SKIP: 可先用 --dry-run 查看将执行的命令；有 docker 的环境执行 --require-docker。")
        return 0

    assert docker is not None
    checks: list[tuple[str, bool, str]] = []
    built = False
    container_created = False
    fatal = False

    def check(name: str, ok: bool, detail: str = "") -> bool:
        ok = bool(ok)
        checks.append((name, ok, detail))
        print(f"[{'PASS' if ok else 'FAIL'}] {name}" + (f" — {detail}" if detail else ""), flush=True)
        return ok

    def dump_logs(tail: int = 80):
        r = run_capture([docker, "logs", "--tail", str(tail), args.name], timeout=30)
        text = (r.stdout or "").rstrip()
        if text:
            print(f"--- docker logs --tail {tail} {args.name} ---", flush=True)
            print(text, flush=True)
            print("--- end docker logs ---", flush=True)

    def get_logs(tail: int = 500) -> str:
        return (run_capture([docker, "logs", "--tail", str(tail), args.name], timeout=30).stdout or "")

    def cleanup():
        if args.keep:
            print(f"[keep] 保留容器 {args.name!r}" + (f" 与镜像 {args.image!r}" if built else ""), flush=True)
            return
        if container_created:
            r = run_capture([docker, "rm", "-f", args.name], timeout=90)
            print(f"[cleanup] docker rm -f {args.name}: exit={r.returncode}", flush=True)
        if built:
            r = run_capture([docker, "rmi", args.image], timeout=180)
            print(f"[cleanup] docker rmi {args.image}: exit={r.returncode}", flush=True)

    port = args.port if args.port else free_port()
    started = time.time()
    print(f"=== OWC docker smoke · image={args.image} · container={args.name} · port=127.0.0.1:{port} → 8080 ===", flush=True)
    print(f"repo: {ROOT} · docker: {docker} · version: {project_version() or '?'}", flush=True)

    try:
        # 1) build
        if args.skip_build:
            print(f"[info] --skip-build：跳过 docker build，使用已有镜像 {args.image}", flush=True)
        else:
            rc, tail = run_stream(build_cmd(args), timeout=args.build_timeout, cwd=str(ROOT))
            built = rc == 0
            if not check("docker build -f docker/Dockerfile -t " + args.image, rc == 0,
                         f"exit={rc}" + ("" if rc == 0 else "；tail: " + tail[-500:].replace("\n", " | "))):
                raise SmokeAbort("docker build failed")
        r = run_capture([docker, "image", "inspect", args.image], timeout=60)
        if not check(f"镜像 {args.image} 存在", r.returncode == 0,
                     f"exit={r.returncode}" + ("" if r.returncode == 0 else f"：{r.stdout.strip()[:200]}")):
            raise SmokeAbort("image missing")

        # 清理同名残留容器（脚本专用名 owc-smoke；--keep 也先清掉上次残留，保证从干净状态起）
        names = set((run_capture([docker, "ps", "-a", "--format", "{{.Names}}"], timeout=30).stdout or "").splitlines())
        if args.name in names:
            print(f"[info] 发现同名残留容器 {args.name}，先 docker rm -f", flush=True)
            run_capture([docker, "rm", "-f", args.name], timeout=90)

        # 2) run
        r = run_capture(run_cmd(args, port), timeout=120)
        if r.returncode != 0:
            check("docker run -d（启动容器）", False, f"exit={r.returncode}：{r.stdout.strip()[:300]}")
            raise SmokeAbort("docker run failed")
        cid = (r.stdout or "").strip().splitlines()[-1] if (r.stdout or "").strip() else "?"
        container_created = True
        check("docker run -d（启动容器）", True, f"container={cid[:12]}；127.0.0.1:{port} → 8080")

        def container_running() -> bool:
            rr = run_capture([docker, "inspect", "-f", "{{.State.Running}}", args.name], timeout=30)
            return rr.returncode == 0 and (rr.stdout or "").strip() == "true"

        def wait_http(url: str, needle: str, timeout: float):
            """轮询 HTTP；容器提前退出则立即失败（避免白等）。返回 (ok, detail)。"""
            deadline = time.time() + timeout
            last = "no attempt"
            while time.time() < deadline:
                st, body = http_get(url)
                if st == 200 and needle in body:
                    return True, f"HTTP 200，{len(body)} bytes，含 {needle!r}"
                last = f"HTTP {st}" if st is not None else f"无响应（{body[:80]}）"
                if not container_running():
                    return False, last + "；容器已退出（见下方日志）"
                time.sleep(0.5)
            return False, last + f"；{timeout:g}s 超时"

        # 3) 默认 ROOT 门户（apps/ROOT.war 随发行包/镜像自带；验证 HTTP 端口映射与自动部署）
        ok, detail = wait_http(f"http://127.0.0.1:{port}/", "OpenWeb Container", args.startup_timeout)
        if not check("GET / → 200 且含 'OpenWeb Container'（默认 ROOT 门户）", ok, detail):
            raise SmokeAbort("HTTP / not ready")

        # 4) 管理面 health（= Dockerfile HEALTHCHECK 的命令；管理面只绑容器回环 127.0.0.1:9080）
        def probe_health():
            rr = run_capture([docker, "exec", args.name, HEALTH_CMD, "health", "--url", HEALTH_URL], timeout=25)
            out = (rr.stdout or "").strip()
            up, summary = health_status(out)
            return rr.returncode == 0 and up, f"exit={rr.returncode}；{summary or out[-160:]}"

        h_ok, h_detail = False, "no attempt"
        deadline = time.time() + 30
        while time.time() < deadline:
            h_ok, h_detail = probe_health()
            if h_ok:
                break
            time.sleep(0.5)
        if not check("docker exec owc-cli health → exit 0 且 status=UP（HEALTHCHECK 同命令）", h_ok, h_detail):
            raise SmokeAbort("health probe failed")

        # 5) 版本 / 内置运行时 / 非 root
        exp_ver = project_version()
        r = run_capture([docker, "exec", args.name, OWC_BIN, "version"], timeout=30)
        v = (r.stdout or "").strip()
        check("docker exec owc version → 版本行", r.returncode == 0 and "OpenWeb Container/" in v and (not exp_ver or exp_ver in v),
              f"exit={r.returncode}；{v[:120] or (r.stdout or '')[:120]}")
        r = run_capture([docker, "exec", args.name, OWC_BIN, "--version"], timeout=30)
        v2 = (r.stdout or "").strip()
        check("docker exec owc --version → 版本行", r.returncode == 0 and "OpenWeb Container/" in v2,
              f"exit={r.returncode}；{v2[:120]}")
        r = run_capture([docker, "exec", args.name, OWC_BIN, "runtime"], timeout=30)
        rt = (r.stdout or "").strip().replace("\n", " | ")
        check("docker exec owc runtime → bundled runtime", r.returncode == 0 and "runtime: bundled" in rt, rt[:160])
        r = run_capture([docker, "exec", args.name, "/opt/owc/bin/owc-cli", "version"], timeout=30)
        cv = (r.stdout or "").strip()
        check("docker exec owc-cli version → 版本行", r.returncode == 0 and "OpenWeb Container/" in cv,
              f"exit={r.returncode}；{cv[:120]}")
        r = run_capture([docker, "exec", args.name, "id", "-u"], timeout=30)
        uid = (r.stdout or "").strip()
        check("docker exec id -u → 1000（非 root 运行）", r.returncode == 0 and uid == "1000", f"uid={uid or '?'}")

        # 6) 示例应用自动部署（复制到 apps/ → Deployer 轮询自动部署 → /hello/）
        r = run_capture([docker, "exec", args.name, "cp", "/opt/owc/examples/hello.war", "/opt/owc/apps/hello.war"], timeout=30)
        if check("docker exec cp examples/hello.war apps/hello.war", r.returncode == 0,
                 f"exit={r.returncode}" + ("" if r.returncode == 0 else f"：{r.stdout.strip()[:200]}")):
            ok, detail = wait_http(f"http://127.0.0.1:{port}/hello/", "Hello from OpenWeb Container", args.startup_timeout)
            check("GET /hello/ → 200 'Hello from OpenWeb Container'（容器内自动部署）", ok, detail)

        # 7) 验证 Dockerfile HEALTHCHECK 真的被 docker 判定为 healthy
        if args.health_timeout > 0:
            hc = "unknown"
            deadline = time.time() + args.health_timeout
            while time.time() < deadline:
                r = run_capture([docker, "inspect", "-f", "{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}", args.name], timeout=20)
                hc = (r.stdout or "").strip() or "unknown"
                if hc in ("healthy", "unhealthy", "none"):
                    break
                time.sleep(1.0)
            check("Docker HEALTHCHECK → healthy（开始 25s + 间隔 30s，最多等 %.0fs）" % args.health_timeout,
                  hc == "healthy", f"health={hc}")
        else:
            print("[info] --health-timeout 0：跳过 HEALTHCHECK=healthy 等待", flush=True)

        # 8) 日志 + 优雅停止
        logs_before = get_logs()
        check("docker logs 含启动日志 'started in'", "started in" in logs_before,
              (next((ln for ln in logs_before.splitlines() if "started in" in ln), "") or (logs_before[-160:] if logs_before else "no logs"))[:200])

        t0 = time.time()
        r = run_capture([docker, "stop", "-t", str(args.stop_timeout), args.name], timeout=args.stop_timeout + 30)
        elapsed = time.time() - t0
        check(f"docker stop -t {args.stop_timeout} → 返回 0", r.returncode == 0,
              f"exit={r.returncode}，耗时 {elapsed:.1f}s" + (f"；{r.stdout.strip()[:120]}" if r.returncode != 0 else ""))
        r = run_capture([docker, "inspect", "-f", "{{.State.ExitCode}} {{.State.OOMKilled}}", args.name], timeout=30)
        parts = ((r.stdout or "").strip().split() + ["?", "?"])[:2]
        exit_code, oom = parts[0], parts[1]
        check("SIGTERM 后容器优雅退出（ExitCode 0/143，非 137/SIGKILL；OOMKilled=false）",
              exit_code in ("0", "143") and oom == "false", f"exit={exit_code}，OOMKilled={oom}，stop 耗时 {elapsed:.1f}s")
        logs_after = get_logs()
        shutdown_ok = ("Shutdown signal received" in logs_after or "stopping: graceful drain" in logs_after
                       or "Shutdown signal received" in logs_after)
        check("docker logs 含优雅关闭日志（'Shutdown signal received' / graceful drain）", shutdown_ok,
              (next((ln for ln in logs_after.splitlines() if "Shutdown signal received" in ln or "graceful drain" in ln), "") or logs_after[-160:])[:220])
    except SmokeAbort as e:
        fatal = True
        print(f"[abort] {e}", flush=True)
        if container_created:
            dump_logs(100)
    except KeyboardInterrupt:
        fatal = True
        print("[abort] interrupted by user", flush=True)
        if container_created:
            dump_logs(60)
    except Exception as e:  # noqa: BLE001
        fatal = True
        print(f"[FAIL] unexpected error: {type(e).__name__}: {e}", flush=True)
        if container_created:
            dump_logs(100)
    finally:
        cleanup()

    passed = sum(1 for _, ok, _ in checks if ok)
    total = len(checks)
    ok = (not fatal) and total > 0 and passed == total
    print(f"\n=== RESULT: {'PASS' if ok else 'FAIL'}（{passed}/{total} checks，{time.time() - started:.1f}s）===", flush=True)
    if not ok and container_created and not args.keep:
        print("[hint] 用 --keep 保留容器/镜像后排查：docker logs <name>；docker exec -it <name> sh", flush=True)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
