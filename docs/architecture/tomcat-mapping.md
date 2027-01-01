# OWC 与 Tomcat 功能对应关系

> **作者 / 维护者**：OpenWeb Container Project

> 文档编号：OWC-ARCH-002　|　所属阶段：Phase 1　|　状态：已评审基线
>
> 本表说明 OWC 能力与 Tomcat 的对应关系。原则：**对应“能力”，不继承“实现”**——所有实现均为 OWC 自主研发；未列入本表的 Tomcat 能力在 OWC 中默认不提供（裁剪项单列）。
>
> 图例：✅ 全量自主实现　◐ 部分实现（范围见 Servlet 兼容边界文档）　🚫 明确裁剪　⏳ 路线图规划

## 1. 运行时主体

| Tomcat 组件 | 作用 | OWC 对应 | 自主实现要点 | 差异与裁剪 |
|---|---|---|---|---|
| Server / Service | 顶层生命周期与资源组合 | owc-core `OwcRuntime` + owc-bootstrap `OwcServer`/`OwcService` | 统一上下文、组件注册表、事件总线、显式装配 | 配置 JSON 化；无反射实例化 |
| Catalina 容器树 | Engine/Host/Context/Wrapper | ✅ owc-container `Engine`/`Host`/`Context`/`Wrapper` | 自研容器树 + ContainerBase | 同名概念，独立接口设计 |
| Pipeline/Valve | 容器级责任链 | ✅ owc-container `Pipeline`/`Valve` | 自研责任链（Engine/Host/Context/Wrapper 四级 StandardValve） | 独立 API |
| Mapper/MapperListener | 集中式 URL 路由 | ✅ owc-container `Mapper` | 自研四级优先级匹配结构（exact/prefix/extension/default） | 独立数据结构 |
| Realm | 认证域 | ✅ `owc-servlet` `security.Realm`（`PropertiesRealm`/`MemoryRealm`）+ `SecurityContext`（2026-12-25） | BASIC/DIGEST（RFC 7617 / 7616：**SHA-256 兼容 MD5；qop=auth/auth-int；nc 重放防护**）+ `<security-constraint>` / `<login-config>` / `<security-role>`；`conf/realm.properties`；**2026-12-26：`@RolesAllowed`（JSR-250）已实现** | FORM / `@ServletSecurity` / `@RolesAllowed` 已实现；角色哈希 / `MD5-sess` 未做；不预置用户文件 |
| CoyoteAdapter | 连接器↔容器桥接 | ✅ owc-connector `RequestAdapter`（由 owc-container `ContainerAdapter` 实现） | 同构 Adapter 模式 | 传输对象为 owc-http 消息模型 |

## 2. 网络与协议

| Tomcat 组件 | 作用 | OWC 对应 | 自主实现要点 | 差异与裁剪 |
|---|---|---|---|---|
| NIO Endpoint（Acceptor/Poller） | Socket 生命周期 | ✅ owc-network `Acceptor`/`Poller`/`Channel` + owc-connector `NioEndpoint` | 自研 Selector 循环、注册唤醒队列、连接限额 | 不支持 NIO2/APR |
| Http11Processor | HTTP/1.1 连接状态机 | ✅ owc-connector `Http11Processor` + owc-http `Http11RequestParser` | 自研增量解析状态机、严格畸形报文拒绝 | 参数集独立命名与默认值 |
| Http11OutputBuffer | 响应序列化 | ✅ owc-http `Http11ResponseWriter` | chunked/keep-alive/Date 缓存/缓冲聚合 | — |
| HTTPS（JSSE SSLEngine） | TLS | ✅ owc-connector `TlsEndpoint` + owc-security `TlsContextFactory` | 自研 handshake 状态机封装 JDK SSLEngine | 仅 JDK 密码学实现，不引第三方 |
| AJP Connector | AJP 协议 | 🚫 不实现 | — | Ghostcat 教训；无 AJP 需求 |
| HTTP/2 (h2c/h2) | HTTP/2 | ✅ 已支持（2026-12-25，OWC-DESIGN-013） | h2c prior knowledge / Upgrade、TLS ALPN、HPACK、多路复用、流控；**2026-12-26：N7 h2 响应头校验、`Expect: 100-continue`、响应体/写队列上限、流式 CL 一致性、请求 trailers 校验** | 不做服务端推送 / 优先级 / CONNECT；h2 请求体仍缓冲、响应 trailers 未做；流式写为有界中止非阻塞背压（http2-design.md §12） |
| sendfile | 零拷贝静态文件 | ✅ 已实施（2026-12-25，OWC-DESIGN-011 §5/§13） | 明文 HTTP/1.1：`ResponseImpl` fileBody → `NioConnection.flushSendfile`（`FileChannel.transferTo`，≥48 KiB；**0.8.4：TLS HTTP/1.1 改为 64KiB 分块 SSLEngine 流式**；包装/多段 Range 回退字节体） | static-resource-cache-design.md §13 |

