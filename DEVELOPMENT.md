# DEVELOPMENT — 开发指南

> 适用版本：OWC 0.9.0。项目采用 Apache License 2.0，第三方组件许可见 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)。

## 1. 环境准备

| 组件 | 要求 |
|---|---|
| JDK | 21（Temurin 21 验证） |
| Maven | 3.9+ |
| Python | 3.9+（构建、发行与检查脚本） |
| Git | 2.x |
| Docker / kubectl | 可选（容器相关任务） |

```bash
git clone https://github.com/allenli/owc.git
cd owc
source scripts/setup-env.sh
```

`scripts/setup-env.sh` 会优先使用 `OWC_JAVA_HOME` / `JAVA_HOME`，其次查找仓库同级或仓库内的 `.owc-tools/`、SDKMAN 与常见安装路径；也可直接确保 `java`、`mvn` 在 `PATH` 中。Windows 请使用 `scripts/setup-env.bat` / `scripts/setup-env.ps1`。

## 2. 常用命令

```bash
mvn -B clean verify                 # 全量构建 + 测试 + enforcer + dependency-check
mvn -B -pl owc-http -am test        # 单模块（含依赖）测试
mvn -B -f owc-demos/pom.xml package # 构建演示 WAR
```

构建发行包（详细说明见 [DEPLOYMENT.md](DEPLOYMENT.md)）：

```bash
python3 scripts/build-demo-wars.py
python3 scripts/build-runtime.py
python3 scripts/build-distribution.py --no-build
```

基础门禁：

```bash
python3 scripts/check-docs.py
python3 scripts/check-config-docs.py
python3 scripts/check-version.py
python3 scripts/check-module-deps.py
python3 scripts/check-dockerfile.py
# 或：make gates
```

其他常用脚本：

- `scripts/smoke-distribution.py`、`scripts/smoke-demo-apps.py`、`scripts/smoke-waf-demo.py`：发行包/演示 WAR 冒烟（需要 `dist/`）。
- `scripts/benchmark.py`、`scripts/stress-test.py`、`scripts/soak-test.py`：性能与稳定性工具（需先构建发行包与演示 WAR）。
- `scripts/cve-scan.py`：依赖漏洞扫描（需要网络访问 OSV 数据源）。
- `scripts/generate-sbom.py`：生成运行时 CycloneDX SBOM（用于已有 `dist/owc-<version>/lib`）。

## 3. 代码结构

- `owc-core` / `owc-network` / `owc-http` / `owc-connector`：基础、NIO 传输、HTTP/1.1 与连接器。
- `owc-container` / `owc-servlet` / `owc-session` / `owc-classloader` / `owc-deployer`：容器、Servlet、会话、类加载与部署。
- `owc-jsp` / `owc-websocket` / `owc-waf` / `owc-security` / `owc-authentication` / `owc-monitor` / `owc-management` / `owc-cli` / `owc-bootstrap`：JSP、WebSocket、WAF、安全、认证、监控、管理面、CLI 与装配。
- `owc-examples` / `owc-demos`：示例与演示 WAR。
- `owc-tests`：集成、安全、压力与泄漏测试。
- `owc-distribution`：发行模板与发行入口。
- `scripts/`、`docker/`、`packaging/`、`docs/`：工程脚本、容器、打包与文档。

模块依赖白名单见 [docs/architecture/module-dependencies.md](docs/architecture/module-dependencies.md)；技术选型与第三方许可见 [docs/design/technology-selection.md](docs/design/technology-selection.md) 与 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)。

## 4. 开发与提交约定

- 修改公共接口、依赖、配置键或安全行为时，同步更新设计文档、配置参考与 `CHANGELOG.md`。
- 修复缺陷请增加或更新回归测试；不要删除既有断言来“通过”测试。
- 新依赖须先更新依赖白名单、技术选型/第三方声明确认其许可，并运行依赖检查。
- 提交信息建议使用 `<模块>: <动词短语>` 形式；一个提交聚焦一个主题。
- 提交前运行受影响的测试与基础门禁；涉及发行/打包时再运行对应冒烟脚本。
- 不要在代码、测试数据、文档、提交信息或日志中写入真实密码、token、私钥、个人邮箱、内部主机/IP、开发机绝对路径或客户数据。示例凭据应使用明显的占位值，测试凭据仅用于测试。
- 第三方内容保留其原始许可与声明；不要将第三方代码/规范接口重新标注为 Apache-2.0。
- 本项目按 Apache License 2.0 分发；提交贡献即表示你有权按该许可提供该贡献。项目维护者可在合并前要求补充许可/来源说明。

## 5. 测试与验证层次

1. **单元测试**：模块内 `src/test/java`，优先覆盖边界、错误路径与安全输入。
2. **集成测试**：`owc-tests`，覆盖容器、Servlet、TLS、HTTP/2、WebSocket、JSP、部署、管理与安全场景。
3. **兼容性**：TCK 自测与已知边界见 [docs/releases/compat-matrix-0.9.0.md](docs/releases/compat-matrix-0.9.0.md)；TCK 自测不代表 Eclipse Foundation 官方认证。
4. **性能/稳定性**：方法学见 [PERFORMANCE.md](PERFORMANCE.md)；数据与环境有关。
5. **发布验证**：发行包构建、SBOM、校验和、基础冒烟与安全自检（`bin/owc check`）。

## 6. 发布流程（维护者）

1. 确认版本联动（`pom.xml`、`Version.java`、文档与门户）。
2. 运行全量测试与基础门禁；必要时运行 CVE 扫描、冒烟与基准。
3. 构建运行时、演示 WAR 与发行包；生成 SBOM；核对 `LICENSE`、`NOTICE`、`THIRD-PARTY-NOTICES.md` 与实际依赖一致。
4. 校验 `SHA256SUMS` 与发行包结构；检查文档链接与版本号。
5. 公开上线前的发布说明、tag/Release 与 GitHub 安全设置由维护者按发布检查单单独执行。

## 7. 获取帮助

- 使用问题、缺陷与改进建议：GitHub Issues。
- 安全漏洞：按 [SECURITY.md](SECURITY.md) 的保密渠道报告，不要公开披露未修复漏洞。
- 架构与设计背景：[ARCHITECTURE.md](ARCHITECTURE.md)、[docs/design/developer-experience.md](docs/design/developer-experience.md)。
