#!/usr/bin/env python3
"""演示 WAR 应用集冒烟（Phase 8 演示）：把 demo WAR 部署到 OWC 并逐项验证端点。

覆盖 OWC 自研 8 个 WAR：root-demo（默认部署的 ROOT 门户）/ servlet-demo / jsp-demo / struts2-demo /
springmvc-demo / springboot-demo / waf-demo（OWC WAF 演示：页面/探测端点/状态/事件；WAF 开关/阻断见 smoke-waf-demo.py）/
admin-console（OWC 管理台）。
注：monitoring-demo 为可选外部演示（默认发行包不包含），不在此冒烟。

用法：cd owc && source scripts/setup-env.sh && python3 scripts/smoke-demo-apps.py
      可选 --wars-dir dist/demo-wars（默认）；--keep 保留临时目录。
输出：docs/release/demo-apps-smoke.log
"""
import argparse
import http.cookiejar
import json
import os
import pathlib
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
DIST = ROOT / "dist"


def project_version() -> str:
    """从根 pom.xml 取版本（演示 WAR 文件名 <artifact>-<version>.war 随版本变化）。"""
    m = re.search(r"<artifactId>owc-parent</artifactId>\s*<version>([^<]+)</version>",
                  (ROOT / "pom.xml").read_text(encoding="utf-8"))
    if not m:
        raise SystemExit("无法从根 pom.xml 解析 owc-parent 版本")
    return m.group(1).strip()


VERSION = project_version()

DEMOS = {
    "root-demo": {
        # 构建产物 ROOT.war → 上下文 /（默认部署在 apps/ROOT.war）
        "war_names": ["ROOT.war", "root-demo.war", f"root-demo-{VERSION}.war"],
        "deploy_as": "ROOT.war",
        "checks": [
            ("/", "OpenWeb Container"),
            ("/", "servlet-demo"),
            ("/", "springboot-demo"),
            ("/", "waf-demo"),
            ("/", "快速上手"),
            ("/", "自研管理台 admin-console"),
            ("/", "/admin-console/"),
            ("/", "对比 Tomcat"),
            ("/api/info", '"name": "OpenWeb Container"'),
            ("/api/info", '"rootApp": "ROOT.war"'),
            ("/api/info", '"demos"'),
            ("/api/info", '"id": "waf-demo"'),
            ("/api/info", '"adminConsole"'),
            ("/api/info", '"compare"'),
        ],
    },
    "servlet-demo": {
        "war_names": ["servlet-demo.war", f"servlet-demo-{VERSION}.war"],
        "checks": [
            ("/servlet-demo/hello", "Hello from servlet-demo (OpenWeb Container)"),
            ("/servlet-demo/echo?name=OWC", '"name":"OWC"'),
            ("/servlet-demo/echo?name=OWC", '"contextPath":"/servlet-demo"'),
            ("/servlet-demo/", "OWC servlet-demo"),
        ],
    },
    "jsp-demo": {
        "war_names": ["jsp-demo.war", f"jsp-demo-{VERSION}.war"],
        "checks": [
            ("/jsp-demo/", "OWC jsp-demo"),
            ("/jsp-demo/hello.jsp?name=OWC", "Hello, <b>OWC</b>"),
            ("/jsp-demo/hello.jsp?name=OWC", "param.name = OWC"),
            ("/jsp-demo/hello.jsp?name=OWC", "1 + 2 = 3"),
            ("/jsp-demo/loop.jsp", "item 5 — square = 25"),
            ("/jsp-demo/include.jsp?who=OWC", "FRAG(include 片段)"),
            ("/jsp-demo/include.jsp?who=OWC", "who=OWC"),
            ("/jsp-demo/forward?name=OWC", "from (request attribute) = servlet-forward"),
        ],
    },
    "struts2-demo": {
        "war_names": ["struts2-demo.war", f"struts2-demo-{VERSION}.war"],
        "checks": [
            ("/struts2-demo/api/hello?name=OWC", "Hello, OWC from Apache Struts 2"),
            ("/struts2-demo/api/hello?name=OWC", "HelloAction#execute"),
            ("/struts2-demo/hello?name=OWC", "Hello, OWC from Apache Struts 2 (JSP result)"),
        ],
    },
    "springmvc-demo": {
        "war_names": ["springmvc-demo.war", f"springmvc-demo-{VERSION}.war"],
        "checks": [
            ("/springmvc-demo/api/hello?name=OWC", "Hello, OWC from Spring MVC"),
            ("/springmvc-demo/api/hello?name=OWC", '"framework":"Spring Web MVC'),
            ("/springmvc-demo/api/time", '"now"'),
            ("/springmvc-demo/page", "Hello from Spring MVC view (JSP)"),
        ],
    },
    "springboot-demo": {
        "war_names": ["springboot-demo.war", f"springboot-demo-{VERSION}.war"],
        "checks": [
            ("/springboot-demo/api/hello?name=OWC", "Hello, OWC from Spring Boot"),
            ("/springboot-demo/api/time", "Spring Boot"),
            ("/springboot-demo/api/hello/OWC", "Hello, OWC from Spring Boot"),
        ],
    },
    "waf-demo": {
        "war_names": ["waf-demo.war", f"waf-demo-{VERSION}.war"],
        "checks": [
            ("/waf-demo/", "OWC WAF 演示"),
            ("/waf-demo/", "一键探测"),
            ("/waf-demo/", "演示配置片段"),
            ("/waf-demo/benign", "正常请求"),
            ("/waf-demo/status", '"app": "waf-demo"'),
            ("/waf-demo/status", '"javaVersion"'),
            ("/waf-demo/events", '"lines"'),
        ],
    },
    "admin-console": {
        # OWC 管理台：配置中心 / 即时操作 / 应用 / WAF / 生效矩阵 / 日志（OWC 管理应用）
        "war_names": ["admin-console.war", f"admin-console-{VERSION}.war"],
        "checks": [
            ("/admin-console/", "OWC 管理台"),
            ("/admin-console/", "配置中心"),
            ("/admin-console/", "即时操作"),
            ("/admin-console/", "生效矩阵"),
            ("/admin-console/api/overview", '"app":"admin-console"'),
            ("/admin-console/api/overview", '"hot":2'),
            ("/admin-console/api/config", '"effect":"hot"'),
            ("/admin-console/api/config", '"effect":"restart"'),
            ("/admin-console/api/logs?type=waf", '"ok":true'),
        ],
    },
}


