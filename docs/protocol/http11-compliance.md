# HTTP/1.1 协议实现与合规边界

> **作者 / 维护者**：OpenWeb Container Project

> 文档编号：OWC-PROTO-001　| 所属阶段：Phase 1　| 状态：已评审基线
> 实现位置：owc-http（编解码）与 owc-connector（连接语义），Phase 3 交付

## 1. 规范依据

RFC 9110（语义）、RFC 9112（HTTP/1.1 消息语法与路由）、RFC 6265（Cookie）、RFC 7230/7231 的历史语义兼容。OWC 只实现 **HTTP/1.1**；HTTP/0.9 请求一律 400；HTTP/2 不在 0.x 范围。

## 2. 实现范围

| 能力 | 说明 |
|---|---|
| 请求解析 | 请求行（method SP target SP version CRLF）、头部、请求体（Content-Length 定长 / Transfer-Encoding: chunked / 无体；Phase 3 有界整体缓冲 ≤ maxRequestBodySize，流式读取 Phase 4 引入） |
| 响应构建 | 状态行、头部、定长/chunked 体、HEAD 无体语义、204/304 无体语义 |
| 连接复用 | keep-alive 判定：HTTP/1.1 默认保持（除非 `Connection: close` 或错误）；HTTP/1.0 需显式 `Connection: keep-alive` |
| 100-continue | 支持 `Expect: 100-continue`：请求体到达前不派发业务，超时（默认 10s）后直接派发 |
| 方法集 | GET/POST/PUT/DELETE/HEAD/OPTIONS/PATCH；TRACE/CONNECT 默认拒绝（405，可配置禁用）；未知方法 → 501 |
| 传输编码 | 响应侧支持 chunked（流式输出）；请求侧支持 chunked 解码；gzip/deflate 压缩 Phase 6 |

## 3. 严格解析规则（防走私/分裂，全部强制）

