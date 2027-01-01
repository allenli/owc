#!/usr/bin/env python3
"""OWC 压力测试脚本（可复现）：启动真实 Bootstrap 进程 + ApacheBench(ab) 吞吐/并发场景。

用法：
  cd owc && source scripts/setup-env.sh
  python3 scripts/stress-test.py                 # 默认场景
  python3 scripts/stress-test.py --quick         # 缩短时间（快速冒烟）
  python3 scripts/stress-test.py --with-config path/to/server.json

输出：docs/benchmarks/raw/<scenario>.txt（ab 原始输出）与 stress-summary.json（解析汇总）。
说明：仅本机回环（127.0.0.1）；ab 只作为负载发生器；所有结果为此机器实测，不虚构。
"""
import argparse
import json
import os
import pathlib
import re
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
RAW_DIR = ROOT / "docs" / "benchmarks" / "raw"

DEFAULT_SCENARIOS = [
    # name, ab args（URL 追加在末尾）
    ("stress-keepalive-c32", ["-k", "-n", "20000", "-c", "32"]),
    ("stress-keepalive-c200", ["-k", "-n", "20000", "-c", "200"]),
    ("stress-nokeepalive-c32", ["-n", "5000", "-c", "32"]),
]

QUICK_SCENARIOS = [
    ("quick-keepalive-c32", ["-k", "-n", "3000", "-c", "32"]),
    ("quick-nokeepalive-c32", ["-n", "1000", "-c", "32"]),
]

# FLAKY-02/c200：高并发首轮冷启动（线程/连接池/类加载/JIT 预热）偶发 reset 或吞吐偏低；
# 场景前先做一次 c32 keepalive 预热并记录到 summary.prewarm（不作为通过场景，不隐藏其问题）。
PREWARM = ["-k", "-n", "5000", "-c", "32"]


def free_port() -> int:
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def run(cmd, cwd=ROOT, timeout=600):
    return subprocess.run(cmd, cwd=str(cwd), capture_output=True, text=True, timeout=timeout)


def ensure_classpath(out_file: pathlib.Path):
    """构建 OWC 运行时 classpath（需要已安装 snapshot 到本地仓库）。"""
    print("[stress] 准备 classpath（mvn install -DskipTests + dependency:build-classpath）…", flush=True)
    r = run(["mvn", "-B", "-q", "install", "-DskipTests"])
    if r.returncode != 0:
        sys.stderr.write(r.stdout[-2000:] + r.stderr[-2000:])
        raise SystemExit("mvn install 失败")
    r = run(["mvn", "-B", "-q", "-pl", "owc-bootstrap", "dependency:build-classpath",
             "-Dmdep.outputFile=" + str(out_file)])
    if r.returncode != 0:
        sys.stderr.write(r.stdout[-2000:] + r.stderr[-2000:])
        raise SystemExit("dependency:build-classpath 失败")
    if not out_file.exists():
        raise SystemExit("classpath 文件未生成: " + str(out_file))
    return out_file


def wait_ready(port: int, timeout=30):
    deadline = time.time() + timeout
    url = f"http://127.0.0.1:{port}/"
    while time.time() < deadline:
        try:
            with urllib.request.urlopen(url, timeout=2) as resp:
                if resp.status == 200:
                    return True
        except Exception:
            time.sleep(0.2)
    return False


