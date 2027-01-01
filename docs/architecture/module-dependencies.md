# OWC 模块设计与依赖关系

> **作者 / 维护者**：OpenWeb Container Project

> 文档编号：OWC-ARCH-003　|　所属阶段：Phase 1　|　状态：已评审基线
>
> 本文件是模块依赖关系的**唯一权威定义**。所有 pom.xml 依赖必须与本文第 3 节白名单一致；新增/修改依赖必须先修改本文件并通过评审。

## 1. 分层视图

```
┌────────────────────────────────────────────────────────────────────┐
│ 应用层        用户 Web 应用 / owc-examples（依赖 jakarta.servlet-api）│
├────────────────────────────────────────────────────────────────────┤
│ Servlet 兼容层  owc-servlet：Request/Response/FilterChain/Async/    │
│                ServletContext 实现（Servlet 6.0 边界）               │
├────────────────────────────────────────────────────────────────────┤
│ 容器层        owc-container：Engine/Host/Context/Wrapper/Pipeline/  │
│                Valve/Mapper/AccessLog；实现 RequestAdapter          │
├────────────────────────────────────────────────────────────────────┤
│ 连接器层      owc-connector：NioEndpoint/Http11Processor/Connection/│
│                TlsEndpoint/Upgrade SPI（不依赖容器层）               │
├────────────────────────────────────────────────────────────────────┤
│ 协议层        owc-http：HTTP/1.1 消息模型/解析器/写回器             │
│ 传输层        owc-network：NIO 传输/Acceptor/Poller/缓冲池           │
├────────────────────────────────────────────────────────────────────┤
│ 基础层        owc-core：Lifecycle/EventBus/Config/ComponentRegistry/ │
│                Scheduler/Resource/异常体系                          │
├────────────────────────────────────────────────────────────────────┤
│ 横切支撑      owc-session（会话） owc-classloader（隔离）           │
│                owc-security（安全） owc-monitor（指标/JMX）          │
├────────────────────────────────────────────────────────────────────┤
│ 装配与运维    owc-deployer（部署） owc-jsp owc-websocket             │
│                owc-management（REST 管理面） owc-cli owc-bootstrap   │
└────────────────────────────────────────────────────────────────────┘
```

依赖方向一律自上而下（上层依赖下层）；下层**禁止**依赖上层；同层之间只允许白名单内单向依赖。**连接器层与容器层之间通过 `RequestAdapter` 接口反转依赖**（owc-connector 定义接口，owc-container 提供实现，由 owc-bootstrap 装配），使 owc-connector 不依赖 owc-container——这是本架构最重要的解耦点。**Phase 4 修订**：owc-container 需编译期引用 `RequestAdapter`/`ConnectorRequest`/`ConnectorResponse` 以提供 `ContainerAdapter` 实现，故白名单加入 `owc-container → owc-connector`（方向 container → connector，owc-connector 仍不依赖容器，依赖无环）。

## 2. 模块职责总表