## 3. Servlet 兼容层

| Tomcat 能力 | OWC 对应 | 说明 |
|---|---|---|
| Request/Response 实现 | ✅ owc-servlet `RequestImpl`/`ResponseImpl` + Facade | 门面模式隔离应用可见对象 |
| FilterChain / Filter 映射 | ✅ owc-servlet `FilterChainImpl`（由 owc-container WrapperValve 构建） | dispatcher 类型完整支持 |
| AsyncContext | ✅ owc-servlet `AsyncContextImpl` | 含超时监听器、dispatch/complete |
| ServletContext 实现 | ✅ owc-servlet `ApplicationContextImpl` | 程序化注册 API（Servlet 3.0+） |
| RequestDispatcher | ✅ owc-servlet `RequestDispatcherImpl` | forward/include/error/async 四种派发 |
| 会话（HttpSession） | ✅ owc-session `OwcpSession` + `SessionManager` | 独立会话模块，见下 |
| Multipart（getPart） | ⏳ Phase 6 | 含大小限制与临时目录清理 |
| 跨 Context 派发（getContext(path)） | ✅ 2026-12-25（OWC-DESIGN-017） | 同 Host；**R2 起默认允许**（Servlet 6.0 / TCK `httpsessionx` 要求）；可 `setCrossContext(false)` / `owc.crossContext=false` context-param / 属性 / 系统属性 `-Dowc.crossContext=false` 拒绝；跨 Context forward/include → 目标 Filter/Servlet/JSP；**2026-12-26：跨 Context `getNamedDispatcher` 已支持（R2 起默认允许；未注册/空名→null）**；边界：Session 仍源 Context |

## 4. 会话管理

| Tomcat 能力 | OWC 对应 | 说明 |
|---|---|---|
| StandardManager | ✅ owc-session `SessionManager`（内存存储） | 每 Context 独立，定时清理 |
| PersistentManager | ✅ 部分：owc-session `SessionStore` SPI（`FileSessionStore`、`JdbcSessionStore`（2026-12-26，`session.persistence=jdbc`）；启动恢复/后台保存/停止保存） | 存储为 Java 序列化（未加密；DB 视为可信存储）；无跨节点锁/失效广播 |
| Session Cookie 配置 | ✅ `SessionCookiePolicy` | 默认 HttpOnly + SameSite=Lax + Secure(HTTPS 自动) |
| 会话固定攻击防护 | ✅ | 登录成功即轮换 Session ID |

## 5. 类加载与应用隔离

| Tomcat 能力 | OWC 对应 | 说明 |
|---|---|---|
| WebappClassLoader | ✅ owc-classloader `WebappClassLoader` | 委托策略可配置（默认 webapp-first，公共包 parent-first） |
| clearReferences 泄漏清理 | ✅ `LeakDetector`（ThreadLocal 清理、JDBC 注销、WeakReference 校验） | 泄漏测试纳入质量门禁 |
| Jar 扫描 | ✅ `JarScanner`（ZipFile 缓存） | 供注解扫描与 TLD 发现 |
| common/shared 共享库 | ✅ owc-bootstrap 公共 ClassLoader | 简化两级：common → webapp |

