# OWC 配置参考（Configuration Reference）

> 文档编号：OWC-DEP-001　|　适用版本：OWC 0.9.0（2026-12-30 工作树快照）　|　状态：已实现、随版本维护
>
> **本文是 OWC 配置的单一全面参考**：覆盖 `conf/server.json` 全部键、WAF 配置文件、`mgmt-users`/`realm.properties`、JVM 系统属性、`OWC_*` 环境变量、`${ENV:NAME}` 插值、命令行参数、ServletContext 参数与典型配方。
> 发行包根目录随附本文副本 **`CONFIGURATION.md`**；带注释的完整参考见 `conf/server.reference.jsonc`；场景示例见 `conf/examples/*.jsonc` 与 `conf/waf/examples/*.jsonc`；配置目录导读见 `conf/README.md`。源码仓库路径：`docs/deployment/configuration.md`。
>
> 口径：默认值以源码（`OwcServer`/`ConnectorConfig`/`ManagementConfig`/`WafConfig`/`WafFeatureConfig`/`RemoteJmxConfig` 等）与发行模板 `conf/server.json` 为准；**配置相关代码/模板/参考/本文不一致时以源码行为为准，并应作为缺陷修复**（见 §9）。

## 0. 5 分钟上手

```sh
# 1) 配置在哪里？（$OWC_HOME = 解压后的发行目录）
#    conf/server.json              主配置（严格 JSON；启动读取；修改后重启）
#    conf/server.reference.jsonc   全量注释参考（只读参考，不被 OWC 加载）
#    conf/examples/*.jsonc         场景示例片段（HTTPS/JMX/JDBC/开发热更新/WAF）
#    conf/waf/                     WAF 规则/排除/blocklist/状态文件
#    conf/mgmt-users               管理面用户库（bin/owc-cli user-add 生成，600）
#    conf/realm.properties         容器管理认证（按需创建；示例 conf/realm.properties.example）

# 2) 修改前备份；参考 server.reference.jsonc 编辑 server.json（严格 JSON，不能写注释/尾逗号）
cp conf/server.json conf/server.json.bak

# 3) 校验（安全/配置自检；默认模板 46 项；ERROR 退出码 3）
bin/owc check

# 4) 重启生效（只有 WAF enabled/mode 可控制面即时切换）
bin/owc restart
```

- **`server.json` 是严格 JSON**：不能有 `//`、`/* */` 注释或尾逗号。原因：服务端、管理台、Windows 启动脚本（`owc.ps1` 的 `ConvertFrom-Json`）都按严格 JSON 读取；管理台保存还会把 `server.json` 重写为规范 JSON（注释会被丢弃）。**因此“注释/示例”放在 `conf/server.reference.jsonc`、`conf/examples/`、`conf/waf/examples/`**，生效配置保持严格 JSON。
- **生效总原则**：`server.json` 在 OWC 启动时读取，修改后需重启；WAF `enabled`/`mode` 例外（控制面写 `conf/waf/state.json` 即时覆盖）；WAF 规则/排除/blocklist 内容可 `waf reload` 热加载；应用部署/重载由 `autoDeploy`/`reloadable`/管理 API 控制。完整矩阵见 §1.2。
- **`bin/owc check` 是启动前必做检查**：它会检查 `server.json` 的安全/配置项与 WAF 配置（M-* / T-* / H-* / S-* / D-* / W-* 共 **46 项**，以默认模板含 `waf.*` 段计；配置不含 `waf.enabled`/`waf.mode`/`waf.rulesDir` 时不产出 W-01..W-11，为 **35 项**）；新机器先 `bin/owc-cli user-add --name admin --roles admin` 生成 `conf/mgmt-users`（否则 M-03 失败）。
- **只使用 `connectors[0]` 一个业务连接器**：OWC 当前不支持多业务连接器；`connectors[1+]` 不会生效。

## 1. 配置来源、优先级与生效方式

### 1.1 配置来源与优先级

| 来源 | 位置/写法 | 说明 |
|---|---|---|
| `conf/server.json`（或 `--config FILE`） | 发行目录 `conf/server.json` | 主配置；严格 JSON；**缺失文件时全部使用内置默认值**（不推荐生产） |
| `OWC_*` 环境变量覆盖 | `OWC_CONNECTORS_0_PORT=9090` 等 | 只覆盖 `server.json` 中**已存在**的标量叶子键；未知键/非法值/数组越界启动 fail-fast；数组下标 0-based；规则见 §5 |
| `${ENV:NAME}` 插值 | 配置字符串值内，如 `"${ENV:OWC_DB_PASSWORD}"` | 在 `OWC_` 覆盖之后执行；被覆盖掉的占位符不再求值；引用变量缺失启动失败 |
| 命令行参数 | `--config FILE`、`--baseDir DIR`、`--port N`、`--debug` | 最高优先级；`--port` 临时覆盖 HTTP 端口；`--debug` 等价 `server.development=true`，进入诊断模式（启动时把 logback root 级别临时切到 DEBUG，destroy 时恢复；脱敏 converter 仍生效；错误页仍脱敏、不输出堆栈/详细错误页；`owc check` H-08 为 WARN），见 §2.1；重启恢复 |
| JVM 系统属性（`-D`） | `JAVA_OPTS="-D..."`
 | 不在 `server.json` 中；用于线程池/缓冲区/上限/诊断等内部参数，完整列表见 §4 |
| ServletContext 参数/属性 | `web.xml` `<context-param>`、`ServletContext.setAttribute`、DefaultServlet init-param | 应用级配置（如 `owc.maxParameterCount`、`owc.crossContext`、`cacheTtl`），见 §6 |
| WAF 文件 | `conf/waf/exclusions.json`、`blocklist.json`、`state.json`、`rulesets/`、`custom/` | WAF 规则/排除/情报/运行态；见 §3.3 与 `conf/waf/README.md` |
| `conf/mgmt-users` | 管理面用户库 | `owc-cli user-add` 生成；启动时载入（重启生效） |
| `conf/realm.properties` | 容器管理认证 Realm | 启动时载入（重启生效）；示例 `conf/realm.properties.example` |
| 环境变量（运行时） | `OWC_HOME`、`OWC_JAVA_HOME`、`JAVA_OPTS`、`JAVA_HOME`、`OWC_TOKEN`、`OWC_MGMT_URL` 等 | 不是 `server.json` 覆盖项（`OWC_TOKEN`/`OWC_MGMT_URL` 供 CLI；`OWC_HOME`/`OWC_JAVA_HOME` 供启动脚本）；见 §5 |

优先级（由低到高）：**内置默认值 → `server.json` → `OWC_*` 环境变量覆盖 → `${ENV:NAME}` 插值 → 命令行参数**。`--config` 决定读取哪份 JSON；`--baseDir` 决定相对路径基准与 `OWC_HOME` 数据目录。

### 1.2 生效方式总矩阵

| 配置/操作 | 生效方式 | 说明 |
|---|---|---|
| `waf.enabled` / `waf.mode`（运行期） | **即时**（控制面） | `bin/owc-cli waf enable/disable/mode …` 或管理 API → 重建运行态并写 `conf/waf/state.json`；`waf reset` 清除覆盖、回到 `server.json` 默认值 |
| WAF 规则/排除/blocklist 内容（`conf/waf/`） | **重载**（不重启） | 修改后 `bin/owc-cli waf reload` 或 `POST /api/v1/waf/reload`；加载失败保留旧运行时并返回失败 |
| 规则包自动更新（`waf.update.enabled=true`） | 更新成功自动切换 | 启用/关闭调度器本身需重启；`autoApply=false` 时仅下载/校验/自检不切换 |
| 应用部署/重载/卸载 | **运行期** | WAR/目录放入 `apps/`（`host.autoDeploy`、`host.deployCheckIntervalSec`）；管理 API/CLI；目录应用文件变更按 `host.reloadable` 与 `jsp.development` 处理（见 §2.5、§2.9） |
| 其余 `server.json` 键（`server.*`、`limits.*`、`connectors[0].*`、`http2.*`、`tls.*`、`management.*`、`jmx.*`、`session.*`、`accessLog.*`、`jsp.*`、`websocket.*`、`waf.*`（除 enabled/mode）、`host.*`、`engine.*`、`host.*` 等） | **重启** | 启动时读取；**没有 `PUT /api/v1/config`，运行期不重读 `server.json`**；管理台保存只写文件，除 WAF 即时项外不热生效 |
| `conf/mgmt-users` | 重启 | 管理面启动时载入；`owc-cli user-add` 追加写入（600） |
| `conf/realm.properties` | 重启 | OWC 启动时载入（`PropertiesRealm`） |
| JVM 系统属性 / 环境变量 / `OWC_*` 覆盖 | 重启（重新启动进程） | 系统属性通常在类初始化/构造时读取（如 HTTP/2、multipart、async 池）；`OWC_*` 在配置加载时应用 |
| 命令行 `--port` / `--debug` | 本次进程 | 重启恢复为配置/默认值 |
| 管理台 schema | 12 组 / 108 字段：即时 2（`waf.enabled`、`waf.mode`）、重启 106、未接入 0 | 其余 raw 键（TLS/SNI、JMX、JDBC、JSP limits、`host.reloadable`/`maxEntries`/`maxExtractedBytes`、`accessLog.rotateSizeMb`/`keepFiles`、WAF CRS/部分扩展键等）需编辑 `server.json` 或 `OWC_*` 覆盖；见 §2 各表“管理台”列/§8 |

### 1.3 严格 JSON、注释参考与示例文件

- **生效文件是严格 JSON**：`conf/server.json`、`conf/waf/exclusions.json`、`conf/waf/blocklist.json`、`conf/waf/state.json`（后者由系统生成）。不要在它们中写注释/尾逗号，否则服务端启动/管理台/WAF 加载或 Windows 脚本会失败。
- **带注释的参考**：`conf/server.reference.jsonc`（所有键的默认值/说明/示例）；**场景片段**：`conf/examples/*.jsonc`（HTTPS、远程管理+JMX、JDBC 会话、开发热更新、WAF block）；**WAF 示例**：`conf/waf/examples/*.jsonc`；`conf/README.md` 是配置目录导读。
- **管理台保存会规范化 `server.json`**：保存前生成 `server.json.bak` 与最近 12 份时间戳备份（`server.json.bak-<yyyyMMdd-HHmmss>[-N]`）；写回规范 JSON（无注释）。需要保留注释/说明请放在 `server.reference.jsonc` 或其它文档中。
- **`server.reference.jsonc` / `examples/*.jsonc` 不会被加载**；它们仅是参考。若要用另一份配置，请提供**严格 JSON** 文件并 `--config` 指定（默认 `conf/server.json`）。
- **已删除/不支持的键**（旧配置残留被静默忽略、不阻断）：`host.appBase`（应用目录固定 `OWC_HOME/apps`）、`server.securityHeaders`（安全响应头强制输出）、`server.directoryListing`（仅 DefaultServlet 每应用控制）、`session.idGenerator`（固定 SecureRandom）、`waf.update.onFailure`（失败固定保留旧版 + 人工 `waf rollback`）、`jsp.el.engine`（EL 引擎固定 Expressly 5.0.0）；`monitor.*` 明确不支持（不在已知顶层键，旧段仅启动 WARN `Unknown top-level config key [monitor]` 忽略，监控用 `management.jmx.*` 与 `/api/v1/metrics`）。`accessLog.rotateSizeMb`/`accessLog.keepFiles` 已实现为可选按大小轮转（默认关闭，见 §2.8）。

## 2. `server.json` 完整参考

> 默认模板：`conf/server.json`（**102 叶子** = 99 个标量键 + 3 个空数组 `waf.login.paths` / `waf.upload.paths` / `waf.response.allowedDomains`）；带注释全量参考：`conf/server.reference.jsonc`（**225 叶子**，含可选键；模板键全部包含于参考）。
> “生效”列：**重启**=启动读取；**即时/重载** 仅 WAF 例外（见 §1.2）；**管理台**=是否在 108 字段 schema 内（“—”表示 raw 键，需编辑 `server.json`/`OWC_*`）。原“仅 check”类键（`server.securityHeaders`/`server.directoryListing`/`session.idGenerator`/`host.appBase`）已删除，运行期不再有“仅 check、不生效”的键。
>
> 启动期约束由 `owc-core` 的 `StartupConfigValidator` 统一校验，`OwcServer` 与 `owc check` 共用同一实现：`limits.*`/`server.shutdownGracePeriodSec`（H-09）、`server.name`/`host.name`/`engine.defaultHost`（H-10）、`host.maxEntries`/`maxExtractedBytes`/`unpackWars`/`deployCheckIntervalSec`（D-06）、`session.persistence`/`jdbc.url`（S-05）、`session.timeoutMin`/`cookieName`/`sameSite`/`maxSessionsPerContext`（S-06）、`management.auth`（M-02）。类型/约束错误启动 fail-fast；`owc check` 报对应 ERROR（exit 3）。

### 2.1 顶层结构

