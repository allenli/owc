# WebSocket 协议实现与合规边界

> **作者 / 维护者**：OpenWeb Container Project

> 文档编号：OWC-PROTO-002　| 所属阶段：Phase 1　| 状态：已评审基线（2026-12-25 增强：permessage-deflate / 心跳 / Encoder·Decoder / Partial；2026-12-25 后续增强：Stream 编解码 / deflate 协商 / 自定义 Configurator / PongMessage / 自定义 Partial / Reader·InputStream；2026-12-26 程序化升级：upgradeHttpToWebSocket + HttpUpgradeHandler；2026-12-26 RFC 8441：WebSocket over HTTP/2）
> 实现位置：owc-websocket（RFC 6455 + jakarta.websocket 2.1 服务端），Phase 6 交付

> **当前实现状态（2026-12-26 第三轮校正；以下为最新，历史日期段落仅作追溯）**：
> - **RFC 6455 服务端**：升级 SPI、握手、帧编解码、分片、ping→pong、关闭/关闭码、UTF-8 严格校验（1007）、maxMessageSize（1009）、协议错误（1002）、`@ServerEndpoint` 注解端点与程序化 `ServerEndpointConfig`、`Session` 全方法、Basic/Async RemoteEndpoint。
> - **permessage-deflate（RFC 7692，§9.2）**：双向 context takeover / 按 offer 协商 `no_context_takeover`；`server_max_window_bits` **8–15 真窗口**（15 走 JDK `Deflater`；<15 用 stored-block 合法 raw DEFLATE 降级、无 LZ77 回引、压缩率 1:1）；`client_max_window_bits` 8–15 回显（服务端解压仍 15 位 inflater）；RSV1、分片、限额 1009、非法 deflate 1007、裸 offer 兼容旧回显、非法 offer 拒绝/回退。
> - **增强**：服务端主动 ping 心跳与空闲回收；`@OnMessage PongMessage`；Encoder/Decoder（含 TextStream/BinaryStream）与自定义类型 `MessageHandler.Whole/Partial`；Reader/InputStream 消息（整条缓冲后投递）；自定义 `Configurator`（`checkOrigin`/`modifyHandshake`/`getEndpointInstance`）；`upgradeHttpToWebSocket`（§9.7）与 `UpgradeWebConnection` 非阻塞 listeners；RFC 8441 WebSocket over HTTP/2（§10）。
> - **仍未实现/边界**：普通（非 WebSocket）HTTP/2 `CONNECT` 隧道（501）；`Configurator.getNegotiatedSubprotocol`/`getNegotiatedExtensions` 不调用；子协议仅协商不校验应用语义；Reader/InputStream 非增量；`client_max_window_bits` 仅回显、内部解压窗口仍 15 位（RFC 允许）；`server_max_window_bits<15` 为 stored-block 降级（合法真窗口、压缩率 1:1）；`MessageHandler.Partial<PongMessage>` 不适用/拒绝注册；CDI 集成未做。**客户端容器/握手/TLS/编解码已实现（2026-12-26/27；TCK api 47/47）；WAR `@ServerEndpoint`/`ServerApplicationConfig` 扫描注册与 negdep 校验已实现（negdep 71/71）**。

> **Phase 6 实现状态（2026-12-24）**：已交付服务端 RFC 6455：升级 SPI（`owc-connector.UpgradeProtocol`）、握手（Accept 计算/版本 13/Key 校验/子协议协商/无端点回退 HTTP 404）、帧编解码（强制掩码、RSV、控制帧规则、最小编码校验、7/16/64 位长度）、分片、ping→pong、关闭握手与关闭码校验、UTF-8 严格校验（1007）、maxMessageSize（1009）、协议错误（1002）、`@ServerEndpoint` 注解端点（@OnOpen/@OnMessage/@OnClose/@OnError/@PathParam，`@OnMessage` 返回值自动回发）、`ServerContainer.addEndpoint(Class|ServerEndpointConfig)`、`Session` 全方法、Basic/Async RemoteEndpoint。
> 当时未实现/边界（2026-12-24 历史；均已由后续增强实现，见上方当前状态与 §9）：permessage-deflate 压缩（Phase 7 评估）；客户端 API；服务端主动 ping 的 idleTimeout 心跳（`maxIdleTimeout` 仅保存）；Encoder/Decoder 注解；`MessageHandler.Partial`；`upgradeHttpToWebSocket`（Servlet 3.1 程序化升级入口）→ `UnsupportedOperationException`；子协议仅协商，不校验应用语义。
>
> **增强实现状态（2026-12-25）**：**permessage-deflate**（RFC 7692，双向 `no_context_takeover`；握手响应 `permessage-deflate; server_no_context_takeover; client_no_context_takeover`；首帧 RSV1；分片；解压后/压缩载荷限额 1009；非法 deflate 1007）；**服务端主动 ping 心跳**（空闲 `maxIdleTimeout` → PING → 再一个 timeout 无 PONG/入站活动 → close **1001 "idle timeout"**；PONG/任意入站帧重置；`<=0` 禁用；100ms 共享 daemon 扫描）；**Encoder/Decoder**（Text/Binary；`@ServerEndpoint(encoders/decoders)`、程序化 `ServerEndpointConfig`、`EndpointConfig.getEncoders/Decoders`、`@OnMessage` 自定义类型、`sendObject` 编码、typed `MessageHandler.Whole`）；**`MessageHandler.Partial` / `@OnMessage(partial, boolean last)`**（未压缩逐帧；压缩消息整条一次 `last=true`）；默认 `ServerEndpointConfig.Configurator` provider（`Builder.build()` 无需显式 configurator）。`WebSocketEnhancementIntegrationTest` 23 项；`mvn clean verify` **546 项全绿**。
> **当时仍未实现/边界（2026-12-25 历史；后由 §9 与本轮第三轮实现，见上方当前状态）**：`upgradeHttpToWebSocket`（程序化 Servlet 升级入口，当时仍 `UnsupportedOperationException`）；客户端 API；Encoder/Decoder Stream 变体；permessage-deflate 的 context takeover / 窗口位协商（当时强制 no_context_takeover、窗口 15；`server_max_window_bits<15` 的 offer 拒绝→明文回退）；`@OnMessage` 的 `PongMessage` 参数；自定义 `Configurator` 调用（`getEndpointInstance`/`modifyHandshake`/`checkOrigin`）；自定义类型 Partial；子协议仅协商不校验应用语义。
>
> **后续增强（2026-12-25 追加，§9）**：**Stream 编解码**（Encoder/Decoder TextStream·BinaryStream）、**permessage-deflate 协商**（context takeover / 窗口位，显式参数模式按 RFC 7692；裸 offer 兼容旧回显）、**自定义 Configurator**（`checkOrigin`/`modifyHandshake`/`getEndpointInstance`）、**`@OnMessage PongMessage`**、**自定义类型 `MessageHandler.Partial<T>`**、**Reader/InputStream 流式消息**（整条缓冲后投递）。（当时未实现项中 `upgradeHttpToWebSocket` 已由 §9.7 实现、`server_max_window_bits<15` 已由 §9.2 第三轮实现；剩余边界见上方当前状态。）
>
> **程序化升级（2026-12-26 追加，§9.7）**：**`HttpServletRequest.upgrade(Class<T extends HttpUpgradeHandler>)`**（`WebConnection` 阻塞原始字节流、`init`/`destroy` 生命周期、正常 HTTP 响应抑制）与 **`ServerContainer.upgradeHttpToWebSocket(...)`**（Servlet 程序化升级：握手校验 400/426、Configurator 三钩子、`pathParameters`、子协议/deflate 协商，后续帧复用 `WsConnection`/`WsSession`）；`OwcServer` 自动把 `WsServerContainer` 挂到每个 Context 的 `ServletContext` 规范属性 `jakarta.websocket.server.ServerContainer`。`WebSocketUpgradeIntegrationTest` 9 项；既有 WS 测试 9+23+10 零改动全绿。**此前历史段落中“`upgradeHttpToWebSocket` 未实现”的表述以本段与 §9.7 为准。**
>
> **RFC 8441 WebSocket over HTTP/2（2026-12-26 追加，§10）**：**`SETTINGS_ENABLE_CONNECT_PROTOCOL(0x8)=1`**（服务端 SETTINGS 宣告；客户端参数按 0/1 校验，非法值 → 连接错误 PROTOCOL_ERROR）；**扩展 CONNECT**（`:method=CONNECT` + `:protocol=websocket` + `:scheme`/`:path`/`:authority`）→ `:status 200` + 握手响应头（`Sec-WebSocket-Accept` 仅在客户端仍带 key 时回显；RFC 8441 不要求 key/Accept）+ 子协议 + permessage-deflate；该流 DATA 帧载荷即 WebSocket 帧（客户端→服务端掩码、服务端→客户端不掩码），出站受连接/流窗口与 peer MAX_FRAME_SIZE 约束，END_STREAM / RST_STREAM 映射关闭语义；复用 `WsConnection`/`WsSession`/`WsAnnotatedEndpoint`/`WsPerMessageDeflate`。新增 `WebSocketHttp2IntegrationTest` **17** 项；`Http2IntegrationTest` 12 + 既有 WS 51 项零回归。**此前历史段落中“RFC 8441 未做”的表述以本段与 §10 为准。**

