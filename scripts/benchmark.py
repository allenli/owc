#!/usr/bin/env python3
"""OWC vs Apache Tomcat 10.1 / 11 基准测试（同机同参、可复现）。

方法学（见 PERFORMANCE.md 与 docs/benchmarks/benchmark-report.md）：
- 同一 WAR（`bench.war`）部署到 OWC 与 Tomcat；场景由 `--scenarios` 选择：
  * `dynamic`（默认，向后兼容）：GET /bench/hello → 12 字节 text/plain 动态 Servlet；
  * `json`：GET /bench/json → application/json 小响应；
  * `static-1kb`：GET /bench/static/1kb.txt → 1024 字节静态文件（默认静态资源 Servlet）；
  * `static-100kb`：GET /bench/static/100kb.txt → 102400 字节静态文件；
  * `dynamic-noka`：同 dynamic 但 ab 不带 -k（每请求新连接，Connection: close）；
- 同一 JVM 参数（-Xms512m -Xmx512m）；同一连接器参数（acceptCount=100、maxConnections=8192、
  maxKeepAliveRequests=100000、connectionTimeout=20000；OWC 关闭访问日志，Tomcat 默认不开访问日志）；
  **maxThreads 用各产品自身默认**：OWC 默认 128 + maxQueueSize 200（2026-12-26 Tier 3 起；此前 200+100）、Tomcat 默认 200+100。
  （旧版 `OWC_LIMITS` 曾显式设 maxThreads=200 以求「同参数」；Tier 3 后改为默认 vs 默认，见
  benchmark-report §13–§14；如需同参数对照见 §13.2。）
- 同一负载发生器 `ab`；每场景预热 warmup 请求（丢弃）；每档并发 × runs 轮 × n 请求；
- 记录 QPS、p50/p95/p99、失败数、进程 RSS（`ps -o rss=` 后台采样：起始/峰值/结束）；
  原始输出存档 docs/benchmarks/raw/（扩展运行用 `--raw-prefix` 避免覆盖历史 raw）。

用法：
  cd owc && source scripts/setup-env.sh
  bash scripts/setup-test-fixtures.sh        # 首次：下载并校验 Tomcat 发行包
  python3 scripts/benchmark.py                # 全量（OWC + Tomcat 10.1.63 + 11.0.30，仅 dynamic）
  python3 scripts/benchmark.py --quick        # 快速（n=20000, concurrency 16/32, 1 轮）
  # 扩展场景（2026-12-26 实跑参数）：
  python3 scripts/benchmark.py --n 20000 --runs 2 --warmup 5000 --conc 16,32,64 \\
      --scenarios dynamic,json,static-1kb,static-100kb,dynamic-noka \\
      --raw-prefix bench-20261226 \\
      --out docs/benchmarks/raw/benchmark-2026-12-26-extended-summary.json
"""
import argparse
import json
import os
import pathlib
import re
import shutil
import signal
import socket
import statistics
import subprocess
import sys
import threading
import time
import urllib.request
import zipfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
RAW_DIR = ROOT / "docs" / "benchmarks" / "raw"
FIXTURE_DIR = ROOT / "test-fixtures" / "tomcat"
BENCH_DIR = ROOT / "target" / "bench-app"

TOMCAT_DIRS = {
    "tomcat-10.1.63": FIXTURE_DIR / "apache-tomcat-10.1.63",
    "tomcat-11.0.9": FIXTURE_DIR / "apache-tomcat-11.0.9",
    "tomcat-11.0.30": FIXTURE_DIR / "apache-tomcat-11.0.30",
}

BENCH_SRC = r'''package demo;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

public class BenchServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;
    private static final byte[] BODY = "bench-ok\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] JSON = "{\"status\":\"ok\",\"service\":\"benchmark\",\"message\":\"owc-bench\"}\n"
            .getBytes(StandardCharsets.UTF_8);

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        boolean json = req.getRequestURI().endsWith("/json");
        byte[] body = json ? JSON : BODY;
        resp.setContentType(json ? "application/json;charset=UTF-8" : "text/plain;charset=UTF-8");
        resp.setContentLength(body.length);
        resp.getOutputStream().write(body);
    }
}
'''