| 顶层键 | 用途 | 默认模板是否包含 |
|---|---|---|
| `server` | 服务标识/诊断模式/优雅关闭/PID/TRACE | 是 |
| `connectors` | 业务连接器（仅 `[0]`）；端口/绑定/TLS/SNI/HTTP2 | 是 |
| `limits` | 连接/线程/队列/超时/头/请求体上限 | 是 |
| `engine` | `defaultHost`（须等于 `host.name`） | 是 |
| `host` | 主机名、自动部署/热更新、WAR 解压/扫描上限 | 是 |
| `session` | Cookie/超时/上限/会话持久化（file/jdbc） | 是 |
| `management` | 管理面（HTTP/TLS/mTLS/用户/审计/限流/JMX） | 是 |
| `accessLog` | 访问日志开关/格式/目录/可选按大小轮转 | 是 |
| `jsp` | JSP 开关/开发模式/taglib/EL 限额与开关 | 是 |
| `websocket` | WebSocket 消息大小/空闲超时 | 是 |
| `waf` | 应用层 WAF（核心/CRS/扩展防护/日志/响应/更新） | 是 |

> `monitor.*` **明确不支持**（已从已知顶层键移除）：旧配置保留 `monitor` 段时启动仅打 `Unknown top-level config key [monitor]` WARN 并忽略，不阻断；JMX 用 `management.jmx.*`，指标用 `/api/v1/metrics`、Prometheus 与 JMX。

### 2.2 `server.*`

| 键 | 默认 | 生效 | 管理台 | 说明 |
|---|---|---|---|---|
| `server.name` | `"OpenWeb Container"` | 重启 | ✓ | 实例名（1..128 字符，不可含控制字符）；`/api/v1/status` 的 `server` 字段 = `<name>/<version>` |
| `server.showServerInfo` | `false` | 重启 | ✓ | `false`：`Server: OWC`；`true`：`Server: OWC/<version>`（生产建议 false） |
| `server.development` | `false` | 重启 | ✓ | 诊断模式（等价 `--debug`）：启动时把 logback root 级别临时切到 DEBUG（destroy 时恢复；脱敏 converter 仍生效）；**错误页仍脱敏，不输出堆栈/详细错误页**；`owc check` H-08 为 **WARN**（不阻断）；DEBUG 日志量上升，生产保持 false |
| `server.shutdownGracePeriodSec` | `30` | 重启 | ✓ | 优雅关闭 drain 最长等待秒数（0=立即；启动校验 `>=0`，H-09；管理台范围 1..600；停机：停接入→排空在途/async→超时强制） |
| `server.pidFile` | `"logs/owc.pid"` | 重启 | ✓ | PID 文件（相对 OWC_HOME 或绝对路径）；`bin/owc` 与 `owc.ps1` 的 start/stop/status/restart 读取；`start` 另写 `logs/owc.pid.path` 指针 |
| `server.allowTrace` | `false` | 重启 | — | TRACE 方法：false=405 拒绝（默认）；true=允许 `HttpServlet.doTrace` 回显；`owc check` H-05 也读取 |

> 已删除键：`server.securityHeaders`（容器强制输出 `X-Content-Type-Options` / `X-Frame-Options` / `Referrer-Policy`，应用可 `setHeader` 覆盖；`owc check` H-07 恒定 PASS“不可关闭”）、`server.directoryListing`（全局开关已删除，目录列表仅由 DefaultServlet 每应用 `listings`/上下文属性控制、默认关闭；`owc check` H-04 恒定 PASS）。旧配置残留两键被忽略、不阻断、不影响行为。

### 2.3 `connectors[0].*`（业务连接器 / TLS / SNI / HTTP/2）

> **仅 `connectors[0]` 生效**；`connectors` 数组的其它元素不生效。HTTPS 需把 `connectors[0]` 的 `tls.keyStore` 设为非空 keystore（替换默认明文 HTTP 连接器）。

**基本连接器**

| 键 | 默认 | 生效 | 管理台 | 说明 |
|---|---|---|---|---|
| `connectors[0].name` | `"http"` | 重启 | ✓ | 1..64 可打印 ASCII；启动日志/诊断用 |
| `connectors[0].port` | `8080` | 重启 | ✓ | 业务 HTTP 端口 0..65535（`0`=由系统分配随机端口；管理台范围 1..65535）；`--port N` 临时覆盖（重启恢复） |
| `connectors[0].bind` | `"0.0.0.0"` | 重启 | ✓ | 0.0.0.0=所有网卡；仅本机用 `127.0.0.1` |
| `connectors[0].protocol` | `"HTTP/1.1"` | 重启 | ✓ | 仅支持 `HTTP/1.1`；其它值启动 fail-fast |

**HTTP/2（`connectors[0].http2.*`；启动读取；管理台 HTTP/2 组）**

| 键 | 默认 | 生效 | 管理台 | 说明 |
|---|---|---|---|---|
| `connectors[0].http2.idleTimeoutMs` | 继承 `limits.keepAliveTimeoutMs`（默认 30000） | 重启 | ✓ | h2 连接空闲超时（ms）：无活跃流+无待写字节 → `GOAWAY(NO_ERROR)` 并关闭；0=禁用 |
| `connectors[0].http2.maxHeaderListSize` | `16384` | 重启 | ✓ | header list 上限（字节；Σ(name+value+32)，含伪头）；超限 431；`<=0` 回退默认 |
| `connectors[0].http2.maxConcurrentStreams` | `128` | 重启 | ✓ | 并发流上限（`SETTINGS_MAX_CONCURRENT_STREAMS`）；超限新流 `RST_STREAM(REFUSED_STREAM)` |
| `connectors[0].http2.streamReadTimeoutMs` | `30000` | 重启 | ✓ | 半开请求流读超时（ms）→ `RST_STREAM(CANCEL)`；`<=0` 禁用；检测粒度 `limits.sweepIntervalMs` |

**TLS（`connectors[0].tls.*`；`tls.keyStore` 非空才启用 HTTPS；重启；raw 键）**

| 键 | 默认 | 说明 |
|---|---|---|
| `connectors[0].tls.keyStore` | 无（不启用 TLS） | PKCS12 证书/私钥库（相对 OWC_HOME 或绝对路径）；设置后启用 HTTPS（TLS 1.2/1.3；h2 via ALPN） |
| `connectors[0].tls.keyStoreType` | `"PKCS12"` | keystore 类型 |
| `connectors[0].tls.keyStorePassword` | 无 | keystore 口令（可用 `${ENV:NAME}`） |
| `connectors[0].tls.keyPassword` | 省略/null/空串/纯空白时回退 `keyStorePassword` | 私钥口令；`null`/省略/空串 `""`/纯空白均回退 `keyStorePassword`；非空口令**原样使用（不 trim）**；显式**错误**非空口令仍导致私钥初始化失败。`keyStorePassword` 自身必填不变 |
| `connectors[0].tls.protocols` | `["TLSv1.3","TLSv1.2"]` | 允许的 TLS 协议（只支持 TLSv1.2/TLSv1.3）；空数组=默认 |
| `connectors[0].tls.cipherSuites` | `[]`（JDK 默认） | 显式套件白名单；生产建议显式 AEAD 套件（JDK 默认可能含 CBC 兼容套件） |
| `connectors[0].tls.hsts` | `false` | true 时 HTTPS 响应输出 HSTS |
| `connectors[0].tls.trustStore` | 无 | mTLS 客户端证书信任库（PKCS12） |
| `connectors[0].tls.trustStoreType` | `"PKCS12"` | 信任库类型 |
| `connectors[0].tls.trustStorePassword` | 无 | 信任库口令 |
| `connectors[0].tls.clientAuth` | `"none"` | `none` / `want`（可选客户端证书） / `need`（强制）；`want/need` 需 `trustStore` |
| `connectors[0].tls.sni` | `[]` | SNI 多证书数组；每项见下 |
| `connectors[0].tls.sni[].host` | —（必填） | 主机名；精确匹配优先，其次最左通配 `*.example.com`（仅一级子域） |
| `connectors[0].tls.sni[].keyStore` | —（必填） | 该主机证书库（PKCS12；相对 OWC_HOME 或绝对路径） |
| `connectors[0].tls.sni[].keyStoreType` | `"PKCS12"` | keystore 类型 |
| `connectors[0].tls.sni[].keyStorePassword` | —（必填） | keystore 口令 |
| `connectors[0].tls.sni[].keyPassword` | 省略/null/空串/纯空白时回退 `keyStorePassword` | 私钥口令；回退规则同默认证书（空串/纯空白也回退；非空口令不 trim；显式错误非空口令仍失败） |

> SNI 未匹配或客户端未发 SNI → 回退默认 `connectors[0].tls.keyStore`；非法 host/缺 keyStore/默认口令 → 启动拒绝；`owc check` T-03/T-04/T-05 检查。示例见 `conf/examples/server.https.jsonc`。
>
> `keyPassword` 回退规则（OWC-CONFIG2 P0）：默认 TLS、SNI、`management.tls`、`management.jmx` 一致——`null`/省略/空串/纯空白回退 `keyStorePassword`；非空口令原样使用（不 trim）；显式错误非空口令仍失败。

### 2.4 `limits.*`（启动读取；管理台“限制与超时”组）

| 键 | 默认 | 生效 | 管理台 | 说明 |
|---|---|---|---|---|
| `limits.maxConnections` | `8192` | 重启 | ✓ | 最大连接数（须为有限正数；`owc check` H-03） |
| `limits.acceptCount` | `100` | 重启 | ✓ | accept 队列长度 |
| `limits.maxThreads` | `128` | 重启 | ✓ | 工作线程上限；小响应高吞吐可 32–64（需补偿 `maxQueueSize`），阻塞型负载可 200 |
| `limits.maxQueueSize` | `200` | 重启 | ✓ | 有界任务队列；默认 128+200=328 在途受理容量 |
| `limits.pollerThreads` | `min(2, CPU)`（至少 1） | 重启 | — | Poller 线程数 |
| `limits.sweepIntervalMs` | `5000` | 重启 | — | 网络超时/清扫检查间隔（ms）；h2 流级读超时检测粒度 |
| `limits.connectionTimeoutMs` | `60000` | 重启 | ✓ | 连接超时（ms） |
| `limits.keepAliveTimeoutMs` | `30000` | 重启 | ✓ | Keep-Alive 空闲超时（ms）；HTTP/2 `idleTimeoutMs` 缺省继承本值 |
| `limits.headerTimeoutMs` | `20000` | 重启 | ✓ | 请求头读取超时（ms） |
| `limits.writeTimeoutMs` | `60000` | 重启 | ✓ | 写响应超时（ms） |
| `limits.maxKeepAliveRequests` | `100` | 重启 | ✓ | 单连接 Keep-Alive 最大请求数 |
| `limits.maxRequestLineSize` | `8192` | 重启 | ✓ | 请求行上限（字节） |
| `limits.maxHeaderSize` | `16384` | 重启 | ✓ | 单个/整体请求头上限（字节；见安全清单） |
| `limits.maxHeaderCount` | `100` | 重启 | ✓ | 请求头个数上限 |
| `limits.maxRequestBodySize` | `10485760`（10 MiB） | 重启 | ✓ | 请求体上限（字节）；大文件上传/大表单需调大（同时关注 WAF `maxInspectBodyBytes`/multipart 配额） |

> 启动期约束（`StartupConfigValidator`；`owc check` H-09）：`limits.maxThreads >= 1`、`limits.maxConnections >= 1`、`limits.maxRequestBodySize >= 0`、`limits.maxHeaderSize >= 64`、`limits.maxRequestLineSize >= 64`、`server.shutdownGracePeriodSec >= 0`。越界/类型错启动 fail-fast；`owc check` 报 H-09 ERROR（exit 3）。`limits` 的其余键（acceptCount/maxQueueSize/各超时/keepAlive/maxHeaderCount 等）仍仅启动读取、不做上述范围校验。

### 2.5 `engine.*` 与 `host.*`

| 键 | 默认 | 生效 | 管理台 | 说明 |
|---|---|---|---|---|
| `engine.defaultHost` | `"localhost"` | 重启 | ✓ | 默认 Host；**必须与 `host.name` 相同**（单 Host 引擎；不一致启动失败） |
| `host.name` | `"localhost"` | 重启 | ✓ | Host 名；须等于 `engine.defaultHost`；`ServletContext.getVirtualServerName()` 返回该值 |
| `host.autoDeploy` | `true` | 重启 | ✓ | true：按 `deployCheckIntervalSec` 轮询 `apps/` 发现/增删/替换；false：仅启动时扫描一次（仍可管理面手工部署） |
| `host.deployCheckIntervalSec` | `10`（缺键默认 **10 秒**） | 重启 | ✓ | 部署/热更新扫描间隔（秒；缺键默认 10s；显式值必须 **1..3600** 整数，越界/类型错启动 fail-fast，不再静默夹取或继承 0.5s；管理台范围 1..3600；`DeployerConfig` 默认 `scanIntervalMs=10000ms`）；调度条件 `autoDeploy || reloadable`；`owc check` D-06 校验 |
| `host.reloadable` | 跟随 `host.autoDeploy` | 重启 | — | 已部署**目录**应用 reload-sensitive 变更是否自动 Context reload（不重启 OWC）；显式 true/false 后独立；缺省时 `autoDeploy=true → true`、`false → false`；详见下方“目录部署与热更新” |
| `host.unpackWars` | `true` | 重启 | ✓ | true=解压 WAR 到 `work/deploy`；false=zipfs 只读直接运行（packed）；键存在时可用 `OWC_HOST_UNPACK_WARS` 覆盖；类型必须布尔（D-06） |
| `host.maxEntries` | `200000` | 重启 | — | WAR 解压外层+嵌套 jar 条目/注解/WebSocket 扫描条目上限（≥1，D-06；大型遗留 WAR 可调大）；raw 键 |
| `host.maxExtractedBytes` | `1073741824`（1 GiB） | 重启 | — | 解压/扫描总字节上限（≥1，D-06；大型遗留 WAR 可调大）；raw 键 |