## 1. 范围声明

- 协议：RFC 6455 完整（握手、帧、分片、控制帧、关闭握手），经 owc-connector 的 `UpgradeProtocol` SPI 接入（连接器不感知 WebSocket）。
- 传输：HTTP/1.1 `Upgrade`（预升级 / Servlet 程序化升级）+ **RFC 8441 WebSocket over HTTP/2（扩展 CONNECT，2026-12-26，§10）**；两种传输复用同一个 `WsConnection` 帧/会话/关闭状态机，仅字节来源/去向不同。
- API：jakarta.websocket **2.1**（EE 10）**服务端**端点：`@ServerEndpoint` 注解端点 + 程序化 `ServerContainer.addEndpoint`；**Servlet 程序化升级 `ServerContainer.upgradeHttpToWebSocket` 与 `HttpServletRequest.upgrade`/`HttpUpgradeHandler`/`WebConnection` 已实现（2026-12-26，§9.7）**；**客户端 Endpoint 不在 0.x 范围**。
- 扩展：**permessage-deflate 压缩 ✅（2026-12-25，RFC 7692；显式参数模式按 offer 协商 context takeover / 窗口位；裸 offer 兼容旧双向 `no_context_takeover` 回显，见 §9）**；其它扩展（`x-webkit-deflate-frame` 等）忽略；子协议（Sec-WebSocket-Protocol）协商支持（仅协商，不校验应用语义）。

## 2. 握手（RFC 6455 §4）

| 项 | 规则 |
|---|---|
| Upgrade 判定 | `Upgrade: websocket` + `Connection: Upgrade` + `Sec-WebSocket-Key`（16B base64）+ `Sec-WebSocket-Version: 13`，任一缺失 → 400 或 426 |
| 版本 | 仅接受 13；否则 426 + `Sec-WebSocket-Version: 13` |
| Accept 计算 | `SHA-1(Key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")` → base64（JDK MessageDigest） |
| 端点匹配 | URI 模板匹配（@ServerEndpoint 路径，含路径参数），无匹配 → 404 |
| 来源校验 | 可选策略（`checkOrigin` 配置，默认关闭但提供实现） |

## 3. 帧处理（§5）

- 帧头：FIN/RSV1-3/opcode/mask/length（7/16/64 位）完整状态机；RSV 位非 0（未协商扩展）→ 1002 关闭；
- **掩码强制**：客户端帧必须掩码，未掩码 → 1002 断开（防代理缓存投毒）；
- 分片：continuation 序列校验（首帧非 continuation、FIN 前必须连续）、控制帧禁止分片且长度 ≤125；
- 长度限制：maxMessageSize 默认 1MB → 超限 1009；分片累计超限同样 1009；**R9-DEPLOY-01（0.8.6）**：解析出帧头声明长度即按 `min(maxMessageSize, 64MiB)` 判超限 → 1009（不等整帧到齐；单帧硬上限 64MiB，`WsFrameDecoder.MAX_FRAME_SIZE`）；`append` 另有硬性缓冲上限兜底；`onData` 按 16KiB 分片喂入解码器（避免大块未解析字节整块入缓冲）；控制帧仍仅受 RFC 6455 的 125 字节限制（豁免 maxFrameSize 小值；缓冲上限取 `max(maxFrameSize,125)`）；
- UTF-8 严格校验：文本消息按 RFC 3629 校验（含分片边界），非法 → 1007；
- 控制帧：ping/pong/close 优先处理，可插队；pong 匹配最近 ping（心跳用）。

## 4. 关闭语义（§7）

| Close Code | 使用场景 |
|---|---|
| 1000 | 正常关闭 |
| 1001 | 端点离开（服务器关闭/超时） |
| 1002 | 协议错误（掩码缺失、RSV 非法） |
| 1007 | 文本编码非法 |
| 1008 | 策略拒绝（未注册端点） |
| 1009 | 消息过大 |
| 1011 | 服务器内部错误 |

关闭握手：收到 close → 回 close（镜像码）→ 关闭 TCP；主动关闭等待对端确认，超时（默认 5s）强制断开。未完成关闭握手即 TCP 断开 → 视为异常关闭（1006 语义，仅内部标记）。

## 5. 心跳与会话

- 服务端 idleTimeout 默认 60s（`Session.setMaxIdleTimeout(ms)` 可改；`<=0` 禁用）：空闲达到 timeout → 服务端发 PING；再经过一个 timeout 仍无 PONG/任意入站帧 → close **1001 "idle timeout"**；收到 PONG 或任意入站帧 → 刷新活动时间并重置计时（之后空闲会再次 PING）。共享 daemon 调度器（`owc-ws-heartbeat`，100ms 扫描，仅扫描有会话的容器）；
- PING/PONG 为**协议层心跳**（非业务心跳；应用层业务心跳仍由应用自行实现）；
- `Session`：消息发送队列 + 写出背压（队列上限默认 10 条/连接，超限抛 IllegalStateException，防内存耗尽）；
- 优雅关闭：drain 期内对 WebSocket 连接发送 1001 关闭帧，超时强制断开。

## 6. jakarta.websocket 2.1 覆盖矩阵

