# API — 接口索引

> **作者 / 维护者**：OpenWeb Container Project

> 完整签名：[docs/architecture/core-interfaces.md](docs/architecture/core-interfaces.md)。语义变更须评审；0.x 版本不承诺二进制兼容。

## 1. 核心接口（Java API）

| 域 | 接口 | 模块 |
|---|---|---|
| 生命周期 | `Lifecycle`, `LifecycleState`, `LifecycleListener`, `LifecycleException` | owc-core |
| 运行时 | `OwcRuntime`, `ComponentRegistry`, `EventBus`, `ConfigManager`, `Scheduler`, `Resource` | owc-core |
| 组装（嵌入式 API） | `OwcServerBuilder`（IDE/JUnit/宿主应用内启动 OWC） | owc-bootstrap |
| 传输 | `Transport`, `TransportListener`, `Channel`, `Poller`, `ByteBufferPool`, `ConnectionCounter` | owc-network |
| 协议 | `HttpMethod`, `HttpVersion`, `HttpStatus`, `Headers`, `HttpRequestMessage`, `HttpResponseMessage`, `Http11RequestParser`, `Http11ResponseWriter`, `RequestBodySource`, `Cookie`（`MessageBytes` 为未实现的性能迭代项） | owc-http |
| 连接器 | `Connector`, `ConnectorConfig`, `Connection`, `ConnectionState`, `Http11Connector`, `NioEndpoint`, `Http11Processor`, `NioConnection`, **`RequestAdapter`**, `ConnectorRequest/Response`, `UpgradeProtocol`, `UpgradeHandler`, `UpgradeConnection`（P6 升级 SPI） | owc-connector |
| 容器 | `Container`, `Engine/Host/Context/Wrapper`, `Pipeline`, `Valve`, `Mapper`, `MappingResult`, `ContainerAdapter`, `ServletContainer`, `AccessLogValve`（P6） | owc-container |
| Servlet | `RequestImpl/ResponseImpl/Facade`, `FilterChainImpl`, `RequestDispatcherImpl`, `AsyncContextImpl`, `ApplicationContextImpl`, `ServletRegistrationImpl`, `FilterRegistrationImpl` | owc-servlet |
| 会话 | `SessionManager`, `DefaultSessionManager`, `OwcpSession`, `Session`, `SessionIdGenerator`, `SessionCookiePolicy`, `SessionStore`, `FileSessionStore`, `SessionData`（P6） | owc-session |
| 隔离 | `WebappClassLoader`, `ClassLoaderPolicy`, `DefaultClassLoaderPolicy`, `ClassMetadataReader`, `JarScanner`, `LeakDetector` | owc-classloader |
| 部署 | `Deployer`, `HostDeployer`, `DeployerConfig`, `DeploymentStatus`, `WebXmlParser`, `WebXml`, `AnnotationScanner`, `WarExtractor`, `SciProcessor` | owc-deployer |
| 安全 | `Pbkdf2PasswordHash`, `Role`, `ManagementUser`, `ManagementUserStore`, `SecurityHeaders`, `TlsConfig`, `TlsContextFactory`, `SecurityChecklist`, `SensitiveDataMasker`（P6；Realm/Authenticator/Authorizer/AuditSink 后续） | owc-security |
| 监控 | `MetricsRegistry`, `DefaultMetricsRegistry`, `Counter`/`Gauge`, `MetricsSnapshot`, `JvmMetrics`, `MetricsAggregator`, `JmxMetricsExporter`（P6） | owc-monitor |
| JSP | `JspTranslator`, `JspCompiler`, `JspServlet`, `HttpJspBase`, `ElEvaluator`, `ElRuntime`, `JspCompilationException` | owc-jsp |
| WebSocket | `WsUpgradeProtocol`, `WsFrame`/`WsFrameDecoder`/`WsFrameEncoder`, `WsConnection`, `WsSession`, `WsServerContainer`, `WsEndpoint`, `WsAnnotatedEndpoint`（P6：服务端） | owc-websocket |
| 管理 | `ManagementServer`, `ManagementAdapter`, `ManagementConfig`, `ManagementContext`, `AuditLogger`, `RateLimiter`, `LoginGuard`（P6 部分） | owc-management |
| CLI | `CliMain`, `ManagementClient`, `CliOptions`, `SecurityCheckCommand`, `UserAddCommand`（user-add；P8） | owc-cli |

