# 安全配置检查清单

> **作者 / 维护者**：OpenWeb Container Project

> 文档编号：OWC-SEC-002　| 所属阶段：Phase 1　| 状态：已评审基线（OWC-CONFIG2 口径，2026-12-30）
> 用途：`owc check` 命令与部署评审的**唯一检查依据**。每条含：检查项、安全等级、默认值、违规动作（ERROR=拒绝启动 / WARN=告警）。
>
> **当前口径**：`owc check` 共 **46 项**（M-01..M-07、T-01..T-06、H-01..H-10、S-01..S-06、D-01..D-06、W-01..W-11）；W-01..W-11 仅在配置了 `waf.*`（`waf.enabled`/`waf.mode`/`waf.rulesDir`）时产出，故不含 WAF 段的配置为 **35 项**；发行模板 `conf/server.json` 含 `waf` 段，默认 `46 项`。检查项实现见 `owc-security` 的 `SecurityChecklist`，启动期约束由 `owc-core` 的 `StartupConfigValidator` 共享。

## 1. 管理面

| # | 检查项 | 等级 | 默认 | 违规动作 |
|---|---|---|---|---|
| M-01 | 管理连接器绑定地址为回环地址 | ERROR | 127.0.0.1 | 非回环 → 必须显式 `management.allowRemote=true` + TLS + WARN |
| M-02 | 管理认证已启用（仅 Bearer token） | ERROR | `management.auth="token"` | 仅接受 `token`（trim/忽略大小写）；`none`/`off`/其它值/类型错 → 拒绝启动（与启动 fail-fast 同一规则，不保留匿名模式） |
| M-03 | mgmt-users 文件权限 | ERROR | 属主 600 | 缺失/组/其他可访问 → check ERROR；**启动不阻断**（管理面回退空用户库 → 所有 token 401）——check 是上线门禁，可严于启动 |
| M-04 | 管理面 TLS（远程绑定场景） | WARN | 关闭（本机场景） | 按真实 `management.tls.keyStore` 非空判定（与 `ManagementConfig`/`ManagementServer` 一致）；删除不存在的伪键 `management.tls.enabled`；非回环 + 无 TLS → check WARN（不阻断），启动 `ManagementServer` 仍拒绝（保留的严重级差异，见 §10） |
| M-05 | 审计日志已启用 | ERROR | 开启 | 关闭 → 拒绝启动 |
| M-06 | 管理 API 限流已配置 | WARN | 10 req/s | 关闭 → WARN |
| M-07 | 管理台（admin-console）暴露面（2026-12-25） | WARN | —（提示项，始终 PASS） | 固定检查 `<baseDir>/apps`（`host.appBase` 已删除）是否有 admin-console；若存在且业务连接器非回环 → 说明「默认仅本机（非回环 HTTP → 403）；远程仅 HTTPS + 有效 token（或 SSH 隧道）；不建议作为公网管理入口」 |

## 2. TLS（HTTPS 连接器）

| # | 检查项 | 等级 | 默认 | 违规动作 |
|---|---|---|---|---|
| T-01 | 协议版本仅 TLS1.2/TLS1.3 | ERROR | TLSv1.2,TLSv1.3 | 含 TLSv1.0/1.1 → 拒绝启动 |
| T-02 | 密码套件白名单（无 NULL/EXPORT/匿名/弱 CBC） | ERROR | 未配置时 JDK 默认（仍含 5 个 CBC 兼容套件，建议显式 AEAD-only，见 configuration.md） | 显式配置弱套件 → `owc check` 报 ERROR |
| T-03 | 密钥库文件存在且口令非默认值 | ERROR | 无默认口令 | 使用示例口令 → 拒绝启动 |
| T-04 | 私钥文件权限 | WARN | 600 | 放宽 → WARN |
| T-05 | 证书有效期检查 | WARN | 启动时校验 | 过期/临期(<30d) → WARN |
| T-06 | HSTS 建议开启 | WARN | 关闭 | HTTPS 且未开 → WARN |

## 3. HTTP 业务面