| 能力 | 状态 |
|---|---|
| @ServerEndpoint/@OnOpen/@OnMessage/@OnClose/@OnError | ✅ |
| 文本/二进制整体消息（String/byte[]/ByteBuffer） | ✅ |
| 路径参数、Session 注入、EndpointConfig | ✅ |
| 程序化 Endpoint（Endpoint 抽象类 + addEndpoint） | ✅ |
| ServerContainer/ServletContext 集成（规范属性 `jakarta.websocket.server.ServerContainer`） | ✅ 2026-12-26（`OwcServer` 自动挂载到每个 Context；已存在与之后动态 `addContext` 的 Context 均可取到；未显式 `websocket(...)` 的 Servlet 应用也可用） |
| permessage-deflate（RFC 7692；RSV1；分片；限额 1009；非法 1007） | ✅ 2026-12-25；**后续：context takeover / 窗口位协商（显式参数按 RFC；`server_max_window_bits` 8–15 真窗口——15 走 JDK Deflater，<15 走 stored-block 合法 raw DEFLATE 降级、无 LZ77 回引、压缩率 1:1；`client_max_window_bits` 8–15 回显；非法 offer 拒绝/回退；裸 offer 兼容旧回显；2026-12-26 第三轮：<15 已支持，见 §9.2）** |
| 服务端主动 ping 心跳 + maxIdleTimeout 空闲回收 | ✅ 2026-12-25（空闲→PING→再一个 timeout→close 1001；PONG/活动重置；默认 60s；<=0 禁用） |
| MessageHandler.Partial / `@OnMessage(partial, boolean last)` | ✅ 2026-12-25（未压缩逐帧；压缩消息整条一次 `last=true`）；**后续：自定义类型 Partial ✅**（逐帧 Decoder 解码 + last；`@OnMessage(MyType, boolean last)`；匿名 Partial 泛型推断） |
| Reader/InputStream 流式消息 | ✅ 2026-12-25 后续（`@OnMessage(Reader)` / `(InputStream)` / `MessageHandler.Whole<Reader/InputStream>`；**整条消息缓冲后投递**，非增量） |
| Encoder/Decoder 自动转换（Text/Binary；@ServerEndpoint；sendObject；@OnMessage 自定义类型；typed MessageHandler） | ✅ 2026-12-25（**后续：TextStream/BinaryStream 变体**；整消息编解码器优先） |
| `@OnMessage PongMessage` / `MessageHandler.Whole<PongMessage>` | ✅ 2026-12-25 后续（收到 PONG 帧触发；`getApplicationData()`） |
| 自定义 `Configurator`（`checkOrigin` / `modifyHandshake` / `getEndpointInstance`） | ✅ 2026-12-25 后续；`getNegotiatedSubprotocol`/`getNegotiatedExtensions` 仍不调用 |
| `upgradeHttpToWebSocket`（程序化 Servlet 升级） | ✅ 2026-12-26（握手校验 400/426/405、Configurator 三钩子、`pathParameters`、子协议/deflate、后续帧复用 `WsConnection`/`WsSession`；已提交/已升级 → `IllegalStateException`；HTTP/1.1） |
| `HttpServletRequest.upgrade(HttpUpgradeHandler)` / `WebConnection`（Servlet 6.0） | ✅ 2026-12-26（阻塞式原始字节流；请求头后已缓冲剩余字节交给 handler；正常 HTTP 响应被抑制；`init`/`destroy`；非阻塞 IO 不支持） |
| **RFC 8441 WebSocket over HTTP/2**（扩展 CONNECT `:protocol=websocket`；`SETTINGS_ENABLE_CONNECT_PROTOCOL`；DATA 隧道/流控/END_STREAM/RST_STREAM） | ✅ 2026-12-26（服务端 SETTINGS 0x8=1；扩展 CONNECT → 200 + Accept(客户端带 key 时)/子协议/deflate；`@ServerEndpoint`/程序化 `ServerEndpointConfig`/Configurator 三钩子/路径参数/Session/心跳/close 全部复用；h2c 明文 + wss over TLS ALPN h2；边界见 §10.3） |
| 客户端 Endpoint、CDI 集成 | 🚫 0.x |
| 每端点 MaxSession 限流 | ✅（配置项） |
| **Jakarta WebSocket 2.1 TCK（2.1.0，全量 5 组；R3 修复轮 2026-12-27）** | **`TCK-PASS`（全量通过；完全符合 TCK；按 TCK 判据，非官方认证/Compatible）**：**737/737 executed**；JavaTest **737P / 0F / 0E / 0 notRun，100%**；**vacuous 0，实质通过 737**；分组 api 47/0、spec 57/0、ee 561/0、negdep 71/0、signature 1/0；部署 **85/85 符合预期 = 56 RUNNING + 29 预期 FAILED**；`phase:"final-merged-r3"`；R3 `addEndpoint`→`WsEndpointValidator` 单一校验；R2 阶段 737/737、R2 前 637/737（86.4%）与基线 98/737 为历史；严格标签/Exclude 政策见 tck-compliance-design.md §7 |

> **TCK 视角的已知边界（R3 最终，2026-12-27）**：**客户端容器已实现（api 47/47）**、**WAR 端点集成与 negdep 校验已实现（negdep 71/71，29 个非法 WAR 均按规范部署失败）**；**R3 最终 737/737 = 100%，0 failed → `TCK-PASS`**（R2 阶段 737/737；R2 前 637/737 / 100 failed 与基线 98/737 为历史）；R3 `WsServerContainer.addEndpoint`→`WsEndpointValidator` 单一校验（旧 P0-2 绕过已修）；未覆盖：CDI 集成等；`Configurator.getNegotiatedSubprotocol/getNegotiatedExtensions` 等边界；普通 `CONNECT` 隧道仍 501（WS 扩展 CONNECT 已实现）；h2 严格 client-opt-in 未强制。**不得称官方认证/Compatible**；`TCK 通过 ≠ 全部兼容`。

## 7. 测试要求（Phase 6 验收）

1. 握手矩阵：缺失头/坏 key/版本错/无匹配端点 → 400/426/404；
2. 帧状态机穷举（含非法序列）：分片、插队控制帧、7/16/64 位长度边界；
3. 掩码/UTF-8/大小限制的强制断开用例（断言 close code）；
4. 心跳超时与优雅关闭集成测试；
5. 注解扫描与程序化端点功能测试（echo/chat 示例应用）；
6. **官方 WebSocket 2.1 TCK 全量（R3 最终，2026-12-27）**：官方独立 WebSocket TCK 2.1.0（EPL-2.0；与 Servlet TCK 独立）**5 组全量 737/737 executed**：**737 passed / 0 failed / 0 error / 0 notRun，100%；vacuous 0，实质通过 737**；分组 api 47/0、spec 57/0、ee 561/0、negdep 71/0、signature 1/0；部署 **85/85 符合预期 = 56 RUNNING + 29 预期 FAILED**；`phase:"final-merged-r3"`、`status:"TCK-PASS"`；**基线 98/737 → final-merged 637/737 → R2 737/737 → R3 737/737**；**`TCK-PASS`（全量通过；完全符合 TCK；按 TCK 判据，非官方认证/Compatible）**；


## 8. 增强实施记录（2026-12-25）

> 用户确认的本轮项：**WebSocket 增强（permessage-deflate / 心跳 / Encoder-Decoder）**。`mvn clean verify` → **546 项全绿**（523 → 546，+23 `WebSocketEnhancementIntegrationTest`）；既有 `WebSocketIntegrationTest` 9 项零改动通过。

**实现**

- **permessage-deflate**：`WsPerMessageDeflate`（协商/压缩/有界解压/`Extension` 实现）；`WsUpgradeProtocol` 解析 `Sec-WebSocket-Extensions`（多 offer、引号值、参数去重、未知参数拒绝），接受时 101 加 `Sec-WebSocket-Extensions: permessage-deflate; server_no_context_takeover; client_no_context_takeover`；未 offer/非法 → 不协商、RSV 仍严格 0。`WsFrame.rsv1()` + `WsFrameDecoder.setAllowRsv1(true)`（仅协商后允许数据首帧 RSV1；控制帧/续帧/RSV2/3 → 1002）。入站：首帧 RSV1 标记压缩、分片累积后 `Inflater(nowrap=true)` 有界解压（最多 maxMessageSize+1 → 1009；`DataFormatException` → 1007）；解压后文本严格 UTF-8；空消息正确。出站：每条数据消息独立 `Deflater(nowrap=true)` + `SYNC_FLUSH` 剥离尾 4 字节、首帧 FIN+RSV1、控制帧不压缩；`sendText/sendBinary` partial 序列在 `last=true` 时合并为单帧压缩发出；`Session.getNegotiatedExtensions()` 返回协商结果；`WsServerContainer.getInstalledExtensions()` 含扩展。
- **心跳 / idleTimeout**：`WsHeartbeatScheduler`（进程级共享 daemon 线程 `owc-ws-heartbeat`，100ms `scheduleWithFixedDelay`，仅有打开会话的容器被扫描、空则注销）；`WsConnection.checkIdle(now)`：`maxIdleTimeout<=0` 禁用；空闲≥timeout 且未挂起 PING → 发 PING（8 字节时间戳，不压缩）；已发 PING 且再过 timeout（`sincePing>=timeout || idle>=2*timeout`）→ close **1001 "idle timeout"**；PONG 或任意入站帧 → 刷新 `lastActivity`、清除 `pingPending`；`setMaxIdleTimeout` 实时生效；关闭路径 `AtomicBoolean` 防重复。
- **Encoder/Decoder**：`WsEndpoint.encoders()/decoders()`；`addEndpoint(Class)` 读 `@ServerEndpoint` 的 encoders/decoders；`addEndpoint(ServerEndpointConfig)` 读 `config.getEncoders()/getDecoders()`；`configView` 返回声明类。`WsCodecs` 每连接解析 `Encoder.Text<T>`/`Encoder.Binary<T>`/`Decoder.Text<T>`/`Decoder.Binary<T>` 泛型实参，`init(EndpointConfig)`（@OnOpen 前）与 `destroy()`（关闭时一次）。发送：`BasicRemote.sendObject`/`AsyncRemote.sendObject` 按类型选 Encoder（Text→文本帧 / Binary→二进制帧）；无匹配/`EncodeException` → IOException。接收：`@OnMessage` 自定义类型按方向选 Decoder；`willDecode=false`/`DecodeException`/null → 1007；返回值经 `sendObject` 自动回发。`addMessageHandler(Class<T>, Whole<T>)` 按 T 解码。
- **Partial**：`addMessageHandler(Class<T>, MessageHandler.Partial<T>)` 未压缩消息逐帧 `onMessage(partial, last)`（String / byte[] / ByteBuffer）；`@OnMessage` 识别带 `boolean last` 参数的方法；单帧也投递一次 `last=true`；`Whole` 仍只收到完整消息；压缩消息整条解压后投递一次 `last=true`；自定义类型 Partial 不支持（注册时 `IllegalArgumentException`）。
- **默认 Configurator provider**：新增 `WsConfigurator extends ServerEndpointConfig.Configurator` + `owc-websocket/src/main/resources/META-INF/services/jakarta.websocket.server.ServerEndpointConfig$Configurator` → 程序化 `ServerEndpointConfig.Builder.create(...).build()` 无需显式 `.configurator(...)`（此前 Jakarta API ServiceLoader 报 `Cannot load platform configurator`）。
- **测试**：`WebSocketEnhancementIntegrationTest` 23 项（delfate 协商/双向/分片/空/限额/非法/RSV、心跳 PING→1001 / PONG 保活 / 活动重置 / 禁用 / 容器默认、Encoder·Decoder Text·Binary / 生命周期 / @OnMessage 返回 / sendObject / 无编码器 / willDecode=false 1007 / 程序化配置、Partial + Whole / @OnMessage partial / typed Whole / 压缩消息 partial 一次）。

