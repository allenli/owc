# 安全威胁模型

> **作者 / 维护者**：OpenWeb Container Project

> 文档编号：OWC-SEC-001　| 所属阶段：Phase 1　| 状态：已评审基线
> 配套：[security-checklist.md](security-checklist.md)（配置检查工具依据）、[sensitive-data-handling.md](sensitive-data-handling.md)（脱敏规则）

## 1. 资产与信任边界

| 资产 | 位置 | 保护目标 |
|---|---|---|
| 应用数据（业务数据、会话） | 应用/会话存储 | 机密性、完整性 |
| 管理面（部署/配置/关闭能力） | 127.0.0.1:9080（默认） | 机密性、可用性、可审计 |
| 配置与密钥（server.json、密钥库、mgmt 口令） | 文件系统 conf/ | 机密性（权限 600，属主运行用户） |
| 运行时资源（线程、连接、内存、CPU） | 进程 | 可用性 |
| 日志（访问/运行/审计） | logs/ | 完整性、脱敏 |

信任边界：`外部网络 ↔ OWC 进程`（最大攻击面：业务连接器）、`管理网络 ↔ 管理连接器`、`OS 用户 ↔ 文件系统`、`Web 应用 ↔ 容器与宿主 JVM`（应用被视为半可信：容器提供隔离，不承诺恶意代码防护）。

## 2. STRIDE 威胁总表

| 类别 | 典型威胁 | 主要防御 |
|---|---|---|
| Spoofing | 管理面身份伪造、请求来源伪造 | token/mTLS 认证、连接来源审计 |
| Tampering | 配置篡改、日志篡改 | 文件权限、配置变更审计、写审计日志 |
| Repudiation | 管理操作抵赖 | 强制审计（操作者/时间/参数/结果） |
| Information Disclosure | 错误页泄露堆栈、目录列表、版本探测 | 脱敏错误页、目录列表默认关、Server 头最小化 |
| DoS | 慢速请求、连接耗尽、超大报文、线程池耗尽 | 超时/限额默认开启、有界线程池、503 拒绝策略 |
| Elevation | 应用越权访问管理面、路径穿越、请求走私 | 端口隔离、路径规范化、严格解析 |

## 3. 用户要求威胁清单 → 防御措施 → 测试方法

| 威胁 | 防御措施（实现点） | 测试方法（Phase 7） |
|---|---|---|
| HTTP Request Smuggling | 见 [http11-compliance.md](../protocol/http11-compliance.md) 第 3 节 10 条强制规则 | 公开走私向量语料 + 差分测试 |
| HTTP Request Splitting | 拒绝头值 CR/LF；响应头值过滤 | 注入用例（\r\n 注入头名/值） |
| 路径穿越 | `PathSanitizer`：解码后归一化、拒 `..` 逃逸、拒反斜杠与空字节（Windows 同规则）；**WEB-INF/META-INF 访问保护在大小写不敏感文件系统（Windows/macOS 默认）上必须大小写不敏感匹配** | 穿越矩阵（编码变体、UNC、symlink、大小写变体） |
| 非法 URL 编码 | 严格 % 解码（非法序列 → 400）；双重编码防绕过 | 编码变体矩阵 |
| 恶意请求头 | 头数量/大小/字符集白名单 | 超限与畸形头用例 |
| 超大请求体 | maxRequestBodySize + 流式读取（不缓冲） | 413 断言 + 内存水位监控 |
| 慢速请求 | 头/体读取超时、连接清扫、最小读速率（Phase 7 增强） | slowloris 模拟器 |
| 资源耗尽 | maxConnections/acceptCount/有界线程池/会话上限/WS 队列上限 | 连接洪泛与线程池满载测试 |
| Session 固定 | 登录成功轮换 ID；ID 生成 SecureRandom；ID 解析校验 | 登录前后 ID 断言、伪造 ID 测试 |
| Session 劫持 | Cookie HttpOnly/SameSite=Lax 默认；Secure 随 TLS 自动；超时清理 | Cookie 属性断言、跨站用例 |
| TLS 配置错误 | 仅 TLS1.2/1.3；密码套件白名单；`owc check` 校验弱配置 | 配置矩阵 + openssl 探测 |
| 管理接口越权 | 独立端口默认本机、RBAC、限流、强制认证 | 未认证/越权/审计完整性测试 |
| 应用间资源泄漏 | WebappClassLoader 隔离 + 卸载清理 + 泄漏检测 | 重复部署泄漏测试 |
| ClassLoader 泄漏 | LeakDetector + 会话/线程清理纪律 | WeakReference 回收断言 |
| 敏感信息入日志 | SensitiveDataMasker 全链路（访问/运行/审计日志 + 管理 API 输出） | 日志脱敏断言 |