1. 行结束**仅接受 CRLF**：裸 CR、裸 LF、CRCRLF 一律 400 并断连；
2. **TE 与 CL 并存 → 400 并断连**（RFC 9112 §6.3 拒绝策略）；重复 CL 值不一致 → 400；
3. Transfer-Encoding 仅接受**单值 `chunked`**；其他编码（如 gzip）→ 501 Not Implemented；多值/逗号列表 → 400；
4. 头部名：仅 token 字符（拒绝空格/冒号/控制字符）；头部值：拒绝 CR/LF/CTL（HTAB 允许）；obs-fold（行首空白续行）拒绝；
5. Host 头：HTTP/1.1 必需、单值、**按 RFC 3986/9110 结构校验**（`host[:port]`：reg-name 允许 unreserved/sub-delims/pct；IP-literal `[IPv6]`/`[IPvFuture]` 或 IPv4；端口 0–65535）；缺失/多值/结构非法（`a:b`、`:80`、`[::1]junk`、空、`example.com:abc`、`:65536`、`[::1`、`::1`、`[gggg::1]`、`[]`、`a b`、`user@host`、`a:1:2`、`example.com/path`、`a\b`）→ 400；**absolute-form 时 authority 必须与 Host 一致**（主机名大小写不敏感；缺省端口 http=80；显式端口需一致；`[IPv6]:port` 支持；不一致 → 400 `Host header does not match request target authority`；Tomcat 10.1 默认 `allowHostHeaderMismatch=false`；2026-12-25）；**R9-HTTP-03 已修（0.8.6）**：空端口（`example.com:`/`[::1]:`）与任意前导零端口（`example.com:000080`）按 RFC 3986 `port=*DIGIT` 接受（`a:b`/`:80`/`[::1]junk`/`a:1:2` 等结构非法仍 400）；
6. 请求目标：绝对 URI 与 origin-form 均支持（absolute-form 的 authority 必须为合法 `host[:port]`：拒绝空 authority、userinfo、非数字端口 → 400）；路径拒绝反斜杠、空字节、非法 % 编码；`%2e%2e%2f` 类编码在解码后归一化再拒绝穿越（[threat-model.md](../security/threat-model.md)）；
7. chunk-size / chunk-ext 严格按 RFC 9112 §7.1 ABNF 解析：`chunk-size = 1*HEXDIG`（仅 ASCII hex，16 位上限；非法字符/负值/溢出 → 400）；`chunk-ext = *( BWS ";" BWS chunk-ext-name [ BWS "=" BWS chunk-ext-val ] )`，name 为 token、val 为 token 或 quoted-string（qdtext 允许 HTAB/SP/VCHAR/obs-text，quoted-pair 允许 `\` + HTAB/SP/VCHAR/obs-text）；**`5 ;foo=bar`、`5\t;foo=bar`、`5;x="aé b"` 等合法 BWS/obs-text 接受**，`5;foo bar`/未闭合引号/CTL/DEL/裸引号/缺 name 或 value → 400；**`5 `、`5\t` 等 chunk-size 后无 `;` 的尾随 BWS，以及 `5;foo=bar `（token 后尾随 BWS 且无后续 `;`）→ 400**（严格 ABNF；0.8.2 曾宽松接受）；请求解析器与 `ChunkedStreamDecoder` 共用同一 `parseChunkSizeLine`（行为一致）；单块或累计超过 maxRequestBodySize → 413；
8. 头部数量/大小/行大小超限：400/431/414（见第 5 节表）；
9. 解析错误响应发出后**强制关闭连接**（不尝试复用，杜绝歧义状态恢复）；
10. 请求体读取期间应用 readTimeout（默认 20s），慢速请求连接被清扫线程关闭（408 可选发送，默认静默关闭）。

## 4. 错误响应映射

| 状态 | 触发条件 |
|---|---|
| 400 Bad Request | 语法错误、非法字符、TE/CL 冲突、坏 chunk、缺 Host、非法编码 |
| 405 Method Not Allowed | 已识别但被禁用/不支持的方法（TRACE/CONNECT） |
| 408 Request Timeout | 头或体读取超时（默认静默关闭，`sendTimeoutResponse=true` 时发送） |
| 411 Length Required | 需要长度但既无 CL 也无 TE（如 POST 无体界） |
| 413 Payload Too Large | Content-Length 或实际体量超过 maxRequestBodySize |
| 414 URI Too Long | 请求行超过 maxRequestLineSize |
| 417 Expectation Failed | Expect 头含 100-continue 之外的值 |
| 431 Request Header Fields Too Large | 头总大小超 maxHeaderSize 或数量超 maxHeaderCount |
| 500 Internal Server Error | 容器内部异常（响应体脱敏，不泄露堆栈） |
| 501 Not Implemented | 未知方法 / 不支持的传输编码 |
| 505 HTTP Version Not Supported | 版本非 HTTP/1.0 或 HTTP/1.1 |

所有 4xx 响应由 owc-http 生成**最小化**错误体（text/plain 一行说明），不带任何内部信息；5xx 由容器错误页机制处理。

## 5. 连接器限制参数（默认值 = 安全默认）

| 参数 | 默认 | 说明 |
|---|---|---|
| maxConnections | 8192 | accept 层连接总数限制 |
| acceptCount | 100 | backlog 等待队列 |
| maxThreads | 128 | Worker 池上限/最大并行处理数（满载拒绝 → 503；2026-12-26 Tier 3 起，旧 200） |
| maxQueueSize | 200 | Worker 有界队列（与 maxThreads 合计 328 在途；2026-12-26 Tier 3 起，旧 100） |
| connectionTimeout | 60s | 首次请求到达时限 |
| keepAliveTimeout | 30s | keep-alive 空闲等待 |
| maxKeepAliveRequests | 100 | 单连接最大请求数 |
| maxRequestLineSize | 8192 B | 请求行（414） |
| maxHeaderSize | 16384 B | 头部总大小（431） |
| maxHeaderCount | 100 | 头部数量（431） |
| maxRequestBodySize | 10 MB | 请求体上限（413），可按 Context 覆盖；**`0` = 禁止任何正请求体**（h1 `CL>0` 或正 chunk、h2 正 `DATA` → 413；`CL=0`/零块 chunked/零体 POST/GET → 200）；负值在 `NioConnection` 构造（`HttpParserConfig`）被拒绝（非「不限」）；默认 10MiB 不变（2026-12-26 C2） |
| maxParameterCount | 10000 | 请求参数总数上限（query + urlencoded 表单体 + multipart 表单字段/文件 part；**超限参数忽略**、不抛异常；<0 不限）。Context 级配置：`owc.maxParameterCount` context-param / ServletContext 属性 `com.openweb.owc.servlet.maxParameterCount` / `StandardContext.setMaxParameterCount`（默认 10,000 = Tomcat 10.1 默认；2026-12-25） |
| headerTimeout / readTimeout | 20s | 头/体读取超时 |
| writeTimeout | 60s | 响应写出超时 |

参数命名与默认值为 OWC 独立定义（概念参照通用实践，非照搬 Tomcat）。

## 6. 协议层测试要求（Phase 3 验收）

1. 增量解析单元测试（任意字节边界切分输入，结果一致）；
2. 第 3 节 10 条规则的逐条否定用例 + 已知走私向量语料；
3. 第 4 节映射表逐状态用例（含错误后连接必须关闭的断言）；
4. keep-alive 复用/超时/超次数/错误断连状态机测试；
5. chunked 边界（空块、超大块、缺失终止块、trailer 头）测试；
6. 差分测试：同一畸形输入对 OWC 与 Tomcat 10.1 的响应类别一致或更严格。


## 7. Tomcat 10.1 对齐加固（2026-12-25 追加，当前版本：Jakarta EE 10 / Servlet 6.0 基线）

> 不涉 Servlet 6.1 / EE 11 API；仅补齐 Tomcat 10.1 默认行为的两项解析/参数加固。完整背景见 tomcat-11-removals.md §4。

- **absolute-form Host 一致性**（Tomcat 10.1 默认 `allowHostHeaderMismatch=false`）：请求目标为 absolute-form（`http://authority/path`）时，authority 必须与 `Host` 头指向同一主机/端口（主机名大小写不敏感；缺省端口按 scheme 默认 http=80；显式端口需一致；`[IPv6]:port` 支持）→ 不一致 **400** `Host header does not match request target authority`；authority 非法（空 / userinfo / 非数字端口）→ 400。HTTP/1.0 无 Host 不检查；origin-form 不受影响；解析器状态跨请求复位。实现：`Http11RequestParser`（`parseHostPort` / `hostMatchesAuthority`）。
- **`maxParameterCount`**（Tomcat 10.1 默认 10,000，Servlet 6.0 / Tomcat 10.1 语义）：统计 query 串 + `application/x-www-form-urlencoded` 表单体 + multipart 表单字段与文件 part 的参数值/part 总数；**超过上限的参数忽略（不抛异常）**；`<0` 表示不限。配置（**Context 级**，不改 `server.json` 92 字段 schema）：web.xml `<context-param>owc.maxParameterCount` → ServletContext 属性 `com.openweb.owc.servlet.maxParameterCount` → 程序化 `StandardContext.setMaxParameterCount(int)` / `ApplicationContextImpl.setMaxParameterCount(int)` → 默认 10,000。实现：`ApplicationContextImpl.getMaxParameterCount()`；`RequestImpl` 的 `mergeQuery` / `mergeMultipartFields` / `addQueryParameters` 计数与截断（forward 合并 query 同受剩余预算约束）。
- **验证**：`Http11RequestParserTest` **45 → 49**（+4：匹配与端口/大小写/IPv6/HTTP1.0；不匹配 400；非法 authority；跨请求状态复位）；新增 `Tomcat101AlignmentIntegrationTest` **4**（raw socket：authority≠Host 400、一致 200、端口不一致 400、origin-form 不受影响、HTTP/1.0 absolute-form 无 Host；默认 10,000：POST 10,005 参数 → 保留前 10,000；`owc.maxParameterCount=3` 重复值按值计数、`-1` 不限；ServletContext 属性 + 程序化 override）；`SecurityAttackTest` 更新（absolute-form 不一致现 400）；`mvn clean verify` → **558 项全绿**（550 → 558，+8）。
- **边界**：① 配置为 Context 级（Tomcat 为 Connector 属性；OWC 不新增 `server.json` 键）；② `maxParameterCount` 的 **1,000 默认 + 解析失败/超限抛运行时异常** 属 Tomcat 11 / Servlet 6.1 → 归下一大版本；③ multipart 文件 part 计数但不进入 `getParameterMap`；multipart 字段超限忽略未单独测试（与 query/body 共用计数路径）；④ `https://` absolute-form 仍不支持（→ 400 解析，现状不变）；⑤ Host 末尾点不归一（`example.com.` ≠ `example.com`）。

