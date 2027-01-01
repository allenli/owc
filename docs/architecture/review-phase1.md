# OWC Phase 1 架构评审报告

> **作者 / 维护者**：OpenWeb Container Project

> 文档编号：OWC-ARCH-006　| 日期：2026-12-23　| 状态：提交评审，等待确认

## 1. 执行摘要

Phase 1（总体架构设计）已按总控指令完成：完成 Apache Tomcat 核心架构分析与功能对应关系梳理，形成 OWC 自主研发架构（19 模块无环依赖、12 阶段请求生命周期、12 态生命周期状态机、14 个模块的核心接口签名），完成技术选型（含全部第三方依赖的用途/版本/许可证/风险登记）、技术风险分析（12 项登记）、8 阶段实施计划与 Phase 1 验收标准。全部产出落盘于 `owc/docs/`（33 份 Markdown + LICENSE + 自检脚本），文档一致性自检（交叉链接/模块命名/版本目标/默认值）**全部通过**。

## 2. 关键架构决策摘要

- **分层单向依赖 + RequestAdapter 反转**：网络→协议→连接器→容器→Servlet→应用；连接器不依赖容器（借鉴 Coyote↔Catalina 的 Adapter 边界，全部自研实现）；
- **自研 NIO 网络栈**：不用 Netty；Acceptor/Poller/有界 Worker 池；keep-alive 空闲连接不占 Worker；
- **Servlet 6.0（EE 10）+ Java 21** 为唯一兼容基线，兼容边界三级显式划分（支持/部分/不实现），不夸大宣称；
- **JSON 配置**（Jackson）替代 XML，消除解析攻击面；显式代码装配，无反射 DI；
- **管理面独立连接器**（默认 127.0.0.1:9080）+ 认证/RBAC/审计强制；
- **严格 HTTP 解析 10 规则**（走私/分裂防御）与全套默认限制参数；
- **零 Tomcat 依赖机器可验证**：enforcer bannedDependencies 禁令 + 依赖白名单 + 无环校验脚本（Phase 2 落地）；
- 11 项 ADR 记录于 [technical-architecture.md](technical-architecture.md) 第 10 节。

## 3. 交付物清单

- 根文档 12 份：README / ARCHITECTURE / DESIGN / ROADMAP / MODULES / API / SECURITY / PERFORMANCE / DEPLOYMENT / DEVELOPMENT / CHANGELOG / LICENSE；
- docs/architecture 5 份：Tomcat 分析、功能对应、模块依赖（权威白名单）、总体技术架构、核心接口；
- docs/design 5 份：PRD、生命周期、技术选型、风险分析、Servlet 兼容边界；
- docs/protocol 2 份：HTTP/1.1 合规、WebSocket 合规；
- docs/security 3 份：威胁模型、安全配置检查清单、脱敏规则；
- docs/deployment 3 份：配置设计、运维框架、Docker 规划；
- scripts/check-docs.py：文档一致性自检（已通过）。

## 4. 环境核查结果

- 开发与验证环境已具备 **JDK 21.0.13（Temurin）与 Maven 3.9.9**，`mvn -version` 验证通过；
- 构建统一使用 JDK 21（`JAVA_HOME` 用法见 DEVELOPMENT.md），不依赖系统默认 Java；
- 已验证 macOS（aarch64）开发环境；Windows 支持通过构建矩阵保障。

## 5. 开放问题（需评审决议）

| # | 问题 | 建议默认 | 若不确认的影响 |
|---|---|---|---|
| Q1 | **许可证策略**：自研商业授权 vs 开源双许可 | **已解决（2027-01-01）**：采用 Apache-2.0；`LICENSE`/`NOTICE`/`THIRD-PARTY-NOTICES.md` 与 SBOM 许可字段已补齐 | 不适用（已定案） |
| Q2 | Servlet 目标版本：6.0（EE10）建议 vs 直接 6.1（EE11） | 6.0（与 Tomcat 10.1 同代、生态最稳） | 影响 jakarta API 依赖版本 |
| Q3 | 配置格式 JSON（弃用 server.xml 习惯） | JSON + env 覆盖 | 影响运维习惯与文档 |
| Q4 | JSP 实现范围：自研编译器 + EL 子集边界 | 按兼容边界文档执行 | tag 文件/完整 EL 为 1.x 路线 |
| Q5 | 管理面默认 127.0.0.1:9080 + token 认证 | 维持 | 影响安全默认 |
| Q6 | 基准对照对象：独立下载的 Tomcat 10.1/11 发行包（仅测试夹具） | 维持 | 满足对比测试且零依赖 |

## 6. Phase 1 验收自检

对照 phase1-acceptance.md：用户要求的 14 项产出全部 ✅；质量标准 A-1~A-8 全部 ✅（依赖图为 DAG、依赖全登记、兼容边界显式、威胁全覆盖、性能结论零虚构、验收可测、交叉引用一致、开放问题已提交）。

## 7. 下一步（待确认）

评审确认后进入 **Phase 2：最小可运行内核**——Maven 19 模块骨架、owc-core 生命周期状态机与配置、bootstrap 启动/优雅关闭、enforcer 依赖禁令与无环校验脚本。Phase 2 验收：`mvn verify` 全绿 + 独立启动关闭 + 状态机全矩阵测试。
