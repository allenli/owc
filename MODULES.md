# MODULES — 模块总览

> **作者 / 维护者**：OpenWeb Container Project

> 权威依赖关系：[docs/architecture/module-dependencies.md](docs/architecture/module-dependencies.md)（pom 依赖必须与其中白名单一致）。
> 核心接口：[docs/architecture/core-interfaces.md](docs/architecture/core-interfaces.md)。

| 模块 | 职责 | 关键组件 | 状态 |
|---|---|---|---|
| **owc-core** | 生命周期/组件注册/事件总线/配置/统一上下文/资源/调度/异常 | Lifecycle, LifecycleBase, ComponentRegistry, EventBus, ConfigManager, OwcRuntime, Scheduler | ✅ P2 |
| **owc-network** | NIO 传输/Socket/Selector/缓冲池/限额/超时 | Transport, NioTransport, Poller, Channel, NioChannel, **TlsChannelState**(P6), ByteBufferPool, ConnectionCounter | ✅ P3（TLS 通道 P6） |
| **owc-http** | HTTP/1.1 编解码/头/体/Cookie/错误映射 | Http11RequestParser, Http11ResponseWriter, Headers, Cookie, 错误映射 | ✅ P3 |
| **owc-connector** | HTTP/HTTPS 连接器/TLS/连接状态机/升级 SPI | Connector, NioEndpoint, Http11Processor, NioConnection, RequestAdapter；P6：ConnectorConfig.tls / SSLContext+SSLEngine 接线（UpgradeProtocol 仍待 WebSocket 轮次） | ✅ P3（HTTP）/ ✅ P6（TLS） |
| **owc-container** | 容器树/责任链/路由/错误页/访问日志 | Engine/Host/Context/Wrapper, Pipeline/Valve, Mapper, ContainerAdapter, ServletContainer, AccessLogValve(P6) | ✅ P4（AccessLog/安全头 P6） |
| **owc-servlet** | Servlet 6.0 接口实现 | RequestImpl/ResponseImpl/Facade, ApplicationContextImpl, 注册 API, FilterChainImpl, RequestDispatcherImpl, AsyncContextImpl | ✅ P4 |
| **owc-session** | 会话管理 | SessionManager, OwcpSession, SessionIdGenerator, SessionCookiePolicy, SessionListenerSupport | ✅ P4（SessionStore SPI P6） |
| **owc-classloader** | 应用隔离与泄漏防护 | WebappClassLoader, ClassLoaderPolicy, JarScanner, ClassMetadataReader, LeakDetector | ✅ P5 |
| **owc-deployer** | WAR/目录部署与热部署 | HostDeployer, Deployer, DeployerConfig, WebXmlParser, WebXml, AnnotationScanner, WarExtractor, SciProcessor | ✅ P5 |
| **owc-management** | REST 管理面/健康检查 | ManagementServer, ManagementAdapter, ManagementConfig, AuditLogger, RateLimiter, LoginGuard | 🚧 P6（health/status/metrics/applications/audit/shutdown 已交付） |
| **owc-security** | TLS 配置/认证/RBAC/规范化/安全头/脱敏/审计 | Pbkdf2PasswordHash, Role, ManagementUserStore, SecurityHeaders, TlsConfig, TlsContextFactory, SecurityChecklist, SensitiveDataMasker | 🚧 P6（认证/TLS 上下文/清单已交付；mTLS/P7 加固待续） |
| **owc-monitor** | 指标/JMX | MetricsRegistry, Counter/Gauge, MetricsSnapshot, JvmMetrics, MetricsAggregator, JmxMetricsExporter | ✅ P6 |
| **owc-waf** | Web 应用防火墙（OWASP CRS 规则内容 + 自研 CRS 兼容子集引擎 + 自研 SQLi/XSS 启发式 + 撞库/上传/自动更新/响应侧） | WafValve, WafManager, WafEngine, SecRuleParser, WafTransforms, WafOperators, WafRuleSetLoader, WafExclusions, WafRequestContext, WafEventLogger, WafBlockResponse, WafConfig/WafStateStore, OwcSqli/OwcXss；P2/P3：LoginProtector, UploadInspector, RuleUpdater, PhishingDetector, WafBlocklist, AutoBan；规则资源 `rulesets/owc-crs`（CRS 4.25.2 请求侧 + 响应侧 950–956 + `OWC-WAF-*`） | ✅ P10 P1/P2/P3（`waf.enabled` 默认 false） |
| **owc-jsp** | JSP 自研编译与运行 | JspTranslator / TaglibJspTranslator, JspCompiler, JspServlet, HttpJspBase, ElEvaluator/ElRuntime（legacy）+ EL 5.0 Expressly（ElEngine/JspElContext/JspFunctions）；taglib：TldParser/TldScanner/TaglibRegistry；runtime：PageContextImpl/JspWriterImpl/BodyContentImpl/TagRuntime/JspFragmentImpl/JspFactoryImpl；JspOptions | ✅ P6（JSP 子集 + EL 子集）；**Phase 9 P1/P2 已实现；R5/T3 起 `jsp.taglib.enabled` 默认 true**（显式 false 回退 legacy；`jsp.el.static-access.enabled` 默认 true，R5/T11）：TLD/自定义标签/EL 5.0 函数/JSTL 机制；R5 Pages 708/708 产品默认配置 |
| **owc-websocket** | WebSocket 协议与端点 | WsUpgradeProtocol, WsFrameDecoder/WsFrameEncoder, WsConnection, WsSession, WsServerContainer, WsEndpoint, WsAnnotatedEndpoint | ✅ P6（服务端 RFC 6455＋jakarta.websocket 2.1；压缩/客户端/心跳待后续） |
| **owc-cli** | 命令行管理 | CliMain, ManagementClient, CliOptions, SecurityCheckCommand（version/help/check/health/status/apps/deploy/reload/undeploy/shutdown） | 🚧 P6（已交付核心命令；start/stop/restart/logs/init 待续） |
| **owc-bootstrap** | 组装入口 | Bootstrap, OwcServerBuilder, ShutdownHook, Http11Connector 装配, webapp 配置入口；P6：管理面/访问日志/指标/会话持久化/TLS 接线 | ✅ P2/P3/P4，P6 接线 |
| **owc-examples** | 示例应用（hello/filter/async/websocket/jsp） | HelloServlet, GreetingFilter, AppLifecycleListener, AsyncHelloServlet | ✅ P4 起 |
| **owc-tests** | 集成/差分/安全/泄漏/基准测试 | HttpMalformedCorpusTest, ServletContainerIntegrationTest, DeploymentIntegrationTest, ManagementIntegrationTest, CliManagementIntegrationTest, AccessLogIntegrationTest, SessionPersistenceIntegrationTest, SecurityAttackTest, StressOverloadTest, LeakSoakTest | ✅ P3 起（P6/P7 扩充；75 项） |
| **owc-distribution** | 发行装配（zip/tar/脚本/jpackage/Docker 文件/SBOM） | DistributionLauncher（jpackage 入口）；模板 `src/main/dist/{bin,conf,examples}`；`scripts/build-distribution.py`、`build-jpackage.py`、`generate-sbom.py`、`build-demo-wars.py`、`smoke-demo-apps.py` | ✅ P8（发行包/jpackage/SBOM 实测；Docker 文件未构建） |
| **owc-demos**（演示，非 reactor 模块） | 演示 WAR 应用集（Servlet/JSP/Struts2/Spring MVC/Spring Boot） | servlet-demo, jsp-demo, struts2-demo, springmvc-demo, springboot-demo | ✅ 2026-12（5 个实测通过；发行包 `examples/demos/`） |

每个模块的标准目录：`pom.xml`、`src/main/java`、`src/test/java`、模块 README（模块职责/接口/依赖/限制/完成状态）——Phase 2 随骨架一并建立。