WEB_XML = '''<?xml version="1.0" encoding="UTF-8"?>
<web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
  <servlet>
    <servlet-name>bench</servlet-name>
    <servlet-class>demo.BenchServlet</servlet-class>
    <load-on-startup>1</load-on-startup>
  </servlet>
  <servlet-mapping><servlet-name>bench</servlet-name><url-pattern>/hello</url-pattern></servlet-mapping>
  <servlet-mapping><servlet-name>bench</servlet-name><url-pattern>/json</url-pattern></servlet-mapping>
</web-app>
'''

# 静态资源场景：1 KiB 与 100 KiB（内容确定、可复现；字节数用于 ab 长度校验）。
STATIC_1KB = b"0123456789abcdef" * 64              # 1024 B
STATIC_100KB = b"0123456789abcdef" * 6400          # 102400 B

# 场景定义：path 相对 context path（bench.war → /bench）；keepalive=False 时 ab 不带 -k。
SCENARIOS = {
    "dynamic": {
        "path": "/bench/hello", "keepalive": True,
        "desc": "dynamic Servlet: GET /bench/hello -> 200 text/plain 12 B ('bench-ok\\n')",
    },
    "json": {
        "path": "/bench/json", "keepalive": True,
        "desc": "JSON API: GET /bench/json -> 200 application/json 60 B",
    },
    "static-1kb": {
        "path": "/bench/static/1kb.txt", "keepalive": True,
        "desc": "static file 1 KiB (1024 B), served by default static servlet",
    },
    "static-100kb": {
        "path": "/bench/static/100kb.txt", "keepalive": True,
        "desc": "static file 100 KiB (102400 B), served by default static servlet",
    },
    "dynamic-noka": {
        "path": "/bench/hello", "keepalive": False,
        "desc": "dynamic Servlet 12 B, no keep-alive (ab without -k; new connection per request)",
    },
}

OWC_LIMITS = {
    # 与 ConnectorConfig.DEFAULT_MAX_THREADS / DEFAULT_MAX_QUEUE_SIZE 保持一致
    # （2026-12-26 Tier 3：maxThreads 200 → 128、maxQueueSize 100 → 200，在途容量 300 → 328）
    "maxThreads": 128,
    "maxQueueSize": 200,
    "maxConnections": 8192,
    "maxKeepAliveRequests": 100000,
    "keepAliveTimeoutMs": 30000,
    "connectionTimeoutMs": 20000,
    "headerTimeoutMs": 20000,
}


def free_port() -> int:
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def run(cmd, timeout=600, env=None, cwd=None):
    return subprocess.run(cmd, cwd=str(cwd or ROOT), capture_output=True, text=True,
                          timeout=timeout, env=env)


def ensure_runtime_cp():
    cp_file = ROOT / "target" / "runtime-classpath.txt"
    if cp_file.exists() and (ROOT / "owc-bootstrap" / "target" / "classes").exists():
        return cp_file.read_text().strip()
    print("[bench] 准备 OWC classpath（mvn install -DskipTests + dependency:build-classpath）…", flush=True)
    r = run(["mvn", "-B", "-q", "install", "-DskipTests"], timeout=900)
    if r.returncode != 0:
        sys.stderr.write(r.stdout[-1500:] + r.stderr[-1500:])
        raise SystemExit("mvn install 失败")
    r = run(["mvn", "-B", "-q", "-pl", "owc-bootstrap", "dependency:build-classpath",
             "-Dmdep.outputFile=" + str(cp_file)], timeout=600)
    if r.returncode != 0 or not cp_file.exists():
        sys.stderr.write(r.stdout[-1500:] + r.stderr[-1500:])
        raise SystemExit("build-classpath 失败")
    return cp_file.read_text().strip()


