#!/usr/bin/env python3
"""OWC 工程门禁编排（本地 / CI 通用；只编排、不重复实现检查逻辑）。

顺序（`--list` 可打印计划）：
  1. check-docs.py           必需  文档一致性（相对链接 / 模块命名 / 版本 / 端口）
  2. check-config-docs.py    必需  配置参考一致性（模板/参考 JSONC/配置文档/管理台 schema/WAF·系统属性键覆盖；发行物含 CONFIGURATION.md）
  3. check-version.py        必需  版本一致性（版本变更联动：pom/Version.java/文档/门户/dist sha 回写/旧版本残留）
  4. check-module-deps.py    必需  模块依赖白名单 / 无环
  5. check-tck.py            可选  **默认不跑**（`--with-tck` 启用）：TCK-G 静态一致性
                                  门禁——校验 TCK 结果 JSON / 当前文档数字与标签 / runner verdict
                                  （不重跑 TCK；全量 TCK 由 `tck/run-all.sh` 在发布前/受控环境执行）。
  6. cve-scan.py             可选  **默认不跑**（避免每次重写 docs/security/cve-scan-raw.json）：
                                  注意：cve-scan.py 自身默认 strict（任一 OSV 查询失败 → 记录 errors、非 0 退出）；
                                  --with-cve：跑并 informational（cve-scan 非 0/有漏洞 → WARN 不阻断）；
                                  --strict-cve：跑，扫描失败或有漏洞 → FAIL；
                                  --skip-cve：显式跳过（默认已跳过；与 --with-cve 同用时以跳过为准）。
                                  启用时先备份并在结束后恢复 docs/security/cve-scan-raw.json，
                                  新扫描结果另存 target/ci-gates/cve-scan-raw.json（不污染已跟踪文档）。
  7. mvn -B clean verify     可选  --with-verify（耗时；会 clean target/）
  8. scripts/smoke-*.py      可选  --with-smokes / --smokes LIST（仅当 dist/owc-* 存在，否则 SKIP）

退出码：0 = 无 FAIL；1 = 至少一个必需步骤 FAIL（WARN/SKIP 不阻断）。

用法（项目根执行；先 source scripts/setup-env.sh 以便找到 JDK / mvn）：
  cd owc && source scripts/setup-env.sh
  python3 scripts/ci-gates.py                          # 基础门禁：docs + module-deps（CVE 默认不跑）
  python3 scripts/ci-gates.py --with-cve               # 追加 CVE（informational；不改写 docs/security）
  python3 scripts/ci-gates.py --strict-cve             # CVE 失败 / 发现漏洞 → FAIL（推荐用于发布门禁）
  python3 scripts/ci-gates.py --with-tck               # 追加 TCK-G 静态一致性检查（不重跑 TCK）
  python3 scripts/ci-gates.py --with-verify            # 追加 mvn -B clean verify
  python3 scripts/ci-gates.py --with-smokes            # 追加全部 scripts/smoke-*.py（需有 dist）
  python3 scripts/ci-gates.py --smokes smoke-distribution.py,smoke-demo-apps.py
  python3 scripts/ci-gates.py --list                   # 只列出计划步骤
  python3 scripts/ci-gates.py --verbose                # 打印每一步完整输出

Make 入口：`make gates`（基础模式）、`make gates-cve`（--with-cve）、`make gates-tck`（--with-tck）、
          `make gates-verify`、`make smokes`。
说明：cve-scan.py 自身会写 docs/security/cve-scan-raw.json；本脚本在启用 CVE 时负责备份/恢复，
      并把新结果另存 target/ci-gates/（target/ 为构建产物目录）。
"""
import argparse
import os
import pathlib
import re
import shutil
import subprocess
import sys
import time

ROOT = pathlib.Path(__file__).resolve().parent.parent
SCRIPTS = ROOT / "scripts"
DIST = ROOT / "dist"

STATUS_ORDER = ("PASS", "FAIL", "WARN", "SKIP")


def _py() -> str:
    return sys.executable or "python3"


