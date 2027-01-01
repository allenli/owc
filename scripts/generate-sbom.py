#!/usr/bin/env python3
"""生成 OWC 发行版 SBOM（CycloneDX 1.5 JSON，含 SHA-256 哈希与 SPDX 许可）。

输入：发行目录 dist/owc-<version>/lib/*.jar（权威运行时 + CLI 依赖集合）。
输出：dist/sbom/owc-<version>.cdx.json；同时写一份到 dist/owc-<version>/sbom/。
用法：cd owc && python3 scripts/generate-sbom.py [--version <version>]

许可口径（供 Apache-2.0 合规）：
  - 自研模块（com.openweb.owc:*）→ Apache-2.0；
  - 第三方运行时库 → 按 group:artifact 映射到 SPDX 许可表达式（见 THIRD_PARTY_LICENSES）；
  - 未登记的新第三方组件 → 输出 WARN 且不臆造许可；发布前必须补齐映射。
"""
import argparse
import hashlib
import os
import json
import pathlib
import re
import sys
import time
import uuid

ROOT = pathlib.Path(__file__).resolve().parent.parent
DIST = ROOT / "dist"
SELF_MODULES = {"owc-bootstrap", "owc-cli", "owc-distribution", "owc-core", "owc-network", "owc-http",
                "owc-connector", "owc-container", "owc-servlet", "owc-session", "owc-classloader",
                "owc-deployer", "owc-management", "owc-security", "owc-monitor", "owc-jsp",
                "owc-websocket"}
PROJECT_LICENSE = "Apache-2.0"
# 键为 Maven group:artifact（不锁版本，升级版本后仍适用）；值为 CycloneDX 可用的 SPDX 表达式。
# 新增/升级第三方依赖时，同步更新本表与 THIRD-PARTY-NOTICES.md、docs/design/technology-selection.md。
THIRD_PARTY_LICENSES = {
    "org.ow2.asm:asm": "BSD-3-Clause",
    "org.glassfish.expressly:expressly": "EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0",
    "com.fasterxml.jackson.core:jackson-annotations": "Apache-2.0",
    "com.fasterxml.jackson.core:jackson-core": "Apache-2.0",
    "com.fasterxml.jackson.core:jackson-databind": "Apache-2.0",
    "jakarta.annotation:jakarta.annotation-api": "EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0",
    "jakarta.authentication:jakarta.authentication-api": "EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0",
    "jakarta.el:jakarta.el-api": "EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0",
    "jakarta.servlet:jakarta.servlet-api": "EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0",
    "jakarta.servlet.jsp:jakarta.servlet.jsp-api": "EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0",
    "jakarta.websocket:jakarta.websocket-api": "EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0",
    "jakarta.websocket:jakarta.websocket-client-api": "EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0",
    "ch.qos.logback:logback-classic": "EPL-2.0 OR LGPL-2.1-only",
    "ch.qos.logback:logback-core": "EPL-2.0 OR LGPL-2.1-only",
    "info.picocli:picocli": "Apache-2.0",
    "org.slf4j:slf4j-api": "MIT",
}


def project_version() -> str:
    text = (ROOT / "pom.xml").read_text(encoding="utf-8")
    m = re.search(r"<artifactId>owc-parent</artifactId>\s*<version>([^<]+)</version>", text)
    if not m:
        raise SystemExit("无法从根 pom.xml 解析 owc-parent 版本")
    return m.group(1).strip()