def build_bench_war(runtime_cp: str) -> pathlib.Path:
    """用 JDK javac 编译最小 Servlet 并打 WAR（同一 WAR 部署到 OWC 与 Tomcat）。"""
    src_dir = BENCH_DIR / "src" / "demo"
    classes = BENCH_DIR / "classes"
    for d in (src_dir, classes):
        shutil.rmtree(d, ignore_errors=True)
        d.mkdir(parents=True, exist_ok=True)
    src = src_dir / "BenchServlet.java"
    src.write_text(BENCH_SRC, encoding="utf-8")
    javac = shutil.which("javac") or str(pathlib.Path(os.environ.get("JAVA_HOME", "")) / "bin" / "javac")
    servlet_jar = next((p for p in runtime_cp.split(os.pathsep) if "jakarta.servlet-api" in p), None)
    if not servlet_jar:
        raise SystemExit("runtime classpath 中找不到 jakarta.servlet-api")
    r = run([javac, "-d", str(classes), "-cp", servlet_jar, str(src)])
    if r.returncode != 0:
        sys.stderr.write(r.stderr)
        raise SystemExit("bench servlet 编译失败")
    war = BENCH_DIR / "bench.war"
    with zipfile.ZipFile(war, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("WEB-INF/web.xml", WEB_XML)
        z.write(classes / "demo" / "BenchServlet.class", "WEB-INF/classes/demo/BenchServlet.class")
        z.writestr("static/1kb.txt", STATIC_1KB)
        z.writestr("static/100kb.txt", STATIC_100KB)
    print(f"[bench] bench.war built: {war}", flush=True)
    return war


def wait_ready(url: str, proc, timeout=90, expect: bytes = b"") -> bool:
    deadline = time.time() + timeout
    while time.time() < deadline:
        if proc.poll() is not None:
            return False
        try:
            with urllib.request.urlopen(url, timeout=2) as resp:
                body = resp.read()
                if resp.status == 200 and (not expect or expect in body):
                    return True
        except Exception:
            time.sleep(0.25)
    return False


def start_owc(port: int, runtime_cp: str, jvm_opts: str, war: pathlib.Path, runs_root: pathlib.Path):
    base = runs_root / "owc-base"
    shutil.rmtree(base, ignore_errors=True)
    (base / "conf").mkdir(parents=True, exist_ok=True)
    (base / "apps").mkdir(parents=True, exist_ok=True)
    shutil.copy(war, base / "apps" / "bench.war")
    (base / "conf" / "server.json").write_text(json.dumps({
        "limits": OWC_LIMITS,
        "accessLog": {"enabled": False},
    }), encoding="utf-8")
    log_path = runs_root / "owc-server.log"
    log = open(log_path, "w")
    java = shutil.which("java")
    cmd = [java] + jvm_opts.split() + [
        "-cp", f"{ROOT / 'owc-bootstrap' / 'target' / 'classes'}:{runtime_cp}",
        "com.openweb.owc.bootstrap.Bootstrap", "--baseDir", str(base), "--port", str(port)]
    proc = subprocess.Popen(cmd, cwd=str(ROOT), stdout=log, stderr=subprocess.STDOUT)
    return proc, log, log_path


def start_tomcat(label: str, tomcat_src: pathlib.Path, port: int, jvm_opts: str,
                 war: pathlib.Path, runs_root: pathlib.Path):
    work = runs_root / f"tomcat-{label}"
    shutil.rmtree(work, ignore_errors=True)
    shutil.copytree(tomcat_src, work,
                    ignore=shutil.ignore_patterns("logs", "temp", "work", "webapps"))
    webapps = work / "webapps"
    webapps.mkdir(exist_ok=True)
    shutil.copy(war, webapps / "bench.war")

    server_xml = work / "conf" / "server.xml"
    text = server_xml.read_text()
    connector = (f'<Connector port="{port}" protocol="HTTP/1.1" connectionTimeout="20000" '
                 f'maxThreads="200" acceptCount="100" maxConnections="8192" '
                 f'maxKeepAliveRequests="100000" redirectPort="8443" />')
    patched, n = re.subn(
        r'<Connector port="8080" protocol="HTTP/1\.1".*?/>',
        connector, text, count=1, flags=re.S)
    if n != 1:
        raise SystemExit("无法定位 server.xml 的默认 HTTP Connector（Tomcat 版本变更？）")
    server_xml.write_text(patched)

    java_home = os.environ.get("JAVA_HOME")
    if not java_home:
        java_home = str(pathlib.Path(shutil.which("java")).resolve().parent.parent)
    env = dict(os.environ)
    env["JAVA_HOME"] = java_home
    env["CATALINA_OPTS"] = jvm_opts
    env.pop("JAVA_OPTS", None)
    log_path = runs_root / f"tomcat-{label}.log"
    log = open(log_path, "w")
    proc = subprocess.Popen([str(work / "bin" / "catalina.sh"), "run"], cwd=str(work), env=env,
                            stdout=log, stderr=subprocess.STDOUT)
    return proc, log, log_path


def stop_server(proc, log):
    try:
        proc.send_signal(signal.SIGTERM)
        proc.wait(timeout=30)
    except Exception:
        try:
            proc.kill()
        except Exception:
            pass
    finally:
        try:
            log.close()
        except Exception:
            pass


def rss_mb(pid: int):
    try:
        r = subprocess.run(["ps", "-o", "rss=", "-p", str(pid)], capture_output=True, text=True)
        if r.returncode == 0 and r.stdout.strip():
            return round(int(r.stdout.strip()) / 1024.0, 1)
    except Exception:
        pass
    return None


def run_ab(ab: str, url: str, n: int, conc: int, keepalive: bool = True):
    cmd = [ab] + (["-k"] if keepalive else []) + ["-n", str(n), "-c", str(conc), url]
    r = subprocess.run(cmd, capture_output=True, text=True, timeout=600)
    return r.stdout + r.stderr, cmd


class RssSampler(threading.Thread):
    """后台每 0.2s 采样被测 JVM 的 RSS（ps -o rss=）；给出起始/峰值/结束（MB）。"""

    def __init__(self, pid: int, interval: float = 0.2):
        super().__init__(daemon=True)
        self.pid = pid
        self.interval = interval
        self._stop = threading.Event()
        self.samples = []
        self.start_rss = rss_mb(pid)

    def run(self):
        while not self._stop.is_set():
            v = rss_mb(self.pid)
            if v is not None:
                self.samples.append(v)
            self._stop.wait(self.interval)

    def stop(self) -> dict:
        self._stop.set()
        self.join(timeout=5)
        end = rss_mb(self.pid)
        vals = [v for v in self.samples if v is not None]
        if end is not None:
            vals.append(end)
        return {
            "rssStartMB": self.start_rss,
            "rssPeakMB": round(max(vals), 1) if vals else None,
            "rssEndMB": end,
            "rssSamples": len(vals),
        }


def first_line(text: str):
    lines = [ln for ln in (text or "").splitlines() if ln.strip()]
    return lines[0].strip() if lines else None


def parse_ab(text: str) -> dict:
    def grab(pattern, cast=float):
        m = re.search(pattern, text)
        if not m:
            return None
        try:
            return cast(m.group(1))
        except ValueError:
            return None
    out = {
        "complete": grab(r"Complete requests:\s+(\d+)", int),
        "failed": grab(r"Failed requests:\s+(\d+)", int),
        "non2xx": grab(r"Non-2xx responses:\s+(\d+)", int),
        "rps": grab(r"Requests per second:\s+([0-9.]+)"),
        "meanMs": grab(r"Time per request:\s+([0-9.]+)\s+\[ms\] \(mean\)"),
        "p50": grab(r"\n\s*50%\s+(\d+)", int),
        "p95": grab(r"\n\s*95%\s+(\d+)", int),
        "p99": grab(r"\n\s*99%\s+(\d+)", int),
        "p100": grab(r"\n\s*100%\s+(\d+)", int),
    }
    return out


def benchmark_server(label: str, base_url: str, proc, ab: str, scenario_names, concs,
                     n: int, runs: int, warmup: int, raw_prefix: str):
    results = []
    warmups = {}
    sampler = RssSampler(proc.pid)
    sampler.start()
    try:
        for sc in scenario_names:
            spec = SCENARIOS[sc]
            url = base_url + spec["path"]
            ka = spec["keepalive"]
            # 每场景预热（丢弃），使用该场景的 URL 与 keep-alive 模式
            wtext, wcmd = run_ab(ab, url, warmup, min(concs), ka)
            wparsed = parse_ab(wtext)
            warmups[sc] = {"rps": wparsed.get("rps"), "failed": wparsed.get("failed"),
                           "non2xx": wparsed.get("non2xx")}
            print(f"[bench] {label}/{sc} warmup: rps={wparsed.get('rps')} failed={wparsed.get('failed')}", flush=True)
            for conc in concs:
                for r in range(1, runs + 1):
                    text, cmd = run_ab(ab, url, n, conc, ka)
                    parsed = parse_ab(text)
                    parsed.update({"scenario": sc, "keepalive": ka, "conc": conc, "run": r})
                    results.append(parsed)
                    if len(scenario_names) == 1 and raw_prefix == "bench":
                        raw = RAW_DIR / f"bench-{label}-c{conc}-r{r}.txt"
                    else:
                        raw = RAW_DIR / f"{raw_prefix}-{sc}-{label}-c{conc}-r{r}.txt"
                    raw.write_text(f"# cmd: {' '.join(cmd)}\n# server: {label}\n# scenario: {sc}\n\n" + text,
                                   encoding="utf-8")
                    print(f"[bench] {label}/{sc} c={conc} r={r}: rps={parsed.get('rps')} p50={parsed.get('p50')} "
                          f"p95={parsed.get('p95')} p99={parsed.get('p99')} failed={parsed.get('failed')}", flush=True)
                    time.sleep(0.5)
    finally:
        rss = sampler.stop()
    return results, warmups, rss


def medians(results, scenario_names, concs):
    """按 scenario → conc 汇总中位数（rps / p50 / p95 / p99 / meanMs）与失败累计。"""
    out = {}
    for sc in scenario_names:
        by_conc = {}
        for conc in concs:
            rs = [x for x in results if x["scenario"] == sc and x["conc"] == conc]
            if not rs:
                continue

            def med(key):
                vals = [x[key] for x in rs if x.get(key) is not None]
                return round(statistics.median(vals), 2) if vals else None

            by_conc[str(conc)] = {
                "rpsMedian": med("rps"),
                "rpsRuns": [x.get("rps") for x in rs],
                "p50": med("p50"),
                "p95": med("p95"),
                "p99": med("p99"),
                "meanMs": med("meanMs"),
                "failedTotal": sum((x.get("failed") or 0) for x in rs),
                "non2xxTotal": sum((x.get("non2xx") or 0) for x in rs),
                "completeTotal": sum((x.get("complete") or 0) for x in rs),
            }
        out[sc] = by_conc
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--quick", action="store_true")
    ap.add_argument("--servers", default="owc,tomcat-10.1.63,tomcat-11.0.30")
    ap.add_argument("--jvm-opts", default="-Xms512m -Xmx512m")
    ap.add_argument("--n", type=int, default=None, help="每轮请求数（默认 100000；--quick 时 20000）")
    ap.add_argument("--runs", type=int, default=None, help="每档并发轮数（默认 3；--quick 时 1）")
    ap.add_argument("--warmup", type=int, default=None, help="每场景预热请求数（默认 20000；--quick 时 5000）")
    ap.add_argument("--conc", default=None, help="并发梯度，逗号分隔（默认 16,32,64；--quick 时 16,32）")
    ap.add_argument("--scenarios", default="dynamic",
                    help="场景列表，逗号分隔（可选: " + ",".join(SCENARIOS) + "；默认 dynamic）")
    ap.add_argument("--raw-prefix", default="bench",
                    help="原始输出文件名前缀；扩展运行请用如 bench-20261226 以免覆盖历史 raw")
    ap.add_argument("--out", default=None)
    args = ap.parse_args()

    ab = shutil.which("ab")
    if not ab:
        raise SystemExit("未找到 ab（ApacheBench）")
    scenario_names = [s.strip() for s in args.scenarios.split(",") if s.strip()]
    for s in scenario_names:
        if s not in SCENARIOS:
            raise SystemExit("未知场景: " + s + "（可选: " + ",".join(SCENARIOS) + "）")
    if not scenario_names:
        raise SystemExit("--scenarios 不能为空")
    if args.conc:
        concs = [int(x) for x in args.conc.split(",") if x.strip()]
    else:
        concs = [16, 32] if args.quick else [16, 32, 64]
    if not concs:
        raise SystemExit("--conc 不能为空")
    n = args.n if args.n is not None else (20000 if args.quick else 100000)
    runs = args.runs if args.runs is not None else (1 if args.quick else 3)
    warmup = args.warmup if args.warmup is not None else (5000 if args.quick else 20000)

    # 夹具检查
    for label in args.servers.split(","):
        if label != "owc" and label not in TOMCAT_DIRS:
            raise SystemExit("未知 server: " + label)
    missing = [l for l in args.servers.split(",") if l != "owc" and not TOMCAT_DIRS[l].is_dir()]
    if missing:
        print(f"[bench] 缺少 Tomcat 夹具 {missing}，运行 scripts/setup-test-fixtures.sh …", flush=True)
        r = run(["bash", str(ROOT / "scripts" / "setup-test-fixtures.sh")], timeout=3600)
        if r.returncode != 0:
            sys.stderr.write(r.stdout[-1500:] + r.stderr[-1500:])
            raise SystemExit("夹具准备失败")
    if not (ROOT / "owc-bootstrap" / "target" / "classes").exists() or not (ROOT / "target" / "runtime-classpath.txt").exists():
        r = run(["mvn", "-B", "-q", "install", "-DskipTests"], timeout=900)
        if r.returncode != 0:
            raise SystemExit("mvn install 失败")
    runtime_cp = ensure_runtime_cp()
    war = build_bench_war(runtime_cp)

    runs_root = ROOT / "target" / "bench"
    shutil.rmtree(runs_root, ignore_errors=True)
    runs_root.mkdir(parents=True, exist_ok=True)
    RAW_DIR.mkdir(parents=True, exist_ok=True)

    summary = {
        "date": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "host": {
            "os": f"{os.uname().sysname} {os.uname().release}",
            "machine": os.uname().machine,
            "cpu": run(["sysctl", "-n", "machdep.cpu.brand_string"]).stdout.strip() if shutil.which("sysctl") else None,
            "memoryGB": round(os.sysconf("SC_PAGE_SIZE") * os.sysconf("SC_PHYS_PAGES") / 1024**3, 1),
        },
        "jvm": {"opts": args.jvm_opts, "version": (lambda r: first_line(r.stdout + r.stderr))(run(["java", "-version"])) if shutil.which("java") else None},
        "tool": {"ab": (lambda r: first_line(r.stdout + r.stderr))(run([ab, "-V"])) if ab else None},
        "method": {
            "war": "bench.war: demo.BenchServlet GET /bench/hello -> 200 'bench-ok\\n' (12 bytes, text/plain); "
                   "GET /bench/json -> JSON; /bench/static/1kb.txt (1024 B); /bench/static/100kb.txt (102400 B)",
            "scenarios": {sc: {"path": SCENARIOS[sc]["path"], "keepalive": SCENARIOS[sc]["keepalive"],
                               "desc": SCENARIOS[sc]["desc"]} for sc in scenario_names},
            "load": "ab -k (keep-alive; dynamic-noka omits -k), warmup " + str(warmup) +
                    " req per scenario, " + str(n) + " req/run x " + str(runs) + " runs per concurrency per scenario",
            "concurrencies": concs,
            "rss": "ps -o rss= -p <pid>, sampled every 0.2s during the whole server benchmark (start/peak/end; macOS KB/1024)",
            "rawPrefix": args.raw_prefix,
            "connector": {"owcMaxThreads": 128, "owcMaxQueueSize": 200, "tomcatMaxThreads": 200, "tomcatMaxQueueSize": 100, "acceptCount": 100, "maxConnections": 8192, "maxKeepAliveRequests": 100000, "connectionTimeoutMs": 20000},
            "owc": {"accessLog": "disabled", "deploy": "Bootstrap auto-deploy <baseDir>/apps/bench.war"},
            "tomcat": {"accessLog": "default (disabled)", "serverXml": "default HTTP Connector attributes as above; default webapps removed"},
        },
        "servers": {},
    }

    for label in args.servers.split(","):
        port = free_port()
        print(f"\n[bench] ===== {label} (port {port}) =====", flush=True)
        if label == "owc":
            proc, log, log_path = start_owc(port, runtime_cp, args.jvm_opts, war, runs_root)
        else:
            proc, log, log_path = start_tomcat(label, TOMCAT_DIRS[label], port, args.jvm_opts, war, runs_root)
        base_url = f"http://127.0.0.1:{port}"
        first_sc = scenario_names[0]
        first_url = base_url + SCENARIOS[first_sc]["path"]
        try:
            expect = b"bench-ok" if first_sc == "dynamic" else b""
            ready = wait_ready(first_url, proc, timeout=120, expect=expect)
            if not ready:
                tail = log_path.read_text(errors="replace")[-2000:] if log_path.exists() else ""
                raise SystemExit(f"{label} 未就绪；日志尾部:\n{tail}")
            results, warmups, rss = benchmark_server(label, base_url, proc, ab, scenario_names, concs,
                                                     n, runs, warmup, args.raw_prefix)
            summary["servers"][label] = {
                "port": port,
                "rssMB": rss["rssEndMB"],
                **rss,
                "warmups": warmups,
                "results": results,
                "medians": medians(results, scenario_names, concs),
            }
        finally:
            stop_server(proc, log)

    out = pathlib.Path(args.out) if args.out else RAW_DIR / "benchmark-summary.json"
    out.write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\n[bench] summary → {out}")

    print("\n[bench] ===== MEDIANS (rps / p50 / p95 / p99) =====")
    names = list(summary["servers"].keys())
    for sc in scenario_names:
        print(f"-- scenario {sc} ({SCENARIOS[sc]['desc']}) --")
        for conc in concs:
            line = f"c={conc:<3}"
            for name in names:
                m = summary["servers"][name]["medians"].get(sc, {}).get(str(conc), {})
                line += f" | {name}: {m.get('rpsMedian')} rps, p50={m.get('p50')}ms p95={m.get('p95')}ms p99={m.get('p99')}ms, fail={m.get('failedTotal')}"
            print(line)
        print("  RSS: " + " | ".join(
            f"{name}: peak={summary['servers'][name].get('rssPeakMB')}MB end={summary['servers'][name].get('rssEndMB')}MB"
            for name in names))


if __name__ == "__main__":
    main()