**边界 / 未做（2026-12-25 后续增强已覆盖见 §9）**：`upgradeHttpToWebSocket` 当时未做（**2026-12-26 已实现，见 §9.7**）；`server_max_window_bits<15` 当时未支持（**2026-12-26 第三轮已实现（stored-block 降级），见 §9.2**）；客户端 API；`Configurator.getNegotiatedSubprotocol/getNegotiatedExtensions` 不调用；子协议仅协商不校验应用语义；Reader/InputStream 不增量。

## 9. WebSocket 后续增强（2026-12-25 追加，已实现）

> 用户确认本轮项：**WebSocket 后续**。实现 6 项（均在 `owc-websocket` 内，既有 WS 测试 9+23 项零改动全绿）；`upgradeHttpToWebSocket` 需 connector/container/servlet/bootstrap 联动 → 本轮未做（**2026-12-26 已实现，见 §9.7**）。
> 测试：新增 `WebSocketFollowupIntegrationTest` **11** + `WsPerMessageDeflateTest` **10**（owc-websocket 单元；2026-12-26 第三轮各 +1/+4）。

### 9.1 Encoder/Decoder Stream 变体
- `WsCodecs` 解析并支持 `Encoder.TextStream<T>` / `Encoder.BinaryStream<T>` / `Decoder.TextStream<T>` / `Decoder.BinaryStream<T>`（含继承泛型）。
- 发送：`BasicRemote.sendObject`、`AsyncRemote.sendObject`、`@OnMessage` 返回值 → Stream Encoder（TextStream 写 `StringWriter` 后发文本帧；BinaryStream 写 `ByteArrayOutputStream` 后发二进制帧）；同类型整消息与 Stream 编解码器并存 → **整消息优先**。
- 接收：`@OnMessage` 自定义类型、typed `MessageHandler.Whole<T>`、自定义类型 Partial 均可走 Stream Decoder（整条消息的 `Reader`/`InputStream` 解码）；`DecodeException`/`IOException` → 1007。
- 注解 `@ServerEndpoint(encoders/decoders=...)` 与程序化 `ServerEndpointConfig` 均测。

### 9.2 permessage-deflate context takeover / 窗口位协商
- `WsPerMessageDeflate.negotiateDetailed()` → `Negotiation`（方向性 no_context_takeover、窗口位、响应头值、`Extension` 视图）；每条连接持久 `Compressor`/`Decompressor`：请求 no_context_takeover 的方向每条消息 `reset()`，否则复用 LZ77 上下文。
- **兼容模式**：offer 无显式参数（裸 `permessage-deflate`，或仅无值 `client_max_window_bits`）→ 仍回应 `permessage-deflate; server_no_context_takeover; client_no_context_takeover`（与旧行为一致；`WebSocketEnhancementIntegrationTest` 23 项全绿）。
- **显式参数模式**：任一显式参数 → 按 RFC 7692 逐项协商——两个 `no_context_takeover` 只在客户端请求时回显（未请求方向启用 context takeover）；**`server_max_window_bits=N` 接受 8–15 并回显 N**（见下）；`client_max_window_bits[=N]` 允许 8–15 回显原值（无值回显 15）；重复/未知参数、带值 no_context、前导零、非法窗口值（<8、>15、非数字、无值）→ 拒绝该 offer 并尝试后续；多 offer 回退。
- **`server_max_window_bits` 8–15 真窗口（2026-12-26 第三轮实现）**：
  - 协商：`server_max_window_bits=8..15` 均接受并回显所选值（≤ offer；本轮直接选 offer 值）；`=15` 仍走 JDK `Deflater(nowrap)`（32 KiB 窗口）原路径，行为不变；`<8`/`>15`/前导零/非数字/无值 → 拒绝该 offer（明文回退/尝试后续 offer）。
  - `<15` 的实现：`StoredBlockDeflater` 输出**仅含 stored block（BTYPE=00、BFINAL=0）的合法 raw DEFLATE 流**（每块 ≤65535 字节、`LEN`/`NLEN` little-endian；末尾空 stored 块作 SYNC_FLUSH 标记，按 RFC 7692 §7.2.3 剥离尾 4 字节 `0x00 0x00 0xFF 0xFF`、保留空块头 `0x00`）。**不做 LZ77 回引 → 历史距离恒为 0，压缩窗口严格 ≤ 协商的 N 位**；任何 ≥8 位窗口的客户端 inflater 均可解（测试用严格 stored-only 解析 + JDK `Inflater` 双验证）。这是**合法但压缩率 1:1 的降级**（每条消息开销 = 块数×5 字节 + 1 字节空块头），不是把 15 位窗口冒充为 N 位。
  - `no_context_takeover` / context takeover：stored block 无历史，两种模式输出逐字节一致；全块 BFINAL=0 + 空 stored 块收尾，context takeover 时客户端可复用同一 inflater 跨消息连续解压，no_context_takeover 时每条消息可用全新 inflater 独立解压。`server_no_context_takeover` 仅在 offer 请求时回显（兼容模式仍双向强制）。
  - 分片/空/大消息：空消息压缩载荷为单字节 `0x00`；>65535 字节拆多个 stored 块（如 70000 → 2 块、72000 → 2 块）；入站分片（RSV1 仅首帧、续帧 RSV1=0，控制帧可插队）沿既有累积+解压路径；出站压缩消息仍以单个 FIN+RSV1 数据帧发出（partial 合并语义不变）。
  - `client_max_window_bits` 行为不变：8–15 回显（无值回显 15），服务端入站仍用 JDK `Inflater(nowrap=true)` 15 位窗口解压（客户端 ≤N 位流合法；服务端解压窗口可大于 N）；`client_no_context_takeover` 决定入站 inflater 是否逐消息 reset。
- `session.getNegotiatedExtensions()` 与响应头一致（含所选 `server_max_window_bits`）；`getInstalledExtensions()` 保持旧描述。
- 边界：`server_max_window_bits<15` 的压缩率为 1:1（stored-block 降级，仅换取窗口合规，不节省带宽）；`client_max_window_bits` 仍仅回显、内部解压窗口 15 位（RFC 允许 MAY reduce）；15 位路径使用 JDK `Deflater`/`Inflater`（`client_max_window_bits` 不做服务端有界窗口 LZ77 编码）；`server_max_window_bits=8..14` 不做 LZ77 有界窗口压缩（不做假实现/不放宽校验）。

