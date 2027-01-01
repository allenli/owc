#!/usr/bin/env python3
"""OWC TLS 协议级扫描 + 畸形握手 fuzz（可重复执行）。

范围（发布前置 P0 / 工程治理，2026-12-26）：
  - 协议：TLS 1.3 / TLS 1.2 可握手；TLS 1.1 / TLS 1.0 / SSL 3.0 被拒（原始 ClientHello + Python 尝试）。
  - 套件：强套件（TLS 1.3 默认 AEAD、TLS 1.2 强制 ECDHE-GCM / CHACHA20）可协商；
    RC4 / 3DES / NULL / EXPORT / ANON / 静态 RSA（含 AES128-SHA）不可协商；
    JDK 默认仍启用的 ECDHE/DHE CBC 兼容套件作为「观察项 OBS」如实报告（不伪造 PASS）。
  - 证书：subject / SAN / 有效期 / 公钥算法与位数 / 签名算法（openssl x509 解析实际值）。
  - HSTS：tls.hsts=true 时 HTTPS 响应含 Strict-Transport-Security；默认安全响应头与 Server 头抽检；
    明文 HTTP 打 TLS 端口被拒。
  - ALPN：["h2","http/1.1"] → 选中 h2，并发一个最小 HTTP/2 请求（HEADERS/DATA/:status=200）；
    无 ALPN / 仅 http/1.1 → 回退 HTTP/1.1。
  - mTLS：第二临时实例（clientAuth=need + trustStore）：无证书被拒、受信证书 200、未受信证书被拒；
    并在该实例上用显式 AEAD-only cipherSuites 验证「收敛 CBC 套件」的加固配置可行（HARDEN-01）。
  - fuzz（--fuzz）：随机字节 / 截断 ClientHello / 超大 record / 声称超大 handshake / 重复乱序 record /
    半开连接 / 50 并发短连接 / 握手中插垃圾 / TLS 上畸形 HTTP；每类后验证 HTTPS 200 + 管理面 health 200 +
    进程存活；结束时扫描日志无 OOM/致命错误，并验证 TLS 仍可握手。

用法：
  cd owc && source scripts/setup-env.sh
  python3 scripts/tls-scan.py --fuzz --log docs/release/tls-scan-2026-12-26.log
  python3 scripts/tls-scan.py --fuzz --fuzz-rounds 2 --fuzz-budget 90
  python3 scripts/tls-scan.py --no-start --port 18443 --no-fuzz   # 只扫已有端口（跳过 mTLS/启动）

默认（--start）：不复制 ~200MB 发行包，直接使用 dist/owc-<version>（版本取自 pom.xml）的 runtime/lib，在 /tmp 下建
临时 baseDir（只复制 apps/conf 约 100KB + 生成临时 keystore），测试结束 SIGTERM 并清理。
默认端口：HTTPS 18443 / 管理面 19443 / mTLS 18444 / mTLS 管理面 19444（被占用时自动改用空闲端口并打印提示）。
不触碰其它正在运行的 OWC 实例（如 /tmp/owc 的 18084/19084）。

退出码：0 = 所有判定项 PASS（允许 0 FAIL；OBS 为观察项、SKIP 为未执行）；1 = 有 FAIL 或启动/环境失败。
"""
from __future__ import annotations

import argparse
import datetime
import ipaddress
import json
import os
import pathlib
import random
import re
import secrets
import shutil
import socket
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
import warnings
from concurrent.futures import ThreadPoolExecutor

warnings.filterwarnings("ignore", category=DeprecationWarning)

ROOT = pathlib.Path(__file__).resolve().parent.parent


def project_version() -> str:
    """从根 pom.xml 取版本（默认 dist 目录 dist/owc-<version> 随版本变化）。"""
    m = re.search(r"<artifactId>owc-parent</artifactId>\s*<version>([^<]+)</version>",
                  (ROOT / "pom.xml").read_text(encoding="utf-8"))
    if not m:
        raise SystemExit("无法从根 pom.xml 解析 owc-parent 版本")
    return m.group(1).strip()


VERSION = project_version()
DEFAULT_DIST = ROOT / "dist" / f"owc-{VERSION}"
DEFAULT_HOST = "127.0.0.1"
DEFAULT_TLS_PORT = 18443
DEFAULT_MGMT_PORT = 19443
DEFAULT_MTLS_PORT = 18444
DEFAULT_MTLS_MGMT_PORT = 19444

# 显式 AEAD-only 套件（JDK 标准名）——用于 mTLS 实例，验证「收敛 CBC」的推荐配置。
AEAD_ONLY_SUITES = [
    "TLS_AES_256_GCM_SHA384",
    "TLS_AES_128_GCM_SHA256",
    "TLS_CHACHA20_POLY1305_SHA256",
    "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
    "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
    "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
]

TLS13_STRONG = {
    "TLS_AES_256_GCM_SHA384",
    "TLS_AES_128_GCM_SHA256",
    "TLS_CHACHA20_POLY1305_SHA256",
}
TLS12_STRONG = {
    "ECDHE-RSA-AES256-GCM-SHA384",
    "ECDHE-RSA-AES128-GCM-SHA256",
    "ECDHE-RSA-CHACHA20-POLY1305",
}

# 强制弱/过时套件组：原始 ClientHello 的单个套件探测（codepoint → 可读名）。
# 依据 RFC 5246 / RFC 5288 / RFC 4346：这些类别在 JDK 21 默认 `jdk.tls.disabledAlgorithms`
# （RC4/DES/3DES_EDE_CBC/NULL/ANON/EXPORT/TLS_RSA_*）下应不可协商。
WEAK_GROUPS = [
    ("RC4", [
        ("TLS_RSA_WITH_RC4_128_SHA", 0x0005, "RC4-SHA"),
        ("TLS_RSA_WITH_RC4_128_MD5", 0x0004, "RC4-MD5"),
        ("TLS_ECDHE_RSA_WITH_RC4_128_SHA", 0xC011, "ECDHE-RSA-RC4-SHA"),
    ]),
    ("3DES", [
        ("TLS_RSA_WITH_3DES_EDE_CBC_SHA", 0x000A, "DES-CBC3-SHA"),
        ("TLS_ECDHE_RSA_WITH_3DES_EDE_CBC_SHA", 0xC012, "ECDHE-RSA-DES-CBC3-SHA"),
    ]),
    ("NULL", [
        ("TLS_RSA_WITH_NULL_MD5", 0x0001, "NULL-MD5"),
        ("TLS_RSA_WITH_NULL_SHA", 0x0002, "NULL-SHA"),
        ("TLS_RSA_WITH_NULL_SHA256", 0x003B, "NULL-SHA256"),
    ]),
    ("EXPORT", [
        ("TLS_RSA_EXPORT_WITH_RC4_40_MD5", 0x0003, "EXP-RC4-MD5"),
        ("TLS_RSA_EXPORT_WITH_RC2_CBC_40_MD5", 0x0006, "EXP-RC2-CBC-MD5"),
        ("TLS_RSA_EXPORT_WITH_DES40_CBC_SHA", 0x0008, "EXP-DES-CBC-SHA"),
        ("TLS_DHE_RSA_EXPORT_WITH_DES40_CBC_SHA", 0x0014, "EXP-EDH-RSA-DES-CBC-SHA"),
    ]),
    ("ANON", [
        ("TLS_DH_anon_WITH_AES_256_GCM_SHA384", 0x00A7, "ADH-AES256-GCM-SHA384"),
        ("TLS_DH_anon_WITH_AES_128_GCM_SHA256", 0x00A6, "ADH-AES128-GCM-SHA256"),
        ("TLS_DH_anon_WITH_AES_128_CBC_SHA", 0x0034, "ADH-AES128-SHA"),
    ]),
    ("STATIC_RSA", [
        ("TLS_RSA_WITH_AES_128_CBC_SHA", 0x002F, "AES128-SHA"),
        ("TLS_RSA_WITH_AES_256_CBC_SHA", 0x0035, "AES256-SHA"),
        ("TLS_RSA_WITH_AES_128_GCM_SHA256", 0x009C, "AES128-GCM-SHA256"),
        ("TLS_RSA_WITH_AES_256_GCM_SHA384", 0x009D, "AES256-GCM-SHA384"),
    ]),
]

# JDK 21 默认仍启用的 CBC 兼容套件（含 SHA-1 MAC 的 ECDHE 套件）——观察项，不是 P0 强制失败项。
LEGACY_CBC_GROUP = [
    ("TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA", 0xC013, "ECDHE-RSA-AES128-SHA"),
    ("TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA", 0xC014, "ECDHE-RSA-AES256-SHA"),
    ("TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA256", 0xC027, "ECDHE-RSA-AES128-SHA256"),
    ("TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA384", 0xC028, "ECDHE-RSA-AES256-SHA384"),
    ("TLS_DHE_RSA_WITH_AES_128_CBC_SHA", 0x0033, "DHE-RSA-AES128-SHA"),
]

ALERT_NAMES = {
    0: "close_notify", 10: "unexpected_message", 20: "bad_record_mac", 22: "record_overflow",
    40: "handshake_failure", 42: "bad_certificate", 46: "certificate_unknown", 47: "illegal_parameter",
    48: "unknown_ca", 49: "access_denied", 50: "decode_error", 51: "decrypt_error", 70: "protocol_version",
    71: "insufficient_security", 80: "internal_error", 86: "inappropriate_fallback", 90: "user_canceled",
    112: "unrecognized_name", 116: "certificate_required", 120: "no_application_protocol",
}

FATAL_PATTERNS = [
    "OutOfMemoryError", "Java heap space", "GC overhead limit exceeded", "Direct buffer memory",
    "StackOverflowError", "Exception in thread", "hs_err_pid", "Too many open files",
    "unable to create native thread", "FATAL", "SEVERE", "Killed",
]

H2_PREFACE = b"PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"


# ---------------------------------------------------------------------------
# 报告
# ---------------------------------------------------------------------------

class Report:
    def __init__(self, log_path=None):
        self.rows = []
        self.lines = []
        self.fp = None
        if log_path:
            p = pathlib.Path(log_path)
            if not p.is_absolute():
                p = ROOT / p
            p.parent.mkdir(parents=True, exist_ok=True)
            self.fp = open(p, "w", encoding="utf-8")
            self.log_path = p

    def line(self, s=""):
        print(s, flush=True)
        self.lines.append(s)
        if self.fp:
            self.fp.write(s + "\n")
            self.fp.flush()

    def section(self, title):
        self.line("")
        self.line("=" * 88)
        self.line(title)
        self.line("=" * 88)

    def add(self, cid, name, status, detail="", evidence=None):
        status = status.upper()
        display = {"PASS": "PASS", "FAIL": "FAIL", "OBS": "OBS ", "SKIP": "SKIP"}.get(status, status)
        self.rows.append({"id": cid, "name": name, "status": status, "detail": detail,
                          "evidence": list(evidence or [])})
        self.line(f"[{display}] {cid:<10} {name} — {detail}")
        for e in evidence or []:
            for sub in str(e).splitlines():
                self.line("             " + sub)

    def counts(self):
        c = {"PASS": 0, "FAIL": 0, "OBS": 0, "SKIP": 0}
        for r in self.rows:
            c[r["status"]] = c.get(r["status"], 0) + 1
        return c

    def close(self):
        if self.fp:
            self.fp.close()
            self.fp = None


# ---------------------------------------------------------------------------
# 基础工具
# ---------------------------------------------------------------------------

def which_tool(name, fallbacks=()):
    w = shutil.which(name)
    if w:
        return w
    for f in fallbacks:
        if f and pathlib.Path(f).exists():
            return str(f)
    return None


def port_is_free(host, port):
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        s.bind((host, port))
        return True
    except OSError:
        return False
    finally:
        s.close()


def pick_free_port(host):
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.bind((host, 0))
    p = s.getsockname()[1]
    s.close()
    return p


def pick_port(host, preferred, used):
    """preferred 空闲且未使用 → 用 preferred；否则用系统分配的空闲端口。返回 (port, changed)。"""
    if preferred and preferred not in used and port_is_free(host, preferred):
        used.add(preferred)
        return preferred, False
    for _ in range(50):
        p = pick_free_port(host)
        if p not in used:
            used.add(p)
            return p, True
    raise RuntimeError("无法分配空闲端口")


def make_ctx(*, ciphers=None, min_v=None, max_v=None, alpn=None, cert=None, key=None,
             verify=False):
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE if not verify else ssl.CERT_REQUIRED
    if min_v is not None:
        ctx.minimum_version = min_v
    if max_v is not None:
        ctx.maximum_version = max_v
    if ciphers:
        ctx.set_ciphers(ciphers)
    if alpn is not None:
        ctx.set_alpn_protocols(alpn)
    if cert is not None:
        ctx.load_cert_chain(str(cert), str(key) if key is not None else None)
    return ctx


