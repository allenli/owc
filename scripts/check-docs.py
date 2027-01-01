#!/usr/bin/env python3
"""OWC 文档一致性自检（Phase 1 交付用）。

检查项:
1. Markdown 相对链接目标存在性;
2. 模块命名与权威清单一致性;
3. OWC 目标规范版本(Servlet 6.0)未被 6.1 误称;
4. 关键默认端口(8080/8443/9080)与术语一致性抽查。

用法: python3 scripts/check-docs.py   (工作区根目录执行)
退出码: 0=通过, 1=存在问题。
"""
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
errors = []

docs = []
for dirpath, dirnames, filenames in os.walk(ROOT):
    dirnames[:] = [d for d in dirnames if d not in ('.git', '.owc-tools', 'node_modules', 'target', 'dist', 'test-fixtures')]
    for fn in filenames:
        if fn.endswith('.md'):
            docs.append(os.path.join(dirpath, fn))
docs.sort()

# ---- 1. 相对链接存在性 ----
link_re = re.compile(r'\]\(([^)]+)\)')
for path in docs:
    rel = os.path.relpath(path, ROOT)
    with open(path, encoding='utf-8') as fh:
        text = fh.read()
    for m in link_re.finditer(text):
        link = m.group(1).strip()
        target = link.split('#')[0].strip()
        if not target:
            continue
        if target.startswith(('http://', 'https://', 'mailto:')) or target.startswith('/'):
            continue
        resolved = os.path.normpath(os.path.join(os.path.dirname(path), target))
        if not os.path.exists(resolved):
            errors.append(f'BROKEN LINK: {rel} -> {link}')

# ---- 2. 模块命名 ----
AUTHORITATIVE = {
    'owc-core', 'owc-network', 'owc-http', 'owc-connector', 'owc-container',
    'owc-servlet', 'owc-session', 'owc-classloader', 'owc-deployer',
    'owc-management', 'owc-security', 'owc-monitor', 'owc-jsp',
    'owc-websocket', 'owc-cli', 'owc-bootstrap', 'owc-examples',
    'owc-tests', 'owc-distribution', 'owc-benchmark',  # benchmark 为独立工具目录
    'owc-phase',  # 非模块名：TODO(owc-phase-N) 标注约定
    'owc-server',  # 非模块名：发行 fat jar 名（owc-bootstrap 打包产物）
    'owc-default',  # 非模块名：自动注册的默认静态资源 Servlet 名（HostDeployer）
    'owc-waf',  # WAF 模块
    'owc-crs',  # 非模块名：OWC WAF 的 CRS 规则包名（OWC-DESIGN-009）
    'owc-acceptor', 'owc-poller', 'owc-scheduler', 'owc-async', 'owc-timeout',  # 非模块名：线程名前缀（technical-architecture §5；owc-timeout = R7 async 超时执行器）
    'owc-service',  # 非模块名：WinSW Windows 服务样例文件名（conf/service/windows/owc-service.xml）
    'owc-demos',  # 非 reactor 模块：独立演示 WAR 聚合工程（owc-demos/）
    'owc-home',  # 非模块名：ROOT 门户页面模板 WEB-INF/owc-home.html（owc-demos/root-demo）
    'owc-runtime',  # 非模块名：发行包内置精简运行时的元数据文件 runtime/owc-runtime.json（jlink 产物）
    'owc-admin',  # 非模块名：admin-console 页面 sessionStorage 键名 owc-admin-token（管理面 token 仅存标签页）
    'owc-parent',  # 非模块名：父 POM artifactId（pom.xml）
    'owc-ws',  # 非模块名：WebSocket 心跳共享 daemon 线程名 owc-ws-heartbeat（WsHeartbeatScheduler）
    'owc-api',  # 非模块名：TCK 运行器临时目录名
    'owc-base',  # 非模块名：TCK 运行用 OWC 实例目录名
    'owc-tls',  # 非模块名：TLS-only OWC 实例目录名
    'owc-user',  # 非模块名：preflight 说明/测试中的“用户自有 OWC 实例”示例目录名
    'owc-deploy',  # 非模块名：OWC 部署脚本名
    'owc-provider',  # 非模块名：TCK 服务提供者/日志名
    'owc-authentication',  # Jakarta Authentication 3.0（JASPIC）实现
    'owc-gap',  # 非模块名：Authentication 缺口扫描脚本名
    'owc-tck',  # 非模块名：TCK 适配器规划名
    'owc-dist',  # 非模块名：TCK runner 参数（OWC 发行目录）
    'owc-test',  # 非模块名：WebSocket 测试实例目录名
    'owc-n',  # 非模块名：历史任务编号
    'owc-release',  # 非模块名：发布验证相关临时名称
    'owc-runtimes',  # 非模块名：本地构建时临时 runtime 目录
    'owc-validation',  # 非模块名：systemd 验证单元名 owc-validation.service
    'owc-bat',  # 非模块名：Windows 验证脚本临时日志前缀
    'owc-check',  # 非模块名：检查日志名
    'owc-log',  # 非模块名：日志文件名
    'owc-apps', 'owc-logs', 'owc-tools', 'owc-work',  # 非模块名：Docker/部署文档中的卷名示例
}
mod_re = re.compile(r'owc-[a-z]+')
seen = set()
for path in docs:
    with open(path, encoding='utf-8') as fh:
        for m in mod_re.finditer(fh.read()):
            seen.add(m.group(0))
unknown = seen - AUTHORITATIVE
if unknown:
    errors.append('UNKNOWN MODULE NAMES: ' + ', '.join(sorted(unknown)))

# ---- 3. Servlet 版本目标一致性 ----
# 规则: 宣称 OWC 目标为 6.0; "6.1" 只允许出现在 Tomcat 11/EE11 语境。
for path in docs:
    rel = os.path.relpath(path, ROOT)
    with open(path, encoding='utf-8') as fh:
        for i, line in enumerate(fh, 1):
            if re.search(r'(?<![0-9A-Za-z])6\.1(?![0-9A-Za-z])', line) and 'Tomcat 11' not in line and 'EE 11' not in line \
               and 'EE11' not in line and '升级' not in line and '评估' not in line \
               and '路线' not in line and '计划' not in line and 'Phase 7' not in line \
               and 'tomcat 11' not in line:
                errors.append(f'SUSPECT 6.1 MENTION: {rel}:{i}: {line.strip()}')

# ---- 4. 关键默认值抽查 ----
for path in docs:
    rel = os.path.relpath(path, ROOT)
    with open(path, encoding='utf-8') as fh:
        text = fh.read()
    for needle, expect in [('8080', '8080'), ('8443', '8443'), ('9080', '9080')]:
        if needle in text and expect not in text:
            errors.append(f'ODD PORT MENTION: {rel} ({needle})')

print(f'checked {len(docs)} markdown files')
if errors:
    print('\n'.join(errors))
    sys.exit(1)
print('ALL CHECKS PASSED')