### 9.3 自定义 `Configurator`
- `@ServerEndpoint(configurator=...)` 与 `ServerEndpointConfig.Builder.configurator(...)` 真实生效。
- `checkOrigin(Origin)` false → `403 Forbidden`，不创建端点；`modifyHandshake(sec, req, resp)` 在 101 前调用（读请求头/参数/URI、写 `sec.getUserProperties()`（与 `EndpointConfig`/`session.getUserProperties()` 同 Map）、`response.getHeaders()` 追加响应头（禁止覆盖握手关键头/CRLF 注入）；`getEndpointInstance(Class)` 真实用于实例化（失败/null → 500，未发 101）。
- 新增 `WsHandshake`（`HandshakeRequest`/`HandshakeResponse` 实现、查询参数/URI）；`WsConfigurator` 显式覆盖 `checkOrigin/modifyHandshake/getNegotiatedSubprotocol/getNegotiatedExtensions/getEndpointInstance`。
- 边界：`getNegotiatedSubprotocol`/`getNegotiatedExtensions` 仍不调用（容器内建子协议/permessage-deflate 协商）。

### 9.4 `@OnMessage PongMessage`
- 收到 PONG 帧（opcode 10）→ 触发 `@OnMessage(PongMessage[, Session...])` 与 typed/legacy `Whole<PongMessage>`；`PongMessage.getApplicationData()` 返回 PONG 帧应用数据；PING→自动 PONG 与心跳不受影响；未声明类型的 lambda handler 不会被误投 PONG。
- 未做：`MessageHandler.Partial<PongMessage>`（不适用，已拒绝注册）。

### 9.5 自定义类型 `MessageHandler.Partial<T>` / `@OnMessage` 自定义类型 Partial
- `addMessageHandler(ChatMessage.class, Partial<ChatMessage>)`：未压缩消息逐帧 Decoder 解码 → `(decoded, last)`；压缩消息整条解压后一次 `last=true`；文本/二进制自定义类型、Decoder Text/Binary 及 Stream 变体均支持。
- `@OnMessage(ChatMessage, boolean last)`（含 Session 参数）同样逐帧解码；匿名 `MessageHandler.Partial<ChatMessage>`（不传 Class）通过泛型/桥接方法推断。
- 解压/解码失败 → 1007。

### 9.6 Reader / InputStream 流式消息
- `@OnMessage(Reader)`（文本）、`@OnMessage(InputStream)`（二进制）；返回 String/byte[]/自定义对象正常 `sendResult`；也支持 `MessageHandler.Whole<Reader>` / `Whole<InputStream>`。
- 边界：**整条消息在内存缓冲后**以 Reader/InputStream 投递（应用可流式读取，但非增量回调）；仍受 `maxMessageSize` 限制；不适用于 Partial。

### 9.7 `upgradeHttpToWebSocket` / Servlet 程序化升级（2026-12-26 已实现）

> 实现：connector 延迟升级 + container/servlet 桥接 + bootstrap ServletContext 属性 + websocket 程序化升级。新增 `WebSocketUpgradeIntegrationTest` **9** 项；既有 WS 测试 9 + 23 + 10 项零改动全绿。

**连接器延迟升级（owc-connector）**

- 新增 `RequestUpgrade`（`REQUEST_ATTRIBUTE = "com.openweb.owc.connector.RequestUpgrade"`；`UpgradeConnection upgrade(UpgradeHandlerFactory, ByteBuffer prelude)`、`isUpgraded()`）；`ConnectorRequest extends RequestUpgrade`，`ConnectorRequestImpl` 委托所属 `NioConnection`。
- `NioConnection.deferredUpgrade(...)`：仅在 `state=PROCESSING`（请求已完整解析、适配器处理中）且未升级时成功；创建 `UpgradeConnectionImpl` → 工厂创建处理器 → 先把 `prelude`（如 101 响应）入队 → 向 Poller 投递 `startUpgraded`（请求头之后已读缓冲的剩余字节作为 `initialData` 交给 `onUpgrade`，后续字节走 `onData`）。`dispatchRequestOnWorker` 在适配器返回后若 `request.isUpgraded()` 则**跳过正常 HTTP 响应写回**（不写状态行/头/体）。写侧复用 `UpgradeConnectionImpl`（TLS 连接同样经 `NioChannel`/`flushUpgraded` 待写密文处理）。连接器预升级路径 `tryUpgrade`（适配器前按注册端点路径匹配）保持不变。

**Servlet 层（owc-servlet / owc-container）**

- `RequestImpl.upgrade(Class<T extends HttpUpgradeHandler>)`：校验 `handlerClass`/`upgradeSupport`/响应未提交（已提交 → `IllegalStateException`）/未升级（→ `IllegalStateException`）；反射实例化（无参构造，可非 public）；经 `ServletUpgradeSupport` 接管；同步调用 `HttpUpgradeHandler.init(WebConnection)` 并返回实例；`destroy()` 在连接关闭 / init 失败时幂等调用一次；升级后 `ResponseImpl.markCommitted()`，`ContainerAdapter` 跳过错误处理与 `commit`（仍调用 `requestDestroyed` 监听器）；`getHeader/getPathInfo/getParameter` 等请求方法继续可用（请求数据不可变）。
- 新增 `ServletUpgradeSupport`（`Listener.onData/onClosed`、`Connection.write/close`、`isUpgraded()`）、`UpgradeWebConnection`（阻塞 `ServletInputStream`/`ServletOutputStream`；请求后剩余字节 + 后续字节进队列；写经连接器队列；**非阻塞 `setReadListener`/`setWriteListener` 已支持（P2-9）**：需请求已 `startAsync()`，经 `AsyncContext.start(...)` 的 `owc-async-N` 线程回调 `onDataAvailable/onAllDataRead/onWritePossible/onError`，校验语义与普通 Servlet 流一致，未设置 listener 时保持阻塞语义）、`ConnectorUpgradeSupport`（owc-container 把 Servlet SPI 桥接到连接器 `RequestUpgrade`）。
- `ContainerAdapter` 派发前：`request.setUpgradeSupport(new ConnectorUpgradeSupport(connectorRequest))` + Servlet 请求属性 `RequestUpgrade.REQUEST_ATTRIBUTE` = `connectorRequest`；pipeline 返回后若 `request.isUpgraded()`（含 WebSocket 程序化升级直接经 `RequestUpgrade` 接管）则跳过错误处理/`commit`。

**WebSocket 程序化升级（owc-websocket）**

- `WsServerContainer.upgradeHttpToWebSocket(Object req, Object resp, ServerEndpointConfig sec, Map<String,String> pathParameters)`（`throws IOException, DeploymentException`）：
  1. 反射视图 `ServletUpgradeExchange`（owc-websocket 不依赖 servlet-api）：读 method/headers/URI/query/secure/committed、写普通 HTTP 错误响应、从请求属性 `RequestUpgrade.REQUEST_ATTRIBUTE` 取连接接管入口。
  2. 状态：`upgrade == null`（非 OWC 容器派发）→ `IllegalStateException`；`upgrade.isUpgraded()` → `IllegalStateException("Request has already been upgraded")`；响应 `isCommitted()` → `IllegalStateException("...already committed")`。
  3. 握手校验（RFC 6455 §4.2.1）：非 GET → 405；缺 `Upgrade: websocket` 或 `Connection` 无 `upgrade` token → 400；`Sec-WebSocket-Version != 13` → 426 + `Sec-WebSocket-Version: 13`；`Sec-WebSocket-Key` 非法（非 16B base64）→ 400；不合法时写普通 HTTP 文本错误并返回（**不写 101、不接管**，回退正常 HTTP）。
  4. 端点：以显式 `ServerEndpointConfig`（endpointClass/path/subprotocols/encoders/decoders/configurator/userProperties）+ 传入 `pathParameters` 构造本连接的 `WsEndpoint`/`Match`（不查注册表、不做路径匹配；`addEndpoint` 注册路径仍用于连接器预升级）。
  5. 复用 `checkOrigin`（false → 403）、`modifyHandshake`（`WsHandshake.Request` 由 Servlet headers/query/URI 构造；可写 userProperties/追加响应头，关键头不可覆盖；异常 → 500）、`getEndpointInstance`（异常/null → 500）；复用 `WsUpgradeProtocol.negotiate` 子协议 + `WsPerMessageDeflate.negotiateDetailed`；`WsUpgradeProtocol.switchingProtocols(...)` 共享 101 响应构造（与预升级路径一致）。
  6. 经 `RequestUpgrade.upgrade(factory, prelude=101)` 接管：连接器先写 101 再回调既有 `WsConnection.onUpgrade`（`WsConnection` 新增 Servlet 元数据构造重载：query/URI/secure）；后续帧、分片、ping/pong、close、心跳、deflate、`WsSession`/`WsAnnotatedEndpoint`/`@PathParam` 全部复用既有实现。
