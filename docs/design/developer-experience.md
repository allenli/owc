# 开发体验与部署便利性设计（DX）

> **作者 / 维护者**：OpenWeb Container Project

> 文档编号：OWC-DESIGN-006　| 所属阶段：Phase 1（评审确认后修订，2026-12-23）　| 状态：已评审基线
> 关联 ADR：ADR-012（嵌入式 API + 开发模式）、ADR-013（三平台支持与发行形态），见 [technical-architecture.md](../architecture/technical-architecture.md) 第 10 节

## 1. 目标

开发者 **10 分钟上手、单命令构建、IDE 直跑**；部署侧 **解压即用、免安装、三平台一致体验**。平台范围：**Linux（x86_64/aarch64）、macOS（aarch64/x86_64）、Windows（x86_64）**——开发与部署双支持（macOS 已验证：Temurin 21.0.13 + Maven 3.9.9）。

## 2. 开发体验设计

### 2.1 开发模式（`server.development=true`，默认 false）

| 行为 | dev（诊断模式，`--debug` / `server.development=true`） | 生产 |
|---|---|---|
| 错误页 | **仍脱敏**（不输出堆栈/详细错误页；2026-12-30 OWC-CONFIG2 D3 起） | 脱敏 |
| JSP | 修改即时重编译（`jsp.development=true`，独立开关） | 编译缓存/预编译 |
| apps/ 变更 | 热重载（context reload；`host.autoDeploy`/`host.reloadable`） | 依 autodeploy 配置 |
| 日志 | console + logback root 临时切 DEBUG（destroy 恢复；脱敏 converter 仍生效） | 文件 + info |
| 安全头/脱敏 | 强制（容器强制输出安全响应头、不可关闭；脱敏不变） | 强制（安全检查表） |

> **2026-12-30（OWC-CONFIG2 D3）**：`server.development` / `--debug` 收口为**诊断模式**——启动时把 logback root 级别临时切到 DEBUG（destroy 时恢复；脱敏 converter 仍生效）；错误页保持脱敏；`owc check` 的 H-08 由 ERROR 降为 WARN（`development=true` 不再阻断 check/启动）。DEBUG 日志量会上升，生产保持 `false`。详见 [configuration.md](../deployment/configuration.md) §2.1/§9.5 与 upgrade-guide.md §17。

### 2.2 嵌入式 API（ADR-012）

`OwcServerBuilder`（owc-bootstrap）：`OwcServer server = OwcServerBuilder.create().port(0).baseDir(temp).start();` —— IDE main、JUnit 集成测试、宿主应用内嵌启动；`port(0)` 随机端口；`stop()` 优雅关闭。**测试全链路均走此 API**（保证测试即真实运行，杜绝测试专用捷径）。

### 2.3 应用脚手架

`owc init <app>`（P6）：生成最小 WAR 工程（pom.xml、src/main/webapp、HelloServlet、可选 web.xml），标准 Maven 结构可直接导入 IDE 并 `mvn package` 产出可部署 WAR。

> **已实现（2026-12-30，OWC-DX）**：`bin/owc-cli init <app>` 与 `bin/owc init <app>` 等价；默认在**调用方当前目录**生成 `./<app>/`（`--dir` 可指定）；选项 `--dir`/`--group-id`/`--artifact-id`/`--package`/`--version`/`--no-webxml`/`--help`；拒绝写入非空目录；生成 `pom.xml`（Java 21、Servlet 6.0 API provided、WAR `finalName=artifactId`）、`HelloServlet`（`@WebServlet("/hello")`）、`web.xml`（可选）、`index.html`、`README.md`、`.gitignore`。用法见 [owc-cli/README](../../owc-cli/README.md) 与 user-guide §3。

### 2.4 环境与构建脚本（P2 交付）

- `scripts/setup-env.sh`（bash，Linux/macOS）、`scripts/setup-env.bat`、`scripts/setup-env.ps1`（Windows）：自动定位 JDK 21 与 Maven 3.9+（探测顺序：工作区 `.owc-tools` → JAVA_HOME/MAVEN_HOME → sdkman/常见安装路径 → 输出安装指引），并导出 JAVA_HOME/PATH；
- `scripts/build.sh` / `scripts/build.bat`：`clean verify` 统一入口；
- 不引入 mvnw 包装器（避免二进制进仓库），构建能力以脚本 + 文档保证。

