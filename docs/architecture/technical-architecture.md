# OWC 总体技术架构设计

> **R7 严格代码审查与修复轮（2026-12-27，当前结果；R7-D 已完成）**：`mvn -o clean verify` **1776 tests / 305 classes / 0 fail / 0 error / 2 skipped**（R6 1723/294 为历史）；`check-docs` **165 篇**；`check-module-deps` **21 模块 PASS**；R7 严格审查 8 路（SR-1～SR-7 + lead SR-8）：**P0=0、P1 10 项全修/闭环、已修 P2 39+**；`check-tck` 最终门禁见 `R7 最终门禁（check-tck 10/10；check-version 20/2；ci-gates 4/1）`；**未重跑性能基准**（R6-C 最近基线，不能宣称 R7 性能已复测）。详见 R7 总报告（含 8 篇 SR 报告索引）；**R7-D 已完成**：全轨 TCK **4/4 PASS**（Servlet **1689/1689**、Pages **708/708**、WebSocket **737/737**、Authentication **36/36 `TCK-PARTIAL`**）、EL 5.0 实现级 **350/350**、6 冒烟全部 PASS；R7 代码提交 A1 `34ab520` + A2 `852b01e`；R7 dist/SHA 见 `dist/*/SHA256SUMS`；tag `v0.8.6-r7`；最终门禁见 R7 总报告 §5.4。
> **R6 稳定化轮（2026-12-27，历史结果）**：`mvn -o clean verify` **1723 tests / 0 fail / 0 error / 2 skipped**（18 模块；R5.1 1701 为历史）；`check-docs` **155 篇**；`scripts/check-tck.py` **10/10 PASS**（静态一致性）；R6-A 审计/修复、R6-B 安全复评（WS 握手安全约束门，P1=0）、R6-C 性能（标准 5 场景 0.990×；JSP/EL `el.jsp` P0 回退已修）详见 R6 稳定化总报告；R6-D 全量 TCK/EL/6 冒烟/dist/SHA 已完成（全轨 TCK 4/4 PASS：Servlet 1689/1689、Pages 708/708、WebSocket 737/737、Auth 36/36；EL 350/350；tag `v0.8.6-r6`；以 `dist/*/SHA256SUMS` 为准）。

> **作者 / 维护者**：OpenWeb Container Project

> 文档编号：OWC-ARCH-004　|　所属阶段：Phase 1　|　状态：已评审基线
> 依赖文档：[module-dependencies.md](module-dependencies.md)（模块边界）、[lifecycle.md](../design/lifecycle.md)（生命周期）、[core-interfaces.md](core-interfaces.md)（接口签名）

## 1. 设计目标

以 Java 21 LTS 与自研 NIO 网络栈为基础，实现企业级 Java Web 中间件：HTTP/1.1、HTTPS/TLS、Jakarta Servlet 6.0 兼容、WAR 部署与多应用隔离、会话、监控与 REST 管理。硬性约束：**不依赖 Tomcat/Jetty/Undertow/Netty 等任何容器与网络框架**（机器可验证，见模块依赖纪律）；密码学仅使用 JDK JCA；第三方依赖逐一登记用途、版本、许可证与风险。

## 2. 架构原则

1. **分层单向依赖**：网络层 → 协议层 → 连接器层 → 容器层 → Servlet 兼容层 → 应用层；下层不感知上层。
2. **接口与实现分离**：每层以接口对外，实现可替换（如 SessionStore、Realm、UpgradeProtocol 均为 SPI）。
3. **统一生命周期**：所有组件遵循同一状态机，启动/停止顺序由组件树推导，杜绝“忘记关闭”类缺陷。
4. **Adapter 反转依赖**：连接器与容器通过 `RequestAdapter` 单向解耦。
5. **安全默认**：限制、超时、脱敏、最小暴露全部默认开启；管理面与业务面网络隔离。
6. **性能基本功**：池化缓冲、避免热路径分配、零拷贝文件传输、事件驱动 IO。
7. **显式装配**：不引入运行时 DI/反射装配；组件关系在 `OwcServerBuilder` 中以代码显式构建，编译期可查。
8. **克制裁剪**：不实现 AJP/集群等边际能力，聚焦主链路质量；裁剪项公开记录（HTTP/2 于 2026-12-25 追加支持，不再属于裁剪项）。