- `ServletContext` 属性：`OwcServer` 在存在 Servlet 容器时都创建 `WsServerContainer`（未调用 `websocket(...)` 也可用），并 `ServletContainer.setContextAttribute("jakarta.websocket.server.ServerContainer", ws)`：已存在与之后动态 `addContext`（部署器）创建的 Context 的 `ServletContext` 均可取到，类型为 `jakarta.websocket.server.ServerContainer`。
- 停止清理：`WsServerContainer.closeAllSessions()`（向打开会话发 1001 close 帧并关闭；`OwcServer.stopInternal` 在 `connector.stop()` 前调用）；`connector.stop()`/`NioTransport.stop` 兜底关闭连接并触发 `UpgradeHandler.onClose` → `WsSession.markClosed` → `openSessions` 清空、心跳调度注销。

**边界 / 未做**

- 仅 HTTP/1.1 `Upgrade` 握手（RFC 8441 WebSocket over HTTP/2 当时未做 → **2026-12-26 已实现，见 §10**）；程序化升级 `upgradeHttpToWebSocket` 仍只用于 HTTP/1.1 请求（h2 走扩展 CONNECT，不经过 Servlet 派发）。
- `HttpUpgradeHandler` 的 `WebConnection` 默认阻塞式流；`ServletInputStream.setReadListener`/`ServletOutputStream.setWriteListener` 已支持（P2-9，见上），但为「连接器投递 + 容器队列 + 就绪事件」模型（非 socket 级背压流式非阻塞 IO；写侧 `isReady()` 恒 true、经连接器队列异步冲刷，无阻塞背压等待），且需请求已 `startAsync()`、由应用 `AsyncContext.complete()` 结束。
- `RequestImpl.upgrade` 不限制 HTTP 方法（要求请求已完整解析）；WebSocket 程序化升级要求 GET。
- 预升级路径优先：请求路径命中 `addEndpoint` 注册端点时由连接器预升级处理，不会进入同路径 Servlet；`upgradeHttpToWebSocket` 传入的显式 config **不加入注册表**。
- `ServerEndpointConfig.getEndpointClass()` 需为 `@ServerEndpoint` 注解类（与 `addEndpoint` 一致；`jakarta.websocket.Endpoint` 抽象子类不支持）。
- 非 OWC 容器派发 / 非 Servlet 对象 → `IllegalStateException` / `IllegalArgumentException`。
- TLS（wss）：延迟升级复用 `NioChannel`/`UpgradeConnectionImpl` 的 TLS 读写路径；已新增 `programmaticUpgradeWorksOverTls`（TLS 1.2/1.3 自签证书，wss 握手 + echo + close）；明文 HTTP 为必测主路径。
- 客户端容器已实现（`ContainerProvider`/`WebSocketContainer`/client Session/RemoteEndpoint/ClientEndpointConfig/握手/TLS/编解码；TCK api 47/47）；`getNegotiatedSubprotocol/getNegotiatedExtensions` 仍不调用；Reader/InputStream 仍整条缓冲；剩余 0 failed 见 §TCK 与报告 §8.8。

### 9.8 测试（新增）
- `WebSocketFollowupIntegrationTest` **11**：`streamEncoderDecoderVariantsRoundTrip`、`streamCodecsWithProgrammaticServerEndpointConfig`、`deflateExplicitNegotiationAndWindowBitsMatrix`、`serverMaxWindowBitsBelow15NegotiatesAndEmitsStoredBlockFrames`（2026-12-26 第三轮新增：8/9/10/14 协商回显、stored-block 帧解析、空/二进制/>65535 多块/分片、no_context_takeover、双向 context takeover、`client_max_window_bits` 与 15 位对比）、`serverContextTakeoverReusesLz77WindowAcrossMessages`、`clientContextTakeoverReusesLz77WindowAcrossMessages`、`customConfiguratorForAnnotatedEndpoint`、`customConfiguratorForProgrammaticEndpointConfig`、`pongMessageAnnotatedAndTypedMessageHandler`、`customTypePartialHandlersAndAnnotatedPartial`、`readerAndInputStreamStreamingMessages`。
- `WsPerMessageDeflateTest` **10**：`legacyOfferWithoutExplicitParametersKeepsBidirectionalNoContextTakeover`、`explicitNoContextTakeoverParametersAreEchoedOnlyWhenOffered`、`windowBitsAreNegotiatedAndEchoed`、`invalidOffersAreDeclined`、`multipleOffersFallBackToFirstAcceptableAndOtherExtensionsAreIgnored`、`compressorAndDecompressorReuseOrResetContext`、`serverMaxWindowBits8To15AreAcceptedAndEchoed`、`serverWindowBelow15EmitsOnlyStoredBlocksSoAnyWindowCanDecode`、`storedBlockPathIsHistoryIndependentForBothContextTakeoverModes`、`window15KeepsJdkLz77DeflaterWhileBelow15DegradesToStoredBlocks`。

### 9.9 程序化升级测试（2026-12-26 新增，`WebSocketUpgradeIntegrationTest` **9**）
- `servletContextExposesServerContainerAndCommittedUpgradeIsRejected`：`ServletContext` 规范属性类型/同一实例；仅配置 Servlet 应用（未 `websocket(...)`）也可取到；响应已提交后升级 → `IllegalStateException`；普通 Servlet 200。
- `programmaticUpgradeFromServletEchoesAllFrameKindsWithPathParamsAndSubprotocol`：`upgradeHttpToWebSocket` 101/Accept/子协议；`pathParameters` → `@PathParam`/`Session.getPathParameters()`；文本/二进制/分片/ping→pong/close；deflate 协商与双向压缩。
- `programmaticUpgradeReusesConfiguratorHooksAndHandshakeRequest`：`checkOrigin`（403 拒绝）/`modifyHandshake`（请求头、参数、userProperties、追加响应头、关键头不可覆盖）/`getEndpointInstance` 实例化。
- `requestUpgradeWithCustomHandlerTakesOverRawBytesAndSuppressesHttpResponse`：自定义 `HttpUpgradeHandler` 经 `WebConnection` echo 原始字节；已读缓冲剩余字节（请求头后同包字节）交给 handler；升级后正常 HTTP 响应不写入；`getHeader/getPathInfo/getParameter` 可用；`destroy()` 回调。
- `invalidHandshakeHeadersFallBackToNormalHttpErrors`：缺头 400、版本错 426 + `Sec-WebSocket-Version: 13`、坏 key 400、`Connection` 无 upgrade 400、未知路径 404；均不写 101、不创建端点；普通 HTTP 200。
- `secondUpgradeAttemptReportsClearError`：已升级请求再次 `upgradeHttpToWebSocket` / 先 `request.upgrade()` 再 `upgradeHttpToWebSocket` → 明确错误且不破坏首次升级。
- `closeFrameClosesConnectionAndContainerStopCleansUpSessions`：close 帧镜像关闭连接、会话清理、`@OnClose`；容器 `stop()` 发 1001、`openSessions` 清空。
- `programmaticUpgradeWorksOverTls`：TLS 1.2/1.3 下 wss 程序化升级（101、echo、close）。
- `servletContainerContextAttributeAppliesToExistingAndLaterContexts`：`ServletContainer.setContextAttribute` 对已存在与之后 `addContext` 的 Context 均生效/可移除。

## 10. RFC 8441 WebSocket over HTTP/2（2026-12-26 已实现）

> 用户确认本轮项：**RFC 8441 — WebSocket over HTTP/2**。新增 `WebSocketHttp2IntegrationTest` **17** 项；`Http2IntegrationTest` 12 项、`Http2IdleTimeoutConfigTest` 4 项与既有 `WebSocket*` 51 项（9+23+10+9）零回归（本轮回归 84 项全绿：17 新 + 67 既有，详见 §10.4）。

