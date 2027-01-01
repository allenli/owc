#!/usr/bin/env python3
"""OWC 短时 soak 测试脚本（可复现）：
启动真实 Bootstrap 进程 → 持续 ab 批次流量 → 周期采样 RSS / 堆 / 元空间 / 线程 / FD → 输出趋势数据。

用法：
  cd owc && source scripts/setup-env.sh
  python3 scripts/soak-test.py --duration 60 --interval 5
  python3 scripts/soak-test.py --duration 300 --interval 10 \
      --out /tmp/soak-2026-12-26.json --fail-on-error --label extended-short-soak

输出：默认 docs/benchmarks/raw/soak-samples.json（样本 + 汇总）；stdout 打印采样行。
      可用 --out 指定其他路径（保留历史基线，不覆盖既有样本）。
      --fail-on-error 时失败请求/非 2xx/健康检查失败/ab 轮次失败 → 退出码 1（默认保持 0，兼容既有用法）。
说明：这是会话内可执行的**短时 soak**（默认 60s）；长稳目标 ≥72h 需在持续环境另行运行（见报告）。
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
JDK_BIN = ROOT.parent / ".owc-tools" / "jdk-21.0.13+9" / "Contents" / "Home" / "bin"


def free_port() -> int:
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def run(cmd, timeout=600):
    return subprocess.run(cmd, cwd=str(ROOT), capture_output=True, text=True, timeout=timeout)


def ensure_classpath():
    cp_file = ROOT / "target" / "runtime-classpath.txt"
    if cp_file.exists() and (ROOT / "owc-bootstrap" / "target" / "classes").exists():
        return cp_file.read_text().strip()
    print("[soak] 准备 classpath（mvn install -DskipTests + dependency:build-classpath）…", flush=True)
    r = run(["mvn", "-B", "-q", "install", "-DskipTests"])
    if r.returncode != 0:
        sys.stderr.write(r.stdout[-1500:] + r.stderr[-1500:])
        raise SystemExit("mvn install 失败")
    r = run(["mvn", "-B", "-q", "-pl", "owc-bootstrap", "dependency:build-classpath",
             "-Dmdep.outputFile=" + str(cp_file)])
    if r.returncode != 0 or not cp_file.exists():
        sys.stderr.write(r.stdout[-1500:] + r.stderr[-1500:])
        raise SystemExit("dependency:build-classpath 失败")
    return cp_file.read_text().strip()


def find_jcmd():
    candidates = [JDK_BIN / "jcmd", pathlib.Path(shutil.which("jcmd") or "/nonexistent")]
    for c in candidates:
        if c.exists():
            return str(c)
    return None


def wait_ready(port, timeout=30):
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/", timeout=2) as resp:
                if resp.status == 200:
                    return True
        except Exception:
            time.sleep(0.2)
    return False


def http_ok(port, timeout=3):
    """负载结束后的健康探测：GET / == 200（不抛出）。"""
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/", timeout=timeout) as resp:
            return resp.status == 200
    except Exception:
        return False


def parse_heap(text: str):
    """解析 jcmd GC.heap_info → (heapUsedKB, metaspaceKB)。"""
    heap = None
    meta = None
    m = re.search(r"garbage-first heap\s+total\s+(\d+)K,\s+used\s+(\d+)K", text)
    if m:
        heap = int(m.group(2))
    else:
        # 其他 GC：累加各代 'used X K'
        heap = 0
        for line in text.splitlines():
            mm = re.search(r"(?:Gen|heap|Heap).*?used\s+(\d+)K", line)
            if mm and "Metaspace" not in line:
                heap += int(mm.group(1))
    m = re.search(r"Metaspace\s+used\s+(\d+)K", text)
    if m:
        meta = int(m.group(1))
    return heap, meta


def sample(pid, jcmd, ab):
    """返回一条采样（失败字段为 -1/None）。"""
    s = {"tSec": None, "rssMB": None, "heapUsedMB": None, "metaspaceMB": None,
         "threads": None, "openFds": None}
    try:
        r = subprocess.run(["ps", "-o", "rss=", "-p", str(pid)], capture_output=True, text=True, timeout=5)
        if r.returncode == 0 and r.stdout.strip():
            s["rssMB"] = round(int(r.stdout.strip()) / 1024.0, 1)
    except Exception:
        pass
    if jcmd:
        try:
            r = subprocess.run([jcmd, str(pid), "GC.heap_info"], capture_output=True, text=True, timeout=10)
            heap, meta = parse_heap(r.stdout)
            if heap is not None:
                s["heapUsedMB"] = round(heap / 1024.0, 1)
            if meta is not None:
                s["metaspaceMB"] = round(meta / 1024.0, 1)
            r = subprocess.run([jcmd, str(pid), "Thread.print"], capture_output=True, text=True, timeout=10)
            s["threads"] = sum(1 for line in r.stdout.splitlines() if line.startswith('"'))
        except Exception:
            pass
    if shutil.which("lsof"):
        try:
            r = subprocess.run(["lsof", "-p", str(pid)], capture_output=True, text=True, timeout=10)
            s["openFds"] = max(0, len(r.stdout.splitlines()) - 1)
        except Exception:
            pass
    return s


def parse_ab(text: str):
    def grab(pattern, cast=int):
        m = re.search(pattern, text)
        return cast(m.group(1)) if m else None
    lat = re.search(r"Time per request:\s+([0-9.]+)\s+\[ms\]\s+\(mean\)", text)
    return {
        "complete": grab(r"Complete requests:\s+(\d+)"),
        "failed": grab(r"Failed requests:\s+(\d+)"),
        "non2xx": grab(r"Non-2xx responses:\s+(\d+)"),
        "rps": grab(r"Requests per second:\s+([0-9.]+)", float),
        "meanLatencyMs": float(lat.group(1)) if lat else None,
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--duration", type=int, default=60, help="持续秒数（默认 60）")
    ap.add_argument("--interval", type=int, default=5, help="采样间隔秒（默认 5）")
    ap.add_argument("--workers", type=int, default=8)
    ap.add_argument("--batch", type=int, default=2000, help="每轮 ab 请求数")
    ap.add_argument("--port", type=int, default=0)
    ap.add_argument("--config", default=None, help="可选 server.json")
    ap.add_argument("--out", default="docs/benchmarks/raw/soak-samples.json",
                    help="汇总 JSON 输出路径（相对项目根；默认保持既有 soak-samples.json）")
    ap.add_argument("--label", default=None, help="可选标签，写入汇总 JSON（如 extended-short-soak-2026-12-26）")
    ap.add_argument("--fail-on-error", action="store_true",
                    help="有失败请求/非 2xx/ab 轮次失败/负载后健康检查失败/进程退出时以 1 退出（默认退出 0，兼容既有用法）")
    args = ap.parse_args()

    ab = shutil.which("ab")
    if not ab:
        raise SystemExit("未找到 ab（ApacheBench）")
    jcmd = find_jcmd()
    if not jcmd:
        print("[soak] 警告：未找到 jcmd，堆/元空间/线程采样将缺失", flush=True)

    cp = ensure_classpath()
    java = shutil.which("java") or "java"
    port = args.port or free_port()
    base = pathlib.Path(tempfile.mkdtemp(prefix="owc-longrun-"))
    if args.config:
        conf = base / "conf"
        conf.mkdir(parents=True, exist_ok=True)
        shutil.copy(args.config, conf / "server.json")
    classpath = f"{ROOT / 'owc-bootstrap' / 'target' / 'classes'}:{cp}"
    log_path = base / "server.log"
    log = open(log_path, "w")
    proc = subprocess.Popen(
        [java, "-cp", classpath, "com.openweb.owc.bootstrap.Bootstrap",
         "--baseDir", str(base), "--port", str(port)],
        cwd=str(ROOT), stdout=log, stderr=subprocess.STDOUT)

    samples = []
    total_requests = 0
    total_failed = 0
    total_non2xx = 0
    latencies = []
    ab_errors = []
    rounds = 0
    ab_rps = []
    health_after_load = False
    server_alive_at_end = False
    try:
        if not wait_ready(port):
            raise SystemExit("OWC 服务未就绪；日志: " + str(log_path))
        start = time.time()
        next_sample = start
        while time.time() - start < args.duration:
            r = subprocess.run([ab, "-k", "-n", str(args.batch), "-c", str(args.workers),
                                f"http://127.0.0.1:{port}/"], capture_output=True, text=True, timeout=120)
            if r.returncode != 0:
                ab_errors.append(((r.stderr or "") + (r.stdout or ""))[-300:])
            parsed = parse_ab(r.stdout + r.stderr)
            rounds += 1
            total_requests += parsed["complete"] or 0
            total_failed += parsed["failed"] or 0
            total_non2xx += parsed["non2xx"] or 0
            if parsed["complete"] is None:
                ab_errors.append("ab 输出无法解析: " + (r.stdout + r.stderr)[-250:])
            if parsed["meanLatencyMs"] is not None:
                latencies.append(parsed["meanLatencyMs"])
            if parsed["rps"]:
                ab_rps.append(parsed["rps"])
            now = time.time()
            if now >= next_sample:
                s = sample(proc.pid, jcmd, ab)
                s["tSec"] = round(now - start, 1)
                s["totalRequests"] = total_requests
                s["totalFailed"] = total_failed
                samples.append(s)
                print(f"[soak] t={s['tSec']:>5}s rss={s['rssMB']}MB heap={s['heapUsedMB']}MB "
                      f"meta={s['metaspaceMB']}MB threads={s['threads']} fds={s['openFds']} "
                      f"req={total_requests} fail={total_failed}", flush=True)
                next_sample = now + args.interval
            time.sleep(0.3)

        # 负载结束后、停止服务前：健康检查 + 进程存活
        health_after_load = http_ok(port)
        server_alive_at_end = proc.poll() is None

        # 结束前补一次采样
        s = sample(proc.pid, jcmd, ab)
        s["tSec"] = round(time.time() - start, 1)
        s["totalRequests"] = total_requests
        s["totalFailed"] = total_failed
        samples.append(s)
        print(f"[soak] t={s['tSec']:>5}s rss={s['rssMB']}MB heap={s['heapUsedMB']}MB "
              f"meta={s['metaspaceMB']}MB threads={s['threads']} fds={s['openFds']} "
              f"req={total_requests} fail={total_failed} (final)", flush=True)
    finally:
        try:
            proc.send_signal(signal.SIGTERM)
            proc.wait(timeout=15)
        except Exception:
            proc.kill()
        log.close()

    log_text = log_path.read_text(errors="replace") if log_path.exists() else ""
    warn = sum(1 for line in log_text.splitlines() if " WARN " in line or " ERROR " in line)

    def trend(key):
        pts = [(x["tSec"], x[key]) for x in samples
               if x.get(key) is not None and x.get("tSec") is not None]
        if not pts:
            return None
        vals = [v for _, v in pts]
        t = {"first": vals[0], "last": vals[-1], "min": min(vals), "max": max(vals)}

        def slope(sub):
            if len(sub) < 2:
                return None
            xs = [p[0] for p in sub]
            ys = [p[1] for p in sub]
            mx = sum(xs) / len(xs)
            my = sum(ys) / len(ys)
            den = sum((x - mx) ** 2 for x in xs)
            if den <= 0:
                return None
            return round(sum((x - mx) * (y - my) for x, y in zip(xs, ys)) / den * 3600.0, 3)

        # 线性回归斜率（单位/小时）：MB/h（RSS/堆/元空间）或 个/h（线程/FD）。
        # 全窗口斜率含 JVM/线程池预热爬坡；After30s 斜率剔除前 30s 预热，更接近稳态趋势。
        t["slopePerHour"] = slope(pts)
        steady = [(x, y) for x, y in pts if x >= 30.0]
        if len(steady) >= 2:
            t["slopePerHourAfter30s"] = slope(steady)
        return t

    error_rate = None
    if total_requests:
        error_rate = round(100.0 * (total_failed + total_non2xx) / total_requests, 4)
    latency_stats = None
    if latencies:
        latency_stats = {"roundMeanAvg": round(sum(latencies) / len(latencies), 3),
                         "roundMeanMin": round(min(latencies), 3),
                         "roundMeanMax": round(max(latencies), 3)}

    summary = {
        "label": args.label,
        "date": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "durationSec": args.duration,
        "intervalSec": args.interval,
        "workers": args.workers,
        "batch": args.batch,
        "rounds": rounds,
        "totalRequests": total_requests,
        "totalFailed": total_failed,
        "totalNon2xx": total_non2xx,
        "errorRatePct": error_rate,
        "availabilityPct": round(100.0 - error_rate, 4) if error_rate is not None else None,
        "meanLatencyMs": latency_stats,
        "abRoundsFailed": len(ab_errors),
        "abErrorsSample": ab_errors[:3],
        "finalHealthOk": health_after_load,
        "serverAliveAtEnd": server_alive_at_end,
        "abRpsMin": min(ab_rps) if ab_rps else None,
        "abRpsMax": max(ab_rps) if ab_rps else None,
        "serverWarnOrErrorLines": warn,
        "trend": {k: trend(k) for k in ("rssMB", "heapUsedMB", "metaspaceMB", "threads", "openFds")},
        "samples": samples,
    }
    out = pathlib.Path(args.out)
    if not out.is_absolute():
        out = ROOT / out
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(summary, ensure_ascii=False, indent=2))
    print(f"[soak] rounds={rounds} requests={total_requests} failed={total_failed} non2xx={total_non2xx} "
          f"errorRate={error_rate}% latencyMs={latency_stats} finalHealth={health_after_load} "
          f"serverAlive={server_alive_at_end} serverWarnOrError={warn} → {out}")
    print(json.dumps(summary["trend"], ensure_ascii=False))

    if args.fail_on_error:
        problems = []
        if total_failed > 0:
            problems.append(f"failed={total_failed}")
        if total_non2xx > 0:
            problems.append(f"non2xx={total_non2xx}")
        if ab_errors:
            problems.append(f"abRoundsFailed={len(ab_errors)}")
        if not health_after_load:
            problems.append("finalHealth=false")
        if not server_alive_at_end:
            problems.append("serverAlive=false")
        if problems:
            print("[soak] FAIL (--fail-on-error): " + ", ".join(problems), flush=True)
            sys.exit(1)
        print("[soak] PASS (--fail-on-error): 0 失败 / 0 非 2xx / 负载后健康 200 / 进程存活", flush=True)


if __name__ == "__main__":
    main()