def free_port() -> int:
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def http_get(url, timeout=5, opener=None):
    try:
        req = urllib.request.Request(url)
        with (opener.open(req, timeout=timeout) if opener else urllib.request.urlopen(req, timeout=timeout)) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")
    except Exception as e:  # noqa: BLE001
        return None, str(e)


def find_wars(wars_dir: pathlib.Path):
    """返回 {demo: war_path}。优先 wars_dir；否则从 owc-demos/*/target 收集。"""
    result = {}
    for demo, spec in DEMOS.items():
        found = None
        for name in spec["war_names"]:
            p = wars_dir / name
            if p.is_file():
                found = p
                break
        if found is None:
            for cand in (ROOT / "owc-demos" / demo / "target").glob("*.war"):
                if "sources" not in cand.name and "original" not in cand.name:
                    found = cand
                    break
        if found is not None:
            result[demo] = found
    return result


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--version", default=None)
    ap.add_argument("--wars-dir", default=str(DIST / "demo-wars"))
    ap.add_argument("--keep", action="store_true")
    args = ap.parse_args()
    version = args.version
    if not version:
        m = re.search(r"<artifactId>owc-parent</artifactId>\s*<version>([^<]+)</version>",
                      (ROOT / "pom.xml").read_text(encoding="utf-8"))
        version = m.group(1).strip()
    src_home = DIST / f"owc-{version}"
    if not src_home.is_dir():
        raise SystemExit(f"missing dist home {src_home}; run scripts/build-distribution.py first")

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

    log(f"=== OWC demo WAR smoke ({version}) @ {time.strftime('%Y-%m-%d %H:%M:%S')} ===")
    wars = find_wars(pathlib.Path(args.wars_dir))
    log(f"wars: " + ", ".join(f"{k}={v.name}({v.stat().st_size // 1024}KB)" for k, v in wars.items()))
    for demo in DEMOS:
        check(f"war present: {demo}", demo in wars)

    tmp = pathlib.Path(tempfile.mkdtemp(prefix="owc-demo-smoke-"))
    home = tmp / f"owc-{version}"
    try:
        shutil.copytree(src_home, home)
        http_port, mgmt_port = free_port(), free_port()
        cfg_path = home / "conf" / "server.json"
        cfg = json.loads(cfg_path.read_text())
        cfg["connectors"][0]["port"] = http_port
        cfg["connectors"][0]["bind"] = "127.0.0.1"
        cfg["management"]["port"] = mgmt_port
        cfg_path.write_text(json.dumps(cfg, indent=2), encoding="utf-8")

        def sh(args, timeout=120):
            return subprocess.run(args, cwd=str(home), capture_output=True, text=True, timeout=timeout)

        r = sh([str(home / "bin" / "owc"), "start"])
        check("owc start", r.returncode == 0, (r.stdout + r.stderr).strip()[:200])
        health = None
        deadline = time.time() + 30
        while time.time() < deadline:
            st, body = http_get(f"http://127.0.0.1:{mgmt_port}/api/v1/health")
            if st == 200 and "UP" in body:
                health = body
                break
            time.sleep(0.25)
        check("health 200 UP", health is not None, (health or "timeout")[:80])

        # 默认部署：发行包自带 apps/ROOT.war，启动后 / 即 OWC 欢迎/导航页（无需手动部署）
        root_home = None
        deadline = time.time() + 20
        while time.time() < deadline:
            st, body = http_get(f"http://127.0.0.1:{http_port}/")
            if st == 200 and "OpenWeb Container" in body:
                root_home = body
                break
            time.sleep(0.25)
        check("default ROOT app (apps/ROOT.war) serves / on fresh start", root_home is not None,
              (root_home or "timeout")[:100].replace("\n", " "))

        # 部署：复制全部 demo WAR 到 apps/（自动部署）
        copied = 0
        for demo, war in wars.items():
            deploy_name = DEMOS[demo].get("deploy_as", f"{demo}.war")
            dst = home / "apps" / deploy_name
            if dst.is_file() and dst.read_bytes() == war.read_bytes():
                continue  # 例如 ROOT.war：发行包已默认部署且内容一致，无需重复复制
            shutil.copy(war, dst)
            copied += 1
        log(f"copied {copied} WARs → apps/ (auto-deploy; 其余已默认部署)")

        # 逐 demo、逐检查轮询（整体容忍 Spring Boot 启动较慢：每项最多 60s）
        deadline_all = time.time() + 240
        for demo, spec in DEMOS.items():
            if demo not in wars:
                continue
            for path, expect in spec["checks"]:
                url = f"http://127.0.0.1:{http_port}{path}"
                seen = None
                hit = False
                while time.time() < min(deadline_all, time.time() + 12):
                    st, body = http_get(url)
                    seen = (st, body)
                    if st == 200 and expect in body:
                        hit = True
                        break
                    time.sleep(0.5)
                detail = "" if hit else (f"got status={seen[0]} body={seen[1].strip()[:180]}" if seen else "no response")
                check(f"{demo} GET {path} contains {expect!r}", hit, detail)

        # jsp-demo /forward 断言（上面已含）；servlet-demo session 计数需 cookie jar（两次递增）
        jar = http.cookiejar.CookieJar()
        opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
        s1, b1 = http_get(f"http://127.0.0.1:{http_port}/servlet-demo/session", opener=opener)
        s2, b2 = http_get(f"http://127.0.0.1:{http_port}/servlet-demo/session", opener=opener)
        check("servlet-demo /session count=1→2 (cookie JSESSIONID)",
              s1 == 200 and "count=1" in b1 and s2 == 200 and "count=2" in b2, f"{b1.strip()} | {b2.strip()}")

        # 管理面 apps 列表应包含 5 个 context（可选）
        log("--- deployment status via management (anonymous health only; see logs) ---")
        r = sh([str(home / "bin" / "owc"), "status"])
        check("owc status running", r.returncode == 0, r.stdout.strip()[:120])

        log_path = home / "logs" / "owc.log"
        log_text = log_path.read_text(errors="replace") if log_path.is_file() else ""
        deployed = [ln for ln in log_text.splitlines() if "Deployed [" in ln]
        log("deployed contexts: " + (", ".join(ln.split("Deployed ")[-1].split(" from ")[0] for ln in deployed) or "(none)"))

        r = sh([str(home / "bin" / "owc"), "stop"])
        check("owc stop", r.returncode == 0, r.stdout.strip()[:120])
        if not ok:
            log("\n--- last 40 lines of logs/owc.log ---")
            log("\n".join(log_text.splitlines()[-40:]))
            for p in sorted((home / "logs").glob("*.log")):
                if p.name != "owc.log":
                    log(f"\n--- {p.name} (tail) ---")
                    log("\n".join(p.read_text(errors="replace").splitlines()[-20:]))
    finally:
        if not args.keep:
            shutil.rmtree(tmp, ignore_errors=True)
        else:
            print("kept:", tmp)

    out = ROOT / "docs" / "release" / "demo-apps-smoke.log"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"\n=== RESULT: {'PASS' if ok else 'FAIL'} → {out.relative_to(ROOT)} ===")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
