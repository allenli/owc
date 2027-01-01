# 技术选型报告

> **作者 / 维护者**：OpenWeb Container Project

> 文档编号：OWC-DESIGN-003　| 所属阶段：Phase 1　| 状态：已评审基线
>
> 本报告登记**全部**第三方依赖的用途、版本、许可证与安全风险，并区分三类成分：**自主研发代码**（com.openweb.owc.*）、**外部兼容接口**（jakarta.*-api，规范接口 jar）、**第三方依赖**（其余）。版本以构建时 `dependencyManagement` 锁定为准，本文为基线；任何新增依赖须先修改本报告并评审。

## 1. 选型总原则

1. **核心链路零框架**：网络、HTTP、容器、会话、部署、监控全部自研，不引入 Web 容器与网络框架。
2. **密码学只用 JDK**：TLS（SSLEngine/JSSE）、PBKDF2（口令哈希）、SecureRandom（会话 ID）均来自 JDK JCA，不引入 BouncyCastle 等（符合“不得重复实现成熟密码学算法”与“最小依赖”双重原则）。
3. **依赖少而成熟**：每个依赖必须有不可替代的理由；许可证兼容（避 GPL，EPL/Apache/MIT/BSD 可接受）。
4. **持续核查**：OWASP dependency-check 纳入 `mvn verify`，已知 CVE 阻断发布。

## 2. 语言与构建平台

| 项 | 选型 | 理由 |
|---|---|---|
| 语言/运行时 | Java 21 LTS（Temurin） | LTS；与 Tomcat 11 同代；虚拟线程留作演进选项（当前采用经典线程模型，避免混合模型复杂度） |
| 构建 | Maven 3.9+（多模块） | 生态成熟；enforcer/dependency/assembly 插件满足依赖纪律与发行需求 |
| 字节码扫描 | ASM（BSD-3） | 注解扫描（@WebServlet 等）与类版本检查的行业标准 |
| 网络 | JDK NIO（Selector/SocketChannel/SSLEngine） | 项目技术路线要求；自主可控 |
| 编译器（JSP） | JDK `javax.tools.JavaCompiler` | 替代 Tomcat 的 ECJ 依赖，JDK 自带 |
| 发行打包 | JDK `jlink`/`jpackage` | 三平台原生安装器（.msi/.dmg/.pkg/.deb/.rpm）与定制运行时，零第三方打包依赖 |

**开发环境验证（2026-12-23）**：JDK 21.0.13（Temurin）与 Maven 3.9.9，`mvn -version` 验证通过；开发指南见 [DEVELOPMENT.md](../../DEVELOPMENT.md)。

## 3. 运行时第三方依赖登记