## 3. 运行时装配图（实例级）

```
OwcRuntime (owc-core: ConfigManager / ComponentRegistry / EventBus / Scheduler / Version)
   └── OwcServer (Lifecycle)
         └── OwcService (Lifecycle)
               ├── Connector[0..n]  (HTTP 8080 / HTTPS 8443 / MGMT 9080@127.0.0.1)
               │     └── Http11Protocol
               │           ├── NioEndpoint ── Acceptor/Poller(owc-network)
               │           ├── TransportListener(NioEndpoint) ── NioConnection + Http11Processor(owc-http 编解码)
               │           └── RequestAdapter ──────────────(由 bootstrap 注入)──┐
               │                                                                 ▼
               └── Engine ── Pipeline(EngineValve)
                     └── Host(defaultHost) ── Pipeline(HostValve)
                           └── Context(/app1,/app2…) ── Pipeline(ContextValve)   │
                                 ├── WebappClassLoader (owc-classloader)         │
                                 ├── SessionManager (owc-session)                │
                                 ├── Mapper 条目 (owc-container Mapper)          │
                                 └── Wrapper ── Pipeline(WrapperValve) ── Servlet│
                                          └── FilterChainImpl (owc-servlet)      │
                                                                            ◀────┘
辅助面: HostDeployer(owc-deployer) / ManagementAdapter(owc-management, 挂在 MGMT Connector)
        MetricsRegistry+JmxRegistrar(owc-monitor) / UpgradeProtocol SPI(owc-websocket)
```

## 4. 请求处理生命周期（12 阶段）

每一阶段均定义负责模块、关键接口、输入、输出、异常策略与超时策略。实现时各阶段必须有对应日志与指标埋点。

| # | 阶段 | 模块/接口 | 输入 | 输出 | 异常策略 | 超时策略 |
|---|---|---|---|---|---|---|
| 1 | TCP 连接建立 | owc-network `Acceptor`/`Transport` | SocketChannel | `Channel` 注册至 Poller | 限额满→直接关闭；accept 异常→记日志 | accept 阻塞式，无超时 |
| 2 | 事件轮询 | owc-network `Poller` | Selector 就绪事件 | 读/写就绪回调 | IO 异常→关闭连接 | 无（事件驱动） |
| 3 | 请求解析 | owc-http `Http11RequestParser` + owc-connector `Http11Processor` | ByteBuffer 增量输入 | `HttpRequestMessage`（方法/目标/版本/头） | 畸形报文→4xx 映射+强制断连（映射表见 [http11-compliance.md](../protocol/http11-compliance.md)） | 请求行/头读取限时（headerTimeout 20s） |
| 4 | 连接器构建上下文 | owc-connector `Connection`/`Http11Processor` | 解析结果 | `ConnectorRequest`（含 RequestBodySource） | 协议异常→500/400 | 请求体读取按 headerTimeout |
| 5 | Adapter 桥接 | owc-connector `RequestAdapter` | ConnectorRequest/Response | 进入容器管线 | 容器异常→500（脱敏） | 继承阶段 4 |
| 6 | 容器定位应用 | owc-container `Mapper` + `ContainerAdapter` | host 头/URI | Engine→Host→Context 定位结果 | 无匹配 Context→404；Host 非法→400 | 无 |
| 7 | Servlet 映射 | owc-container `Mapper`（wrapper 级） | 归一化路径 | Wrapper（exact/prefix/extension/default） | 无匹配→404；默认 Servlet 兜底 | 无 |
| 8 | FilterChain 构建与执行 | owc-container `WrapperValve` + owc-servlet `FilterChainImpl` | Filter 映射表 | 过滤链（REQUEST/FORWARD/INCLUDE/ERROR/ASYNC 类型） | Filter 异常→按错误页/500 | 无（业务时间不受容器限制） |
| 9 | Servlet 执行 | 用户 Servlet（经 owc-servlet Facade） | ServletRequest/Response | 业务结果或 AsyncContext 挂起 | ServletException→错误页/500；RuntimeException→500 | 支持 AsyncContext 显式超时 |
| 10 | Response 构建 | owc-servlet `ResponseImpl` + owc-http `Http11ResponseWriter` | 状态/头/体 | 序列化字节流（含 chunked；**2026-12-26 起在 Worker 线程执行**） | 提交后修改头→IllegalStateException（规范语义） | 无 |
| 11 | 写回客户端 | owc-connector `Connection` 写缓冲 + owc-network Poller 写就绪 | 输出缓冲 | 发送完成 | 客户端断开→中止；写失败→断连 | writeTimeout 60s |
| 12 | 连接复用/关闭 | owc-connector `Connection` 状态机 | keep-alive 判定 | 复用回 Poller 或关闭 | 歧义/错误→强制关闭 | keepAliveTimeout 30s / maxKeepAliveRequests 100 |