| # | 检查项 | 等级 | 默认 | 违规动作 |
|---|---|---|---|---|
| H-01 | 请求限制参数未放宽默认值 | WARN | 见 http11-compliance 第 5 节 | 放宽任一限制 → WARN（记录理由） |
| H-02 | 头/体读取超时已配置 | ERROR | 20s | 关闭 → 拒绝启动 |
| H-03 | maxConnections/acceptCount/maxThreads 为有限值 | ERROR | 8192/100/128 | 设为无界 → 拒绝启动 |
| H-04 | 目录列表关闭 | ERROR（恒定 PASS） | 关闭（DefaultServlet 每应用 `listings`/上下文属性；默认关闭） | 全局 `server.directoryListing` 键已删除；由 DefaultServlet 每应用控制，不提供全局开启开关；恒定 PASS |
| H-05 | TRACE/CONNECT 拒绝 | WARN | 拒绝 | 开启 → WARN |
| H-06 | Server 头不含版本 | WARN | `OWC` | 开启版本披露 → WARN |
| H-07 | 安全响应头默认输出 | WARN（恒定 PASS） | 三头强制输出（`X-Content-Type-Options`/`X-Frame-Options`/`Referrer-Policy`） | 容器强制输出、不可关闭；应用可 `setHeader` 覆盖；`server.securityHeaders` 已删除；恒定 PASS |
| H-08 | 错误页脱敏（生产 profile） | WARN | 脱敏 | `server.development=true`/`--debug` 为诊断模式（DEBUG 日志；**错误页仍脱敏、不输出堆栈/详细错误页**）→ WARN，不阻断 check/启动；生产建议 false |
| H-09 | 启动期限制/停机范围（OWC-CONFIG2 P0） | ERROR | 默认模板值 | `limits.maxThreads>=1`、`maxConnections>=1`、`maxRequestBodySize>=0`、`maxHeaderSize>=64`、`maxRequestLineSize>=64`、`server.shutdownGracePeriodSec>=0`；越界/类型错 → 拒绝启动（与 `StartupConfigValidator` 同源） |
| H-10 | 服务标识与主机名一致（OWC-CONFIG2 P0） | ERROR | `OpenWeb Container` / `localhost` | `server.name` 1..128 且无控制字符；`host.name`/`engine.defaultHost` 非空且相等（缺失互推）；非法/不一致 → 拒绝启动 |

## 4. 会话

| # | 检查项 | 等级 | 默认 | 违规动作 |
|---|---|---|---|---|
| S-01 | Cookie HttpOnly | ERROR | true | 关闭 → 拒绝启动 |
| S-02 | Cookie SameSite | WARN | Lax | 设为 None 且无 TLS → WARN（不阻断 check/启动；运行期不强制）；`sameSite` 非法值由 S-06/启动拒绝 |
| S-03 | 会话超时有限值 | ERROR | 30 min | 无界 → 拒绝启动 |
| S-04 | 会话 ID 生成器为安全随机源 | ERROR（恒定 PASS） | 固定 SecureRandom（16B→base64url） | `session.idGenerator` 已删除；不提供弱生成器配置；恒定 PASS |
| S-05 | 会话持久化（OWC-CONFIG2 P0） | ERROR | `memory` | `session.persistence` ∈ `memory`/`file`/`jdbc`（trim/忽略大小写）；`jdbc` 时 `session.jdbc.url` 非空；非法/缺失 → 拒绝启动（与启动同源；JDBC 连接探测仍只在启动侧） |
| S-06 | 会话默认值（OWC-CONFIG2 P0） | ERROR | 30 / JSESSIONID / Lax / 10000 | `timeoutMin` 1..1440；`cookieName` 1..128 合法 cookie-name 字符；`sameSite` ∈ `Lax|Strict|None`；`maxSessionsPerContext>=1`；越界/类型错 → 拒绝启动 |

## 5. 部署与文件

| # | 检查项 | 等级 | 默认 | 违规动作 |
|---|---|---|---|---|
| D-01 | conf/ 目录权限 | WARN | 700 | 放宽 → WARN |
| D-02 | WAR 展开校验（zip 炸弹/穿越） | ERROR | 强制校验 | 关闭 → 拒绝启动 |
| D-03 | web.xml 解析禁 DTD/外部实体 | ERROR | 强制 | 开启 → 拒绝启动 |
| D-04 | 发行包不含默认应用 | ERROR | 无 | 含 examples → 拒绝发布 |
| D-05 | WEB-INF/META-INF 访问保护大小写不敏感匹配（防大小写变体绕过，Windows/macOS） | ERROR | 强制 | 关闭 → 拒绝启动 |
| D-06 | host 扩展约束（OWC-CONFIG2 P0） | ERROR | `maxEntries=200000`、`maxExtractedBytes=1GiB`、`unpackWars=true`、`deployCheckIntervalSec=10` | `host.maxEntries>=1`（存在时）、`maxExtractedBytes>=1`（存在时）、`unpackWars` 布尔（存在时）、`deployCheckIntervalSec` 1..3600（存在时）；越界/类型错 → 拒绝启动 |