### 10.1 设计（连接器 ↔ WebSocket 模块的 SPI）

**新增连接器 SPI（`owc-connector`；连接器不依赖 owc-websocket）**

- `Http2UpgradeProtocol`：`String protocol()`（对应 `:protocol` token，如 `websocket`）+ `void upgrade(Http2UpgradeExchange exchange)`（Worker 线程握手）。连接器在 `NioEndpoint.upgradeProtocols()` 中按 `instanceof Http2UpgradeProtocol` + `protocol()`（大小写不敏感）发现实现。
- `Http2UpgradeExchange`：请求视图 `request()`（method=CONNECT、归一化 path/query、headers 含 `:authority`→`host`）、`protocol()/scheme()/authority()/secure()`；写侧 `connection()`（`UpgradeConnection`：`send`→DATA 帧、`close`→END_STREAM 仅结束本流）；`accept(responseHeaders, handler)` / `reject(status, detail[, headers])`。
- `WsUpgradeProtocol`（`owc-websocket`）同时实现 `UpgradeProtocol`（HTTP/1.1）与 `Http2UpgradeProtocol`；bootstrap 无需改动（`OwcServer` 已把 `WsServerContainer.upgradeProtocol()` 注册进连接器），HTTP/1.1 路径零改动。

**`Http2Handler`（`owc-connector`）**

- **SETTINGS**：`sendServerSettings()` 增 `SETTINGS_ENABLE_CONNECT_PROTOCOL(0x8)=1`（与 `MAX_CONCURRENT_STREAMS`、http2-stream 新增的 `MAX_HEADER_LIST_SIZE` 同帧）；`applySettingsPayload` 解析客户端 0x8：值必须 0/1，否则 `ConnError(PROTOCOL_ERROR)` → GOAWAY；先前发 1 又发 0（RFC 8441 §3 禁止）→ `PROTOCOL_ERROR`；记录 `peerEnableConnectProtocol`。
- **伪头**：`finishHeaders` 新增 `:protocol`（单值、仅 CONNECT 合法；非 CONNECT 带 `:protocol` → `RST_STREAM(PROTOCOL_ERROR)`）。
- **CONNECT 分支**：无 `:protocol` → 仍 **501**（普通 CONNECT 隧道未实现）；有 `:protocol` → `handleExtendedConnect`：
  - `:scheme` 必须与连接安全状态一致（TLS→`https`/wss；明文 h2c→`http`/ws），否则 400；
  - `:path` 必须存在且以 `/` 开头（缺失 → `RST_STREAM(PROTOCOL_ERROR)`），经 `Http11RequestParser.normalizePath` 归一化；`:authority` 必须非空（否则 400）；
  - 握手前 `END_STREAM` → 400；按 `:protocol` 找 `Http2UpgradeProtocol`（未找到/未启用 → **501**）；
  - 创建 `Stream`（`tunnel=true`）并投递 Worker 握手（`enterRequest/exitRequest` 仅覆盖握手，不覆盖长连接会话）。
- **握手结果**：`accept` → `:status 200` + 响应头（自动补 `date`/`server`；连接级头与 CRLF 值丢弃）且**不** END_STREAM，随后向 Poller 投递 attach；`reject` → 普通 HTTP 文本响应（`content-length` + body，带 `date`/`server`）+ END_STREAM，仅结束该流，连接与其它流不受影响。
- **隧道流**：`Stream` 增 `tunnel/tunnelProtocol/tunnelAccepted/tunnelReady/tunnelEndQueued/tunnelEndSent/tunnelHandler`、`tunnelInbound`（握手前缓冲）、`tunnelOutbound`（出站队列）等字段。
- **入站**：`handleData` 在归还连接/流窗口后若 `s.tunnel`：DATA 载荷直接 `deliverTunnelData`（握手完成前先缓冲，保持字节顺序；不进入请求体缓冲、不受 `maxRequestBodySize` 413 限制）；`END_STREAM` → `deliverTunnelEnd`：对端未发 close 帧 → WS 侧按异常关闭 **1006** 回调 `@OnClose`，随后回 END_STREAM 结束本端流。
- **出站**：`tunnelSend` 入队 WS 帧字节；`flushTunnelLocked` 按 `min(connSendWindow, stream.sendWindow, peerMaxFrameSize)` 切 DATA 帧；`WINDOW_UPDATE`（连接/流）触发续发（`handleWindowUpdate`/`flushAllLocked` 分派 tunnel）；`connection.close()`（`tunnelClose`/`endTunnelStream`）→ 待发字节之后带 `END_STREAM`（末块 DATA 或空 DATA），随后从 `streams` 移除；**不关闭整个 HTTP/2 连接**。
- **attachTunnel（Poller 线程）**：先 `handler.onUpgrade`（`@OnOpen`，可立即 `send`），再按序投递握手期间缓冲的 DATA；若客户端已提前 END_STREAM → 按对端关闭处理。`RST_STREAM`/连接关闭 → `safeCloseTunnelHandler` → `WsConnection.onClose`（1006）；已发送 END_STREAM 后流移除，迟到帧忽略。
- **超时**：`streams` 非空（含隧道流）时不触发 h2 连接空闲超时；隧道流跳过 h2 流级读超时（`http2.streamReadTimeoutMs`）；WS 自身 `maxIdleTimeout` 心跳（PING/PONG/1001）对隧道生效。

**`WsUpgradeProtocol.upgrade(Http2UpgradeExchange)`（`owc-websocket`）**

- 复用 HTTP/1.1 全部握手逻辑：端点匹配 `container.match(path)`（含 `/ws/{room}` 模板）/ 无匹配 → **404**；`sec-websocket-version` 必须 13（缺失/错 → **426** + `Sec-WebSocket-Version: 13`）；`Sec-WebSocket-Key` 可选（存在且非法 → 400；合法 → 回 `Sec-WebSocket-Accept`；不存在 → 不回 Accept，符合 RFC 8441 §5「不处理 Sec-WebSocket-Key/Accept」）；`checkOrigin`（false → 403；异常 → 500）；`modifyHandshake`（`WsHandshake.Request` 由 h2 headers/query/URI/pathParams 构造；可写 userProperties、追加响应头；关键头不可覆盖；异常 → 500）；`getEndpointInstance`（异常/null → 500）；子协议 `negotiate`；permessage-deflate `negotiateDetailed`。
- `Session.getRequestURI()` 为 `ws://`（TLS 下 `wss://`）+ `:authority` + path + query；其余 `WsConnection`/`WsSession`/`WsAnnotatedEndpoint`/`WsCodecs`/`WsHeartbeatScheduler` 全部原样复用（文本/二进制/分片/ping-pong/close/Encoder·Decoder/Partial/空闲心跳/`@PathParam`）。
- 端点实例化在 Worker 线程；`@OnOpen`/`@OnMessage`/`@OnClose` 与帧处理在 Poller 线程（与既有 WS 一致，不得阻塞）。

### 10.2 测试（`WebSocketHttp2IntegrationTest` **17**，h2c 明文 + TLS ALPN h2）