| 模块 | 职责 | 对外 API 包（com.openweb.owc.*） |
|---|---|---|
| owc-core | 生命周期、组件注册、事件总线、配置、统一上下文、资源抽象、调度器、异常体系 | `.core.*` |
| owc-network | NIO 传输：Acceptor/Poller/Socket 管理/缓冲池/超时/流量控制 | `.network.*` |
| owc-http | HTTP/1.1：消息模型、请求解析、响应写回、Cookie、chunked、错误映射 | `.http.*` |
| owc-connector | HTTP/HTTPS 连接器：Endpoint/Processor/Connection、TLS、连接限额、`RequestAdapter`、Upgrade SPI | `.connector.*` |
| owc-container | 容器树：Engine/Host/Context/Wrapper、Pipeline/Valve、Mapper、Realm SPI、访问日志 | `.container.*` |
| owc-servlet | Servlet 6.0 接口实现：Request/Response/Facade、FilterChain、AsyncContext、ServletContext、RequestDispatcher | `.servlet.*` |
| owc-session | 会话：SessionManager/SessionStore SPI/Session ID 生成/清理/安全策略 | `.session.*` |
| owc-classloader | 应用隔离：WebappClassLoader/委托策略/Jar 扫描/泄漏检测 | `.classloader.*` |
| owc-deployer | 部署：WAR/目录部署、web.xml 解析合并、注解扫描、SCI、热部署、回滚 | `.deployer.*` |
| owc-management | 管理面：REST API（应用/配置/状态/健康/指标）、认证授权、审计 | `.management.*` |
| owc-security | 安全：TLS 配置、认证/RBAC、路径规范化、请求限制、安全头、脱敏、审计槽 | `.security.*` |
| owc-authentication | Jakarta Authentication 3.0（JASPIC）API/SPI 实现与 Servlet profile 集成：AuthConfigFactory/Provider/Config/Context、MessageInfo/Policy、CallbackHandler、JASPIC 适配 | `.authentication.*` |
| owc-monitor | 监控：指标注册表、JVM/GC/线程/连接/容器采集、JMX MBean | `.monitor.*` |
| owc-jsp | JSP：自研编译器（解析/代码生成/javac）、编译缓存、JspServlet、EL 子集；**Phase 9 P1 已实现**：+ TLD 解析/注册、自定义标签运行时、EL 5.0（Expressly）、JSTL 机制（见 docs/design/jsp-taglib-design.md） | `.jsp.*` |
| owc-websocket | WebSocket：RFC 6455 协议、Upgrade、端点注册、心跳 | `.websocket.*` |
| owc-cli | 命令行：start/stop/restart/status/logs/deploy/undeploy/version/check | `.cli.*` |
| owc-bootstrap | 组装入口：OwcServerBuilder、ShutdownHook、main | `.bootstrap.*` |
| owc-examples | 示例应用（hello/filter/async/websocket/jsp） | 无（应用） |
| owc-tests | 集成/压力/安全/泄漏/基准测试（含 Tomcat 对照测试夹具） | 无（测试） |
| owc-distribution | 发行包装配（zip/tar、启动脚本、配置样例、Dockerfile） | 无（装配） |

## 3. 依赖白名单（权威表）

“A → B” 表示 A 依赖 B。外部依赖列仅列出模块**特有**依赖；公共依赖（SLF4J/Logback 由 owc-core 统一引入）见技术选型文档。