def sha256(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def dependency_coords(jar: pathlib.Path):
    """从 maven 仓库路径（.../repository/<group path>/<artifact>/<version>/<file>.jar）推导 g:a:v。"""
    s = jar.as_posix()
    marker = "/repository/"
    if marker in s:
        rest = s.split(marker, 1)[1].split("/")
        if len(rest) >= 4:
            group = ".".join(rest[:-3])
            artifact = rest[-3]
            version = rest[-2]
            return group, artifact, version
    # 自研模块：<artifact>-<version>.jar（版本形如 0.x.y-SNAPSHOT 或 x.y.z）
    m = re.match(r"^(owc-[a-z]+)-(\d+\.\d+\.\d+(?:-[A-Za-z0-9.]+)?)\.jar$", jar.name)
    if m:
        return "com.openweb.owc", m.group(1), m.group(2)
    return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--version", default=None)
    args = ap.parse_args()
    version = args.version or project_version()
    lib = DIST / f"owc-{version}" / "lib"
    if not lib.is_dir():
        raise SystemExit(f"missing {lib}; run scripts/build-distribution.py first")

    # 建立 文件名 → (group, artifact, version) 映射（来自 m2 绝对路径的 classpath 文件）
    name_map = {}
    for cp in (ROOT / "target" / "runtime-classpath.txt", ROOT / "target" / "cli-classpath.txt"):
        if not cp.is_file():
            continue
        for entry in cp.read_text().strip().split(os.pathsep):
            if not entry.endswith(".jar"):
                continue
            path = pathlib.Path(entry)
            c = dependency_coords(path)
            if c is not None:
                name_map[path.name] = c

    components = []
    unknown_licenses = []
    license_counts = {}
    for jar in sorted(lib.glob("*.jar")):
        coords = name_map.get(jar.name) or dependency_coords(jar)
        if coords is None:
            print(f"[sbom] WARN: cannot derive coordinates for {jar.name}", file=sys.stderr)
            continue
        group, artifact, ver = coords
        is_self = group == "com.openweb.owc"
        purl = f"pkg:maven/{group}/{artifact}@{ver}"
        comp = {
            "type": "application" if is_self else "library",
            "bom-ref": purl,
            "group": group,
            "name": artifact,
            "version": ver,
            "purl": purl,
            "scope": "required",
            "hashes": [{"alg": "SHA-256", "content": sha256(jar)}],
        }
        license_expr = PROJECT_LICENSE if is_self else THIRD_PARTY_LICENSES.get(f"{group}:{artifact}")
        if license_expr:
            comp["licenses"] = [{"expression": license_expr}]
            license_counts[license_expr] = license_counts.get(license_expr, 0) + 1
        else:
            unknown_licenses.append(f"{group}:{artifact}@{ver}")
        if is_self:
            comp["description"] = "OpenWeb Container module"
            comp["publisher"] = "OpenWeb"
        components.append(comp)

    self_count = sum(1 for c in components if c["type"] == "application")
    third_count = len(components) - self_count
    bom = {
        "bomFormat": "CycloneDX",
        "specVersion": "1.5",
        "serialNumber": "urn:uuid:" + str(uuid.uuid4()),
        "version": 1,
        "metadata": {
            "timestamp": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "tools": {"components": [{"type": "application", "name": "owc-generate-sbom", "version": version}]},
            "component": {
                "type": "application",
                "bom-ref": f"owc@{version}",
                "name": "owc",
                "version": version,
                "description": "OpenWeb Container (OWC) — 自研 Java Web 容器与运行中间件",
                "licenses": [{"expression": PROJECT_LICENSE}],
                "copyright": "Copyright 2026-2027 OpenWeb Container Project",
            },
        },
        "properties": [
            {"name": "owc:sbom-scope",
             "value": "runtime lib/ (self modules + third-party libraries); demo WAR third-party libraries are documented in THIRD-PARTY-NOTICES.md"},
            {"name": "owc:project-license", "value": PROJECT_LICENSE},
        ],
        "components": components,
    }

    out_dir = DIST / "sbom"
    out_dir.mkdir(parents=True, exist_ok=True)
    out = out_dir / f"owc-{version}.cdx.json"
    out.write_text(json.dumps(bom, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    # 同时放入发行目录 sbom/
    sbom_in_home = DIST / f"owc-{version}" / "sbom"
    sbom_in_home.mkdir(exist_ok=True)
    (sbom_in_home / out.name).write_text(out.read_text(encoding="utf-8"), encoding="utf-8")

    if unknown_licenses:
        print("[sbom] WARN: missing license mapping for: " + ", ".join(unknown_licenses), file=sys.stderr)
    license_summary = ", ".join(f"{k}={v}" for k, v in sorted(license_counts.items()))
    print(f"[sbom] components={len(components)} (self={self_count}, third-party={third_count}) licenses=({license_summary}) → {out.relative_to(ROOT)}")
    print(f"[sbom] copy → {sbom_in_home.relative_to(ROOT)}")


if __name__ == "__main__":
    main()