## 8. 响应写回校验加固（2026-12-26，N7 严格化）

> 背景：Tier 1 审查记录 N7（既有校验缺口：`value==null` 提前 return 跳过 name 校验、空 name 被接受、reason/Server 未校验 CR/LF）。`Http11ResponseWriter` 在序列化响应前校验以下内容，非法即抛 `IllegalArgumentException`（响应字节在内存构造，不会写出注入内容；由连接器按既有失败路径处理）：

- **header value**：不得含 CR/LF/NUL（`Illegal character in response header [name]`）；**2026-12-26 第二轮 N7 残留面**：其它控制字符 `0x00–0x08` / `0x0B–0x1F` / `0x7F` 亦拒绝（RFC 9110 field-value 允许 HTAB 0x09、SP 0x20、VCHAR 0x21–0x7E、obs-text 0x80–0xFF）；合法值（含 HTAB / Latin-1）与旧实现逐字节一致。
- **header name（0.8.5 起 RFC 9110 token，R6-HTTP-20）**：非空且每字符为 token（`!#$%&'*+-.^_`|~` + ALPHA/DIGIT，与 h2 同一集合 `isTokenChar`）；空格、`(`、`)`、`,`、`/`、`;`、`=`、`@`、`[`、`\`、`]`、`{`、`}`、`:`、引号等非 token 字符 → `IllegalArgumentException`（`Illegal response header name [name]`；端到端 500 + `Connection: close`，不写出非法头）。旧口径「每字符 `> 0x20`、`< 0x7F` 且非 `:`」已废止（0.8.4 接受 `(` 等）。**`value == null` 时也校验 name**（修复旧实现 `value==null` 提前 return 的绕过）；空 name → 同样拒绝（`Illegal response header name []`）。
- **reason-phrase**：不得含 CR/LF/NUL 或其它控制字符（同上；HTAB/SP/VCHAR/obs-text 允许）→ `Illegal character in response reason phrase`（`ResponseImpl.reasonPhrase(String)` 可达；`sendError(int, msg)` 的 msg 只进响应体，不进 reason）。
- **Server 头**（连接器配置 `serverHeader`）：不得含 CR/LF/NUL 或其它控制字符 → `Illegal character in Server header`；空串/未配置不输出 Server 行（既有行为）。
- **校验顺序**：同一值的检查仍为先 value 后 name（异常消息同旧）；旧语义「`value==null` 时跳过 name 校验」已废弃。对「非法 name + `[null, 非法 value]`」组合：旧实现先报 value 异常，新实现先校验首值（null）的 name → 报 name 异常——两者均拒绝，仅异常消息不同（`PerfEquivalenceTest` 记录旧 oracle 行为并断言新严格行为）。
- **验证**：`PerfEquivalenceTest`（`nullValueHeaderValidationIsStrictForNewWriterAndLegacyBehaviorRecorded`、`rejectsEmptyHeaderNameAndInjectedReasonOrServer`、`rejectsOtherControlCharactersInHeaderValueReasonAndServer`）；全量 `mvn clean verify` 最终见 CHANGELOG；`Http11ResponseWriterTest` 原有合法路径不变。
- **HTTP/2 路径**：`Http2Handler.appendResponseHeaders` 的 name/value/Server 校验见 `http2-design.md`（2026-12-26 第二轮对齐）。


## 9. HTTP/1.1 chunked trailers（2026-12-26 第四轮）

- **请求**：`Transfer-Encoding: chunked` 的 trailer 段逐行解析（`Http11RequestParser` 缓冲路径 + `ChunkedStreamDecoder` 流式路径）：字段名小写、OWS 修剪、同名合并 `", "`；`HttpTrailers.validateField` 拒绝连接级头（connection / keep-alive / proxy-connection / transfer-encoding / upgrade / http2-settings）、`content-length` / `host` / `expect` / `te`、伪头与非法 name/value → **400**（`HttpProtocolException`）。结果经 `ConnectorRequest.trailerFields()/areTrailerFieldsReady()` 暴露为 Servlet 4.0 `getTrailerFields()`。
- **响应**：`HttpServletResponse.setTrailerFields(...)` 声明非空 → `Http11ResponseWriter` 以 `Transfer-Encoding: chunked` 发送响应体 + 尾部字段（`0\r\n` 后每字段一行 `name: value\r\n`，最后空行）；空体同样 chunked 尾发（`0\r\n` + trailers + `\r\n`）；无 trailers 保持原 Content-Length 字节不变；HTTP/1.0 / HEAD / 1xx·204·304 不求值/不发送 trailers。supplier 抛运行时异常 → WARN 且视为无 trailers（保持原路径）；非法 trailer 字段 → 不发出非法响应（与响应头校验同路径）。
- **流式**：chunked 流式 multipart 请求在终止 chunk + trailers 解析后置 `areTrailerFieldsReady()=true`；`ChunkedStreamDecoder.trailerFields()` 捕获并随 `NioConnection` 发布（先发布 map 再置 done）。
- **测试**：`Http11RequestParserTest`（捕获/合并/禁字段/流式 decoder）、`Http11ResponseWriterTest`（chunked+trailers / 空体 / 非法 name）、`Http11TrailersIntegrationTest` 3 项（raw socket 请求+响应、空体、无 trailers 对照）、`MultipartChunkedStreamingIntegrationTest` 流式 trailers 1 项；h2 trailers 回归通过。


## 10. 0.8.5 C2 协议收紧（HEAD / Host / 响应头 token / `maxRequestBodySize=0`）

> R8 复验 C2（R6-HTTP-11/12/20）；R9 复验 **R9-HTTP-02** 指出本节原先未入档，0.8.5 文档回填。实现：`Http11RequestParser`、`Http11ResponseWriter`、`Http2Handler`。

- **Host 结构校验（R6-HTTP-20）**：见 §3 第 5 条与 §8；`parseHostPort` / `isValidHost` 统一用于 `Host` 头与 absolute-form authority（`hostMatchesAuthority`）。**R9-HTTP-03 已修（0.8.6）**：空端口/任意前导零端口按 RFC 3986 接受（结构非法仍 400）。
- **响应头 name 必须是 RFC 9110 token（R6-HTTP-20）**：见 §8（`Http11ResponseWriter.validateHeaderValue` 用 `isTokenChar`，与 h2 同集合）。
- **HEAD 错误响应无消息体（R6-HTTP-11）**：h2 全部错误路径（400/431/417/413 等，`respondSimple(..., head=true)`）仅发 `HEADERS(END_STREAM)`、不发 `DATA`；h1 头部阶段错误（坏头/坏 Host/坏 CL → 400、431、413）`sendErrorAndClose` 以 `headRequest=true` 序列化 → 跳过 body、保留 `content-length`；GET 同错仍有体；正常 HEAD 200 无体不变。**R9-HTTP-01 已修（0.8.6）**：h1 请求行阶段错误（非法 target、版本、请求行额外 token，方法尚未解析）的 HEAD 响应同样无 body 并保留 `content-length`（普通 GET 同错仍有体；正常 HEAD 200 无体不变）。
- **`maxRequestBodySize=0` = 禁止任何正请求体（R6-HTTP-12）**：见 §5；h1/h2 统一（h2 全量缓冲与流式请求体同一 `limit >= 0` 判定；零体 DATA/END_STREAM 不误杀）；负值拒绝。
- **h2c `HTTP2-Settings` 101 前校验（R6-HTTP-13）**：重复/非法 base64url/长度 %6≠0/`INITIAL_WINDOW_SIZE` 溢出/`MAX_FRAME_SIZE` 越界 → `HTTP/1.1 400 Bad Request`（不发 101、不切协议、`Connection: close`）；缺失 → 按普通 HTTP/1.1（200）；合法 → 101 并应用；详见 `http2-design.md` §3。