> **应用目录固定 `$OWC_HOME/apps`**（OWC-CONFIG2 D7）：`host.appBase` 键已删除，旧配置残留被忽略；`M-07` 固定检查 `<baseDir>/apps` 下的 admin-console。程序化 `OwcServerBuilder.deploy(Path)` 仍保留（嵌入/测试用法，不是 `server.json` 键）。外部目录用管理 API 手工部署（运行期有效、重启不恢复）。模板/配置无该键时设置 `OWC_HOST_APP_BASE` 会触发 `Unrecognized OWC_*` 启动 fail-fast。
>
> 启动期约束（`owc check` D-06）：`host.maxEntries >= 1`（键存在时）、`host.maxExtractedBytes >= 1`（键存在时）、`host.unpackWars` 布尔类型（键存在时）、`host.deployCheckIntervalSec` 1..3600（键存在时）。`server.name` 1..128 且无控制字符、`host.name`/`engine.defaultHost` 非空且相等（缺失互推）由 H-10 校验。

**目录部署与热更新（`host.reloadable` / `jsp.development`）**

| 变更内容（目录应用内） | `host.reloadable=true` 是否触发 Context reload | 生效方式 |
|---|---|---|
| `WEB-INF/classes/**`、`WEB-INF/lib/**`、`WEB-INF/web.xml`、`WEB-INF/web-fragment.xml` | **是** | 自动 Context reload（新 WebappClassLoader；不重启 OWC）；`reloadable=false` 时需手工 `bin/owc-cli reload` |
| JSP/JSPX/tag/TLD，且 `jsp.development=true` 且已注册 `*.jsp` 映射 | **否** | `JspServlet` 请求时按源 mtime 热编译/TLD 刷新（保留会话） |
| JSP/JSPX/tag/TLD，且 `jsp.development=false`，或应用尚无 `*.jsp` 映射（首次加 JSP） | **是** | 自动 reload 后编译/注册 JSP Servlet |
| 静态文件（HTML/CSS/JS/图片等其它路径） | **否** | 不触发 reload；`DefaultServlet` 按 `cacheTtl`（默认 5000ms）读新内容；浏览器 `Cache-Control` 默认 `public, max-age=3600` 仍可能缓存 |

- 文件系统扫描依赖 mtime/size/count；同大小且 mtime 未变的内容修改可能漏检（可手工 `owc-cli reload`）。
- `apps/foo/` 与 `apps/foo.war` 同 context 时**目录优先**（WAR 忽略并仅告警一次；删目录回退 WAR）。
- `apps/` 外手工部署（CLI/管理 API 路径）：运行期有效；`autoDeploy=true` 时扫描保持运行、源变更热更新、源删除自动卸载；**重启不自动恢复**；`undeploy` 不永久删源目录。
- 开发态示例：`conf/examples/server.dev-hot-reload.jsonc`；生产建议 `host.reloadable=false`、`jsp.development=false`（无监控需求可 `autoDeploy=false`）。

### 2.6 `session.*` 与 `session.jdbc.*`

| 键 | 默认 | 生效 | 管理台 | 说明 |
|---|---|---|---|---|
| `session.cookieName` | `"JSESSIONID"` | 重启 | ✓ | 会话 Cookie 名（1..128；合法 cookie-name 字符） |
| `session.timeoutMin` | `30` | 重启 | ✓ | 默认会话超时（分钟；1..1440）；web.xml `<session-config>` 显式值优先 |
| `session.httpOnly` | `true` | 重启 | ✓ | Cookie HttpOnly（`owc check` S-01：false 报 ERROR） |
| `session.sameSite` | `"Lax"` | 重启 | ✓ | `Lax` / `Strict` / `None`（trim/忽略大小写）；`None` 且未启用 TLS → `owc check` S-02 仅 WARN（不阻断 check/启动；运行期不强制）；其它值启动 fail-fast（S-06） |
| `session.maxSessionsPerContext` | `10000` | 重启 | ✓ | 每 Context 活动会话上限（≥1）；超限且无可清理失效会话 → 新会话抛 `IllegalStateException`（HTTP 500） |
| `session.persistence` | `"memory"` | 重启 | ✓ | `memory`（内存）/ `file`（每 Context `FileSessionStore`，重启恢复；属性需 Serializable）/ `jdbc`（每 Context `JdbcSessionStore`）；trim/忽略大小写；**其它值启动 fail-fast**（S-05）；`jdbc` 缺 `session.jdbc.url` 同样启动失败（S-05）；JDBC 连接/TABLE 探测仍在启动侧执行（`owc check` 不连库） |
| `session.storeDir` | `"work/sessions"` | 重启 | ✓ | `persistence=file` 的存储目录（相对 OWC_HOME；`jdbc` 时忽略） |
| `session.jdbc.url` | 无（`jdbc` 必填） | 重启 | — | JDBC URL（如 `jdbc:postgresql://host:5432/owc`）；`persistence=jdbc` 缺失/连接失败 → 启动 fail-fast；`owc check` S-05 校验非空 |
| `session.jdbc.user` | 无 | 重启 | — | 数据库用户名（可选） |
| `session.jdbc.password` | 空/无 | 重启 | — | 数据库口令（建议 `${ENV:NAME}`） |
| `session.jdbc.table` | `"owc_sessions"` | 重启 | — | 表名（可 `schema.table`；非法标识符启动失败） |
| `session.jdbc.initSchema` | `true` | 重启 | — | true=启动期 `CREATE TABLE IF NOT EXISTS`；false=仅探测预建表 |

> JDBC 驱动 jar 需由部署方提供（放入 `lib/` 或等价 classpath）；OWC 不内置数据库驱动。示例见 `conf/examples/server.session-jdbc.jsonc`。
>
> **已删除键**：`session.idGenerator`（固定 `SecureRandom` 16B→base64url，不提供弱生成器配置；旧 `insecure`/`weak` 残留被忽略，`owc check` S-04 恒定 PASS）。**会话默认值校验（S-06）**：`session.timeoutMin` 1..1440；`session.cookieName` 1..128 且为合法 cookie-name 字符；`session.sameSite` ∈ `Lax|Strict|None`；`session.maxSessionsPerContext >= 1`——越界/类型错启动 fail-fast、`owc check` 报 S-06 ERROR。`session.persistence`/`session.jdbc.url` 由 S-05 校验。

### 2.7 `management.*`、`management.tls.*` 与 `management.jmx.*`

**管理面**（默认仅回环 `127.0.0.1:9080`；重启读取；管理台“管理面”组）

| 键 | 默认 | 生效 | 管理台 | 说明 |
|---|---|---|---|---|
| `management.enabled` | `management.port` 存在即 true（模板有 port → true） | 重启 | ✓ | false 时不启动管理面（CLI 不可用）；未写 `port` 且未显式 enabled 时默认关闭（由 builder 覆盖除外） |
| `management.bind` | `"127.0.0.1"` | 重启 | ✓ | 绑定地址；非回环必须 `allowRemote=true` + `tls`（否则启动拒绝） |
| `management.port` | `9080` | 重启 | ✓ | 管理端口 1..65535 |
| `management.auth` | `"token"` | 重启 | ✓ | **仅接受 `token`**（trim/忽略大小写）；`none`/`off`/其它值/类型错：启动 fail-fast + `owc check` M-02 ERROR；不保留匿名模式（运行期恒要求 Bearer token 或 mTLS 客户端证书）；`owc check` M-02 标题为“管理认证已启用（仅 Bearer token）” |
| `management.usersFile` | `"conf/mgmt-users"` | 重启 | ✓ | 用户库（相对 OWC_HOME 或绝对路径；`owc-cli user-add` 写入，600）；管理台 schema 字段，配置表单保存时做路径安全校验（拒绝空/`..`/相对越出 `OWC_HOME`）；raw JSON 面板仍按原文语义 |
| `management.audit` | `true` | 重启 | ✓ | 写 `logs/audit.jsonl`（健康检查不记审计） |
| `management.rateLimitPerSec` | `10` | 重启 | ✓ | 每来源令牌桶限流（超出 429；连续 5 次认证失败锁定 15 分钟） |
| `management.allowRemote` | `false` | 重启 | — | 显式允许非回环绑定（必须同时配置 `management.tls`，否则拒绝启动） |
| `management.tls.keyStore` | 无 | 重启 | — | 管理面 TLS（PKCS12；设置后管理面 HTTPS；远程必需） |
| `management.tls.keyStoreType` | `"PKCS12"` | 重启 | — | keystore 类型 |
| `management.tls.keyStorePassword` | 无 | 重启 | — | keystore 口令 |
| `management.tls.keyPassword` | 省略/null/空串/纯空白时回退 `keyStorePassword` | 重启 | — | 私钥口令；空串/纯空白也回退；非空口令不 trim；显式错误非空口令仍失败（同 TLS 规则，P0） |
| `management.tls.hsts` | `false` | 重启 | — | 管理面 HTTPS 响应 HSTS |
| `management.tls.trustStore` | 无 | 重启 | — | mTLS 客户端证书信任库（PKCS12） |
| `management.tls.trustStoreType` | `"PKCS12"` | 重启 | — | 信任库类型 |
| `management.tls.trustStorePassword` | 无 | 重启 | — | 信任库口令 |
| `management.tls.clientAuth` | `"none"` | 重启 | — | `none` / `want` / `need`；启用 mTLS 时客户端证书 CN → `mgmt-users` 用户名（角色沿用） |
| `management.tls.protocols` | `["TLSv1.3","TLSv1.2"]` | 重启 | — | 管理面 TLS 协议 |
| `management.tls.cipherSuites` | `[]`（JDK 默认） | 重启 | — | 管理面套件白名单 |

**远程 JMX（`management.jmx.*`；默认关闭；重启；raw 键）**

| 键 | 默认 | 说明 |
|---|---|---|
| `management.jmx.enabled` | `false` | 开启远程 JMX（RMI；独立于 `management.enabled`）；true 时 `passwordFile`、`accessFile` 必填 |
| `management.jmx.bind` | `"127.0.0.1"` | RMI 注册表/服务对象绑定地址；**非回环必须 `ssl=true`** |
| `management.jmx.port` | `1099` | RMI 注册表端口（1..65535） |
| `management.jmx.rmiPort` | `port+1`（65535→65534） | RMI 服务对象端口；必须 ≠ `port` |
| `management.jmx.passwordFile` | 必填（enabled=true） | JDK 格式 `user password` 每行一条（相对 OWC_HOME 或绝对路径） |
| `management.jmx.accessFile` | 必填（enabled=true） | JDK 格式 `user readwrite` / `user readonly` 每行一条 |
| `management.jmx.ssl` | `false` | TLS；true 需 `keyStore`+`keyStorePassword` |
| `management.jmx.keyStore` | 无（ssl 时必填） | 服务端证书库（PKCS12） |
| `management.jmx.keyStoreType` | `"PKCS12"` | keystore 类型 |
| `management.jmx.keyStorePassword` | 必填（ssl=true） | keystore 口令 |
| `management.jmx.keyPassword` | 省略/null/空串/纯空白时回退 `keyStorePassword` | 私钥口令；空串/纯空白也回退；非空口令不 trim；显式错误非空口令仍失败（同 TLS 规则，P0） |
| `management.jmx.trustStore` | 无 | 客户端证书信任库（`clientAuth=need` 必需） |
| `management.jmx.trustStoreType` | `"PKCS12"` | 信任库类型 |
| `management.jmx.trustStorePassword` | 无 | 信任库口令 |
| `management.jmx.clientAuth` | `"none"` | `none` / `need`（`want` 不支持 → 启动失败）；`need` 需 `trustStore` |

> 连接 URL：`service:jmx:rmi://<bind>:<rmiPort>/jndi/rmi://<bind>:<port>/jmxrmi`；MBean 与本地相同（`owc:type=Metrics,port=<httpPort>`）；启用即强制密码/访问文件认证（无匿名）；RMI 注册表本身明文（仅 lookup 桩），生产建议仅回环/防火墙；无热重载。示例见 `conf/examples/server.management-remote.jsonc`。

### 2.8 `accessLog.*`