## 6. 日志

| # | 检查项 | 等级 | 默认 | 违规动作 |
|---|---|---|---|---|
| L-01 | 日志脱敏过滤器启用 | ERROR | 启用 | 关闭 → 拒绝启动 |
| L-02 | 访问日志含请求时间/来源/结果 | WARN | CLF 默认 | 关闭访问日志 → WARN |
| L-03 | 日志轮转策略配置 | WARN | 访问日志默认关闭轮转；WAF 日志默认 10MiB×5 | 访问日志可选 `accessLog.rotateSizeMb`/`keepFiles`（默认 0=关；**`owc check` 不校验这两个键**，启动校验为准；非热加载）；`owc check` 不产出 L-* 项 |

## 7. 执行方式

`owc check`（或 `owc-cli check`）加载 server.json 与运行环境，逐条执行上表：任何 ERROR → 退出码 3（阻断）并输出整改建议；WARN → 汇总报告；全部通过（含 WARN）→ 退出码 0；**配置 JSON 加载失败 → 退出码 2**。CI 中对发行包配置执行 `owc check`，ERROR 阻断发布。本表随实现同步修订（修订需评审）。

**退出码变化（OWC-CONFIG2 P0）**：此前“check 通过但启动失败”的配置，现在由新增/收紧项在 `owc check` 报 ERROR（exit 0 → 3）：非法 `session.persistence`、`jdbc` 缺 `session.jdbc.url`、`host.maxEntries`/`maxExtractedBytes < 1`、`limits.*`/`shutdownGracePeriodSec` 越界、`server.name` 非法、`host.name`/`engine.defaultHost` 不一致、`deployCheckIntervalSec` 越界、`management.auth` 非 `token`；共享校验器覆盖字段的类型错误也从 exit 2（evaluation failed）转为明确 ERROR（exit 3）。D3 已实施：`server.development=true` 的配置 H-08 由 ERROR→WARN，check 由 exit 3→0。M-04 改用真实 `keyStore` 后，用伪 `tls.enabled=true` 的远程管理配置由 PASS→未通过（WARN）。

## 8. 实现状态（当前）

- 已实现并由 `owc check` / `SecurityChecklist.evaluate(ConfigNode root, Path baseDir)` 执行：**M-01…M-07**（M-02 仅 Bearer token；M-03 检查 mgmt-users 文件权限；M-04 按真实 `management.tls.keyStore` 非空判定；M-07 固定 `<baseDir>/apps`）、**T-01…T-06**（TLS 项仅在 `connectors[].tls` 存在时评估；无 TLS 时 6 项以跳过 PASS 输出）、**H-01…H-10**（H-04/H-07 恒定 PASS；H-08 WARN 诊断模式；H-09/H-10 新增）、**S-01…S-06**（S-04 恒定 PASS；S-05/S-06 新增）、**D-01…D-06**、**W-01…W-11**（仅配置 `waf.*` 时）。
- 未纳入当前 `SecurityChecklist`：**L-01…L-03**（日志项）——日志脱敏/访问日志/WAF 日志轮转由实现与配置文档覆盖；访问日志可选轮转（`accessLog.rotateSizeMb`/`keepFiles`）由启动校验，不在 `owc check`。
- `owc check` 退出码：`0` 无 ERROR（允许 WARN）；`3` 存在 ERROR（阻断）；`2` 配置 JSON 加载失败/用法错误/其它评估异常（参见 `SecurityCheckCommand`）。
- **与启动校验一致/残余不一致**：`OwcServer` 与 `SecurityChecklist` 共用 `StartupConfigValidator`，H-09/H-10/D-06/S-05/S-06 与启动 fail-fast 规则逐项一致；M-02 与 D1 同一规则；共享校验器覆盖字段的类型/约束错误转为对应 ERROR（exit 3）。**仍只在启动/构造期校验、check 不覆盖**：`management.jmx.*`、`connectors[0]` TLS/SNI 口令与 keystore 连通性、JDBC 连接/建表探测、`accessLog` 轮转键、端口占用、系统属性、其余未列入共享校验器的类型/范围。**check 可严于启动**：M-03（`mgmt-users` 缺失/权限）check ERROR 而启动不阻断（回退空用户库 → 401）。**M-04 严重级差异（保留）**：非回环 + `allowRemote=true` 但缺真实 TLS 时 check 仅 WARN（不阻断），启动 `ManagementServer` 仍拒绝。**W-06 与 W-11 分工**：W-06 仅查 `conf/waf/` 目录组/其他不可写；W-11 单独查 `<rulesDir>/state.json` 权限（存在时组/其他不可访问才 PASS；否则 WARN；未创建即 PASS）。
- 其他边界：T-05 证书有效期仅对可加载的 keystore 生效；D-04/D-05 为静态项（以「发行包不含默认应用」与部署器/容器既有 WEB-INF/META-INF 保护为据）。

