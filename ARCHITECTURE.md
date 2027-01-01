# ARCHITECTURE — OWC 总体架构

> **作者 / 维护者**：OpenWeb Container Project

> 详情：[docs/architecture/technical-architecture.md](docs/architecture/technical-architecture.md)、[docs/architecture/module-dependencies.md](docs/architecture/module-dependencies.md)

## 1. 分层结构

```
应用层          用户 Web 应用 / owc-examples（jakarta.servlet-api 6.0）
Servlet 兼容层   owc-servlet：Request/Response/FilterChain/Async/ServletContext 实现
容器层          owc-container：Engine/Host/Context/Wrapper + Pipeline/Valve + Mapper
连接器层        owc-connector：NioEndpoint/Http11Processor/Connection/TLS/Upgrade SPI
协议层          owc-http：HTTP/1.1 消息模型/解析器/写回器
传输层          owc-network：NIO 传输/Acceptor/Poller/缓冲池
基础层          owc-core：Lifecycle/EventBus/Config/ComponentRegistry/Scheduler
横切支撑        owc-session / owc-classloader / owc-security / owc-monitor
装配运维        owc-deployer / owc-jsp / owc-websocket / owc-management / owc-cli / owc-bootstrap
```

依赖方向一律自上而下；**连接器与容器通过 `RequestAdapter` 接口反转依赖**（连接器不依赖容器），全部模块关系构成无环 DAG（权威白名单见 module-dependencies 文档）。

分层与调用关系（Mermaid 图示；节点 ID 即模块名）：

```mermaid
flowchart TB
    client["客户端"] -->|"HTTP/1.1 · TLS"| conn
    subgraph l1["接入 / 协议 / 传输"]
        conn["owc-connector<br/>NioEndpoint · Http11Processor · Upgrade SPI"]
        http["owc-http<br/>消息模型 · 解析器 · 写回器"]
        net["owc-network<br/>NIO Transport · Acceptor · Poller"]
    end
    subgraph l2["容器 / Servlet"]
        cont["owc-container<br/>Engine → Host → Context → Wrapper<br/>Pipeline · Valve · Mapper"]
        serv["owc-servlet<br/>Request/Response · FilterChain · Async"]
        jsp["owc-jsp"]
        ws["owc-websocket"]
    end
    subgraph l3["基础 / 横切 / 装配"]
        core["owc-core<br/>Lifecycle · EventBus · Config · Scheduler"]
        deploy["owc-deployer"]
        cl["owc-classloader"]
        sec["owc-security"]
        mon["owc-monitor"]
        mgmt["owc-management"]
        cli["owc-cli"]
        boot["owc-bootstrap"]
    end
    conn --> cont
    http --- conn
    net --- conn
    cont --> serv
    serv --> jsp
    serv --> ws
    deploy --> cont
    cl --> deploy
    mgmt --> cont
    cli --> mgmt
    boot --> cont
```

## 2. 请求处理生命周期（12 阶段）

TCP 建立 → Poller 轮询 → 严格解析（畸形→4xx+断连）→ 连接器构建上下文 → Adapter 桥接 → Mapper 定位 Host/Context → Servlet 四级映射 → FilterChain → Servlet（含 Async 挂起）→ Response 构建 → 写回 → keep-alive 复用/关闭。每阶段的接口/输入/输出/异常/超时策略详见 technical-architecture 第 4 节。

请求处理时序（简化；12 阶段见 technical-architecture 第 4 节）：

```mermaid
sequenceDiagram
    participant C as 客户端
    participant N as owc-network
    participant H as owc-http
    participant K as owc-connector
    participant V as owc-container
    participant S as owc-servlet
    C->>N: TCP 连接 + HTTP/1.1 请求
    N->>H: 字节流 → 严格解析（畸形 → 4xx + 断连）
    H->>K: HttpRequestMessage
    K->>V: RequestAdapter 桥接
    V->>S: Mapper → FilterChain → Servlet（可 Async 挂起）
    S-->>V: Response
    V-->>K: 写回
    K-->>C: HTTP/1.1 响应（keep-alive 复用 / 关闭）
```

## 3. 线程模型

Acceptor(1) → Poller(min(2,CPU)) → 有界 Worker 池(maxThreads=128 / maxQueueSize=200，满载拒绝→503；2026-12-26 Tier 3 起，旧 200/100)；keep-alive 空闲连接不占 Worker；超时清扫与容器后台任务走统一 Scheduler；优雅关闭 drain 默认 30s。

## 4. 关键架构决策（ADR 摘要）

1. Java 21 LTS + Maven 多模块；2. 自研 NIO（不用 Netty）；3. 配置 JSON 化；4. RequestAdapter 解耦；5. Pipeline/Valve 容器级扩展点；6. Servlet 6.0 单一兼容基线；7. 管理面独立连接器默认本机；8. 显式装配无 DI 框架；9. 自研指标库 + JMX；10. JSP 自研编译器；11. 基准对照用独立下载的 Tomcat 夹具；12. 嵌入式 API + 开发模式；13. Linux/macOS/Windows 三平台开发与部署；14. JSP taglib 扩展（TLD/自定义标签/EL 函数/JSTL）— **Phase 9 P1/P2 已实现**（2026-12-24 起；**R5/T3 起 `jsp.taglib.enabled` 默认 true**，显式 false 回退 legacy；见 docs/design/jsp-taglib-design.md §16）。全文见 technical-architecture 第 10 节。

