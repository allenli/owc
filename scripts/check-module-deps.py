#!/usr/bin/env python3
"""OWC 模块依赖纪律校验（Phase 2 质量门禁之一）。

依据 docs/architecture/module-dependencies.md 第 3 节白名单：
1. 解析各模块 pom.xml 中对 com.openweb.owc 的依赖，比对白名单；
2. 断言依赖图无环；
3. 白名单之外的模块间依赖 → 失败。

用法: python3 scripts/check-module-deps.py   (工作区根目录执行)
退出码: 0=通过, 1=违规。
"""
import os
import re
import sys
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
NS = {'m': 'http://maven.apache.org/POM/4.0.0'}

# 权威白名单（A -> 允许依赖的 owc 模块集合；owc-tests 允许任意 owc-*）
ALLOWED = {
    'owc-core': set(),
    'owc-network': {'owc-core'},
    'owc-http': {'owc-core'},
    'owc-connector': {'owc-core', 'owc-network', 'owc-http', 'owc-security', 'owc-monitor'},
    'owc-container': {'owc-core', 'owc-connector', 'owc-http', 'owc-servlet', 'owc-session', 'owc-classloader',
                      'owc-security', 'owc-monitor', 'owc-authentication'},
    # Authentication 3.0（JASPIC）实现：只依赖 owc-servlet（JASPIC Servlet profile 适配）；容器 SecurityValve 依赖它。
    'owc-authentication': {'owc-servlet'},
    'owc-servlet': {'owc-core', 'owc-session'},
    'owc-session': {'owc-core'},
    'owc-classloader': {'owc-core'},
    # owc-websocket：WebSocket 2.1 部署期 WAR 扫描/negdep 校验/注册（WsWarDeployer）；owc-jsp：JSP 映射寄存器。
    'owc-deployer': {'owc-core', 'owc-container', 'owc-classloader', 'owc-servlet', 'owc-jsp', 'owc-websocket'},
    'owc-management': {'owc-core', 'owc-connector', 'owc-container', 'owc-deployer', 'owc-security', 'owc-monitor', 'owc-waf'},
    'owc-waf': {'owc-core', 'owc-container', 'owc-servlet', 'owc-monitor', 'owc-security'},
    'owc-security': {'owc-core'},
    'owc-monitor': {'owc-core'},
    'owc-jsp': {'owc-core', 'owc-classloader'},
    'owc-websocket': {'owc-core', 'owc-connector'},
    'owc-cli': {'owc-core', 'owc-security', 'owc-waf', 'owc-jsp'},
    'owc-bootstrap': {'owc-core', 'owc-network', 'owc-http', 'owc-connector', 'owc-container',
                      'owc-servlet', 'owc-session', 'owc-classloader', 'owc-deployer',
                      'owc-management', 'owc-security', 'owc-monitor', 'owc-jsp', 'owc-websocket', 'owc-waf'},
    'owc-examples': set(),
    'owc-tests': None,  # 任意 owc-*（test scope）
    'owc-distribution': {'owc-bootstrap', 'owc-cli'},
}

OWC_GROUP = 'com.openweb.owc'
errors = []
graph = {}  # module -> set(deps)


def parse_deps(pom_path):
    tree = ET.parse(pom_path)
    root = tree.getroot()
    deps = set()
    for dep in root.findall('.//m:dependencies/m:dependency', NS):
        gid = dep.find('m:groupId', NS)
        aid = dep.find('m:artifactId', NS)
        if gid is None or aid is None:
            continue
        if gid.text == OWC_GROUP:
            deps.add(aid.text)
    return deps


for module in sorted(os.listdir(ROOT)):
    pom = os.path.join(ROOT, module, 'pom.xml')
    if not os.path.isfile(pom) or module not in ALLOWED:
        continue
    deps = parse_deps(pom)
    graph[module] = deps
    allowed = ALLOWED[module]
    if allowed is None:  # owc-tests
        continue
    for dep in deps:
        if dep not in allowed:
            errors.append(f'WHITELIST VIOLATION: {module} -> {dep} '
                          f'(docs/architecture/module-dependencies.md 第 3 节)')

# 无环校验（DFS 三色标记）
WHITE, GRAY, BLACK = 0, 1, 2
color = {m: WHITE for m in graph}
order = []


def dfs(node, stack):
    color[node] = GRAY
    stack.append(node)
    for dep in sorted(graph.get(node, ())):
        if dep not in graph:
            continue
        if color[dep] == GRAY:
            cycle = stack[stack.index(dep):] + [dep]
            errors.append('DEPENDENCY CYCLE: ' + ' -> '.join(cycle))
        elif color[dep] == WHITE:
            dfs(dep, stack)
    stack.pop()
    color[node] = BLACK
    order.append(node)


for module in graph:
    if color[module] == WHITE:
        dfs(module, [])

print(f'checked {len(graph)} module poms, {len(order)} nodes, 0 expected cycles')
if errors:
    print('\n'.join(errors))
    sys.exit(1)
print('MODULE DEPENDENCY CHECKS PASSED')