## 6. 应用部署

| Tomcat 能力 | OWC 对应 | 说明 |
|---|---|---|
| HostConfig/Deployer 目录部署 | ✅ owc-deployer `HostDeployer` | apps/ 目录监控（WatchService） |
| WAR 展开部署 | ✅ `WarExtractor` | 校验 zip 炸弹/穿越（安全要求） |
| 热部署/自动部署 | ✅ | 上下文 stop→卸载类加载器→redeploy |
| 部署失败回滚 | ✅ | 失败自动卸载并保留失败原因；版本化部署 ⏳ Phase 6 |
| web.xml 解析与合并 | ✅ `WebXmlParser`（StAX，禁 DTD/外部实体） | web-fragment 合并规则完整实现 |
| 注解扫描 | ✅ `AnnotationScanner`（基于 ASM） | @WebServlet/@WebFilter/@WebListener |
| ServletContainerInitializer | ✅ `SciProcessor`（@HandlesTypes 支持） | — |
| context.xml 描述符 | ◐ 改用 `context.json` | JSON 化决策 |

## 7. JSP / EL / WebSocket

| Tomcat 能力 | OWC 对应 | 说明 |
|---|---|---|
| Jasper（JSP 引擎） | ◐ owc-jsp `JspCompiler`（自研解析器 + JDK javac）+ `JspCodegen`/`PageLocalHoister` | **Pages 3.1 TCK R3 全量 `TCK-PASS`（708/708 = 100%；98/98 WAR RUNNING）**；范围见兼容边界文档 |
| EL（jakarta.el） | ✅ Expressly 5.0.0 实现（非 OWC 自研；EL API 5.0.1） | **EL 5.0 TCK 实现级 `TCK-PASS`（350/350；R5.1 el 349/349 复跑 + signature 1）**；**R5.1 起 EL 引擎固定 Expressly 5.0.0**（`ElEngine.expressionFactory()` 统一，`TagRuntime`/`JspFactoryImpl`/`LegacyElSupport` 全入口固定）、`jsp.el.engine` 已删（dead）、`ElEvaluator`/`ElRuntime` legacy-only；OWC 集成（`JspElContext` 标准 resolver 链；R5/T11 起 `jsp.el.static-access.enabled` 默认 true（false 非完整沙箱）；R3 起静态字段/方法 + `ImportHandler` 已启用；Pages el 25/25；自测 22 项）；受信模板模型（不可信模板需沙箱/开关，未做）；JSTL 不内置 |
| 标签库（JSTL/自定义 tag） | ✅ 自定义 tag / TLD / tag file / JSTL 机制（`jsp.taglib.enabled` **默认 true**，R5/T3 起；显式 false 为 legacy）；JSTL 3.0 实现不内置 | Tags 3.0 `TCK-NOT-RUN`（542 项；JSTL 不内置、`sql`/`xml` 不做） |
| WebSocket 容器 | ✅ owc-websocket（RFC 6455 + permessage-deflate + jakarta.websocket 2.1 服务端+客户端 + RFC 8441） | **WebSocket 2.1 TCK 全量 `TCK-PASS`（R3 737/737 = 100%；vacuous 0；部署 85/85 符合预期）**；客户端容器已实现；普通 CONNECT 隧道未做 |

## 8. 运维与安全