## 5. 与 Tomcat 的关系

参照 Tomcat 的**公开架构思想**（Adapter 反转、容器树生命周期、Pipeline/Valve、Mapper 集中路由、WebappClassLoader 隔离），全部以自研代码实现；能力对应关系逐项登记于 [docs/architecture/tomcat-mapping.md](docs/architecture/tomcat-mapping.md)；不实现 AJP/HTTP-2(0.x)/集群等裁剪项。

## 6. 术语表

| 术语 | 含义 |
|---|---|
| Engine / Host / Context / Wrapper | 容器树四级：引擎 / 虚拟主机 / Web 应用 / Servlet |
| Valve | 容器级责任链节点（区别于 Servlet Filter） |
| Mapper | 集中式 URL 路由组件（四级匹配优先级） |
| RequestAdapter | 连接器↔容器唯一桥接接口 |
| ConnectorRequest / ConnectorResponse | 连接器层传输对象（owc-http 消息模型 + 流式体） |
| WebappClassLoader | 每应用独立类加载器 |
| SessionStore | 会话持久化 SPI |
| OwcRuntime | 统一运行时上下文（配置/注册表/事件总线/调度器） |

## 7. JSP taglib 扩展（Phase 9 P1/P2 已实现；R5/T3 起默认开启）

> **P1 已实现**（2026-12-24，0.9.0 预览）；**P2（标准动作/tag 文件/deferred/property-group）已实现**；**R5/T3 起 `jsp.taglib.enabled` 默认 **true**（显式 false 回退 legacy；原「默认 false → 0.8.x 行为不变」为历史）**；**R5/T11 起 `jsp.el.static-access.enabled` 默认 true（false 不是完整沙箱）**；Pages 708/708 用产品默认配置验证。**EL 引擎固定 Expressly 5.0.0（`ElEngine`+`TagRuntime`+`JspFactoryImpl`+`LegacyElSupport` 全入口固定）；JSTL 不内置**。

owc-jsp 内部规划为四层：`TldScanner`/`TldParser` → `TaglibRegistry`（TLD 发现/解析/注册）→ `JspTranslator`（taglib 指令 + 标签语法 → 生成 Java）→ 运行期（`PageContextImpl`/`JspWriterImpl`/`TagRuntime`：Tag·BodyTag·SimpleTag）；EL 升级为 Jakarta EL 5.0（Expressly）+ TLD `<function>` 的 `FunctionMapper`；JSTL 只提供机制（应用自带实现，不内置；不提供 `sql`/`xml` 标签库）。安全边界不变（部署内容=受信代码），新增 TLD 解析/EL 函数/JSTL 语义按设计文档 §10 的 S1–S14 逐项加固；开关 `jsp.taglib.enabled` **R5/T3 起默认 true**（显式 false 为 legacy 回退）；EL 静态访问 `jsp.el.static-access.enabled` 默认 true（R5/T11；false 非完整沙箱）。

## 8. WAF（Phase 10 P1 已实现）

> 详见 docs/design/waf-design.md（OWC-DESIGN-009 §18 实施记录）。**P1 已实现**（2026-12-25，0.9.0 预览；`waf.enabled` 默认 **false**、`mode` 默认 detect）。

- 新模块 `owc-waf`（依赖 owc-core/owc-container/owc-servlet/owc-monitor/owc-security；**无第三方依赖**）：`WafValve` 插入 Engine pipeline（`AccessLogValve` → `WafValve` → `StandardEngineValve`），只读请求；block 时写容器自有 403 并短路。
- `WafManager`（`OwcServer` 持有，`ManagementContext.waf()` 暴露）→ `/api/v1/waf/*`、`owc-cli waf *`、`owc check W-*`；`waf.enabled=false` 不注册 Valve（零请求开销）；运行期 enable/disable 动态 `addValve/removeValve`。
- 规则：`owc-crs`（OWASP CRS 4.25.2 规则内容，included 367/skipped 59）+ `OWC-WAF-*` 自研；`SecRuleParser` → `WafEngine`（phase1/2、TX、异常评分、skipAfter、exclusions）；`RequestData.rawRequestPath` 供 `REQUEST_URI_RAW`。
- 配置 `waf.*`（见 configuration §7）、`conf/waf/{rulesets,custom,exclusions.json,state.json,updater-state.json}`、`logs/waf.log`、指标 `owc.waf.*`；LegacyApp detect 回归无误报、block 403 实测（legacy-app-legacyapp §5.8）。
- **P2/P3（§18.6）**：`LoginProtector`（撞库）、`UploadInspector`（上传/木马）、`RuleUpdater`（自动更新/回滚 → `state.ruleset` 切换）；响应侧 `WafValve.afterResponse` → `WafEngine.evaluateResponse`（CRS 950–956）+ `PhishingDetector` + CSP；`WafBlocklist` + `AutoBan`；规则内容 included 491（请求侧 + 响应侧）。