| 模块 | 内部依赖 | 外部依赖（compile 范围） | 备注 |
|---|---|---|---|
| owc-core | （无） | slf4j-api, jackson-databind（配置解析） | 底层基座，禁止依赖任何兄弟模块 |
| owc-network | owc-core | （JDK NIO） | 无 HTTP 知识 |
| owc-http | owc-core | （JDK） | 纯编解码，不依赖网络 |
| owc-connector | owc-core, owc-network, owc-http, owc-security, owc-monitor | （JDK SSLEngine） | **禁止依赖 owc-container**（Adapter 反转） |
| owc-session | owc-core | jakarta.servlet-api | 实现 HttpSession |
| owc-classloader | owc-core | asm | 注解扫描与字节码工具 |
| owc-servlet | owc-core, owc-session | jakarta.servlet-api | 请求/响应/过滤链实现 |
| owc-container | owc-core, owc-connector, owc-http, owc-servlet, owc-session, owc-classloader, owc-security, owc-monitor, owc-authentication | jakarta.servlet-api, jakarta.annotation-api | 实现 RequestAdapter（ContainerAdapter → connector 接口）；容器树；SecurityValve 接 JASPIC（`JaspicSupport`，Authentication 3.0；`owc-authentication` 只依赖 owc-servlet，无环） |
| owc-jsp | owc-core, owc-classloader | jakarta.servlet-api, jakarta.servlet.jsp-api, jakarta.el-api, **org.glassfish.expressly:expressly**（EL 5.0 实现，Phase 9 P1） | 通过 JspServlet 接入容器，不依赖 owc-container |
| owc-websocket | owc-core, owc-connector | jakarta.websocket-api | 实现 owc-connector 的 UpgradeProtocol SPI |
| owc-deployer | owc-core, owc-container, owc-classloader, owc-servlet, owc-jsp, owc-websocket | jakarta.servlet-api, jakarta.annotation-api | 构造 Context 与 WebappClassLoader；使用 ApplicationContextImpl 注册 API；JSP 映射寄存器（owc-jsp）；WebSocket 2.1 部署期 `@ServerEndpoint`/`ServerApplicationConfig` 扫描 + `WsWarDeployer` 注册（`owc-websocket` 不依赖 deployer，无环） |
| owc-authentication | owc-servlet | jakarta.authentication-api, jakarta.servlet-api | Authentication 3.0 P0/P1/P2 实现（AuthConfigFactory/Provider/Config/Context、MessageInfo/Policy、CallbackHandler、JASPIC Servlet profile）；owc-container 依赖它接 JASPIC；不依赖容器/部署器，无环 |
| owc-management | owc-core, owc-connector, owc-container, owc-deployer, owc-security, owc-monitor | jackson-databind | 复用连接器做管理面 HTTP 服务；经 Deployer 接口操作应用 |
| owc-monitor | owc-core | （JDK JMX） | 被 connector/container/management 依赖 |
| owc-security | owc-core | （JDK JCA） | 密码学仅用 JDK |
| owc-cli | owc-core, owc-security, owc-waf, owc-jsp | jackson-databind, picocli | 通过 JDK HttpClient 访问管理 API；`owc check` 复用 SecurityChecklist；`owc waf verify/test` 离线；`owc jspc` 离线预编译/校验复用 owc-jsp（见 §3.3） |
| owc-bootstrap | owc-core, owc-network, owc-http, owc-connector, owc-container, owc-servlet, owc-session, owc-classloader, owc-deployer, owc-management, owc-security, owc-monitor, owc-jsp, owc-websocket | logback-classic, jackson-databind | 唯一“全知”装配层 |
| owc-examples | （无内部依赖） | jakarta.servlet-api, jakarta.websocket-api | 部署对象，不参与容器构建 |
| owc-tests | owc-*（test scope 任意） | junit-jupiter, assertj, testcontainers, awaitility | 含 Tomcat 对照夹具（独立下载，不入依赖树） |
| owc-distribution | owc-bootstrap, owc-cli | （无） | maven-assembly |

### 3.1 JSP taglib 依赖变更（Phase 9 P1，**已生效**）

> 来源：docs/design/jsp-taglib-design.md（OWC-DESIGN-007 §16）。**已加入 pom 并进入 dist**（`lib/expressly-5.0.0.jar`）；**不新增模块间依赖**。

| 模块 | 新增第三方依赖（拟） | 说明 |
|---|---|---|
| owc-jsp | `org.glassfish.expressly:expressly:5.0.0`（EL 5.0 实现，EPL-2.0 + GPL-2.0 w/ CPE） | **已引入**；**R5.1 起 EL 引擎固定 Expressly 5.0.0**（`ElEngine.expressionFactory()` 统一，`TagRuntime`/`JspFactoryImpl`/`LegacyElSupport` 全入口固定）；`jsp.el.engine` 已删除（dead/无效键）；旧 `ElEvaluator`/`ElRuntime` 仅 `taglib.enabled=false` 的 legacy-only 子集（非 EL 5.0、不参与 EL TCK）；**不引 `org.apache.tomcat*`**（enforcer 禁列） |
| owc-tests（test scope） | `jakarta.servlet.jsp.jstl:jakarta.servlet.jsp.jstl-api:3.0.2` + `org.glassfish.web:jakarta.servlet.jsp.jstl:3.0.1` | **仅测试夹具**（测试拷入临时 webapp 的 WEB-INF/lib；不进发行包）。JSTL 实现**不内置**（与 Tomcat 一致，应用自带） |
| owc-deployer / owc-bootstrap | （无新增依赖） | `web.xml <jsp-config><taglib>` 模型在 owc-deployer 现有 `WebXml` 内（**已实现**）；`HostDeployer` 注入 `JspServlet.taglibMappings(...)`；`OwcServer` 接线 `jsp.*` 配置 |

