#!/usr/bin/env python3
"""OWC 配置参考一致性门禁（Configuration Reference gate）。

检查：
1. 发行模板 `conf/server.json` 所有键均在 `conf/server.reference.jsonc` 与 `docs/deployment/configuration.md` 中记录；
2. `server.reference.jsonc` 去注释后可解析为 JSON，且模板同名键的默认值与模板一致；
3. 管理台 schema（AdminConsoleServlet.buildSchema，108 字段；12 组 / 即时 2 / 重启 106）全部键在配置文档中出现，且模板同名键的默认值一致；
4. 配置文档覆盖必需 raw 键（TLS/SNI、HTTP/2、JDBC、JMX、JSP limits、WAF 扩展/CRS、host 扩展等）与系统属性清单；
5. 参考文件/场景示例/WAF 示例均为合法 JSONC（去注释后可解析）；
6. 模板/发行物（若存在）包含配置参考/示例文件；`CONFIGURATION.md`（若 dist 存在）与本文一致。

当前口径（OWC-CONFIG2，2026-12-30）：模板 `conf/server.json` 102 叶子（99 标量 + 3 空数组），
参考 `conf/server.reference.jsonc` 225 叶子；已删除 `server.securityHeaders`、`server.directoryListing`、
`host.appBase`、`session.idGenerator`、`waf.update.onFailure`（不再要求出现在参考/文档）；
`accessLog.rotateSizeMb`/`accessLog.keepFiles` 为新增可选 raw 键（参考/文档必含，模板不含）。

用法：python3 scripts/check-config-docs.py
退出码：0 通过；1 失败。
"""
from __future__ import annotations

import json
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
DIST_TEMPLATE = ROOT / "owc-distribution" / "src" / "main" / "dist"
REFERENCE = DIST_TEMPLATE / "conf" / "server.reference.jsonc"
TEMPLATE = DIST_TEMPLATE / "conf" / "server.json"
DOC = ROOT / "docs" / "deployment" / "configuration.md"
ADMIN = ROOT / "owc-demos" / "admin-console" / "src" / "main" / "java" / "com" / "openweb" / "owc" / "demos" / "admin" / "AdminConsoleServlet.java"

errors: list[str] = []
notes: list[str] = []


def fail(msg: str) -> None:
    errors.append(msg)


def strip_jsonc(text: str) -> str:
    """去掉 // 与 /* */ 注释（感知字符串与转义，不改变字符串内的 //）。"""
    out: list[str] = []
    i = 0
    n = len(text)
    in_str = False
    esc = False
    while i < n:
        c = text[i]
        if in_str:
            out.append(c)
            if esc:
                esc = False
            elif c == "\\":
                esc = True
            elif c == '"':
                in_str = False
            i += 1
            continue
        if c == '"':
            in_str = True
            out.append(c)
            i += 1
            continue
        if c == "/" and i + 1 < n and text[i + 1] == "/":
            j = text.find("\n", i + 2)
            i = n if j < 0 else j
            continue
        if c == "/" and i + 1 < n and text[i + 1] == "*":
            j = text.find("*/", i + 2)
            if j < 0:
                raise ValueError("unterminated block comment")
            i = j + 2
            continue
        out.append(c)
        i += 1
    return "".join(out)


def load_jsonc(path: pathlib.Path):
    text = path.read_text(encoding="utf-8")
    return json.loads(strip_jsonc(text))


def flatten(obj, prefix: str = "") -> dict[str, object]:
    """叶子路径 -> 值；空数组视为叶子；非空数组展开为 [i]（但在 base_keys 中归一化）。"""
    out: dict[str, object] = {}
    if isinstance(obj, dict):
        for k, v in obj.items():
            out.update(flatten(v, f"{prefix}.{k}" if prefix else k))
    elif isinstance(obj, list):
        if not obj:
            out[prefix] = []
        else:
            for i, v in enumerate(obj):
                out.update(flatten(v, f"{prefix}[{i}]"))
    else:
        out[prefix] = obj
    return out


def base_key(path: str) -> str:
    """把数组下标归一化为 []，用于文档/参考键覆盖比较（如 protocols[0] -> protocols[]）。"""
    return re.sub(r"\[\d+\]", "[]", path)


def fmt(v: object) -> str:
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, str):
        return '"' + v + '"'
    if isinstance(v, list):
        return "[]"
    return str(v)


