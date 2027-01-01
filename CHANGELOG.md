# Changelog

本文件记录 OpenWeb Container 公开版本的变更。内部研发历史、阶段证据与发布检查单不随公开仓库提供。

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