## 5. 线程模型

> **Phase 5 对齐说明（2026-12-24）**：本节已按实现复核并更新——HTTP 解析已下沉 Worker 线程（Poller 只做 socket 读/写与事件循环）；
> **2026-12-26 性能优化（Tier 2）**：普通 HTTP/1.1 响应序列化亦已下沉 Worker 线程（`NioConnection.prepareResponseBytes`；Poller 只做 socket 读/写、事件循环与 fileBody/sendfile、回退、池拒绝/drain 503、协议错误响应写回）；Poller 线程内投递的事件不再额外 `selector.wakeup()`（跨线程仍 wakeup；事件仍全部入队、由 Poller 线程串行执行）。详见 `docs/benchmarks/benchmark-report.md` §12 与 `PERFORMANCE.md`。
> 默认值 `pollerThreads=min(2, CPU)`、清扫周期 5s、容器后台 10s 均已在 `ConnectorConfig` / `StandardContext` 落地；
> 新增「部署扫描」「异步任务」两组线程（Phase 4/5 引入）。命名：`owc-acceptor`、`owc-poller-N`、`owc-http-worker-N`、
> `owc-scheduler-N`、`owc-async-timer`、`owc-async-N`；除 ShutdownHook 外全部为守护线程（lifecycle.md §7）。

| 线程组 | 数量（默认） | 职责 | 关键约束 |
|---|---|---|---|
| Acceptor | 1/Connector | 阻塞 accept，轮转投递给 Poller | 不执行任何 IO 读写 |
| Poller | min(2, CPU) / Connector | Selector 循环；读就绪→TransportListener.onReadable，写就绪→onWritable(flush)；socket 读/写与事件循环；**2026-12-26 起：普通 HTTP/1.1 响应序列化已下沉 Worker 线程**（fileBody/sendfile 零拷贝与回退、池拒绝/drain 503、协议错误响应仍在 Poller） | 注册经事件队列，规避 Selector 竞态；**不执行 HTTP 解析与业务**；`compact`/`interestOps` 等状态变更经事件队列回 Poller 线程串行；**Poller 线程内入队的事件不再额外 wakeup（T2-2，跨线程仍 wakeup）** |
| Worker 池 | maxThreads=128（共享，可按连接器隔离；2026-12-26 Tier 3 起，旧 200） | **HTTP 增量解析**（`NioConnection.parseAndDispatchOnWorker`）+ **业务执行**（适配器/Servlet）+ **普通 HTTP/1.1 响应序列化**（`prepareResponseBytes`，2026-12-26 T2-1） | 有界队列（acceptQueue=100）+ 满载拒绝→503；keep-alive 空闲连接不占 Worker |
| 超时清扫 | 1 个任务（全局 Scheduler） | 连接读写超时、keep-alive 超时、慢速请求侦测 | 周期 5s（`limits.sweepIntervalMs`，默认 5000），纯遍历不阻塞 |
| 容器后台 | 每 Context 1 个任务（全局 Scheduler） | 会话清理、Context 级维护（backgroundProcess） | 周期 10s |
| 部署扫描 | 1 个任务（全局 Scheduler） | `apps/` 目录轮询热部署：新增→部署、变更→重载、删除→卸载（`host.appBase` 已删除，应用目录固定 `$OWC_HOME/apps`） | 周期 `scanIntervalMs`（`DeployerConfig`，默认 10000ms；`host.deployCheckIntervalSec` 缺键 10s、显式 1..3600）；同一失败制品不重复尝试 |
| 周期泄漏检测（2026-12-26） | 1 个任务（全局 Scheduler，`HostDeployer`） | 对当前已部署应用调 `LeakDetector.cleanup`（JDBC 驱动注销 / ThreadLocal best-effort）；有清理记 WARN | 周期 `owc.leakDetectIntervalMs`（默认 60000ms；`<=0` 禁用）；stop 时取消；卸载时同步 cleanup 保留 |
| 异步任务 | `owc-async-timer` ×1（静态 daemon）+ `owc-async-N` 缓存线程池（daemon） | AsyncContext 超时定时器；`AsyncContext.start(Runnable)` 业务线程 | Worker 线程在异步期间等待完成；`owc-async-N` 有界池（默认 64 线程 + 256 队列，daemon；系统属性 `owc.async.maxThreads`/`queueSize`；饱和 503）；**R7：async 超时回调走独立 `owc-timeout-N` 有界池（默认 4 线程/1024 队列；`owc.async.timeoutThreads`/`timeoutQueueSize`；与 app 池隔离）**；指标 `owc.async.*`、`/api/v1/threads.asyncPool` |
| 优雅关闭 | 1（ShutdownHook） | 见 lifecycle.md 第 5 节 | 在 ShutdownHook 线程内逆序 stop/destroy（会触发 contextDestroyed / servlet.destroy 用户回调）；不新建线程 |