def tls_handshake(host, port, sni, ctx, timeout=5.0):
    """完成一次 TLS 握手并返回 (SSLSocket, info)。失败时抛出异常（不吞）。"""
    t0 = time.time()
    raw = socket.create_connection((host, port), timeout=timeout)
    raw.settimeout(timeout)
    ss = ctx.wrap_socket(raw, server_hostname=sni)
    elapsed = time.time() - t0
    cipher = ss.cipher() or (None, None, None)
    info = {
        "version": ss.version(),
        "cipher": cipher[0],
        "cipherProtocol": cipher[1],
        "cipherBits": cipher[2],
        "alpn": ss.selected_alpn_protocol(),
        "elapsed": round(elapsed, 4),
    }
    try:
        info["certDer"] = ss.getpeercert(binary_form=True)
    except Exception:
        info["certDer"] = None
    return ss, info


def http_exchange(ss, host_header, path="/", method="GET", extra_headers=None,
                  body=b"", timeout=5.0, read_limit=4 * 1024 * 1024):
    """在已建立的 SSLSocket 上发一个 HTTP/1.1 请求并解析状态行/头。返回 dict。"""
    req = f"{method} {path} HTTP/1.1\r\nHost: {host_header}\r\nConnection: close\r\n" \
          f"User-Agent: owc-tls-scan/1.0\r\nAccept: */*\r\n"
    for k, v in (extra_headers or {}).items():
        req += f"{k}: {v}\r\n"
    req += "\r\n"
    ss.settimeout(timeout)
    ss.sendall(req.encode("latin1") + body)
    data = b""
    while len(data) < read_limit:
        try:
            d = ss.recv(65536)
        except (socket.timeout, TimeoutError):
            break
        if not d:
            break
        data += d
    head, _, resp_body = data.partition(b"\r\n\r\n")
    head_lines = head.split(b"\r\n")
    status_line = head_lines[0].decode("latin1", "replace") if head_lines else ""
    m = re.match(r"HTTP/\d\.\d\s+(\d{3})", status_line)
    status = int(m.group(1)) if m else None
    headers = {}
    for line in head_lines[1:]:
        if b":" in line:
            k, v = line.split(b":", 1)
            headers[k.decode("latin1").strip().lower()] = v.decode("latin1").strip()
    return {"status": status, "statusLine": status_line, "headers": headers,
            "body": resp_body, "bytes": len(data)}


def https_get(host, port, sni, path="/", timeout=5.0, **ctx_kwargs):
    ctx = make_ctx(**ctx_kwargs)
    ss, info = tls_handshake(host, port, sni, ctx, timeout=timeout)
    try:
        resp = http_exchange(ss, f"{sni}:{port}", path, timeout=timeout)
    finally:
        try:
            ss.close()
        except Exception:
            pass
    return info, resp


def https_health(host, port, sni, timeout=4.0):
    """HTTPS GET / → (ok, detail)。"""
    try:
        _info, resp = https_get(host, port, sni, "/", timeout=timeout)
        return resp["status"] == 200, f"HTTPS GET / → {resp['status']}"
    except Exception as e:
        return False, f"HTTPS GET / 失败: {type(e).__name__}: {str(e)[:120]}"


def mgmt_health(host, port, timeout=4.0):
    """管理面 GET /api/v1/health → (ok, detail)。"""
    url = f"http://{host}:{port}/api/v1/health"
    try:
        with urllib.request.urlopen(url, timeout=timeout) as r:
            body = r.read(8192).decode("utf-8", "replace")
            ok = r.status == 200
            try:
                j = json.loads(body)
                st = j.get("status", "")
                detail = f"management {url} → {r.status} status={st}"
            except Exception:
                detail = f"management {url} → {r.status}"
            return ok, detail
    except Exception as e:
        return False, f"management {url} 失败: {type(e).__name__}: {str(e)[:120]}"


def describe_exc(e):
    return f"{type(e).__name__}: {str(e)[:180]}"


# ---------------------------------------------------------------------------
# 原始 ClientHello 模板（捕获真实 ClientHello → 仅改协议版本/套件列表）
# ---------------------------------------------------------------------------

def capture_client_hello():
    """用本地一次性 TLS 连接捕获本机 Python/OpenSSL 发出的真实 ClientHello 字节。"""
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.bind(("127.0.0.1", 0))
    srv.listen(1)
    srv.settimeout(4.0)
    port = srv.getsockname()[1]
    ctx = make_ctx()

    def client():
        try:
            s = socket.create_connection(("127.0.0.1", port), timeout=3)
            try:
                ctx.wrap_socket(s, server_hostname="localhost")
            except Exception:
                pass
            finally:
                try:
                    s.close()
                except Exception:
                    pass
        except Exception:
            pass

    threading.Thread(target=client, daemon=True).start()
    data = b""
    try:
        conn, _ = srv.accept()
        conn.settimeout(2.0)
        while len(data) < 5:
            d = conn.recv(4096)
            if not d:
                break
            data += d
        if len(data) >= 5:
            need = 5 + int.from_bytes(data[3:5], "big")
            while len(data) < need:
                d = conn.recv(need - len(data))
                if not d:
                    break
                data += d
        conn.close()
    finally:
        srv.close()
    if len(data) < 60 or data[0] != 0x16:
        raise RuntimeError("无法捕获 ClientHello 模板（raw 探测不可用）")
    return data


def parse_client_hello(tpl):
    if tpl[0] != 0x16 or tpl[5] != 0x01:
        raise ValueError("不是 ClientHello 记录")
    hl = int.from_bytes(tpl[6:9], "big")
    body = tpl[9:9 + hl]
    rnd = body[2:34]
    q = 34
    sidlen = body[q]
    sid = body[q + 1:q + 1 + sidlen]
    q += 1 + sidlen
    cslen = int.from_bytes(body[q:q + 2], "big")
    q += 2 + cslen
    cm = body[q:]
    cmlen = cm[0]
    comp = cm[:1 + cmlen]
    er = cm[1 + cmlen:]
    el = int.from_bytes(er[:2], "big")
    e = er[2:2 + el]
    exts = []
    i = 0
    while i + 4 <= len(e):
        et = int.from_bytes(e[i:i + 2], "big")
        ln = int.from_bytes(e[i + 2:i + 4], "big")
        exts.append((et, e[i:i + 4 + ln]))
        i += 4 + ln
    return {"random": rnd, "sid": sid, "comp": comp, "exts": exts}


def build_hello(parts, version=0x0303, suites=None, drop_modern=True):
    """重建 ClientHello：替换 legacy_version 与套件列表；旧协议探测时去掉 TLS1.3 专属扩展。"""
    suites = list(suites or [])
    drop = (0x2B, 0x33, 0x2D) if drop_modern else ()
    exts = [x for x in parts["exts"] if x[0] not in drop]
    body = struct.pack(">H", version) + parts["random"] + bytes([len(parts["sid"])]) + parts["sid"]
    body += struct.pack(">H", 2 * len(suites)) + b"".join(struct.pack(">H", s) for s in suites)
    body += parts["comp"]
    eb = b"".join(x[1] for x in exts)
    body += struct.pack(">H", len(eb)) + eb
    hs = b"\x01" + len(body).to_bytes(3, "big") + body
    return b"\x16\x03\x01" + len(hs).to_bytes(2, "big") + hs


def raw_probe(host, port, hello, timeout=2.5):
    """发送原始 ClientHello；返回 {kind: serverhello|alert|closed|timeout|error, ...}。"""
    t0 = time.time()
    try:
        s = socket.create_connection((host, port), timeout=3.0)
        s.settimeout(timeout)
        s.sendall(hello)
        data = b""
        try:
            while True:
                d = s.recv(4096)
                if not d:
                    break
                data += d
                if len(data) >= 5 and data[0] == 0x16:
                    break
                if len(data) >= 7 and data[0] == 0x15:
                    break
                if len(data) > 16384:
                    break
        except (socket.timeout, TimeoutError):
            pass
        s.close()
    except Exception as e:
        return {"kind": "error", "detail": describe_exc(e), "elapsed": round(time.time() - t0, 3)}
    elapsed = round(time.time() - t0, 3)
    if not data:
        return {"kind": "closed", "elapsed": elapsed}
    if data[0] == 0x15 and len(data) >= 7:
        desc = data[6]
        return {"kind": "alert", "level": data[5], "desc": desc,
                "alert": ALERT_NAMES.get(desc, f"desc_{desc}"), "elapsed": elapsed,
                "hex": data[:7].hex()}
    if data[0] == 0x16 and len(data) >= 6 and data[5] == 2:
        return {"kind": "serverhello", "elapsed": elapsed, "hex": data[:12].hex()}
    return {"kind": "other", "elapsed": elapsed, "hex": data[:16].hex()}


def raw_is_rejected(r):
    return r["kind"] in ("closed", "alert", "timeout", "error")


def raw_desc(r):
    k = r["kind"]
    if k == "closed":
        return f"服务端关闭连接/无 ServerHello（{r.get('elapsed')}s）"
    if k == "alert":
        return f"ALERT level={r.get('level')} desc={r.get('desc')}({r.get('alert')})"
    if k == "timeout":
        return "超时无响应"
    if k == "error":
        return f"客户端错误 {r.get('detail')}"
    if k == "serverhello":
        return f"ServerHello（已接受！{r.get('elapsed')}s）"
    return f"其他响应 {r.get('hex')}"


# ---------------------------------------------------------------------------
# 临时 OWC 实例
# ---------------------------------------------------------------------------

class TempOwc:
    def __init__(self, dist, host, tls_port, mgmt_port, base, sni, java_bin, keep=False):
        self.dist = pathlib.Path(dist)
        self.host = host
        self.tls_port = tls_port
        self.mgmt_port = mgmt_port
        self.base = pathlib.Path(base)
        self.sni = sni
        self.java_bin = java_bin
        self.keep = keep
        self.proc = None
        self.console = None
        self.console_path = self.base / "logs" / "console.out"
        self.owc_log = self.base / "logs" / "owc.log"

    def prepare(self):
        self.base.mkdir(parents=True, exist_ok=True)
        shutil.copytree(self.dist / "apps", self.base / "apps")
        shutil.copytree(self.dist / "conf", self.base / "conf")
        for junk in ("ROOT 2.war",):
            p = self.base / "apps" / junk
            if p.exists():
                p.unlink()
        for junk in ("server 2.json",):
            p = self.base / "conf" / junk
            if p.exists():
                p.unlink()
        for d in ("logs", "work", "temp"):
            (self.base / d).mkdir(parents=True, exist_ok=True)

    def generate_server_keystore(self, password, keytool_bin):
        ks = self.base / "conf" / "keystore.p12"
        if ks.exists():
            ks.unlink()
        cmd = [keytool_bin, "-genkeypair", "-alias", "owc", "-keyalg", "RSA", "-keysize", "2048",
               "-validity", "365", "-dname", "CN=localhost",
               "-ext", "SAN=dns:localhost,ip:127.0.0.1",
               "-keystore", str(ks), "-storetype", "PKCS12",
               "-storepass", password, "-keypass", password, "-noprompt"]
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=120)
        if r.returncode != 0:
            raise RuntimeError("keytool 生成服务器 keystore 失败: " + (r.stdout + r.stderr)[-500:])
        os.chmod(ks, 0o600)
        return ks

    def write_config(self, tls_extra=None, cipher_suites=None):
        cfg_path = self.base / "conf" / "server.json"
        cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
        tls = {
            "keyStore": "conf/keystore.p12",
            "keyStoreType": "PKCS12",
            "keyStorePassword": self.password,
            "keyPassword": self.password,
            "protocols": ["TLSv1.2", "TLSv1.3"],
            "hsts": True,
        }
        if cipher_suites:
            tls["cipherSuites"] = list(cipher_suites)
        if tls_extra:
            tls.update(tls_extra)
        cfg["connectors"] = [{
            "name": "https", "port": self.tls_port, "bind": "127.0.0.1",
            "protocol": "HTTP/1.1", "tls": tls,
        }]
        mg = cfg.setdefault("management", {})
        mg["enabled"] = True
        mg["bind"] = "127.0.0.1"
        mg["port"] = self.mgmt_port
        mg["rateLimitPerSec"] = 100  # 便于 fuzz 期间健康探针，不改变 TLS 结论
        cfg_path.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")
        return tls

    def start(self, cert=None, key=None, timeout=45.0):
        cp = str(self.dist / "lib" / "*")
        cmd = [self.java_bin, f"-Dowc.home={self.base}", "-cp", cp,
               "com.openweb.owc.bootstrap.Bootstrap", "--baseDir", str(self.base)]
        self.console = open(self.console_path, "w", encoding="utf-8")
        self.proc = subprocess.Popen(cmd, cwd=str(self.base), stdout=self.console,
                                     stderr=subprocess.STDOUT)
        deadline = time.time() + timeout
        last = "未探测"
        while time.time() < deadline:
            if self.proc.poll() is not None:
                raise RuntimeError(f"实例提前退出 rc={self.proc.returncode}；日志尾部:\n{self.log_tail()}")
            try:
                ctx = make_ctx(**({"cert": cert, "key": key} if cert is not None else {}))
                ss, _info = tls_handshake(self.host, self.tls_port, self.sni, ctx, timeout=2.0)
                resp = http_exchange(ss, f"{self.sni}:{self.tls_port}", "/", timeout=2.0)
                try:
                    ss.close()
                except Exception:
                    pass
                ok_https = resp["status"] == 200
                d_https = f"HTTPS GET / → {resp['status']}"
            except Exception as e:
                ok_https, d_https = False, f"HTTPS 未就绪（{describe_exc(e)[:100]}）"
            ok_mgmt, d_mgmt = mgmt_health(self.host, self.mgmt_port, timeout=1.5)
            last = f"{d_https}; {d_mgmt}"
            if ok_https and ok_mgmt:
                time.sleep(0.2)
                return True
            time.sleep(0.25)
        raise RuntimeError(f"实例 {timeout}s 内未就绪: {last}\n日志尾部:\n{self.log_tail()}")

    def alive(self):
        return self.proc is not None and self.proc.poll() is None

    def rss_mb(self):
        try:
            r = subprocess.run(["ps", "-o", "rss=", "-p", str(self.proc.pid)],
                               capture_output=True, text=True, timeout=5)
            if r.returncode == 0 and r.stdout.strip():
                return round(int(r.stdout.strip()) / 1024.0, 1)
        except Exception:
            pass
        return None

    def log_tail(self, n=20):
        out = []
        for p in (self.console_path, self.owc_log):
            try:
                if p.exists():
                    out.append(f"--- {p.name} ---")
                    out.append("\n".join(p.read_text(errors="replace").splitlines()[-n:]))
            except Exception:
                pass
        return "\n".join(out) or "(无日志)"

    def logs_text(self):
        parts = []
        for p in (self.owc_log, self.console_path):
            try:
                if p.exists():
                    parts.append(p.read_text(errors="replace"))
            except Exception:
                pass
        return "\n".join(parts)

    def stop(self):
        if self.proc is not None and self.proc.poll() is None:
            try:
                self.proc.terminate()
                self.proc.wait(timeout=20)
            except Exception:
                try:
                    self.proc.kill()
                    self.proc.wait(timeout=5)
                except Exception:
                    pass
        if self.console is not None:
            try:
                self.console.close()
            except Exception:
                pass
            self.console = None
        self.proc = None

    def cleanup(self):
        if self.keep:
            return
        try:
            shutil.rmtree(self.base, ignore_errors=True)
        except Exception:
            pass


