#!/usr/bin/env python3
"""OWC 管理台（admin-console）端到端冒烟。

覆盖：
  1) 页面/概览/配置 schema（effect=hot|restart 标注、counts）；
  2) 配置保存：类型/范围/未知键校验（失败不改文件）；合法保存写盘 + 备份 + 原子替换；
     重启项 → restartRequired；WAF 即时项 → hotKeys/hotPending；
  3) 管理面 token 代理（无 token 401；token 用 owc-cli user-add 生成，启动前写入 mgmt-users）；
  4) 即时生效：/api/v1/waf/enable|mode|reload（state.json 覆盖；runtime 立即变化）与
     「保存 server.json 不会热加载」的反证（文件 enabled=true 时 runtime 仍为 false）；
  5) 应用：列表 / 重载 / 部署 hello / 卸载 / 部署 waf-demo（用于产生 WAF 事件）；
  6) 日志：waf.log 事件（980002）、audit.jsonl、owc.log；overview 计数更新；
  7) 重启后生效：改 waf.anomalyThreshold=7（restart）→ 重启前 status 仍 5 → bin/owc restart → status 7；
     token 仍有效（mgmt-users 启动时载入）。
  8) 2026-12-25 增强（108 字段之外的额外面板）：
     - 原始 JSON：GET/POST /api/config/raw（未脱敏原文仅 admin；语法/结构错误 400 不写盘；合法写 → 重启项）；
     - 配置回滚：GET /api/config/backups（server.json.bak + 时间戳快照）、POST /api/config/rollback；
     - WAF 排除项：GET/POST /api/waf/exclusions（rules/allow 校验、原子写、自动 waf reload 生效）；
     - TLS 证书：GET/POST /api/config/tls（口令脱敏、*** 保持原值、keyStore/协议/弱套件/口令校验、重启生效）；
     - schema 计数（2026-12-30 起）：12 组 / 108 字段（P2 OWC-ADMIN-SCHEMA 追加 16 键；即时 2 / 重启 106）；额外面板不入 schema。
  9) 2026-12-26 残余增强（管理台/管理面残余）：
     - 应用管理：单应用详情 GET /api/v1/applications/{ctx}、start/stop（经 /api/mgmt）、multipart WAR 上传
       POST /admin-console/api/applications/upload（原样转发管理面；admin token；401/403/415/400/201）；
     - 管理面日志尾部：GET /api/v1/logs?name=owc|access|audit|waf&tail=…（operator+；已脱敏；tail 上限）；
     - 配置回滚包含 exclusions：保存留 exclusions.json.bak + 时间戳快照；GET backups 增 exclusions 列表；
       POST /api/waf/exclusions/rollback 单独恢复；POST /api/config/rollback 的 includeExclusions / exclusionsFrom
       联动恢复（同刻快照优先 → exclusions.json.bak 回退；不传时既有行为不变）；
     - 管理台写操作审计：本地写成功 → logs/audit.jsonl（actor=admin-console，10 字段对齐管理面 AuditEntry，
       不含值/口令/raw/token）；GET /api/v1/audit 可读。

运行时隔离：子进程环境移除 JAVA_HOME / OWC_JAVA_HOME / JAVA_OPTS，PATH 仅系统基础命令 → 同时验证内置 runtime/。

用法：cd owc && source scripts/setup-env.sh && python3 scripts/smoke-admin-console.py [--keep]
输出：stdout 摘要 + docs/release/admin-console-smoke.log
"""
import argparse
import hashlib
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
    admin_war = DIST / "demo-wars" / "admin-console.war"
    waf_war = DIST / "demo-wars" / "waf-demo.war"
    if not admin_war.is_file() or not waf_war.is_file():
        raise SystemExit("missing admin-console.war / waf-demo.war; run scripts/build-demo-wars.py first")

    lines = []
    results = []

    def log(msg):
        print(msg, flush=True)
        lines.append(msg)

    def check(name, cond, detail=""):
        results.append(bool(cond))
        log(f"[{'PASS' if cond else 'FAIL'}] {name}" + (f" — {detail}" if detail else ""))

    tmp = pathlib.Path(tempfile.mkdtemp(prefix="owc-admin-console-"))
    home = tmp / f"owc-{version}"
    proc_started = False
    try:
        shutil.copytree(src_home, home)
        http_port, mgmt_port = free_port(), free_port()
        cfg_path = home / "conf" / "server.json"
        cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
        cfg["connectors"][0]["port"] = http_port
        cfg["connectors"][0]["bind"] = "127.0.0.1"
        cfg["management"]["port"] = mgmt_port
        cfg["host"]["deployCheckIntervalSec"] = 2
        cfg["waf"]["enabled"] = False   # 起始：WAF 关闭（server.json 默认）
        cfg["waf"]["mode"] = "detect"
        cfg_path.write_text(json.dumps(cfg, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        (home / "conf" / "waf").mkdir(parents=True, exist_ok=True)
        (home / "conf" / "waf" / "state.json").unlink(missing_ok=True)
        shutil.copy(admin_war, home / "apps" / "admin-console.war")
        shutil.copy(waf_war, home / "apps" / "waf-demo.war")
        # 供 autoDeploy=false 之后测试管理面「deploy 任意路径」（重启前先放到 appBase 之外）
        (home / "tmp-deploy").mkdir(parents=True, exist_ok=True)
        shutil.copy(DIST / "demo-wars" / "servlet-demo.war", home / "tmp-deploy" / "servlet-demo.war")

        env = {k: v for k, v in os.environ.items() if k not in ("JAVA_HOME", "OWC_JAVA_HOME", "JAVA_OPTS")}
        env["PATH"] = "/usr/bin:/bin:/usr/sbin:/sbin"
        env.pop("CLASSPATH", None)

        def sh(argv, timeout=180):
            return subprocess.run(argv, cwd=str(home), env=env, capture_output=True, text=True, timeout=timeout)

        # 启动前创建管理员（user-add 写 conf/mgmt-users；管理面启动时载入 → 必须重启才生效）
        r_add = sh(["bin/owc-cli", "user-add", "--name", "admin", "--roles", "admin"])
        m_tok = re.search(r"Token \(shown once;[^:]*\): (\S+)", r_add.stdout or "")
        token = m_tok.group(1) if m_tok else ""
        check("owc-cli user-add prints one-time admin token (before start)", bool(token) and r_add.returncode == 0,
              f"rc={r_add.returncode}")
        r_add_v = sh(["bin/owc-cli", "user-add", "--name", "viewer", "--roles", "viewer"])
        m_tok_v = re.search(r"Token \(shown once;[^:]*\): (\S+)", r_add_v.stdout or "")
        viewer_token = m_tok_v.group(1) if m_tok_v else ""

        def http(method, path, body=None, token_=None, headers=None, timeout=25, raw_body=None):
            url = f"http://127.0.0.1:{http_port}{path}"
            data = None
            h = dict(headers or {})
            if raw_body is not None:
                data = raw_body if isinstance(raw_body, bytes) else raw_body.encode("utf-8")
            elif body is not None:
                data = json.dumps(body).encode("utf-8")
                h.setdefault("Content-Type", "application/json")
            if token_:
                h["X-OWC-Token"] = token_
            req = urllib.request.Request(url, data=data, method=method, headers=h)
            try:
                with urllib.request.urlopen(req, timeout=timeout) as resp:
                    text = resp.read().decode("utf-8", "replace")
                    return resp.status, text, dict(resp.headers.items())
            except urllib.error.HTTPError as e:
                return e.code, e.read().decode("utf-8", "replace"), dict(e.headers.items()) if e.headers else {}

        def jhttp(method, path, body=None, token_=None, headers=None):
            st, text, hd = http(method, path, body=body, token_=token_, headers=headers)
            try:
                return st, json.loads(text)
            except Exception:
                return st, {"_raw": text[:400]}

        def mq(method, mpath, body=None, token_=None):
            """经 admin-console 的 /api/mgmt 代理调用管理面。"""
            return jhttp("POST", "/admin-console/api/mgmt", {"method": method, "path": mpath, "body": body}, token_=token_)

        def jhttp_raw(method, path, raw_body, headers=None):
            """发送原始字节请求体（multipart 等），返回 (status, json)。"""
            st, text, _ = http(method, path, raw_body=raw_body, headers=headers)
            try:
                return st, json.loads(text)
            except Exception:
                return st, {"_raw": text[:400]}

        def multipart(filename, content, field="file", boundary="----OWCAdminSmokeBoundary7d91"):
            disp = f'Content-Disposition: form-data; name="{field}"'
            if filename is not None:
                disp += f'; filename="{filename}"'
            b = [f"--{boundary}\r\n".encode(),
                 (disp + "\r\n").encode(),
                 b"Content-Type: application/octet-stream\r\n\r\n",
                 content,
                 f"\r\n--{boundary}--\r\n".encode()]
            return b"".join(b), f"multipart/form-data; boundary={boundary}"

        audit_path = home / "logs" / "audit.jsonl"

        def read_audit():
            """逐行解析 logs/audit.jsonl（2026-12-26：管理台写审计与管理面审计同文件）。"""
            rows = []
            if audit_path.is_file():
                for ln in audit_path.read_text(encoding="utf-8").splitlines():
                    ln = ln.strip()
                    if not ln:
                        continue
                    try:
                        rows.append(json.loads(ln))
                    except Exception:
                        rows.append({"_bad": ln[:160]})
            return rows

        def wait_ready(limit=110):
            end = time.time() + limit
            last = None
            while time.time() < end:
                try:
                    st, txt, _ = http("GET", "/admin-console/api/overview", timeout=4)
                    if st == 200 and '"admin-console"' in txt:
                        return True
                except Exception as e:
                    last = e
                time.sleep(1)
            log(f"[wait] not ready: {last}")
            return False

        r = sh(["bin/owc", "start"], timeout=120)
        proc_started = True
        check("bin/owc start (no JAVA_HOME/PATH JDK → bundled runtime)", r.returncode == 0, (r.stdout or r.stderr or "").strip()[:120])
        ready = wait_ready()
        check("admin-console available (GET /admin-console/api/overview)", ready)

        # ---------- 1) page / overview / schema ----------
        st, page, _ = http("GET", "/admin-console/")
        check("GET /admin-console/ → 200", st == 200)
        check("page contains app title 'OWC 管理台'", "OWC 管理台" in page)
        for kw in ("配置中心", "即时操作", "应用管理", "WAF 状态", "生效矩阵", "管理面连接", "mgmt-users",
                   "运行时：线程、连接与只读配置视图"):
            check(f"page contains '{kw}'", kw in page)
        for kw in ("TLS 证书", "原始 JSON", "配置回滚", "WAF 排除项", "108 字段之外"):
            check(f"page contains new panel keyword '{kw}'", kw in page)
        check("page has extra panels (#cfgTls/#cfgRaw/#cfgBackups/#wafExcl)",
              all(f'id="{x}"' in page for x in ("cfgTls", "cfgRaw", "cfgBackups", "wafExcl")))
        check("page has 运行时 section (#runtime)", 'id="runtime"' in page)
        check("page mentions 即时 & 重启 badges", 'class="badge b-hot"' in page and 'class="badge b-restart"' in page)
        check("page mentions 未接入 badge (unwired keys)", 'class="badge b-unwired"' in page and "未接入" in page)
        # ---------- 1c) 2026-12-26：新 UI 元素（应用详情/启停/上传、管理面日志尾部、exclusions 快照、回滚联动） ----------
        check("page has 2026-12-26 UI panels/controls (#mgmtLogs/#appUploadFile/#appUpload/#rbIncludeExcl/#bakExclBody)",
              all(f'id="{x}"' in page for x in ("mgmtLogs", "appUploadFile", "appUpload", "rbIncludeExcl",
                                                "bakExclBody", "bakExclMeta", "mLogName", "mLogTail", "mLogLoad")))
        for kw in ("管理面日志尾部", "上传 WAR 并部署", "WAF 排除项快照", "同时恢复对应的 WAF 排除项快照",
                   "applications/upload", "api/v1/logs", "data-appdetail", "data-exrollback",
                   "includeExclusions", "exclusions.json.bak-", "application/json"):
            check(f"page contains 2026-12-26 UI keyword '{kw}'", kw in page)
        check("page apps section advertises 详情 / 启动 / 停止 / 上传（start-stop via /api/v1/applications/{ctx}）",
              "详情、启停、上传" in page and "/start|stop" in page and "GET /api/v1/applications/" in page)
        st, ov = jhttp("GET", "/admin-console/api/overview")
        check("overview app == admin-console", st == 200 and ov.get("app") == "admin-console")
        counts = ov.get("counts", {})
        check("overview counts: hot == 2 (waf.enabled / waf.mode)", counts.get("hot") == 2, str(counts))
        check("overview counts: total == hot + restart + unwired (unwired 0, restart 106; 第五轮 pidFile 接线 + P2 16 键)",
              counts.get("total") == counts.get("hot", 0) + counts.get("restart", 0) + counts.get("unwired", 0)
              and counts.get("unwired") == 0 and counts.get("restart", 0) == 106, str(counts))
        check("overview serverInfo starts 'OpenWeb Container/'", str(ov.get("serverInfo", "")).startswith("OpenWeb Container/"))
        check("overview configFile is conf/server.json", str(ov.get("configFile", "")).endswith("conf/server.json"), str(ov.get("configFile")))
        check("overview apps include admin-console.war & waf-demo.war", "admin-console.war" in (ov.get("apps") or []) and "waf-demo.war" in (ov.get("apps") or []))

        st, cj = jhttp("GET", "/admin-console/api/config")
        groups = cj.get("groups", [])
        flat = {}
        for g in groups:
            for f in g.get("fields", []):
                flat[f["key"]] = f
        check("config: groups >= 11", st == 200 and len(groups) >= 11, f"{len(groups)} groups")
        check("config: waf.enabled effect == hot", flat.get("waf.enabled", {}).get("effect") == "hot")
        check("config: waf.mode effect == hot", flat.get("waf.mode", {}).get("effect") == "hot")
        check("config: connectors.0.port effect == restart", flat.get("connectors.0.port", {}).get("effect") == "restart")
        check("config: session.persistence effect == restart (wired)", flat.get("session.persistence", {}).get("effect") == "restart")
        # 2026-12-26 第四轮：11 个原「未接入」键接线；第五轮 server.pidFile 由启动脚本读取 → 全部 12 个原未接入键 restart
        wired_keys = ("session.cookieName", "session.timeoutMin", "session.httpOnly", "session.sameSite",
                      "session.maxSessionsPerContext", "server.name", "server.development",
                      "connectors.0.name", "connectors.0.protocol", "host.name", "engine.defaultHost",
                      "server.pidFile")
        check("config: 12 previously-unwired keys now restart-effective (server/session/connector/host/pidFile)",
              all(flat.get(k, {}).get("effect") == "restart" for k in wired_keys),
              str({k: flat.get(k, {}).get("effect") for k in wired_keys}))
        check("config: no unwired keys remain (0)", not any(f.get("effect") == "unwired" for f in flat.values()))
        check("config: limits defaults reflect Tier 3 defaults (maxThreads=128, maxQueueSize=200)",
              flat.get("limits.maxThreads", {}).get("value") == 128 and flat.get("limits.maxQueueSize", {}).get("value") == 200)
        check("config: waf.mode initial value == detect", flat.get("waf.mode", {}).get("value") == "detect")
        check("config: total fields == overview counts.total", sum(len(g.get("fields", [])) for g in groups) == counts.get("total"))
        check("config: schema count — 12 groups / 108 fields (P2 added 16 keys 2026-12-30; extra panels not in schema)",
              len(groups) == 12 and sum(len(g.get("fields", [])) for g in groups) == 108,
              f"{len(groups)} groups / {sum(len(g.get('fields', [])) for g in groups)} fields")
        check("config: http2 group included — connectors.0.http2.* × 4, all restart",
              all(flat.get(k, {}).get("effect") == "restart" for k in (
                  "connectors.0.http2.idleTimeoutMs", "connectors.0.http2.maxHeaderListSize",
                  "connectors.0.http2.maxConcurrentStreams", "connectors.0.http2.streamReadTimeoutMs"))
              and sum(1 for k in flat if ".http2." in k) == 4)
        # 2026-12-30 P2 OWC-ADMIN-SCHEMA：+16 模板已有键（host/management/waf.ext），全部重启生效。
        p2_keys = {
            "host.unpackWars": True,
            "management.usersFile": "conf/mgmt-users",
            "waf.login.ip.maxAttempts": 20,
            "waf.login.ip.windowSeconds": 60,
            "waf.login.ip.blockSeconds": 300,
            "waf.login.account.maxAttempts": 30,
            "waf.login.account.windowSeconds": 300,
            "waf.login.account.blockSeconds": 900,
            "waf.response.allowedDomains": [],
            "waf.response.crs": True,
            "waf.response.maxInspectBodyBytes": 65536,
            "waf.response.phishing": True,
            "waf.response.scanBudgetMs": 100,
            "waf.update.autoApply": True,
            "waf.update.channel": "lts",
            "waf.update.publicKey": "",
        }
        check("config: P2 schema — 16 template keys present with template defaults, all restart",
              all(k in flat and flat[k].get("effect") == "restart" and flat[k].get("value") == v
                  for k, v in p2_keys.items()),
              str({k: (flat.get(k, {}).get("effect"), flat.get(k, {}).get("value")) for k in p2_keys}))
        grp_counts = {g.get("id"): len(g.get("fields", [])) for g in groups}
        check("config: P2 schema group counts — host 5 / management 7 / waf.ext 37; no host.appBase (D7)",
              grp_counts.get("host") == 5 and grp_counts.get("management") == 7 and grp_counts.get("waf.ext") == 37
              and "host.appBase" not in flat, str(grp_counts))
        check("config: P2 ranges + channel enum (login 1..100000/1..86400; response 1024..67108864, 1..10000; lts|latest)",
              all(flat[k].get("min") == 1 and flat[k].get("max") == 100000
                  for k in ("waf.login.ip.maxAttempts", "waf.login.account.maxAttempts"))
              and all(flat[k].get("min") == 1 and flat[k].get("max") == 86400
                      for k in ("waf.login.ip.windowSeconds", "waf.login.ip.blockSeconds",
                                "waf.login.account.windowSeconds", "waf.login.account.blockSeconds"))
              and flat["waf.response.maxInspectBodyBytes"].get("min") == 1024
              and flat["waf.response.maxInspectBodyBytes"].get("max") == 67108864
              and flat["waf.response.scanBudgetMs"].get("min") == 1
              and flat["waf.response.scanBudgetMs"].get("max") == 10000
              and flat["waf.update.channel"].get("options") == ["lts", "latest"],
              str({k: (flat.get(k, {}).get("min"), flat.get(k, {}).get("max"), flat.get(k, {}).get("options"))
                   for k in ("waf.login.ip.maxAttempts", "waf.response.maxInspectBodyBytes", "waf.response.scanBudgetMs", "waf.update.channel")}))

        # ---------- 1a2) http2 保存（2026-12-26；默认 server.json 无 connectors[0].http2 节点 → setPath 需补建中间 map） ----------
        check("config: http2 idleTimeoutMs displays inherited limits.keepAliveTimeoutMs when unset",
              flat.get("connectors.0.http2.idleTimeoutMs", {}).get("value")
              == flat.get("limits.keepAliveTimeoutMs", {}).get("value", 30000))
        st, rj = jhttp("POST", "/admin-console/api/config",
                       {"changes": {"connectors.0.http2.maxConcurrentStreams": 4096}}, token_=token)
        check("save http2.maxConcurrentStreams=4096 with no http2 node in server.json → 200 saved=1 (no write_failed)",
              st == 200 and rj.get("ok") is True and rj.get("saved") == 1
              and rj.get("changed") == ["connectors.0.http2.maxConcurrentStreams"]
              and rj.get("restartRequired") == ["connectors.0.http2.maxConcurrentStreams"], str(rj)[:200])
        disk = json.loads(cfg_path.read_text(encoding="utf-8"))
        check("server.json now has connectors[0].http2.maxConcurrentStreams=4096 (parent node created)",
              disk.get("connectors", [{}])[0].get("http2", {}).get("maxConcurrentStreams") == 4096)
        st, cj_h2 = jhttp("GET", "/admin-console/api/config")
        h2val = {f["key"]: f["value"] for g in cj_h2.get("groups", []) for f in g.get("fields", [])}
        check("GET config reflects saved http2.maxConcurrentStreams == 4096",
              h2val.get("connectors.0.http2.maxConcurrentStreams") == 4096)

        # ---------- 1b) 安全：/api/config raw 脱敏（2026-12-25 方案 A） ----------
        raw_disk = json.loads(cfg_path.read_text(encoding="utf-8"))
        raw_disk["smokeProbeToken"] = "SMOKE-SECRET-TOKEN-123"
        cfg_path.write_text(json.dumps(raw_disk, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        st, cj_r = jhttp("GET", "/admin-console/api/config")
        raw_text = str(cj_r.get("raw", ""))
        check("config raw masks sensitive key (smokeProbeToken → ***, no plaintext)",
              st == 200 and "SMOKE-SECRET-TOKEN-123" not in json.dumps(cj_r) and "***" in raw_text, raw_text[:120])
        raw_disk.pop("smokeProbeToken", None)
        cfg_path.write_text(json.dumps(raw_disk, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

        orig_sha = hashlib.sha256(cfg_path.read_bytes()).hexdigest()

        # ---------- 2) validation (no write on error) ----------
        st, rj = jhttp("POST", "/admin-console/api/config", {"changes": {"no.such.key": 1}}, token_=token)
        check("unknown config key → 400 + validation_failed", st == 400 and rj.get("ok") is False and rj.get("error") == "validation_failed", str(rj)[:140])
        st, rj = jhttp("POST", "/admin-console/api/config", {"changes": {"connectors.0.port": 99999}}, token_=token)
        check("out-of-range port 99999 → 400 (不能大于)", st == 400 and any("不能大于" in e for e in rj.get("errors", [])), str(rj.get("errors")))
        check("invalid save leaves server.json byte-identical", hashlib.sha256(cfg_path.read_bytes()).hexdigest() == orig_sha)
        # 2026-12-26 第五轮：server.pidFile 接线（启动脚本读取）→ 可保存
        st, rj = jhttp("POST", "/admin-console/api/config", {"changes": {"server.pidFile": "logs/custom-owc.pid"}}, token_=token)
        check("save server.pidFile → 200 saved=1 + restartRequired (launcher reads it)",
              st == 200 and rj.get("ok") is True and rj.get("saved") == 1
              and rj.get("restartRequired") == ["server.pidFile"], str(rj)[:200])
        disk = json.loads(cfg_path.read_text(encoding="utf-8"))
        check("server.json updated: server.pidFile=logs/custom-owc.pid",
              disk.get("server", {}).get("pidFile") == "logs/custom-owc.pid")

        # ---------- 2b) 2026-12-26 第四轮：原未接入 11 键已接线 → 可保存（restart 生效） ----------
        st, rj = jhttp("POST", "/admin-console/api/config",
                       {"changes": {"session.timeoutMin": 45, "server.name": "Smoke-OWC"}}, token_=token)
        check("save newly wired session.timeoutMin + server.name → 200 saved=2 + restartRequired",
              st == 200 and rj.get("ok") is True and rj.get("saved") == 2
              and sorted(rj.get("restartRequired", [])) == ["server.name", "session.timeoutMin"], str(rj)[:200])
        disk = json.loads(cfg_path.read_text(encoding="utf-8"))
        check("server.json updated: session.timeoutMin=45, server.name=Smoke-OWC",
              disk.get("session", {}).get("timeoutMin") == 45 and disk.get("server", {}).get("name") == "Smoke-OWC")

        # ---------- 3) valid save: restart-only keys ----------
        st, rj = jhttp("POST", "/admin-console/api/config",
                       {"changes": {"limits.maxThreads": 222, "waf.paranoiaLevel": 2}}, token_=token)
        check("save restart keys → 200 saved=2", st == 200 and rj.get("ok") is True and rj.get("saved") == 2, str(rj)[:160])
        check("response restartRequired lists limits.maxThreads & waf.paranoiaLevel",
              sorted(rj.get("restartRequired", [])) == ["limits.maxThreads", "waf.paranoiaLevel"], str(rj.get("restartRequired")))
        check("response hotKeys empty", rj.get("hotKeys") == [])
        disk = json.loads(cfg_path.read_text(encoding="utf-8"))
        check("server.json updated: limits.maxThreads=222, waf.paranoiaLevel=2",
              disk.get("limits", {}).get("maxThreads") == 222 and disk.get("waf", {}).get("paranoiaLevel") == 2)
        bak = cfg_path.with_name("server.json.bak")
        # 格式无关解析（写盘经 Jackson pretty → `"maxThreads" : 128` 冒号前可能有空格）
        bak_json = json.loads(bak.read_text(encoding="utf-8")) if bak.is_file() else {}
        check("server.json.bak created with previous content", bak.is_file()
              and bak_json.get("limits", {}).get("maxThreads") == 128
              and bak_json.get("session", {}).get("timeoutMin") == 45,
              str({k: bak_json.get(k) for k in ("limits", "session")})[:160])
        st, cj2 = jhttp("GET", "/admin-console/api/config")
        v = {f["key"]: f["value"] for g in cj2.get("groups", []) for f in g.get("fields", [])}
        check("config GET reflects saved values", v.get("limits.maxThreads") == 222 and v.get("waf.paranoiaLevel") == 2)

        # ---------- 3b) 2026-12-26：管理台写操作审计（logs/audit.jsonl；管理面 AuditEntry 同格式） ----------
        ac = [e for e in read_audit() if e.get("actor") == "admin-console"]
        ac_save = [e for e in ac if e.get("action") == "config.save"]
        check("audit(2026-12-26): console config save appended to logs/audit.jsonl (actor admin-console, POST, 200)",
              bool(ac_save) and ac_save[-1].get("path") == "/admin-console/api/config"
              and ac_save[-1].get("method") == "POST" and ac_save[-1].get("status") == 200
              and ac_save[-1].get("roles") == "admin" and ac_save[-1].get("remote") == "127.0.0.1",
              str(ac_save[-1:])[:240])
        check("audit(2026-12-26): console audit entry has AuditEntry fields (ts/actor/roles/remote/method/path/action/status/durationMs/detail)",
              bool(ac_save) and all(k in ac_save[-1] for k in ("ts", "actor", "roles", "remote", "method", "path",
                                                               "action", "status", "durationMs", "detail"))
              and isinstance(ac_save[-1].get("durationMs"), int) and isinstance(ac_save[-1].get("ts"), str)
              and "T" in str(ac_save[-1].get("ts")), str(ac_save[-1])[:240])
        det = str(ac_save[-1].get("detail", "")) if ac_save else ""
        check("audit(2026-12-26): config.save detail is non-sensitive summary (counts + key names; no values / token)",
              det.startswith("saved=2,changed=") and "limits.maxThreads" in det and "waf.paranoiaLevel" in det
              and "222" not in det and token not in json.dumps(ac_save[-1]), det)
        check("audit(2026-12-26): logs/audit.jsonl mode 600", oct(audit_path.stat().st_mode & 0o777) == "0o600",
              oct(audit_path.stat().st_mode & 0o777))

        # ---------- 4) 安全守卫（2026-12-25 方案 A）：写配置需 admin token；非 JSON → 415；viewer 无权写 ----------
        state_path = home / "conf" / "waf" / "state.json"
        sha_before = hashlib.sha256(cfg_path.read_bytes()).hexdigest()
        st, rj = jhttp("POST", "/admin-console/api/config", {"changes": {"waf.enabled": True, "waf.mode": "block"}})
        check("config save without token → 401 token_required", st == 401 and rj.get("error") == "token_required", str(rj)[:140])
        check("unauth save leaves server.json byte-identical", hashlib.sha256(cfg_path.read_bytes()).hexdigest() == sha_before)
        st, txt, _ = http("POST", "/admin-console/api/config", raw_body='{"changes":{"waf.enabled":true}}')
        check("config save with non-JSON Content-Type → 415 (CSRF guard)", st == 415 and "unsupported_media_type" in txt, f"HTTP {st}: {txt[:80]}")
        st, rj = jhttp("POST", "/admin-console/api/config", {"changes": {"waf.enabled": True}}, token_=viewer_token)
        check("config save with viewer token → 403 admin_required", st == 403 and rj.get("error") == "admin_required", str(rj)[:140])
        check("viewer/unauth attempts leave server.json byte-identical", hashlib.sha256(cfg_path.read_bytes()).hexdigest() == sha_before)
        # 模拟手工编辑 server.json（不重启）：证明 server.json 不热加载（下一节 runtime 仍 enabled=false）
        disk = json.loads(cfg_path.read_text(encoding="utf-8"))
        disk["waf"]["enabled"] = True
        disk["waf"]["mode"] = "block"
        cfg_path.write_text(json.dumps(disk, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        check("server.json manually edited: waf.enabled=true / mode=block", disk["waf"]["enabled"] is True and disk["waf"]["mode"] == "block")

        # ---------- 5) management proxy auth ----------
        st, rj = jhttp("POST", "/admin-console/api/mgmt", {"method": "GET", "path": "/api/v1/status", "body": None})
        check("mgmt proxy without token → 401 token_required", st == 401 and rj.get("error") == "token_required", str(rj)[:140])
        st, rj = mq("GET", "/api/v1/status", token_=token)
        check("mgmt proxy with token → GET /api/v1/status ok", st == 200 and rj.get("ok") is True and "OpenWeb Container" in str(rj.get("data", {}).get("server", "")), str(rj)[:140])
        check("status exposes roles of current token (admin)", "admin" in (rj.get("data", {}).get("roles") or []), str(rj.get("data", {}).get("roles")))
        st, rj = mq("GET", "/api/v1/threads", token_=token)
        td = rj.get("data", {}) if isinstance(rj, dict) else {}
        check("runtime: GET /api/v1/threads → total>0, workerPool owc-http-worker, threads[]",
              rj.get("ok") is True and td.get("total", 0) > 0 and (td.get("workerPool") or {}).get("name") == "owc-http-worker" and len(td.get("threads") or []) > 0,
              f"total={td.get('total')} pool={(td.get('workerPool') or {}).get('name')}")
        st, rj = mq("GET", "/api/v1/connections", token_=token)
        cd = rj.get("data", {}) if isinstance(rj, dict) else {}
        check("runtime: GET /api/v1/connections → active/maxConnections/connections[]",
              rj.get("ok") is True and "active" in cd and "maxConnections" in cd and isinstance(cd.get("connections"), list), str(cd)[:120])
        st, rj = mq("GET", "/api/v1/config", token_=token)
        cfd = rj.get("data", {}) if isinstance(rj, dict) else {}
        check("runtime: GET /api/v1/config → readOnly + configFile endswith conf/server.json + raw masked",
              rj.get("ok") is True and cfd.get("readOnly") is True and str(cfd.get("configFile", "")).endswith("conf/server.json")
              and "smokeProbeToken" not in json.dumps(cfd.get("config") or {}), str(cfd.get("configFile")))
        st, rj = mq("GET", "/api/v1/waf/status", token_=token)
        wd = rj.get("data", {}) if isinstance(rj, dict) else {}
        check("runtime WAF NOT hot-loaded from server.json: enabled=false, configured.enabled=false",
              rj.get("ok") is True and wd.get("enabled") is False and wd.get("configured", {}).get("enabled") is False,
              f"enabled={wd.get('enabled')} configured={wd.get('configured', {}).get('enabled')}")
        check("runtime WAF anomalies: mode detect (startup), threshold 5",
              wd.get("mode") == "detect" and wd.get("anomalyThreshold") == 5)

        # ---------- 6) hot operations via mgmt proxy ----------
        st, rj = mq("POST", "/api/v1/waf/enable", token_=token)
        check("hot: POST waf/enable → enabled true", rj.get("ok") is True and rj.get("data", {}).get("enabled") is True, str(rj.get("data"))[:100])
        check("state.json written after waf enable", state_path.is_file())
        st, rj = mq("POST", "/api/v1/waf/mode", {"mode": "block"}, token_=token)
        check("hot: POST waf/mode block → mode block", rj.get("ok") is True and rj.get("data", {}).get("mode") == "block", str(rj.get("data"))[:100])
        st, rj = mq("POST", "/api/v1/waf/reload", token_=token)
        check("hot: POST waf/reload → included=547", rj.get("ok") is True and rj.get("data", {}).get("included") == 547, str(rj.get("data"))[:110])
        st, rj = mq("GET", "/api/v1/waf/status", token_=token)
        wd = rj.get("data", {})
        check("waf/status: enabled=true mode=block active=true", wd.get("enabled") is True and wd.get("mode") == "block" and wd.get("active") is True,
              f"enabled={wd.get('enabled')} mode={wd.get('mode')} active={wd.get('active')}")

        # save hot key WITH token → auto hot-apply
        st, rj = jhttp("POST", "/admin-console/api/config", {"changes": {"waf.mode": "detect"}}, token_=token)
        check("save waf.mode detect WITH token → hotApplied contains waf.mode", st == 200 and rj.get("hotApplied") == ["waf.mode"] and rj.get("hotPending") == [], str(rj)[:180])
        st, rj = mq("GET", "/api/v1/waf/status", token_=token)
        check("saved hot key immediately effective: status.mode == detect", rj.get("data", {}).get("mode") == "detect", str(rj.get("data", {}).get("mode")))
        # 切回 block 供后续 WAF 事件
        st, rj = mq("POST", "/api/v1/waf/mode", {"mode": "block"}, token_=token)
        check("hot: switch back to block", rj.get("ok") is True and rj.get("data", {}).get("mode") == "block")

        # ---------- 6b) WAF 排除项：GET/POST /api/waf/exclusions（校验 + 原子写 + 自动 reload） ----------
        excl_path = home / "conf" / "waf" / "exclusions.json"
        check("exclusions: file absent before first save", not excl_path.exists())
        st, ej = jhttp("GET", "/admin-console/api/waf/exclusions")
        check("GET api/waf/exclusions → 200, path endswith conf/waf/exclusions.json, empty rules/allow",
              st == 200 and ej.get("ok") is True and str(ej.get("path", "")).endswith("conf/waf/exclusions.json")
              and ej.get("rules") == [] and ej.get("allow") == [] and ej.get("exists") is False, str(ej)[:160])
        st, rj = jhttp("POST", "/admin-console/api/waf/exclusions", {"version": 1, "rules": [], "allow": []})
        check("exclusions save without token → 401 token_required", st == 401 and rj.get("error") == "token_required", str(rj)[:140])
        st, txt, _ = http("POST", "/admin-console/api/waf/exclusions", raw_body='{"rules":[]}')
        check("exclusions save with non-JSON Content-Type → 415", st == 415 and "unsupported_media_type" in txt, f"HTTP {st}")
        st, rj = jhttp("POST", "/admin-console/api/waf/exclusions", {"version": 1, "rules": [], "allow": []}, token_=viewer_token)
        check("exclusions save with viewer token → 403 admin_required", st == 403 and rj.get("error") == "admin_required", str(rj)[:140])
        check("rejected exclusions saves leave exclusions.json absent", not excl_path.exists())
        bad_excl = [
            ("invalid regex", {"rules": [{"ruleIds": [942100], "path": "("}]}, "正则"),
            ("empty criteria", {"rules": [{"reason": "catch-all"}]}, "至少需要"),
            ("invalid allow ip", {"allow": [{"ip": "999.1.2.3"}]}, "IP/CIDR"),
            ("invalid expires", {"rules": [{"ruleIds": [942100], "expires": "2027-13-40"}]}, "expires"),
        ]
        for label, payload, needle in bad_excl:
            st, rj = jhttp("POST", "/admin-console/api/waf/exclusions", payload, token_=token)
            check(f"exclusions validation: {label} → 400 + no write",
                  st == 400 and rj.get("error") == "validation_failed" and any(needle in e for e in rj.get("errors", []))
                  and not excl_path.exists(), str(rj.get("errors"))[:140])
        good_excl = {
            "version": 1,
            "rules": [{"ruleIds": [123456], "path": "^/smoke-nonexistent/", "method": "GET",
                       "reason": "admin-console smoke exclusion", "expires": "2099-12-31"}],
            # 关键集成点：WAF block 模式会用 CRS 规则误拦管理台自身含任意 JSON 的写请求
            # （原始 JSON 942550/921130、回滚 ../ 探测 930110、TLS 字段 942340/942370）。
            # 管理台已有 loopback + admin token 守卫；这里用 exclusions allow 放行 /admin-console/api/。
            "allow": [{"path": "^/admin-console/api/", "reason": "admin-console API（loopback + admin token 守卫）；WAF block 模式会误拦管理台写请求"},
                      {"path": "^/smoke-health$", "reason": "admin-console smoke allow", "expires": "2099-12-31"}],
        }
        st, rj = jhttp("POST", "/admin-console/api/waf/exclusions", good_excl, token_=token)
        check("exclusions save valid rules+allow → 200, saved rules=1 allow=2, reloaded",
              st == 200 and rj.get("ok") is True and rj.get("saved") is True and rj.get("rules") == 1 and rj.get("allow") == 2
              and rj.get("reloaded") is True and rj.get("reloadPending") is False, str(rj)[:220])
        excl_disk = json.loads(excl_path.read_text(encoding="utf-8")) if excl_path.is_file() else {}
        check("exclusions.json written: version=1, rules[0].ruleIds=[123456], allow has /admin-console/api/ + /smoke-health$",
              excl_disk.get("version") == 1 and len(excl_disk.get("rules", [])) == 1 and len(excl_disk.get("allow", [])) == 2
              and excl_disk["rules"][0].get("ruleIds") == [123456]
              and excl_disk["allow"][0].get("path") == "^/admin-console/api/"
              and excl_disk["allow"][1].get("path") == "^/smoke-health$",
              str(excl_disk)[:160])
        st, rj = mq("GET", "/api/v1/waf/status", token_=token)
        exd = (rj.get("data", {}) or {}).get("exclusions", {})
        check("exclusions reloaded into runtime: waf/status exclusions rules=1 allow=2, no warnings",
              exd.get("rules") == 1 and exd.get("allow") == 2 and not exd.get("warnings"), str(exd)[:160])
        st, ej2 = jhttp("GET", "/admin-console/api/waf/exclusions")
        check("GET exclusions reflects saved rules/allow + exists true",
              ej2.get("exists") is True and len(ej2.get("rules", [])) == 1 and len(ej2.get("allow", [])) == 2, str(ej2.get("counts")))
        excl_sha = hashlib.sha256(excl_path.read_bytes()).hexdigest()
        st, rj = jhttp("POST", "/admin-console/api/waf/exclusions", {"rules": [{"ruleIds": [1], "path": "["}]}, token_=token)
        check("invalid exclusions save after valid file → 400 and exclusions.json byte-identical",
              st == 400 and hashlib.sha256(excl_path.read_bytes()).hexdigest() == excl_sha)

        # ---------- 6c) 原始 JSON 编辑：GET/POST /api/config/raw（未脱敏原文仅 admin；语法/结构错误不写盘） ----------
        raw_before = cfg_path.read_text(encoding="utf-8")
        raw_disk = json.loads(raw_before)
        raw_disk["smokeRawSecret"] = {"apiToken": "RAW-REAL-SECRET-789"}
        cfg_path.write_text(json.dumps(raw_disk, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        st, rj = jhttp("GET", "/admin-console/api/config/raw")
        check("GET config/raw without token → 401 token_required", st == 401 and rj.get("error") == "token_required", str(rj)[:140])
        st, rj = jhttp("GET", "/admin-console/api/config/raw", token_=viewer_token)
        check("GET config/raw with viewer token → 403 admin_required", st == 403 and rj.get("error") == "admin_required", str(rj)[:140])
        st, rj = jhttp("GET", "/admin-console/api/config/raw", token_=token)
        check("GET config/raw with admin token → 200, unredacted true raw (secret probe visible, redacted=false)",
              st == 200 and rj.get("ok") is True and rj.get("redacted") is False
              and str(rj.get("raw", "")).count("RAW-REAL-SECRET-789") == 1, f"bytes={len(str(rj.get('raw', '')))}")
        st, _, raw_hd = http("GET", "/admin-console/api/config/raw", token_=token)
        check("GET config/raw sets Cache-Control: no-store (unredacted body not cacheable)",
              st == 200 and "no-store" in {k.lower(): v for k, v in raw_hd.items()}.get("cache-control", "").lower(),
              str({k.lower(): v for k, v in raw_hd.items()}.get("cache-control")))
        st, cj_r2 = jhttp("GET", "/admin-console/api/config")
        check("GET config (field view) still masks secret probe; unredacted raw is admin-only",
              st == 200 and "RAW-REAL-SECRET-789" not in json.dumps(cj_r2), "field view masked")
        cfg_path.write_text(raw_before, encoding="utf-8")
        raw_sha = hashlib.sha256(cfg_path.read_bytes()).hexdigest()
        st, rj = jhttp("POST", "/admin-console/api/config/raw", {"raw": '{"limits": {"maxThreads": 222,}'}, token_=token)
        check("POST config/raw invalid JSON → 400 invalid_json + no write",
              st == 400 and rj.get("ok") is False and rj.get("error") == "invalid_json"
              and hashlib.sha256(cfg_path.read_bytes()).hexdigest() == raw_sha, str(rj)[:160])
        st, rj = jhttp("POST", "/admin-console/api/config/raw", {"raw": "[1,2,3]"}, token_=token)
        check("POST config/raw non-object root → 400 invalid_json + no write",
              st == 400 and rj.get("error") == "invalid_json" and hashlib.sha256(cfg_path.read_bytes()).hexdigest() == raw_sha, str(rj)[:140])
        st, rj = jhttp("POST", "/admin-console/api/config/raw", {"raw": '{"connectors": []}'}, token_=token)
        check("POST config/raw bad structure (connectors:[]) → 400 invalid_config_structure + no write",
              st == 400 and rj.get("error") == "invalid_config_structure" and hashlib.sha256(cfg_path.read_bytes()).hexdigest() == raw_sha, str(rj)[:140])
        st, txt, _ = http("POST", "/admin-console/api/config/raw", raw_body='{"raw":"{}"}')
        check("POST config/raw with non-JSON Content-Type → 415", st == 415 and "unsupported_media_type" in txt, f"HTTP {st}")
        st, rj = jhttp("POST", "/admin-console/api/config/raw", {"raw": raw_before}, token_=viewer_token)
        check("POST config/raw with viewer token → 403 admin_required", st == 403 and rj.get("error") == "admin_required", str(rj)[:140])
        check("rejected raw saves leave server.json byte-identical", hashlib.sha256(cfg_path.read_bytes()).hexdigest() == raw_sha)
        raw_obj = json.loads(raw_before)
        raw_obj["limits"]["keepAliveTimeoutMs"] = 34567
        st, rj = jhttp("POST", "/admin-console/api/config/raw", {"raw": json.dumps(raw_obj, ensure_ascii=False, indent=2)}, token_=token)
        check("POST config/raw valid (limits.keepAliveTimeoutMs=34567) → 200 rawSaved, changed/restartRequired",
              st == 200 and rj.get("ok") is True and rj.get("rawSaved") is True and rj.get("saved") == 1
              and rj.get("changed") == ["limits.keepAliveTimeoutMs"] and rj.get("restartRequired") is True
              and rj.get("restartKeys") == ["limits.keepAliveTimeoutMs"], str(rj)[:220])
        raw_saved_disk = json.loads(cfg_path.read_text(encoding="utf-8"))
        check("raw save wrote server.json: keepAliveTimeoutMs=34567 (other keys preserved)",
              raw_saved_disk.get("limits", {}).get("keepAliveTimeoutMs") == 34567
              and raw_saved_disk.get("limits", {}).get("maxThreads") == 222
              and raw_saved_disk.get("waf", {}).get("paranoiaLevel") == 2)
        check("raw save wrote server.json.bak = pre-raw content (keepAliveTimeoutMs=30000)",
              bak.is_file() and json.loads(bak.read_text(encoding="utf-8")).get("limits", {}).get("keepAliveTimeoutMs") == 30000)
        st, rj = jhttp("POST", "/admin-console/api/config/raw", {"raw": json.dumps(raw_obj, ensure_ascii=False, indent=2)}, token_=token)
        check("POST config/raw identical content → 200 rawSaved=false, saved=0",
              st == 200 and rj.get("rawSaved") is False and rj.get("saved") == 0, str(rj)[:140])

        # ---------- 6d) 备份列表与配置回滚：GET /api/config/backups、POST /api/config/rollback ----------
        st, bj = jhttp("GET", "/admin-console/api/config/backups")
        bnames = [b.get("name") for b in bj.get("backups", [])]
        check("GET config/backups → 200, lists server.json.bak + timestamped snapshots",
              st == 200 and bj.get("ok") is True and "server.json.bak" in bnames
              and any(str(n).startswith("server.json.bak-") for n in bnames), str(bnames)[:220])
        check("backups: kind=previous for server.json.bak, kind=timestamped for snapshots",
              any(b.get("name") == "server.json.bak" and b.get("kind") == "previous" for b in bj.get("backups", []))
              and any(str(b.get("name", "")).startswith("server.json.bak-") and b.get("kind") == "timestamped"
                      for b in bj.get("backups", [])))
        sha_pre_rollback = hashlib.sha256(cfg_path.read_bytes()).hexdigest()
        st, rj = jhttp("POST", "/admin-console/api/config/rollback", {"from": "server.json.bak"})
        check("rollback without token → 401 token_required", st == 401 and rj.get("error") == "token_required", str(rj)[:140])
        st, rj = jhttp("POST", "/admin-console/api/config/rollback", {"from": "server.json.bak"}, token_=viewer_token)
        check("rollback with viewer token → 403 admin_required", st == 403 and rj.get("error") == "admin_required", str(rj)[:140])
        st, txt, _ = http("POST", "/admin-console/api/config/rollback", raw_body='{"from":"server.json.bak"}')
        check("rollback with non-JSON Content-Type → 415", st == 415 and "unsupported_media_type" in txt, f"HTTP {st}")
        bad_rb = []
        for badname, want, needle in (("../server.json", 400, "invalid_backup"), ("server.json", 400, "invalid_backup"),
                                      ("server.json.bak-19990101-000000", 404, "backup_not_found")):
            st, rj = jhttp("POST", "/admin-console/api/config/rollback", {"from": badname}, token_=token)
            bad_rb.append(st == want and rj.get("error") == needle)
        check("rollback rejects path traversal / non-backup name / missing backup (400/400/404), file unchanged",
              all(bad_rb) and hashlib.sha256(cfg_path.read_bytes()).hexdigest() == sha_pre_rollback, str(bad_rb))
        st, rj = jhttp("POST", "/admin-console/api/config/rollback", {"from": "server.json.bak"}, token_=token)
        check("rollback from server.json.bak → 200 restoredFrom, restartRequired true, previousStateBackup",
              st == 200 and rj.get("ok") is True and rj.get("restoredFrom") == "server.json.bak"
              and rj.get("restartRequired") is True and isinstance(rj.get("previousStateBackup"), str)
              and rj["previousStateBackup"].startswith("server.json.bak-"), str(rj)[:220])
        restored_disk = json.loads(cfg_path.read_text(encoding="utf-8"))
        check("rollback restored pre-raw server.json (keepAliveTimeoutMs=30000, maxThreads=222, paranoiaLevel=2)",
              restored_disk.get("limits", {}).get("keepAliveTimeoutMs") == 30000
              and restored_disk.get("limits", {}).get("maxThreads") == 222
              and restored_disk.get("waf", {}).get("paranoiaLevel") == 2, str(restored_disk.get("limits"))[:120])
        check("rollback preserved pre-rollback state in server.json.bak (keepAliveTimeoutMs=34567; undo-able)",
              bak.is_file() and json.loads(bak.read_text(encoding="utf-8")).get("limits", {}).get("keepAliveTimeoutMs") == 34567)
        st, rj = jhttp("GET", "/admin-console/api/config/raw", token_=token)
        check("after rollback: raw view shows restored keepAliveTimeoutMs=30000",
              st == 200 and json.loads(rj.get("raw", "{}")).get("limits", {}).get("keepAliveTimeoutMs") == 30000)

        # ---------- 7) apps via mgmt proxy ----------
        st, rj = mq("GET", "/api/v1/applications", token_=token)
        cps = [a.get("contextPath") for a in (rj.get("data", {}) or {}).get("applications", [])]
        check("apps: /, /admin-console, /waf-demo present", all(x in cps for x in ("/", "/admin-console", "/waf-demo")), str(cps))
        st, rj = mq("POST", "/api/v1/applications/reload", {"contextPath": "/admin-console"}, token_=token)
        check("apps: reload /admin-console → RUNNING", rj.get("ok") is True and rj.get("data", {}).get("state") == "RUNNING", str(rj.get("data"))[:120])
        time.sleep(1.0)
        st, page2, _ = http("GET", "/admin-console/")
        check("admin-console still serves after reload", st == 200 and "OWC 管理台" in page2)
        # auto-deploy：把 hello.war 拷进 apps/ → 轮询（deployCheckIntervalSec=2）自动部署 → /hello/ 200
        shutil.copy(home / "examples" / "hello.war", home / "apps" / "hello.war")
        hello = None
        st = None
        end = time.time() + 30
        while time.time() < end:
            st, body, _ = http("GET", "/hello/", timeout=4)
            if st == 200 and "Hello from OpenWeb Container" in body:
                hello = (st, body)
                break
            time.sleep(0.7)
        check("auto-deploy: hello.war copied into apps/ → /hello/ 200", hello is not None, f"HTTP {st}")
        st, rj = mq("GET", "/api/v1/applications", token_=token)
        cps2 = [a.get("contextPath") for a in (rj.get("data", {}) or {}).get("applications", [])]
        check("apps: /hello appears after auto-deploy", "/hello" in cps2, str(cps2))
        # 2026-12-30 目录部署：移除 appBase 外部署守卫——appBase 外为手工部署（运行期有效、源变更/删除监控、
        # 重启不恢复）；autoDeploy=true 的扫描不得把它当「源已移除」卸载（与 DirectoryDeploymentIntegrationTest 一致）。
        st, rj = mq("POST", "/api/v1/applications", {"path": str((home / "tmp-deploy" / "servlet-demo.war").resolve())}, token_=token)
        time.sleep(2.5)
        st_sd, _, _ = http("GET", "/servlet-demo/hello", timeout=6)
        check("deploy external path with autoDeploy=true → RUNNING and survives scan (2026-12-30 guard removed)",
              rj.get("ok") is True and (rj.get("data", {}) or {}).get("state") == "RUNNING" and st_sd == 200,
              str(rj)[:130] + f" /servlet-demo/hello={st_sd}")

        # ---------- 8) WAF event → waf.log → admin logs ----------
        st, _, _ = http("GET", "/waf-demo/sqli?id=1%27%20OR%20%271%27%3D%271")
        check("WAF block active: /waf-demo/sqli → 403", st == 403, f"HTTP {st}")
        time.sleep(0.8)
        st, lj = jhttp("GET", "/admin-console/api/logs?type=waf&limit=20")
        joined = "\n".join(lj.get("lines", []))
        check("admin logs?type=waf shows event 980002", st == 200 and lj.get("ok") is True and "980002" in joined and "sqli" in joined.lower(), f"total={lj.get('total')}")
        st, lj = jhttp("GET", "/admin-console/api/logs?type=audit&limit=20")
        ajoined = "\n".join(lj.get("lines", []))
        check("admin logs?type=audit shows management audit entries", st == 200 and lj.get("ok") is True and ("/api/v1/waf" in ajoined or "/api/v1/applications" in ajoined), f"total={lj.get('total')}")
        st, lj = jhttp("GET", "/admin-console/api/logs?type=owc&limit=10")
        check("admin logs?type=owc returns owc.log lines", st == 200 and lj.get("ok") is True and len(lj.get("lines", [])) > 0)
        st, ov2 = jhttp("GET", "/admin-console/api/overview")
        check("overview: waf.log lines >= 1 and waf.state exists", (ov2.get("logs", {}).get("waf", {}).get("lines") or 0) >= 1 and ov2.get("waf", {}).get("stateExists") is True)
        check("overview: apps includes admin-console.war & waf-demo.war", "admin-console.war" in (ov2.get("apps") or []))

        # host.* 接入验证：config 的 deployCheckIntervalSec=2 → 部署器日志 scanIntervalMs=2000
        st, lj = jhttp("GET", "/admin-console/api/logs?type=owc&limit=300")
        check("host.deployCheckIntervalSec=2 wired → HostDeployer started scanIntervalMs=2000",
              "scanIntervalMs=2000" in "\n".join(lj.get("lines", [])), "HostDeployer started log")

        # ---------- 9) restart-required proof: anomalyThreshold 5 → 7 only after restart ----------
        st, rj = jhttp("POST", "/admin-console/api/config", {"changes": {"waf.anomalyThreshold": 7, "host.autoDeploy": False}}, token_=token)
        check("save restart keys waf.anomalyThreshold=7 + host.autoDeploy=false → restartRequired, not hot",
              st == 200 and sorted(rj.get("restartRequired", [])) == ["host.autoDeploy", "waf.anomalyThreshold"] and rj.get("hotKeys") == [], str(rj)[:150])
        st, rj = mq("GET", "/api/v1/waf/status", token_=token)
        check("before restart: runtime anomalyThreshold still 5 (server.json=7)", rj.get("data", {}).get("anomalyThreshold") == 5, str(rj.get("data", {}).get("anomalyThreshold")))
        r = sh(["bin/owc", "restart"], timeout=180)
        check("bin/owc restart ok", r.returncode == 0, (r.stdout or r.stderr or "").strip()[:120])
        ready2 = wait_ready(120)
        check("admin-console back after restart", ready2)
        st, rj = mq("GET", "/api/v1/waf/status", token_=token)
        check("after restart: token still valid (mgmt-users loaded at startup)", rj.get("ok") is True, str(rj)[:120])
        check("after restart: runtime anomalyThreshold == 7 (restart-applied)", rj.get("data", {}).get("anomalyThreshold") == 7, str(rj.get("data", {}).get("anomalyThreshold")))
        check("after restart: runtime paranoiaLevel == 2 (restart-applied)", rj.get("data", {}).get("paranoiaLevel") == 2, str(rj.get("data", {}).get("paranoiaLevel")))
        exd2 = (rj.get("data", {}) or {}).get("exclusions", {})
        check("after restart: exclusions.json persisted & loaded (rules=1, allow=2)",
              exd2.get("rules") == 1 and exd2.get("allow") == 2, str(exd2)[:140])
        st, lj = jhttp("GET", "/admin-console/api/logs?type=owc&limit=300")
        check("host.autoDeploy=false wired → HostDeployer started autoDeploy=false",
              "autoDeploy=false" in "\n".join(lj.get("lines", [])), "HostDeployer started log")
        # 重启后 autoDeploy=false：初始扫描仍部署 apps/（hello）；此后管理面可 deploy appBase 外路径
        st, hello2, _ = http("GET", "/hello/", timeout=6)
        check("after restart: initial scan still deploys apps/ (hello) despite autoDeploy=false", st == 200 and "Hello from OpenWeb Container" in hello2, f"HTTP {st}")
        sd = str((home / "tmp-deploy" / "servlet-demo.war").resolve())
        st, rj = mq("POST", "/api/v1/applications", {"path": sd}, token_=token)
        check("after restart (autoDeploy=false): deploy external servlet-demo.war → RUNNING", rj.get("ok") is True and rj.get("data", {}).get("state") == "RUNNING", str(rj)[:150])
        time.sleep(0.8)
        st, sv, _ = http("GET", "/servlet-demo/hello")
        check("deployed /servlet-demo/hello → 200 'Hello from servlet-demo'", st == 200 and "Hello from servlet-demo" in sv, f"HTTP {st}")
        st, rj = mq("POST", "/api/v1/applications/undeploy", {"contextPath": "/servlet-demo"}, token_=token)
        check("apps: undeploy /servlet-demo → UNDEPLOYED", rj.get("ok") is True and rj.get("data", {}).get("state") == "UNDEPLOYED", str(rj.get("data"))[:120])
        time.sleep(0.8)
        st, _, _ = http("GET", "/servlet-demo/hello")
        check("undeployed /servlet-demo/hello → 404", st == 404, f"HTTP {st}")
        st, page3, _ = http("GET", "/admin-console/")
        check("after restart: admin-console page 200", st == 200 and "配置中心" in page3)
        st, rootp, _ = http("GET", "/")
        check("after restart: default ROOT portal still 200", st == 200 and "OpenWeb Container" in rootp)

        # ---------- 9b) TLS 证书面板：GET/POST /api/config/tls（脱敏 + *** 保持 + 校验） ----------
        keytool = shutil.which("keytool")
        if not keytool:
            # 未 source setup-env 时 PATH 可能没有 JDK：回退到 JAVA_HOME / 工作区 .owc-tools 下的 JDK。
            candidates = []
            if os.environ.get("JAVA_HOME"):
                candidates.append(pathlib.Path(os.environ["JAVA_HOME"]) / "bin" / "keytool")
            for pat in ("jdk-*/Contents/Home/bin/keytool", "jdk-*/bin/keytool"):
                candidates.extend(sorted(pathlib.Path(ROOT).parent.glob(f".owc-tools/{pat}")))
            for cand in candidates:
                if cand.is_file():
                    keytool = str(cand)
                    break
        if not keytool:
            keytool = "keytool"
        ks_path = home / "conf" / "tls" / "smoke.p12"
        ks_path.parent.mkdir(parents=True, exist_ok=True)
        ks_pass = "SmokeStorePass-123"
        kt = subprocess.run([keytool or "keytool", "-genkeypair", "-alias", "smoke", "-keyalg", "RSA", "-keysize", "2048",
                             "-validity", "2", "-dname", "CN=localhost", "-storetype", "PKCS12",
                             "-keystore", str(ks_path), "-storepass", ks_pass, "-keypass", ks_pass, "-noprompt"],
                            capture_output=True, text=True, timeout=90)
        check("keytool generated PKCS12 keystore for TLS panel test", kt.returncode == 0 and ks_path.is_file(),
              (kt.stderr or kt.stdout or "")[:140])
        st, tj = jhttp("GET", "/admin-console/api/config/tls")
        check("GET config/tls → 200, present=false, enabled=false, keyStore empty (TLS off by default)",
              st == 200 and tj.get("ok") is True and tj.get("present") is False and tj.get("enabled") is False
              and tj.get("values", {}).get("keyStore") == "" and tj.get("values", {}).get("keyStoreType") == "PKCS12",
              str(tj)[:180])
        sha_tls = hashlib.sha256(cfg_path.read_bytes()).hexdigest()
        tls_valid = {"keyStore": "conf/tls/smoke.p12", "keyStoreType": "PKCS12", "keyStorePassword": ks_pass,
                     "keyPassword": ks_pass, "hsts": True, "protocols": ["TLSv1.3", "TLSv1.2"], "cipherSuites": []}
        st, rj = jhttp("POST", "/admin-console/api/config/tls", tls_valid)
        check("POST config/tls without token → 401 token_required", st == 401 and rj.get("error") == "token_required", str(rj)[:140])
        st, rj = jhttp("POST", "/admin-console/api/config/tls", tls_valid, token_=viewer_token)
        check("POST config/tls with viewer token → 403 admin_required", st == 403 and rj.get("error") == "admin_required", str(rj)[:140])
        st, txt, _ = http("POST", "/admin-console/api/config/tls", raw_body='{"keyStore":""}')
        check("POST config/tls with non-JSON Content-Type → 415", st == 415 and "unsupported_media_type" in txt, f"HTTP {st}")
        tls_bad_cases = [
            ("missing keystore file", {**tls_valid, "keyStore": "conf/tls/nope.p12"}, "不存在"),
            ("protocol not in whitelist", {**tls_valid, "protocols": ["TLSv1.1"]}, "白名单"),
            ("weak cipher suite", {**tls_valid, "cipherSuites": ["TLS_RSA_WITH_3DES_EDE_CBC_SHA"]}, "弱算法"),
            ("wrong keystore password", {**tls_valid, "keyStorePassword": "WrongPass-12345"}, "无法加载 keyStore"),
            ("default password", {**tls_valid, "keyStorePassword": "changeit"}, "默认口令"),
        ]
        for label, payload, needle in tls_bad_cases:
            st, rj = jhttp("POST", "/admin-console/api/config/tls", payload, token_=token)
            check(f"TLS validation: {label} → 400 + no write",
                  st == 400 and rj.get("error") == "tls_validation_failed" and any(needle in e for e in rj.get("errors", []))
                  and hashlib.sha256(cfg_path.read_bytes()).hexdigest() == sha_tls, str(rj.get("errors"))[:170])
        st, rj = jhttp("POST", "/admin-console/api/config/tls", tls_valid, token_=token)
        check("POST config/tls valid → 200, saved=4 (keyStore+2 passwords+hsts), restartRequired true, no plaintext password in response",
              st == 200 and rj.get("ok") is True and rj.get("saved") == 4 and rj.get("restartRequired") is True
              and "connectors.0.tls.keyStore" in rj.get("changed", []) and ks_pass not in json.dumps(rj), str(rj)[:220])
        tls_disk = json.loads(cfg_path.read_text(encoding="utf-8"))
        tls_node = tls_disk["connectors"][0].get("tls", {})
        check("TLS written to server.json connectors[0].tls (keyStore, real password on disk, protocols/hsts)",
              tls_node.get("keyStore") == "conf/tls/smoke.p12" and tls_node.get("keyStorePassword") == ks_pass
              and tls_node.get("keyPassword") == ks_pass and tls_node.get("hsts") is True
              and tls_node.get("protocols") == ["TLSv1.3", "TLSv1.2"], str(tls_node)[:160])
        st, tj2 = jhttp("GET", "/admin-console/api/config/tls")
        check("GET config/tls masks both passwords as *** (no plaintext leak), enabled true, keyStoreExists true",
              st == 200 and tj2.get("enabled") is True and tj2.get("keyStoreExists") is True
              and tj2.get("values", {}).get("keyStorePassword") == "***" and tj2.get("values", {}).get("keyPassword") == "***"
              and tj2.get("passwordSet", {}).get("keyStorePassword") is True and ks_pass not in json.dumps(tj2),
              str(tj2.get("values"))[:160])
        st, cj_tls = jhttp("GET", "/admin-console/api/config")
        check("GET config (108-field view, masked raw) never leaks TLS plaintext password",
              st == 200 and ks_pass not in json.dumps(cj_tls) and "***" in str(cj_tls.get("raw", "")), "")
        check("TLS panel does not change schema count (still 12 groups / 108 fields)",
              len(cj_tls.get("groups", [])) == 12 and sum(len(g.get("fields", [])) for g in cj_tls.get("groups", [])) == 108)
        st, rj = jhttp("POST", "/admin-console/api/config/tls",
                       {"keyStore": "conf/tls/smoke.p12", "keyStorePassword": "***", "keyPassword": "***", "hsts": False},
                       token_=token)
        check("POST config/tls with passwords '***' → 200, only hsts changed (secrets kept)",
              st == 200 and rj.get("ok") is True and rj.get("saved") == 1 and rj.get("changed") == ["connectors.0.tls.hsts"],
              str(rj)[:200])
        tls_disk2 = json.loads(cfg_path.read_text(encoding="utf-8"))["connectors"][0].get("tls", {})
        check("*** round-trip preserved real keyStorePassword/keyPassword on disk; hsts=false applied",
              tls_disk2.get("keyStorePassword") == ks_pass and tls_disk2.get("keyPassword") == ks_pass
              and tls_disk2.get("hsts") is False, str(tls_disk2)[:160])
        st, rj = jhttp("POST", "/admin-console/api/config/tls", {"keyStore": ""}, token_=token)
        check("POST config/tls keyStore='' → disables TLS and removes tls node (passwords not left on disk)",
              st == 200 and rj.get("ok") is True and rj.get("saved", 0) >= 1
              and "connectors.0.tls.keyStore" in rj.get("changed", [])
              and "tls" not in json.loads(cfg_path.read_text(encoding="utf-8"))["connectors"][0], str(rj)[:180])
        st, tj3 = jhttp("GET", "/admin-console/api/config/tls")
        check("GET config/tls after clearing → enabled false, present false, keyStore empty",
              st == 200 and tj3.get("enabled") is False and tj3.get("present") is False
              and tj3.get("values", {}).get("keyStore") == "", str(tj3)[:140])

        # ======================================================================
        # 2026-12-26 残余增强：应用详情/启停/上传 · 管理面日志尾部 · exclusions 回滚 · 写审计
        # ======================================================================

        # ---------- 9c) 应用详情 / start-stop（经 /api/mgmt）/ multipart WAR 上传 ----------
        st, rj = mq("GET", "/api/v1/applications/hello", token_=token)
        hd = rj.get("data", {}) if isinstance(rj, dict) else {}
        check("apps detail: GET /api/v1/applications/hello → contextPath/state/sourcePath/message/deployTime/updatedAt",
              st == 200 and rj.get("ok") is True and hd.get("contextPath") == "/hello" and hd.get("state") == "RUNNING"
              and all(k in hd for k in ("contextPath", "state", "sourcePath", "message", "deployTime", "updatedAt"))
              and str(hd.get("sourcePath", "")).endswith("hello.war")
              and isinstance(hd.get("deployTime"), int) and isinstance(hd.get("updatedAt"), int), str(hd)[:220])
        st, rj = mq("GET", "/api/v1/applications/hello", token_=viewer_token)
        check("apps detail: viewer token can read detail (VIEWER role)",
              st == 200 and rj.get("ok") is True and rj.get("data", {}).get("contextPath") == "/hello", str(rj)[:140])
        st, rj = mq("GET", "/api/v1/applications/no-such-app", token_=token)
        check("apps detail: unknown context → 404 application_not_found",
              st == 200 and rj.get("ok") is False and rj.get("status") == 404
              and (rj.get("data") or {}).get("error") == "application_not_found", str(rj)[:160])
        st, rj = mq("POST", "/api/v1/applications/hello/stop", None, token_=viewer_token)
        check("apps lifecycle: stop with viewer token → 403 forbidden (operator required)",
              st == 200 and rj.get("ok") is False and rj.get("status") == 403, str(rj)[:160])
        st, rj = mq("POST", "/api/v1/applications/hello/stop", None, token_=token)
        check("apps lifecycle: POST /api/v1/applications/hello/stop → 200 state STOPPED",
              st == 200 and rj.get("ok") is True and rj.get("data", {}).get("state") == "STOPPED", str(rj)[:160])
        time.sleep(0.6)
        st, body, _ = http("GET", "/hello/", timeout=6)
        check("apps lifecycle: stopped /hello/ no longer serves (HTTP != 200; still deployed)", st != 200, f"HTTP {st}")
        st, rj = mq("GET", "/api/v1/applications/hello", token_=token)
        check("apps detail after stop: state STOPPED", rj.get("ok") is True and rj.get("data", {}).get("state") == "STOPPED",
              str(rj.get("data"))[:140])
        st, rj = mq("POST", "/api/v1/applications/hello/start", None, token_=token)
        check("apps lifecycle: POST /api/v1/applications/hello/start → 200 state RUNNING",
              st == 200 and rj.get("ok") is True and rj.get("data", {}).get("state") == "RUNNING", str(rj)[:160])
        time.sleep(0.6)
        st, body, _ = http("GET", "/hello/", timeout=6)
        check("apps lifecycle: started /hello/ → 200 Hello again", st == 200 and "Hello from OpenWeb Container" in body, f"HTTP {st}")
        st, rj = mq("POST", "/api/v1/applications/no-such-app/start", None, token_=token)
        check("apps lifecycle: start unknown context → 404 application_not_found",
              st == 200 and rj.get("ok") is False and rj.get("status") == 404, str(rj)[:160])

        # ---- multipart WAR 上传：POST /admin-console/api/applications/upload（原样转发管理面）----
        war_bytes = (DIST / "demo-wars" / "servlet-demo.war").read_bytes()
        war_name = "servlet-demo.war"
        up_body, up_ct = multipart(war_name, war_bytes)
        up_headers = {"Content-Type": up_ct, "X-OWC-Token": token}
        st, rj = jhttp_raw("POST", "/admin-console/api/applications/upload", up_body, {"Content-Type": up_ct})
        check("upload: without token → 401 token_required", st == 401 and rj.get("error") == "token_required", str(rj)[:140])
        st, rj = jhttp("POST", "/admin-console/api/applications/upload", {"file": war_name}, token_=token)
        check("upload: non-multipart Content-Type → 415 unsupported_media_type",
              st == 415 and rj.get("error") == "unsupported_media_type", str(rj)[:140])
        st, rj = jhttp_raw("POST", "/admin-console/api/applications/upload", up_body,
                           {"Content-Type": up_ct, "X-OWC-Token": viewer_token})
        check("upload: viewer token → 403 admin_required", st == 403 and rj.get("error") == "admin_required", str(rj)[:140])
        st, rj = jhttp_raw("POST", "/admin-console/api/applications/upload", b"", {"Content-Type": up_ct, "X-OWC-Token": token})
        check("upload: empty multipart body → 400 bad_request", st == 400 and rj.get("error") == "bad_request", str(rj)[:140])
        nofile_body, nofile_ct = multipart(None, b"hello", field="note")
        st, rj = jhttp_raw("POST", "/admin-console/api/applications/upload", nofile_body,
                           {"Content-Type": nofile_ct, "X-OWC-Token": token})
        check("upload: multipart without file/war part → management 400 bad_request (forwarded, wrapped ok=false)",
              st == 200 and rj.get("ok") is False and rj.get("status") == 400
              and (rj.get("data") or {}).get("error") == "bad_request", str(rj)[:200])
        bad_name_body, bad_name_ct = multipart("evil.txt", b"not-a-war")
        st, rj = jhttp_raw("POST", "/admin-console/api/applications/upload", bad_name_body,
                           {"Content-Type": bad_name_ct, "X-OWC-Token": token})
        check("upload: non-.war filename → management 400 (filename validated by management; no file stored)",
              st == 200 and rj.get("ok") is False and rj.get("status") == 400
              and not (home / "apps" / "evil.txt").exists(), str(rj)[:200])
        check("upload: no apps/servlet-demo.war before valid upload", not (home / "apps" / war_name).exists())

        st, rj = jhttp_raw("POST", "/admin-console/api/applications/upload", up_body, up_headers)
        upd = rj.get("data", {}) if isinstance(rj, dict) else {}
        check("upload: valid servlet-demo.war → 200 wrapper ok=true status=201, contextPath=/servlet-demo, RUNNING",
              st == 200 and rj.get("ok") is True and rj.get("status") == 201
              and upd.get("contextPath") == "/servlet-demo" and upd.get("state") == "RUNNING"
              and upd.get("uploaded") == war_name and upd.get("size") == len(war_bytes), str(rj)[:240])
        check("upload: WAR stored at apps/servlet-demo.war with identical bytes/size",
              (home / "apps" / war_name).is_file() and (home / "apps" / war_name).stat().st_size == len(war_bytes))
        time.sleep(0.5)
        st, sv, _ = http("GET", "/servlet-demo/hello", timeout=6)
        check("upload: deployed /servlet-demo/hello → 200 'Hello from servlet-demo'",
              st == 200 and "Hello from servlet-demo" in sv, f"HTTP {st}")
        st, rj = mq("GET", "/api/v1/applications/servlet-demo", token_=token)
        sd = rj.get("data", {}) if isinstance(rj, dict) else {}
        check("upload: detail for /servlet-demo reflects uploaded WAR (RUNNING, sourcePath apps/servlet-demo.war)",
              rj.get("ok") is True and sd.get("contextPath") == "/servlet-demo" and sd.get("state") == "RUNNING"
              and str(sd.get("sourcePath", "")).replace("\\", "/").endswith("apps/servlet-demo.war"), str(sd)[:200])

        # ---------- 9d) 管理面日志尾部：GET /api/v1/logs?name=…&tail=…（经 /api/mgmt；operator+；已脱敏） ----------
        st, rj = mq("GET", "/api/v1/logs?name=owc&tail=50", token_=token)
        ld = rj.get("data", {}) if isinstance(rj, dict) else {}
        check("mgmt logs: GET /api/v1/logs?name=owc&tail=50 → ok, exists, lines>0, masked, tail=50",
              st == 200 and rj.get("ok") is True and ld.get("name") == "owc" and ld.get("exists") is True
              and ld.get("masked") is True and ld.get("count", 0) > 0 and len(ld.get("lines") or []) > 0
              and ld.get("tail") == 50, str(ld)[:160])
        st, rj = mq("GET", "/api/v1/logs?name=audit&tail=500", token_=token)
        ld = rj.get("data", {}) if isinstance(rj, dict) else {}
        aud_lines = ld.get("lines") or []
        try:
            aud_objs = [json.loads(x) for x in aud_lines]
            ok_jsonl = bool(aud_objs) and all(isinstance(x, dict) for x in aud_objs)
        except Exception:
            aud_objs, ok_jsonl = [], False
        check("mgmt logs: name=audit → JSONL lines (count>0), masked, includes admin-console audit entries",
              st == 200 and rj.get("ok") is True and ld.get("name") == "audit" and ld.get("masked") is True
              and ld.get("count", 0) > 0 and ok_jsonl and any(e.get("actor") == "admin-console" for e in aud_objs),
              f"count={ld.get('count')}")
        st, rj = mq("GET", "/api/v1/logs?name=waf&tail=50", token_=token)
        ld = rj.get("data", {}) if isinstance(rj, dict) else {}
        check("mgmt logs: name=waf → lines>0 (includes WAF event 980002)",
              st == 200 and rj.get("ok") is True and ld.get("count", 0) > 0
              and "980002" in "\n".join(ld.get("lines") or []), f"count={ld.get('count')}")
        st, rj = mq("GET", "/api/v1/logs?name=access&tail=50", token_=token)
        ld = rj.get("data", {}) if isinstance(rj, dict) else {}
        check("mgmt logs: name=access → 200 ok (allowed set owc|access|audit|waf; exists may be false)",
              st == 200 and rj.get("ok") is True and ld.get("name") == "access"
              and isinstance(ld.get("lines"), list), str(ld)[:140])
        st, rj = mq("GET", "/api/v1/logs?name=owc&tail=20", token_=viewer_token)
        check("mgmt logs: viewer token → 403 forbidden (operator required)",
              st == 200 and rj.get("ok") is False and rj.get("status") == 403, str(rj)[:160])
        st, rj = mq("GET", "/api/v1/logs?name=bogus&tail=10", token_=token)
        check("mgmt logs: unknown name → 400 bad_request",
              st == 200 and rj.get("ok") is False and rj.get("status") == 400, str(rj)[:160])
        st, rj = mq("GET", "/api/v1/logs?name=owc&tail=99999", token_=token)
        check("mgmt logs: tail clamped to 2000", (rj.get("data") or {}).get("tail") == 2000,
              str((rj.get("data") or {}).get("tail")))
        with (home / "logs" / "owc.log").open("a", encoding="utf-8") as fh:
            fh.write("smoke-mask-probe password=LogSecret-12345 token=LogToken-67890 Bearer abcdefghijklmnopqrstuvwxyz\n")
        st, rj = mq("GET", "/api/v1/logs?name=owc&tail=20", token_=token)
        joined = "\n".join((rj.get("data") or {}).get("lines") or [])
        check("mgmt logs: returned lines masked (password/token/Bearer → ***; plaintext not returned)",
              "smoke-mask-probe" in joined and "LogSecret-12345" not in joined and "LogToken-67890" not in joined
              and "abcdefghijklmnopqrstuvwxyz" not in joined and "***" in joined, joined[-160:])

        # ---------- 9e) 2026-12-26：WAF exclusions 快照 + 回滚（单独 / 与 server.json 联动） ----------
        excl_bak = excl_path.with_name("exclusions.json.bak")

        def excl_snap_names():
            return sorted(p.name for p in excl_path.parent.glob("exclusions.json.bak-*"))

        def ex_rollback(payload, token_=None):
            if token_ is None:
                token_ = token
            return jhttp("POST", "/admin-console/api/waf/exclusions/rollback", payload, token_=token_)

        # 进入本节时 exclusions = A（rules=1 allow=2，来自 6b 的 good_excl；尚无快照）
        base_rules = [{"ruleIds": [123456], "path": "^/smoke-nonexistent/", "method": "GET",
                       "reason": "admin-console smoke exclusion", "expires": "2099-12-31"}]
        api_allow = {"path": "^/admin-console/api/", "reason": "admin-console API（loopback + admin token 守卫）"}
        b_excl = {"version": 1,
                  "rules": base_rules + [{"ruleIds": [654321], "path": "^/smoke-b/", "reason": "snapshot B rule"}],
                  "allow": [api_allow]}
        c_excl = {"version": 1, "rules": [], "allow": [api_allow]}
        d_excl = {"version": 1, "rules": [{"ruleIds": [777001], "path": "^/smoke-excl-rollback/", "reason": "D state"}],
                  "allow": [api_allow]}

        st, rj = jhttp("POST", "/admin-console/api/waf/exclusions", b_excl, token_=token)
        a1 = rj.get("backupSnapshot") if isinstance(rj, dict) else None
        check("exclusions snapshots: save B → 200 rules=2 allow=1; .bak + timestamp snapshot created (backupSnapshot)",
              st == 200 and rj.get("ok") is True and rj.get("rules") == 2 and rj.get("allow") == 1
              and rj.get("reloaded") is True and rj.get("backup") == "exclusions.json.bak"
              and isinstance(a1, str) and a1.startswith("exclusions.json.bak-"), str(rj)[:240])
        check("exclusions snapshots: exclusions.json.bak = A (rules=1 allow=2) and timestamp snapshot exists on disk",
              excl_bak.is_file() and len(json.loads(excl_bak.read_text(encoding="utf-8")).get("rules", [])) == 1
              and len(json.loads(excl_bak.read_text(encoding="utf-8")).get("allow", [])) == 2
              and (excl_path.parent / str(a1)).is_file(), str(a1))

        st, rj = jhttp("POST", "/admin-console/api/waf/exclusions", c_excl, token_=token)
        c_sha = hashlib.sha256(excl_path.read_bytes()).hexdigest()
        check("exclusions snapshots: save C (broken state: rules=0 allow=1) → 200, reloaded",
              st == 200 and rj.get("ok") is True and rj.get("rules") == 0 and rj.get("allow") == 1
              and rj.get("reloaded") is True, str(rj)[:180])
        st, ej = jhttp("GET", "/admin-console/api/waf/exclusions")
        check("exclusions: GET reflects broken C state (rules=0 allow=1)",
              ej.get("ok") is True and len(ej.get("rules", [])) == 0 and len(ej.get("allow", [])) == 1)
        st, rj = mq("GET", "/api/v1/waf/status", token_=token)
        exd = (rj.get("data", {}) or {}).get("exclusions", {})
        check("exclusions: runtime reflects broken C state (rules=0 allow=1)",
              exd.get("rules") == 0 and exd.get("allow") == 1, str(exd)[:140])

        st, bj = jhttp("GET", "/admin-console/api/config/backups")
        exb = bj.get("exclusions") or {}
        ex_names = [b.get("name") for b in exb.get("backups", [])]
        check("backups(2026-12-26): includes exclusions snapshots (previous + timestamped) + exclusionsBackups list",
              st == 200 and bj.get("ok") is True and "exclusions.json.bak" in ex_names
              and any(str(n).startswith("exclusions.json.bak-") for n in ex_names)
              and isinstance(bj.get("exclusionsBackups"), list) and len(bj["exclusionsBackups"]) == len(ex_names)
              and any(b.get("name") == "exclusions.json.bak" and b.get("kind") == "previous" for b in exb.get("backups", []))
              and any(str(b.get("name", "")).startswith("exclusions.json.bak-") and b.get("kind") == "timestamped"
                      for b in exb.get("backups", [])), str(ex_names)[:240])
        check("backups(2026-12-26): exclusions path/current/count fields present (conf/waf/exclusions.json)",
              str(exb.get("path", "")).endswith("conf/waf/exclusions.json") and exb.get("exists") is True
              and isinstance(exb.get("current", {}).get("size"), int) and exb.get("count") == len(ex_names),
              str(exb)[:200])

        a_snap = None
        for sp in sorted(excl_path.parent.glob("exclusions.json.bak-*")):
            try:
                sj = json.loads(sp.read_text(encoding="utf-8"))
            except Exception:
                continue
            if len(sj.get("rules", [])) == 1 and len(sj.get("allow", [])) == 2:
                a_snap = sp.name
        check("exclusions snapshots: A-state snapshot (rules=1 allow=2) found among timestamped snapshots",
              a_snap is not None, str(excl_snap_names())[:220])

        # 守卫 / 白名单 / 损坏快照：全部不改 exclusions.json
        st, rj = ex_rollback({"from": a_snap}, token_="")
        check("exclusions rollback without token → 401 token_required",
              st == 401 and rj.get("error") == "token_required", str(rj)[:140])
        st, rj = ex_rollback({"from": a_snap}, token_=viewer_token)
        check("exclusions rollback with viewer token → 403 admin_required",
              st == 403 and rj.get("error") == "admin_required", str(rj)[:140])
        st, txt, _ = http("POST", "/admin-console/api/waf/exclusions/rollback", raw_body='{"from":"exclusions.json.bak"}')
        check("exclusions rollback with non-JSON Content-Type → 415", st == 415 and "unsupported_media_type" in txt, f"HTTP {st}")
        bad_rb = []
        for badname, want, needle in (("../exclusions.json", 400, "invalid_exclusions_backup"),
                                      ("exclusions.json", 400, "invalid_exclusions_backup"),
                                      ("exclusions.json.bak-19990101-000000", 404, "exclusions_backup_not_found")):
            st, rj = ex_rollback({"from": badname})
            bad_rb.append(st == want and rj.get("error") == needle)
        check("exclusions rollback rejects traversal / non-backup name / missing backup (400/400/404), file unchanged",
              all(bad_rb) and hashlib.sha256(excl_path.read_bytes()).hexdigest() == c_sha, str(bad_rb))
        bad_snap = excl_path.with_name("exclusions.json.bak-19990102-000000")
        bad_snap.write_text("not-json\n", encoding="utf-8")
        st, rj = ex_rollback({"from": bad_snap.name})
        check("exclusions rollback unreadable snapshot → 400 exclusions_backup_unreadable + file unchanged",
              st == 400 and rj.get("error") == "exclusions_backup_unreadable"
              and hashlib.sha256(excl_path.read_bytes()).hexdigest() == c_sha, str(rj)[:160])
        bad_snap.unlink()

        # 单独恢复 A 快照（改坏 C → A）
        snaps_before = set(excl_snap_names())
        st, rj = ex_rollback({"from": a_snap})
        check("exclusions rollback A snapshot → 200 restoredFrom, changed=true, reloaded=true, rules=1 allow=2",
              st == 200 and rj.get("ok") is True and rj.get("restoredFrom") == a_snap and rj.get("changed") is True
              and rj.get("reloaded") is True and rj.get("reloadPending") is False and rj.get("rules") == 1
              and rj.get("allow") == 2 and isinstance(rj.get("previousStateBackup"), str)
              and rj["previousStateBackup"].startswith("exclusions.json.bak-"), str(rj)[:240])
        rest = json.loads(excl_path.read_text(encoding="utf-8"))
        check("exclusions rollback restored A on disk (ruleIds=[123456], allow has /smoke-health$ & API allow)",
              len(rest.get("rules", [])) == 1 and rest["rules"][0].get("ruleIds") == [123456]
              and any(a.get("path") == "^/smoke-health$" for a in rest.get("allow", []))
              and any(a.get("path") == "^/admin-console/api/" for a in rest.get("allow", [])), str(rest)[:180])
        bak_now = json.loads(excl_bak.read_text(encoding="utf-8")) if excl_bak.is_file() else {}
        check("exclusions rollback kept pre-rollback C in exclusions.json.bak (rules=0 allow=1) + added timestamp snapshot",
              len(bak_now.get("rules", [])) == 0 and len(bak_now.get("allow", [])) == 1
              and len(set(excl_snap_names()) - snaps_before) >= 1, str(excl_snap_names())[:220])
        st, ej = jhttp("GET", "/admin-console/api/waf/exclusions")
        check("GET exclusions after rollback → rules=1 allow=2",
              ej.get("ok") is True and len(ej.get("rules", [])) == 1 and len(ej.get("allow", [])) == 2)
        st, rj = mq("GET", "/api/v1/waf/status", token_=token)
        exd = (rj.get("data", {}) or {}).get("exclusions", {})
        check("runtime after exclusions rollback: waf/status exclusions rules=1 allow=2",
              exd.get("rules") == 1 and exd.get("allow") == 2, str(exd)[:140])

        # ---- 保存 D → 验证既有 {"from":"server.json.bak"} 不联动；includeExclusions / exclusionsFrom 联动 ----
        st, rj = jhttp("POST", "/admin-console/api/waf/exclusions", d_excl, token_=token)
        check("exclusions: save D state → 200 rules=1 allow=1 (reloaded); exclusions.json.bak now = A",
              st == 200 and rj.get("ok") is True and rj.get("rules") == 1 and rj.get("allow") == 1
              and rj.get("reloaded") is True
              and len(json.loads(excl_bak.read_text(encoding="utf-8")).get("rules", [])) == 1
              and len(json.loads(excl_bak.read_text(encoding="utf-8")).get("allow", [])) == 2, str(rj)[:180])
        d_sha = hashlib.sha256(excl_path.read_bytes()).hexdigest()
        srv_sha = hashlib.sha256(cfg_path.read_bytes()).hexdigest()
        st, rj = jhttp("POST", "/admin-console/api/config/rollback",
                       {"from": "server.json.bak", "includeExclusions": "yes"}, token_=token)
        check("config rollback invalid includeExclusions ('yes') → 400 bad_request + no write",
              st == 400 and rj.get("error") == "bad_request"
              and hashlib.sha256(excl_path.read_bytes()).hexdigest() == d_sha
              and hashlib.sha256(cfg_path.read_bytes()).hexdigest() == srv_sha, str(rj)[:160])
        st, rj = jhttp("POST", "/admin-console/api/config/rollback",
                       {"from": "server.json.bak", "includeExclusions": True, "exclusionsFrom": "../exclusions.json"}, token_=token)
        check("config rollback invalid exclusionsFrom → 400 invalid_exclusions_backup + both files unchanged",
              st == 400 and rj.get("error") == "invalid_exclusions_backup"
              and hashlib.sha256(excl_path.read_bytes()).hexdigest() == d_sha
              and hashlib.sha256(cfg_path.read_bytes()).hexdigest() == srv_sha, str(rj)[:160])
        st, rj = jhttp("POST", "/admin-console/api/config/rollback",
                       {"from": "server.json.bak", "exclusionsFrom": "exclusions.json.bak-19990101-000000"}, token_=token)
        check("config rollback missing exclusionsFrom → 404 exclusions_backup_not_found + both files unchanged",
              st == 404 and rj.get("error") == "exclusions_backup_not_found"
              and hashlib.sha256(excl_path.read_bytes()).hexdigest() == d_sha
              and hashlib.sha256(cfg_path.read_bytes()).hexdigest() == srv_sha, str(rj)[:160])

        # 既有行为不变：{"from":"server.json.bak"} 不传 includeExclusions → 只回滚 server.json，exclusions 不动
        st, rj = jhttp("POST", "/admin-console/api/config/rollback", {"from": "server.json.bak"}, token_=token)
        check("rollback backward-compat: no includeExclusions → exclusions untouched (exclusionsRestored=false, same hash)",
              st == 200 and rj.get("ok") is True and rj.get("exclusionsRestored") is False
              and rj.get("exclusionsFrom") is None
              and hashlib.sha256(excl_path.read_bytes()).hexdigest() == d_sha, str(rj)[:220])

        # 联动（默认回退 exclusions.json.bak = A）
        st, rj = jhttp("POST", "/admin-console/api/config/rollback",
                       {"from": "server.json.bak", "includeExclusions": True}, token_=token)
        check("config rollback includeExclusions (fallback to exclusions.json.bak) → restored A, changed, reloaded",
              st == 200 and rj.get("ok") is True and rj.get("exclusionsRestored") is True
              and rj.get("exclusionsFrom") == "exclusions.json.bak" and rj.get("exclusionsChanged") is True
              and rj.get("exclusionsReloaded") is True and rj.get("exclusionsReloadPending") is False
              and isinstance(rj.get("exclusionsBackup"), str)
              and rj["exclusionsBackup"].startswith("exclusions.json.bak-"), str(rj)[:260])
        st, ej = jhttp("GET", "/admin-console/api/waf/exclusions")
        check("exclusions restored by linked config rollback: rules=1 allow=2 on disk",
              ej.get("ok") is True and len(ej.get("rules", [])) == 1 and len(ej.get("allow", [])) == 2)
        st, rj = mq("GET", "/api/v1/waf/status", token_=token)
        exd = (rj.get("data", {}) or {}).get("exclusions", {})
        check("runtime after linked config rollback + reload: exclusions rules=1 allow=2",
              exd.get("rules") == 1 and exd.get("allow") == 2, str(exd)[:140])

        # 同刻匹配优先：把 A 写成某个 server 时间戳备份的同刻 exclusions 快照 → from=server.json.bak-<stamp> 选它
        st, rj = jhttp("POST", "/admin-console/api/waf/exclusions", d_excl, token_=token)
        same_stamp_ready = st == 200 and rj.get("ok") is True
        st, bj2 = jhttp("GET", "/admin-console/api/config/backups")
        srv_ts = [b["name"] for b in bj2.get("backups", []) if str(b.get("name", "")).startswith("server.json.bak-")]
        pick = srv_ts[0] if srv_ts else ""
        mm = re.match(r"^server\.json\.bak-(\d{8}-\d{6})", pick)
        same_stamp = mm.group(1) if mm else ""
        if same_stamp:
            excl_path.with_name("exclusions.json.bak-" + same_stamp).write_bytes(excl_bak.read_bytes())
        st, rj = jhttp("POST", "/admin-console/api/config/rollback",
                       {"from": pick, "includeExclusions": True}, token_=token)
        check("config rollback includeExclusions: same-stamp exclusions.json.bak-<stamp> preferred over .bak",
              same_stamp_ready and bool(same_stamp) and st == 200 and rj.get("ok") is True
              and rj.get("exclusionsRestored") is True
              and rj.get("exclusionsFrom") == "exclusions.json.bak-" + same_stamp
              and rj.get("exclusionsChanged") is True and rj.get("exclusionsReloaded") is True, str(rj)[:260])
        st, ej = jhttp("GET", "/admin-console/api/waf/exclusions")
        check("exclusions after same-stamp linked rollback: rules=1 allow=2 (A)",
              ej.get("ok") is True and len(ej.get("rules", [])) == 1 and len(ej.get("allow", [])) == 2)

        # ---------- 9f) 2026-12-26：管理台写操作审计（logs/audit.jsonl + GET /api/v1/audit） ----------
        rows = read_audit()
        bad_rows = [r for r in rows if "_bad" in r]
        check("audit(2026-12-26): logs/audit.jsonl valid JSONL — console + management entries coexist, no unparseable line",
              audit_path.is_file() and len(rows) > 0 and not bad_rows, f"lines={len(rows)} bad={len(bad_rows)}")
        ac = [r for r in rows if r.get("actor") == "admin-console"]
        ac_actions = {r.get("action") for r in ac}
        need_actions = {"config.save", "config.raw.save", "config.rollback", "config.tls.save",
                        "waf.exclusions.save", "waf.exclusions.rollback", "applications.upload"}
        check("audit(2026-12-26): console audit covers all 7 local write actions",
              need_actions <= ac_actions, f"actions={sorted(ac_actions)}")
        required = ("ts", "actor", "roles", "remote", "method", "path", "action", "status", "durationMs", "detail")

        def is_fail(r):
            # 2026-12-26 第四轮：失败审计 = 非 2xx 或业务失败标记（upload 被管理面拒绝但 HTTP 200，detail=result=failed,...）
            return r.get("status") != 200 or str(r.get("detail", "")).startswith("result=failed")

        ac_ok = [r for r in ac if not is_fail(r)]
        ac_fail = [r for r in ac if is_fail(r)]
        shape_ok = all(all(k in r for k in required) for r in ac)
        method_ok = all(r.get("method") == "POST" and str(r.get("path", "")).startswith("/admin-console/api/") for r in ac)
        roles_ok = all(r.get("status") == 200 and r.get("roles") == "admin" for r in ac_ok)
        check("audit(2026-12-26): console success entries align with AuditEntry schema (10 fields, POST, 200, roles=admin)",
              shape_ok and method_ok and roles_ok and len(ac_ok) >= 7, f"console_ok={len(ac_ok)}")
        fail_statuses = {r.get("status") for r in ac_fail}
        fail_actions = {r.get("action") for r in ac_fail}
        check("audit(2026-12-26 第四轮): failed/rejected console writes audited (non-2xx + upload result=failed)",
              len(ac_fail) >= 3 and ({400, 401, 403, 415} <= fail_statuses)
              and "config.save" in fail_actions and "applications.upload" in fail_actions,
              f"fail={len(ac_fail)} statuses={sorted(fail_statuses)} actions={sorted(fail_actions)}")
        check("audit(2026-12-26): logs/audit.jsonl mode 600", oct(audit_path.stat().st_mode & 0o777) == "0o600",
              oct(audit_path.stat().st_mode & 0o777))
        ac_text = "\n".join(json.dumps(r, ensure_ascii=False) for r in ac)
        check("audit(2026-12-26): no secrets/token/raw body in console audit lines (TLS password, admin token, raw secret absent)",
              ks_pass not in ac_text and token not in ac_text and "RAW-REAL-SECRET-789" not in ac_text
              and "SMOKE-SECRET-TOKEN-123" not in ac_text
              and all(len(str(r.get("detail", ""))) <= 240 for r in ac),
              f"maxDetail={max(len(str(r.get('detail', ''))) for r in ac)}")
        raw_saves = [r for r in ac if r.get("action") == "config.raw.save"]
        tls_saves = [r for r in ac if r.get("action") == "config.tls.save"]
        check("audit(2026-12-26): detail is summary only (raw = counts/keys; TLS = key names; never values)",
              bool(raw_saves) and bool(tls_saves)
              and all("connectors" not in str(r.get("detail", "")) and len(str(r.get("detail", ""))) < 240 for r in raw_saves)
              and any("connectors.0.tls.keyStore" in str(r.get("detail", "")) for r in tls_saves)
              and all(ks_pass not in str(r.get("detail", "")) for r in tls_saves),
              str(raw_saves[-1:])[:200])
        st, rj = mq("GET", "/api/v1/audit?limit=1000", token_=token)
        ad = rj.get("data", {}) if isinstance(rj, dict) else {}
        entries = ad.get("entries") or []
        check("audit(2026-12-26): GET /api/v1/audit via proxy reads console entries (actor admin-console) + management entries",
              st == 200 and rj.get("ok") is True and ad.get("count") == len(entries) and len(entries) > 0
              and any(e.get("actor") == "admin-console" for e in entries)
              and any(str(e.get("path", "")).startswith("/api/v1/") for e in entries),
              f"count={ad.get('count')} actors={sorted({e.get('actor') for e in entries})}")
        st, rj = mq("GET", "/api/v1/audit?limit=10", token_=viewer_token)
        check("audit(2026-12-26): GET /api/v1/audit with viewer token → 403 forbidden",
              st == 200 and rj.get("ok") is False and rj.get("status") == 403, str(rj)[:140])

        # ---------- 10) misc ----------
        st, _, _ = http("GET", "/admin-console/favicon.ico")
        check("favicon.ico → 204", st == 204, f"HTTP {st}")
        st, rj = jhttp("GET", "/admin-console/api/nope")
        check("unknown api path → 404 not_found", st == 404 and rj.get("error") == "not_found")

    finally:
        try:
            if proc_started:
                subprocess.run(["bin/owc", "stop"], cwd=str(home), env=env, capture_output=True, text=True, timeout=60)
        except Exception:
            pass
        if not args.keep:
            shutil.rmtree(tmp, ignore_errors=True)
        else:
            log(f"[keep] {tmp}")

    passed = sum(1 for x in results if x)
    failed = len(results) - passed
    summary = f"=== RESULT: {'PASS' if failed == 0 else 'FAIL'} ({passed}/{len(results)} checks) → docs/release/admin-console-smoke.log ==="
    print(summary, flush=True)
    lines.append(summary)
    out = ROOT / "docs" / "release" / "admin-console-smoke.log"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text("\n".join(lines) + "\n", encoding="utf-8")
    sys.exit(0 if failed == 0 else 1)


if __name__ == "__main__":
    main()