## 4. 管理面安全设计（强制）

> **2026-12-25 修订（方案 A）**：补齐 **admin-console（管理台）** 安全边界 —— 管理台默认**仅 loopback 可访问**（非回环 HTTP → 403），不再依赖部署者自觉；写配置需 admin token；配置导出脱敏；CSRF 防护；`management.allowRemote` 运行时强制。

1. **网络隔离**：管理连接器默认绑定 127.0.0.1；非回环 bind 必须显式 `management.allowRemote=true` 且配置 `management.tls`（keyStore），否则**启动拒绝**（运行时强制，2026-12-25）。**管理台（admin-console）**：默认**仅回环可访问**（非 loopback 的 HTTP 请求 → 403 `admin_console_local_only`）；远程访问只允许 `request.isSecure()`（HTTPS 连接器）**且**携带有效管理面 token；不信任 `X-Forwarded-For`。业务连接器是否对 LAN 开放不再顺带暴露管理台（业务口 0.0.0.0 仍可服务门户/演示）。
2. **认证**：Bearer token（PBKDF2WithHmacSHA256 哈希存储于 conf/mgmt-users，权限 600）；连续失败锁定（5 次/15 分钟）；**admin-console 写操作（保存配置）必须携带 admin 角色 token**（经 `GET /api/v1/status` 的 `roles` 校验；缺 token → 401、viewer/operator → 403）；远程 admin-console 的读也需有效 token。**mTLS（2026-12-25 实现）**：`management.tls.trustStore` + `clientAuth=want|need` 校验客户端证书（`need` 强制握手证书）；证书 subject **CN → `conf/mgmt-users` 用户名**（角色沿用该用户）；**Bearer token 优先**，无有效 token 时回退证书映射；CN 未映射/无证书 → 401；`want|need` 缺 `trustStore` 启动拒绝。边界：仅管理连接器身份映射；业务连接器无 CLIENT-CERT 登录 / 无 `X509Certificate` 请求属性；证书吊销（CRL/OCSP）未接。
3. **授权**：RBAC 三角色——`viewer`（只读）、`operator`（应用与运行操作）、`admin`（全部含配置与关闭）；admin-console 写配置要求 admin 角色。
4. **审计**：全部管理请求记录 JSON 行审计日志（时间/来源/主体/操作/参数摘要/结果），写保护，仅 admin 可读；admin-console 写配置以管理面 token 校验（`GET /api/v1/status`）不写管理面审计，写盘自身留 `server.json.bak`。
5. **限流**：每来源 10 req/s（默认），超限 429（管理面 REST）。
6. **数据**：管理 API 响应不得包含密钥库口令、token 明文、会话 ID；**配置导出自动脱敏**（`/api/v1/config` 与 admin-console `/api/config` 的 `raw`/字段值：key 含 `password`/`secret`/`token`/`credential` → `***`；2026-12-25）。**例外（2026-12-25）**：admin-console `GET /api/config/raw` 返回**未脱敏**原文供编辑 → 必须 admin token（loopback 也要）、`Cache-Control: no-store`、非回环仅 HTTPS、只存在页面内存；`GET/POST /api/config/tls` 的口令始终 `***`/不回显；回滚 `from` 仅白名单文件名（不接受路径）。
7. **CSRF**：admin-console 的 `POST` 仅接受 `Content-Type: application/json`（否则 415）；写操作需自定义头 `X-OWC-Token`（简单跨站请求无法携带）；`GET` 不做跨域读取（同源）。
8. **2026-12-25 管理面/管理台增强端点**：管理面 `GET /api/v1/applications/{ctx}`（viewer）、`POST /api/v1/applications/{ctx}/start|stop` 与 `POST /api/v1/applications` multipart 上传（operator；filename 纯 `<name>.war`、≤64 MiB、部署失败清理）、`GET /api/v1/logs?tail=&name=`（operator；固定 4 日志白名单防穿越；逐行脱敏 Bearer/token/password 等）。admin-console 新写接口（`POST /api/config/raw`、`/api/config/rollback`、`/api/config/tls`、`/api/waf/exclusions`）沿用 `guard(true,true)`（admin token + JSON 415 + 非回环 HTTP 403）；`GET /api/config/raw` 额外强制 admin token；TLS 校验镜像 `TlsContextFactory`（弱协议/套件/默认口令拒绝）；exclusions 整文件校验（正则/IP/CIDR）+ `exclusions.json.bak` + 自动 reload。**WAF block 误拦**：CRS 对管理台写请求 JSON 正文可能误报 → 建议 exclusions allow `^/admin-console/api/`（管理台已 loopback+token，WAF 非其访问控制）或先切 detect。