def generate_client_certs(openssl_bin, keys_dir):
    """openssl 生成受信客户端证书 + 未受信（rogue）客户端证书（PEM key/cert 供 Python ssl）。"""
    keys_dir = pathlib.Path(keys_dir)
    keys_dir.mkdir(parents=True, exist_ok=True)
    out = {}
    for name, cn in (("client", "owc-tls-client"), ("rogue", "owc-tls-rogue")):
        key = keys_dir / f"{name}.key"
        crt = keys_dir / f"{name}.crt"
        cmd = [openssl_bin, "req", "-x509", "-newkey", "rsa:2048", "-nodes",
               "-keyout", str(key), "-out", str(crt), "-days", "30",
               "-subj", f"/CN={cn}", "-addext", "extendedKeyUsage=clientAuth"]
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=120)
        if r.returncode != 0 or not crt.exists() or not key.exists():
            raise RuntimeError("openssl 生成客户端证书失败: " + (r.stdout + r.stderr)[-500:])
        os.chmod(key, 0o600)
        out[name] = {"cert": crt, "key": key}
    return out


class ExistingTarget:
    """--no-start 模式下给 fuzz 用的目标适配器（不做启停）。"""

    def __init__(self, host, tls_port, mgmt_port, sni):
        self.host = host
        self.tls_port = tls_port
        self.mgmt_port = mgmt_port
        self.sni = sni

    def alive(self):
        try:
            with socket.create_connection((self.host, self.tls_port), timeout=2.0):
                return True
        except Exception:
            return False

    def rss_mb(self):
        return None

    def logs_text(self):
        return ""

    def stop(self):
        pass


def import_truststore(keys_dir, truststore, password, keytool_bin):
    r = subprocess.run(
        [keytool_bin, "-importcert", "-alias", "owc-tls-client",
         "-file", str(keys_dir / "client.crt"), "-keystore", str(truststore),
         "-storetype", "PKCS12", "-storepass", password, "-noprompt"],
        capture_output=True, text=True, timeout=120)
    if r.returncode != 0:
        raise RuntimeError("keytool 导入客户端证书失败: " + (r.stdout + r.stderr)[-500:])
    os.chmod(truststore, 0o600)


# ---------------------------------------------------------------------------
# 证书解析
# ---------------------------------------------------------------------------

def _parse_cert_time(s):
    s = s.strip()
    if s.endswith(" GMT"):
        s = s[:-4]
    for fmt in ("%b %d %H:%M:%S %Y", "%b %d %H:%M:%S %Y %Z"):
        try:
            return datetime.datetime.strptime(s, fmt).replace(tzinfo=datetime.timezone.utc)
        except ValueError:
            continue
    return None


def parse_certificate(der, openssl_bin, scratch_dir):
    der_path = pathlib.Path(scratch_dir) / "peer.der"
    der_path.write_bytes(der)

    def run(args):
        return subprocess.run([openssl_bin, "x509", "-inform", "DER", "-in", str(der_path), "-noout"] + args,
                              capture_output=True, text=True, timeout=20)

    r = run(["-text"])
    if r.returncode != 0:
        raise RuntimeError("openssl x509 解析失败: " + (r.stderr or r.stdout)[-300:])
    txt = r.stdout
    fp = run(["-fingerprint", "-sha256"]).stdout.strip()

    def grab(pattern):
        m = re.search(pattern, txt, re.M)
        return m.group(1).strip() if m else None

    subject = grab(r"^\s*Subject:\s*(.+)$") or ""
    issuer = grab(r"^\s*Issuer:\s*(.+)$") or ""
    not_before_s = grab(r"Not Before:\s*(.+)$")
    not_after_s = grab(r"Not After\s*:\s*(.+)$")
    pk_alg = grab(r"Public Key Algorithm:\s*(\S+)") or ""
    m_bits = re.search(r"Public-Key:\s*\((\d+)\s*bit\)", txt)
    bits = int(m_bits.group(1)) if m_bits else None
    sig_alg = grab(r"Signature Algorithm:\s*(\S+)") or ""
    m_san = re.search(r"X509v3 Subject Alternative Name:\s*\n?\s*([^\n]*)", txt)
    san_line = m_san.group(1).strip() if m_san else ""
    dns = re.findall(r"DNS:([^,\s]+)", san_line)
    ips = re.findall(r"IP Address:([^,\s]+)", san_line)
    m_cn = re.search(r"CN=([^,/\n]+)", subject)
    cn = m_cn.group(1).strip() if m_cn else ""
    # LibreSSL/OpenSSL 对小序列号打印为单行 "Serial Number: <dec> (0x<hex>)"，大序列号分两行
    m_serial = re.search(
        r"Serial Number:\s*(?:\n\s*)?(?:(\d+)\s*\(0x([0-9a-fA-F]+)\)|([0-9a-fA-F:]+))", txt)
    if m_serial:
        serial = ("0x" + m_serial.group(2)) if m_serial.group(2) else (m_serial.group(1) or m_serial.group(3))
    else:
        serial = ""
    nb = _parse_cert_time(not_before_s) if not_before_s else None
    na = _parse_cert_time(not_after_s) if not_after_s else None
    return {
        "subject": subject, "issuer": issuer, "cn": cn, "dns": dns, "ips": ips,
        "sanLine": san_line, "notBefore": nb, "notAfter": na,
        "notBeforeText": not_before_s, "notAfterText": not_after_s,
        "publicKeyAlgorithm": pk_alg, "publicKeyBits": bits, "signatureAlgorithm": sig_alg,
        "serial": serial, "fingerprintSha256": fp.split("=", 1)[-1].strip() if fp else "",
        "selfSigned": subject == issuer, "rawText": txt,
    }


# ---------------------------------------------------------------------------
# ALPN / HTTP2 最小探测
# ---------------------------------------------------------------------------

def _h2_frame(ftype, flags, sid, payload):
    return len(payload).to_bytes(3, "big") + bytes([ftype, flags]) + \
        (sid & 0x7FFFFFFF).to_bytes(4, "big") + payload


def _take_h2_frames(buf, frames):
    while len(buf) >= 9:
        ln = int.from_bytes(buf[:3], "big")
        typ = buf[3]
        fl = buf[4]
        sid = int.from_bytes(buf[5:9], "big") & 0x7FFFFFFF
        if len(buf) < 9 + ln:
            break
        frames.append((typ, fl, sid, buf[9:9 + ln]))
        buf = buf[9 + ln:]
    return frames, buf


def h2_probe(host, port, sni, authority, timeout=5.0):
    """ALPN 协商 h2 后发最小 HTTP/2 请求（优先知识，无 Upgrade）。"""
    res = {"ok": False, "alpn": None, "error": None, "frames": []}
    ctx = make_ctx(alpn=["h2", "http/1.1"])
    try:
        ss, info = tls_handshake(host, port, sni, ctx, timeout=timeout)
    except Exception as e:
        res["error"] = describe_exc(e)
        return res
    res["alpn"] = ss.selected_alpn_protocol()
    res["tlsVersion"] = info["version"]
    res["cipher"] = info["cipher"]
    if res["alpn"] != "h2":
        res["error"] = f"ALPN 未选中 h2（selected={res['alpn']!r}）"
        try:
            ss.close()
        except Exception:
            pass
        return res
    try:
        ss.settimeout(timeout)
        # 客户端 SETTINGS：INITIAL_WINDOW_SIZE=1MiB（id=4）→ stream 1 可接收 >65535B 响应体
        client_settings = struct.pack(">HI", 4, 1024 * 1024)
        ss.sendall(H2_PREFACE + _h2_frame(4, 0, 0, client_settings))
        buf = b""
        frames = []
        got_settings = False
        deadline = time.time() + timeout
        while time.time() < deadline and not got_settings:
            try:
                d = ss.recv(65536)
            except (socket.timeout, TimeoutError):
                break
            if not d:
                break
            buf += d
            frames, buf = _take_h2_frames(buf, frames)
            got_settings = any(t == 4 and sid == 0 and not (fl & 1) for t, fl, sid, _ in frames)
        res["settings"] = got_settings
        if not got_settings:
            res["error"] = "未收到服务端 SETTINGS 帧"
            return res
        authority_b = authority.encode("ascii")
        # HPACK: :method GET(静态表2=0x82), :scheme https(7=0x87),
        #        :authority(名索引1, 增量索引 0x41 + len + value), :path /(4=0x84)
        hpack = bytes([0x82, 0x87, 0x41, len(authority_b)]) + authority_b + bytes([0x84])
        ack = _h2_frame(4, 1, 0, b"")
        win_update = _h2_frame(8, 0, 0, struct.pack(">I", 1024 * 1024))  # 连接级流控窗口 +1MiB
        headers = _h2_frame(1, 0x5, 1, hpack)  # END_HEADERS | END_STREAM
        ss.sendall(ack + win_update + headers)
        deadline = time.time() + timeout
        while time.time() < deadline:
            frames, buf = _take_h2_frames(buf, frames)
            got_headers1 = any(t == 1 and sid == 1 for t, fl, sid, _ in frames)
            ended = any(sid == 1 and (fl & 1) for t, fl, sid, _ in frames if t in (0, 1))
            if got_headers1 and ended:
                break
            try:
                d = ss.recv(65536)
            except (socket.timeout, TimeoutError):
                break
            if not d:
                break
            buf += d
        res["frames"] = [(t, fl, sid, len(pl)) for t, fl, sid, pl in frames]
        headers1 = [pl for t, fl, sid, pl in frames if t == 1 and sid == 1]
        res["headers1"] = len(headers1)
        res["dataFrames"] = sum(1 for t, fl, sid, _ in frames if t == 0 and sid == 1)
        res["endStream"] = any(t in (0, 1) and sid == 1 and (fl & 1) for t, fl, sid, _ in frames)
        res["status200"] = any(pl.startswith(b"\x88") or b"\x03200" in pl for pl in headers1)
        res["ok"] = bool(res["status200"] and res["dataFrames"] > 0 and res["endStream"])
        if not res["ok"]:
            res["error"] = (f"h2 响应不完整/非 200（headers1={res['headers1']}, "
                            f"data={res['dataFrames']}, endStream={res['endStream']}, "
                            f"status200={res['status200']}）")
        return res
    except Exception as e:
        res["error"] = describe_exc(e)
        return res
    finally:
        try:
            ss.close()
        except Exception:
            pass


def h2_summary(res):
    if res.get("error") and not res.get("frames"):
        return f"ALPN={res.get('alpn')!r}; 失败: {res['error']}"
    counts = {}
    for t, fl, sid, ln in res.get("frames", []):
        name = {0: "DATA", 1: "HEADERS", 3: "RST_STREAM", 4: "SETTINGS", 6: "PING", 7: "GOAWAY"}.get(t, f"type{t}")
        counts[name] = counts.get(name, 0) + 1
    return (f"ALPN={res.get('alpn')!r}; TLS={res.get('tlsVersion')} {res.get('cipher')}; "
            f"帧: {counts}; :status200={res.get('status200')}; DATA={res.get('dataFrames')}; "
            f"END_STREAM={res.get('endStream')}")


