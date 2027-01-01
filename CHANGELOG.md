# Changelog

本文件记录 OpenWeb Container 公开版本的变更。内部研发历史、阶段证据与发布检查单不随公开仓库提供。

## [0.9.0-r1] - 2027-01-01

安全修订快照（项目版本号保持 `0.9.0`；tag `v0.9.0-r1`）。修复 CodeQL 代码扫描告警与 demo 依赖安全问题。

### 安全修复

- **核心运行时**：`DefaultServlet` 缓存 Range 写入增加严格边界校验并使用 `Math.toIntExact`，消除请求可控 `long → int` 窄化；`ElEvaluator` 整型运算改用 `long` 精确计算，消除 `double → long` 窄化；新增 8 项回归测试。
- **admin-console**：备份恢复路径改为 `toRealPath()` + 同目录校验（阻断目录外符号链接）；keystore 路径增加长度/控制字符校验与真实路径规范化；WAF 排除项正则增加 ReDoS 静态审查（拒绝嵌套量词/超大上界/超长模式，不安全模式不编译、不落盘）。
- **waf-demo / monitoring-demo**：统一 `htmlEscape` 集中转义（`& < > " '`），覆盖 404 回显、contextPath、serverInfo 等；演示端点契约不变。
- **依赖升级**：`springmvc-demo` 升级 Spring Web MVC `6.2.19 → 7.0.12`；`springboot-demo` 升级 Spring Boot `3.5.16 → 4.1.4`（Spring Framework 7.0.12；使用 Boot 4 的 `spring-boot-starter-webmvc`，不内嵌 Tomcat）；修复 GHSA-cqhh-73qg-8434 / GHSA-j9f9-w8pj-32f8 / GHSA-pc63-qcmh-9cmg（CVE-2026-59313 / CVE-2026-47890 / CVE-2026-47884）。

### CodeQL 与依赖告警

- 37 条 CodeQL 告警全部 triage：10 条 main 代码告警已修复关闭；25 条测试代码告警按 `used in tests` 记录 dismiss；2 条管理员配置正则告警按 `won't fix` 记录 dismiss（保留正则语义 + ReDoS 防护）。当前 open = 0。
- Dependabot `spring-webmvc 6.2.19` 3 条 Critical 告警随依赖升级关闭；当前 open = 0。

### 兼容性与边界

- 未采用 Spring 7.1.x / Boot 4.2.x：其 `CharacterEncodingFilter` 依赖 Servlet 6.1 / EE 11 API `setCharacterEncoding(Charset)`，在 OWC（Servlet 6.0）上会 500。Spring Framework 7.0.12 仍按 Servlet 6.1 API 编译，本次仅在 OWC Servlet 6.0 的 demo 路径验证通过；async/functional/带 charset 的 `ResponseEntity` 等可选路径不在验证范围。
- Spring Boot demo 使用 Jackson 3（`tools.jackson.core` 3.1.9）；Spring MVC demo 保持 Jackson 2.18.13。
- 本修订不改变项目版本号（`0.9.0`）；发行资产版本号/文件名仍为 `0.9.0`，发布 tag 为 `v0.9.0-r1`；安装器仍为 ad-hoc/unsigned，Windows MSI/RPM 不在本批资产中；TCK 沿用 0.9.0 自测基线（本次未改变协议/容器规范行为，未重跑 TCK）。
- 公开 CI 4/4 success、CodeQL 分析成功、demo/发行冒烟全部 PASS；25 项发行资产重新构建并通过扫描与 SHA256 校验。

## [0.9.0] - 2027-01-01

首个公开版本，基于 0.9.0 代码基线整理并脱敏。

### 许可与合规

- 项目采用 Apache License 2.0（`LICENSE`），新增 `NOTICE` 与 `THIRD-PARTY-NOTICES.md`。
- 明确区分自研代码、Jakarta 规范接口与第三方组件；第三方组件保留各自许可，不在本项目下重新许可。
- 发行包随附 `LICENSE`、`NOTICE`、`THIRD-PARTY-NOTICES.md`；SBOM 为运行时组件填写 SPDX 许可表达式。
- 演示 WAR 的第三方依赖、容器基础镜像与构建/测试依赖在 `THIRD-PARTY-NOTICES.md` 中登记。

### 容器与协议

- Servlet 6.0 API 实现：请求/响应、Filter/Listener、异步处理、请求分发、会话、错误页。
- 自研 NIO 传输与严格 HTTP/1.1 解析/写回；支持 HTTP/2（h2c、TLS ALPN）与 HTTPS/TLS（含 SNI 多证书）。
- WAR/目录部署、自动部署与热部署、多应用隔离、类加载泄漏检测。
- JSP 子集编译与运行、taglib/TLD、自定义标签、标准动作、tag 文件、EL 5.0（Expressly）。
- WebSocket 2.1 服务端与 RFC 6455 帧处理。

### 管理与安全

- REST 管理面、CLI、JMX、健康检查、访问/审计日志。
- 管理认证与 RBAC、PBKDF2 口令哈希、安全响应头、敏感数据脱敏。
- 可选 WAF：OWASP CRS 4.25.2 规则内容、CRS 兼容引擎、SQLi/XSS 启发式、detect/block、排除与规则更新；默认关闭。
- Docker/K8s 部署清单与多阶段镜像构建文件。

### 发行与工程化

- `tar.gz`/`zip` 发行包、内置 jlink 运行时、Debian/RPM 与 macOS 安装器脚本。
- CycloneDX SBOM、演示 WAR 集、基准/压力/冒烟测试脚本与文档一致性门禁。
- 公开文档子集：架构、设计、协议、部署、安全、性能与兼容矩阵。

### 验证与已知边界

- 单元/集成测试、文档一致性、配置一致性、版本一致性、模块依赖与 Dockerfile 检查均纳入本地门禁。
- TCK 结果为自测，不代表 Eclipse Foundation 官方认证；详细矩阵与已知限制见 `docs/releases/compat-matrix-0.9.0.md`。
- JSP/EL 与部分 Servlet/WebSocket 高级特性为子集实现；尚未覆盖项见兼容矩阵与 `ROADMAP.md`。
- 性能与长稳数据见 `docs/benchmarks/benchmark-report.md`，结果依赖运行环境。

---

*更早的内部版本记录不随公开仓库发布；如需历史审计信息，请联系维护者。*
