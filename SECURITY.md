# SECURITY — 安全架构总览

> **维护者**：OpenWeb Container Project

> 详情：[docs/security/threat-model.md](docs/security/threat-model.md)、[docs/security/security-checklist.md](docs/security/security-checklist.md)、[docs/security/sensitive-data-handling.md](docs/security/sensitive-data-handling.md)

## 漏洞报告

- 请使用本仓库 GitHub 的**私密漏洞报告**渠道（Security → Report a vulnerability / Private vulnerability reporting）提交，**不要**在公开 Issue、PR 或 Discussion 中披露未修复漏洞、利用细节或真实凭据。
- 如果私密入口暂不可用，请在 Issue 中仅说明“希望私下联系安全维护者”，不要包含漏洞细节；维护者会提供私密渠道。
- 报告建议包含：受影响版本/组件、运行环境、最小复现步骤或概念验证、影响评估、可能的修复方向。请使用测试环境与合成数据，不要提交真实生产凭据。
- 维护者会在确认后尽快回复，并在修复可用后按协调披露原则发布安全公告；请给维护者合理的修复窗口。
- **支持版本**：0.9.x 为当前公开版本线；更早版本不承诺安全更新。

## 1. 安全原则

1. **安全默认**：限制、超时、脱敏、最小暴露全部默认开启，无需“加固清单”才安全；
2. **管理面隔离**：独立端口、默认仅 127.0.0.1、强制认证授权审计；
3. **严格解析**：HTTP 歧义即拒绝（走私/分裂防御）；
4. **纵深防御**：解析层 → 规范化层 → 容器层 → 输出层逐层校验；
5. **可核查**：安全配置检查工具（`owc check`）、依赖 CVE 扫描、审计日志完整。

## 2. 威胁防御速查（15 类威胁 → 防御）

| 威胁 | 防御要点 |
|---|---|
| 请求走私/分裂 | TE+CL 冲突 400+断连；仅 CRLF；歧义即断连 |
| 路径穿越/非法编码 | 解码后归一化；拒 `..` 逃逸/反斜杠/空字节（全平台同规则） |
| 恶意头/超大请求 | 头数量/大小/行限制 + 431/414；流式体 + 413 |
| 慢速请求/资源耗尽 | 读写超时、连接限额、有界线程池（满载 503）、会话/WS 队列上限 |
| Session 固定/劫持 | SecureRandom ID、登录轮换、HttpOnly+SameSite=Lax、Secure 随 TLS |
| TLS 配置错误 | 仅 TLS1.2/1.3 + 套件白名单 + `owc check` 校验 |
| 管理接口越权 | 独立端口默认本机、RBAC、限流、强制审计 |
| 应用间泄漏/ClassLoader 泄漏 | WebappClassLoader 隔离 + LeakDetector + 泄漏测试 |
| 敏感信息入日志 | SensitiveDataMasker 全链路（运行/访问/审计日志 + 管理 API 输出） |

## 3. 默认安全配置摘要

管理面 `127.0.0.1:9080` + token（PBKDF2 哈希）；发行包无默认应用；错误页脱敏；`Server: OWC`（无版本）；安全响应头三件套默认输出；目录列表关；TRACE/CONNECT 拒绝；访问日志默认开、审计日志强制开。

## 4. 安全测试

本地隔离环境执行：走私向量语料、穿越矩阵、慢速攻击、越权、脱敏扫描（Phase 7 全量，Phase 3/5 起增量）。发现安全缺陷按保密流程处理。安全公告与依赖升级通道在 Phase 7 建立。

## 5. WAF（Phase 10 P1，可选，默认关闭）

> 设计/实施：docs/design/waf-design.md（OWC-DESIGN-009 §18）。**P1 已实现**（2026-12-25，0.9.0 预览；`waf.enabled` 默认 **false**、`mode` 默认 `detect`）。

- 位置：容器 Engine pipeline 的 `AccessLogValve` 之后（`WafValve`，只读请求）；`waf.enabled=false` 不注册 Valve → 零请求开销；block 403 为容器自有响应（不进应用 error-page；访问日志仍记 403）。
- 规则：**OWASP CRS 4.25.2 规则内容**（仅规则文本/数据，Apache-2.0；included 367）可复现导入 + OWC 自研 `OWC-WAF-*`（SQLi/XSS 启发式、敏感路径、开放重定向）。**零外部实现依赖**（不用 libinjection/RE2J/ClamAV/ModSecurity；引擎/解析/正则执行全 OWC 自研，仅 JDK）。
- 覆盖：SQLi/XSS/RCE/LFI/RFI/扫描器/协议攻击（CRS 请求侧规则）+ 敏感路径/开放重定向；异常评分阈值 5（PL1 默认）；`exclusions.json` / allowlist 治理误报；**默认排除 920350**（Host 为 IP 字面量，按 IP:port 访问场景）。
- 开关/观测：`waf.enabled`/`waf.mode`（`off|detect|block`）、`owc-cli waf …`、`/api/v1/waf/*`、`logs/waf.log`（JSONL，默认不记 query/body）、指标 `owc.waf.*`、`owc check W-01..W-11`（W-11 检查 `conf/waf/state.json` 权限；W-* 仅在配置 `waf.*` 时产出）。
- **P2/P3 已实现（默认关，§18.6）**：`LoginProtector`（撞库/暴力破解/喷洒 → 429+`Retry-After`）、`UploadInspector`（扩展名/文件名校验/魔数/嵌入脚本/webshell 启发式，无外部 AV）、`RuleUpdater`（`feed=url` 规则包 sha256/Ed25519 → 自检 → 原子切换 → 回滚；`owasp-crs` 检查；只更规则不更二进制）、响应侧 CRS 950–956（outbound 异常评分）、CSP（opt-in，默认 report-only）、响应钓鱼检测（外域 form/meta refresh/JS 跳转）、威胁情报 blocklist（IP/域名/UA/路径/哈希 JSON 数据）、自动封禁（窗口内 N 次阻断 → 封 T 秒）。
- **边界**：WAF 是纵深防御，不替代安全编码（参数化查询/输出编码/认证/上传存盘策略）；不拦站外钓鱼、不防 DDoS/L3-L4、不保证 0-day；不承诺完整 CRS 兼容（chain 50 条等 skipped，见设计 §18.3/§18.6.G）；仍待办：chain 规则、`waf.log` 轮转、压缩响应体扫描、威胁情报自动订阅；外部 AV 在当前零外部实现约束下不做。