## 2. 管理 REST API（v1 草案，Phase 6 实现）

前缀 `/api/v1`，默认仅 127.0.0.1:9080，Bearer token 认证，RBAC（viewer/operator/admin），全量审计。

> **已实现端点**：`GET /api/v1/health`（免认证）、`/api/v1/health/live`、`/api/v1/health/ready`、`GET /api/v1/status`、`GET /api/v1/metrics`、
> `GET /api/v1/applications`、`POST /api/v1/applications`（JSON `{"path":"..."}`）、`POST /api/v1/applications/reload`、`POST /api/v1/applications/undeploy`（JSON `{"contextPath":"/app"}`）、
> `GET /api/v1/audit?limit=N`、`POST /api/v1/server/shutdown`；**2026-12-25 新增（运行时只读视图，§2.1）**：`GET /api/v1/config`（脱敏只读）、`GET /api/v1/threads`、`GET /api/v1/connections`（viewer 可读，全量审计）。
> **2026-12-25 追加（§2.2 / §2.3）**：`GET /api/v1/applications/{ctx}`（单应用详情）、`POST /api/v1/applications/{ctx}/start` / `/stop`、`GET /api/v1/logs?tail=&name=`（脱敏）、`POST /api/v1/applications` 支持 **multipart/form-data** 上传 WAR；**管理面 mTLS**（`management.tls.trustStore` + `clientAuth=want|need`，客户端证书 CN → `mgmt-users` 用户）。
> **未交付**：`PUT /api/v1/config`（**不提供**：无热加载——配置写入走 admin-console 或编辑 server.json，除 WAF 开关/模式外重启生效）。Phase 8 新增 CLI 命令 `owc-cli user-add`（本地生成 mgmt-users，不经 REST）。

| 方法+路径 | 功能 | 角色 |
|---|---|---|
| GET /api/v1/health | 健康检查（liveness/readiness） | viewer |
| GET /api/v1/status | 版本/uptime/平台信息 | viewer |
| GET /api/v1/applications | 应用列表与部署状态 | viewer |
| GET /api/v1/applications/{ctx} | 单应用详情 | viewer |
| POST /api/v1/applications/deploy | 部署（multipart WAR，或服务器路径的 WAR / exploded 目录） | operator |
| POST /api/v1/applications/{ctx}/start \| /stop \| /reload \| /undeploy | 应用生命周期操作 | operator |
| GET /api/v1/metrics | 指标快照 | viewer |
| GET /api/v1/threads · /api/v1/connections | 线程/连接运行时快照（✅ 2026-12-25；见 §2.1） | viewer |
| GET /api/v1/config | 配置只读视图（脱敏；**无 PUT/热加载**；见 §2.1） | viewer |
| GET /api/v1/logs?tail= | 日志尾部（脱敏） | operator |
| POST /api/v1/server/shutdown | 优雅关闭 | admin |

错误统一 `{code, message, requestId}`；429 限流；401/403 语义严格区分。

### 2.1 运行时只读视图（2026-12-25 新增）

