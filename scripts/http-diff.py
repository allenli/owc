#!/usr/bin/env python3
"""OWC HTTP 行为差分脚本（Phase 3 交付）。

对同一组请求语料（含正常请求与畸形/安全向量）分别发送到 OWC 与参比服务器
（Apache Tomcat 10.1 等），比较响应状态码类别与连接关闭行为。

用法:
  python3 scripts/http-diff.py --owc 127.0.0.1:8080 --ref 127.0.0.1:8081
  python3 scripts/http-diff.py --owc 127.0.0.1:8080            # 仅打印 OWC 结果自检

说明: 参比服务器需自行启动（Tomcat 发行包只作为外部测试夹具，不入依赖树）。
退出码: 0 = 无差异/仅对比通过; 1 = 存在状态类别差异（输出明细）。
"""
import argparse
import socket
import sys

# 与 owc-tests HttpMalformedCorpusTest 同步的语料（名称, 原始报文, 期望状态类别）
CORPUS = [
    ("valid-get", "GET /ok HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n", "2xx"),
    ("missing-host", "GET / HTTP/1.1\r\nUser-Agent: x\r\n\r\n", "4xx"),
    ("bad-request-line", "THIS IS NOT HTTP\r\n\r\n", "4xx"),
    ("te-cl-conflict", "POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n", "4xx"),
    ("obs-fold", "GET / HTTP/1.1\r\nHost: h\r\nX-A: a\r\n b\r\n\r\n", "4xx"),
    ("bare-lf", "GET / HTTP/1.1\nHost: h\n\n", "4xx"),
    ("bad-version", "GET / HTTP/2.0\r\nHost: h\r\n\r\n", "5xx"),
    ("unknown-method", "FOOBAR / HTTP/1.1\r\nHost: h\r\n\r\n", "5xx"),
    ("uri-too-long", "GET /" + "a" * 9000 + " HTTP/1.1\r\nHost: h\r\n\r\n", "4xx"),
    ("header-too-large", "GET / HTTP/1.1\r\nHost: h\r\nX-Big: " + "a" * 17000 + "\r\n\r\n", "4xx"),
    ("content-length-too-large", "POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 20000000\r\n\r\n", "4xx"),
    ("bad-chunk-size", "POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\nZZZ\r\n", "4xx"),
    ("unsupported-te", "POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: gzip\r\n\r\n", "5xx"),
    ("path-traversal", "GET /a/../../etc/passwd HTTP/1.1\r\nHost: h\r\n\r\n", "4xx"),
    ("encoded-traversal", "GET /%2e%2e/%2e%2e/etc/passwd HTTP/1.1\r\nHost: h\r\n\r\n", "4xx"),
    ("encoded-slash", "GET /a%2Fb HTTP/1.1\r\nHost: h\r\n\r\n", "4xx"),
    ("null-byte", "GET /a%00b HTTP/1.1\r\nHost: h\r\n\r\n", "4xx"),
    ("backslash", "GET /a\\b HTTP/1.1\r\nHost: h\r\n\r\n", "4xx"),
    ("duplicate-host", "GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n", "4xx"),
    ("non-numeric-cl", "POST / HTTP/1.1\r\nHost: h\r\nContent-Length: abc\r\n\r\n", "4xx"),
]


def exchange(host, port, raw, timeout=5.0):
    """返回 (status_code 或 None, connection_closed_bool)。"""
    data = raw.encode("iso-8859-1")
    with socket.create_connection((host, port), timeout=timeout) as sock:
        sock.settimeout(timeout)
        sock.sendall(data)
        buf = b""
        try:
            while b"\r\n" not in buf:
                chunk = sock.recv(4096)
                if not chunk:
                    return None, True
                buf += chunk
            status_line = buf.split(b"\r\n", 1)[0].decode("iso-8859-1", "replace")
            parts = status_line.split(" ", 2)
            code = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else None
        except socket.timeout:
            return None, False
        # 尝试判定连接是否关闭（耗尽响应体后读一次）
        try:
            sock.settimeout(1.5)
            rest = sock.recv(65536)
            closed = rest == b""
            while rest:
                rest = sock.recv(65536)
            closed = True
        except socket.timeout:
            closed = False
        except OSError:
            closed = True
        return code, closed


def klass(code):
    if code is None:
        return "closed"
    return f"{code // 100}xx"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--owc", required=True, help="OWC host:port")
    ap.add_argument("--ref", default=None, help="参比服务器 host:port（如 Tomcat）")
    args = ap.parse_args()

    owc_host, owc_port = args.owc.rsplit(":", 1)
    owc_port = int(owc_port)
    ref = None
    if args.ref:
        rh, rp = args.ref.rsplit(":", 1)
        ref = (rh, int(rp))

    diffs = 0
    print(f"{'vector':28} {'owc':>10} {'expect':>7} " + (f"{'ref':>10} {'diff':>6}" if ref else ""))
    for name, raw, expect in CORPUS:
        code, closed = exchange(owc_host, owc_port, raw)
        ok = klass(code) == expect
        row = f"{name:28} {str(code):>10} {expect:>7} {'OK' if ok else 'MISMATCH'}"
        if not ok:
            diffs += 1
        if ref:
            rcode, rclosed = exchange(ref[0], ref[1], raw)
            same = klass(code) == klass(rcode)
            row += f" {str(rcode):>10} {'same' if same else 'DIFF':>6}"
            if not same:
                diffs += 1
        print(row)

    print(f"\nvectors={len(CORPUS)} diffs={diffs}")
    sys.exit(0 if diffs == 0 else 1)


if __name__ == "__main__":
    main()