**默认值**（`ConnectorConfig` / `ConnectorConfig.fromConfig`）：`pollerThreads=min(2, CPU)`（可由 `limits.pollerThreads` 覆盖）、
`sweepIntervalMs=5000`（`limits.sweepIntervalMs`）、`maxThreads=128`（`limits.maxThreads`）、`maxQueueSize=200`（`limits.maxQueueSize`）、
`maxConnections=8192`、`acceptCount/backlog=100`。

> **已知缺口（Phase 5 时点，如实记录；2026-12-26 更新）**：① ~~优雅关闭 drain 期未实现~~ → **已实现**（`server.shutdownGracePeriodSec` 生效：停接入→新请求 503→排空在途/async→超时强制；`/health/ready` DOWN；`/api/v1/status.draining` 可观测）；
> ② ~~周期指标聚合（owc-monitor，10s）与 60s 泄漏检测周期任务尚未实现~~ → **已实现**（10s `MetricsAggregator` + JMX；`HostDeployer` 每 60s（`owc.leakDetectIntervalMs` 可覆盖）对已部署应用调 `LeakDetector.cleanup`，卸载时同步 cleanup 保留；指标 `owc.deployer.leakDetect.runs/leaks`）；
> ③ ~~`owc-async-N` 缓存线程池无上界~~ → **已实现有界池**（64 线程 + 256 队列；饱和 503；`owc.async.*` 指标）。
>
> **运维可观测（2026-12-26）**：`/api/v1/status` 增 `draining`；`/api/v1/threads` 增 `asyncPool`；指标新增 `owc.http.drain.inflight`（gauge）/`owc.http.drain.seconds`（累计秒）/`owc.http.drain.completed`/`owc.http.drain.timeouts`、`owc.async.active|queued|maxThreads|queueSize|poolSize|rejected`、`owc.deployer.leakDetect.runs|leaks`。`bin/owc stop`（POSIX）/`owc.ps1 stop` 等待 60s（grace 默认 30s，留余量）。详见 operations.md §2/§5/§10。

> **2026-12-26 Tier 3 默认变更（只改默认值，无设计/架构/逻辑变更）**：`limits.maxThreads` 200→**128**、`maxQueueSize` 100→**200**（在途受理 128+200=**328 ≥ 旧 300**，不降；并行 128 为折中）。相对旧默认 dynamic c16/32/64 **+7%/+16%/+18%**、json c32 +11%、static-1KB +7%；阻塞 c=120 持平、c=200 −30% 但 0 失败（64/100 会 77% 503 → 未采用）；**阻塞型负载建议 `maxThreads=200`**。实测见 [benchmark-report.md §14](../benchmarks/benchmark-report.md)；worker 直写原型（B1）已否定回退，worker 池 core/max/queue 策略仅原型评估、未实施（perf-improvement-analysis §15–§16）。