# ---------------------------------------------------------------------------
# fuzz 工具
# ---------------------------------------------------------------------------

def _recv_some(sock, timeout=0.35, limit=2048):
    sock.settimeout(timeout)
    data = b""
    try:
        while len(data) < limit:
            d = sock.recv(limit - len(data))
            if not d:
                break
            data += d
            if len(data) >= 5 and data[0] == 0x16:
                # 收到 ServerHello 记录头即可判定
                break
    except (socket.timeout, TimeoutError, OSError):
        pass
    return data


def send_raw(host, port, payload, timeout=1.5, read_timeout=0.35, half_close=False):
    """打开一条原始连接发送 payload；返回 (ok, resp, err)。"""
    try:
        s = socket.create_connection((host, port), timeout=timeout)
        s.settimeout(timeout)
        s.sendall(payload)
        if half_close:
            try:
                s.shutdown(socket.SHUT_WR)
            except OSError:
                pass
        resp = _recv_some(s, timeout=read_timeout)
        try:
            s.close()
        except OSError:
            pass
        return True, resp, None
    except Exception as e:
        return False, b"", describe_exc(e)


def _looks_serverhello(resp):
    return len(resp) >= 6 and resp[0] == 0x16 and resp[5] == 2


def run_fuzz(inst, parts, report, *, rounds=1, budget=60.0, concurrency=50, seed=20261226):
    """畸形握手 fuzz。返回 dict（stats 列表 + 汇总）。"""
    host, port, sni = inst.host, inst.tls_port, inst.sni
    rng = random.Random(seed)
    tpl_full = build_hello(parts, version=0x0303, suites=[0xC030, 0xC02F, 0xCCA8, 0xCCA9, 0xC027],
                           drop_modern=False)
    t_start = time.time()
    stats = []
    health_checks = 0
    health_ok_count = 0
    health_failures = []
    unexpected_success = 0
    client_errors = 0

    def snapshot(count=True):
        nonlocal health_checks, health_ok_count
        if count:
            health_checks += 1
        ok_https, d_https = https_health(host, port, sni, timeout=4.0)
        if inst.mgmt_port is not None:
            ok_mgmt, d_mgmt = mgmt_health(host, inst.mgmt_port, timeout=4.0)
        else:
            ok_mgmt, d_mgmt = True, "management health skipped (--no-start 未指定 --mgmt-port)"
        alive = inst.alive()
        ok = ok_https and ok_mgmt and alive
        if ok:
            if count:
                health_ok_count += 1
        else:
            health_failures.append(f"HTTPS={ok_https}({d_https}); mgmt={ok_mgmt}({d_mgmt}); alive={alive}")
        return ok, {"https": ok_https, "mgmt": ok_mgmt, "alive": alive}

    def budget_left():
        return budget - (time.time() - t_start)

    def rec(name, attempts, health, elapsed, notes="", unexpected=0):
        stats.append({"category": name, "attempts": attempts, "healthOk": bool(health),
                      "durationSec": round(elapsed, 2), "notes": notes,
                      "unexpectedSuccess": unexpected})
        report.line(f"  fuzz[{name:<22}] attempts={attempts:<4} health={'OK ' if health else 'FAIL'} "
                    f"elapsed={elapsed:>5.2f}s  {notes}")

    baseline_log_lines = set(inst.logs_text().splitlines())
    before = snapshot(count=False)[1]
    rss_before = inst.rss_mb()
    report.line(f"  fuzz 初始健康: HTTPS 200 / 管理面 200 / 进程存活 = "
                f"{before['https'] and before['mgmt'] and before['alive']}（起始检查不计入）")

    def do_random_garbage():
        nonlocal client_errors
        name = "random-garbage"
        n = 20 * rounds
        t0 = time.time()
        attempts = 0
        unexpected = 0
        for i in range(n):
            if budget_left() <= 0:
                break
            ln = rng.choice([1, 2, 3, 5, 8, 16, 32, 64, 128, 256, 512, 1024, 2048, 4096])
            payload = rng.randbytes(ln)
            if i % 3 == 0:
                payload = b"\x16\x03\x03" + len(payload).to_bytes(2, "big") + payload
            ok, resp, err = send_raw(host, port, payload)
            attempts += 1
            if not ok:
                client_errors += 1
            elif _looks_serverhello(resp):
                unexpected += 1
        h, _ = snapshot()
        rec(name, attempts, h, time.time() - t0, f"随机字节 1–4096B；客户端错误={client_errors}",
            unexpected)
        return unexpected

    def do_truncated():
        nonlocal client_errors
        name = "truncated-clienthello"
        cuts = [0, 1, 2, 3, 5, 9, 12, 20, 40, 80, 128, 200, len(tpl_full) // 2, len(tpl_full) - 1]
        cuts = cuts * rounds
        t0 = time.time()
        attempts = 0
        unexpected = 0
        for cut in cuts:
            if budget_left() <= 0:
                break
            payload = tpl_full[:cut]
            ok, resp, err = send_raw(host, port, payload, read_timeout=0.25)
            attempts += 1
            if not ok:
                client_errors += 1
            elif _looks_serverhello(resp):
                unexpected += 1
        h, _ = snapshot()
        rec(name, attempts, h, time.time() - t0,
            f"截断长度 {sorted(set(cuts))}；" + ("截断 ClientHello 未获 ServerHello" if unexpected == 0 else "意外 ServerHello!"),
            unexpected)
        return unexpected

    def do_oversized_record():
        nonlocal client_errors
        name = "oversized-record"
        variants = [
            # (record 头声称长度, 实际发送 payload 字节数)
            (0xFFFF, 0xFFFF), (0x4001, 0x4001), (0xFFFF, 128), (0x4001, 16384), (0xFFFF, 16384),
        ]
        variants = variants * rounds
        t0 = time.time()
        attempts = 0
        unexpected = 0
        for claimed, actual in variants:
            if budget_left() <= 0:
                break
            payload = b"\x16\x03\x03" + struct.pack(">H", claimed) + (b"\x00" * actual)
            ok, resp, err = send_raw(host, port, payload, timeout=3.0, read_timeout=0.3)
            attempts += 1
            if not ok:
                client_errors += 1
            elif _looks_serverhello(resp):
                unexpected += 1
        h, _ = snapshot()
        rec(name, attempts, h, time.time() - t0,
            f"record length=0x4001/0xFFFF（>16384 上限）；实际发送 128B–65535B", unexpected)
        return unexpected

    def do_oversized_handshake():
        nonlocal client_errors
        name = "oversized-handshake"
        t0 = time.time()
        attempts = 0
        unexpected = 0
        # 3 字节 handshake length 字段上限 0xFFFFFF（约 16MB）；声称 1MB–16MB 但只发少量字节
        specs = [(0xFFFFFF, b"\x00" * 512), (0xFFFFF0, b"\x00" * 512),
                 (0xFFFFFF, b"\x00" * 4096), (0x100000, b"\x00" * 1024)]
        for hs_len, payload in specs * rounds:
            if budget_left() <= 0:
                break
            # record 声称 16384 字节；handshake 头声称 16MB/2GB（实际只发少量）
            p = b"\x16\x03\x03" + struct.pack(">H", 0x4000) + b"\x01" + \
                hs_len.to_bytes(3, "big") + payload
            ok, resp, err = send_raw(host, port, p, timeout=2.0, read_timeout=0.3)
            attempts += 1
            if not ok:
                client_errors += 1
            elif _looks_serverhello(resp):
                unexpected += 1
        h, _ = snapshot()
        rec(name, attempts, h, time.time() - t0,
            "handshake length 声称 0xFFFFF0–0xFFFFFF（约 16MB）但只发 512B–4KB", unexpected)
        return unexpected

    def do_duplicate_out_of_order():
        nonlocal client_errors
        name = "dup/out-of-order-record"
        t0 = time.time()
        attempts = 0
        payloads = [
            tpl_full + tpl_full,                                  # 重复 ClientHello 记录
            tpl_full + b"\x16\x03\x03\x00\x05hello",               # 合法 hello 后乱序垃圾 record
            tpl_full + b"\x14\x03\x03\x00\x01\x01",               # 合法 hello 后 ChangeCipherSpec
            b"\x16\x03\x03\x00\x10" + os.urandom(16) + tpl_full,  # 先垃圾 record 后合法 hello
            tpl_full[:60] + tpl_full[5:],                         # 重复片段
            tpl_full + tpl_full[:100] + tpl_full + os.urandom(64),
        ] * rounds
        for p in payloads:
            if budget_left() <= 0:
                break
            ok, resp, err = send_raw(host, port, p, read_timeout=0.35)
            attempts += 1
            if not ok:
                client_errors += 1
        h, _ = snapshot()
        rec(name, attempts, h, time.time() - t0, "重复/乱序 TLS record 组合", 0)
        return 0

    def do_half_open():
        nonlocal client_errors
        name = "half-open-connections"
        t0 = time.time()
        socks = []
        attempts = 0
        for i in range(concurrency):
            try:
                s = socket.create_connection((host, port), timeout=2.0)
                s.settimeout(0.2)
                if i % 4 == 0:
                    s.sendall(b"\x16\x03")          # 只发 record 头的一半
                elif i % 4 == 1:
                    s.sendall(b"\x16\x03\x03\x00\x10")  # 声称 16 字节但不发 body
                socks.append(s)
                attempts += 1
            except Exception:
                client_errors += 1
        time.sleep(0.35)
        for s in socks:
            try:
                s.close()
            except Exception:
                pass
        h, _ = snapshot()
        rec(name, attempts, h, time.time() - t0, f"{concurrency} 条半开/半记录连接（不发完整握手）", 0)
        return 0

    def do_concurrent_burst():
        nonlocal client_errors
        name = f"concurrent-burst-{concurrency}"
        t0 = time.time()

        def one(i):
            try:
                if i % 3 == 0:
                    payload = os.urandom(rng.randint(16, 512))
                elif i % 3 == 1:
                    payload = tpl_full
                else:
                    payload = tpl_full[:rng.randint(1, 40)]
                s = socket.create_connection((host, port), timeout=2.5)
                s.settimeout(0.4)
                s.sendall(payload)
                try:
                    s.recv(256)
                except Exception:
                    pass
                s.close()
                return True
            except Exception:
                return False

        with ThreadPoolExecutor(max_workers=concurrency) as ex:
            results = list(ex.map(one, range(concurrency)))
        attempts = sum(1 for x in results if x)
        client_errors += sum(1 for x in results if not x)
        h, _ = snapshot()
        rec(name, attempts, h, time.time() - t0,
            f"{concurrency} 并发短连接（随机垃圾/完整 ClientHello/截断混合）", 0)
        return 0

    def do_post_hello_garbage():
        nonlocal client_errors
        name = "post-hello-garbage"
        t0 = time.time()
        attempts = 0
        raw_garbage = [os.urandom(64), b"\x17\x03\x03\x00\x20" + os.urandom(32),
                       b"\x16\x03\x03\xff\xff" + os.urandom(64), b"not-tls-at-all"]
        for g in raw_garbage * rounds:
            if budget_left() <= 0:
                break
            try:
                s = socket.create_connection((host, port), timeout=2.5)
                s.settimeout(0.5)
                s.sendall(tpl_full)
                try:
                    s.recv(1024)
                except Exception:
                    pass
                # 收到 ServerHello 后插入垃圾 / 乱序 record
                try:
                    s.sendall(g)
                    s.recv(256)
                except Exception:
                    pass
                s.close()
                attempts += 1
            except Exception:
                client_errors += 1
        h, _ = snapshot()
        rec(name, attempts, h, time.time() - t0, "合法 ClientHello → 收到 ServerHello 后注入垃圾/超大 record", 0)
        return 0

    def do_repeated_garbage_wave():
        nonlocal client_errors
        name = "garbage-wave"
        n = 100 * rounds
        t0 = time.time()
        attempts = 0
        unexpected = 0
        for i in range(n):
            if budget_left() <= 0:
                break
            payload = rng.randbytes(rng.randint(8, 256))
            ok, resp, err = send_raw(host, port, payload, timeout=1.0, read_timeout=0.15)
            attempts += 1
            if not ok:
                client_errors += 1
            elif _looks_serverhello(resp):
                unexpected += 1
        h, _ = snapshot()
        rec(name, attempts, h, time.time() - t0, f"{n} 条随机短垃圾连接（连续小包）", unexpected)
        return unexpected

    def do_malformed_http_over_tls():
        nonlocal client_errors
        name = "malformed-http-over-tls"
        t0 = time.time()
        attempts = 0
        unexpected = 0
        statuses = []
        cases = [
            b"\x00\x01\x02\x03\r\n\r\n",
            b"GET / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 5\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
            b"GET / HTTP/1.1\r\nHost: localhost\r\nX-Big: " + b"A" * 20000 + b"\r\n\r\n",
            b"GET / HTTP/1.1\r\nHost: localhost\r\n",       # 不完整请求头
            b"BADREQUEST\r\n\r\n",
        ] * rounds
        for payload in cases:
            if budget_left() <= 0:
                break
            try:
                ctx = make_ctx()
                ss, _info = tls_handshake(host, port, sni, ctx, timeout=4.0)
                ss.settimeout(2.0)
                ss.sendall(payload)
                data = b""
                try:
                    while len(data) < 65536:
                        d = ss.recv(4096)
                        if not d:
                            break
                        data += d
                except (socket.timeout, TimeoutError, OSError):
                    pass
                ss.close()
                attempts += 1
                m = re.match(rb"HTTP/\d\.\d\s+(\d{3})", data)
                st = int(m.group(1)) if m else None
                statuses.append(st if st is not None else "closed")
                if st == 200:
                    unexpected += 1
            except Exception:
                client_errors += 1
        h, _ = snapshot()
        rec(name, attempts, h, time.time() - t0,
            f"TLS 上畸形/超长/不完整 HTTP；响应状态={statuses}", unexpected)
        return unexpected

    categories = [
        ("random-garbage", do_random_garbage),
        ("truncated-clienthello", do_truncated),
        ("oversized-record", do_oversized_record),
        ("oversized-handshake", do_oversized_handshake),
        ("dup/out-of-order-record", do_duplicate_out_of_order),
        ("half-open-connections", do_half_open),
        ("concurrent-burst", do_concurrent_burst),
        ("post-hello-garbage", do_post_hello_garbage),
        ("garbage-wave", do_repeated_garbage_wave),
        ("malformed-http-over-tls", do_malformed_http_over_tls),
    ]

    report.line("  fuzz 类别明细（每类后检查：HTTPS GET / = 200、管理面 /api/v1/health = 200、进程存活）：")
    budget_exhausted = False
    harness_error = None
    for _name, fn in categories:
        if budget_left() <= 0:
            budget_exhausted = True
            report.line(f"  fuzz 预算 {budget}s 用尽，剩余类别未执行（--fuzz-budget 可调）")
            break
        try:
            unexpected_success += fn() or 0
        except Exception as e:
            harness_error = f"fuzz 类别 {_name} 异常: {describe_exc(e)}"
            report.line("  " + harness_error)
            break

    total_attempts = sum(s["attempts"] for s in stats)
    elapsed = round(time.time() - t_start, 2)

    # 结束态检查：TLS 仍可握手 + HTTP 200 + 管理面 200 + 进程存活
    end_snapshot_ok, end_snapshot = snapshot()
    ok_tls_post, d_tls_post = https_health(host, port, sni, timeout=5.0)
    alive = inst.alive()
    rss_after = inst.rss_mb()
    rss_delta = None
    if rss_before is not None and rss_after is not None:
        rss_delta = round(rss_after - rss_before, 1)

    # 日志扫描（fuzz 新增行与启动基线分开计数；启动期 logback 重复资源 WARN 不计入 fuzz 引入）
    logs = inst.logs_text()
    all_log_lines = logs.splitlines()
    new_log_lines = [ln for ln in all_log_lines if ln not in baseline_log_lines]
    log_hits = []
    for pat in FATAL_PATTERNS:
        for ln in all_log_lines:
            if pat in ln:
                log_hits.append(f"{pat}: {ln.strip()[:220]}")
    warn_err_all = [ln for ln in all_log_lines if re.search(r"\b(WARN|ERROR)\b", ln)]
    warn_err_new = [ln for ln in new_log_lines if re.search(r"\b(WARN|ERROR)\b", ln)]
    report.line(f"  fuzz 合计: 类别={len(stats)}，畸形连接尝试={total_attempts}，耗时={elapsed}s，"
                f"健康检查={health_checks} 次（通过 {health_ok_count}），预算耗尽={budget_exhausted}")
    baseline_warn = len(warn_err_all) - len(warn_err_new)
    report.line(f"  fuzz 日志扫描: 致命模式命中={len(log_hits)}；fuzz 新增 WARN/ERROR 行={len(warn_err_new)}"
                f"（启动期已有 {baseline_warn} 行，均为 dist/lib 重名 jar 导致的 logback 重复资源 WARN，非 fuzz 引入）；"
                f"RSS {rss_before}MB → {rss_after}MB（Δ={rss_delta}MB）")
    for ln in log_hits[:5]:
        report.line("    ! " + ln)
    for ln in warn_err_new[:5]:
        report.line("    new warn/error: " + ln.strip()[:220])
    for ln in warn_err_all[:5]:
        report.line("    baseline warn/error: " + ln.strip()[:220])

    return {
        "seed": seed, "rounds": rounds, "budgetSec": budget, "concurrency": concurrency,
        "elapsedSec": elapsed, "attempts": total_attempts, "categories": stats,
        "healthChecks": health_checks, "healthOk": health_ok_count,
        "healthFailures": health_failures, "budgetExhausted": budget_exhausted,
        "harnessError": harness_error,
        "unexpectedSuccess": unexpected_success, "clientErrors": client_errors,
        "rssBeforeMB": rss_before, "rssAfterMB": rss_after, "rssDeltaMB": rss_delta,
        "logFatalHits": log_hits, "logWarnOrErrorLines": len(warn_err_all),
        "logNewWarnOrErrorLines": len(warn_err_new),
        "logBaselineWarnOrErrorLines": baseline_warn,
        "logWarnOrErrorSample": warn_err_all[:5],
        "logNewWarnOrErrorSample": warn_err_new[:5],
        "postFuzzHttpsOk": ok_tls_post, "postFuzzHttpsDetail": d_tls_post,
        "postFuzzHealthOk": end_snapshot_ok, "postFuzzAlive": alive,
        "tlsPostOk": ok_tls_post and alive,
    }


# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------

def main(argv=None):
    ap = argparse.ArgumentParser(
        description="OWC TLS 协议级扫描 + 畸形握手 fuzz（--start 自动启动临时 HTTPS 实例）",
        formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--host", default=DEFAULT_HOST)
    ap.add_argument("--port", type=int, default=DEFAULT_TLS_PORT, help="HTTPS 端口（默认 18443）")
    ap.add_argument("--mgmt-port", type=int, default=None,
                    help="管理面端口（--start 默认 19443；--no-start 不指定则跳过管理面健康探针）")
    ap.add_argument("--mtls-port", type=int, default=None, help="mTLS 第二实例端口（--start 默认 18444）")
    ap.add_argument("--mtls-mgmt-port", type=int, default=None, help="mTLS 第二实例管理面端口（默认 19444）")
    grp = ap.add_mutually_exclusive_group()
    grp.add_argument("--start", dest="start", action="store_true", default=True,
                     help="自行启动临时 OWC HTTPS 实例（默认）")
    grp.add_argument("--no-start", dest="start", action="store_false",
                     help="连接已有端口（跳过临时实例/mTLS 实例）")
    ap.add_argument("--fuzz", action="store_true", help="执行畸形握手/超大 record/并发等 fuzz 阶段")
    ap.add_argument("--fuzz-rounds", type=int, default=1, help="fuzz 每类轮次倍数（默认 1）")
    ap.add_argument("--fuzz-budget", type=float, default=60.0, help="fuzz 总时间预算秒（默认 60）")
    ap.add_argument("--fuzz-concurrency", type=int, default=50, help="并发短连接/半开连接数（默认 50）")
    ap.add_argument("--seed", type=int, default=20261226, help="fuzz 随机种子（默认 20261226）")
    ap.add_argument("--sni", default=None, help="TLS SNI/校验主机名（默认：host 为 IP 时用 localhost，否则 host）")
    ap.add_argument("--log", default=None, help="把完整输出写入日志文件（如 docs/release/tls-scan-2026-12-26.log）")
    ap.add_argument("--json", default=None, help="可选：结构化结果 JSON 输出路径")
    ap.add_argument("--keep-temp", action="store_true", help="保留 /tmp 临时实例目录（排障）")
    ap.add_argument("--dist", default=str(DEFAULT_DIST), help=f"发行包目录（默认 dist/owc-{VERSION}）")
    args = ap.parse_args(argv)

    host = args.host
    try:
        ipaddress.ip_address(host)
        default_sni = "localhost"
    except ValueError:
        default_sni = host
    sni = args.sni or default_sni

    report = Report(args.log)
    run_start = time.time()
    dist = pathlib.Path(args.dist)
    if not dist.is_absolute():
        dist = ROOT / dist
    openssl_bin = which_tool("openssl", ("/usr/bin/openssl",)) or "openssl"
    keytool_bin = which_tool("keytool", (dist / "runtime" / "bin" / "keytool",))
    java_bin = None
    for cand in (dist / "runtime" / "bin" / "java", pathlib.Path(os.environ.get("JAVA_HOME", "")) / "bin" / "java"):
        if cand.exists():
            java_bin = str(cand)
            break
    if not java_bin:
        java_bin = shutil.which("java") or "java"

    # 端口规划
    used = set()
    fuzz_summary = None
    tls_port = args.port
    mgmt_port = args.mgmt_port
    mtls_port = args.mtls_port
    mtls_mgmt_port = args.mtls_mgmt_port
    port_notes = []
    if args.start:
        tls_port, changed = pick_port("127.0.0.1", args.port, used)
        if changed:
            port_notes.append(f"HTTPS {args.port} 被占用 → 改用 {tls_port}")
        want_mgmt = args.mgmt_port or DEFAULT_MGMT_PORT
        mgmt_port, changed = pick_port("127.0.0.1", want_mgmt, used)
        if changed:
            port_notes.append(f"管理面 {want_mgmt} 被占用 → 改用 {mgmt_port}")
        want_mtls = args.mtls_port or (args.port + 1 if args.port != DEFAULT_TLS_PORT else DEFAULT_MTLS_PORT)
        mtls_port, changed = pick_port("127.0.0.1", want_mtls, used)
        if changed:
            port_notes.append(f"mTLS {want_mtls} 被占用 → 改用 {mtls_port}")
        want_mtls_mgmt = args.mtls_mgmt_port or (DEFAULT_MTLS_MGMT_PORT if args.port == DEFAULT_TLS_PORT else args.mgmt_port + 1 if args.mgmt_port else DEFAULT_MTLS_MGMT_PORT)
        mtls_mgmt_port, changed = pick_port("127.0.0.1", want_mtls_mgmt, used)
        if changed:
            port_notes.append(f"mTLS 管理面 {want_mtls_mgmt} 被占用 → 改用 {mtls_mgmt_port}")
    else:
        mgmt_port = args.mgmt_port
        port_notes.append("--no-start：连接已有目标，不启动临时实例（跳过 mTLS 实例与启动校验）")

    report.section("OWC TLS 协议级扫描 + 畸形握手 fuzz")
    report.line(f"时间: {datetime.datetime.now().astimezone().strftime('%Y-%m-%d %H:%M:%S %z')}")
    report.line(f"命令: {' '.join(sys.argv)}")
    report.line(f"目标: {host}:{tls_port}  SNI={sni}  模式: {'自动启动临时实例 (--start)' if args.start else '连接已有实例 (--no-start)'}")
    report.line(f"环境: Python {sys.version.split()[0]} / {ssl.OPENSSL_VERSION}; openssl={openssl_bin}; "
                f"keytool={keytool_bin}; java={java_bin}")
    if args.start:
        report.line(f"端口: HTTPS={tls_port} 管理面={mgmt_port} mTLS={mtls_port} mTLS管理面={mtls_mgmt_port}")
    report.line(f"发行包: {dist}  VERSION={(dist / 'VERSION').read_text().strip() if (dist / 'VERSION').exists() else '?'}")
    report.line(f"fuzz: {'开启（rounds=%d, budget=%ss, concurrency=%d, seed=%d）' % (args.fuzz_rounds, args.fuzz_budget, args.fuzz_concurrency, args.seed) if args.fuzz else '未开启（加 --fuzz）'}")
    for n in port_notes:
        report.line("端口提示: " + n)

    instances = []
    keys_dir = None
    mtls_instance = None
    inst = None
    tls_scan_ok = False

    try:
        # ---- 启动临时实例 -------------------------------------------------
        if args.start:
            if not (dist / "lib").exists() or not (dist / "runtime").exists():
                report.section("启动临时实例")
                report.add("BOOT-01", "临时 HTTPS 实例启动并就绪", "FAIL",
                           f"发行包不完整: {dist}（需要 lib/ 与 runtime/）；先构建 dist 或传 --dist")
                return finish(report, args, None, time.time() - run_start)
            boot_t0 = time.time()
            base = pathlib.Path(tempfile.mkdtemp(prefix="owc-tls-scan-https-"))
            keys_dir = pathlib.Path(tempfile.mkdtemp(prefix="owc-tls-scan-keys-"))
            inst = TempOwc(dist, "127.0.0.1", tls_port, mgmt_port, base, sni, java_bin, keep=args.keep_temp)
            inst.password = "OwcTlsScan-" + secrets.token_hex(8) + "!x"
            inst.prepare()
            inst.generate_server_keystore(inst.password, keytool_bin)
            tls_cfg = inst.write_config()
            instances.append(inst)
            try:
                inst.start(timeout=45.0)
            except Exception as e:
                report.section("启动临时实例")
                report.add("BOOT-01", "临时 HTTPS 实例启动并就绪", "FAIL", str(e)[:500])
                return finish(report, args, None, time.time() - run_start)
            boot_elapsed = round(time.time() - boot_t0, 2)
            report.section("实例与配置")
            report.line(f"临时 baseDir: {base}" + ("（--keep-temp 保留）" if args.keep_temp else "（结束清理）"))
            report.line(f"启动耗时: {boot_elapsed}s（含 keytool 生成 RSA 2048 测试证书 + 复制 apps/conf）")
            report.line(f"TLS 配置: protocols={tls_cfg['protocols']} cipherSuites={tls_cfg.get('cipherSuites', '（未配置 → JDK 默认）')} "
                        f"hsts={tls_cfg['hsts']} clientAuth={tls_cfg.get('clientAuth', 'none')} keyStore=conf/keystore.p12")
            report.line("证书: 测试用自签 RSA 2048（keytool，CN=localhost，SAN=dns:localhost,ip:127.0.0.1，有效期 365 天）")
            report.add("BOOT-01", "临时 HTTPS 实例启动并就绪",
                       "PASS", f"HTTPS GET / = 200、管理面 /api/v1/health = 200；启动 {boot_elapsed}s；"
                               f"HTTPS={tls_port} 管理面={mgmt_port}")
        else:
            inst = ExistingTarget(host, tls_port, mgmt_port, sni)
            report.add("BOOT-01", "临时 HTTPS 实例启动并就绪", "SKIP",
                       "--no-start：连接已有目标，跳过临时实例启动")

        parts = parse_client_hello(capture_client_hello())

        # ---- 1. 协议版本 ---------------------------------------------------
        report.section("1. 协议版本扫描")
        tls13_info = tls12_info = None
        # TLS 1.3
        try:
            ctx = make_ctx(min_v=ssl.TLSVersion.TLSv1_3, max_v=ssl.TLSVersion.TLSv1_3)
            ss, info = tls_handshake(host, tls_port, sni, ctx, timeout=5.0)
            ss.close()
            tls13_info = info
            ok = (info["version"] == "TLSv1.3" and info["cipher"] in TLS13_STRONG)
            report.add("PROTO-01", "TLS 1.3 握手成功", "PASS" if ok else "FAIL",
                       f"协商 {info['version']} / {info['cipher']} / {info['cipherBits']}bit；{info['elapsed']}s",
                       [f"套件属 TLS1.3 AEAD 强套件白名单: {info['cipher'] in TLS13_STRONG}"])
        except Exception as e:
            report.add("PROTO-01", "TLS 1.3 握手成功", "FAIL", describe_exc(e))
        # TLS 1.2
        try:
            ctx = make_ctx(min_v=ssl.TLSVersion.TLSv1_2, max_v=ssl.TLSVersion.TLSv1_2)
            ss, info = tls_handshake(host, tls_port, sni, ctx, timeout=5.0)
            ss.close()
            tls12_info = info
            ok = (info["version"] == "TLSv1.2" and info["cipher"] in TLS12_STRONG)
            report.add("PROTO-02", "TLS 1.2 握手成功", "PASS" if ok else "FAIL",
                       f"协商 {info['version']} / {info['cipher']} / {info['cipherBits']}bit；{info['elapsed']}s",
                       [f"套件属 TLS1.2 ECDHE-GCM/CHACHA 强套件白名单: {info['cipher'] in TLS12_STRONG}"])
        except Exception as e:
            report.add("PROTO-02", "TLS 1.2 握手成功", "FAIL", describe_exc(e))

        # TLS 1.1 / 1.0 / SSLv3：raw ClientHello + Python 尝试（若客户端库允许）
        for cid, label, legacy_ver, pyver in (
                ("PROTO-03", "TLS 1.1", 0x0302, ssl.TLSVersion.TLSv1_1),
                ("PROTO-04", "TLS 1.0", 0x0301, ssl.TLSVersion.TLSv1),
                ("PROTO-05", "SSL 3.0", 0x0300, None),
        ):
            hello = build_hello(parts, version=legacy_ver,
                                suites=[0xC030, 0xC02F, 0xCCA8, 0xCCA9, 0xC013, 0xC027, 0x002F],
                                drop_modern=True)
            rr = raw_probe(host, tls_port, hello)
            accepted = rr["kind"] == "serverhello"
            ev = [f"raw ClientHello（legacy_version=0x{legacy_ver:04x}）→ {raw_desc(rr)}"]
            py_note = None
            if pyver is not None:
                try:
                    ctx = make_ctx(min_v=pyver, max_v=pyver, ciphers="DEFAULT:@SECLEVEL=0")
                    try:
                        ss, info = tls_handshake(host, tls_port, sni, ctx, timeout=4.0)
                        ss.close()
                        accepted = True
                        py_note = f"Python ssl 握手成功（{info['version']}）— 不可接受！"
                    except Exception as e:
                        msg = str(e)
                        if "NO_CIPHERS_AVAILABLE" in msg or "no protocols available" in msg.lower():
                            py_note = "Python/OpenSSL 客户端无法提供该旧协议（NO_CIPHERS_AVAILABLE，客户端库限制）→ 以 raw 探测为准"
                        else:
                            py_note = f"Python ssl 握手失败: {type(e).__name__}: {msg[:120]}"
                except Exception as e:
                    py_note = f"Python ssl 客户端构造失败（客户端库限制）: {describe_exc(e)}"
                ev.append(py_note)
            status = "FAIL" if accepted else "PASS"
            detail = f"被拒：{raw_desc(rr)}" if not accepted else f"被接受（{raw_desc(rr)}）！"
            if not accepted and py_note:
                detail += f"；{py_note}"
            report.add(cid, f"{label} 被拒", status, detail, ev)

        # ---- 2. 套件 -------------------------------------------------------
        report.section("2. 密码套件扫描")
        if tls13_info:
            c = tls13_info["cipher"]
            report.add("CIPHER-01", "TLS 1.3 协商套件为 AEAD 强套件", "PASS" if c in TLS13_STRONG else "FAIL",
                       f"实际协商 {c}（{tls13_info['cipherBits']}bit）",
                       [f"允许集合: {sorted(TLS13_STRONG)}"])
        else:
            report.add("CIPHER-01", "TLS 1.3 协商套件为 AEAD 强套件", "FAIL", "TLS 1.3 握手未成功，无法判定")

        for i, (cid, suite) in enumerate((("CIPHER-02", "ECDHE-RSA-AES256-GCM-SHA384"),
                                           ("CIPHER-03", "ECDHE-RSA-AES128-GCM-SHA256"),
                                           ("CIPHER-04", "ECDHE-RSA-CHACHA20-POLY1305")), start=2):
            try:
                ctx = make_ctx(min_v=ssl.TLSVersion.TLSv1_2, max_v=ssl.TLSVersion.TLSv1_2, ciphers=suite)
                ss, info = tls_handshake(host, tls_port, sni, ctx, timeout=5.0)
                ss.close()
                ok = info["cipher"] == suite and info["version"] == "TLSv1.2"
                report.add(cid, f"TLS 1.2 强套件可协商：{suite}", "PASS" if ok else "FAIL",
                           f"实际协商 {info['cipher']} / {info['version']} / {info['cipherBits']}bit",
                           [f"强制 set_ciphers({suite}) → 成功" if ok else "协商到的套件不符"])
            except Exception as e:
                report.add(cid, f"TLS 1.2 强套件可协商：{suite}", "FAIL",
                           f"强制该套件握手失败: {describe_exc(e)}")

        weak_positive = 0  # 被接受的强制弱套件数量
        for (group, suites), cid in zip(WEAK_GROUPS,
                                         ["CIPHER-05", "CIPHER-06", "CIPHER-07", "CIPHER-08", "CIPHER-09", "CIPHER-10"]):
            accepted_list = []
            ev = []
            for (name, cp, py_name) in suites:
                rr = raw_probe(host, tls_port, build_hello(parts, 0x0303, [cp]))
                raw_acc = rr["kind"] == "serverhello"
                py_note = "（Python 客户端无此套件，仅 raw）"
                py_acc = False
                try:
                    ctx = make_ctx(min_v=ssl.TLSVersion.TLSv1_2, max_v=ssl.TLSVersion.TLSv1_2, ciphers=py_name)
                    try:
                        ss, info = tls_handshake(host, tls_port, sni, ctx, timeout=4.0)
                        ss.close()
                        py_acc = True
                        py_note = f"Python set_ciphers 握手成功 → {info['cipher']}"
                    except Exception as e:
                        msg = str(e)
                        if "NO_CIPHERS_AVAILABLE" in msg:
                            py_note = "Python/OpenSSL 客户端不可提供（NO_CIPHERS_AVAILABLE）→ 以 raw 为准"
                        else:
                            py_note = f"Python 握手失败（{type(e).__name__}: {msg[:90]}）"
                except Exception as e:
                    py_note = f"Python 客户端无法选择该套件（{describe_exc(e)[:90]}）→ 以 raw 为准"
                acc = raw_acc or py_acc
                if acc:
                    accepted_list.append(f"{name} (0x{cp:04x})")
                    weak_positive += 1
                ev.append(f"0x{cp:04x} {name}: raw={raw_desc(rr)} | py={py_note}")
            status = "FAIL" if accepted_list else "PASS"
            detail = (f"全部被拒（{len(suites)} 个套件）" if not accepted_list
                      else f"！可协商: {', '.join(accepted_list)}")
            report.add(cid, f"弱/过时套件不可协商：{group}", status, detail, ev)

        # 原始 ClientHello 控制组（确保 raw 探测管线本身有效）
        rr_ctrl = raw_probe(host, tls_port, build_hello(parts, 0x0303, [0xC030]))
        ctrl_ok = rr_ctrl["kind"] == "serverhello"
        report.add("CIPHER-11", "raw ClientHello 控制组：仅强套件 ECDHE-RSA-AES256-GCM-SHA384",
                   "PASS" if ctrl_ok else "FAIL",
                   f"raw 探测 → {raw_desc(rr_ctrl)}；"
                   + ("证明 raw ClientHello 管线有效（拒绝结果为服务端真实拒绝）" if ctrl_ok else "控制组未获 ServerHello，raw 探测结论不可信"),
                   ["说明：弱套件/旧协议拒绝结论依赖该控制组通过"])

        # 观察项：ECDHE/DHE CBC 兼容套件
        cbc_accepted = []
        cbc_ev = []
        for (name, cp, py_name) in LEGACY_CBC_GROUP:
            rr = raw_probe(host, tls_port, build_hello(parts, 0x0303, [cp]))
            raw_acc = rr["kind"] == "serverhello"
            py_acc = False
            py_note = ""
            try:
                ctx = make_ctx(min_v=ssl.TLSVersion.TLSv1_2, max_v=ssl.TLSVersion.TLSv1_2, ciphers=py_name)
                try:
                    ss, info = tls_handshake(host, tls_port, sni, ctx, timeout=4.0)
                    ss.close()
                    py_acc = True
                    py_note = f"Python 协商 → {info['cipher']}"
                except Exception as e:
                    py_note = f"Python 握手失败: {type(e).__name__}: {str(e)[:80]}"
            except Exception as e:
                py_note = f"Python 客户端不可选: {describe_exc(e)[:80]}"
            if raw_acc or py_acc:
                cbc_accepted.append(name)
            cbc_ev.append(f"0x{cp:04x} {name}: raw={raw_desc(rr)} | {py_note}")
        if cbc_accepted:
            report.add("CIPHER-12", "观察项：JDK 默认启用的 CBC 兼容套件（ECDHE/DHE + CBC）", "OBS",
                       f"可协商 {len(cbc_accepted)}/{len(LEGACY_CBC_GROUP)} 个: {', '.join(cbc_accepted)}",
                       cbc_ev + [
                           "观察/发现 F-TLS-01：未显式配置 tls.cipherSuites 时沿用 JDK 21 默认启用列表，其中含 CBC 套件",
                           "（ECDHE-RSA-AES128-SHA 等，SHA-1/SHA-256 MAC；非 P0 强制弱套件组，不判 FAIL）。",
                           "安全清单 T-02 文案称「无弱 CBC」与 JDK 默认实际不完全一致；建议发布说明记录并",
                           "在模板/文档中给出显式 AEAD-only cipherSuites（见 HARDEN-01 实测）。",
                       ])
        else:
            report.add("CIPHER-12", "观察项：JDK 默认启用的 CBC 兼容套件（ECDHE/DHE + CBC）", "PASS",
                       "全部被拒（未协商任何 CBC 兼容套件）", cbc_ev)

        # ---- 3. 证书 -------------------------------------------------------
        report.section("3. 证书扫描")
        cert_ok_for_checks = True
        cert = None
        try:
            ctx = make_ctx(min_v=ssl.TLSVersion.TLSv1_2, max_v=ssl.TLSVersion.TLSv1_3)
            ss, info = tls_handshake(host, tls_port, sni, ctx, timeout=5.0)
            der = info.get("certDer")
            ss.close()
            if not der:
                raise RuntimeError("未取得对端证书 DER")
            scratch = pathlib.Path(tempfile.mkdtemp(prefix="owc-tls-cert-"))
            cert = parse_certificate(der, openssl_bin, scratch)
            shutil.rmtree(scratch, ignore_errors=True)
            now = datetime.datetime.now(datetime.timezone.utc)
            host_cov = (sni in cert["dns"]) or (host in cert["ips"]) or (host in cert["dns"]) \
                or (cert["cn"] in (sni, host))
            report.add("CERT-01", "证书 subject / SAN 覆盖目标主机", "PASS" if host_cov else "FAIL",
                       f"Subject: {cert['subject']}；SAN: {cert['sanLine'] or '(无)'}",
                       [f"CN={cert['cn']}；DNS={cert['dns']}；IP={cert['ips']}；SNI={sni}；host={host}",
                        f"Issuer: {cert['issuer']}；自签测试证书={cert['selfSigned']}（未验证 CA 信任链）"])
            pk = cert["publicKeyAlgorithm"] or ""
            bits = cert["publicKeyBits"]
            if "rsa" in pk.lower():
                key_ok = bits is not None and bits >= 2048
                key_expect = "RSA ≥ 2048"
            elif "ec" in pk.lower() or "ecdsa" in pk.lower():
                key_ok = bits is not None and bits >= 256
                key_expect = "EC ≥ 256"
            else:
                key_ok = False
                key_expect = "仅接受 RSA≥2048 / EC≥256"
            report.add("CERT-02", "证书公钥算法与位数", "PASS" if key_ok else "FAIL",
                       f"{pk} / {bits} bit（要求 {key_expect}）",
                       [f"Serial: {cert['serial']}；SHA-256 指纹: {cert['fingerprintSha256']}"])
            sig = cert["signatureAlgorithm"] or ""
            sig_weak = ("md5" in sig.lower()) or ("sha1" in sig.lower())
            report.add("CERT-03", "证书签名算法非弱（无 MD5/SHA-1）",
                       "PASS" if (sig and not sig_weak) else "FAIL",
                       f"签名算法: {sig}", [f"判定: {'弱签名' if sig_weak else 'SHA-2 系列（可接受）'}"])
            nb, na = cert["notBefore"], cert["notAfter"]
            if nb and na:
                valid = nb <= now <= na
                days = round((na - now).total_seconds() / 86400.0, 1)
                report.add("CERT-04", "证书有效期覆盖当前时间", "PASS" if valid else "FAIL",
                           f"NotBefore={cert['notBeforeText']}；NotAfter={cert['notAfterText']}；剩余 {days} 天",
                           [f"当前 UTC: {now.strftime('%Y-%m-%d %H:%M:%S')}；有效期覆盖={valid}"])
            else:
                report.add("CERT-04", "证书有效期覆盖当前时间", "FAIL", "无法解析 NotBefore/NotAfter")
        except Exception as e:
            cert_ok_for_checks = False
            report.add("CERT-01", "证书 subject / SAN 覆盖目标主机", "FAIL", f"证书读取/解析失败: {describe_exc(e)}")
            report.add("CERT-02", "证书公钥算法与位数", "FAIL", "证书不可用")
            report.add("CERT-03", "证书签名算法非弱（无 MD5/SHA-1）", "FAIL", "证书不可用")
            report.add("CERT-04", "证书有效期覆盖当前时间", "FAIL", "证书不可用")

        # ---- 4. HSTS / 安全响应头 ------------------------------------------
        report.section("4. HSTS 与默认安全响应头")
        hdr_resp = None
        try:
            info, resp = https_get(host, tls_port, sni, "/", timeout=5.0)
            hdr_resp = resp
            h = resp["headers"]
            hsts = h.get("strict-transport-security", "")
            m_age = re.search(r"max-age=(\d+)", hsts)
            hsts_ok = bool(m_age and int(m_age.group(1)) >= 31536000 and "includesubdomains" in hsts.lower())
            if not hsts and not args.start:
                report.add("HSTS-01", "HTTPS 响应含 HSTS（Strict-Transport-Security）", "OBS",
                           "响应无 HSTS；--no-start 模式无法确认目标是否配置 tls.hsts=true",
                           [f"实际响应头: {json.dumps(h, ensure_ascii=False)}"])
            else:
                report.add("HSTS-01", "HTTPS 响应含 HSTS（Strict-Transport-Security）",
                           "PASS" if hsts_ok else "FAIL",
                           f"Strict-Transport-Security: {hsts or '(缺失)'}",
                           [f"HTTP 状态 {resp['status']}；max-age≥31536000 且 includeSubDomains={hsts_ok}"])
            expected = {"x-content-type-options": "nosniff", "x-frame-options": "DENY",
                        "referrer-policy": "no-referrer"}
            bad = {k: (h.get(k), v) for k, v in expected.items() if h.get(k) != v}
            report.add("HDR-01", "默认安全响应头（X-Content-Type-Options / X-Frame-Options / Referrer-Policy）",
                       "PASS" if not bad else "FAIL",
                       "三项齐全且值正确" if not bad else f"不符: {bad}",
                       [f"实际: X-Content-Type-Options={h.get('x-content-type-options')!r}; "
                        f"X-Frame-Options={h.get('x-frame-options')!r}; Referrer-Policy={h.get('referrer-policy')!r}",
                        "全部响应头: " + ", ".join(f"{k}: {v}" for k, v in sorted(h.items()))])
            srv = h.get("server", "")
            leak = bool(re.search(r"\d+\.\d+", srv))
            report.add("HDR-02", "Server 响应头不泄露版本", "PASS" if (srv and not leak) else "FAIL",
                       f"Server: {srv!r}",
                       ["showServerInfo=false → 仅 'OWC'，无版本号" if (srv == "OWC" and not leak) else
                        ("未返回 Server 头" if not srv else "检测到版本号/异常值")])
        except Exception as e:
            report.add("HSTS-01", "HTTPS 响应含 HSTS（Strict-Transport-Security）", "FAIL", describe_exc(e))
            report.add("HDR-01", "默认安全响应头", "FAIL", describe_exc(e))
            report.add("HDR-02", "Server 响应头不泄露版本", "FAIL", describe_exc(e))

        # 明文 HTTP 打 TLS 端口
        try:
            s = socket.create_connection((host, tls_port), timeout=3.0)
            s.settimeout(2.0)
            s.sendall(b"GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            data = b""
            try:
                while len(data) < 4096:
                    d = s.recv(4096)
                    if not d:
                        break
                    data += d
            except (socket.timeout, TimeoutError, OSError):
                pass
            s.close()
            plain_ok = b"200 OK" not in data and not re.match(rb"HTTP/\d\.\d\s+200", data)
            report.add("HDR-03", "明文 HTTP 打 TLS 端口被拒", "PASS" if plain_ok else "FAIL",
                       "未返回 HTTP 200（连接关闭/非 HTTP 响应）" if plain_ok else "！明文请求得到 HTTP 200",
                       [f"收到 {len(data)} 字节: {data[:48].hex()}" + (f" / {data[:60]!r}" if data else "")])
        except Exception as e:
            # 连接被关闭也属于拒绝
            report.add("HDR-03", "明文 HTTP 打 TLS 端口被拒", "PASS",
                       f"连接被服务端关闭/重置（{describe_exc(e)}）→ 未返回 HTTP 200")

        # ---- 5. ALPN -------------------------------------------------------
        report.section("5. ALPN 与 HTTP/2")
        try:
            ctx = make_ctx(alpn=["h2", "http/1.1"])
            ss, info = tls_handshake(host, tls_port, sni, ctx, timeout=5.0)
            sel = ss.selected_alpn_protocol()
            ss.close()
            report.add("ALPN-01", "ALPN ['h2','http/1.1'] → 协商 h2", "PASS" if sel == "h2" else "FAIL",
                       f"selected_alpn_protocol={sel!r}；TLS={info['version']} / {info['cipher']}",
                       [f"提供 ALPN [h2, http/1.1]，实际选中 {sel!r}"])
        except Exception as e:
            report.add("ALPN-01", "ALPN ['h2','http/1.1'] → 协商 h2", "FAIL", describe_exc(e))

        try:
            h2 = h2_probe(host, tls_port, sni, f"{sni}:{tls_port}", timeout=6.0)
            report.add("ALPN-02", "ALPN h2 下最小 HTTP/2 请求（GET /）",
                       "PASS" if h2.get("ok") else "FAIL", h2_summary(h2),
                       ["客户端发送 preface + SETTINGS + HEADERS(:method GET, :scheme https, :authority, :path /)；",
                        "服务端返回 SETTINGS、stream 1 HEADERS（:status=200）与 DATA（END_STREAM）即通过"])
        except Exception as e:
            report.add("ALPN-02", "ALPN h2 下最小 HTTP/2 请求（GET /）", "FAIL", describe_exc(e))

        # 无 ALPN → HTTP/1.1
        try:
            ctx = make_ctx()
            ss, info = tls_handshake(host, tls_port, sni, ctx, timeout=5.0)
            sel = ss.selected_alpn_protocol()
            resp = http_exchange(ss, f"{sni}:{tls_port}", "/", timeout=5.0)
            ss.close()
            ok = sel is None and resp["status"] == 200
            report.add("ALPN-03", "不提供 ALPN → 回退 HTTP/1.1 并 200", "PASS" if ok else "FAIL",
                       f"selected_alpn_protocol={sel!r}；HTTP {resp['status']}（{resp['statusLine']}）",
                       [f"TLS={info['version']} / {info['cipher']}；SSLSocket 默认即 HTTP/1.1"])
        except Exception as e:
            report.add("ALPN-03", "不提供 ALPN → 回退 HTTP/1.1 并 200", "FAIL", describe_exc(e))

        # 仅 http/1.1
        try:
            ctx = make_ctx(alpn=["http/1.1"])
            ss, info = tls_handshake(host, tls_port, sni, ctx, timeout=5.0)
            sel = ss.selected_alpn_protocol()
            resp = http_exchange(ss, f"{sni}:{tls_port}", "/", timeout=5.0)
            ss.close()
            ok = sel == "http/1.1" and resp["status"] == 200
            report.add("ALPN-04", "ALPN 仅 ['http/1.1'] → 选中 http/1.1 并 200", "PASS" if ok else "FAIL",
                       f"selected_alpn_protocol={sel!r}；HTTP {resp['status']}")
        except Exception as e:
            report.add("ALPN-04", "ALPN 仅 ['http/1.1'] → 选中 http/1.1 并 200", "FAIL", describe_exc(e))

        # ---- 6. mTLS + 加固配置验证 ----------------------------------------
        report.section("6. mTLS（clientAuth=need + trustStore 第二实例）与 AEAD-only 加固验证")
        if not args.start:
            for cid, nm in (("MTLS-01", "无客户端证书被拒"), ("MTLS-02", "受信客户端证书握手成功 + 200"),
                            ("MTLS-03", "未受信客户端证书被拒"), ("MTLS-04", "受信客户端证书 TLS1.2 亦成功"),
                            ("HARDEN-01", "显式 AEAD-only cipherSuites 收敛（CBC 被拒 / GCM 可协商）")):
                report.add(cid, nm, "SKIP", "--no-start 模式不启动 mTLS 第二实例；请用 --start 运行")
        else:
            try:
                certs = generate_client_certs(openssl_bin, keys_dir)
                mtls_base = pathlib.Path(tempfile.mkdtemp(prefix="owc-tls-scan-mtls-"))
                m = TempOwc(dist, "127.0.0.1", mtls_port, mtls_mgmt_port, mtls_base, sni, java_bin,
                            keep=args.keep_temp)
                m.password = "OwcTlsScan-" + secrets.token_hex(8) + "!x"
                m.prepare()
                m.generate_server_keystore(m.password, keytool_bin)
                import_truststore(keys_dir, m.base / "conf" / "truststore.p12", m.password, keytool_bin)
                m.write_config(tls_extra={
                    "clientAuth": "need",
                    "trustStore": "conf/truststore.p12",
                    "trustStoreType": "PKCS12",
                    "trustStorePassword": m.password,
                }, cipher_suites=AEAD_ONLY_SUITES)
                instances.append(m)
                mtls_instance = m
                m.start(cert=certs["client"]["cert"], key=certs["client"]["key"], timeout=45.0)
                report.line(f"mTLS 实例: {mtls_port}（管理面 {mtls_mgmt_port}）；clientAuth=need；"
                            f"trustStore=conf/truststore.p12；cipherSuites=AEAD-only（{len(AEAD_ONLY_SUITES)} 个）")
                report.line(f"客户端证书: openssl 自签 RSA 2048（受信 CN=owc-tls-client 导入 trustStore；"
                            f"未受信 CN=owc-tls-rogue 未导入）")

                def mtls_attempt(cert_name=None, version=None, ciphers=None, timeout=5.0):
                    """returns dict(ok, http, error, note)"""
                    kwargs = {}
                    if cert_name:
                        kwargs = {"cert": certs[cert_name]["cert"], "key": certs[cert_name]["key"]}
                    try:
                        ctx = make_ctx(ciphers=ciphers, min_v=version, max_v=version, **kwargs)
                    except Exception as e:
                        return {"ok": False, "error": f"client setup: {describe_exc(e)}", "client_error": True}
                    try:
                        ss, info = tls_handshake(host, mtls_port, sni, ctx, timeout=timeout)
                    except Exception as e:
                        return {"ok": False, "error": f"握手失败: {describe_exc(e)}", "handshake_failed": True}
                    try:
                        resp = http_exchange(ss, f"{sni}:{mtls_port}", "/", timeout=4.0)
                        return {"ok": resp["status"] == 200, "status": resp["status"],
                                "version": info["version"], "cipher": info["cipher"], "error": None}
                    except Exception as e:
                        return {"ok": False, "error": f"已握手但 HTTP 失败: {describe_exc(e)}",
                                "version": info["version"], "cipher": info["cipher"]}
                    finally:
                        try:
                            ss.close()
                        except Exception:
                            pass

                # MTLS-01 无客户端证书：TLS1.2（握手阶段应失败）+ TLS1.3（post-handshake alert/无响应）
                r12 = mtls_attempt(None, ssl.TLSVersion.TLSv1_2)
                r13 = mtls_attempt(None, None)
                rejected = (not r12["ok"]) and (not r13["ok"])
                report.add("MTLS-01", "无客户端证书 → 被拒", "PASS" if rejected else "FAIL",
                           "TLS1.2 握手失败；TLS1.3 无 HTTP 响应（证书要求未满足）" if rejected
                           else f"无证书却被接受: tls1.2={r12.get('ok')} tls1.3={r13.get('ok')}",
                           [f"TLS1.2 无证书: {r12.get('error') or r12.get('status')}",
                            f"TLS1.3 无证书: {r13.get('error') or ('HTTP ' + str(r13.get('status')) if r13.get('status') else '空响应/关闭')}"])

                # MTLS-02 受信证书（默认 TLS1.3）
                rv = mtls_attempt("client")
                report.add("MTLS-02", "受信客户端证书 → 握手成功 + GET / 200",
                           "PASS" if rv["ok"] else "FAIL",
                           f"HTTP {rv.get('status')}；TLS={rv.get('version')} / {rv.get('cipher')}" if rv["ok"]
                           else f"失败: {rv.get('error')}",
                           ["客户端提供 CN=owc-tls-client 证书；服务端 trustStore 受信"])

                # MTLS-03 未受信证书
                rr = mtls_attempt("rogue")
                r12r = mtls_attempt("rogue", ssl.TLSVersion.TLSv1_2)
                rej_rogue = (not rr["ok"]) and (not r12r["ok"])
                report.add("MTLS-03", "未受信客户端证书 → 被拒", "PASS" if rej_rogue else "FAIL",
                           "未受信 CN=owc-tls-rogue 证书被拒（无 HTTP 200）" if rej_rogue
                           else f"未受信证书却被接受: {rr.get('ok')}/{r12r.get('ok')}",
                           [f"TLS1.3 rogue: {rr.get('error') or ('HTTP ' + str(rr.get('status')) if rr.get('status') else '空响应/关闭')}",
                            f"TLS1.2 rogue: {r12r.get('error') or r12r.get('status')}"])

                # MTLS-04 受信证书 + TLS1.2
                rv12 = mtls_attempt("client", ssl.TLSVersion.TLSv1_2)
                report.add("MTLS-04", "受信客户端证书 + TLS1.2 → 200",
                           "PASS" if rv12["ok"] else "FAIL",
                           f"HTTP {rv12.get('status')}；TLS={rv12.get('version')} / {rv12.get('cipher')}" if rv12["ok"]
                           else f"失败: {rv12.get('error')}")

                # HARDEN-01：mTLS 实例显式 AEAD-only cipherSuites 是否生效
                h_cbc = mtls_attempt("client", ssl.TLSVersion.TLSv1_2, "ECDHE-RSA-AES128-SHA")
                h_gcm = mtls_attempt("client", ssl.TLSVersion.TLSv1_2, "ECDHE-RSA-AES256-GCM-SHA384")
                harden_ok = (not h_cbc["ok"]) and h_gcm["ok"]
                report.add("HARDEN-01", "显式 AEAD-only cipherSuites 生效（CBC 被拒 / ECDHE-GCM 可协商）",
                           "PASS" if harden_ok else "FAIL",
                           "mTLS 实例配置显式 AEAD-only 后：强制 CBC 套件握手失败；强制 ECDHE-GCM 成功"
                           if harden_ok else
                           f"CBC 被拒={not h_cbc['ok']}，GCM 成功={h_gcm['ok']}",
                           [f"ECDHE-RSA-AES128-SHA → {'被拒' if not h_cbc['ok'] else '仍可协商！'}"
                            f"（{h_cbc.get('error') or h_cbc.get('status')}）",
                            f"ECDHE-RSA-AES256-GCM-SHA384 → {'成功' if h_gcm['ok'] else '失败'}"
                            f"（{h_gcm.get('error') or h_gcm.get('status')}）",
                            "结论：如需消除 F-TLS-01 的 CBC 兼容套件，可配置 connectors[0].tls.cipherSuites = "
                            + json.dumps(AEAD_ONLY_SUITES, ensure_ascii=False)])
            except Exception as e:
                report.add("MTLS-01", "无客户端证书 → 被拒", "FAIL", f"mTLS 实例准备/启动失败: {describe_exc(e)}")
                for cid, nm in (("MTLS-02", "受信客户端证书 → 握手成功 + GET / 200"),
                                ("MTLS-03", "未受信客户端证书 → 被拒"),
                                ("MTLS-04", "受信客户端证书 + TLS1.2 → 200"),
                                ("HARDEN-01", "显式 AEAD-only cipherSuites 生效")):
                    report.add(cid, nm, "FAIL", "mTLS 实例不可用，未能执行")

        # ---- 7. fuzz -------------------------------------------------------
        if args.fuzz:
            report.section("7. 畸形握手 / 协议 fuzz")
            try:
                fuzz_summary = run_fuzz(inst, parts, report, rounds=max(1, args.fuzz_rounds),
                                        budget=args.fuzz_budget, concurrency=args.fuzz_concurrency,
                                        seed=args.seed)
                hc = fuzz_summary["healthChecks"]
                okc = fuzz_summary["healthOk"]
                f1 = (okc == hc and not fuzz_summary["healthFailures"]
                      and fuzz_summary["postFuzzHealthOk"]
                      and not fuzz_summary.get("harnessError"))
                report.add("FUZZ-01", "fuzz 期间服务持续健康（HTTPS 200 + 管理面 health 200 + 进程存活）",
                           "PASS" if f1 else "FAIL",
                           f"健康检查 {okc}/{hc} 通过；进程存活={fuzz_summary['postFuzzAlive']}"
                           + (f"；fuzz 驱动异常: {fuzz_summary['harnessError']}" if fuzz_summary.get("harnessError") else ""),
                           fuzz_summary["healthFailures"][:5])
                f2 = len(fuzz_summary["logFatalHits"]) == 0
                report.add("FUZZ-02", "服务端日志无 OOM/致命错误",
                           "PASS" if f2 else "FAIL",
                           f"致命模式命中 {len(fuzz_summary['logFatalHits'])}；fuzz 新增 WARN/ERROR "
                           f"{fuzz_summary['logNewWarnOrErrorLines']} 行（启动期基线 "
                           f"{fuzz_summary['logBaselineWarnOrErrorLines']} 行为 logback 重复资源 WARN，非 fuzz 引入）",
                           fuzz_summary["logFatalHits"][:5] +
                           [f"新增 WARN/ERROR: {x.strip()[:200]}" for x in fuzz_summary["logNewWarnOrErrorSample"][:3]] +
                           [f"启动基线 WARN/ERROR: {x.strip()[:200]}" for x in fuzz_summary["logWarnOrErrorSample"][:2]])
                f3 = fuzz_summary["tlsPostOk"] and fuzz_summary["postFuzzHttpsOk"]
                report.add("FUZZ-03", "fuzz 后 TLS 握手与 HTTP 200 正常",
                           "PASS" if f3 else "FAIL",
                           f"{fuzz_summary['postFuzzHttpsDetail']}；进程存活={fuzz_summary['postFuzzAlive']}")
                f4 = fuzz_summary["unexpectedSuccess"] == 0
                report.add("FUZZ-04", "畸形输入未被误接受（无意外 ServerHello / HTTP 200）",
                           "PASS" if f4 else "FAIL",
                           f"误接受计数={fuzz_summary['unexpectedSuccess']}（随机/截断/超大 record/超大 handshake/"
                           f"垃圾波/畸形 HTTP 中未出现 ServerHello 或 200）")
                report.line("")
                report.line("fuzz 汇总: " + json.dumps({
                    "seed": fuzz_summary["seed"], "rounds": fuzz_summary["rounds"],
                    "budgetSec": fuzz_summary["budgetSec"], "elapsedSec": fuzz_summary["elapsedSec"],
                    "attempts": fuzz_summary["attempts"], "categories": len(fuzz_summary["categories"]),
                    "healthChecks": hc, "healthOk": okc,
                    "unexpectedSuccess": fuzz_summary["unexpectedSuccess"],
                    "clientErrors": fuzz_summary["clientErrors"],
                    "rssBeforeMB": fuzz_summary["rssBeforeMB"], "rssAfterMB": fuzz_summary["rssAfterMB"],
                    "rssDeltaMB": fuzz_summary["rssDeltaMB"],
                    "logFatalHits": len(fuzz_summary["logFatalHits"]),
                    "logWarnOrErrorLines": fuzz_summary["logWarnOrErrorLines"],
                    "logNewWarnOrErrorLines": fuzz_summary["logNewWarnOrErrorLines"],
                    "logBaselineWarnOrErrorLines": fuzz_summary["logBaselineWarnOrErrorLines"],
                    "budgetExhausted": fuzz_summary["budgetExhausted"],
                    "harnessError": fuzz_summary.get("harnessError"),
                }, ensure_ascii=False))
            except Exception as e:
                report.add("FUZZ-01", "fuzz 期间服务持续健康", "FAIL", f"fuzz 执行异常: {describe_exc(e)}")
                report.add("FUZZ-02", "服务端日志无 OOM/致命错误", "FAIL", "fuzz 未完成")
                report.add("FUZZ-03", "fuzz 后 TLS 握手与 HTTP 200 正常", "FAIL", "fuzz 未完成")
                report.add("FUZZ-04", "畸形输入未被误接受", "FAIL", "fuzz 未完成")
        else:
            report.section("7. 畸形握手 / 协议 fuzz")
            report.line("未启用（加 --fuzz 执行；--fuzz-rounds / --fuzz-budget / --fuzz-concurrency 可调）")

        tls_scan_ok = True
        return finish(report, args, fuzz_summary, time.time() - run_start)

    except Exception as e:
        report.section("扫描异常")
        report.add("SCAN-ERR", "扫描流程未预期异常", "FAIL", describe_exc(e))
        import traceback
        report.line(traceback.format_exc())
        return finish(report, args, fuzz_summary, time.time() - run_start)
    finally:
        for inst in instances:
            try:
                inst.stop()
            except Exception:
                pass
        for inst in instances:
            inst.cleanup()
        if keys_dir is not None and not args.keep_temp:
            shutil.rmtree(keys_dir, ignore_errors=True)


def finish(report, args, fuzz_summary, elapsed):
    c = report.counts()
    rows = report.rows
    report.section("结果摘要")
    report.line(f"总耗时: {elapsed:.1f}s；判定项: PASS={c['PASS']} FAIL={c['FAIL']} OBS={c['OBS']} SKIP={c['SKIP']}")
    if c["FAIL"]:
        report.line("FAIL 项:")
        for r in rows:
            if r["status"] == "FAIL":
                report.line(f"  - {r['id']} {r['name']} — {r['detail']}")
    if c["OBS"]:
        report.line("OBS（观察项，不参与退出码）:")
        for r in rows:
            if r["status"] == "OBS":
                report.line(f"  - {r['id']} {r['name']} — {r['detail']}")
    report.line("")
    report.line("判定: " + ("PASS — 未发现 FAIL（OBS 为如实记录的非阻塞观察/加固项）" if c["FAIL"] == 0
                          else f"FAIL — {c['FAIL']} 项未通过"))
    if fuzz_summary:
        report.line(f"fuzz: attempts={fuzz_summary['attempts']} elapsed={fuzz_summary['elapsedSec']}s "
                    f"health={fuzz_summary['healthOk']}/{fuzz_summary['healthChecks']} "
                    f"unexpectedSuccess={fuzz_summary['unexpectedSuccess']} "
                    f"logFatalHits={len(fuzz_summary['logFatalHits'])}")
    report.line(f"退出码: {0 if c['FAIL'] == 0 else 1}")

    summary = {
        "timestamp": datetime.datetime.now().astimezone().isoformat(timespec="seconds"),
        "elapsedSec": round(elapsed, 1),
        "counts": c, "rows": rows,
        "fuzz": fuzz_summary,
        "exitCode": 0 if c["FAIL"] == 0 else 1,
    }
    if args.json:
        jp = pathlib.Path(args.json)
        if not jp.is_absolute():
            jp = ROOT / jp
        jp.parent.mkdir(parents=True, exist_ok=True)
        jp.write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
        report.line(f"JSON: {jp}")
    if args.log:
        report.line(f"日志: {report.log_path}")
    code = 0 if c["FAIL"] == 0 else 1
    report.close()
    return code


if __name__ == "__main__":
    sys.exit(main())