def discover_smokes(spec):
    """返回 scripts/smoke-*.py 的文件名列表；spec=None/'all' 表示全部。"""
    all_smokes = sorted(p.name for p in SCRIPTS.glob("smoke-*.py"))
    if spec is None or spec.strip().lower() in ("", "all"):
        return all_smokes
    chosen = []
    for raw in spec.split(","):
        name = raw.strip()
        if not name:
            continue
        if not name.endswith(".py"):
            name += ".py"
        if name not in all_smokes and not name.startswith("smoke-") and ("smoke-" + name) in all_smokes:
            name = "smoke-" + name
        if name not in all_smokes:
            raise SystemExit("未知 smoke: %s（可选: %s）" % (raw.strip(), ", ".join(all_smokes)))
        if name not in chosen:
            chosen.append(name)
    return chosen


def build_plan(args):
    """按执行顺序构造步骤计划；skip 字段表示显式跳过（仍会出现在汇总里）。"""
    py = _py()
    plan = [
        {"key": "docs", "name": "check-docs", "cmd": [py, str(SCRIPTS / "check-docs.py")]},
        {"key": "config", "name": "check-config-docs", "cmd": [py, str(SCRIPTS / "check-config-docs.py")]},
        {"key": "version", "name": "check-version", "cmd": [py, str(SCRIPTS / "check-version.py")]},
        {"key": "deps", "name": "check-module-deps", "cmd": [py, str(SCRIPTS / "check-module-deps.py")]},
    ]
    if args.with_tck:
        plan.append({"key": "tck", "name": "check-tck", "cmd": [py, str(SCRIPTS / "check-tck.py")]})
    else:
        plan.append({"key": "tck", "name": "check-tck",
                     "skip": "默认跳过（--with-tck 启用；静态核对 TCK 结果/文档一致性，不重跑 TCK）"})
    run_cve = (args.with_cve or args.strict_cve) and not args.skip_cve
    if not run_cve:
        reason = "--skip-cve" if args.skip_cve else "默认跳过（--with-cve / --strict-cve 启用）"
        plan.append({"key": "cve", "name": "cve-scan", "skip": reason})
    else:
        plan.append({"key": "cve", "name": "cve-scan", "cmd": [py, str(SCRIPTS / "cve-scan.py")]})
    if args.with_verify:
        plan.append({"key": "verify", "name": "mvn-verify",
                     "cmd": [shutil.which("mvn") or "mvn", "-B", "clean", "verify"]})
    if args.with_smokes or args.smokes:
        smokes = discover_smokes(args.smokes)
        dist_ok = DIST.is_dir() and any(DIST.glob("owc-*"))
        for s in smokes:
            if not dist_ok:
                plan.append({"key": "smoke", "name": s[:-3],
                             "skip": "dist/ 无 owc-* 发行产物（先 scripts/build-distribution.py）"})
            else:
                plan.append({"key": "smoke", "name": s[:-3], "cmd": [py, str(SCRIPTS / s)]})
    return plan


def _to_text(value) -> str:
    if value is None:
        return ""
    if isinstance(value, bytes):
        return value.decode("utf-8", "replace")
    return value


def execute(step, timeout: int):
    """运行一个步骤；返回 (rc, output, elapsed)。超时 rc=124，找不到命令 rc=127。"""
    cmd = [str(c) for c in step["cmd"]]
    env = dict(os.environ)
    env.setdefault("PYTHONUNBUFFERED", "1")
    t0 = time.time()
    try:
        r = subprocess.run(cmd, cwd=str(ROOT), capture_output=True, text=True,
                           encoding="utf-8", errors="replace", timeout=timeout, env=env)
        out = (r.stdout or "") + (("\n" + r.stderr) if r.stderr else "")
        return r.returncode, out, time.time() - t0
    except subprocess.TimeoutExpired as e:
        out = _to_text(e.stdout) + _to_text(e.stderr)
        return 124, out + "\n[ci-gates] TIMEOUT after %ss" % timeout, time.time() - t0
    except OSError as e:
        return 127, "[ci-gates] 无法执行: %s" % e, time.time() - t0