| Tomcat 能力 | OWC 对应 | 说明 |
|---|---|---|
| Manager 应用（Web 管理） | ✅ owc-management REST API（独立端口 9080，默认仅 127.0.0.1） | 认证/授权/审计强制 |
| 命令行管理 | 无 → owc-cli（start/stop/status/deploy/logs 等） | 通过管理 API 或本地控制 |
| JMX | ✅ owc-monitor MBean（域 `owc`） | 远程 JMX 默认禁用 |
| AccessLogValve | ✅ owc-container `AccessLog`（CLF/combined/自定义 pattern，异步落盘） | 默认开启 |
| 集群（会话复制） | 🚫 初期裁剪 | SessionStore SPI + 无状态设计点预留 |
| Comet/旧 IO API | 🚫（Servlet 3.1 起已移除） | — |
| Windows 服务 | ✅ 启动脚本 + 服务包装（Phase 8） | — |

## 9. 裁剪项清单（明确不做的 Tomcat 能力）

AJP、NIO2/APR、集群/会话复制、JNDI 全局命名、Comet、SSL 会话再协商复杂配置、WebDAV、JSTL 内置。以上每一项均有对应 ADR 或路线图条目，不会隐性引入。**HTTP/2（含 R3 真实 server push）已于 2026-12-25/R3 补充支持**（http2-design.md）；**跨 Context 派发已于 2026-12-25 补充支持**（**R2 起默认允许**；可 `setCrossContext(false)`/`owc.crossContext=false`/`-Dowc.crossContext=false` 拒绝；cross-context-dispatch-design.md）；**JSP tag 文件 / WebSocket 客户端 / RFC 8441 / EL 静态字段与方法（R3）均已实现并 TCK 验证**（旧「不做」清单已按实际调整；**HTTP/2 Push** R3 在 Servlet 6.0 目标下已实现并验证；Tomcat 11 移除 Push 属 EE 11 变化）。

> Tomcat 10.1 → 11 的移除/废弃项对照（SecurityManager、HTTP/2 Push、`<jsp:plugin>`、`isThreadSafe`、`ELResolver.getFeatureDescriptors` 等）与 OWC 对齐见 tomcat-11-removals.md；结论：OWC 不做项均非因「过时」而裁剪（AJP / WebSocket 客户端 / WebDAV / SSI 在 Tomcat 11 仍支持）。**范围决策（2026-12-25）**：当前版本继续以 Tomcat 10.1.x + Jakarta EE 10 为参考基线；Servlet 6.1 / EE 11 归下一大版本再计划。

> **R3 修复轮补充（2026-12-27，当前）**：Servlet 6.0.2 **1689/1689 = 100% → `TCK-PASS`**；Pages 3.1 **708/708 = 100% → `TCK-PASS`**；WebSocket 2.1 **737/737 = 100% → `TCK-PASS`**；EL 实现级 350/350（Expressly；R3 静态访问/Import 已启用；受信模板模型）；Auth 子集 36/36（`TCK-PARTIAL`）；R3 语义（真实 HTTP/2 push、H1 流式、chunked 非 multipart ReadListener、DD 权威、TLS clientcert、`PageLocalHoister`、`JspCodegen`、`SessionIdSupport`/`sendError`/`containerOutputStream`、`WsEndpointValidator`、单一 bootstrap/`RealmPrincipal`/单身份/`ClientAuth` 运行时）详见 R3 总览 与 设计/去重审计。
>
> **2026-12-26 第三轮 R3 补充**（历史）：JSR-250 派发目标重算（forward/include/error/async）+ `metadata-complete` 忽略 JSR-250 + `@DeclareRoles`/部署期角色校验（`DeclareRolesIntegrationTest` 5）；DIGEST `-sess`/`userhash`/`Authentication-Info`/nc 上限 4096；HTTP/2 请求体流式 + Servlet 4.0 trailers（h2；h1 chunked trailers 第四轮已实现）+ 417 连接窗口；WAF `FILES*`/`REQBODY_PROCESSOR`（第三轮时 538/13/561/47；第五轮后 547/4/570/50）；WebSocket `server_max_window_bits` 8–15（<15 stored-block 降级）；packed 上限；`OWC_` 环境变量覆盖、Prometheus 端点、远程 JMX（认证+TLS）；`host.unpackWars` 已接入；`@WebListener`/SCI 时机与 `welcome-file file` 保留边界。
