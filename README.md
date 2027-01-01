# OpenWeb Container (OWC)

[![Java 21](https://img.shields.io/badge/Java-21-orange.svg)](https://adoptium.net/temurin/releases/?version=21)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![CI](https://github.com/allenli/owc/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/allenli/owc/actions/workflows/ci.yml)

> OpenWeb Container (OWC) 0.9.0 —— 自主研发的 Java Web 容器与应用运行中间件。
> 仓库：<https://github.com/allenli/owc> · 默认分支 `main` · 克隆：`git clone https://github.com/allenli/owc.git`
>
> **安全修订 `v0.9.0-r1`（2027-01-01）**：修复 CodeQL 告警并升级 Spring 演示依赖（Spring Web MVC 7.0.12 / Spring Boot 4.1.4，修复 3 条 Critical GHSA）；版本号保持 `0.9.0`。详见 [CHANGELOG](CHANGELOG.md) 与 [Security Refresh 1](https://github.com/allenli/owc/releases/tag/v0.9.0-r1)。

OWC 面向 Jakarta Servlet 6.0 生态，使用 JDK 21 和自研 NIO 网络栈实现，不依赖、不包装 Tomcat。它提供独立运行、WAR 部署、HTTP/1.1 与 HTTP/2、TLS、会话、JSP、WebSocket、管理面/CLI 与可选的 WAF（基于 OWASP CRS 规则内容）。本项目适合用于学习 Web 容器实现、构建轻量 Java Web 运行环境，以及作为进一步定制的底座。

## 核心能力

- **独立运行与生命周期管理**：`bin/owc` 提供 `run` / `start` / `stop` / `restart` / `status` / `check` / `version` / `runtime`；支持启动自检、优雅关闭与 PID 管理。
- **网络与协议**：自研 NIO 传输、严格 HTTP/1.1 解析与写回；支持 HTTP/2（h2c 与 TLS ALPN）、HTTPS/TLS（含 SNI 多证书）。
- **Servlet 容器**：Servlet 6.0 API 实现、Filter/Listener、异步处理、请求分发、错误页、会话管理、WebSocket 2.1 服务端。
- **应用部署**：WAR 与解压目录部署、自动部署/热部署、卸载、多应用隔离、类加载泄漏检测。
- **JSP**：自研 JSP 编译器（基于 JDK `javax.tools.JavaCompiler`），支持 JSP 子集、taglib/TLD、自定义标签、标准动作、tag 文件与 EL 5.0（Expressly）。
- **管理与安全**：REST 管理面、CLI、JMX、健康检查、访问日志、审计日志、管理认证/RBAC、安全头、敏感数据脱敏、PBKDF2 口令哈希。
- **Web 应用防火墙（可选）**：OWASP CRS 4.25.2 规则内容 + 自研 CRS 兼容引擎 + 自研 SQLi/XSS 启发式；支持 detect/block、排除规则、撞库/上传检测、响应对抗与规则更新。**`waf.enabled` 默认 false**。
- **发行与工程化**：`tar.gz`/`zip` 发行包、内置 jlink 运行时、Debian/RPM 与 macOS 安装器脚本、Docker/K8s 清单、CycloneDX SBOM、演示 WAR 集、基准与压力测试脚本。

## 架构与模块

分层：`owc-core`（基础）→ `owc-network` / `owc-http` / `owc-connector`（传输与协议）→ `owc-container` / `owc-servlet`（容器与 Servlet）→ `owc-deployer` / `owc-jsp` / `owc-websocket` / `owc-security` / `owc-monitor` / `owc-management` / `owc-cli` / `owc-bootstrap`（部署、运行与运维）。模块依赖为无环 DAG。

- [ARCHITECTURE.md](ARCHITECTURE.md)：总体架构、请求生命周期与关键设计。
- [MODULES.md](MODULES.md)：模块职责与关键组件。
- [docs/architecture/technical-architecture.md](docs/architecture/technical-architecture.md)：详细技术架构。
- [docs/architecture/module-dependencies.md](docs/architecture/module-dependencies.md)：模块依赖白名单。

## 构建与测试

**要求**：JDK 21、Maven 3.9+、Python 3（构建与检查脚本）；Docker 仅在使用容器功能时需要。

```bash
git clone https://github.com/allenli/owc.git
cd owc
source scripts/setup-env.sh          # 定位 JDK 21 / Maven；也可直接设置 JAVA_HOME

mvn -B clean verify                  # 构建 + 单元/集成测试 + enforcer / dependency-check
```

按需构建演示 WAR、内置运行时与发行包：

```bash
python3 scripts/build-demo-wars.py
python3 scripts/build-runtime.py
python3 scripts/build-distribution.py --no-build
```

产物位于 `dist/owc-0.9.0/`，以及对应的 `tar.gz`/`zip` 与 `SHA256SUMS`。发行包内置 `runtime/`（当前构建平台的精简 Java 21 运行时）；跨平台请在该平台重新构建，或使用 `--no-runtime` 配合外部 Java 21。详细步骤见 [DEPLOYMENT.md](DEPLOYMENT.md)。

本地基础门禁：

```bash
python3 scripts/check-docs.py
python3 scripts/check-config-docs.py
python3 scripts/check-version.py
python3 scripts/check-module-deps.py
python3 scripts/check-dockerfile.py
# 或：make gates
```

## 快速体验

解压发行包后，以下命令可完成最小闭环（详见 [DEPLOYMENT.md](DEPLOYMENT.md) 与 [docs/deployment/configuration.md](docs/deployment/configuration.md)）：

```bash
cd dist/owc-0.9.0
bin/owc-cli user-add --name admin --roles admin   # 生成一次性管理 token，写入 conf/mgmt-users (600)
bin/owc check                                     # 安全/配置自检，exit 0 通过
bin/owc start
curl -s http://127.0.0.1:8080/                    # 默认 ROOT 门户
curl -s http://127.0.0.1:9080/api/v1/health       # 管理面健康检查
bin/owc stop
```

默认配置：业务 HTTP `8080`、管理面 `127.0.0.1:9080`（仅回环）、访问日志开启、自动部署开启。生产使用前请阅读 [SECURITY.md](SECURITY.md) 与安全清单，并通过 `bin/owc check`。

## 演示应用

`owc-demos/` 提供独立演示 WAR：`root-demo`（默认 ROOT 门户）、`servlet-demo`、`jsp-demo`、`struts2-demo`、`springmvc-demo`、`springboot-demo`、`monitoring-demo`（JavaMelody 外部演示）、`waf-demo`、`admin-console`。构建命令：

```bash
python3 scripts/build-demo-wars.py
```

演示 WAR 自带的第三方依赖及其许可见 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)。

## 文档导航

| 文档 | 内容 |
|---|---|
| [DEPLOYMENT.md](DEPLOYMENT.md) | 构建、发行、部署、容器与安全基线 |
| [DEVELOPMENT.md](DEVELOPMENT.md) | 开发环境、构建测试、门禁与提交流程 |
| [API.md](API.md) | 核心接口与管理 API 索引 |
| [DESIGN.md](DESIGN.md) | 设计原则与模式 |
| [ROADMAP.md](ROADMAP.md) | 路线图与当前边界 |
| [PERFORMANCE.md](PERFORMANCE.md) | 性能策略与基准方法 |
| [SECURITY.md](SECURITY.md) | 安全架构、默认安全与漏洞处理原则 |
| [docs/security/threat-model.md](docs/security/threat-model.md) | 威胁模型 |
| [docs/security/security-checklist.md](docs/security/security-checklist.md) | 安全配置检查清单 |
| [docs/security/sensitive-data-handling.md](docs/security/sensitive-data-handling.md) | 敏感数据处理 |
| [docs/deployment/configuration.md](docs/deployment/configuration.md) | 全量配置参考 |
| DEPLOYMENT.md | Docker / K8s 部署说明 |
| [docs/protocol/http11-compliance.md](docs/protocol/http11-compliance.md) | HTTP/1.1 行为说明 |
| [docs/protocol/websocket-protocol.md](docs/protocol/websocket-protocol.md) | WebSocket 协议说明 |
| [docs/releases/compat-matrix-0.9.0.md](docs/releases/compat-matrix-0.9.0.md) | 兼容矩阵与已知边界 |
| [docs/benchmarks/benchmark-report.md](docs/benchmarks/benchmark-report.md) | 基准与长稳数据 |
| [docs/design/technology-selection.md](docs/design/technology-selection.md) | 技术选型、第三方依赖与许可证策略 |
| [docs/design/lifecycle.md](docs/design/lifecycle.md) | 生命周期与组件模型 |
| [docs/design/developer-experience.md](docs/design/developer-experience.md) | 开发体验与部署便利性设计 |
| [CHANGELOG.md](CHANGELOG.md) | 公开版本变更记录 |
| [AUTHORS.md](AUTHORS.md) | 作者与维护者 |
| [CONTRIBUTING.md](CONTRIBUTING.md) | 贡献流程、提交约定与许可证说明 |
| [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md) | 社区行为准则 |

## 验证与边界

- **TCK 自测**：项目使用公开的 Jakarta TCK 工件进行自测，并记录于 [docs/releases/compat-matrix-0.9.0.md](docs/releases/compat-matrix-0.9.0.md) 与设计文档。**自测不等于 Eclipse Foundation 官方认证，也不表示所有规范细节均已实现**；请以兼容矩阵和已知边界为准。
- **非目标/边界**：JSP/EL 为子集实现；部分 Servlet/WebSocket 高级特性、TCK 排除项与尚未实现的运维能力见兼容矩阵与 [ROADMAP.md](ROADMAP.md)。WAF 为可选功能，默认关闭；启用前请用自身业务流量验证误报。
- **性能数据**：见 [PERFORMANCE.md](PERFORMANCE.md) 与 [docs/benchmarks/benchmark-report.md](docs/benchmarks/benchmark-report.md)。数据依赖硬件、JDK、配置与负载，不构成对其他环境的承诺。

## 许可证与第三方声明

本项目采用 [Apache License 2.0](LICENSE) 许可；版权与归属声明见 [NOTICE](NOTICE)。第三方组件、规则数据与演示依赖的许可及署名见 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)。`LICENSE` 仅覆盖 OpenWeb Container Project 的原创内容，不改变第三方组件、规范接口或规则数据的原始许可。

第三方声明与 SBOM 会随发行包提供；发布前应核对实际打包的依赖版本。

## 安全与反馈

- 安全问题请优先通过 [SECURITY.md](SECURITY.md) 描述的保密渠道联系维护者，不要在公开 Issue 中披露未修复漏洞。
- 功能问题与改进建议：使用仓库 Issues / Pull Requests。参与贡献前请阅读 [CONTRIBUTING.md](CONTRIBUTING.md)、[CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md) 与 [DEVELOPMENT.md](DEVELOPMENT.md)，并运行本地门禁。
- 项目当前由 OpenWeb Container Project 维护。
