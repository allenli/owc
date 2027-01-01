#!/usr/bin/env python3
"""OWC WAF 的 OWASP CRS 规则内容导入器（OWC-DESIGN-009 §5.3）。

用法:
  python3 scripts/waf/import-crs.py --crs-dir /tmp/crs --out owc-waf/src/main/resources/com/openweb/owc/waf/rulesets/owc-crs \
      --crs-version 4.25.2 --tarball /tmp/crs.tar.gz

只做三件事（纯规则内容，不引入/不执行任何上游代码）:
  1) 从 CRS 上游 rules/ 中复制 P1 纳入的请求侧规则文本（*.conf）与数据文件（*.data）；
  2) 写 LICENSE-OWASP-CRS.txt（Apache-2.0 归属）；
  3) 写 manifest.json（name/version/source/sha256/files/engineMin/license...）。

纳入范围（P1, 请求侧, 出入站 950+/响应规则不纳入）:
  901(初始化) 911(方法) 913(扫描器) 920(协议) 921(协议攻击) 930(LFI) 931(RFI) 932(RCE) 933(PHP) 934(通用)
  941(XSS) 942(SQLi) 943(会话固定) 944(Java) + 响应侧 RESPONSE-950..956（P3）
不纳入:
  905/999(运行期排除/改写指令)、949(阻塞评估→引擎原生等价实现)、922(multipart 专用集合)、
  950-980(响应侧)、以及 CRS 测试/工具/脚本等非规则内容。
"""
import argparse, hashlib, json, os, re, shutil, sys, datetime

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def project_version():
    """从根 pom.xml 取项目版本（--engine-min 默认值；R9-TEST-03/TEST-07 不再硬编码）。"""
    with open(os.path.join(ROOT, "pom.xml"), encoding="utf-8") as f:
        m = re.search(r"<artifactId>owc-parent</artifactId>\s*<version>([^<]+)</version>", f.read())
    if not m:
        raise SystemExit("无法从根 pom.xml 解析 owc-parent 版本")
    return m.group(1).strip()