## 5. 业务面安全默认

- 响应头默认：`X-Content-Type-Options: nosniff`、`X-Frame-Options: SAMEORIGIN`、`Referrer-Policy: strict-origin-when-cross-origin`；HSTS 经配置启用（HTTPS 场景建议开启）；
- `Server` 头默认 `OWC`（不含版本；`showServerInfo` 显式开启才含版本）；
- 错误页默认脱敏；堆栈仅入运行日志（脱敏后）；
- 目录列表默认关闭；TRACE/CONNECT 默认拒绝；静态资源 Range Phase 6 评估；
- 会话 Cookie：`HttpOnly` + `SameSite=Lax` 默认，`Secure` 在 TLS 连接自动设置。

## 6. 残余风险（接受并监控）

1. 恶意 Web 应用代码（容器隔离为工程隔离，非沙箱级安全边界）——依赖 OS/JVM 层级防护；
2. 0-day 类解析漏洞——以差分测试与安全测试降低概率，不承诺绝对安全；
3. 依赖供应链未知 CVE——dependency-check 持续扫描 + 快速升级通道。

## 7. WAF 补充（已实施：waf-design.md；默认关闭 / 默认 detect）

> waf-design.md（OWC-DESIGN-009）在容器层增加 WAF：OWASP CRS 4.25.2 请求侧规则（SQLi/XSS/RCE/LFI/RFI/scanner…）+ 响应侧 950–956 + 登录撞库/暴力破解防护 + 上传/木马检测 + 应用内钓鱼面（XSS/开放重定向/响应头）。**已实施（Phase 10，2026-12-25；增强 2026-12-25/26 见 waf-design.md §18.9/§18.10）**：规则 included **533** / skipped **18**（chain 42 条纳入、19 条 PL1 生效）；响应 gzip/x-gzip 有界解压扫描；`waf.log` 大小轮转；`waf test/verify`；`waf.enabled=false` 默认、`mode=detect` 默认。启用后把以下威胁从「仅应用侧」补充为「WAF（detect/block）+ 应用侧」：SQL 注入、XSS、命令注入/RCE、LFI/RFI、扫描器、密码撞库/暴力破解、webshell 上传、开放放重定向。
>
> **明确边界（不承诺）**：站外钓鱼、DDoS/L3-L4、0-day、二阶/存储型注入、主机层挂马；WAF 不能替代参数化查询/输出编码/认证/上传存盘策略。**默认 `waf.enabled=false`、首次启用默认 `detect`**；风险见 risk-analysis.md §7。

## 8. JSP taglib / EL / JSTL 威胁补充（2026-12-26）

> 设计依据：jsp-taglib-design.md §10（S1–S14）。**信任边界（R5 更新：EL 静态访问默认开启 = 受信模板模型；`jsp.el.static-access.enabled` 默认 true，false 只关静态字段/方法/Import、不是完整沙箱）**：部署内容（WAR/JSP/tag 文件/TLD/`TagExtraInfo`/`TagLibraryValidator`）＝完全受信代码（能部署即可写 scriptlet，无 Java 21 沙箱）；**R3 起 EL 5.0 静态字段/方法与 `ImportHandler` 已启用**（`StaticFieldELResolver` + `ImportELResolver`，对齐 Tomcat 10.1.63）：受信模板可求值 `${Integer.MAX_VALUE}`、`Integer.parseInt('42')`、`Math.max`，**与 Tomcat 一致也可求值 `${System.getenv(...)}`/`Runtime`/`ProcessBuilder`**；**不可信模板需沙箱/开关（未做）**——不得把用户可编辑的模板/表达式当作不可信输入交给 EL。OWC 的保护对象是**不可信输入进入解析/求值处**（TLD XML、JSP 源、表达式、tag 属性、请求参数被应用拼进 EL）、JSTL 可滥用点、资源耗尽、信息泄露。`jsp.taglib.enabled` 默认 **false**（预览开关）；`jsp.el.deferred.enabled` 默认 **true**（R2 起；可 `false` 回退；表达式仍由翻译期静态生成，不接受任意用户字符串）。