def execute_cve_preserving(step, timeout: int):
    """运行 cve-scan.py，但保持 docs/security/cve-scan-raw.json 原样（备份→运行→恢复）。

    cve-scan.py 硬编码写入 docs/security/cve-scan-raw.json；为避免每次门禁重写已跟踪文档，
    这里快照原文件，运行后恢复，并把本次新结果另存 target/ci-gates/cve-scan-raw.json。
    """
    raw = ROOT / "docs" / "security" / "cve-scan-raw.json"
    backup = raw.read_bytes() if raw.exists() else None
    new = None
    try:
        rc, out, elapsed = execute(step, timeout)
        new = raw.read_bytes() if raw.exists() else None
    finally:
        try:
            if backup is not None:
                raw.write_bytes(backup)
            elif raw.exists():
                raw.unlink()
        except OSError:
            pass
    if new is not None:
        saved_dir = ROOT / "target" / "ci-gates"
        saved_dir.mkdir(parents=True, exist_ok=True)
        saved = saved_dir / "cve-scan-raw.json"
        saved.write_bytes(new)
        out = (out or "") + ("\n[ci-gates] cve-scan 输出另存: %s；docs/security/cve-scan-raw.json 已恢复原样"
                             % saved)
    return rc, out, elapsed


def evaluate(step, rc: int, out: str, args):
    """把 (rc, output) 映射为 PASS/FAIL/WARN/SKIP + 说明。"""
    if step.get("skip"):
        return "SKIP", step["skip"]
    if step["key"] == "cve":
        # cve-scan.py 的 summary 行：`[cve] scanned=N findings=M errors=K → ...`（errors 只计查询失败，不计最终 ERROR 行）
        m = re.search(r"\[cve\] scanned=(\d+) findings=(\d+)(?: errors=(\d+))?", out)
        scanned = int(m.group(1)) if m else 0
        findings = int(m.group(2)) if m else None
        errors = (int(m.group(3)) if m and m.group(3) is not None
                  else len(re.findall(r"\[cve\] ERROR", out)))
        if rc != 0 or scanned == 0 or errors > 0:
            note = "CVE 扫描不完整（rc=%s, scanned=%s, errors=%s）" % (rc, scanned, errors)
            if args.strict_cve:
                return "FAIL", note + "；--strict-cve 阻断"
            return "WARN", note + "；informational（--strict-cve 可阻断）"
        if findings:
            note = "scanned=%s, findings=%s" % (scanned, findings)
            if args.strict_cve:
                return "FAIL", note + "；--strict-cve 阻断"
            return "WARN", note + "；informational（--strict-cve 可阻断）"
        return "PASS", "scanned=%s, findings=0%s" % (
            scanned, "（--strict-cve）" if args.strict_cve else "（informational）")
    if rc == 0:
        return "PASS", ""
    return "FAIL", "rc=%s" % rc


def emit_output(out: str, ok: bool, verbose: bool, tail: int):
    text = (out or "").rstrip()
    if not text:
        return
    if verbose:
        print(text)
        return
    lines = [ln for ln in text.splitlines() if ln.strip()]
    limit = tail if ok else max(tail, 40)
    if len(lines) > limit:
        print("    …（省略 %d 行；--verbose 查看完整输出）" % (len(lines) - limit))
    for ln in lines[-limit:]:
        print("    " + ln)


def print_plan(plan):
    for i, st in enumerate(plan, 1):
        if st.get("skip"):
            print("  %2d. %-22s SKIP  %s" % (i, st["name"], st["skip"]))
            continue
        kind = "informational" if st["key"] == "cve" else "required"
        print("  %2d. %-22s %-13s %s" % (i, st["name"], kind, " ".join(st["cmd"])))