## 9. WAF（Phase 10 P1，`owc check` W-01..W-11；**仅当 server.json 配置了 `waf.*` 时评估**）

> 为保持默认配置（无 waf 段）与 0.9.x 行为一致，未配置 waf（`waf.enabled`/`waf.mode`/`waf.rulesDir` 均不存在）时不产出 W-* 项（此时总项数为 **35**）；`owc-distribution` 的 server.json 模板含 `waf` 段（`enabled=false`、`mode=detect`），故发行包 `owc check` 为 **46 项**并如实提示 W-01/W-02/W-04/W-07/W-08 等。实现：`SecurityChecklist.checkWaf`；设计见 waf-design.md §11.3/§18。

| # | 检查项 | 等级 | 默认 | 违规动作 |
|---|---|---|---|---|
| W-01 | WAF 已启用（`waf.enabled`） | WARN | false | 未启用 → 告警（生产建议启用） |
| W-02 | WAF 处于 `block` 模式 | WARN | detect | 非 block → 告警（建议先 detect 观测再切 block） |
| W-03 | WAF 规则目录可读 / 规则包可用 | WARN | 缺省用内置 `owc-crs` | 目录不可读 → 告警 |
| W-04 | WAF 规则自动更新/校验 | WARN | false | 未启用/校验配置不完整（verify 含 sha256；ed25519 需 publicKey）→ 告警 |
| W-05 | `waf.failMode=closed`（可选） | WARN | open | 非 closed → 告警（open 保可用性；高安全场景可设 closed） |
| W-06 | WAF 规则目录权限（组/其他不可写） | ERROR | 700/750 | 可写 → 阻断（可能被篡改）；仅检查 `conf/waf/` 目录，不检查 `state.json` |
| W-07 | 登录撞库/暴力破解防护 | WARN | false | 未启用或未配置 `waf.login.paths` → 告警 |
| W-08 | 上传/木马检测 | WARN | false | 未启用或未配置 `waf.upload.paths` → 告警 |
| W-09 | exclusions 未过宽（文件 ≤256KiB；人工复核） | WARN | 无 | 过大/不可读 → 告警 |
| W-10 | 检查上限合理（body/预算/参数数/单值/软时间片） | WARN | 131072 / 50 / 10000 / 1024 / 2 | 超出建议范围（body 1KiB–1MiB / 预算 1–200ms / 参数 1–10000 / 单值 64–1048576 / 软时间片 0–1000）→ 告警 |
| W-11 | WAF 控制面状态文件权限（OWC-CONFIG2 P0） | WARN | 未创建（PASS） | `<rulesDir>/state.json` 存在时属主独占（600）才 PASS；组/其他可访问 → WARN（与 W-06 互补；写文件时已设 600，新装通过；仅配置 `waf.*` 时产出） |

> 注：W-04/W-07/W-08 在 P2/P3 已落地后按实际配置判定（`waf.update.enabled`+verify、`waf.login.enabled`+paths、`waf.upload.enabled`+paths）。P3 的响应侧/CSP/威胁情报/自动封禁未单独设 W 项（见设计 §18.6）。

## 10. OWC-CONFIG2 变更（2026-12-30）

> 设计记录见 config-key-consolidation-design-2026-12-30.md（历史记录，不改写）；配置口径见 [configuration.md](../deployment/configuration.md) §9.5，升级指引见 upgrade-guide.md。