拒绝策略：Worker 池满载时**不接受新的请求处理**——对已解析请求直接回 503 并断连，绝不允许调用者线程执行任务（防线程池语义混乱）；连接限额 maxConnections=8192 在连接建立阶段独立控制。

## 6. 缓冲与内存策略

1. **请求头阶段**：连接级 direct 读缓冲 16KB（分桶池化：1K/2K/4K/8K/16K/32K/64K）。`MessageBytes` 双态（byte[]/String 惰性物化）为**性能迭代项**（Phase 3 未实现，解析器当前使用 String）。
2. **请求体**：Phase 3 为有界整体缓冲（≤ maxRequestBodySize，默认 10MB；RequestBodySource 统一视图），流式读取在 Phase 4 ServletInputStream 阶段引入；超限即 413 并断连。
3. **响应**：16KB 聚合写缓冲，头部+小体一次写出；大文件走 `FileChannel.transferTo` 零拷贝。
4. **池化纪律**：每 Poller 线程 freelist 优先归还，跨线程回收到全局队列；direct 内存用量纳入 owc-monitor（超阈值告警并降级为 heap 缓冲）。
5. **避免复制**：头名称哈希表直查；Date 头按秒缓存；静态资源 ETag/Last-Modified 计算缓存于 Context 级。

## 7. 应用隔离与类加载

两级类加载：公共 ClassLoader（OWC 运行库 + 第三方实现依赖）→ 每 Context 一个 `WebappClassLoader`（WEB-INF/classes、WEB-INF/lib）。默认委托策略：`java.*`/`jakarta.*`/`com.openweb.owc.*` 公共包 parent-first；应用包 webapp-first；策略可配置。卸载顺序：停 Context → 清会话/属性 → `LeakDetector`（ThreadLocal 清理、JDBC 注销）→ 关闭 Jar 句柄 → 引用释放。**运行期**（2026-12-26）：`HostDeployer` 每 60s（系统属性 `owc.leakDetectIntervalMs`；`<=0` 禁用）对已部署应用调用 `LeakDetector.cleanup`（`LeakDetector.cleanupWithReport` 返回清理计数；有清理记 WARN；`owc.deployer.leakDetect.runs/leaks` 指标），stop 时取消周期任务。JDBC 驱动注销经 webapp 类加载器的子加载器定义 `JdbcLeakPrevention` 后调用 `DriverManager`（JDK 9+ 的 `@CallerSensitive` 按调用者类加载器过滤，容器类加载器直接调用看不到应用驱动）；ThreadLocal 清理仍为 best-effort。详见 owc-classloader 模块文档（Phase 2）。

**JSP taglib 相关（Phase 9 P1 已实现）**：TLD 的 `tag-class`/`function-class` 必须由 WebappClassLoader 加载（webapp-first；容器类只读）；拒绝容器命名空间 `com.openweb.owc.*`、`java.*` 作为 tag/function 类；容器**不内置 JSTL 实现**（应用自带，与 Tomcat 一致）；`jakarta.*` 仍 parent-first。详见 jsp-taglib-design.md §6/§10。

## 8. 安全要点摘要

- 管理面独立连接器：默认 `127.0.0.1:9080`，token（PBKDF2 哈希存储）认证 + **可选 mTLS**（`management.tls.trustStore`/`clientAuth=want|need`；证书 CN→`mgmt-users` 用户；token 优先），RBAC（viewer/operator/admin），全量审计；非回环管理绑定需 `allowRemote` + `management.tls`，否则拒绝启动（2026-12-25 运行时强制）。业务连接器永不承载管理 REST；**admin-console 默认仅 loopback 可访问**（非回环 HTTP → 403；远程需 HTTPS + token；写配置需 admin token；2026-12-25 方案 A）。
- 解析期防御：TE+CL 冲突拒绝、严格行结束、头字符集校验、路径规范化（%2e%2e 解码后拒绝穿越、反斜杠一律拒绝）。
- 会话：SecureRandom 16 字节 ID、HttpOnly+SameSite=Lax 默认、登录轮换 ID。
- 响应安全头：X-Content-Type-Options、X-Frame-Options、Referrer-Policy 默认输出；HSTS 由配置启用。
- 日志脱敏：密码/Token/SessionID/Authorization 一律经 `SensitiveDataMasker` 处理。
- **JSP/EL（Phase 9 P1 已实现）**：TLD 用加固 StAX 解析（禁 DTD/外部实体；拒绝 DTD 型 TLD）、拒绝远程 URI（防 SSRF）与路径穿越；EL 函数仅来自 TLD 声明的 public static 方法（不启用静态导入）；**不提供 JSTL `sql`/`xml` 标签库**；`c:out` 默认转义；`max-*` 限额（TLD 大小/标签数/嵌套深度/body 缓冲/EL 长度）；错误页不回显表达式/堆栈。详见 jsp-taglib-design.md §10。
完整威胁模型见 [threat-model.md](../security/threat-model.md)。

