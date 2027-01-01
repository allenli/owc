# 敏感信息脱敏规则

> **作者 / 维护者**：OpenWeb Container Project

> 文档编号：OWC-SEC-003　| 所属阶段：Phase 1　| 状态：已评审基线
> 实现位置：owc-security `SensitiveDataMasker`，作为 Logback Converter（`%mask`）与编程 API 全链路接入

## 1. 规则表

| 类别 | 匹配模式（示例） | 替换 | 适用范围 |
|---|---|---|---|
| 密码类参数 | `password`、`passwd`、`pwd`、`secret`、`credential`、`token`、`access_key`、`apikey`、`api_key` | `***` | 日志消息体（`%mask`）、访问日志查询串、表单/头/JSON 体（当作为日志消息输出时）；**异常栈与 MDC 不在作用域** |
| Authorization 头 | `Authorization`（Basic/Bearer/Digest 全值） | `***` | 运行/访问/审计日志、管理 API 输出 |
| Cookie 中的会话 ID | `JSESSIONID=...`、`Set-Cookie: JSESSIONID=...` | `JSESSIONID=***` | 访问日志、调试日志 |
| 管理 token | Bearer token 值 | `***` | 审计日志参数摘要 |
| 密钥库口令 | 配置项 `keystore.password` 等 | 从不输出 | 配置导出、诊断报告 |
| 银行卡/身份证等模式 | 连续 13–19 位数字（可配置扩展正则） | `****(后4位)` | 应用日志按需开启（默认关闭，避免误伤） |

## 2. 接入点（强制）

1. **运行日志**：logback pattern 使用 `%mask` converter，覆盖全部 appender——**作用域仅日志消息体（`%msg`）**；logback 自动追加的异常栈（ThrowableProxy）与 MDC 字段**未脱敏**（R8-CONT-01 边界：禁止把口令/token 写入异常消息或 MDC）；
2. **访问日志**：查询串经脱敏后再写入；Cookie 头仅记录会话 ID 掩码值（或不记录 Cookie）；
3. **审计日志**：管理 API 参数摘要经脱敏后写入；
4. **管理 API**：配置导出/诊断端点返回前二次脱敏（纵深防御）；
5. **异常消息**：抛给客户端的错误体不含任何请求参数回显；堆栈仅入运行日志（**仅日志消息体经 `%mask`；异常栈文本本身与 MDC 未脱敏——边界，勿把敏感数据放进异常 message/MDC**）。

## 3. 反例与禁止项

- 禁止在日志中打印完整请求头（如需调试，仅允许显式开启且自动脱敏）；
- 禁止将 Exception 的 message 直接回显给客户端（仅通用文案 + requestId）；
- 禁止在审计日志中记录完整请求体（仅参数摘要）；
- 测试代码同样必须遵守（安全测试中校验）。

## 4. 验证方式

- 单元测试：规则表全匹配用例；
- 集成测试：注入含敏感数据的请求，断言运行/访问/审计三类日志输出均不含明文；
- Phase 7 安全测试：对全部日志文件执行敏感数据扫描（模式库扫描脚本入库）。

## 5. 已知边界（0.8.4，R8-CONT-01 复验记录）

- `%mask`（`MaskingMessageConverter`）只对 logback 的**格式化消息体（`%msg`）**调用 `SensitiveDataMasker.maskMessage`；logback 在 pattern 未显式配置 throwable converter 时自动追加的**异常栈（ThrowableProxy）**与 **MDC** 字段原样落盘、不脱敏。
- 因此规范要求：**禁止把口令/token/Authorization 等敏感值写入异常 message、异常 cause 或 MDC**；需要记录时只记录掩码后的摘要。
- 访问日志的 query 脱敏、`%r/%q` 中 query 脱敏、`%{Authorization}i`/Cookie 打码，以及 WAF/审计日志自身的脱敏**独立于 `%mask`**，仍按上述规则生效。