- **检查项 40 → 46**（默认模板含 WAF；无 WAF 段 35）：新增 H-09（启动期限制/停机范围）、H-10（服务标识与主机名一致）、D-06（host 扩展约束）、S-05（会话持久化）、S-06（会话默认值）、W-11（state.json 权限）。
- **收紧/修正**：M-02 仅接受 `management.auth=token`（`none`/`off`/其它/类型错 → ERROR）；M-04 改按真实 `management.tls.keyStore` 非空判定，删除伪键 `management.tls.enabled`；H-08 由 ERROR 降为 WARN（`server.development`/`--debug` 为诊断模式：DEBUG 日志；错误页仍脱敏）。
- **删键后的恒定校验**：H-04（目录列表，由 DefaultServlet 每应用控制）、H-07（安全响应头强制输出）、S-04（固定 SecureRandom）均为恒定 PASS；`server.directoryListing`/`server.securityHeaders`/`session.idGenerator` 已删除，旧残留忽略。
- **保留边界**：`host.appBase` 已删除（M-07 固定 `<baseDir>/apps`；应用目录固定 `$OWC_HOME/apps`）；`monitor.*` 不支持（旧段仅启动 WARN 忽略）；`waf.update.onFailure` 已删除（失败固定保留旧版 + 人工 `waf rollback`）；`mgmt-users` 缺失启动不阻断；`accessLog` 轮转键不在 check；W-11 只管 `state.json`、W-06 只管目录。
- **相关源码**：`owc-core/.../StartupConfigValidator.java`、`owc-security/.../SecurityChecklist.java`、`owc-cli/.../SecurityCheckCommand.java`、`owc-bootstrap/.../OwcServer.java`。

---

## 11. R7 安全复核提示（2026-12-27，0.8.6/R7；R7-D 已完成）

- **行为变化（升级须核对）**：JASPIC SAM 每 `ServerAuthContext` 只初始化一次、每上下文独立 module；`registerSession` 轮换会话 ID；JASPIC deny-all → **403**；include 响应隔离（include 目标不能改外层状态/头/Cookie/重定向/错误/reset/buffer）；DD 遗留无前导 `/` pattern 与 `@ServletSecurity` 比较前归一化（DD 同 pattern 压制注解角色并集，收紧）；`PushBuilder` 不复制未认证 `Authorization`；WS 鉴权失败兜底 **403**、wss SNI、分片非法 UTF-8 → **1007**；`getRequestedSessionId()` 显式 invalidate 后保留原请求 ID；async/JASPIC/WS 鉴权在 webapp CL 下运行。详见 upgrade-guide §16.5、[compat-matrix §18](../releases/compat-matrix-0.9.0.md)、R7 总报告。
- **仍携带边界**：WS 客户端重定向跨源重放 Authorization/Cookie + wss→ws 降级（U-01 未修）；WS 握手读超时/`asyncSendTimeout`/客户端 `getOpenSessions`/注解校验/Configurator/AsyncRemote/heartbeat；JASPIC parity/持久化/async-error wrapper；`WsClientContainer` 单例线程/关闭；`AuthConfigFactory` 注册清理；R6-B 残余（WS 方案 A 不覆盖 Filter/WAF/AccessLog/Listener、JASPIC 握手 fail-closed 403、CLIENT-CERT/DIGEST 未动态测等）；EL 受信模板模型/`static-access=false` 非沙箱；Auth `TCK-PARTIAL` 36/36 子集。完整清单见 R7 总报告 §6。
- **门禁**：`mvn -o clean verify` **1776 / 305 / 0 fail / 0 error / 2 skipped**；`check-docs` **165 篇 ALL PASS**；`check-tck` 最终门禁见 `R7 最终门禁（check-tck 10/10；check-version 20/2；ci-gates 4/1）`。R7 未重跑性能基准；**R7-D 已完成**：全轨 TCK **4/4 PASS**（Servlet 1689/1689、Pages 708/708、WebSocket 737/737、Authentication 36/36 `TCK-PARTIAL`）、EL 5.0 实现级 **350/350**、6 冒烟全部 PASS；CVE：R7 未新增运行时依赖；R7 已复扫 OSV：45 unique / 0 findings / 0 errors / scanComplete=true（raw 已回写）；R7 代码提交 A1 `34ab520` + A2 `852b01e`（当前）；R7 最终 dist/SHA 见 `dist/*/SHA256SUMS` / `dist/*/SHA256SUMS`；annotated tag `v0.8.6-r7`。