| # | 威胁 | 实现/现状与对策 | 残余边界 |
|---|---|---|---|
| J-1 | **TLD XXE / 实体扩展 / 外部 DTD** | `TldParser` 加固 StAX：禁 DTD/外部实体/外部 schema；DTD 型 TLD（含 `<!ENTITY>`）拒绝、简单 DOCTYPE 安全剥离；TLD 大小/数量/深度限额（`jsp.taglib.max-tld-bytes` 2 MiB、`max-tags` 2000） | DOM 解析器（若 `.tagx`/XML）须同口径禁 DTD（见 jsp-taglib-design §19 记录） |
| J-2 | **taglib-location / TLD 路径穿越** | `taglib-location` 仅允许 `/WEB-INF/` 起；归一化在 webappRoot 内；拒绝 `..`/`\`/NUL；jar 仅读 `META-INF/**.tld` 与 `/META-INF/tags` 仓内条目；`tagdir` 限制 `WEB-INF/tags` 内并递归时校验归一化 | jar 内异常条目名 → 拒绝（zip-slip 防护沿用现有解包校验） |
| J-3 | **远程 URI → SSRF** | **绝不按 URI 联网**抓 TLD；未命中 → 翻译错误；`c:import` 属应用自带 JSTL 实现：上下文内为容器派发，**绝对 URL（http/https）由 JSTL 以应用权限发起** → 属应用责任（建议白名单/出口限制；OWC 不额外拦截） | 若应用把用户输入拼给 `c:import url` → SSRF 由应用负责（同 Tomcat + JSTL） |
| J-4 | **EL 函数反射面** | `<function>` 只能来自 TLD 声明的 `function-class`+`function-signature`（精确匹配 public static）；不接受表达式给类名；`function-class`/`tag-class` 拒绝容器命名空间（`com.openweb.owc.`、`java.`…）；类必须由 `WebappClassLoader` 加载 | — |
| J-5 | **EL 注入（二次求值）** | 容器不提供「eval 字符串」入口；EL 只在 JSP 文本/带 `rtexprvalue` 属性/`<jsp:attribute>` 中翻译期静态确定；`#{}` deferred 由 `jsp.el.deferred.enabled` 控制（R2 起默认 true，可 `false` 回退）且只对 TLD 声明的类标签生效；表达式的 `ValueExpression`/`MethodExpression` 由容器翻译生成、不接受任意用户字符串 | 应用把用户输入拼成 EL / 用反射调用 → 应用责任（文档警告） |
| J-6 | **方法调用 / 隐式对象暴露 / EL 静态访问** | 对齐 EL 5.0 / Tomcat 10.1.63 语义（`${pageContext.request...}` 可达）；**R3 起启用 `StaticFieldELResolver` + `ImportELResolver`**（标准 resolver 链；`${Integer.MAX_VALUE}`、`Integer.parseInt('42')`、`Math.max`、page/tag import 可用；`JspImportHandler` 对 abstract/interface/非 public 归一为未解析）；采用**受信模板模型**：与 Tomcat 一致，受信模板可求值 `${System.getenv(...)}`/`Runtime`/`ProcessBuilder`；`getClass`/`class` 仍不暴露（除非模板显式访问） | **受信模板安全模型**：不可信模板需沙箱/开关（**未做**）；部署内容=受信代码，应用不得把用户输入拼成模板/表达式；规范行为已记录 |
| J-7 | **JSTL 危险标签** | **不提供 `sql`/`xml` 标签库**（设计取舍）；JSTL 3.0 实现由应用自带（不进发行包）；`c:out` 默认 `escapeXml=true`（JSTL 实现）；`c:redirect`/`c:url` 的 CR/LF 与 URL 编码由 JSTL 实现负责；`c:import` 外部 URL 见 J-3 | `sql`/`xml` 若应用自带旧 JSTL 1.x 自行引入 → 应用责任 |
| J-8 | **资源耗尽（DoS）** | `max-body-bytes`（8 MiB）、`max-tag-depth`（64，递归 tag 文件受同限额）、`max-tld-bytes`（2 MiB）、`max-tags`（2000）、`max-expression-length`（4096）；EL 解析深度限制；tag 输出/响应缓冲沿用；`JspServlet` 编译缓存按 lastModified | 应用自身 `c:forEach` 巨量/`fn:replace` ReDoS → 应用责任 |
| J-9 | **信息泄露** | 错误响应走容器 500/error-page，**不展示**表达式全文/生成源码/堆栈；`JspCompilationException` 对外通用消息；编译错误/日志中的路径与表达式按 `SensitiveDataMasker` 截断/脱敏（尽量）；运行日志记录 | 日志文件本身权限（运维） |
| J-10 | **`TagExtraInfo` / `TagLibraryValidator` 任意代码** | 属「部署内容 = 受信代码」（与 scriptlet/自定义 Servlet 同级）；仅当应用在自身 TLD 声明时执行；校验失败 → 翻译/请求错误（500 通用信息） | 不提供沙箱隔离（同信任边界） |
| J-11 | **`c:import` / `c:redirect` 语义滥用** | `c:import` 外部 URL 见 J-3；`c:redirect`/`c:url` 由应用自带 JSTL 实现；OWC 不额外改写 Location | 开放重定向由应用负责（不要把用户输入直接作为 redirect URL） |
| J-12 | **`jsp-property-group` / prelude·coda / page-encoding** | 仅来自**部署内容** `web.xml`（受信）；prelude/coda 以静态 include 语义合并（受信 JSP 片段）；page-encoding 只影响源码解码；`el-ignored`/`scripting-invalid` 用于收紧（非放宽） | — |
| J-13 | **`.tagx` / `<jsp:root>` XML 语法** | XML 解析须禁 DTD/外部实体（同 J-1 口径）；本项如实施见 jsp-taglib-design §19 记录 | 未实现时 → 明确错误（不静默错译） |
| J-14 | **缓存/开发模式 / 供应链** | 缓存 key 含 TLD/tag 文件指纹；`development` 下 TLD/tag 变更触发重编译；workDir 权限沿用；EL 实现 Expressly 5.0.0（EPL-2.0）；JSTL 由应用自带不进发行包；SBOM/dependency-check | 开发模式性能/一致性边界见设计 §17.3 |

## R9 安全回填（0.8.6/R9，2026-12-26）

> 对应 R9 复验（R9-SEC-01..04 已修；R9-SEC-05、R9-D5-04 通用 pipeline 等仍为边界）。详见 security-auth-design.md R9 回填与 `docs/design/admin-console-design.md` §6。

- **DNS rebinding / 跨源（R9-SEC-02）**：admin-console 除回环 `remoteAddr` 外，校验 `Host` 仅 `127.0.0.1`/`localhost`/`[::1]`（可带端口；`-Dowc.adminConsole.allowedHosts=h1,h2` 追加精确主机）与 `Origin` 必须回环源（无 Origin 允许）；evil Host/跨源 → 403 `invalid_host`/`invalid_origin`；h2 `:authority` 同受约束。**升级注意：自定义域名访问管理台需显式配置 `allowedHosts`**。
- **配置机密性（R9-SEC-01）**：`server.json`、`.bak`、时间戳快照（`server.json.bak-<stamp>`）、`exclusions.json*` 与原子写临时文件均 600；`server.json` 写/回滚/排除项写 `CONFIG_LOCK` 串行、快照 `CREATE_NEW`；WAR 上传临时 `.` 前缀 + `ATOMIC_MOVE`。
- **审计读取权限（R9-SEC-03）**：`GET /api/v1/logs?name=audit` 仅 ADMIN（operator 403）；`/api/v1/audit` 同权限。
- **TRACE（R9-SEC-04）**：默认 `405 + Allow` 无回显（h1/h2）；`server.allowTrace=true` 才 opt-in 放行 `doTrace` 回显。
- **残余边界**：`R9-SEC-05`（管理台启动 fail-fast）未做；通用 `StandardPipeline` 共享 `next` 的运行期 valve 增删竞态（WAF 阀已常驻，R9-D5-04）；`%mask` 仅 `%msg`（异常栈/MDC 未脱敏）；TLS 指标、`getProtocolConnectionId` 等仍为边界。


## R6 安全回填（0.8.6/R6，2026-12-27）

> 对应 R6-B 独立安全复评（r6-b-security-recheck.md）：**P0=0、P1=0**（WS 握手安全约束缺口 R6B-WS-01 已修）；CC-01 为 Tomcat parity P2；CVE **45 unique / 0 findings**。R6-A 会话 invalidate / JSP 默认编码见 R6 总报告。

- **WS 握手安全约束（R6B-WS-01 已修，方案 A）**：`@ServerEndpoint` 的 HTTP/1.1 升级与 HTTP/2 RFC 8441 `CONNECT` 在写 101/200 前经 `WsHandshakeAuthorizer` 容器鉴权门（`ContainerAdapter.authorizeUpgrade` / `OwcServer` 接线 / per-context 继承 / `WsUpgradeProtocol` 门）→ web.xml `<security-constraint>` / `@ServletSecurity` 身份建立 + URL 约束生效；匿名 **401 + `WWW-Authenticate`**、无权 **403**、有权 **101/200**（Tomcat 10.1.63 对齐）；`R6SecurityWebSocketAuthTest` 4/4、`WsHandshakeAuthorizerInheritanceTest` 2/2。**仍不覆盖**：应用 Filter / WAF / AccessLog / `ServletRequestListener`（方案 B 后续）；JASPIC 配置时握手 **fail-closed 403**；CLIENT-CERT/DIGEST 未动态测；身份不入 `WsSession.getUserPrincipal`；`@ServerEndpoint` 无 JSR-250；H2 `CONNECT` 与 `<http-method>GET` 约束不匹配；`Origin` 默认允许；P2-5 卸载/重载极短 allow 窗口。**升级注意**：受 web.xml 约束的 `/ws/*` 现在匿名握手会 401（此前被绕过）。
- **跨 Context URL 约束（R6B-CC-01，P2）**：跨 Context `forward/include` 不重算目标 Context 的 web.xml URL 约束（JSR-250 目标重算）= **Tomcat 10.1.63 parity**（Tomcat 同场景匿名 200）；非回归、非阻断、不建议硬改；部署侧 `owc.crossContext=false` 可拒绝跨 Context；**不要把 web.xml URL 约束当作跨应用边界**。`R6SecurityCrossContextAuthTest` 2 过 / 2 skipped（hardening 期望，非 TCK/Tomcat 要求）。
- **CVE**：OSV 复扫 **45 unique（runtime 15 + test 30）→ 0 findings / 0 errors / scanComplete=true**；新增 `jakarta.authentication-api 3.0.0`（EPL-2.0 / GPL-2.0 w/ CPE，与既有 Jakarta API 同类；JSTL 仍 test scope）；raw 已回写 cve-scan-raw.json（2026-12-27，旧 44 → 45）。
- **其余边界不变**：EL 受信模板模型 / `jsp.el.static-access.enabled=false` 非沙箱；WS 客户端重定向跨源/降级；JASPIC `registerSession` 无 ID 轮换；Authentication 3.0 仅 Servlet-only 子集 `TCK-PARTIAL`；WS 全轨 TCK 见 R6-D 复验（737/737）。
- **R6-C 性能 P0（非安全修复，供知悉）**：`JspImportHandler` 有界负缓存（`JspElContext`，4096 上限 / WeakHashMap / 动态 import 失效）语义不变，未发现安全影响；详见 R6-C 报告 §5.5。

## R7 安全回填（0.8.6/R7，2026-12-27；R7-D 已完成）

> 依据：R7 总报告（SR-1/2/3/5/7 安全相关）；[compat-matrix §18](../releases/compat-matrix-0.9.0.md)；R6-B 安全复评。**R7 不改规范目标/不 bump 版本号（仍 0.8.6）；R7-D 已完成**（全轨 TCK 4/4 PASS、EL 350/350、6 冒烟 PASS；最终 R7 dist+SHA 见 `dist/*/SHA256SUMS` / `dist/*/SHA256SUMS`，annotated tag `v0.8.6-r7`，最终门禁见 `R7 最终门禁（check-tck 10/10；check-version 20/2；ci-gates 4/1）`）。

- **R7 严格审查结论**：**P0 = 0（未发现未认证绕过/身份伪造/授权绕过）**；P1 = 7 代码/安全项全部已修：JSP 失效会话 EL 500（SR1-02）、`<jsp:include>` 输出顺序（SR1-01）、tag 文件属性作用域（SR1-03）、JASPIC 共享 SAM 并发身份混淆（SR3-01）、include 响应隔离（SR5-01）、async/timeout/SecurityValve JASPIC/WS 鉴权 TCCL（SR7-CROSS-01/02）；另有 P2 安全项：DD×`@ServletSecurity` class pattern 归一化（SR5-02）、`PushBuilder` 排除未认证 `Authorization`（SR4-01）、WS 鉴权 `allowed=false && status<300` 兜底 403（SR-2）、wss SNI、分片 UTF-8 严格 1007、JASPIC deny-all 403、`registerSession` 会话 ID 轮换、SAM TCCL、`AuthConfigFactory` 优先级/listener、logout finally 清理、TLS 握手失败 socket 泄漏、WS close reason UTF-8 边界等（全部已修，见 compat §18.1）。
- **安全行为变化（升级注意）**：`<jsp:include>` 在 BodyTag/fragment 捕获下始终写当前 writer；失效会话的 EL/属性访问不再 500（忽略失效会话）；tag 文件 `setAttribute(name,null)` 仅删 page scope；JASPIC SAM 每 `ServerAuthContext` 只初始化一次、每上下文独立 module、同 authContextID 下 SAM 自身可变字段仍需线程安全、无 public 无参构造回退共享有策略竞态（WARN）；`registerSession` 轮换会话 ID；JASPIC deny-all → 403；include 目标不能改外层状态/头/Cookie/重定向/错误/reset/buffer；DD 遗留无前导 `/` pattern 与 `@ServletSecurity` 比较前归一化（DD 同 pattern 压制注解角色并集 → 收紧）；`PushBuilder` 不带未认证 Authorization；WS 鉴权失败 403 兜底、wss 发 SNI、分片非法 UTF-8 → 1007；async/JASPIC/WS 鉴权在 webapp CL 下运行。
- **R7 仍携带的边界（未修，必须随发布说明）**：WS 客户端重定向跨源重放 `Authorization`/Cookie + wss→ws 降级（U-01；R6-B P2-2 仍未修）；WS 握手读超时、`asyncSendTimeout`、客户端 `getOpenSessions` 跨 webapp、客户端注解校验、自定义 Configurator、服务端 AsyncRemote 同步、heartbeat 竞态（U-02..U-09）；JASPIC parity/持久化/`authenticate()`/async-error wrapper（CROSS-03）、`WsClientContainer` 单例线程/关闭（CROSS-04）、`AuthConfigFactory` 注册清理（CROSS-05）；R6-B 残余边界（WS 方案 A 不覆盖 Filter/WAF/AccessLog/`ServletRequestListener`、JASPIC 握手 fail-closed 403、CLIENT-CERT/DIGEST 未动态测、身份不入 `WsSession.getUserPrincipal`、`@ServerEndpoint` 无 JSR-250、H2 CONNECT 与 `<http-method>GET`、`Origin` 默认允许、CC-01 parity、`;v=1` 矩阵参数 404）；EL 受信模板模型/`static-access=false` 非沙箱；Auth 仍 `TCK-PARTIAL` 36/36 子集（35 EE 依赖/旧 106 未跑）；`TCK 自测 ≠ 官方认证`。
- **CVE**：R7 未新增运行时依赖；**R7 已复扫 OSV：45 unique（runtime 15 + test 30）→ 0 findings / 0 errors / scanComplete=true**（[cve-scan-report.md](cve-scan-report.md) §10；raw 已回写；`/tmp/r7-cve-scan.json`）。R6 复扫 45 unique / 0 findings 为历史值。**R7-D 已完成**：全轨 TCK **4/4 PASS**（Servlet 1689/1689、Pages 708/708、WebSocket 737/737、Authentication 36/36 `TCK-PARTIAL`）、EL 5.0 实现级 **350/350**、6 冒烟全部 PASS；R7 代码提交 A1 `34ab520` + A2 `852b01e`（当前）；最终 R7 dist/external/installers SHA 见 `dist/*/SHA256SUMS` / `dist/*/SHA256SUMS`；annotated tag `v0.8.6-r7`；最终门禁见 `R7 最终门禁（check-tck 10/10；check-version 20/2；ci-gates 4/1）`。