INCLUDE = [
    "REQUEST-901-INITIALIZATION.conf",
    "REQUEST-911-METHOD-ENFORCEMENT.conf",
    "REQUEST-913-SCANNER-DETECTION.conf",
    "REQUEST-920-PROTOCOL-ENFORCEMENT.conf",
    "REQUEST-921-PROTOCOL-ATTACK.conf",
    "REQUEST-930-APPLICATION-ATTACK-LFI.conf",
    "REQUEST-931-APPLICATION-ATTACK-RFI.conf",
    "REQUEST-932-APPLICATION-ATTACK-RCE.conf",
    "REQUEST-933-APPLICATION-ATTACK-PHP.conf",
    "REQUEST-934-APPLICATION-ATTACK-GENERIC.conf",
    "REQUEST-941-APPLICATION-ATTACK-XSS.conf",
    "REQUEST-942-APPLICATION-ATTACK-SQLI.conf",
    "REQUEST-943-APPLICATION-ATTACK-SESSION-FIXATION.conf",
    "REQUEST-944-APPLICATION-ATTACK-JAVA.conf",
    # ---- 响应侧（P3）：CRS 950–956（959 阻塞评估→引擎原生；980 关联→不纳入）----
    "RESPONSE-950-DATA-LEAKAGES.conf",
    "RESPONSE-951-DATA-LEAKAGES-SQL.conf",
    "RESPONSE-952-DATA-LEAKAGES-JAVA.conf",
    "RESPONSE-953-DATA-LEAKAGES-PHP.conf",
    "RESPONSE-954-DATA-LEAKAGES-IIS.conf",
    "RESPONSE-955-WEB-SHELLS.conf",
    "RESPONSE-956-DATA-LEAKAGES-RUBY.conf",
]
OWC_RULES_FILE = "OWC-WAF-rules.conf"
CRS_SOURCE = "https://github.com/coreruleset/coreruleset"


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--crs-dir", required=True, help="解压后的 OWASP CRS 根目录（含 rules/、LICENSE）")
    ap.add_argument("--out", required=True, help="输出规则包目录")
    ap.add_argument("--crs-version", default="4.25.2", help="CRS 上游版本（第三方规则版本，非 OWC 产品版本）")
    ap.add_argument("--tarball", default=None,
                    help="CRS 上游 tarball（计算 sourceSha256；默认必填，见 --allow-missing-source）")
    ap.add_argument("--engine-min", default=None,
                    help="规则包要求的最低 OWC 版本（默认取根 pom.xml 的当前项目版本）")
    ap.add_argument("--allow-missing", action="store_true",
                    help="允许 INCLUDE 规则缺失（仍记录 manifest.skipped，但退出 0）；默认缺规则即失败")
    ap.add_argument("--allow-missing-source", action="store_true",
                    help="允许不传 --tarball（sourceSha256 写空字符串）；默认要求可追溯来源")
    ap.add_argument("--keep-out", action="store_true", help="不清理输出目录中已有的规则文件")
    args = ap.parse_args()
    if args.engine_min is None:
        args.engine_min = project_version()
    if not re.match(r"^\d+\.\d+\.\d+", args.engine_min or ""):
        raise SystemExit(f"ERROR: --engine-min 非法: {args.engine_min!r}")
    if args.tarball:
        if not os.path.isfile(args.tarball):
            raise SystemExit(f"ERROR: --tarball 不存在或不是文件: {args.tarball}")
    elif not args.allow_missing_source:
        raise SystemExit("ERROR: 缺少 --tarball（用于 sourceSha256 可追溯）；如确无 tarball 请显式传 --allow-missing-source")

    crs = os.path.abspath(args.crs_dir)
    out = os.path.abspath(args.out)
    rules_dir = os.path.join(crs, "rules")
    os.makedirs(out, exist_ok=True)

    # 清理旧 CRS 内容（保留 OWC 自研规则文件与其它非 CRS 文件）
    if not args.keep_out:
        for n in os.listdir(out):
            if n.startswith("REQUEST-") or n.endswith(".data") or n in ("manifest.json", "LICENSE-OWASP-CRS.txt"):
                os.remove(os.path.join(out, n))

    files = []
    skipped_files = []
    for name in INCLUDE:
        src = os.path.join(rules_dir, name)
        if not os.path.isfile(src):
            skipped_files.append(name + " (missing)")
            continue
        shutil.copyfile(src, os.path.join(out, name))
        files.append(name)

    # 数据文件（@pmFromFile）：全部复制（CRS rules/*.data，规则内容/数据）
    data_files = sorted(f for f in os.listdir(rules_dir) if f.endswith(".data"))
    for name in data_files:
        shutil.copyfile(os.path.join(rules_dir, name), os.path.join(out, name))

    # OWC 自研规则（与 CRS 同包；不被本脚本覆盖）
    if os.path.isfile(os.path.join(out, OWC_RULES_FILE)):
        files.append(OWC_RULES_FILE)
    else:
        print("WARN: OWC-WAF-rules.conf 不存在（请先放置自研规则）", file=sys.stderr)

    lic = os.path.join(crs, "LICENSE")
    if os.path.isfile(lic):
        shutil.copyfile(lic, os.path.join(out, "LICENSE-OWASP-CRS.txt"))

    source_sha = sha256_file(args.tarball) if args.tarball else ""
    if not source_sha and not args.allow_missing_source:
        raise SystemExit("ERROR: sourceSha256 为空（需 --tarball；或显式 --allow-missing-source）")
    manifest = {
        "name": "owc-crs",
        "version": args.crs_version,
        "description": "OWC WAF rule profile imported from OWASP Core Rule Set (rules content only; Apache-2.0)",
        "source": CRS_SOURCE,
        "sourceRelease": "v" + args.crs_version,
        "sourceSha256": source_sha,
        "license": "Apache-2.0",
        "engineMin": args.engine_min,
        "importedAt": datetime.datetime.now().isoformat(timespec="seconds"),
        "files": files,
        "skipped": skipped_files,
        "includedFiles": [f for f in files if f.startswith("REQUEST-")],
        "owcRulesFile": OWC_RULES_FILE,
        "dataFiles": data_files,
        "excluded": [
            "REQUEST-905-COMMON-EXCEPTIONS.conf (chain + ctl: 运行期排除；P1 不支持)",
            "REQUEST-949-BLOCKING-EVALUATION.conf (由 OWC 引擎原生等价实现：异常评分求和 + 阈值阻断)",
            "REQUEST-999-COMMON-EXCEPTIONS-AFTER.conf (SecRuleUpdateTargetById 指令，P1 不支持)",
            "REQUEST-922-MULTIPART-ATTACK.conf (multipart 专用集合；P1 不解析 multipart)",
            "RESPONSE-959/980 (响应阻塞评估由引擎原生实现；关联规则不纳入)",
        ],
    }
    with open(os.path.join(out, "manifest.json"), "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)
        f.write("\n")
    print("imported", len(files), "conf files,", len(data_files), "data files ->", out)
    print("skipped files:", skipped_files)
    print("source sha256:", source_sha)
    if skipped_files:
        print("ERROR: 缺少 INCLUDE 规则文件（可能被上游改名/删除；规则覆盖会下降）: "
              + ", ".join(skipped_files), file=sys.stderr)
        if not args.allow_missing:
            raise SystemExit(2)
        print("WARN: --allow-missing 已指定，继续（manifest.skipped 已记录）", file=sys.stderr)


if __name__ == "__main__":
    main()
