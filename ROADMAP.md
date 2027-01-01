# ROADMAP — OWC 研发路线图

> **作者 / 维护者**：OpenWeb Container Project

> 详情见 `ARCHITECTURE.md`、`DESIGN.md` 与 `CHANGELOG.md`。阶段门禁：每阶段通过验收标准 + 评审后方可进入下一阶段。

| 阶段 | 目标 | 核心交付 | 验收要点 | 状态 |
|---|---|---|---|---|
| **P1 总体架构设计** | 完成全部架构文档并通过评审 | Tomcat 分析、模块设计、依赖图、核心接口、生命周期、选型、风险、路线图、验收标准 | 评审确认（phase1-acceptance 自检表） | ✅ 待确认 |
| **P2 最小可运行内核** | 可独立启动关闭的最小内核 | Maven 骨架、owc-core 生命周期、bootstrap、日志、三平台环境脚本 | `mvn verify` 全绿；启动/优雅关闭；状态机全矩阵测试；三平台可构建 | ✅ |
| **P3 网络与 HTTP 引擎** | 独立接收并正确响应 HTTP 请求 | NIO 传输、HTTP 解析/写回、连接器、回显端点 | http11-compliance 全部测试；keep-alive/超时正确 | ✅ |
| **P4 Servlet 容器** | 运行标准 Servlet 应用 | 会话、Servlet 实现、容器树、Mapper、Filter/Listener/Async | 示例应用运行；行为对比矩阵首批通过 | ✅ |
| **P5 应用部署** | WAR 部署与多应用隔离 | ClassLoader、Deployer、web.xml 解析合并、热部署、回滚 | 部署/启停/卸载/热部署可用；泄漏测试通过 | ✅ |
| **P6 企业级功能** | HTTPS/Session/JSP/WebSocket/JMX/管理面 | 全部 P6 模块 + 访问日志 + CLI | PRD P6 行全可用；管理面安全全项落地 | ✅（v0.6.0；边界见 servlet-compatibility.md） |
| **P7 安全与稳定性** | 压测/安全/泄漏/长稳全通过 | 五类报告 + 基准体系（对照 Tomcat） | 高等级风险关闭或降级；性能结论可复现 | ✅（v0.7.0；R-01/03/04/06 高→中；≥72h 长稳未完成） |
| **P8 生产级发布** | 发行包/Docker/手册齐备 | 三平台安装包与 jpackage 安装器、脚本、镜像、运维/用户/API 文档、版本管理 | 三平台全新环境全流程跑通 | ✅（v0.8.6 预览：macOS + Windows 11 实测通过；Docker 未构建、Linux 未实测、≥72h 长稳未完成） |
| **P9（P1 + 追加已实现，0.9.0 预览）** | JSP 兼容性增强：taglib 支持；**追加：默认静态资源 Servlet（Phase 6 遗留）+ forward/include 包装器修复** | TLD 解析/注册、自定义标签（Tag/BodyTag/SimpleTag）、EL 5.0（Expressly）与 EL 函数、JSTL 机制（应用自带实现，不内置）、PageContext/JspWriter、配置限额与安全加固；**默认静态资源 Servlet（`owc-default` → `/`：MIME、ETag/Last-Modified、单段 Range、welcome、WEB-INF/META-INF/点文件/JSP 源保护、应用 `/` 让位）+ `getRealPath` 尾分隔符 + welcome 存在性三态** | 设计确认 → P1 实现 + 安全用例 + LegacyApp 页面可渲染 + 348+ 回归；默认 Servlet 交付 + 静态资源回归 | ✅ P1 + 追加已实现（2026-12-24）：**376 项全绿** + 安全用例 + LegacyApp 登录页 HTTP 200、**`/` 200 + 16/16 静态资源 200**；设计/实施记录 docs/design/jsp-taglib-design.md §16、docs/design/default-servlet-design.md；另修 forward/include 保留 Filter 包装器（gzip 500）；P2/P3 未开始 |
| **P10（**P1/P2/P3 已实现**，0.9.0 预览）** | 应用层 WAF：OWASP CRS 规则 + 撞库/上传/钓鱼防护 + 规则自动更新；**零外部实现依赖（仅引用 CRS 规则内容）** | **P1**：`owc-waf` 自研 CRS 兼容子集引擎 + CRS 4.25.2 请求侧规则 ×367 + OWC 自研规则 + `WafValve` + `waf.*` + API/CLI + `owc check W-*`；**P2**：`LoginProtector`（撞库/暴力破解 429）、`UploadInspector`（webshell/木马）、`RuleUpdater`（feed=url zip + sha256/Ed25519 → 自检 → 原子切换 → 回滚；`owasp-crs` 检查 + pinned sha）；**P3**：响应侧 CRS 950–956（included 491 总）、CSP、响应钓鱼、威胁情报 blocklist、自动封禁 | P1：426 项全绿；**P2/P3 + 性能审计：`mvn clean verify` 471 项全绿**（426→471，+44：撞库 7/上传 8/情报+封禁+钓鱼 6/更新 5/集成 9/性能安全 7）；性能审计（§18.7）：per-request 缓存 + 值上限 + 软时间片 + 正则安全审查 + 熔断 + 响应门控；120KB 单字段 >5s→~8ms、8KB 大表单 44.6→~20ms、响应 256KB 70→~18ms；LegacyApp 新 jar（included 491）detect 回归 200 无误报；`check-docs`/`check-module-deps` 通过 | ✅ **P1/P2/P3 已实现（2026-12-25）**；设计与实施 docs/design/waf-design.md（OWC-DESIGN-009 §18.6）；遗留：chain 规则、日志轮转等 |

**1.x 路线（不承诺时间）**：Servlet 6.1 升级评估、HTTP/2、集群/会话外置、permessage-deflate、完整 EL 与 JSP taglib（Phase 9 提案，见 docs/design/jsp-taglib-design.md；tag 文件/`#{}` deferred 为 P2）、Micrometer 适配、远程 JMX（TLS+认证）。

## 里程碑版本计划

- v0.1.0：P1 架构基线（当前）
- v0.2.0：P2 最小内核
- v0.3.0：P3 网络与 HTTP 引擎
- v0.4.0：P4 Servlet 容器
- v0.5.0：P5 应用部署
- v0.6.0：P6 企业级功能
- v0.7.0：P7 安全稳定加固（测试报告随附）
- v0.8.6：P8 生产级发布（0.x 预览发行）
- v1.0.0：正式生产级发布（补齐 Docker/Linux/Windows 实测、≥72h 长稳、签名/公证等）

## 每个研发任务的执行流程（强制）

阅读现有代码 → 理解模块设计 → 分析依赖 → 明确任务目标 → 实施计划 → 编码 → 单元测试 → 编译 → 自动化测试 → 质量检查 → 修复 → 更新文档 → 更新 CHANGELOG → 汇报结果。