| 端点 | 返回（摘要） | 说明 |
|---|---|---|
| `GET /api/v1/config` | `{readOnly, configFile, baseDir, exists, size, mtimeMs, note, config:{...}}` | 解析实际 `server.json`（`context.configFile()` → 默认 `<baseDir>/conf/server.json`）；key 含 `password`/`secret`/`token`/`credential` → `***`（递归脱敏）；文件缺失 → `exists:false, config:null`；解析失败 → 500 `internal_error`。**只读**：PUT/POST → 405；不提供 `PUT /api/v1/config`（无热加载）。 |
| `GET /api/v1/threads` | `{timestampMs, total, peak, daemon, byState:{...}, workerPool:{name,poolSize,activeCount,corePoolSize,maximumPoolSize,largestPoolSize,queueSize,queueRemainingCapacity,taskCount,completedTaskCount}, asyncPool:{name:"owc-async",maxThreads,queueSize,active,queued,poolSize,rejected,initialized}, threads:[{id,name,state,daemon,priority,interrupted,stack:[...]}]}` | JVM 全部线程（栈顶 8 帧，按 id 升序）+ `owc-http-worker` 线程池统计 + **2026-12-26：`asyncPool`（`owc-async-N` 有界池即时值；`rejected` 累计）**。 |
| `GET /api/v1/connections` | `{timestampMs, active, maxConnections, connections:[{id, remoteAddr, remotePort, state, tls, keepAlive, upgraded, lastActivityMs, idleMs, requestCount}]}` | 业务连接器（`NioEndpoint`）活跃连接快照（按 id 升序）；管理面自身连接**不计入**；`active` = 当前连接数。 |

均需 Bearer token（viewer 及以上）；非 GET → 405；无 token → 401；审计 action：`config.read` / `threads.read` / `connections.read`。admin-console「05 运行时」区块展示三者（连接管理面后）。

> **2026-12-26 追加**：`GET /api/v1/status` 增 `"draining": <boolean>`（正常 false；`stop()` drain 期 true，此时 `ready=false`、`/health/ready` 503）；`GET /api/v1/threads` 增 `"asyncPool": {name:"owc-async",maxThreads,queueSize,active,queued,poolSize,rejected,initialized}`（进程级 `owc-async-N` 有界池即时值）。新指标：`owc.http.drain.inflight/seconds/completed/timeouts`、`owc.async.active/queued/maxThreads/queueSize/poolSize/rejected`、`owc.deployer.leakDetect.runs/leaks`（`GET /api/v1/metrics`）。

### 2.2 应用生命周期 / 日志 / multipart 上传（2026-12-25 追加）

> **2026-12-30 目录部署与热更新**：`POST /api/v1/applications` 的 JSON `{"path":"..."}` 接受 **WAR 或 exploded 目录**（服务端路径；相对路径按 `<baseDir>`/`$OWC_HOME` 解析，绝对路径亦可）。`apps/` 内路径 → 自动部署管理（持久、重启自动发现；同 context 同名目录优先于 WAR）；`apps/` 外路径 → **手工部署**（立即运行；`autoDeploy=true` 时与 `apps/` 内目录同样被扫描监控——源变化按 `host.reloadable`/`jsp.development` 规则热更新、源删除自动卸载；**重启后不自动恢复**）；`undeploy` 永不删除源文件。文件热更新开关：`host.reloadable`（缺省跟随 `autoDeploy`；`WEB-INF/classes`/`lib`/`web.xml` 变更触发 Context reload）、`jsp.development`（true → JSP 请求时热编译，不整应用 reload）；静态文件不触发 reload（`cacheTtl` 默认 5s）。详见 [configuration.md](docs/deployment/configuration.md)「目录（exploded）部署与热更新」。

| 端点 | 角色 | 请求 / 响应（摘要） | 边界 |
|---|---|---|---|
| `GET /api/v1/applications/{ctx}` | viewer | 200：与列表项同形 `{contextPath,state,sourcePath,message,deployTime,updatedAt}` | 未知 context → 404 `application_not_found`；`UNDEPLOYED` 条目仍返回 200 + `state=UNDEPLOYED`（与列表一致）；非法 context → 400 |
| `POST /api/v1/applications/{ctx}/start` | operator | 200 `{contextPath,state:"RUNNING"}` | 已 RUNNING → 幂等 200；未部署/未知 → 404；已 undeploy → 400 `start_failed`；GET → 405 |
| `POST /api/v1/applications/{ctx}/stop` | operator | 200 `{contextPath,state:"STOPPED"}` | Context `stop()`（不卸载；可再次 start）；STOPPED 期间业务请求 → 404（`ContainerAdapter` 检查 Context 非 STARTED）；未知 → 404 |
| `GET /api/v1/logs?tail=200&name=owc` | operator | 200 `{name,file,tail,exists,lines:[...],count,size,masked}` | `name` ∈ `owc`（默认）·`access`·`audit`·`waf`（固定白名单；非法/路径穿越 → 400）；`tail` 默认 200 / 最大 2000；只读文件末尾 ≤2 MiB；**脱敏**（`Bearer …` → `Bearer ***`；`token`/`password`/`secret`/`api_key`/`credential` 等 `key=value` → `***`，尽力而为）；文件不存在 → 200 `exists:false,lines:[]`；viewer → 403 |
| `POST /api/v1/applications`（`Content-Type: multipart/form-data; boundary=...`） | operator | 201 `{contextPath,state,uploaded,size}` | 文件 part（字段 `file`/`war`，或任意带 filename 的 part）；filename 必须是纯 `<name>.war`（`[A-Za-z0-9][A-Za-z0-9._-]{0,120}`）；保存到应用部署目录（`deployDir`，默认 `<baseDir>/apps`）后 `deployer.deploy()`；≤64 MiB（管理连接器 `maxRequestBodySize` 64 MiB）；部署失败清理上传文件；非法 multipart / 无文件 / 非 `.war` → 400；**既有 JSON `{"path":"..."}` 路径不变** |