| 键 | 默认 | 生效 | 管理台 | 说明 |
|---|---|---|---|---|
| `accessLog.enabled` | `true` | 重启 | ✓ | 业务面访问日志（`logs/access.log`） |
| `accessLog.pattern` | `"combined"` | 重启 | ✓ | `combined` / `clf` / 自定义：`%h %l %u %t %r %>s %s %b %D %T %m %U %q %H %{Header}i %{Header}o`；`%r/%U/%q` 记原入口 URI/query |
| `accessLog.dir` | `"logs"` | 重启 | ✓ | 日志目录（相对 OWC_HOME） |
| `accessLog.rotateSizeMb` | `0`（关闭；可选键，模板未包含） | 重启 | — | 按大小轮转阈值（MiB；`0`=关闭、保持现有只追加行为；>0 启用；`<0` 或类型错启动 fail-fast；源码不设上限）；raw 键，`owc check` 不校验 |
| `accessLog.keepFiles` | `5`（可选键，模板未包含） | 重启 | — | 最多保留的历史文件份数（`access.log.1` 最新 … `.N` 最旧）；范围 `0..1000`；`0`=不保留历史、只留当前；`<0`/`>1000` 启动 fail-fast（`AccessLogValve` 内部对 >1000 截断，但 `OwcServer` 先报错）；raw 键，`owc check` 不校验 |

> **按大小轮转（OWC-CONFIG2 D8，opt-in；默认关闭，模板不加键）**：
> - 写一行前判断：当前文件**非空**且 `currentSize + 本行 UTF-8 字节数(含换行) > rotateSizeMb×1024×1024` 时轮转；`access.log` → `.1`、`.1` → `.2` … 最多保留 `keepFiles` 份（超出删最旧）；`keepFiles=0` 时删除旧当前文件、只留当前。
> - **单行超阈值仍完整写入不丢**（该行独占一个文件，下一次写入前再轮转）；**空文件不轮转**；启动后首次写入时若已有文件已超限也会先轮转；大小按 UTF-8 字节统计。
> - **轮转失败仅 WARN 并继续追加到当前文件（不阻断请求）**；轮转与写入同步互斥（单写者）；关闭轮转时行为与旧版一致。
> - 仅在启动时读取（**非热加载**，修改需重启）；`owc check` **不校验**这两个键（以启动校验为准）。启用内置轮转后，**不要再对外部 logrotate 使用会重命名当前文件的策略**（`copytruncate` 可并存但可能重复轮转/丢份，建议二选一）；默认关闭时按既有方式使用外部 logrotate。

### 2.9 `jsp.*`、`jsp.taglib.*` 与 `jsp.el.*`

| 键 | 默认 | 生效 | 管理台 | 说明 |
|---|---|---|---|---|
| `jsp.enabled` | `true` | 重启 | ✓ | false 时不自动注册 `JspServlet`（`*.jsp`/`*.jspx`） |
| `jsp.development` | `false` | 重启 | ✓ | true：JSP 请求时按源 mtime 热编译（不整应用 reload；开发建议开、生产保持 false） |
| `jsp.taglib.enabled` | `true` | 重启 | — | taglib 模式总开关；显式 false 回退 legacy 0.8.x 行为（taglib 指令忽略、未知标签当文本、EL 子集） |
| `jsp.taglib.max-tld-bytes` | `2097152`（2 MiB） | 重启 | — | 单个 TLD 大小上限（超限该 TLD 被拒并 WARN） |
| `jsp.taglib.max-tags` | `2000` | 重启 | — | 单个 TLD 的 tag+function 数上限 |
| `jsp.taglib.max-depth` | `64` | 重启 | — | 标签/`<jsp:include>` 嵌套深度上限（超限翻译期 500） |
| `jsp.taglib.max-body-bytes` | `8388608`（8 MiB） | 重启 | — | `BodyContent` 缓冲上限（超限 500） |
| `jsp.el.max-expression-length` | `4096` | 重启 | — | EL 表达式长度上限（超限翻译期 500） |
| `jsp.el.deferred.enabled` | `true` | 重启 | — | 真 deferred（`ValueExpression`/`MethodExpression`）；false 时 `#{}` 立即求值（需要 VE/ME setter 的标签会 500） |
| `jsp.el.static-access.enabled` | `true` | 重启 | — | EL 静态字段/方法 + page/tag import 访问；false 关闭 `StaticFieldELResolver`/`ImportELResolver` |

> `jsp.el.engine` **已删除**（EL 引擎固定 Expressly 5.0.0；旧配置残留被忽略，不是有效键）。`jsp.taglib.*`/`jsp.el.*` 不在管理台 108 字段 schema（编辑 `server.json` 或 `OWC_*` 覆盖）。

### 2.10 `websocket.*`

| 键 | 默认 | 生效 | 管理台 | 说明 |
|---|---|---|---|---|
| `websocket.idleTimeoutMs` | `60000` | 重启 | ✓ | 默认会话空闲超时（ms；空闲达到阈值即直接 close 1001，**容器不主动发 PING**；任一入站帧刷新空闲计时；`<=0` 禁用；管理台范围 1000..3600000） |
| `websocket.maxMessageSize` | `1048576` | 重启 | ✓ | 单条消息上限（字节；超限 1009 关闭） |

### 2.11 `waf.*`（应用层 WAF）

> 默认关闭。`waf.enabled=false` 且 `waf.response.enabled=false`、`waf.response.csp.enabled=false` 时 WAF 管道不生效（未启用前不装 `WafValve`）；运行期首次启用后 `WafValve` **常驻**，关闭时按 runtime 早退（O(1) 空操作），不摘除阀。**除 `enabled`/`mode` 外启动装配时读取 → 重启生效**；规则/排除/blocklist 内容可 `waf reload`；`waf.enabled`/`waf.mode` 控制面即时。WAF 配置加载异常时启动日志 `WAF init failed (WAF disabled)` 并禁用 WAF（不阻断启动）；请用 `owc check`（W-*）与 `bin/owc-cli waf status` 校验。
> 管理台 schema 覆盖核心 + 部分扩展字段；标“—”的 raw 键需编辑 `server.json`/`OWC_*`（如 `waf.crs.*`、`waf.exclusionsFile`、`waf.block.responseFile`、`waf.log.maxBytes/keepFiles`、`waf.login.accountParams`/`trustedProxies`/`stateMaxKeys`、`waf.login.{ip,account}.{maxDistinct*,distinctWindowSeconds}`、`waf.upload.blockExtensions`/`allowExtensions`、`waf.response.maxBufferedBytes`、`waf.update.{maxPackageBytes,keepVersions,jitterSeconds}`、`waf.autoban.maxKeys`）。`waf.login.{ip,account}.{maxAttempts,windowSeconds,blockSeconds}`（6 键）、`waf.response.{allowedDomains,crs,maxInspectBodyBytes,phishing,scanBudgetMs}`（5 键）、`waf.update.{autoApply,channel,publicKey}`（3 键）自 2026-12-30 起已入 schema（✓）。

**核心**

| 键 | 默认 | 管理台 | 说明 |
|---|---|---|---|
| `waf.enabled` | `false` | ✓（即时） | 总开关；false 不注册 Valve；可控制面即时开关（`state.json` 覆盖） |
| `waf.mode` | `"detect"` | ✓（即时） | `off` / `detect` / `block`；`off`=不检测；可控制面即时切换 |
| `waf.paranoiaLevel` | `1` | ✓ | CRS Paranoia Level 1..4（越界夹到 1..4） |
| `waf.anomalyThreshold` | `5` | ✓ | 入站异常分阈值（`score >= threshold` 或 deny 规则命中 → block 模式阻断；≥1） |
| `waf.failMode` | `"open"` | ✓ | 引擎异常/超预算：`open`=放行；`closed`=拒绝 |
| `waf.rulesDir` | `"conf/waf"` | ✓ | 规则/排除/状态根目录（相对 OWC_HOME；含 `rulesets/`、`custom/`、`exclusions.json`、`state.json`） |
| `waf.ruleset` | `"owc-crs"` | ✓ | 规则包名；内置 `owc-crs`（CRS 4.25.2 + OWC 自研）或 `rulesDir/rulesets/<name>/` 本地覆盖 |
| `waf.exclusionsFile` | 留空=`<rulesDir>/exclusions.json`（随 `rulesDir` 变化） | — | 误报排除/白名单文件（相对 OWC_HOME 或绝对路径） |
| `waf.defaultExclusions` | `true` | ✓ | 内置默认排除（920350 Host 为 IP 字面量 + 内置 allow `^/admin-console/api/`；后者不计入 allow 计数） |
| `waf.maxInspectBodyBytes` | `131072`（128 KiB） | ✓ | 仅检查请求体前 N 字节（`<=0` 回退 131072；上限 10 MiB）；`REQUEST_BODY` 单变量还受 `maxInspectValueChars` 截断 |
| `waf.maxArgs` | `10000` | ✓ | 参数提取上限（`<=0` 回退 10000；GET/POST 各自独立计数；与容器 `maxParameterCount` 默认对齐；超限记 `ARGS-TRUNCATED`） |
| `waf.scanBudgetMs` | `50` | ✓ | 单请求扫描预算（ms；`<=0` 回退 50；超出走 `failMode`） |
| `waf.maxInspectValueChars` | `1024` | ✓ | 单变量值检查上限（字符；`<=0` 回退 1024；上限 1048576；超出截断并记 `ARGS-TRUNCATED`） |
| `waf.ruleSoftTimeoutMs` | `2` | ✓ | 慢规则软时间片（ms；0=关闭；源码钳制 0..10000；管理台范围 0..1000） |
| `waf.block.status` | `403` | ✓ | 拦截状态码（400..599；越界回退 403） |
| `waf.block.responseFile` | `""` | — | 自定义拦截页（HTML，≤64KiB；空=内置最小页；相对 OWC_HOME） |
| `waf.addHeader` | `true` | ✓ | 命中/拦截加 `X-OWC-WAF: detected/blocked` 与 `X-OWC-Request-Id` |

**日志（`waf.log.*`）**

| 键 | 默认 | 管理台 | 说明 |
|---|---|---|---|
| `waf.log.enabled` | `true` | ✓ | 写 `logs/waf.log`（JSONL 事件） |
| `waf.log.file` | `"logs/waf.log"` | ✓ | 事件日志路径（相对 OWC_HOME 或绝对路径） |
| `waf.log.includeQuery` | `false` | ✓ | 显式 opt-in：记录 query（可能含敏感参数） |
| `waf.log.includeBodyBytes` | `0` | ✓ | 显式 opt-in：记录请求体前 N 字节（0=不记；源码仅取 `>=0`、无上限；管理台范围 0..65536） |
| `waf.log.maxBytes` | `10485760`（10 MiB） | — | 日志按大小轮转阈值（`<=0` 回退默认；上限 1 GiB） |
| `waf.log.keepFiles` | `5` | — | 轮转保留份数 `waf.log.1..N`（0=不保留备份；上限 1000） |

**CRS 运行时 TX 限额/开关（`waf.crs.*`；`<=0` 表示不写 TX/不启用该限额；raw 键）**

| 键 | 默认 | 说明 |
|---|---|---|
| `waf.crs.maxNumArgs` | `255` | `tx.max_num_args`（920380 参数个数上限；block 下 >255 参数 → 403） |
| `waf.crs.argNameLength` | `100` | `tx.arg_name_length`（920360；参数名长度上限） |
| `waf.crs.argLength` | `400` | `tx.arg_length`（920370；单值长度上限） |
| `waf.crs.totalArgLength` | `64000` | `tx.total_arg_length` + `ARGS_COMBINED_SIZE`（920390 参数总长上限） |
| `waf.crs.maxFileSize` | `1048576` | `tx.max_file_size`（920400；multipart 整包大小上限） |
| `waf.crs.combinedFileSizes` | `1048576` | `tx.combined_file_sizes`（920410；FILES 合计上限） |
| `waf.crs.validateUtf8Encoding` | `false` | `tx.crs_validate_utf8_encoding`（920250；默认 0 惰性） |
| `waf.crs.xmlAttrInspect` | `true` | XML 变量属性检查（默认开；关闭回落旧行为） |

**登录撞库/暴力破解（`waf.login.*`；默认关闭；管理台 schema 的登录组含 `enabled`/`paths`/`action` + IP/账号阈值 6 键；`accountParams`/`trustedProxies`/`stateMaxKeys` 与 `maxDistinct*`/`distinctWindowSeconds` 仍为 raw 键）**