| 依赖 | 用途 | 基线版本 | 许可证 | 安全风险与对策 |
|---|---|---|---|---|
| slf4j-api | 日志门面（项目要求） | 2.0.x | MIT | 极低 |
| logback-classic / logback-core | 默认日志实现（项目要求） | 1.5.x（1.6.x 评估中） | **EPL-2.0 或 LGPL-2.1**（双许可） | 低；历史 CVE 均已修复，dependency-check 持续监控；仅 owc-bootstrap 引入 |
| jackson-databind / core / annotations | JSON：配置解析 + 管理 API（项目要求） | 2.18.x | Apache-2.0 | 中（databind 历史 CVE 较多）→ 锁定最新、禁用 default-typing、反序列化仅接受已知 DTO 类型 |
| jakarta.servlet-api | Servlet 6.0 兼容接口（外部兼容接口） | 6.0.0 | EPL-2.0 或 GPL-2.0+ClasspathException | 低；按 EPL-2.0 条款合规使用 |
| jakarta.servlet.jsp-api | JSP 3.1 接口 | 3.1.x | 同上 | 低 |
| jakarta.el-api | EL 5.0 接口（自研子集实现其语义） | 5.0.x | 同上 | 低 |
| jakarta.websocket-api | WebSocket 2.1 接口 | 2.1.x | 同上 | 低 |
| jakarta.annotation-api | @Resource/@PostConstruct 等注解接口 | 2.1.x | 同上 | 低 |
| org.ow2.asm:asm / asm-commons | 注解扫描/字节码元数据 | 9.7.x | BSD-3-Clause | 低 |
| picocli | CLI 解析 | 4.7.x | Apache-2.0 | 低 |
| `org.glassfish.expressly:expressly`（**已引入**，Phase 9 P1） | Jakarta EL 5.0 实现（JSP taglib / EL 函数 / 完整 EL） | 5.0.0 | EPL-2.0 + GPL-2.0 w/ CPE | 低；不引 `org.apache.tomcat*`（enforcer 禁列，不选 `tomcat-embed-el`）；版本锁定 + dependency-check |
| `jakarta.servlet.jsp.jstl-api` + `org.glassfish.web:jakarta.servlet.jsp.jstl`（**仅 owc-tests test scope**） | JSTL 3.x 端到端测试夹具（测试拷入临时 webapp WEB-INF/lib）；**不进发行包** | 3.0.2 / 3.0.1 | EPL-2.0 + GPL-2.0 w/ CPE | 低；应用自带（与 Tomcat 一致）；不含 sql/xml 标签库；若内置需许可登记 |

## 4. 测试/构建依赖登记（test/build scope，不进发行包）

| 依赖 | 用途 | 许可证 | 备注 |
|---|---|---|---|
| junit-jupiter | 单元测试框架（项目要求） | EPL-2.0 | |
| assertj-core | 流式断言 | Apache-2.0 | |
| awaitility | 异步行为断言 | Apache-2.0 | |
| testcontainers | 集成测试容器（项目要求） | MIT | 仅 owc-tests |
| jmh-core / jmh-generator-annprocess | 微基准（热路径） | GPL-2.0+ClasspathException | 独立 owc-benchmark 目录，绝不进入发行包 |
| maven-enforcer-plugin | 依赖禁令（bannedDependencies：tomcat/jetty/undertow/netty 等） | Apache-2.0 | build |
| org.owasp:dependency-check-maven | CVE 扫描 | Apache-2.0 | build，`mvn verify` 触发 |
| Apache Tomcat 10.1/11 发行包（zip/tar） | **基准对照测试夹具**：测试时独立下载部署 | Apache-2.0 | **不进入依赖树与发行包**，仅测试环境 |

## 5. 禁用清单（enforcer 强制）

`org.apache.tomcat*`（含 catalina/coyote/jasper/embed）、`org.eclipse.jetty*`、`io.undertow*`、`io.netty*`、`org.yaml:snakeyaml`（规避 YAML 历史 CVE）、`org.bouncycastle*`（JDK JCA 已覆盖需求）。禁用理由分别对应：独立性硬约束、自研网络栈决策、配置 JSON 化、密码学 JDK 化。

> 注（Phase 9 P1 已落地）：JSP taglib 扩展（jsp-taglib-design.md）**不**复用 `tomcat-embed-el`/Jasper（在禁列内），EL 实现选 **Expressly 5.0.0**（已进 dist `lib/`）；JSTL 由应用自带、不内置（JSTL 3.0.1 仅 owc-tests test scope）。

> **注（WAF，OWC-DESIGN-009，**P1/P2/P3 已实施** 2026-12-25）**：WAF **不新增第三方运行时实现依赖**——引擎/规则解析/正则执行/更新器全部 OWC 自研，仅用 JDK（`java.util.regex`、JCA EdDSA/Ed25519、`java.net.http`、`MessageDigest` 等）；**不使用** libinjection / RE2/J / ModSecurity / Coraza / ClamAV 等外部实现/进程；仅引用/内置 **OWASP CRS 规则文本/数据（Apache-2.0，规则内容，非 Maven 代码依赖）**：`owc-waf` jar 内 `rulesets/owc-crs/`（22 conf：请求侧 14 + 响应侧 7 + OWC 自研 1；21 data；`LICENSE-OWASP-CRS.txt`）+ SBOM 含 `owc-waf`。P2 规则自动更新只下载规则内容 zip（`rules/*.conf|*.data` + LICENSE），不下载/不执行任何实现。详见 waf-design.md §4.5/§18.6。