def main() -> int:
    for p in (REFERENCE, TEMPLATE, DOC, ADMIN):
        if not p.is_file():
            fail(f"缺少文件：{p.relative_to(ROOT)}")
    if errors:
        return report()

    template = json.loads(TEMPLATE.read_text(encoding="utf-8"))
    template_leaves = flatten(template)
    try:
        reference = load_jsonc(REFERENCE)
    except Exception as e:  # noqa: BLE001
        fail(f"参考 JSONC 解析失败：{REFERENCE.relative_to(ROOT)}: {e}")
        return report()
    ref_leaves = flatten(reference)
    doc = DOC.read_text(encoding="utf-8")

    # --- 1) 模板键 ⊆ 参考 & 文档 ---
    for path in template_leaves:
        if path not in ref_leaves:
            fail(f"模板键未出现在参考 JSONC：{path}")
        if path not in doc:
            fail(f"模板键未出现在配置文档：{path}")

    # --- 2) 模板同名键默认值一致 ---
    for path, val in template_leaves.items():
        if path in ref_leaves and ref_leaves[path] != val:
            fail(f"参考 JSONC 默认值与模板不一致：{path}（模板={val!r}，参考={ref_leaves[path]!r}）")

    # --- 3) 管理台 schema ---
    admin_src = ADMIN.read_text(encoding="utf-8")
    marker = "private static List<Map<String, Object>> buildSchema()"
    if marker not in admin_src:
        fail("AdminConsoleServlet 未找到 buildSchema()")
        schema_calls: list[tuple[str, str, str, str]] = []
    else:
        seg = admin_src[admin_src.index(marker):]
        pat = re.compile(r'\b([bsiel])\("([^"]+)",\s*"([^"]*)",\s*(true|false|"[^"]*"|-?\d+|List\.of\([^)]*\))')
        schema_calls = [(m.group(1), m.group(2), m.group(3), m.group(4)) for m in pat.finditer(seg)]
        schema_keys = {k.replace("connectors.0.", "connectors[0].") for _, k, _, _ in schema_calls}
        notes.append(f"管理台 schema 字段：{len(schema_keys)}")
        for k in sorted(schema_keys):
            if k not in doc:
                fail(f"管理台 schema 键未出现在配置文档：{k}")
        # 模板同名键的 schema 默认值一致性（b/i/s/e 可比较；l 列表跳过）
        for typ, raw_key, _label, raw_default in schema_calls:
            if typ == "l":
                continue
            key = raw_key.replace("connectors.0.", "connectors[0].")
            if key in template_leaves:
                ref_val = fmt(template_leaves[key])
                if raw_default != ref_val:
                    fail(f"管理台 schema 默认值与模板不一致：{key}（schema={raw_default}，模板={ref_val}）")

    # --- 4) 必需 raw 键 / 系统属性 / 场景示例 ---
    essential_raw = [
        "server.allowTrace",
        "connectors[0].http2.idleTimeoutMs", "connectors[0].http2.maxHeaderListSize",
        "connectors[0].http2.maxConcurrentStreams", "connectors[0].http2.streamReadTimeoutMs",
        "connectors[0].tls.keyStore", "connectors[0].tls.keyStoreType", "connectors[0].tls.keyStorePassword",
        "connectors[0].tls.keyPassword", "connectors[0].tls.protocols", "connectors[0].tls.cipherSuites",
        "connectors[0].tls.hsts", "connectors[0].tls.trustStore", "connectors[0].tls.trustStoreType",
        "connectors[0].tls.trustStorePassword", "connectors[0].tls.clientAuth", "connectors[0].tls.sni",
        "connectors[0].tls.sni[].host", "connectors[0].tls.sni[].keyStore", "connectors[0].tls.sni[].keyStoreType",
        "connectors[0].tls.sni[].keyStorePassword", "connectors[0].tls.sni[].keyPassword",
        "limits.pollerThreads", "limits.sweepIntervalMs",
        "host.reloadable", "host.unpackWars", "host.maxEntries", "host.maxExtractedBytes",
        "session.persistence", "session.storeDir",
        "session.jdbc.url", "session.jdbc.user", "session.jdbc.password", "session.jdbc.table", "session.jdbc.initSchema",
        "management.allowRemote", "management.tls.keyStore", "management.tls.keyStoreType",
        "management.tls.keyStorePassword", "management.tls.keyPassword", "management.tls.hsts",
        "management.tls.trustStore", "management.tls.trustStoreType", "management.tls.trustStorePassword",
        "management.tls.clientAuth", "management.tls.protocols", "management.tls.cipherSuites",
        "management.jmx.enabled", "management.jmx.bind", "management.jmx.port", "management.jmx.rmiPort",
        "management.jmx.passwordFile", "management.jmx.accessFile", "management.jmx.ssl",
        "management.jmx.keyStore", "management.jmx.keyStoreType", "management.jmx.keyStorePassword",
        "management.jmx.keyPassword", "management.jmx.trustStore", "management.jmx.trustStoreType",
        "management.jmx.trustStorePassword", "management.jmx.clientAuth",
        "jsp.taglib.enabled", "jsp.taglib.max-tld-bytes", "jsp.taglib.max-tags", "jsp.taglib.max-depth",
        "jsp.taglib.max-body-bytes", "jsp.el.max-expression-length", "jsp.el.deferred.enabled",
        "jsp.el.static-access.enabled",
        "waf.exclusionsFile", "waf.block.responseFile", "waf.log.maxBytes", "waf.log.keepFiles",
        "waf.crs.maxNumArgs", "waf.crs.argNameLength", "waf.crs.argLength", "waf.crs.totalArgLength",
        "waf.crs.maxFileSize", "waf.crs.combinedFileSizes", "waf.crs.validateUtf8Encoding", "waf.crs.xmlAttrInspect",
        "waf.login.accountParams", "waf.login.trustedProxies", "waf.login.stateMaxKeys",
        "waf.login.ip.maxDistinctAccounts", "waf.login.ip.distinctWindowSeconds",
        "waf.login.account.maxDistinctIps", "waf.login.account.distinctWindowSeconds",
        "waf.upload.blockExtensions", "waf.upload.allowExtensions",
        "waf.update.maxPackageBytes", "waf.update.keepVersions", "waf.update.jitterSeconds",
        "waf.response.crs", "waf.response.phishing", "waf.response.allowedDomains",
        "waf.response.maxInspectBodyBytes", "waf.response.scanBudgetMs", "waf.response.maxBufferedBytes",
        "waf.blocklist.file", "waf.autoban.maxKeys",
        "accessLog.rotateSizeMb", "accessLog.keepFiles",
    ]
    def ref_covers(key: str) -> bool:
        # 精确匹配对象/叶子键；标量数组（protocols/accountParams/blockExtensions 等）允许参考中展开为 key[i]
        return key in ref_leaves or any(k.startswith(key + "[") for k in ref_leaves)
    for key in essential_raw:
        if key not in doc:
            fail(f"必需 raw 键未出现在配置文档：{key}")
        # SNI 字段不在参考 JSONC 中用示例数组展开，允许仅在文档/示例中记录
        if not key.startswith("connectors[0].tls.sni[") and not ref_covers(key):
            fail(f"必需 raw 键未出现在参考 JSONC：{key}")

    system_props = [
        "owc.adminConsole.allowedHosts", "owc.async.maxThreads", "owc.async.queueSize",
        "owc.async.timeoutThreads", "owc.async.timeoutQueueSize", "owc.container.unloadDelayMs",
        "owc.crossContext", "owc.upgrade.maxInboundBytes", "owc.upgrade.maxOutboundBytes",
        "owc.waf.response.maxBufferedBytes", "owc.waf.profile", "owc.leakDetectIntervalMs",
        "owc.multipart.streaming", "owc.multipart.maxSpillBytes", "owc.multipart.maxTotalSpillBytes",
        "owc.multipart.tempSweepMaxAgeMinutes", "owc.multipart.maxNestingDepth",
        "owc.http2.maxResponseBodyBytes", "owc.http2.writeQueueLimitBytes",
        "owc.http2.maxOutboundQueueBytes", "owc.http2.maxPushStreamsPerConnection",
    ]
    for prop in system_props:
        if prop not in doc:
            fail(f"系统属性未出现在配置文档：{prop}")
    for token in ["owc.maxParameterCount", "owc.multipart.progressListener", "realm.properties", "mgmt-users"]:
        if token not in doc:
            fail(f"非 server.json 配置项未出现在配置文档：{token}")
    for token in ["conf/examples/server.https.jsonc", "conf/examples/server.management-remote.jsonc",
                  "conf/examples/server.session-jdbc.jsonc", "conf/examples/server.dev-hot-reload.jsonc",
                  "conf/examples/server.waf-block.jsonc", "conf/waf/README.md",
                  "exclusions.json", "blocklist.json", "state.json", "ruleIds", "expires"]:
        if token not in doc:
            fail(f"配置示例/WAF 文件说明未在配置文档中提及：{token}")

    # --- 5) JSONC 文件可解析（参考/场景示例/WAF 示例） ---
    jsonc_files = [REFERENCE] + sorted((DIST_TEMPLATE / "conf" / "examples").glob("*.jsonc")) + sorted(
        (DIST_TEMPLATE / "conf" / "waf" / "examples").glob("*.jsonc"))
    for f in jsonc_files:
        try:
            load_jsonc(f)
        except Exception as e:  # noqa: BLE001
            fail(f"JSONC 解析失败：{f.relative_to(ROOT)}: {e}")
    # 场景示例应覆盖 TLS/SNI、JMX、JDBC、reload、WAF
    examples = {f.name: load_jsonc(f) for f in (DIST_TEMPLATE / "conf" / "examples").glob("*.jsonc")}
    for name in ["server.https.jsonc", "server.management-remote.jsonc", "server.session-jdbc.jsonc",
                 "server.dev-hot-reload.jsonc", "server.waf-block.jsonc"]:
        if name not in examples:
            fail(f"缺少场景示例：conf/examples/{name}")
    if "server.https.jsonc" in examples:
        tls = examples["server.https.jsonc"].get("connectors", [{}])[0].get("tls", {})
        if "sni" not in tls:
            fail("server.https.jsonc 缺少 tls.sni 示例")
    # WAF 示例应覆盖 exclusions/blocklist 关键字段
    try:
        ex = load_jsonc(DIST_TEMPLATE / "conf" / "waf" / "examples" / "exclusions.example.jsonc")
        bl = load_jsonc(DIST_TEMPLATE / "conf" / "waf" / "examples" / "blocklist.example.jsonc")
        if "allow" not in ex or "rules" not in ex:
            fail("exclusions.example.jsonc 缺少 allow/rules")
        for k in ("ips", "domains", "userAgents", "paths", "hashes"):
            if k not in bl:
                fail(f"blocklist.example.jsonc 缺少 {k}")
    except Exception as e:  # noqa: BLE001
        fail(f"WAF 示例解析失败：{e}")

    # --- 6) 模板/发行物包含参考/示例；CONFIGURATION.md 一致 ---
    required_template = [
        "conf/server.json", "conf/server.reference.jsonc", "conf/README.md",
        "conf/examples/server.https.jsonc", "conf/examples/server.management-remote.jsonc",
        "conf/examples/server.session-jdbc.jsonc", "conf/examples/server.dev-hot-reload.jsonc",
        "conf/examples/server.waf-block.jsonc", "conf/waf/README.md",
        "conf/waf/examples/exclusions.example.jsonc", "conf/waf/examples/blocklist.example.jsonc",
        "conf/realm.properties.example", "README.md",
    ]
    for rel in required_template:
        if not (DIST_TEMPLATE / rel).is_file():
            fail(f"发行模板缺少配置参考/示例文件：{rel}")
    dist_home = ROOT / "dist" / "owc-0.9.0"
    allow_stale_dist = "--allow-stale-dist" in sys.argv[1:]
    if dist_home.is_dir() and not allow_stale_dist:
        cfg = dist_home / "CONFIGURATION.md"
        if not cfg.is_file():
            fail("dist/owc-0.9.0/CONFIGURATION.md 缺失（应随发行包发布配置参考）")
        elif cfg.read_bytes() != DOC.read_bytes():
            fail("dist/owc-0.9.0/CONFIGURATION.md 与 docs/deployment/configuration.md 不一致（请重建发行物）")
        for rel in ["conf/server.reference.jsonc", "conf/README.md", "conf/examples/server.https.jsonc",
                    "conf/waf/README.md", "conf/waf/examples/blocklist.example.jsonc", "conf/realm.properties.example"]:
            if not (dist_home / rel).is_file():
                fail(f"dist/owc-0.9.0 缺少 {rel}（请重建发行物）")
    build_script = (ROOT / "scripts" / "build-distribution.py").read_text(encoding="utf-8")
    if "CONFIGURATION.md" not in build_script:
        fail("build-distribution.py 未把配置参考复制为 CONFIGURATION.md")
    smoke = (ROOT / "scripts" / "smoke-distribution.py").read_text(encoding="utf-8")
    if "CONFIGURATION.md" not in smoke or "server.reference.jsonc" not in smoke:
        fail("smoke-distribution.py 未校验 CONFIGURATION.md / conf/server.reference.jsonc")

    # 文档需有变更/发布流程章节
    if "配置变更、文档维护与发布流程" not in doc:
        fail("配置文档缺少「配置变更、文档维护与发布流程」章节")

    scalar_count = sum(1 for v in template_leaves.values() if not isinstance(v, list))
    array_count = len(template_leaves) - scalar_count
    notes.append(f"模板键：{len(template_leaves)}（{scalar_count} 标量 + {array_count} 空数组）；"
                 f"参考 JSONC 叶子：{len(ref_leaves)}；JSONC 示例：{len(jsonc_files)}")
    return report()


def report() -> int:
    for n in notes:
        print(f"[INFO] {n}")
    if errors:
        print(f"CONFIG DOCS CHECK FAILED — {len(errors)} 个问题：")
        for e in errors:
            print("  - " + e)
        return 1
    print("CONFIG DOCS CHECK PASSED")
    return 0


if __name__ == "__main__":
    sys.exit(main())