| 键 | 默认 | 管理台 | 说明 |
|---|---|---|---|
| `waf.login.enabled` | `false` | ✓ | 启用登录防护 |
| `waf.login.paths` | `[]` | ✓ | 登录端点（正则数组，对规范化/解码 path `find`）；可用逗号分隔字符串 |
| `waf.login.accountParams` | `["account","username","loginName","email","mobile"]` | — | 账号字段名（query/form） |
| `waf.login.action` | `"block429"` | ✓ | `block429`（带 Retry-After）/ `block403` / `log`；未知值按 `block429` |
| `waf.login.trustedProxies` | `[]` | — | 受信代理 CIDR（仅其来源才取 X-Forwarded-For；默认 socket 对端） |
| `waf.login.stateMaxKeys` | `100000` | — | 计数状态 LRU 上限（重启清空） |
| `waf.login.ip.maxAttempts` | `20` | ✓ | 每 IP 尝试次数阈值（管理台范围 1..100000） |
| `waf.login.ip.windowSeconds` | `60` | ✓ | 每 IP 窗口（秒；管理台范围 1..86400） |
| `waf.login.ip.blockSeconds` | `300` | ✓ | 每 IP 封禁时长（秒；管理台范围 1..86400） |
| `waf.login.ip.maxDistinctAccounts` | `20` | — | 单 IP 不同账号数（喷洒/撞库） |
| `waf.login.ip.distinctWindowSeconds` | `60` | — | 单 IP 不同账号计数窗口（秒） |
| `waf.login.account.maxAttempts` | `30` | ✓ | 每账号（跨 IP）尝试阈值（管理台范围 1..100000） |
| `waf.login.account.windowSeconds` | `300` | ✓ | 每账号窗口（秒；管理台范围 1..86400） |
| `waf.login.account.blockSeconds` | `900` | ✓ | 每账号封禁时长（秒；管理台范围 1..86400） |
| `waf.login.account.maxDistinctIps` | `10` | — | 单账号不同 IP 数（分布式撞库） |
| `waf.login.account.distinctWindowSeconds` | `300` | — | 单账号不同 IP 计数窗口（秒） |

**上传/木马检测（`waf.upload.*`；默认关闭）**

| 键 | 默认 | 管理台 | 说明 |
|---|---|---|---|
| `waf.upload.enabled` | `false` | ✓ | 启用上传检测 |
| `waf.upload.paths` | `[]` | ✓ | 上传端点（正则数组） |
| `waf.upload.blockExtensions` | 黑名单列表（`.jsp`、`.jspx`、`.jspf`、`.php`、`.php5`、`.phtml`、`.asp`、`.aspx`、`.ashx`、`.asmx`、`.cgi`、`.pl`、`.py`、`.rb`、`.exe`、`.dll`、`.so`、`.sh`、`.bat`、`.cmd`、`.ps1`、`.vbs`、`.jar`、`.war`、`.class`、`.htaccess`） | — | 扩展名黑名单（含双扩展名检查） |
| `waf.upload.allowExtensions` | `[]` | — | 非空=白名单模式 |
| `waf.upload.contentSniff` | `true` | ✓ | 魔数/MIME 不符、图片内嵌脚本检测 |
| `waf.upload.webshellHeuristics` | `true` | ✓ | WebShell 启发式特征检测 |

**规则包自动更新（`waf.update.*`；默认关闭）**

| 键 | 默认 | 管理台 | 说明 |
|---|---|---|---|
| `waf.update.enabled` | `false` | ✓ | 启用更新调度器（需重启装配）；false 时 update API 返回 503 `update_unavailable` |
| `waf.update.channel` | `"lts"` | ✓ | `owasp-crs` feed 通道：`lts`=4.25.x / `latest`（管理台枚举 `lts`/`latest`） |
| `waf.update.feed` | `"owasp-crs"` | ✓ | `owasp-crs`（GitHub 版本检查 + pinned sha 才可应用）或 `url`（manifest+zip，推荐/企业镜像） |
| `waf.update.feedUrl` | `""` | ✓ | `feed=url` 的 manifest URL（https；loopback 可 http） |
| `waf.update.intervalHours` | `24` | ✓ | 调度间隔（小时；源码下限 1、无上限；管理台范围 1..720） |
| `waf.update.autoApply` | `true` | ✓ | true=自检通过后自动切换；false=只下载/校验/自检不切换 |
| `waf.update.verify` | `"sha256"` | ✓ | `sha256` 或 `sha256+ed25519`（Ed25519 detached `.sig`；`publicKey` 为 X.509/SPKI base64/PEM） |
| `waf.update.publicKey` | `""` | ✓ | verify 含 ed25519 时必填（X.509/SPKI base64 或 PEM；非口令） |
| `waf.update.maxPackageBytes` | `10485760` | — | 更新包大小上限（字节；>0） |
| `waf.update.keepVersions` | `3` | — | 保留版本数（>0） |
| `waf.update.jitterSeconds` | `300` | — | 调度抖动（秒；≥0） |

> **已删除键 `waf.update.onFailure`**（OWC-CONFIG2 D2）：更新失败**固定**保留旧版运行时/上一版本（等价 `rollback`），不提供其它失败策略；人工回退用 `bin/owc-cli waf rollback [version]`。旧配置残留该键被静默忽略、不阻断。

**响应侧（`waf.response.*`；默认关闭；可独立于 `waf.enabled`）**

| 键 | 默认 | 管理台 | 说明 |
|---|---|---|---|
| `waf.response.enabled` | `false` | ✓ | 启用响应侧（CRS 950–956 + 钓鱼检测；依赖规则包；`waf.enabled=false` 也可单独生效） |
| `waf.response.crs` | `true` | ✓ | CRS 响应规则（outbound 异常评分 ≥ `waf.anomalyThreshold` → block 模式 403） |
| `waf.response.phishing` | `true` | ✓ | 钓鱼检测（外域 form action / meta refresh / JS 跳转；block 模式 403） |
| `waf.response.allowedDomains` | `[]` | ✓ | 钓鱼检测外域白名单（相等/子域；管理台为字符串列表） |
| `waf.response.maxInspectBodyBytes` | `65536` | ✓ | 响应体检查上限（字节；`<=0` 回退 65536；正数钳制 [1024, 64MiB]；管理台范围 1024..67108864）；gzip/x-gzip 先有界解压再扫描 |
| `waf.response.scanBudgetMs` | `100` | ✓ | 响应侧扫描预算（ms；`<=0` 回退默认；管理台范围 1..10000） |
| `waf.response.maxBufferedBytes` | `max(1MiB, min(2*maxInspectBodyBytes, 64MiB))`（默认 1MiB） | — | `waf.response.enabled` 时 h2 流式响应 WAF 有界缓冲上限；最终钳制到 `[maxInspectBodyBytes, 64MiB]`；系统属性 `owc.waf.response.maxBufferedBytes` 仅在本键缺省时生效 |
| `waf.response.csp.enabled` | `false` | ✓ | 输出 CSP 响应头（可独立于 `waf.enabled`） |
| `waf.response.csp.policy` | `"default-src 'self'"` | ✓ | CSP 策略 |
| `waf.response.csp.reportOnly` | `true` | ✓ | true=`Content-Security-Policy-Report-Only`；false=强制 `Content-Security-Policy` |

**威胁情报 blocklist（`waf.blocklist.*`；默认关闭）**

| 键 | 默认 | 管理台 | 说明 |
|---|---|---|---|
| `waf.blocklist.enabled` | `false` | ✓ | 启用 blocklist（启用后需配置 file；数据改动可 `waf reload`） |
| `waf.blocklist.file` | `"conf/waf/blocklist.json"` | ✓ | JSON 数据文件（缺省/非法只告警，不阻断启动）；格式见 §3.3 与 `conf/waf/README.md` |

**自动封禁（`waf.autoban.*`；默认关闭）**

| 键 | 默认 | 管理台 | 说明 |
|---|---|---|---|
| `waf.autoban.enabled` | `false` | ✓ | 启用自动封禁 |
| `waf.autoban.threshold` | `5` | ✓ | 窗口内阻断级命中 N 次 → 封禁 T 秒 |
| `waf.autoban.windowSeconds` | `60` | ✓ | 窗口（秒） |
| `waf.autoban.banSeconds` | `600` | ✓ | 封禁时长（秒） |
| `waf.autoban.countInDetect` | `false` | ✓ | detect 模式是否也计数（默认只计 block 命中） |
| `waf.autoban.maxKeys` | `50000` | — | 有界 LRU 上限 |

> 指标（`/api/v1/metrics`）：`owc.waf.requests`、`owc.waf.detected`、`owc.waf.blocked`、`owc.waf.errors`、`owc.waf.rules.loaded`、`owc.waf.login.blocked`、`owc.waf.upload.blocked`、`owc.waf.threat.blocked`、`owc.waf.response.blocked`、`owc.waf.args.truncated` 等；Prometheus 端点 `/api/v1/metrics/prometheus` 同口径。

## 3. 非 `server.json` 配置

### 3.1 `conf/mgmt-users`（管理面用户库）

- 格式：每行 `name:roles:pbkdf2$iter$salt$hash`（由 `bin/owc-cli user-add --name <name> --roles viewer|operator|admin` 生成；追加写入；PBKDF2 210k；文件权限 600；token 仅打印一次）。
- 启动时载入（重启生效）；`owc check` M-03 要求文件存在且 600。**不随发行包预置**；`--file` 可指定其它路径。
- 当前无删除/改密命令；可手工编辑（保持格式/权限；建议重跑 `user-add` 与 `owc check`）。

### 3.2 `conf/realm.properties`（容器管理认证 Realm）

- 按需创建（发行包不预置）；Java properties 格式（UTF-8）：`user=password,role1,role2`；明文口令（文件权限 600；生产限制访问）。
- 用于 Servlet `<security-constraint>`/`<login-config>`（BASIC/DIGEST/FORM/CLIENT-CERT）、`request.login()/logout()/authenticate()`；OWC 启动时载入（`PropertiesRealm`）；不存在则受保护资源无法登录（仍 401）。
- 示例：`conf/realm.properties.example`；设计见 `docs/design/security-auth-design.md`。

### 3.3 `conf/waf/*`（规则/排除/blocklist/状态）

详细格式与示例见 **`conf/waf/README.md`** 与 `conf/waf/examples/`；要点：

| 文件 | 说明 |
|---|---|
| `rulesets/<name>/` | 可选本地规则包（覆盖内置 `owc-crs` 或 `waf.ruleset` 指定）；`waf update` 写入 |
| `custom/*.conf` | 可选自定义规则（ModSecurity 子集） |
| `exclusions.json` | 严格 JSON：`version`、`allow`（`path`/`ip`）、`rules`（`ruleIds`/`path`/`arg`/`method`/`reason`/`expires`）；修改后 `waf reload` |
| `blocklist.json` | 严格 JSON：`version`/`source`/`updatedAt`/`ips`/`domains`/`userAgents`/`paths`/`hashes`；修改后 `waf reload` |
| `state.json` | 控制面运行态（`enabled`/`mode`/`ruleset`；600）；覆盖 `server.json` 默认值；`waf reset` 清除；`owc check` W-11 检查其权限（配置了 `waf.*` 时产出；存在时须属主独占 600，否则 WARN） |
| `updater-state.json`、`staging/` | 更新器运行态/暂存；不要手工编辑 |

- `exclusions.json`/`blocklist.json` 是严格 JSON（不能写注释）；`conf/waf/examples/*.jsonc` 为带注释示例。`exclusions.json.bak*` 由管理台保存时生成（回滚用）。
- 权限：`conf/waf/` 建议 700/750（`owc check` W-06 只检查该目录组/其他不可写）；`state.json` 由 OWC 写入时设为 600；`owc check` **W-11** 单独检查 `<rulesDir>/state.json`（存在时组/其他不可访问才 PASS，否则 WARN；未创建即 PASS；仅当配置了 `waf.*` 时产出）；首次创建会收紧目录权限。

### 3.4 TLS keystore、证书与 mTLS/SNI

- keystore：PKCS12（`keytool -genkeypair -storetype PKCS12 ...` 生成）；路径相对 `OWC_HOME` 或绝对路径；口令建议 `${ENV:NAME}`。
- 业务 HTTPS：`connectors[0].tls.*`（默认连接器改为 HTTPS；TLS 1.2/1.3；可选 SNI 多证书/ mTLS）；管理面 HTTPS/mTLS：`management.tls.*`；JMX TLS：`management.jmx.*`。
- SNI：`connectors[0].tls.sni[]`（host 精确优先、最左通配仅一级；未匹配回退默认 keyStore）；非法 host/缺 keyStore/默认口令启动拒绝。
- `owc check` 会校验 keystore/协议/口令/SNI；配置示例见 `conf/examples/server.https.jsonc`、`server.management-remote.jsonc`。

### 3.5 服务托管样例、备份与运行态文件

- `conf/service/systemd/owc.service`（Linux systemd；含 `JAVA_OPTS` 引号、SELinux/路径/`SuccessExitStatus=143` 说明）、`conf/service/launchd/com.openweb.owc.plist`（macOS）、`conf/service/windows/owc-service.xml`（WinSW）。
- `conf/server.json.bak`、`server.json.bak-<时间戳>[-N]`：管理台配置保存/回滚备份（最近 12 份）；`config` 回滚只接受备份名。
- `conf/mgmt-users`、TLS keystore、`realm.properties`：敏感文件（建议 600；备份加密保管）。
- 运行态：`logs/`（`owc.log`、`access.log`、`audit.jsonl`、`waf.log`）、`work/`（`deploy/`、`sessions/`、JSP 编译）、`temp/`、`logs/owc.pid`/`owc.pid.path`。

### 3.6 Docker / Kubernetes

