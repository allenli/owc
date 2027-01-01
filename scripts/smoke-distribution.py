#!/usr/bin/env python3
"""发行包验收冒烟：解压 tar.gz → 内置运行时自检（无 JAVA_HOME/PATH JDK）→ user-add → start →
owc check → 健康检查 → 部署示例 → /hello → JSP（jsp-demo → hello.jsp 需 javac/jdk.compiler）→ stop。

在全新临时目录中进行（模拟「安装 → 部署示例 → 健康检查 → 优雅关闭」流程）。
**运行时隔离**：子进程环境移除 JAVA_HOME / OWC_JAVA_HOME / JAVA_OPTS，PATH 仅 /usr/bin:/bin（无 JDK），
以验证 `runtime/` 内置精简运行时确实被使用、发行包不依赖系统 JDK / 环境变量。

用法：cd owc && python3 scripts/smoke-distribution.py [--version <version>]
输出：stdout 摘要 + 文档 docs/release/distribution-smoke.log
"""
import argparse
import glob
import hashlib
import json
import os
import pathlib
import re
import shutil
import signal
import socket
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
DIST = ROOT / "dist"


def free_port() -> int:
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def sha256(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def http_get(url: str, timeout=3):
    try:
        with urllib.request.urlopen(url, timeout=timeout) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except Exception as e:  # noqa: BLE001
        return None, str(e)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--version", default=None)
    ap.add_argument("--keep", action="store_true", help="keep extracted temp dir")
    args = ap.parse_args()
    version = args.version
    if not version:
        m = re.search(r"<artifactId>owc-parent</artifactId>\s*<version>([^<]+)</version>",
                      (ROOT / "pom.xml").read_text(encoding="utf-8"))
        version = m.group(1).strip()
    tar_path = DIST / f"owc-{version}.tar.gz"
    sums_path = DIST / "SHA256SUMS"
    if not tar_path.is_file():
        raise SystemExit(f"missing {tar_path}; run scripts/build-distribution.py first")

    lines = []
    ok = True

    def log(msg):
        print(msg, flush=True)
        lines.append(msg)

    def check(name, cond, detail=""):
        nonlocal ok
        status = "PASS" if cond else "FAIL"
        if not cond:
            ok = False
        log(f"[{status}] {name}" + (f" — {detail}" if detail else ""))
        return cond

    log(f"=== OWC distribution smoke ({version}) @ {time.strftime('%Y-%m-%d %H:%M:%S')} ===")
    # 1) checksum
    expected = None
    for ln in sums_path.read_text().splitlines():
        if ln.endswith(tar_path.name):
            expected = ln.split()[0]
    check("SHA256SUMS matches tarball", expected == sha256(tar_path), f"{expected}")

    tmp = pathlib.Path(tempfile.mkdtemp(prefix="owc-dist-smoke-"))
    try:
        with tarfile.open(tar_path, "r:gz") as tf:
            tf.extractall(tmp)
        home = tmp / f"owc-{version}"
        check("tar extracted", home.is_dir(), str(home))
        check("bin/owc executable", os.access(home / "bin" / "owc", os.X_OK))
        # 归档权限不变量（2026-12-29 实机验证发现旧产物 bin/owc=711、conf/server.json=600）：
        # root 解压到 /opt/owc 后非 root 运行用户应可读配置/README、可执行并读取脚本。
        for rel, want in (("bin/owc", 0o755), ("bin/owc-cli", 0o755), ("bin/owc.ps1", 0o644),
                          ("conf/server.json", 0o644), ("conf/service/systemd/owc.service", 0o644),
                          ("README.md", 0o644)):
            p = home / rel
            got = (p.stat().st_mode & 0o777) if p.exists() else None
            check(f"archive mode {rel} = {oct(want)}", got == want, oct(got) if got is not None else "missing")
        for rel in ("", "bin", "conf", "lib"):
            p = home / rel if rel else home
            got = p.stat().st_mode & 0o777
            check(f"archive dir mode {rel or '.'} = 0o755", got == 0o755, oct(got))
        check("lib jars present", len(list((home / "lib").glob("*.jar"))) >= 30,
              f"{len(list((home / 'lib').glob('*.jar')))} jars")
        check("examples/hello.war present", (home / "examples" / "hello.war").is_file())
        check("CONFIGURATION.md present (config reference shipped)", (home / "CONFIGURATION.md").is_file())
        check("conf/server.reference.jsonc present (commented reference)", (home / "conf" / "server.reference.jsonc").is_file())
        check("conf/README.md present", (home / "conf" / "README.md").is_file())
        check("conf/examples/*.jsonc present (>=5 scenario examples)",
              len(list((home / "conf" / "examples").glob("*.jsonc"))) >= 5,
              f"{len(list((home / 'conf' / 'examples').glob('*.jsonc')))} files")
        check("conf/waf/README.md + examples present",
              (home / "conf" / "waf" / "README.md").is_file()
              and (home / "conf" / "waf" / "examples" / "exclusions.example.jsonc").is_file()
              and (home / "conf" / "waf" / "examples" / "blocklist.example.jsonc").is_file())
        rt_java = home / "runtime" / "bin" / "java"
        check("bundled runtime/bin/java present & executable", rt_java.is_file() and os.access(rt_java, os.X_OK))
        check("bundled runtime metadata (runtime/owc-runtime.json)", (home / "runtime" / "owc-runtime.json").is_file())
        # 2026-12-30 OWC-R2 实机发现：Windows 启动器若把辅助变量导出为 OWC_*，会被配置加载器当覆盖键
        # （Unrecognized OWC_ environment variable → `owc check`/启动失败）；静态防回归（macOS CI 也能查）。
        launcher_text = ((home / "bin" / "owc-cli.bat").read_text(encoding="utf-8", errors="replace") + "\n"
                         + (home / "bin" / "owc-cli").read_text(encoding="utf-8", errors="replace"))
        leaked = [ln.strip() for ln in launcher_text.splitlines()
                  if ln.strip().startswith('set "OWC_') or ln.strip().startswith("export OWC_")]
        check("launchers export no OWC_* helper env var (would be parsed as config override)", not leaked,
              "; ".join(leaked)[:160])

        # 2) 改用空闲端口（不改默认值，仅为避免与宿主端口冲突）
        http_port, mgmt_port = free_port(), free_port()
        cfg_path = home / "conf" / "server.json"
        cfg = json.loads(cfg_path.read_text())
        cfg["connectors"][0]["port"] = http_port
        cfg["connectors"][0]["bind"] = "127.0.0.1"
        cfg["management"]["port"] = mgmt_port
        cfg["host"]["deployCheckIntervalSec"] = 2
        # 2026-12-26 第五轮：server.pidFile 由启动脚本读取（相对 OWC_HOME；本冒烟验证自定义路径 + stop 清理）
        cfg.setdefault("server", {})["pidFile"] = "logs/smoke-custom.pid"
        cfg_path.write_text(json.dumps(cfg, indent=2), encoding="utf-8")

        # 运行时隔离：去掉 JAVA_HOME/OWC_JAVA_HOME/JAVA_OPTS，PATH 不含 JDK（仅系统基础命令）
        env = {k: v for k, v in os.environ.items() if k not in ("JAVA_HOME", "OWC_JAVA_HOME", "JAVA_OPTS")}
        env["PATH"] = "/usr/bin:/bin:/usr/sbin:/sbin"
        env.pop("CLASSPATH", None)

        def sh(args, cwd=home, timeout=120):
            return subprocess.run(args, cwd=str(cwd), env=env, capture_output=True, text=True, timeout=timeout)

        # 2.5) 内置运行时自检（无 JAVA_HOME/PATH-JDK）
        r = sh([str(home / "bin" / "owc"), "runtime"])
        check("owc runtime → bundled runtime (no JAVA_HOME needed)",
              r.returncode == 0 and "runtime: bundled" in r.stdout,
              (r.stdout.strip().replace("\n", " | "))[:200] or r.stderr[:200])
        r = sh([str(home / "bin" / "owc"), "version"])
        check("owc version works without JDK env", r.returncode == 0 and "OpenWeb Container/" in r.stdout,
              r.stdout.strip()[:80] or r.stderr[:160])
        r = sh([str(home / "bin" / "owc-cli"), "version"])
        check("owc-cli version works without JDK env", r.returncode == 0 and r.stdout.strip() != "",
              (r.stdout.strip() or r.stderr.strip())[:100])

        # 2.6) owc init（OWC-DX 应用脚手架）：在调用方 cwd 生成 Maven WAR 工程；bin/owc init 透传
        init_caller = tmp / "init-caller"
        init_caller.mkdir(parents=True, exist_ok=True)
        r = sh([str(home / "bin" / "owc-cli"), "init", "smoke-app"], cwd=init_caller)
        r_help = sh([str(home / "bin" / "owc"), "init", "--help"])
        init_app = init_caller / "smoke-app"
        init_ok = (r.returncode == 0
                   and (init_app / "pom.xml").is_file()
                   and (init_app / "src" / "main" / "java" / "com" / "example" / "smokeapp" / "HelloServlet.java").is_file()
                   and (init_app / "src" / "main" / "webapp" / "WEB-INF" / "web.xml").is_file()
                   and (init_app / "README.md").is_file()
                   and r_help.returncode == 0 and "Usage: owc init" in r_help.stdout)
        check("owc init scaffolds Maven WAR project in caller cwd (owc-cli + bin/owc passthrough)", init_ok,
              (r.stdout.strip().splitlines()[0] if r.stdout.strip() else r.stderr.strip())[:160]
              + ("" if r_help.returncode == 0 else f"; help exit={r_help.returncode}"))

        # 3) user-add
        r = sh([str(home / "bin" / "owc-cli"), "user-add", "--name", "admin", "--roles", "admin"])
        token = None
        m = re.search(r"Token \(shown once; store securely\): (\S+)", r.stdout)
        if m:
            token = m.group(1)
        check("owc-cli user-add", r.returncode == 0 and token is not None, r.stdout.strip().splitlines()[0] if r.stdout else r.stderr[:200])
        users = home / "conf" / "mgmt-users"
        mode = oct(users.stat().st_mode & 0o777) if users.exists() else None
        check("mgmt-users mode 600", mode == "0o600", str(mode))

        # 4) owc check
        r = sh([str(home / "bin" / "owc"), "check"])
        check("owc check exit 0", r.returncode == 0, f"exit={r.returncode}; {r.stdout.strip()[:200]}")

        # 5) start
        r = sh([str(home / "bin" / "owc"), "start"])
        check("owc start", r.returncode == 0, r.stdout.strip())
        r = sh([str(home / "bin" / "owc"), "status"])
        check("owc status running", r.returncode == 0, r.stdout.strip())
        check("server.pidFile honored: logs/smoke-custom.pid (default logs/owc.pid absent)",
              (home / "logs" / "smoke-custom.pid").is_file() and not (home / "logs" / "owc.pid").exists(),
              f"custom={(home / 'logs' / 'smoke-custom.pid').is_file()} default={(home / 'logs' / 'owc.pid').exists()}")
        check("pid path pointer logs/owc.pid.path recorded for stop/status across pidFile edits",
              (home / "logs" / "owc.pid.path").is_file()
              and "smoke-custom.pid" in (home / "logs" / "owc.pid.path").read_text(encoding="utf-8"))

        # 6) health
        health = None
        deadline = time.time() + 20
        while time.time() < deadline:
            st, body = http_get(f"http://127.0.0.1:{mgmt_port}/api/v1/health")
            if st == 200 and "UP" in body:
                health = (st, body)
                break
            time.sleep(0.2)
        check("GET /api/v1/health → 200 UP", health is not None, (health[1][:120] if health else "timeout"))

        # 7) deploy example (auto-deploy via apps/)
        shutil.copy(home / "examples" / "hello.war", home / "apps" / "hello.war")
        hello = None
        deadline = time.time() + 30
        while time.time() < deadline:
            st, body = http_get(f"http://127.0.0.1:{http_port}/hello/")
            if st == 200 and "Hello from OpenWeb Container" in body:
                hello = (st, body)
                break
            time.sleep(0.5)
        check("GET /hello/ → 200 Hello from OpenWeb Container", hello is not None,
              hello[1].strip() if hello else "timeout")

        # 7.1) JSP 编译/渲染（验证内置运行时含 jdk.compiler：JspCompiler 用 ToolProvider.getSystemJavaCompiler）
        jsp_war = home / "examples" / "demos" / "jsp-demo.war"
        if jsp_war.is_file():
            shutil.copy(jsp_war, home / "apps" / "jsp-demo.war")
            jsp = None
            deadline = time.time() + 40
            while time.time() < deadline:
                st, body = http_get(f"http://127.0.0.1:{http_port}/jsp-demo/hello.jsp?name=owc")
                if st == 200 and "Hello, <b>owc</b>!" in body:
                    jsp = (st, body)
                    break
                time.sleep(0.5)
            check("JSP compile+render under bundled runtime (/jsp-demo/hello.jsp?name=owc → Hello, owc)",
                  jsp is not None, (jsp[1][:160] if jsp else "timeout/error"))
        else:
            check("JSP smoke (jsp-demo.war present in examples/demos/)", False, "missing examples/demos/jsp-demo.war")
        if token:
            r = sh([str(home / "bin" / "owc-cli"), "apps", "--url", f"http://127.0.0.1:{mgmt_port}", "--token", token])
            check("owc-cli apps lists /hello", r.returncode == 0 and "/hello" in r.stdout, (r.stdout.strip() or r.stderr.strip())[:160])
            r = sh([str(home / "bin" / "owc-cli"), "status", "--url", f"http://127.0.0.1:{mgmt_port}", "--token", token])
            check("owc-cli status (Bearer)", r.returncode == 0, r.stdout.strip().splitlines()[0] if r.stdout else r.stderr[:120])

        # 8) graceful stop
        t0 = time.time()
        r = sh([str(home / "bin" / "owc"), "stop"])
        elapsed = time.time() - t0
        check("owc stop (graceful)", r.returncode == 0, f"{r.stdout.strip()} ({elapsed:.1f}s)")
        r = sh([str(home / "bin" / "owc"), "status"])
        check("status after stop = not running (exit 3)", r.returncode == 3, r.stdout.strip())
        check("server.pidFile removed on stop", not (home / "logs" / "smoke-custom.pid").exists())
        check("pid path pointer removed on stop", not (home / "logs" / "owc.pid.path").exists())
        log_path = home / "logs" / "owc.log"
        log_text = log_path.read_text(errors="replace") if log_path.is_file() else ""
        check("logs/owc.log has startup line", "started in" in log_text)
        check("logs/owc.log has shutdown line", ("Stopping" in log_text or "stopped" in log_text or "shutdown" in log_text.lower()))
        check("access log written", (home / "logs" / "access.log").is_file(),
              f"{(home / 'logs' / 'access.log').stat().st_size if (home / 'logs' / 'access.log').is_file() else 0} bytes")

        log("\n--- last 12 lines of logs/owc.log ---")
        log("\n".join(log_text.splitlines()[-12:]))
    finally:
        if not args.keep:
            shutil.rmtree(tmp, ignore_errors=True)
        else:
            print("kept:", tmp)

    out_dir = ROOT / "docs" / "release"
    out_dir.mkdir(parents=True, exist_ok=True)
    out = out_dir / "distribution-smoke.log"
    out.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"\n=== RESULT: {'PASS' if ok else 'FAIL'} → {out.relative_to(ROOT)} ===")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