## 9. 插件扩展点清单（SPI）

| 扩展点 | 所在模块 | 说明 | 示例实现 |
|---|---|---|---|
| `RequestAdapter` | owc-connector | 连接器→上层桥接 | ContainerAdapter、ManagementAdapter |
| `Valve` | owc-container | 容器级责任链节点 | AccessLog、限流 Valve |
| `UpgradeProtocol` | owc-connector | HTTP Upgrade 协议接管 | owc-websocket WsProtocol |
| `SessionStore` | owc-session | 会话持久化 | 内存（默认）、文件（`FileSessionStore`）、JDBC（`JdbcSessionStore`，2026-12-26） |
| `Realm` | owc-servlet `security` | 应用认证域（BASIC/DIGEST） | `PropertiesRealm`（`conf/realm.properties`）、`MemoryRealm`；管理面 token 在 owc-security；mTLS/LDAP 路线图 |
| `MetricsCollector` | owc-monitor | 指标采集器 | JVM/GC/Connector/Container |
| `ManagementEndpoint` | owc-management | 管理 REST 端点注册 | 内建端点 + 第三方插件 |
| `SessionIdGenerator` | owc-session | 会话 ID 生成策略 | SecureRandom 默认实现 |
| `AccessLogFormatter` | owc-container | 访问日志格式 | CLF/combined/自定义 pattern |

第三方插件以 `ServiceLoader` + `extensions/` 目录加载（公共类加载器），加载失败不影响主进程启动。

## 10. 关键架构决策记录（ADR 摘要）

| 编号 | 决策 | 理由 | 代价/后果 |
|---|---|---|---|
| ADR-001 | Java 21 + Maven 多模块 | LTS；与 Tomcat 11 同代；模块化支撑依赖纪律 | 放弃旧 JDK 兼容 |
| ADR-002 | 自研 NIO 网络栈（不用 Netty） | 自主可控核心诉求；可控攻击面 | 性能调优成本自担（风险 R-03） |
| ADR-003 | 配置 JSON 化（Jackson） | 消除 XML 解析攻击面；与管理 API 同构 | 运维习惯差异（开放问题 Q3） |
| ADR-004 | `RequestAdapter` 解耦连接器/容器 | 借鉴 Coyote↔Catalina 边界，依赖单向化 | 多一层适配对象 |
| ADR-005 | Pipeline/Valve 容器级扩展点 | 与 Servlet Filter 分层；支持运维横切能力 | 链上节点需纪律管理 |
| ADR-006 | Jakarta Servlet 6.0 为唯一兼容基线 | 同代稳定生态；边界显式化 | 不支持 EE11 新特性（路线图评估） |
| ADR-007 | 管理面独立连接器+默认本机 | 与业务面网络隔离；最小暴露 | 多一个端口 |
| ADR-008 | 显式代码装配，无 DI 框架 | 可调试、编译期安全 | 配置灵活性低于反射装配 |
| ADR-009 | 自研轻量指标库 + JMX 通道 | 自主可控；Micrometer 留作适配器路线图 | 指标功能收敛 |
| ADR-010 | JSP 自研编译器 + JDK javac | 不引 ECJ；JSP/EL 边界显式化 | EL 合规渐进 |
| ADR-011 | 基准对照用独立下载的 Tomcat 发行版 | 满足对比测试且不进依赖树 | 仅测试环境使用 |
| ADR-012 | 嵌入式 API（OwcServerBuilder）+ 开发模式（development=true） | IDE/JUnit/宿主应用直启；开发反馈环缩短；生产默认关闭 | dev/生产行为差异需测试覆盖 |
| ADR-013 | 三平台（Linux/macOS/Windows）开发与部署；发行 zip/tar + jpackage 原生安装器 | 覆盖企业实际环境；解压即用免安装；平台差异显式处理（大小写文件系统/信号/脚本） | 三平台 CI 与测试成本 |
| ADR-014（Phase 9 P1 已实现） | JSP taglib 扩展：EL 5.0 用 `org.glassfish.expressly:expressly`（不引 `org.apache.tomcat*`）；JSTL 不内置（应用自带）；TLD/EL/JSTL 按安全设计 S1–S14 | 填补 JSP 3.1 taglib 规范缺口；复用成熟 EL 实现；不触 enforcer 禁列；与 Tomcat 10.1 同代行为对齐 | 新增第三方依赖（Expressly）；EL 语义变化需回归；安全面扩大（需加固/限额） |
| ADR-015（Phase 9 P1 已实现） | taglib 能力全部留在 `owc-jsp`（+ `owc-deployer` 的 `<jsp-config>` 模型、`owc-bootstrap` 配置接线），不新增模块 | 模块边界/依赖白名单稳定；渐进可回退（`jsp.taglib.enabled`） | owc-jsp 体量增大（1555 行 → 预计数倍）；后续如膨胀再评估拆 `owc-jsp-taglib` |