- 镜像/编排的入口与卷参见 `docker/README.md`、`DEPLOYMENT.md`；常用环境变量：`OWC_HOME`（容器内 `/opt/owc`）、`JAVA_OPTS`（如 `-Xms256m -Xmx512m`；容器健康探针另设小堆）、`OWC_JAVA_HOME`（可选外部 JDK；默认内置 runtime）。
- 容器内管理面默认绑定 `127.0.0.1:9080`（仅容器回环）；远程管理需 `management.allowRemote=true` + TLS（或 SSH 隧道/`docker exec`）。
- 容器配置仍通过 `conf/server.json` / 挂载卷 / `OWC_*` 环境变量；`conf/server.reference.jsonc` 与 `CONFIGURATION.md` 随镜像的 `/opt/owc/` 分发。

## 4. JVM 系统属性（`-D`；经 `JAVA_OPTS` / 启动命令设置，不在 `server.json`）

> 这些属性在类初始化/对象构造时读取；修改后重启进程。`owc check` 不覆盖所有系统属性；非法值通常回退默认值（见源码各属性说明）。
> `owc.home`、`owc.baseDir`、`owc.configFile` 由启动器/`Bootstrap` 自动设置（`bin/owc`、`owc-cli`、管理台使用）；不要手工覆盖为不一致路径。

| 属性 | 默认 | 说明 |
|---|---|---|
| `owc.adminConsole.allowedHosts` | 空（仅回环主机） | 逗号分隔精确主机名白名单（追加到 admin-console 允许的 `Host`；自定义域名访问管理台时需设置）；仍要求回环或 HTTPS+token |
| `owc.async.maxThreads` | `64` | `owc-async-N` 有界池最大线程（饱和 → 503 + Retry-After） |
| `owc.async.queueSize` | `256` | async 池队列 |
| `owc.async.timeoutThreads` | `4` | async 超时回调专用执行器 `owc-timeout-N` 线程 |
| `owc.async.timeoutQueueSize` | `1024` | 超时回调队列 |
| `owc.container.unloadDelayMs` | `2000` | `Context.stop()`/卸载等待在途请求上限（ms；`<=0` 同 0） |
| `owc.crossContext` | 未设置（默认允许） | 系统属性/context-param `owc.crossContext=false` 可默认拒绝跨 Context 访问；显式上下文属性优先 |
| `owc.upgrade.maxInboundBytes` | `4194304`（4 MiB） | Upgrade 入站队列上限（`<=0` 不限）；溢出触发 onError |
| `owc.upgrade.maxOutboundBytes` | `4194304`（4 MiB） | Upgrade 出站队列上限（`<=0` 不限） |
| `owc.waf.response.maxBufferedBytes` | 公式默认（1 MiB） | 响应侧 WAF 有界缓冲上限；仅当 `server.json` 未写 `waf.response.maxBufferedBytes`（>0）时生效 |
| `owc.waf.profile` | `false` | 逐规则耗时 profiling（`-Dowc.waf.profile=true`；诊断用，有开销） |
| `owc.leakDetectIntervalMs` | `60000` | 周期泄漏检测间隔（ms；`<=0` 禁用；非法回退默认） |
| `owc.multipart.streaming` | `true` | HTTP/1.1 固定 Content-Length/chunked 的 multipart 真流式；false=整包缓冲 |
| `owc.multipart.maxSpillBytes` | 64 MiB | 单请求 multipart 落盘总配额（`<=0` 不限） |
| `owc.multipart.maxTotalSpillBytes` | 256 MiB | JVM 级跨请求/跨 Context 落盘总量上限（`<=0` 不限） |
| `owc.multipart.tempSweepMaxAgeMinutes` | `60` | `owc_mp_*.tmp` 过期清扫阈值（分钟；`<=0` 禁用） |
| `owc.multipart.maxNestingDepth` | `4` | 嵌套 `multipart/mixed` 最大深度（`<=0` 禁用嵌套） |
| `owc.http2.maxResponseBodyBytes` | 64 MiB | h2 响应体上限（整包/流式/文件体；`<=0` 不限；超限 RST_STREAM） |
| `owc.http2.writeQueueLimitBytes` | 4 MiB | h2 流式响应待发队列上限（`<=0` 不限；应用应分块 flush） |
| `owc.http2.maxOutboundQueueBytes` | 64 MiB | h2 出站帧/每连接共享积压上限（`<=0` 不限） |
| `owc.http2.maxPushStreamsPerConnection` | `32` | 每连接服务端推送流总数上限（`<=0` 不限） |

> 其它诊断/内部属性（`owc.home`、`owc.baseDir`、`owc.configFile`、`owc.server.started/stopped`、`owc.http.*`/`owc.jvm.*`/`owc.waf.*` 指标名等）由运行时设置或仅内部使用，不是用户配置项。`owc.waf.profile` 仅开启 WAF 规则耗时快照；`owc.maxParameterCount` 是 context-param/属性（§6），不是 `-D` 属性。

## 5. 环境变量、`${ENV:NAME}` 与 `OWC_*` 覆盖

### 5.1 运行时环境变量（由启动脚本/CLI/容器使用）

| 变量 | 说明 |
|---|---|
| `OWC_HOME` | 发行目录（默认 `bin/owc` 的上级目录） |
| `OWC_JAVA_HOME` | 指定外部 JDK/JRE 21+（覆盖内置 `runtime/`；其次 `JAVA_HOME`，最后 `PATH` 中 java） |
| `JAVA_OPTS` | 追加 JVM 参数（如 `-Xms256m -Xmx512m -Dowc.async.maxThreads=...`）；含空格赋值在 systemd 中需整体加引号 |
| `OWC_TOKEN` | `owc-cli` 的管理 token（避免每次 `--token`） |
| `OWC_MGMT_URL` | `owc-cli` 管理面 URL（默认 `http://127.0.0.1:9080`） |
| `OWC_SKIP_ADMIN_HINT` | 容器入口提示控制（`1` 关闭首次运行提示） |

> 保留的 `OWC_*`（不参与配置覆盖映射）：`OWC_HOME`、`OWC_JAVA_HOME`、`OWC_MAVEN_HOME`、`OWC_TOKEN`、`OWC_MGMT_URL`、`OWC_SKIP_ADMIN_HINT`、`OWC_CODESIGN_IDENTITY`。

### 5.2 `${ENV:NAME}` 插值

- 任意字符串值可写 `${ENV:NAME}`（如 `"keyStorePassword": "${ENV:OWC_KEYSTORE_PASSWORD}"`）；插值在配置加载时执行，环境变量缺失 → 启动失败（fail-fast）；不用于非字符串（数字/布尔请用 `OWC_*` 覆盖或写字面量）。
- 与 `OWC_*` 顺序：先应用 `OWC_*` 覆盖，再对剩余文本插值；被覆盖掉的占位符不再求值；覆盖后的字符串仍可包含 `${ENV:NAME}`。

### 5.3 `OWC_*` 环境变量覆盖（启动时）

- 规则：仅 `OWC_` 前缀；去前缀后按 `_` 分段；对象键按“忽略大小写+去 `_`/`-`”与现有键最长匹配（`OWC_CONNECTORS_0_PORT`→`connectors[0].port`；`OWC_HOST_AUTO_DEPLOY`→`host.autoDeploy`；`OWC_SERVER_SHUTDOWN_GRACE_PERIOD_SEC`→`server.shutdownGracePeriodSec`；`OWC_WAF_CRS_MAX_NUM_ARGS`→`waf.crs.maxNumArgs`）。
- **只覆盖已存在的标量叶子键**；数组用 0-based 下标且元素必须已存在（不能追加）；目标为对象/数组/null 或未知路径/非法值 → 启动 fail-fast（含变量名，防拼错静默）；嵌套键（`session.jdbc.*`、`management.jmx.*`、`connectors[0].tls.*`）需先按 JSON 结构存在于 `server.json`（可空对象/已有元素）。
- 优先级：`OWC_` > `server.json`；命令行最高；`reload()` 重新套用（进程 env 需重启才变）。
- 例（以下键均存在于模板 `server.json`，可直接覆盖）：`OWC_CONNECTORS_0_PORT=9090`、`OWC_LIMITS_MAX_THREADS=300`、`OWC_HOST_AUTO_DEPLOY=false`、`OWC_HOST_UNPACK_WARS=false`、`OWC_WAF_ENABLED=true`、`OWC_WAF_MODE=block`、`OWC_SESSION_TIMEOUT_MIN=60`。
- **不在模板中的可选键**（如 `host.reloadable`、`management.jmx.*`、`waf.crs.*`、`waf.log.maxBytes`、`waf.login.*` 子对象）须先在 `server.json` 中写出对应键/对象，否则 `OWC_*` 因找不到目标而 fail-fast（`Unrecognized OWC_...`）；例如模板未写 `host.reloadable`，直接设 `OWC_HOST_RELOADABLE=true` 会启动失败。
- **已删除/不支持的键**：`host.appBase` 已删除、模板/参考均无该键，设置 `OWC_HOST_APP_BASE` 会触发 `Unrecognized OWC_*` fail-fast（应用目录固定 `$OWC_HOME/apps`）；`OWC_HOST_APP_BASE` 不会重定位应用目录。
- **`accessLog` 轮转键不在模板**：`OWC_ACCESS_LOG_ROTATE_SIZE_MB`/`OWC_ACCESS_LOG_KEEP_FILES` 需先在 `server.json` 写出 `accessLog.rotateSizeMb`/`accessLog.keepFiles`，否则 fail-fast；`accessLog` 子对象本身在模板中。
- **`OWC_MANAGEMENT_AUTH`**：仅可覆盖为 `token`（trim/忽略大小写）；设为 `none`/`off`/其它值会由启动校验 fail-fast（`owc check` M-02 ERROR），不保留匿名模式。
- **`OWC_HOST_RELOADABLE`**：模板未写 `host.reloadable`，直接覆盖会 fail-fast；需先在 `server.json` 写出该键。

## 6. ServletContext / context-param 与 DefaultServlet 参数

| 参数/属性 | 作用域 | 默认 | 说明 |
|---|---|---|---|
| `owc.maxParameterCount` | web.xml `<context-param>`；等价属性 `com.openweb.owc.servlet.maxParameterCount` | `10000` | 请求参数总数上限（查询串+表单+multipart 文本/文件 part）；`<0` 不限；超限忽略多余参数；程序化 override 优先 |
| `owc.crossContext` | context-param；或属性 `com.openweb.owc.servlet.crossContext`；或系统属性 `-Dowc.crossContext` | 允许（`true`） | 是否允许其它 Context 通过 `getContext` 访问；`false` 拒绝；显式上下文属性优先 |
| `com.openweb.owc.servlet.cacheTtl` | ServletContext 属性 / DefaultServlet init-param `cacheTtl` | `5000`（ms） | 静态资源缓存 TTL（每应用可覆盖；`server.json` 暂无全局键） |
| `com.openweb.owc.servlet.directoryListing` | 属性 / init-param `listings` | `false` | 静态目录列表开关（默认关闭；全局 `server.directoryListing` 键已删除、不读取；`owc check` H-04 恒定 PASS） |
| `com.openweb.owc.servlet.cacheControl` | **仅 ServletContext 属性**（不支持 init-param） | `public, max-age=3600` | 静态资源 `Cache-Control`；显式空串=不发送 |
| `owc.multipart.progressListener` | 请求属性/上下文属性（`MultipartProgressListener.REQUEST_ATTRIBUTE`/`CONTEXT_ATTRIBUTE`） | 无 | 上传进度监听器（应用注册）；不是配置键 |

**DefaultServlet（静态资源 Servlet）参数**（`owc-default` 自动注册，或 web.xml 声明 `com.openweb.owc.servlet.DefaultServlet`；优先级一般为 ServletContext 属性 `com.openweb.owc.servlet.<name>` > init-param > 默认；例外：`listings` 由 init-param `listings` 优先于属性 `directoryListing`，`cacheControl` 仅支持属性；不新增 `server.json` 键）：

| 参数（属性名加 `com.openweb.owc.servlet.` 前缀） | 默认 | 说明 |
|---|---|---|
| `cachingAllowed` / `cacheMaxSize`（KiB）/ `cacheTtl`（ms）/ `cacheObjectMaxSize`（KiB） | `true` / `10240` / `5000` / `512` | 静态资源内存缓存（容量/TTL/单对象上限；对象上限自动钳制） |
| `useSendfile` / `sendfileSize`（KiB） | `true` / `48` | 明文 HTTP/1.1 大文件 `transferTo` 零拷贝；TLS 为 64KiB 分块；`sendfileSize<=0` 禁用 |
| `multirangeMaxBytes`（别名 `multiRangeMaxBytes`） | `8388608`（8 MiB） | 多段 Range 总字节上限；超限忽略 Range → 200 整文件 |
| `listings`（属性 `directoryListing`） | `false` | 目录列表 HTML；init-param `listings` 优先于属性 `directoryListing` |
| `cacheControl` | `public, max-age=3600` | **仅 ServletContext 属性**生效（DefaultServlet 不读取 init-param `cacheControl`）；空串=不发送 |
| `caseCacheTtlMs` | `1000` | 逐目录真实条目名索引缓存 TTL（ms；0=关闭跨请求缓存）；目录 mtime 变化立即失效；有界 256 目录/131072 条目名 |

