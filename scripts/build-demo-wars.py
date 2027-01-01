#!/usr/bin/env python3
"""构建 OWC 自研 WAR 应用集（owc-demos 独立 Maven 工程）→ dist/demo-wars/*.war。

- **OWC 自研 WAR（随默认发行包）**：root-demo → ROOT.war（默认门户）/ admin-console（OWC 管理台）/
  6 个演示：servlet-demo / jsp-demo / struts2-demo / springmvc-demo / springboot-demo / waf-demo。
  → 输出到 `dist/demo-wars/`，由 build-distribution.py 打包。
- **可选外部演示**：monitoring-demo（JavaMelody 监控应用）→
  `dist/realworld-apps/monitoring-demo.war`；默认发行包不包含它。

之后运行 scripts/build-distribution.py（默认包含 demo-wars 与 ROOT.war）。

用法：cd owc && source scripts/setup-env.sh && python3 scripts/build-demo-wars.py
      --skip-build 仅收集已构建的 target/*.war
"""
import argparse
import pathlib
import re
import shutil
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
DIST = ROOT / "dist"

# iCloud/FileProvider 会在同步目录生成「name 2.war」冲突副本；选取构建产物时忽略（同 build-distribution.py）。
_DUPE_RE = re.compile(r" \d+\.[A-Za-z0-9]+$")


def _is_sync_noise(name: str) -> bool:
    return name == ".DS_Store" or name.startswith("._") or bool(_DUPE_RE.search(name))


def mvn_cmd() -> list[str]:
    """定位 Maven；Windows 上 shutil.which 返回 mvn.cmd，需经 cmd /c 启动。"""
    exe = shutil.which("mvn") or "mvn"
    if sys.platform == "win32" and exe.lower().endswith((".cmd", ".bat")):
        return ["cmd", "/c", exe]
    return [exe]

# OWC 自研 WAR（随交付）：(owc-demos 模块目录, 输出到 dist/demo-wars/ 的文件名)
DEMOS = [
    ("root-demo", "ROOT.war"),
    ("servlet-demo", "servlet-demo.war"),
    ("jsp-demo", "jsp-demo.war"),
    ("struts2-demo", "struts2-demo.war"),
    ("springmvc-demo", "springmvc-demo.war"),
    ("springboot-demo", "springboot-demo.war"),
    ("waf-demo", "waf-demo.war"),
    ("admin-console", "admin-console.war"),
]
# 可选外部演示（默认发行包不包含）→ dist/realworld-apps/
REALWORLD = [
    ("monitoring-demo", "monitoring-demo.war"),
]


def project_version() -> str:
    text = (ROOT / "pom.xml").read_text(encoding="utf-8")
    m = re.search(r"<artifactId>owc-parent</artifactId>\s*<version>([^<]+)</version>", text)
    if not m:
        raise SystemExit("无法从根 pom.xml 解析 owc-parent 版本")
    return m.group(1).strip()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--skip-build", action="store_true")
    args = ap.parse_args()
    version = project_version()
    demos_pom = ROOT / "owc-demos" / "pom.xml"
    if not demos_pom.is_file():
        raise SystemExit("missing owc-demos/pom.xml")

    if not args.skip_build:
        print("[demos] mvn -f owc-demos/pom.xml -B -DskipTests clean package …", flush=True)
        r = subprocess.run([*mvn_cmd(), "-f", str(demos_pom), "-B", "-DskipTests", "clean", "package"],
                           cwd=str(ROOT), capture_output=True, text=True)
        if r.returncode != 0:
            sys.stderr.write(r.stdout[-3000:] + r.stderr[-3000:])
            raise SystemExit(f"owc-demos build failed (exit {r.returncode})")
        for line in r.stdout.splitlines():
            if "Building war:" in line or "BUILD SUCCESS" in line:
                print("  " + line.replace("[INFO] ", ""))

    out = DIST / "demo-wars"
    out.mkdir(parents=True, exist_ok=True)
    expected = {name for _, name in DEMOS}
    for stale in out.glob("*.war"):
        if stale.name not in expected:
            stale.unlink()  # 清理旧产物（例如更名前的文件）
    total = 0
    for demo, war_name in DEMOS:
        target = ROOT / "owc-demos" / demo / "target"
        wars = [p for p in target.glob("*.war") if "sources" not in p.name and "original" not in p.name
                and not _is_sync_noise(p.name)]
        if not wars:
            raise SystemExit(f"missing built war for {demo}: {target}/*.war")
        dst = out / war_name
        shutil.copy2(wars[0], dst)
        total += dst.stat().st_size
        print(f"[demos] {dst.relative_to(ROOT)}  ({dst.stat().st_size / 1048576:.2f} MB)  ← {wars[0].name}")
    print(f"[demos] {len(DEMOS)} WARs, {total / 1048576:.1f} MB → {out.relative_to(ROOT)}")
    # 可选外部演示（默认发行包不包含）→ dist/realworld-apps/
    rw_out = DIST / "realworld-apps"
    rw_out.mkdir(parents=True, exist_ok=True)
    for demo, war_name in REALWORLD:
        target = ROOT / "owc-demos" / demo / "target"
        wars = [p for p in target.glob("*.war") if "sources" not in p.name and "original" not in p.name
                and not _is_sync_noise(p.name)]
        if not wars:
            raise SystemExit(f"missing built war for {demo}: {target}/*.war")
        dst = rw_out / war_name
        shutil.copy2(wars[0], dst)
        print(f"[demos] {dst.relative_to(ROOT)}  ({dst.stat().st_size / 1048576:.2f} MB)  ← {wars[0].name}  [可选外部演示]")
    print("[demos] next: python3 scripts/build-distribution.py --no-build")
    print("[demos] then: python3 scripts/smoke-demo-apps.py")


if __name__ == "__main__":
    main()
