#!/usr/bin/env python3
"""打印 OWC 项目版本（单一事实源：根 pom.xml）。

供 workflows / 发行脚本在运行时派生版本号，避免在 CI YAML / 包规格 / 构建脚本里硬编码 `0.8.x`
（R9-TEST-03：`check-version.py` 会扫描 scripts/、.github/workflows/、packaging/ 中的版本字面量）。

用法（项目根）：
  python3 scripts/project-version.py          # 例如 <major>.<minor>.<patch>
  python3 scripts/project-version.py --full   # 同默认（含 -SNAPSHOT 等后缀，若有）
退出码：0=成功；1=无法解析 pom.xml。
"""
import pathlib
import sys
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parent.parent


def project_version(root=None) -> str:
    """返回根 pom.xml 的 <version>（优先 project/<version>，否则 parent/<version>）。"""
    base = pathlib.Path(root) if root is not None else ROOT
    pom = base / "pom.xml"
    tree = ET.parse(pom)
    r = tree.getroot()
    v = r.find("{*}version")
    if v is None:
        v = r.find("{*}parent/{*}version")
    if v is None or not (v.text or "").strip():
        raise SystemExit(f"无法从 {pom} 解析 <version>（project 或 parent）")
    return v.text.strip()


def main(argv=None) -> int:
    argv = list(sys.argv[1:] if argv is None else argv)
    for a in argv:
        if a not in ("--full",):
            print(f"project-version.py: 未知参数 {a!r}（仅支持 --full）", file=sys.stderr)
            return 2
    print(project_version())
    return 0


if __name__ == "__main__":
    sys.exit(main())