## 6. 许可证合规策略

- **OWC 自身许可已定案（2027-01-01，评审开放问题 Q1 已解决）**：采用 **Apache License 2.0**（根 `LICENSE` 为官方全文，`NOTICE` 为归属声明）。
- **不重新许可第三方内容**：自研代码（`com.openweb.owc.*`）与原创文档适用 Apache-2.0；Jakarta API、Expressly、Jackson、Logback、SLF4J、ASM、Picocli、OWASP CRS 等保留其各自许可，不因随 OWC 分发而改为 Apache-2.0。
- **兼容性说明（非法律意见）**：EPL-2.0 为弱 copyleft，Jakarta API 仅以接口依赖方式使用、不修改其源码；Expressly 按 `EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0` 双许可使用（选 EPL-2.0）；Logback 按 `EPL-2.0 OR LGPL-2.1-only` 双许可使用；ASM 为 BSD-3-Clause、SLF4J 为 MIT、Jackson/Picocli/Spring/Struts2/JavaMelody 为 Apache-2.0。上述许可与 Apache-2.0 分发在常规使用方式下兼容，最终以法务复核为准。
- **随包声明**：发行包根目录随附 `LICENSE`、`NOTICE`、`THIRD-PARTY-NOTICES.md`（由 `scripts/build-distribution.py` 复制）；OWASP CRS 许可文件保留在 `owc-waf` 资源与 JAR 中。
- **SBOM**：`scripts/generate-sbom.py` 为运行时 16 个第三方库与自研模块写入 SPDX 许可表达式（新第三方组件必须同步登记，未知组件告警）；SBOM 随发行包 `sbom/` 分发。
- **演示/测试/构建依赖**：演示 WAR 的第三方库在 `THIRD-PARTY-NOTICES.md` 中登记，须随公开构建重新盘点；JSTL 仅 `owc-tests` test scope，不进发行物；JMH 仅基准工具（GPL-2.0+CPE），不进发行物；Tomcat 仅测试夹具，不进依赖树/发行物。
- **发布前复核**：重建发行物后逐项复核版本、许可证与实际打包内容；如需法务意见由项目方另行取得（本段不构成法律意见）。

## 7. 选型风险摘要

| 风险 | 说明 | 对策 |
|---|---|---|
| jackson databind 历史 CVE 密集 | 反序列化攻击面 | 白名单 DTO、禁 default-typing、版本锁定 + dependency-check |
| 自研网络栈性能达标不确定性 | 无 Netty 托底 | 基准测试从 Phase 3 起每阶段回归（[PERFORMANCE.md](../../PERFORMANCE.md)） |
| JSP/EL 自研实现范围蔓延 | 完整合规工作量大 | 边界显式（servlet-compatibility.md），tag 文件/完整 EL 路线图化；Phase 9 taglib 设计提案（jsp-taglib-design.md）采用 Expressly 复用 EL 实现并分阶段交付 |
| JSP taglib 引入新解析/求值面与新依赖（**P1 已实现**） | TLD XXE/EL 注入/JSTL 危险标签；Expressly 依赖的 CVE/许可证 | 设计 §10 S1–S14：TLD 加固解析、函数白名单、不启用静态导入、不提供 sql/xml JSTL、限额；Expressly 登记许可/SBOM/dependency-check；安全用例入验收 |
| 第三方版本漂移 | 报告与 pom 脱节 | dependencyManagement 单一锁定 + enforcer 校验 |
