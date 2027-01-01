# owc-demos — OWC 演示 WAR 应用集

> **作者 / 维护者**：OpenWeb Container Project

独立 Maven 聚合工程（**不在主 reactor 内**；第三方框架依赖不进入主构建/零 Tomcat 纪律/CVE 扫描范围）。
用于演示「简单 Servlet、JSP、Struts2、Spring MVC、Spring Boot」在 OWC（Servlet 6.0 / JDK 21）上的部署与运行；
另有 **`root-demo`** —— 默认部署的 **ROOT 门户**（构建产物 `ROOT.war` → 上下文 `/`）：**应用式 UI**（侧栏导航 / 面板 / 状态栏 / 深浅色主题）的 OWC 软件介绍与使用说明（概览 / 设计原则 / 能力清单 / 系统结构 / 验证与实测 / 快速上手 / 演示应用 / WAF / 运维配置 / 文档索引）；
以及 **`admin-console`** —— **OWC 管理台**（`admin-console.war` → `/admin-console/`）：配置中心（`conf/server.json`，逐项标注 **即时 / 重启 / 未接入**）、即时操作（WAF 开关/模式/重载、应用重载/部署/卸载，经管理面 token）、应用管理、WAF 状态、生效矩阵、日志审计；
以及 **`waf-demo`** —— **OWC WAF 交互式演示**（`waf-demo.war` → `/waf-demo/`）：SQLi/XSS/路径穿越/命令注入/开放重定向、登录撞库、上传木马、响应侧数据泄露/钓鱼、威胁情报 blocklist、自动封禁的一键演示与观测（`X-OWC-WAF` / `logs/waf.log` / `owc-cli waf`）。

| 模块 | 框架 / 依赖 | 入口（部署为 `<module>.war` → 上下文 `/<module>`；`root-demo` → `ROOT.war` → `/`） |
|---|---|---|
| `root-demo` | Servlet 6.0（无框架）→ **`ROOT.war`（默认部署，**唯一**允许叫 ROOT.war 的应用）** | `/` 欢迎/导航/使用说明页、`/api/info`（JSON） |
| `servlet-demo` | Servlet 6.0（web.xml） | `/servlet-demo/`、`/hello`、`/echo?name=OWC`、`/session` |
| `jsp-demo` | OWC 自研 JSP 子集 | `/jsp-demo/`、`hello.jsp?name=OWC`、`loop.jsp`、`include.jsp`、`/forward?name=OWC` |
| `struts2-demo` | Apache Struts 7.5.1（struts2-core + struts2-json-plugin） | `/struts2-demo/api/hello?name=OWC`（JSON）、`/struts2-demo/hello?name=OWC`（JSP result） |
| `springmvc-demo` | Spring Web MVC 6.2.19 + Jackson 2.18.13 | `/springmvc-demo/api/hello?name=OWC`、`/api/time`、`/page`（JSP view） |
| `springboot-demo` | Spring Boot 3.5.16（WAR，`SpringBootServletInitializer`，不内嵌 Tomcat） | `/springboot-demo/api/hello?name=OWC`、`/api/time`、`/api/hello/OWC` |
| `monitoring-demo` | JavaMelody 2.9.0（javamelody-core，web-fragment → MonitoringFilter） | `/monitoring-demo/`、`/monitoring-demo/monitoring`（资源监控仪表盘）、`/work?ms=100`、`/alloc?mb=8`、`/error` |
| `admin-console` | OWC 管理台（Jackson 2.18.13） | `/admin-console/`、`/admin-console/api/overview`、`/admin-console/api/config`（生效矩阵/配置中心/即时操作/WAF/日志） |
| `waf-demo` | OWC WAF（无第三方依赖；仅 servlet-api）+ 内置演示配置/blocklist 样例 | `/waf-demo/`（演示首页：状态面板 + 一键探测 + 配置片段）、`/waf-demo/sqli?id=…`、`/xss?q=…`、`/traversal?file=…`、`/rce?cmd=…`、`/redirect?next=…`、`/login`（POST 撞库）、`/upload`（POST multipart）、`/leak`、`/phish`、`/blocked-path`、`/benign`、`/status`、`/events` |

## 构建 / 验证

```bash
cd .. && source scripts/setup-env.sh
python3 scripts/build-demo-wars.py        # → dist/demo-wars/*.war（9 个：ROOT.war + 5 个框架演示 + monitoring-demo + waf-demo + admin-console）
python3 scripts/build-distribution.py --no-build   # → examples/demos/；ROOT.war → apps/ROOT.war（默认部署）
python3 scripts/smoke-demo-apps.py        # 默认 ROOT + 演示自动部署 + 端点断言
python3 scripts/smoke-admin-console.py    # OWC 管理台端到端（配置读写/校验/即时操作/应用/日志）
python3 scripts/smoke-waf-demo.py         # WAF 演示端到端
```

### WAF 演示怎么用（`waf-demo.war`）

```bash
cp dist/demo-wars/waf-demo.war $OWC_HOME/apps/         # 或在发行包：cp examples/demos/waf-demo.war apps/
# WAF 默认关闭（waf.enabled=false）；先启用（运行期，无需重启；持久化 conf/waf/state.json）：
bin/owc-cli waf enable          # 或 bin/owc-cli waf mode block  （detect 只记录；block 直接 403）
bin/owc-cli waf status
# 浏览器打开 http://127.0.0.1:8080/waf-demo/ → 一键探测 / 状态面板 / 配置片段
```

- **请求侧（启用即可）**：`/waf-demo/` 的按钮发 SQLi / XSS / 路径穿越 / 命令注入 / 开放重定向探测 → 观察结果表的 HTTP 状态、`X-OWC-WAF: detected|blocked`、`X-OWC-Request-ID` 与 `logs/waf.log`。默认 `waf.enabled=false` 时全部 200。
- **登录撞库 / 上传木马 / 响应侧 / 威胁情报 / 自动封禁**：需把演示页给出的 **演示配置片段**（`WEB-INF/waf-demo-config.json`，含 `waf.login`/`waf.upload`/`waf.response`/`waf.blocklist`/`waf.autoban`，并设 `anomalyThreshold: 3` 让单条规则可达阈值）合并进 `conf/server.json` 的 `waf` 段；把 `WEB-INF/waf-demo-blocklist.json` 存为 `conf/waf/blocklist.json`；`bin/owc restart`。
- 演示端点只回显/模拟，不执行危险操作、不落盘上传；`/leak` `/phish` 为假数据模拟。
- 完整场景 ↔ 规则表、观测方式与配置见演示首页与 `DEPLOYMENT.md`。

手工部署：把 `dist/demo-wars/*.war`（或发行包 `examples/demos/*.war`）拷入 `$OWC_HOME/apps/`，自动部署后访问上表入口。
**约定**：默认 `ROOT.war` 固定为 `root-demo`（OWC 软件介绍/使用说明）；其它模块按各自 war 名 → 同名上下文部署访问（`servlet-demo.war`→`/servlet-demo/`、`waf-demo.war`→`/waf-demo/` …），**不要改名为 `ROOT.war`**（`build-distribution.py` 有 `verify_default_root_war` 守卫）。
发行包自带 `apps/ROOT.war`：**启动后 `http://127.0.0.1:8080/` 即 ROOT 欢迎/导航页**（`/api/info` 为 JSON 信息）。

> 第三方依赖与许可见 [THIRD-PARTY-NOTICES.md](../THIRD-PARTY-NOTICES.md)；
> 兼容性边界见 [compat-matrix-0.9.0.md](../docs/releases/compat-matrix-0.9.0.md)。