> JSP/taglib 的 `jsp.*` 与服务端 `server.json` 键已在 §2.9；WAF 的 `waf.*` 在 §2.11。

## 7. 典型配方与示例

| 场景 | 示例文件 | 关键键 |
|---|---|---|
| 开发目录热更新（改 web.xml/class/JSP 不重启） | `conf/examples/server.dev-hot-reload.jsonc` | `host.autoDeploy=true`、`host.reloadable=true`、`host.deployCheckIntervalSec=10`、`jsp.development=true` |
| 诊断模式（DEBUG 日志；错误页仍脱敏） | `bin/owc run --debug` 或 `server.development=true` | `server.development`；等价 `--debug`；`owc check` H-08 WARN；生产保持 false |
| HTTPS / mTLS / SNI | `conf/examples/server.https.jsonc` | `connectors[0].tls.*`（keyStore/protocols/cipherSuites/hsts/trustStore/clientAuth）、`connectors[0].tls.sni[]` |
| 远程管理面 + mTLS + JMX | `conf/examples/server.management-remote.jsonc` | `management.allowRemote=true`、`management.bind=0.0.0.0`、`management.tls.*`、`management.jmx.*` |
| JDBC 会话持久化 | `conf/examples/server.session-jdbc.jsonc` | `session.persistence=jdbc`、`session.jdbc.{url,user,password,table,initSchema}` |
| WAF block + 登录/上传/响应/blocklist/自动封禁 | `conf/examples/server.waf-block.jsonc` | `waf.enabled=true`、`waf.mode=block`、`waf.login.*`、`waf.upload.*`、`waf.response.*`、`waf.blocklist.*`、`waf.autoban.*` |
| 访问日志按大小轮转（可选，默认关闭） | 无（写入 `server.json`） | `accessLog.rotateSizeMb`（MiB；>0 启用）、`accessLog.keepFiles`（0..1000；默认 5） |
| 最小默认 | `conf/server.json` | 仅默认键；`waf.enabled=false`；`management` 仅回环 |
| 单点 WAF 开启/观察 | 无（CLI） | `bin/owc-cli waf enable` → `waf mode detect` → 观察 `logs/waf.log` → `waf mode block` |

**示例：开发目录热更新**（`conf/examples/server.dev-hot-reload.jsonc`）

```json
{
  "host": { "name": "localhost", "autoDeploy": true, "reloadable": true, "deployCheckIntervalSec": 10, "unpackWars": true },
  "jsp": { "enabled": true, "development": true }
}
```

> 诊断模式（`--debug` / `server.development=true`）：启动时把 logback root 级别临时切到 DEBUG（destroy 时恢复；脱敏 converter 仍生效），**错误页仍脱敏、不输出堆栈/详细错误页**；`owc check` H-08 由 ERROR 降为 WARN，`development=true` 不再阻断 check。DEBUG 日志量会上升，生产保持 `false`。

**示例：访问日志按大小轮转（可选；写入 `server.json`）**

```json
{
  "accessLog": { "enabled": true, "pattern": "combined", "dir": "logs", "rotateSizeMb": 100, "keepFiles": 5 }
}
```

> `rotateSizeMb` 单位 MiB（`0`=关闭；`<0` 启动 fail-fast）；`keepFiles` 0..1000（`0`=只留当前；越界启动 fail-fast）；`owc check` 不校验；启用后与外部 logrotate 建议二选一。规则更新失败固定保留旧版 + 人工 `bin/owc-cli waf rollback [version]`（`waf.update.onFailure` 已删除）。

**示例：WAF block（最小）**

```json
{
  "waf": {
    "enabled": true,
    "mode": "block",
    "anomalyThreshold": 5,
    "login": { "enabled": true, "paths": ["/login"] },
    "upload": { "enabled": true, "paths": ["/upload"] },
    "response": { "enabled": true }
  }
}
```

**示例：HTTPS（替换 connectors[0]，最小）**

```json
{
  "connectors": [
    {
      "name": "https", "port": 8443, "bind": "0.0.0.0", "protocol": "HTTP/1.1",
      "tls": {
        "keyStore": "conf/keystore.p12",
        "keyStoreType": "PKCS12",
        "keyStorePassword": "${ENV:OWC_KEYSTORE_PASSWORD}",
        "protocols": ["TLSv1.2", "TLSv1.3"],
        "hsts": true
      }
    }
  ]
}
```

> 注意：`connectors` 只使用 `[0]`；上述 HTTPS 配置会取代默认明文 HTTP 连接器。更多完整片段见 `conf/examples/`。

## 8. 校验、排障与已知边界

### 8.1 校验与排障

- `bin/owc check`（等价 `owc-cli check`）：启动前安全/配置自检；**ERROR 退出码 3**、全部通过（含 WARN）退出码 0；配置 JSON 加载失败仍为 **2**。检查项以 `SecurityChecklist` 为准，共 **46 项**（默认模板含 `waf.*` 段；配置不含 `waf.enabled`/`waf.mode`/`waf.rulesDir` 时不产出 W-01..W-11，为 **35 项**）：
  - **M-01..M-07**（管理面）：绑定回环、认证（**M-02 仅 Bearer token**；`none`/`off`/其它/类型错 ERROR）、mgmt-users 权限、管理面 TLS（**M-04 按真实 `management.tls.keyStore` 非空判定**，删除伪键 `management.tls.enabled`）、其余管理面项、admin-console 暴露面（**M-07 固定读 `<baseDir>/apps`**）。
  - **T-01..T-06**（TLS/SNI）：协议、套件、keystore/口令、私钥权限、证书有效期、HSTS。
  - **H-01..H-10**（头部/主机/错误页）：`limits` 有限值、TRACE、Server 头、**H-04 目录列表恒定 PASS**（DefaultServlet 每应用控制、默认关闭；不提供全局开关）、**H-07 安全响应头恒定 PASS**（容器强制输出、不可关闭，应用可覆盖）、**H-08 WARN**（`development=true` 为诊断模式，不阻断）、**H-09 新增**（`limits.*` + `shutdownGracePeriodSec` 范围）、**H-10 新增**（`server.name`/`host.name`/`engine.defaultHost`）。
  - **S-01..S-06**（会话）：HttpOnly、SameSite（S-02 WARN）、超时有限、**S-04 恒定 PASS**（固定 SecureRandom）、**S-05 新增**（`session.persistence` ∈ memory|file|jdbc；jdbc 需 `session.jdbc.url`）、**S-06 新增**（`timeoutMin`/`cookieName`/`sameSite`/`maxSessionsPerContext`）。
  - **D-01..D-06**（部署/文件）：conf 权限、WAR 展开、web.xml DTD、发行包、WEB-INF 保护、**D-06 新增**（`host.maxEntries`/`maxExtractedBytes` ≥1、`unpackWars` 布尔、`deployCheckIntervalSec` 1..3600）。
  - **W-01..W-11**（WAF；仅配置 `waf.*` 时）：W-06 仅查 `conf/waf/` 目录组/其他不可写；**W-11 新增**（`<rulesDir>/state.json` 存在时组/其他不可访问才 PASS，否则 WARN；未创建即 PASS；与 W-06 互补）。
- **与启动校验一致**（OWC-CONFIG2 P0）：启动期约束由 `owc-core` 的 `StartupConfigValidator` 统一校验，`OwcServer` 与 `owc check` 共用同一实现；H-09/H-10/D-06/S-05/S-06 与启动 fail-fast 规则逐项一致，M-02 与 D1 同一规则。**共享校验器覆盖字段的类型/约束错误转为对应 ERROR（exit 3）**，不再以 “evaluation failed”（exit 2）泛化失败；其它评估异常与配置 JSON 语法/读取失败仍 exit 2。
- **`owc check` 不检查 / 残余不一致**（以启动/构造期校验为准）：`management.jmx.*`、`connectors[0]` TLS/SNI 口令与 keystore 连通性、JDBC 连接/建表探测、`accessLog.rotateSizeMb`/`accessLog.keepFiles` 轮转键、端口占用、系统属性、`server.json` 未列入共享校验器的其它类型/范围。**`mgmt-users` 缺失/权限**：`owc check` M-03 报 ERROR（上线门禁），但**启动不阻断**（管理面加载失败回退空用户库，所有 token 401）——check 可严于启动；先 `bin/owc-cli user-add --name admin --roles admin`。**管理面远程 TLS**：M-04 按真实 `management.tls.keyStore` 非空判定（删除伪键 `management.tls.enabled`），但严重级为 **WARN**——非回环 + `allowRemote=true` 但缺真实 TLS 时 check 仅 WARN（不阻断），启动 `ManagementServer` 仍拒绝（保留的严重级差异；请以启动结果为准）。
- 启动失败：看 `logs/startup-failure.log` → `logs/console.out` → `logs/owc.log`；常见原因：`server.json` JSON 语法错、`${ENV:NAME}` 未设置、`management.auth` 非 `token`、`session.persistence` 非法值或 `jdbc` 缺 `session.jdbc.url`、`session.timeoutMin`/`cookieName`/`sameSite`/`maxSessionsPerContext` 非法、`limits.*`/`server.shutdownGracePeriodSec`/`server.name`/`host.name`/`engine.defaultHost` 越界或不一致、`host.maxEntries`/`maxExtractedBytes` 非法、`host.deployCheckIntervalSec` 越界/类型错、`accessLog.rotateSizeMb`/`keepFiles` 越界、端口占用、TLS/keystore/口令/SNI 错误（**空串/纯空白 `keyPassword` 已回退 `keyStorePassword`；显式错误非空口令仍失败**）、JDBC 连接失败、JMX 必填文件缺失、非回环管理面未允许 TLS。
- WAF 启动：`WAF init failed (WAF disabled)` 表示 WAF 配置异常被禁用；查看 `bin/owc-cli waf status`（含 warnings）与 `logs/waf.log`。规则更新失败固定保留旧版运行时/上一版本；人工回退 `bin/owc-cli waf rollback [version]`。
- 管理台 `/admin-console/`：配置中心（**12 组 / 108 字段** + raw JSON 编辑/回滚）、生效矩阵、WAF/应用状态；保存写备份（`server.json.bak*`/`exclusions.json.bak*`）；仅 WAF enabled/mode 自动热应用。`management.usersFile` 管理台表单保存时校验路径（拒绝空/`..`/相对越出 `OWC_HOME`）。
- 配置修改未生效：`server.json` 需重启；WAF 内容改后需 `waf reload`；目录应用变更需满足 `host.reloadable`/`jsp.development` 条件；同大小且 mtime 未变可能漏检（手工 `owc-cli reload`）。

### 8.2 已知边界 / 保留 / 已删除键