## 11. 后续阶段接口预留

- **HTTP/2（2026-12-25 已实现，OWC-DESIGN-013）**：h2c（prior knowledge + Upgrade）与 TLS ALPN `h2`；`Http2Handler` + `http2/Hpack`；不做服务端推送 / 优先级 / CONNECT；响应流式/文件体分块/RFC 8441/Expect/上限 已支持（2026-12-26）；h2 请求体仍缓冲、响应 trailers 未做。
- **集群化**：SessionStore SPI + 无本地文件锁 + 全配置环境变量覆盖；**JDBC SessionStore 已交付（2026-12-26，共享库共享存储；无跨节点锁/失效广播/粘性路由）**；不预置集群模块。
- **云原生**：健康/就绪端点、优雅关闭信号、全 JSON 配置与 env 覆盖、Docker 非 root 运行，Phase 8 交付。

## 12. JSP taglib 扩展（Phase 9 P1 已实现）

> 状态：**P1 已实现**（2026-12-24，0.9.0 预览；`jsp.taglib.enabled` 当时默认 false，R3 前历史——**R5/T3 起默认 true**；`mvn clean verify` 367 项全绿；LegacyApp 登录页 HTTP 200）；**Phase 9 追加：默认静态资源 Servlet**（`owc-default` → `/`；LegacyApp `/` 200、16/16 静态资源 200；见 default-servlet-design.md）；并修 forward/include 保留 Filter 包装器（`RequestDispatcherWrapperIntegrationTest` 3 项；`mvn clean verify` 376 项全绿）。详细设计/实施记录：docs/design/jsp-taglib-design.md（OWC-DESIGN-007 §16）。P2：tag 文件/`#{}` deferred/`<jsp:attribute>` 等未开始。