### 3.2 WAF 模块与依赖变更（Phase 10 P1，**已生效**，2026-12-25）

> 来源：docs/design/waf-design.md（OWC-DESIGN-009 §4.3/§18）。**已生效**：`owc-waf` 模块已创建并加入 `pom.xml` `<modules>`（reactor 20 个 pom）/ `scripts/check-module-deps.py` 白名单（20 nodes / 0 cycles）；**不新增第三方依赖**。

| 模块 | 依赖变更 | 说明 |
|---|---|---|
| `owc-waf`（新模块） | `owc-core`, `owc-container`, `owc-servlet`, `owc-monitor`, `owc-security`；**第三方：无** | `WafValve`（implements `Valve`）+ 自研 CRS 兼容子集引擎 + `@owcSqli/@owcXss` + 规则加载 + exclusions + 日志/指标/控制面；引擎/解析/正则执行/导入器/更新器全 OWC 自研，仅 JDK |
| `owc-bootstrap` | +`owc-waf` | `WafConfig.from` → `WafManager` → `attach(engine.pipeline())`（AccessLogValve 之后）；停止时 `close()` |
| `owc-management` | +`owc-waf` | `/api/v1/waf/*` 路由；`ManagementContext.waf()`（default null） |
| `owc-cli` | +`owc-waf` | `waf verify/test` 本地离线命令（其余经 HTTP） |
| `owc-tests` | +`owc-waf`（传递/test） | `WafIntegrationTest` 8 + `WafManagementIntegrationTest` 5 |
| `owc-security` | 不变 | `SecurityChecklist` W-01..W-10（只读 ConfigNode + 文件） |

白名单（`scripts/check-module-deps.py`，已生效）：`'owc-waf': {'owc-core','owc-container','owc-servlet','owc-monitor','owc-security'}`；`owc-bootstrap`/`owc-management`/`owc-cli` +`owc-waf`。依赖方向 `owc-bootstrap / owc-management / owc-cli → owc-waf → owc-container → owc-servlet → … → owc-core`，无环（`owc-container` 不依赖 `owc-waf`）。**WAF 无第三方运行时依赖**；OWASP CRS 规则文本/数据（Apache-2.0）内置于 `owc-waf` jar 资源（`rulesets/owc-crs/`，非 Maven 依赖）→ dist SBOM 含 `owc-waf`；无 libinjection/RE2J/ClamAV/ModSecurity。

### 3.3 JSP P3 预编译 CLI 依赖变更（2026-12-26，**已生效**）

> 来源：docs/design/jsp-taglib-design.md §20。**不新增任何第三方依赖**（`owc-jsp` 既有的 jakarta.servlet/jsp/el-api + expressly 随依赖传递进入 owc-cli 的编译/运行 classpath；dist 已因 `owc-bootstrap → owc-jsp` 含这些 jar）。

| 模块 | 依赖变更 | 说明 |
|---|---|---|
| `owc-cli` | +`owc-jsp`（compile） | `owc jspc --webapp DIR` 离线预编译/校验：复用 `JspPrecompiler`/`JspCompiler`/`JspTranslator`/`TaglibJspTranslator`/`TaglibRegistry`/`JspLineMap`/`TldCache`（不新写解析器） |
| `owc-jsp` | 不变（仍 `owc-core`, `owc-classloader`；第三方 servlet/jsp/el-api + expressly） | 新增 `JspPrecompiler`/`JspPrecompiledIndex`/`JspLineMap`/`TldCache` 等，无新依赖 |
| `scripts/check-module-deps.py` | ALLOWED `owc-cli` → `{'owc-core','owc-security','owc-waf','owc-jsp'}` | 20 modules / 20 nodes / 0 cycles |