def parse_ab(text: str) -> dict:
    def grab(pattern, cast=float):
        m = re.search(pattern, text)
        if not m:
            return None
        try:
            return cast(m.group(1))
        except ValueError:
            return m.group(1)

    out = {
        "complete_requests": grab(r"Complete requests:\s+(\d+)", int),
        "failed_requests": grab(r"Failed requests:\s+(\d+)", int),
        "non2xx_responses": grab(r"Non-2xx responses:\s+(\d+)", int),
        "requests_per_second": grab(r"Requests per second:\s+([0-9.]+)"),
        "time_per_request_ms": grab(r"Time per request:\s+([0-9.]+)\s+\[ms\] \(mean\)"),
        "time_per_request_concurrent_ms": grab(r"Time per request:\s+([0-9.]+)\s+\[ms\] \(mean, across all concurrent requests\)"),
        "transfer_rate_kbps": grab(r"Transfer rate:\s+([0-9.]+)\s+\[Kbytes/sec\]"),
        "p50": grab(r"50%\s+(\d+)", int),
        "p90": grab(r"90%\s+(\d+)", int),
        "p95": grab(r"95%\s+(\d+)", int),
        "p99": grab(r"99%\s+(\d+)", int),
        "p100": grab(r"100%\s+(\d+)", int),
    }
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--quick", action="store_true", help="短场景（冒烟）")
    ap.add_argument("--port", type=int, default=0)
    ap.add_argument("--config", default=None, help="自定义 server.json（可选）")
    ap.add_argument("--no-build", action="store_true", help="跳过 mvn install（classpath 已就绪可复用）")
    args = ap.parse_args()

    ab = shutil.which("ab")
    if not ab:
        raise SystemExit("未找到 ab（ApacheBench）。macOS 自带；Linux 需安装 apache2-utils。")

    RAW_DIR.mkdir(parents=True, exist_ok=True)
    cp_file = ROOT / "target" / "runtime-classpath.txt"
    cp_file.parent.mkdir(parents=True, exist_ok=True)
    if args.no_build and cp_file.exists():
        cp = cp_file.read_text().strip()
    else:
        ensure_classpath(cp_file)
        cp = cp_file.read_text().strip()

    java = shutil.which("java")
    if not java:
        raise SystemExit("未找到 java（请先 source scripts/setup-env.sh）")

    port = args.port or free_port()
    base = pathlib.Path(tempfile.mkdtemp(prefix="owc-stress-"))
    if args.config:
        conf = base / "conf"
        conf.mkdir(parents=True, exist_ok=True)
        shutil.copy(args.config, conf / "server.json")

    classpath = f"{ROOT / 'owc-bootstrap' / 'target' / 'classes'}:{cp}"
    log = open(base / "server.log", "w")
    proc = subprocess.Popen(
        [java, "-cp", classpath, "com.openweb.owc.bootstrap.Bootstrap",
         "--baseDir", str(base), "--port", str(port)],
        cwd=str(ROOT), stdout=log, stderr=subprocess.STDOUT)
    summary = {"date": time.strftime("%Y-%m-%dT%H:%M:%S%z"), "port": port,
               "scenarios": [], "host": {"os": sys.platform, "machine": os.uname().machine}}
    failures: list[str] = []
    try:
        if not wait_ready(port):
            raise SystemExit("OWC 服务未就绪；日志: " + str(base / "server.log"))
        scenarios = QUICK_SCENARIOS if args.quick else DEFAULT_SCENARIOS
        url = f"http://127.0.0.1:{port}/"
        prewarm_cmd = [ab] + PREWARM + [url]
        print(f"[stress] prewarm: {' '.join(prewarm_cmd)}", flush=True)
        pr = subprocess.run(prewarm_cmd, capture_output=True, text=True, timeout=900)
        pp = parse_ab(pr.stdout)
        (RAW_DIR / "stress-prewarm.txt").write_text(
            f"# cmd: {' '.join(prewarm_cmd)}\n\n" + pr.stdout + pr.stderr)
        pp.update({"name": "prewarm-keepalive-c32", "ab_returncode": pr.returncode,
                   "ok": pr.returncode == 0 and pp.get("complete_requests") is not None,
                   "raw_file": str((RAW_DIR / "stress-prewarm.txt").relative_to(ROOT))})
        summary["prewarm"] = pp
        print(f"[stress]   prewarm → rps={pp.get('requests_per_second')} failed={pp.get('failed_requests')} "
              f"ab_rc={pr.returncode}", flush=True)
        for name, ab_args in scenarios:
            cmd = [ab] + ab_args + [url]
            print(f"[stress] {name}: {' '.join(cmd)}", flush=True)
            t0 = time.time()
            r = subprocess.run(cmd, capture_output=True, text=True, timeout=900)
            elapsed = time.time() - t0
            out_file = RAW_DIR / f"{name}.txt"
            out_file.write_text(f"# cmd: {' '.join(cmd)}\n# elapsed_sec: {elapsed:.2f}\n\n" + r.stdout + r.stderr)
            parsed = parse_ab(r.stdout)
            # R6-C 建议：ab 非 0 / 输出无法解析 / failed 或 non-2xx 非 0 不能再被静默当作 exit 0。
            problems: list[str] = []
            if r.returncode != 0:
                problems.append(f"ab exit={r.returncode}")
            if parsed.get("complete_requests") is None or parsed.get("requests_per_second") is None:
                problems.append("ab 输出无法解析（无 Complete requests/Requests per second）")
            if parsed.get("failed_requests") not in (None, 0):
                problems.append(f"failed_requests={parsed.get('failed_requests')}")
            if parsed.get("non2xx_responses") not in (None, 0):
                problems.append(f"non2xx_responses={parsed.get('non2xx_responses')}")
            if problems:
                failures.append(f"{name}: " + ", ".join(problems))
                print(f"[stress]   !! FAIL {name}: {', '.join(problems)}", flush=True)
            parsed.update({"name": name, "elapsed_sec": round(elapsed, 2),
                           "raw_file": str(out_file.relative_to(ROOT)),
                           "ab_returncode": r.returncode,
                           "problems": problems, "ok": not problems})
            summary["scenarios"].append(parsed)
            print(f"[stress]   → rps={parsed.get('requests_per_second')} failed={parsed.get('failed_requests')} "
                  f"p95={parsed.get('p95')}ms p99={parsed.get('p99')}ms", flush=True)
    finally:
        try:
            proc.send_signal(signal.SIGTERM)
            proc.wait(timeout=10)
        except Exception:
            proc.kill()
        log.close()

    summary_file = RAW_DIR / "stress-summary.json"
    summary_file.write_text(json.dumps(summary, ensure_ascii=False, indent=2))
    print(f"[stress] 汇总写入 {summary_file.relative_to(ROOT)}")
    print(json.dumps(summary["scenarios"], ensure_ascii=False, indent=2))
    if failures:
        print("[stress] FAIL：以下场景 ab 失败/解析失败/有 failed 或 non-2xx 请求：", file=sys.stderr)
        for f in failures:
            print("  - " + f, file=sys.stderr)
        raise SystemExit(1)


if __name__ == "__main__":
    main()