审计 action：`applications.get` / `applications.start` / `applications.stop` / `logs.read` / `applications.deploy`（detail = context 或上传文件名）。`/api/v1/applications` 列表与详情共用 `applicationMap()` 字段。 **目录上传边界**：multipart 上传仍仅接受纯 `<name>.war`；exploded 目录需先放到服务端（`apps/` 内或任意服务端路径后经 JSON `path` 部署）。

### 2.3 管理面 mTLS（2026-12-25 追加）

配置（`management.tls` 下，与既有 `keyStore`/`keyStoreType`/`keyStorePassword`/`keyPassword`/`protocols`/`cipherSuites`/`hsts` 并列）：

| 键 | 默认 | 说明 |
|---|---|---|
| `management.tls.trustStore` / `trustStoreType` / `trustStorePassword` | 未配置 / `PKCS12` / 空 | 信任库（校验客户端证书）；相对路径按 baseDir 解析 |
| `management.tls.clientAuth` | `none` | `none`（不请求）· `want`（请求但可选）· `need`（强制受信客户端证书） |

- `clientAuth=need`：TLS 握手要求受信客户端证书（无证书 → 握手失败，拿不到 HTTP 响应）；`want`：提供了则校验，可不提供。
- **证书主体 → 角色映射**：取客户端证书 subject 的 **CN** → 在 `conf/mgmt-users` 中按用户名查找（`ManagementUserStore.forName(cn)`）→ 沿用该用户的角色（`admin`/`operator`/`viewer`）；CN 不在 `mgmt-users` / 无证书 → 无身份。
- **与 Bearer token 关系**：`Authorization: Bearer` 有效 → 以 token 用户为准（**token 优先**；证书存在也不覆盖 token 身份）；无有效 token 时回退到证书映射；两者都无/未映射 → 401 `unauthorized`。带无效 token + 已映射证书 → 证书认证成功。
- 审计：`actor` = 映射后的 `mgmt-users` 用户名，`roles` = 该用户角色（不新增审计字段）。
- 配置校验：`clientAuth=want|need` 必须有 `trustStore`，否则启动拒绝（`management.tls.clientAuth=… 需要 management.tls.trustStore`）；mTLS 建立在 `management.tls` HTTPS 之上（无 keyStore → 启动失败 `TLS keyStore 未配置`）。
- 边界：仅管理连接器的**身份映射**在此层（`ConnectorRequest.peerCertificates()` → `ManagementAdapter`）；业务连接器可解析同一组 `tls.*` 键（引擎会请求/要求客户端证书），但 **`jakarta.servlet.request.X509Certificate` 未填充、无 CLIENT-CERT 登录**（仍为边界）。CLIENT-CERT 认证、`run-as` 未做。

## 3. 版本策略

- 0.x：API 无兼容承诺，破坏性变更须评审 + CHANGELOG 显著标注；
- 1.0 起：语义化版本；公共接口冻结需 ADR；弃用先标记 `@Deprecated` 至少一个次版本。