def main(argv=None):
    ap = argparse.ArgumentParser(
        description="OWC 工程门禁编排：check-docs / check-config-docs / check-version / check-module-deps / check-tck(可选) / CVE(informational) / mvn verify / smoke",
        epilog="退出码：0=无 FAIL；1=至少一个必需步骤 FAIL。WARN/SKIP 不阻断。")
    ap.add_argument("--with-cve", action="store_true",
                    help="追加 cve-scan.py（informational；结果另存 target/ci-gates/，不改写 docs/security）")
    ap.add_argument("--skip-cve", action="store_true",
                    help="显式跳过 cve-scan.py（默认已跳过；与 --with-cve 同用时以跳过为准）")
    ap.add_argument("--strict-cve", action="store_true",
                    help="追加 cve-scan.py 且扫描失败或发现漏洞 → FAIL（隐含 --with-cve）")
    ap.add_argument("--with-tck", action="store_true",
                    help="追加 scripts/check-tck.py（TCK-G 静态一致性：结果 JSON / 文档数字标签 / runner verdict；不重跑 TCK）")
    ap.add_argument("--with-verify", action="store_true",
                    help="追加 mvn -B clean verify（耗时，会 clean target/）")
    ap.add_argument("--with-smokes", action="store_true",
                    help="追加全部 scripts/smoke-*.py（仅当 dist/owc-* 存在；否则 SKIP）")
    ap.add_argument("--smokes", default=None,
                    help="逗号分隔 smoke 文件名（如 smoke-distribution.py,smoke-demo-apps.py；all=全部；隐含 --with-smokes）")
    ap.add_argument("--timeout", type=int, default=3600, help="单步超时秒数（默认 3600）")
    ap.add_argument("--tail", type=int, default=12, help="非 verbose 时每步输出尾行数（默认 12；失败时 40）")
    ap.add_argument("--verbose", "-v", action="store_true", help="打印每一步完整输出")
    ap.add_argument("--list", action="store_true", help="只打印计划步骤并退出（不执行）")
    args = ap.parse_args(argv)

    plan = build_plan(args)
    print("[ci-gates] root: %s" % ROOT)
    print("[ci-gates] python: %s" % _py())
    if args.list:
        print("[ci-gates] 计划步骤（%d）:" % len(plan))
        print_plan(plan)
        return 0

    print("[ci-gates] 计划步骤（%d）:" % len(plan))
    print_plan(plan)

    results = []
    run_t0 = time.time()
    for i, step in enumerate(plan, 1):
        name = step["name"]
        if step.get("skip"):
            results.append({"name": name, "status": "SKIP", "rc": None,
                            "elapsed": 0.0, "note": step["skip"]})
            print("\n==> [%d/%d] %s — SKIP（%s）" % (i, len(plan), name, step["skip"]), flush=True)
            continue
        print("\n==> [%d/%d] %s\n    $ %s" % (i, len(plan), name, " ".join(str(c) for c in step["cmd"])),
              flush=True)
        if step["key"] == "cve":
            rc, out, elapsed = execute_cve_preserving(step, args.timeout)
        else:
            rc, out, elapsed = execute(step, args.timeout)
        status, note = evaluate(step, rc, out, args)
        emit_output(out, status in ("PASS", "WARN"), args.verbose, args.tail)
        print("    -> %s (%.2fs)%s" % (status, elapsed, (" — " + note) if note else ""), flush=True)
        results.append({"name": name, "status": status, "rc": rc,
                        "elapsed": elapsed, "note": note})

    total = time.time() - run_t0
    counts = {k: sum(1 for r in results if r["status"] == k) for k in STATUS_ORDER}
    failed = counts["FAIL"] > 0
    print("\n" + "=" * 78)
    print("ci-gates summary  (root: %s)" % ROOT)
    print("-" * 78)
    for r in results:
        rc = "-" if r["rc"] is None else str(r["rc"])
        note = ("  " + r["note"]) if r["note"] else ""
        print("  [%-4s] %-24s %7.2fs  rc=%-3s%s" % (r["status"], r["name"], r["elapsed"], rc, note))
    print("-" * 78)
    print("  result: %s — %d passed, %d failed, %d warn, %d skipped  (total %.2fs)" % (
        "FAIL" if failed else "PASS", counts["PASS"], counts["FAIL"], counts["WARN"], counts["SKIP"], total))
    print("=" * 78)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
