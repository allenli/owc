#!/usr/bin/env python3
"""WAF 演示 WAR 端到端冒烟：启用演示 WAF 配置（block + login/upload/response/blocklist/autoban）→
验证 SQLi/XSS/路径穿越/命令注入/开放重定向 403、登录撞库 429+Retry-After、上传木马 403、
响应侧目录列表/钓鱼 403、威胁情报 blocklist 403、自动封禁（AUTOBAN 403）与 waf.log/events 事件。

运行时隔离：子进程环境移除 JAVA_HOME / OWC_JAVA_HOME，PATH 仅系统基础命令 → 同时验证发行包内置 runtime/。

用法：cd owc && source scripts/setup-env.sh && python3 scripts/smoke-waf-demo.py [--keep]
输出：stdout 摘要 + docs/release/waf-demo-smoke.log
"""
import argparse
import io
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


def free_port() -> int:
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--version", default=None)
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
    war = DIST / "demo-wars" / "waf-demo.war"
    if not war.is_file():
        raise SystemExit(f"missing {war}; run scripts/build-demo-wars.py first")

    lines = []
    ok = True
    results = []

    def log(msg):
        print(msg, flush=True)
        lines.append(msg)

    def check(name, cond, detail=""):
        nonlocal ok
        if not cond:
            ok = False
        results.append(cond)
        log(f"[{'PASS' if cond else 'FAIL'}] {name}" + (f" — {detail}" if detail else ""))

    tmp = pathlib.Path(tempfile.mkdtemp(prefix="owc-waf-demo-"))
    home = tmp / f"owc-{version}"
    try:
        shutil.copytree(src_home, home)
        http_port, mgmt_port = free_port(), free_port()
        cfg_path = home / "conf" / "server.json"
        cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
        cfg["connectors"][0]["port"] = http_port
        cfg["connectors"][0]["bind"] = "127.0.0.1"
        cfg["management"]["port"] = mgmt_port
        cfg["host"]["deployCheckIntervalSec"] = 2
        waf = cfg.setdefault("waf", {})
        waf.update({
            "enabled": True,
            "mode": "block",
            "anomalyThreshold": 3,
            "login": {"enabled": True, "paths": ["/waf-demo/login"],
                      "ip": {"maxAttempts": 5, "windowSeconds": 60, "blockSeconds": 120},
                      "account": {"maxAttempts": 100}},
            "upload": {"enabled": True, "paths": ["/waf-demo/upload"]},
            "response": {"enabled": True, "crs": True, "phishing": True},
            "blocklist": {"enabled": True, "file": "conf/waf/blocklist.json"},
            "autoban": {"enabled": True, "threshold": 20, "windowSeconds": 60, "banSeconds": 120,
                        "countInDetect": False},
        })
        cfg_path.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")
        (home / "conf" / "waf").mkdir(parents=True, exist_ok=True)
        (home / "conf" / "waf" / "state.json").unlink(missing_ok=True)  # 无运行期覆盖 → 用 server.json
        (home / "conf" / "waf" / "blocklist.json").write_text(json.dumps({
            "version": 1, "source": "owc-waf-demo",
            "userAgents": ["OWC-WAF-Demo-Bot"], "paths": ["^/waf-demo/blocked-path"],
            "ips": [], "domains": [], "hashes": [],
        }, ensure_ascii=False, indent=2), encoding="utf-8")
        shutil.copy(war, home / "apps" / "waf-demo.war")

        env = {k: v for k, v in os.environ.items() if k not in ("JAVA_HOME", "OWC_JAVA_HOME", "JAVA_OPTS")}
        env["PATH"] = "/usr/bin:/bin:/usr/sbin:/sbin"
        env.pop("CLASSPATH", None)

        def sh(argv, timeout=120):
            return subprocess.run(argv, cwd=str(home), env=env, capture_output=True, text=True, timeout=timeout)

        def req(method, path, body=None, headers=None, timeout=20):
            url = f"http://127.0.0.1:{http_port}{path}"
            r = urllib.request.Request(url, data=body, method=method)
            for k, v in (headers or {}).items():
                r.add_header(k, v)
            try:
                with urllib.request.urlopen(r, timeout=timeout) as resp:
                    return resp.status, dict(resp.headers.items()), resp.read().decode("utf-8", "replace")
            except urllib.error.HTTPError as e:
                return e.code, dict(e.headers.items()), e.read().decode("utf-8", "replace")

        def hget(headers, name):
            for k, v in headers.items():
                if k.lower() == name.lower():
                    return v
            return None

        r = sh([str(home / "bin" / "owc"), "runtime"])
        check("bundled runtime used in waf-demo smoke (no JAVA_HOME/PATH JDK)",
              r.returncode == 0 and "runtime: bundled" in r.stdout,
              r.stdout.strip().replace("\n", " | ")[:120])
        r = sh([str(home / "bin" / "owc"), "start"])
        check("owc start (with demo WAF config, bundled runtime)", r.returncode == 0, (r.stdout + r.stderr).strip()[:200])

        # 等待 waf-demo 部署完成（benign 200）
        benign_ready = None
        deadline = time.time() + 45
        while time.time() < deadline:
            try:
                st, hs, body = req("GET", "/waf-demo/benign")
                if st == 200 and "正常请求" in body:
                    benign_ready = (st, hs, body)
                    break
            except Exception:  # noqa: BLE001
                pass
            time.sleep(0.5)
        check("waf-demo deployed & GET /waf-demo/benign → 200 (WAF 未误报)", benign_ready is not None,
              (benign_ready[2][:80] if benign_ready else "timeout"))

        st, hs, body = req("GET", "/waf-demo/")
        check("GET /waf-demo/ → 200 演示首页（含 一键探测 / 演示配置片段）",
              st == 200 and "OWC WAF 演示" in body and "一键探测" in body and "演示配置片段" in body, f"status={st}")

        # ---- 请求侧规则（block 模式 → 403 + X-OWC-WAF: blocked）
        probes = [
            ("SQL 注入", "/waf-demo/sqli?id=1%27%20OR%20%271%27%3D%271"),
            ("XSS", "/waf-demo/xss?q=%3Cscript%3Ealert(1)%3C%2Fscript%3E"),
            ("路径穿越", "/waf-demo/traversal?file=..%2F..%2F..%2F..%2Fetc%2Fpasswd"),
            ("命令注入", "/waf-demo/rce?cmd=%3Bcat%20%2Fetc%2Fpasswd"),
            ("开放重定向", "/waf-demo/redirect?next=https%3A%2F%2Fevil.example%2Fphish"),
        ]
        for label, path in probes:
            st, hs, body = req("GET", path)
            check(f"{label} → 403 blocked（X-OWC-WAF: blocked；OCW 容器阻断页）",
                  st == 403 and hget(hs, "X-OWC-WAF") == "blocked" and "Request blocked by OWC WAF" in body,
                  f"status={st} waf={hget(hs, 'X-OWC-WAF')}")

        # ---- 上传木马（multipart）
        boundary = "----owcWafDemoB"
        shell = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"shell.jsp\"\r\n"
                 "Content-Type: application/octet-stream\r\n\r\n<%= Runtime.getRuntime().exec(\"id\") %>\r\n--" + boundary + "--\r\n")
        st, hs, body = req("POST", "/waf-demo/upload", body=shell.encode(),
                           headers={"Content-Type": "multipart/form-data; boundary=" + boundary})
        check("上传 shell.jsp → 403（UPLOAD 扩展名/webshell 检测）",
              st == 403 and hget(hs, "X-OWC-WAF") == "blocked", f"status={st} waf={hget(hs, 'X-OWC-WAF')}")
        benign_mp = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"note.txt\"\r\n"
                     "Content-Type: text/plain\r\n\r\nhello owc waf\r\n--" + boundary + "--\r\n")
        st, hs, body = req("POST", "/waf-demo/upload", body=benign_mp.encode(),
                           headers={"Content-Type": "multipart/form-data; boundary=" + boundary})
        check("上传 note.txt → 200（正常文件放行）", st == 200 and "上传已接收" in body, f"status={st}")

        # ---- 登录撞库：前 4 次 200，第 5 次起 429 + Retry-After
        login_body = b"account=demo&password=wrong"
        login_status = []
        retry = None
        for i in range(7):
            st, hs, body = req("POST", "/waf-demo/login", body=login_body,
                               headers={"Content-Type": "application/x-www-form-urlencoded"})
            login_status.append(st)
            if st == 429 and retry is None:
                retry = hget(hs, "Retry-After")
        check("登录撞库：前 4 次 200、第 5 次起 429 + Retry-After（LOGIN-IP-RATE）",
              login_status[:4] == [200, 200, 200, 200] and 429 in login_status[4:] and retry is not None,
              f"statuses={login_status} Retry-After={retry}")

        # ---- 响应侧：CRS 950130（目录列表，ERROR=4 → anomalyThreshold=4 阻断）与钓鱼 991201
        st, hs, body = req("GET", "/waf-demo/leak")
        check("响应侧 /waf-demo/leak（伪目录列表）→ 403（CRS 950130 响应阻断）",
              st == 403 and hget(hs, "X-OWC-WAF") == "blocked", f"status={st} waf={hget(hs, 'X-OWC-WAF')}")
        st, hs, body = req("GET", "/waf-demo/phish")
        check("响应侧 /waf-demo/phish（外域表单）→ 403（PHISHING 991201）",
              st == 403 and hget(hs, "X-OWC-WAF") == "blocked", f"status={st} waf={hget(hs, 'X-OWC-WAF')}")

        # ---- 威胁情报 blocklist：路径 + UA
        st, hs, body = req("GET", "/waf-demo/blocked-path")
        check("blocklist 路径 /waf-demo/blocked-path → 403（THREAT 991004）", st == 403 and hget(hs, "X-OWC-WAF") == "blocked",
              f"status={st}")
        st, hs, body = req("GET", "/waf-demo/benign", headers={"User-Agent": "OWC-WAF-Demo-Bot"})
        check("blocklist UA OWC-WAF-Demo-Bot → 403（THREAT 991003）", st == 403, f"status={st}")
        st, hs, body = req("GET", "/waf-demo/benign")
        check("正常 UA 的 /benign 仍 200（未被误封）", st == 200, f"status={st}")

        # ---- 事件与状态（须在自动封禁之前：封禁后同 IP 的 /events 也会被 403）
        st, hs, body = req("GET", "/waf-demo/events")
        check("GET /waf-demo/events → 200 且含多条 ruleId（980002 / 990101 / 991201 / 950130 等）",
              st == 200 and "980002" in body and "990101" in body and "991201" in body and "950130" in body,
              f"status={st} len={len(body)}")
        st, hs, body = req("GET", "/waf-demo/status")
        check("GET /waf-demo/status → 200（enabled=true, mode=block, events.count>0）",
              st == 200 and '"enabled": true' in body and '"mode": "block"' in body, f"status={st}")

        # ---- 自动封禁：继续发阻断级命中直至触发（threshold=20），之后正常请求也被 403（AUTOBAN 991101）
        banned = False
        for i in range(25):
            st, hs, body = req("GET", "/waf-demo/sqli?id=1%27%20OR%20%271%27%3D%271")
            if st != 403:
                break
            st2, hs2, body2 = req("GET", "/waf-demo/benign")
            if st2 == 403 and hget(hs2, "X-OWC-WAF") == "blocked":
                banned = True
                break
        check("自动封禁：累计阻断命中达阈值 → 正常请求也 403（AUTOBAN 991101）", banned,
              f"loop={i + 1}")
        st, hs, body = req("GET", "/waf-demo/benign")
        check("自动封禁后 /benign → 403（封禁生效，X-OWC-WAF: blocked）",
              banned and st == 403 and hget(hs, "X-OWC-WAF") == "blocked", f"status={st}")

        log_text = (home / "logs" / "waf.log").read_text(encoding="utf-8", errors="replace")
        for needle in ("980002", "980012", "UPLOAD", "LOGIN-IP-RATE", "950130", "PHISHING", "THREAT", "AUTOBAN"):
            check(f"logs/waf.log 记录 {needle}", needle in log_text)
        check("logs/waf.log 行数 > 20", len([l for l in log_text.splitlines() if l.strip()]) > 20,
              f"{len([l for l in log_text.splitlines() if l.strip()])} 行")

        r = sh([str(home / "bin" / "owc"), "stop"])
        check("owc stop (graceful)", r.returncode == 0, r.stdout.strip()[:80])
        log("\n--- waf.log 末 5 行 ---")
        log("\n".join(log_text.splitlines()[-5:]))
    finally:
        if not args.keep:
            shutil.rmtree(tmp, ignore_errors=True)
        else:
            print("kept:", tmp)

    out_dir = ROOT / "docs" / "release"
    out_dir.mkdir(parents=True, exist_ok=True)
    out = out_dir / "waf-demo-smoke.log"
    out.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"\n=== RESULT: {'PASS' if ok else 'FAIL'} ({sum(results)}/{len(results)} checks) → {out.relative_to(ROOT)} ===")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