依赖方向：`owc-cli → owc-jsp → {owc-core, owc-classloader}`；`owc-jsp` 不依赖 owc-cli / owc-container / owc-deployer，**无环**。`owc-cli` 新增依赖仅服务 `jspc` 本地命令（其余命令仍经 JDK HttpClient 访问管理 API，不触碰 owc-jsp）；`owc-cli` 仍不依赖 owc-container / owc-deployer / owc-bootstrap。`jspc` 的 web.xml `<jsp-config>` 解析在 owc-cli 本地实现（`JspcWebXml`，StAX；仅解析 jsp-property-group + taglib 映射），**不**为 CLI 引入 owc-deployer 依赖。

## 4. 依赖图（DAG，A → B 为“A 依赖 B”）

```
owc-bootstrap ──→ owc-management ──→ owc-container ──→ owc-servlet ──→ owc-session ──→ owc-core
     │                │                   │                  │
     │                │                   ├──→ owc-classloader ├──→ owc-core
     │                │                   ├──→ owc-security     │
     │                │                   └──→ owc-monitor      └──→ jakarta.servlet-api
     │                ├──→ owc-connector ──→ owc-network ──→ owc-core
     │                │        │            └──→ owc-core
     │                │        ├──→ owc-http ──→ owc-core
     │                │        ├──→ owc-security
     │                │        └──→ owc-monitor
     │                └──→ owc-security / owc-monitor
     ├──→ owc-deployer ──→ owc-container / owc-classloader / owc-core
     ├──→ owc-jsp ──→ owc-classloader / owc-core / jakarta.servlet.jsp-api / jakarta.el-api
     ├──→ owc-websocket ──→ owc-connector / owc-core / jakarta.websocket-api
     └──→ owc-cli ──→ owc-core / owc-jsp ──→ owc-classloader / owc-core

owc-examples：独立（部署对象）        owc-tests：test scope 引用全部
owc-distribution：仅打包 owc-bootstrap / owc-cli
```

无环证明：全部依赖沿“core → 支撑 → servlet → container → 装配”单向流动；唯一潜在闭环点（connector ↔ container）由 `RequestAdapter` 接口位于 owc-connector 一侧、实现位于 owc-container 一侧而被单向化。

## 5. 依赖纪律（强制规则）

1. **白名单**：任何 pom.xml 中的模块间依赖必须出现在第 3 节表中；违反即 CI 失败。
2. **禁环**：Phase 2 提供 `scripts/check-module-deps.sh` 解析依赖图并断言无环、断言方向合规；纳入 `mvn verify`。
3. **禁用容器/网络框架依赖**：maven-enforcer `bannedDependencies` 拒绝 tomcat/catalina/coyote/jasper/jetty/undertow/netty/gnu.trove 等坐标（org.apache.tomcat*、org.eclipse.jetty*、io.undertow*、io.netty*）——既保证“不依赖 Tomcat”可被机器验证，也约束“自研网络栈”决策不被绕过。
4. **外部接口与第三方分离**：jakarta.*-api 属“外部兼容接口”，只能出现在第 3 节列出的模块；实现类依赖（logback/jackson/asm/picocli）属于“第三方依赖”，各自声明在允许模块。
5. **禁止传递依赖泄露**：统一 `dependencyManagement` 定版本；模块间引用用 `provided`/`compile` 显式声明，发行包依赖树必须与本文一致（Phase 8 由 dependency-plugin `analyze` 复核）。
6. **scope 纪律**：测试依赖（junit/testcontainers 等）一律 `test` scope；示例依赖不进入发行包。

## 6. 模块完成标准（质量门禁摘要）

每个模块发布前必须满足：编译通过（`-Werror` 级别告警零容忍增量）、单元测试通过、接口文档齐备（模块 README + 本文件白名单一致）、依赖符合第 5 节全部规则、无已知严重安全问题。细则见 quality-gates.md。