### 2.5 IDE

标准 Maven 导入即用（无 IDE 插件依赖）；主类 `com.openweb.owc.bootstrap.Bootstrap` 可直接运行调试；单进程无 fork，断点调试完整链路。

## 3. 部署便利性设计

### 3.1 发行形态（P8）

| 平台 | 形态 |
|---|---|
| Linux | tar.gz；jpackage：.deb/.rpm |
| macOS | tar.gz + zip；jpackage：.dmg/.pkg（含签名/公证） |
| Windows | zip；jpackage：.msi |

统一目录布局（bin/conf/lib/apps/work/logs/temp）、解压即用、免安装（无注册表/系统级依赖）；jpackage 使用 JDK 自带 jlink/jpackage，零第三方打包依赖（[technology-selection.md](technology-selection.md)）。

### 3.2 服务集成（样例随发行包）

Linux systemd unit；macOS launchd plist；Windows Service（WinSW 包装）；`owc install-service / uninstall-service`（P8）。三平台均以“前台 run + 平台服务托管”为推荐组合（operations.md）。

### 3.3 升级与配置

升级 = 保留 conf/apps/logs 换 lib/bin；配置即代码（env 覆盖）；`owc check` 启动前校验（默认模板 46 项；无 WAF 段 35 项；与启动校验共享 `StartupConfigValidator`，H-09/H-10/D-06/S-05/S-06/M-02 同源；`mgmt-users` 缺失 check ERROR 但启动不阻断）。行为变化见 upgrade-guide.md §17。

## 4. 平台支持矩阵

| 能力 | Linux x86_64/aarch64 | macOS aarch64/x86_64 | Windows x86_64 |
|---|---|---|---|
| 开发（JDK21 + Maven 构建/测试） | ✅ | ✅（已验证） | ✅ |
| 部署运行 | ✅ | ✅ | ✅ |
| CI 矩阵 | ✅ | ✅ | ✅ |
| jpackage 安装器 | .deb/.rpm | .dmg/.pkg | .msi |
| 服务托管 | systemd | launchd | Windows Service |

## 5. 平台差异处理（强制规则）

1. **路径**：内部一律 `/` 与 `Path` API；对外拒绝反斜杠（防穿越，全平台同规则）；
2. **大小写不敏感文件系统**（Windows 默认、macOS APFS 默认）：**WEB-INF/META-INF 访问保护必须大小写不敏感匹配**（防大小写变体绕过）；Context 路径匹配保持规范的大小写敏感语义；
3. **信号与退出**：JVM ShutdownHook 三平台一致（SIGTERM / Ctrl+C / console handler）；前台 run 模式统一；
4. **脚本**：bash（Linux/macOS，兼容语法）与 cmd/PowerShell（Windows）双轨；
5. **文件权限**：POSIX 权限（Linux/macOS）；Windows 以 ACL 文档化（密钥文件权限检查按平台能力降级为 WARN）；
6. **换行符与编码**：仓库 UTF-8、LF；`.gitattributes` 控制（Phase 2 落地）；
7. **测试**：平台相关用例（路径/权限/信号/文件系统）分组，三平台 CI 全量执行。

## 6. 阶段交付映射

| 能力 | 阶段 |
|---|---|
| 环境定位与构建脚本、三平台 CI 骨架、`.gitattributes` | P2 |
| 嵌入式 API（port(0)/baseDir/测试支持库） | P2 起 |
| 开发模式（dev 错误页/热重载） | P4（热重载随 P5 完善） |
| `owc init` 脚手架 | P6 |
| 三平台安装包 + jpackage + 服务集成样例 | P8 |

## 7. 验收标准

“10 分钟上手”手册（Phase 8 随发行）在 Linux/macOS/Windows 三平台**全新环境**逐步可执行：安装 JDK → 下载发行包 → 启动 → 部署示例 WAR → 健康检查 → 优雅关闭；开发侧：获取仓库 → `scripts/setup-env` → `mvn verify` → IDE 运行 Bootstrap 调试。