| 项 | 设计 |
|---|---|
| 模块 | 全部在 `owc-jsp`（TldParser/TldScanner/TaglibRegistry、JspTranslator 扩展、TagRuntime、JspWriterImpl、PageContextImpl、EL 引擎适配、FunctionMapper）；`owc-deployer` 增 `<jsp-config><taglib>` 解析；`owc-bootstrap` 接线配置；不新增模块 |
| 依赖（已落地） | `org.glassfish.expressly:expressly:5.0.0`（EL 5.0 实现，EPL-2.0+GPL2-CPE）；JSTL **不内置**（应用自带 `jstl-1.2` 或 JSTL 3.x）→ 不改发行包依赖；`jakarta.servlet.jsp-api`/`jakarta.el-api` 已在 |
| TLD 来源 | `web.xml <jsp-config><taglib>` > `/WEB-INF/**.tld` > `WEB-INF/lib/*.jar` 内 `META-INF/*.tld`；可选旧 JSTL URI 别名表；**不按 URI 联网** |
| EL | **EL 引擎固定 Expressly 5.0.0**（`ElEngine.expressionFactory()` 统一；`TagRuntime`/`JspFactoryImpl`/`LegacyElSupport` 全入口固定，不再 `ExpressionFactory.newInstance()`）+ OWC 自研 **JSP/EL 集成**：自定义 `ELContext`/`ELResolver` 链 + `FunctionMapper`（TLD `<function>` → public static，签名校验）+ deferred + `ImportHandler`/static-access 开关；`${}` 立即求值；`#{...}` 真 deferred（R2 起 `jsp.el.deferred.enabled` 默认 true）；**`jsp.el.engine` 已于 R5.1 删除**（dead/无效键）；旧 `ElEvaluator`/`ElRuntime` 仅显式 `jsp.taglib.enabled=false` 时由 0.8.x 旧 `JspTranslator` 使用（**legacy-only** 子集，非 EL 5.0/不参与 EL TCK）；**JSTL 不内置** |
| 标签运行时 | `Tag`/`BodyTag`/`SimpleTag`、`TagSupport`/`BodyTagSupport`/`SimpleTagSupport`、`JspFragment`、`DynamicAttributes`（P1 可选）、`PageContext`、`JspWriter`/`BodyContent`；`<jsp:include>`/`<jsp:attribute>`/`<jsp:body>`/`<jsp:invoke>`/`<jsp:doBody>`；tag 文件与 `useBean` 等 → P2 |
| 安全 | TLD 加固 StAX（禁 DTD/外部实体；拒绝 DTD 型 TLD）；路径归一化在 docBase；函数仅 TLD 声明；不启用静态导入；**不做请求数据二次求值**；JSTL **无 `sql`/`xml`**；`c:out` 默认转义；`c:redirect`/`c:url` 校验；限额（`max-tld-bytes`/`max-tags`/`max-depth`/`max-body-bytes`/`max-expression-length`）；错误不回显 |
| 配置（R5.1 历史） | `jsp.taglib.enabled`（**默认 true**，R5/T3 起；原提案「默认 false 预览」为 R3 前历史）、`jsp.el.static-access.enabled`（**默认 true**，R5/T11；false 不是完整沙箱）、`jsp.el.deferred.enabled`（**默认 true**，R2 起）、`jsp.taglib.*` 限额、`jsp.taglib.uri-aliases`；**`jsp.el.engine` 已删除（R5.1；EL 引擎固定 Expressly 5.0.0，旧配置残留忽略）** |
| 阶段 | **Phase 9（提案）/ 0.9.0**：P1 ~15–20 人日（TLD+标签+EL 函数+JSTL 机制+安全+测试）；P2 ~10–15 人日（tag 文件/`#{}` deferred/`DynamicAttributes`/`useBean`/property-group/validator）；P3 预编译 CLI/错误行号 |
| 兼容性影响 | C1 未知 taglib 从"忽略"变"翻译错误"（规范行为；原「开关默认 false 过渡」为 R3 前历史，R5/T3 起默认 true）、C2 `out`→`JspWriter`、C3 EL 语义差异（旧 `ElEvaluator` 子集仅显式 `jsp.taglib.enabled=false` 的 legacy-only 路径；R5.1 起无引擎回退，EL 固定 Expressly）、C4 JSTL URI/版本、C6 `<jsp-config>` 开始生效、C7 首次编译变慢；详见设计 §11 |
| 决策（已确认） | 设计 §13 Q1–Q9 已确认并落地（Q7 修订为安全剥离 DOCTYPE 有限支持）；见 §16 实施记录 |

> **2026-12-26 第三轮 R3 补充**：HTTP/2 请求体流式（`StreamingRequestBody` 有界队列 + 流级窗口按消费归还）与 Servlet 4.0 请求/响应 trailers（h2）；`StandardContext.dispatch` 派发目标 JSR-250 重算；WAF `FILES*`/`REQBODY_PROCESSOR`；`JsonConfigManager` `OWC_` 环境变量覆盖（JSON 解析→覆盖→`${ENV}` 插值）；`PrometheusTextFormatter` + `/api/v1/metrics/prometheus`；`RemoteJmxServer`（RMI + password/access + TLS）；`PackedWarLimiter`；`StoredBlockDeflater`；Bootstrap shutdown hook 在 init/start 前注册。