| 项 | 状态/说明 |
|---|---|
| `connectors[1+]` | 不生效（仅 `connectors[0]`） |
| `accessLog.rotateSizeMb`、`accessLog.keepFiles` | **已实现（opt-in，默认关闭）**：模板不含、不在 schema、`owc check` 不校验；启动校验 `rotateSizeMb` 非负整数（`0`=关、`<0` fail-fast，无上限）、`keepFiles` 0..1000（越界 fail-fast；>1000 在 AccessLogValve 内部截断但 OwcServer 先报错）；写前判断、单行超限仍完整写入、空文件不轮转、轮转失败 WARN 并继续追加；**与外部 logrotate 互斥提醒**（建议二选一，copytruncate 并存可能重复轮转/丢份） |
| `monitor.*`（如 `monitor.jmx.*`） | **明确不支持**（已移出 `KNOWN_TOP_KEYS`）：旧配置保留 `monitor` 段时启动仅 WARN `Unknown top-level config key [monitor]` 并忽略（不阻断）；JMX 用 `management.jmx.*`，指标用 `/api/v1/metrics`、Prometheus、JMX |
| `jsp.el.engine` | 已删除（EL 引擎固定 Expressly 5.0.0；旧值被忽略） |
| 已删除键 | `host.appBase`（应用目录固定 `$OWC_HOME/apps`；M-07 固定 `<baseDir>/apps`；程序化 `OwcServerBuilder.deploy(Path)` 仍保留，非 `server.json` 键；`OWC_HOST_APP_BASE` 在无该键时触发 `Unrecognized OWC_*` fail-fast）、`server.securityHeaders`（安全响应头强制输出，应用可覆盖）、`server.directoryListing`（仅 DefaultServlet 每应用 `listings`/上下文属性，默认关闭）、`session.idGenerator`（固定 SecureRandom 16B→base64url）、`waf.update.onFailure`（更新失败固定保留旧版 + 人工 `waf rollback [version]`）。旧配置残留均被静默忽略、不阻断；**运行期行为与删除前一致**（这些键本来就不生效）；check 侧差异：旧 `server.directoryListing=true` 由 H-04 ERROR 变为忽略 + 恒定 PASS，旧 `session.idGenerator=insecure/weak` 由 S-04 ERROR 变为忽略 + 恒定 PASS，`waf.update.onFailure` 无 check 项（见 `security-checklist.md` §10） |
| `session.persistence` 其它值 | `memory`/`file`/`jdbc` 之外的值 → 启动 fail-fast；`jdbc` 缺 `session.jdbc.url` 同样失败；**`owc check` S-05 同样报 ERROR**。JDBC 连接可用性/建表探测仍只在启动侧执行（check 不连库）。`session.timeoutMin`/`cookieName`/`sameSite`/`maxSessionsPerContext` 由 S-06 与启动一致校验 |
| `server.development` / `--debug` | **诊断模式**：启动时把 logback root 级别临时切到 DEBUG（destroy 时恢复；脱敏 converter 仍生效）；**错误页仍脱敏、不输出堆栈/详细错误页**；`owc check` H-08 为 WARN（不再阻断）。DEBUG 日志量上升，生产保持 false |
| `management.auth` | **仅接受 `token`**（trim/忽略大小写）；`none`/`off`/其它/类型错：启动 fail-fast + `owc check` M-02 ERROR；不保留匿名模式（运行期恒要求 Bearer token 或 mTLS 客户端证书） |
| `waf.update.onFailure` | 已删除；更新失败**固定**保留旧运行时/上一版本（等价 rollback），人工回退用 `bin/owc-cli waf rollback [version]`；旧残留被忽略 |
| `waf` 配置解析异常 | 启动日志 WARN 并禁用 WAF（不阻断 OWC 启动）；务必用 `owc check`/`waf status` 验证 |
| 管理台 schema | **12 组 / 108 字段**（即时 2 / 重启 106 / 未接入 0）；16 个新增 schema 字段：`host.unpackWars`、`management.usersFile`、`waf.login.{ip,account}.{maxAttempts,windowSeconds,blockSeconds}`（6）、`waf.response.{allowedDomains,crs,maxInspectBodyBytes,phishing,scanBudgetMs}`（5）、`waf.update.{autoApply,channel,publicKey}`（3）；`host.appBase` 不入 schema；字段默认值与模板一致。其余 raw 键（TLS/SNI、JMX、JDBC、JSP limits、`host.reloadable`/`maxEntries`/`maxExtractedBytes`、`accessLog.rotateSizeMb`/`keepFiles`、WAF CRS/exclusions/upload/autoban 部分键等）需直接编辑 `server.json` 或 `OWC_*` 覆盖 |
| `conf/server.json` 注释 | 不支持；使用 `conf/server.reference.jsonc`/`examples/` 参考；管理台保存会规范化 JSON 并丢注释 |
| `OWC_*` 覆盖 | 只能覆盖已存在标量键；不能新增键/数组元素；未知键 fail-fast。已删键 `OWC_HOST_APP_BASE` fail-fast；`accessLog` 轮转键需先写入 `server.json`；`OWC_MANAGEMENT_AUTH` 仅可设 `token` |
| `-D` 系统属性 | 启动时读取；不在管理台 schema；部分仅诊断/内部使用；非法值通常回退默认（见 §4） |
| WAF 规则/排除数字 | `waf.maxArgs=10000`（与容器 `maxParameterCount` 对齐）；调大容器参数上限时同步调大 `waf.maxArgs` 或设 `failMode=closed` |
| JDBC 驱动 | OWC 不内置；需部署方提供到 `lib/`/classpath；仅 H2 实测，PG/MySQL DDL 按产品名适配未在真实实例验证 |
| 多连接器/多 Host | 不支持（单业务连接器 + 单 Host；`engine.defaultHost == host.name`） |

## 9. 配置变更、文档维护与发布流程（强制）

> 目标：设计/实现变化与发版时，配置参考、示例、模板与发行物保持一致。

### 9.1 单一来源与同步责任

配置事实来源（按优先级）：**代码默认值/校验（`OwcServer`、`StartupConfigValidator`、`SecurityChecklist`、`ConnectorConfig`、`ManagementConfig`、`RemoteJmxConfig`、`WafConfig`、`WafFeatureConfig`、`JspOptions` 等）** → 发行模板 `owc-distribution/src/main/dist/conf/server.json`（当前 102 叶子 = 99 标量 + 3 空数组） → 管理台 schema（`AdminConsoleServlet.buildSchema()`，12 组 / 108 字段：即时 2 / 重启 106 / 未接入 0） → `conf/server.reference.jsonc`（当前 225 叶子）/ `conf/examples/` / `conf/waf/` 示例 → 本文 `docs/deployment/configuration.md`（发行包 `CONFIGURATION.md`）。

**任何新增/删除/改默认值/改生效方式/改校验的配置变更（设计或实现）必须在同一变更中同步：**

1. 代码默认值与校验、相关配置类（`WafConfig`/`WafFeatureConfig`/`ConnectorConfig` 等）与测试；启动期约束变更须同步 `owc-core` 的 `StartupConfigValidator` 与 `SecurityChecklist` 的对应检查项（H-09/H-10/D-06/S-05/S-06/M-02 等），保持 `OwcServer` 与 `owc check` 同源；
2. `owc-distribution/src/main/dist/conf/server.json`（默认键/值变化时）；
3. `conf/server.reference.jsonc`（新键、默认值、示例；保持“与模板同名键=默认值”不变量）；
4. `conf/examples/*.jsonc`、`conf/waf/` 示例（若涉及场景/文件格式）；
5. 管理台 schema（若该键属于 108 字段；同步 `admin-console.html`/smoke 断言/生效方式计数；字段默认值须与模板一致；口令/密钥材料不入 schema）；
6. **本文**（键表、生效方式、示例、边界、系统属性/环境变量等）；
7. `docs/security/security-checklist.md`（检查项 ID/严重级/数量/与启动一致性边界）；
8. `CHANGELOG.md` / `CHANGELOG.md` / `ROADMAP.md`（若涉及发布/行为变化）；破坏性或行为变化同步 `README.md`；
9. 若配置随发行包变化：重建发行物（27 个）并更新 SHA 表（见 `CHANGELOG.md`）。

### 9.2 自动门禁

- 运行 **`python3 scripts/check-config-docs.py`**（或 `make config`）：
  - 校验模板 `conf/server.json` 的所有键均在 `conf/server.reference.jsonc` 与本文中出现，且参考 JSONC 中模板同名键的默认值与模板一致；
  - 校验参考 JSONC、`conf/examples/*.jsonc`、`conf/waf/examples/*.jsonc` 去注释后为合法 JSON，且参考包含必需 raw 键（TLS/SNI、HTTP2、JDBC、JMX、JSP limits、WAF 扩展/CRS、`host.*`、`accessLog.rotateSizeMb`/`keepFiles` 等；已删键不再要求）；
  - 校验管理台 schema 108 字段均被本文覆盖（字段默认值与模板一致）；校验 WAF 文件键/系统属性（21 项）/环境变量清单在本文中；
  - 输出当前口径：模板 102 叶子（99 标量 + 3 空数组）、参考 225 叶子、schema 108 字段，须与本文数字一致；
  - 若本地存在 `dist/owc-<ver>/CONFIGURATION.md`，校验其与本文字节一致，且发行目录含 `conf/server.reference.jsonc`、`conf/README.md`、`conf/examples/`、`conf/waf/README.md`。
- 该门禁接入 `scripts/ci-gates.py`、`Makefile`（`make config`/`make gates`）、`.github/workflows/ci.yml`；**发版前必须通过**。

### 9.3 发布检查单（摘录；完整见 `CHANGELOG.md`）

- [ ] 配置相关代码/模板/参考/示例/本文/管理台 schema 已同步；`make config` / `check-config-docs.py` 通过；
- [ ] 核对 `check-config-docs.py` 报告：模板 102 叶子、参考 225 叶子、schema 108 字段、`owc check` 46 项（无 WAF 段 35 项）与文档口径一致；
- [ ] `check-docs`/`check-module-deps`/`check-version` 通过；`mvn -B -o clean verify` 通过；
- [ ] 构建脚本已把 `docs/deployment/configuration.md` 复制为发行包根 `CONFIGURATION.md`，且 `conf/` 参考/示例随模板进入全部 27 个发行物；
- [ ] 发行冒烟校验 `CONFIGURATION.md`、`conf/server.reference.jsonc`、`conf/README.md`、`conf/examples/`、`conf/waf/README.md` 存在；
- [ ] 更新 `CHANGELOG.md`（配置变化/新键/默认值与行为变化）、`CHANGELOG.md`（§ 当前批次配置口径）、`ROADMAP.md`；
- [ ] 发版说明中注明配置参考版本/路径；如涉及配置破坏性变化，在 `README.md` 增加升级指引。

### 9.4 评审与例外

- 配置键/默认值/生效方式变化必须由评审确认；不允许只改代码不改文档/参考/测试。
- 纯文档澄清（不改键/默认/行为）也需通过 `make config`/`check-docs`。
- 紧急修复若来不及同步全部文档，必须在 `ROADMAP.md` 登记未完成项并在下一补丁前补齐（不得静默忽略）。

### 9.5 配置口径变更记录（OWC-CONFIG2，2026-12-30）

> 设计背景见 `ARCHITECTURE.md`、`docs/design/` 与 `CHANGELOG.md`；本节仅记录当前生效口径。

| 变更 | 当前口径 |
|---|---|
| P0 `keyPassword` | TLS/SNI、`management.tls`、`management.jmx`：`null`/省略/空串/纯空白回退 `keyStorePassword`；非空口令不 trim；显式错误非空口令仍失败；`keyStorePassword` 必填不变 |
| P0 `host.deployCheckIntervalSec` | 缺键默认 10s（`DeployerConfig` 默认 `scanIntervalMs=10000ms`）；显式值 1..3600，越界/类型错启动 fail-fast（不再静默夹取/继承 0.5s）；`owc check` D-06 |
| P0 共享启动校验 + 新检查项 | `owc-core` 新增 `StartupConfigValidator`（`OwcServer` 与 `owc check` 共用）；新增 H-09/H-10/D-06/S-05/S-06/W-11；M-02 收紧为仅 `token`；M-04 改按真实 `management.tls.keyStore`；类型/约束错 → 对应 ERROR（exit 3）；`owc check` 40 → **46 项**（默认模板；无 WAF 段 **35 项**） |
| D1 `management.auth` | 仅 `token`（trim/忽略大小写）；`none`/`off`/其它/类型错：启动 fail-fast + M-02 ERROR；不保留匿名模式 |
| D2 `waf.update.onFailure` | 键已删除；失败固定保留旧版 + 人工 `waf rollback [version]`；旧残留忽略 |
| D3 `server.development` / `--debug` | 诊断模式：启动切 logback root 为 DEBUG（destroy 恢复；脱敏 converter 仍生效）；错误页仍脱敏、不输出堆栈；H-08 ERROR→WARN |
| D4 `server.securityHeaders` | 键已删除；安全响应头强制输出（应用可覆盖）；H-07 恒定 PASS |
| D5 `server.directoryListing` | 全局键已删除；仅 DefaultServlet 每应用 `listings`/上下文属性（默认关闭）；H-04 恒定 PASS |
| D6 `session.idGenerator` | 键已删除；固定 SecureRandom；S-04 恒定 PASS |
| D7 `host.appBase` | 键已删除；应用目录固定 `$OWC_HOME/apps`；M-07 固定 `<baseDir>/apps`；程序化 `OwcServerBuilder.deploy(Path)` 保留；旧 `appBase` 忽略；`OWC_HOST_APP_BASE` fail-fast |
| D8 `accessLog` 轮转 | 新增可选 `accessLog.rotateSizeMb`（默认 0=关；MiB；<0 fail-fast）与 `accessLog.keepFiles`（默认 5；0..1000；越界 fail-fast）；默认关闭行为不变；`owc check` 不校验；模板不加键 |
| D9 `monitor.*` | 明确不支持；移出 `KNOWN_TOP_KEYS`；旧段仅启动 WARN 忽略；监控用 `management.jmx.*` / `/api/v1/metrics` |
| P2 OWC-ADMIN-SCHEMA | 管理台 schema 12 组 **92 → 108 字段**（即时 2 / 重启 106 / 未接入 0）；新增 16 键（`host.unpackWars`、`management.usersFile`、`waf.login.{ip,account}.*` 6、`waf.response.*` 5、`waf.update.{autoApply,channel,publicKey}` 3）；`host.appBase` 不入 schema；`usersFile` 保存路径校验 |

## 10. 参考

- 设计/实现细节：`docs/design/waf-design.md`、`docs/design/security-auth-design.md`、`docs/design/http2-design.md`、`docs/design/multipart-design.md`、`docs/design/jsp-taglib-design.md`、`docs/design/default-servlet-design.md`、`docs/design/directory-deployment-design.md`、`docs/design/admin-console-design.md`。
- 相关手册：`DEPLOYMENT.md`（部署/服务化/备份/排障）、`DEVELOPMENT.md`（开发与门禁）、`README.md`、`CHANGELOG.md`。
- 配置目录：`conf/README.md`、`conf/server.reference.jsonc`、`conf/examples/`、`conf/waf/README.md`、`conf/waf/examples/`、`conf/realm.properties.example`。
- 发行包：根 `CONFIGURATION.md`（本文副本）、`conf/`、`README.md`。