1. `serverSettingsAdvertiseEnableConnectProtocol`：服务端 SETTINGS 含 0x8=1（并含 0x3）。
2. `enableConnectProtocolSettingSemantics`：客户端未发 0x8 仍接受（RFC 8441 §3：服务端收到该参数无影响）；客户端 0x8=2 → GOAWAY PROTOCOL_ERROR；先 1 后 0 → GOAWAY PROTOCOL_ERROR。
3. `extendedConnectEchoesTextWithPathParamsSubprotocolAndSessionInfo`：扩展 CONNECT → 200 + 正确 `Sec-WebSocket-Accept` + 子协议 `chat`（`chat, superchat`）+ 无 `content-length`/`upgrade`/`connection`；`@OnOpen` 主动 greeting → 文本 echo（`text:roomA:hello`）；路径参数/query/URI/`Session.getRequestParameterMap()`；close 帧 + END_STREAM、`@OnClose`、`openSessions` 清理。
4. `extendedConnectWithoutKeySucceedsAsRfc8441Client`：不带 key → 200 且无 `Sec-WebSocket-Accept`；echo/close 正常。
5. `clientFrameSentRightAfterHeadersIsBufferedUntilHandshakeCompletes`：HEADERS 后立刻发首枚 WS 帧（不等 200）→ 200 → greeting → 按序 echo（验证握手前 DATA 缓冲）。
6. `binaryFragmentationPingPongOverH2Stream`：二进制 echo（byte[]）、分片文本（TEXT + 两个 CONTINUATION）、ping→pong、客户端 pong→`@OnMessage PongMessage`。
7. `permessageDeflateNegotiatedAndAppliedOverH2`：`Sec-WebSocket-Extensions` 协商；RSV1 压缩 greeting/echo；双向压缩；close 帧不压缩（RSV1=0）。
8. `programmaticEndpointConfigAndConfiguratorHooksOverH2`：程序化 `ServerEndpointConfig`（`/h2prog/{room}`、subprotocols、configurator）注册；三钩子（`checkOrigin` 拒绝 → 403 且不创建实例；`modifyHandshake` 读请求头/URI/参数、写 userProperties、追加响应头、关键头不可覆盖；`getEndpointInstance`）；`@OnMessage` 返回值。
9. `rejectsPlainConnectUnknownProtocolAndInvalidHandshakeHeaders`：普通 CONNECT → 501；未知 `:protocol` → 501；无端点 → 404；缺 `sec-websocket-version` → 426 + `Sec-WebSocket-Version: 13`；非法 key → 400；均不创建会话/实例，连接仍可普通 GET 与后续 WS。
10. `rejectsMalformedExtendedConnectPseudoHeaders`：缺 `:path`/`:scheme`、非 CONNECT 带 `:protocol`、带 `upgrade` 头 → `RST_STREAM(PROTOCOL_ERROR)`；`:scheme=https` 于明文 h2c → 400；缺 `:authority` → 400；握手前 END_STREAM → 400；连接仍可用。
11. `resetStreamCleansUpSessionAndConnectionRemainsUsable`：客户端 `RST_STREAM(CANCEL)` → `@OnClose` 1006、会话清理、同连接 GET/新 WS 正常。
12. `endStreamWithoutCloseFrameReportsAbnormalClose`：客户端直接 END_STREAM（无 close 帧）→ 1006、服务端回 END_STREAM、会话清理。
13. `sessionCloseFromEndpointSendsCloseFrameThenEndStream`：端点 `session.close(1000,"server-by")` → close 帧 + END_STREAM、`@OnClose`、会话清理。
14. `largeEchoIsSplitAcrossDataFramesAndResumesOnWindowUpdate`：100KB 文本 echo；DATA 帧 ≤ peer MAX_FRAME_SIZE(16384)、多帧（≥7）；客户端 WINDOW_UPDATE 归还窗口后续发完整。
15. `multiplexesWebSocketTunnelsWithRegularH2Requests`：同一 h2 连接两条 WS 隧道 + 普通 GET 交错；独立关闭互不影响。
16. `extendedConnectWorksOverTlsAlpnH2WithHttpsScheme`：TLS ALPN "h2" + `:scheme=https` → 200 / echo / close；`Session.getRequestURI()` 为 `wss://`。
17. `extendedConnectWithoutRegisteredUpgradeProtocolGets501`：未配置 `websocket(...)` 且无 Servlet 容器（连接器未注册 `Http2UpgradeProtocol`，WebSocket 未启用）→ 扩展 CONNECT 明确 **501**（`unsupported :protocol websocket`），不会挂起或误当普通请求。

> 回归：`Http2IntegrationTest` **12**、`Http2IdleTimeoutConfigTest` **4**、`WebSocketUpgradeIntegrationTest` **9**、`WebSocketEnhancementIntegrationTest` **23**、`WebSocketFollowupIntegrationTest` **10**、`WebSocketIntegrationTest` **9** 全绿（本轮 84 项 = 17 新 + 67 既有）。

### 10.3 边界 / 未做

- **没有实现普通 CONNECT 隧道**（无 `:protocol` 的 CONNECT 仍 501）。
- **RFC 8441 §3 的「未启用」边界**：服务端始终在 SETTINGS 宣告 0x8=1；客户端发来的 0x8 按规范仅校验并记录，**服务端收到该参数无影响** → 客户端未发 0x8 时仍接受扩展 CONNECT（与 RFC 8441 §3 一致，测试 2 验证）。「服务端未启用/不支持」情形表现为：`:protocol` 不受支持或连接器未注册 `Http2UpgradeProtocol`（如无 owc-websocket，测试 17）→ **501**；非法设置值 → 连接错误 `PROTOCOL_ERROR`（GOAWAY）；普通 CONNECT → 501。**没有**「客户端未发 0x8 即拒绝」的严格 client-opt-in 模式（那会违反 RFC 8441 §3）。
- **Sec-WebSocket-Key/Accept**：RFC 8441 规定不处理；为兼容仍发 key 的客户端，key 存在时校验并回 Accept，不存在不回 Accept（不强制 key）。
- `:scheme` 必须与连接安全状态一致（TLS→https / 明文 h2c→http）；不支持 h2c 明文下声明 https 或 TLS 下声明 http。
- **流控 / 背压**：出站按连接窗口 + 流窗口 + peer MAX_FRAME_SIZE 分帧，窗口耗尽后入队等待 WINDOW_UPDATE；`UpgradeConnection.send` 不阻塞、无每会话发送队列上限（与既有 `WsConnection` 相同）；入站 DATA 立即归还连接/流窗口（不按接收窗口反压客户端）；无阻塞写背压语义。
- **关闭**：WS close 帧 + END_STREAM 映射；对端 END_STREAM 无 close 帧 → 1006；`RST_STREAM` → 1006 并清理；服务端 `close()` 仅 END_STREAM 本流、不关闭 h2 连接；不支持半关闭后继续发送（WS close 握手由 `WsConnection` 处理）。
- **心跳/超时**：`maxIdleTimeout` 复用 `WsHeartbeatScheduler`（PING/PONG/1001）；h2 连接空闲超时在存在活动隧道流时不触发；隧道流不适用 h2 流级读超时。
- `permessage-deflate` 复用既有协商/压缩（含 context takeover / 窗口位边界，见 §9.2）；`Sec-WebSocket-Extensions` 在 200 响应中返回。
- **未实现**：扩展 CONNECT 到非 websocket 自定义协议（SPI `Http2UpgradeProtocol` 已预留，仅 websocket 注册）；RFC 8441 的代理/中间人语义；客户端 API；HTTP/2 服务端推送的 WebSocket（无关）。
- **指标**：握手 200/拒绝计入 `HTTP_REQUESTS`/`HTTP_ERRORS`/`HTTP_BYTES_SENT`；隧道期间 WS 帧字节不计入 `HTTP_BYTES_SENT`。
- TLS 已测 ALPN "h2" 的 wss（自签证书）；明文 h2c 为主路径。

### 10.4 本轮验证命令

```bash
# 1) 安装连接器/websocket（含本轮改动）到本地仓库（跳过测试编译，避免并行编辑中的其它模块影响）
mvn -o -pl owc-connector,owc-websocket -am -Dmaven.test.skip=true install
# 2) 新增测试
mvn -o -pl owc-tests -Dtest='WebSocketHttp2IntegrationTest' -Dsurefire.failIfNoSpecifiedTests=false test
# 3) 回归（h2 + 全部 WebSocket 集成测试）
mvn -o -pl owc-tests -Dtest='WebSocketHttp2IntegrationTest,Http2IntegrationTest,Http2IdleTimeoutConfigTest,WebSocketUpgradeIntegrationTest,WebSocketEnhancementIntegrationTest,WebSocketFollowupIntegrationTest,WebSocketIntegrationTest' -Dsurefire.failIfNoSpecifiedTests=false test
```

> 结果：新增 **17/17**；回归合计 **84/84** 全绿（17 新 + 67 既有）。说明：本轮 `-pl owc-tests -am` 全量构建受其它并行子代理正在编辑的模块（owc-waf/owc-cli/owc-jsp 等）编译失败影响，故采用「先 install 依赖模块、再单跑 owc-tests」的等价验证方式；连接器/websocket 主代码与测试均为当前源码编译（非旧 jar）。
