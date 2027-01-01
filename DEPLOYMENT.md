# DEPLOYMENT — 构建、发行与部署

> 适用版本：OWC 0.9.0。配置项全量参考：[docs/deployment/configuration.md](docs/deployment/configuration.md)。
> 安全基线：[SECURITY.md](SECURITY.md) · [docs/security/security-checklist.md](docs/security/security-checklist.md)。兼容边界：[docs/releases/compat-matrix-0.9.0.md](docs/releases/compat-matrix-0.9.0.md)。

## 1. 构建要求

| 组件 | 要求 | 说明 |
|---|---|---|
| JDK | 21（Temurin 21 验证） | 编译、测试与 `jlink` 运行时均需要 JDK 21 |
| Maven | 3.9+ | 多模块构建 |
| Python | 3.9+ | 发行、演示 WAR、SBOM 与检查脚本 |
| Docker / kubectl | 可选 | 仅在构建或部署容器时使用 |

环境定位：

```bash
source scripts/setup-env.sh     # Linux/macOS；自动探测 OWC_JAVA_HOME / JAVA_HOME / 常见路径
# Windows: scripts/setup-env.bat 或 scripts/setup-env.ps1
```

也可以直接设置 `JAVA_HOME` 与 `MAVEN_HOME`，或确保 `java`、`mvn` 在 `PATH` 中。

## 2. 构建与测试

```bash
mvn -B clean verify
```

默认执行编译、单元/集成测试、enforcer 依赖禁令与 dependency-check。也可按模块运行：

```bash
mvn -B -pl owc-http -am test
mvn -B -f owc-demos/pom.xml -DskipTests package
```

基础门禁（在仓库根目录）：

```bash
python3 scripts/check-docs.py
python3 scripts/check-config-docs.py
python3 scripts/check-version.py
python3 scripts/check-module-deps.py
python3 scripts/check-dockerfile.py
```

## 3. 构建发行包

发行包包含运行所需 jar、配置模板、默认 ROOT 门户、示例应用、SBOM 与许可证文件。典型步骤：

```bash
mvn -B clean verify
python3 scripts/build-demo-wars.py
python3 scripts/build-runtime.py
python3 scripts/build-distribution.py --no-build
```

产物（`dist/`）：

- `owc-0.9.0/`：可运行的发行目录；
- `owc-0.9.0.tar.gz`、`owc-0.9.0.zip`；
- `SHA256SUMS`；
- `owc-0.9.0/sbom/owc-0.9.0.cdx.json`（CycloneDX 1.5）。

说明：

- `scripts/build-runtime.py` 用 JDK 21 的 `jlink` 生成**当前构建平台**的精简运行时；在哪个平台发布，就在哪个平台构建。没有内置运行时的场景可用 `scripts/build-distribution.py --no-build --no-runtime`，运行时依赖外部 Java 21。
- 发行目录根目录随附 `LICENSE`、`NOTICE`、`THIRD-PARTY-NOTICES.md`、`README.md`、`CONFIGURATION.md` 与 `sbom/`。
- 校验：`sha256sum -c SHA256SUMS`（macOS：`shasum -a 256 -c SHA256SUMS`）。
- 可选安装包：macOS 使用 `python3 scripts/build-installers.py --platform macos`；Linux 的 `.deb` 使用 `--platform linux`；RPM 规格见 `packaging/rpm/owc.spec`（需 `rpmbuild`）。安装器构建脚本会检查发行目录与平台工具，详见脚本 `--help`。

## 4. 快速启动

以解压后的发行目录作为 `$OWC_HOME`：

```bash
cd dist/owc-0.9.0

bin/owc-cli user-add --name admin --roles admin   # 生成一次性管理 token，保存到 conf/mgmt-users（权限 600）
bin/owc check                                     # 配置/安全自检；exit 0 通过，3 表示存在 ERROR
bin/owc start
bin/owc status
curl -s http://127.0.0.1:9080/api/v1/health       # 管理面健康检查
curl -s http://127.0.0.1:8080/                    # 默认 ROOT 门户
```

默认端口与行为：

- 业务 HTTP：`0.0.0.0:8080`；管理面：`127.0.0.1:9080`（仅回环，强制认证）。
- 发行包带有 `apps/ROOT.war` 默认门户；将 `examples/hello.war` 复制到 `apps/` 可自动部署 `/hello/`。
- **生产环境不要直接暴露管理面**；远程管理需要显式配置 TLS 与访问控制，参见配置参考与安全清单。
- 启停与日志：`bin/owc stop`、`bin/owc restart`、`logs/owc.log`、`logs/access.log`、`logs/audit.jsonl`。

Windows 使用 `bin\owc.bat` / `bin\owc-cli.bat`（PowerShell 脚本 `bin\owc.ps1`）。

## 5. 容器与 Kubernetes

仓库提供多阶段 `docker/Dockerfile`、`docker/docker-compose.yml` 与 `docker/k8s/owc.yaml`：

```bash
docker build -f docker/Dockerfile -t owc:0.9.0 .
docker run -d --name owc -p 8080:8080 \
  -v owc-apps:/opt/owc/apps -v owc-logs:/opt/owc/logs -v owc-work:/opt/owc/work \
  owc:0.9.0
```

镜像以非 root（uid 1000）运行，构建阶段生成发行目录、演示 WAR 与 SBOM；运行阶段基于 `eclipse-temurin:21-jre-jammy`。K8s 清单中的探针与 `securityContext` 可按集群实际策略调整。构建镜像需要可访问基础镜像与 Maven 依赖；无 Docker 环境时仍可构建并使用普通发行包。

## 6. 配置

- 全量配置键、默认值、生效方式与示例：[docs/deployment/configuration.md](docs/deployment/configuration.md)。
- 发行目录内：`conf/server.json`（严格 JSON）、`conf/server.reference.jsonc`（带注释参考）、`conf/examples/`、`conf/waf/`、`conf/service/`。
- 常用覆盖：`--port`、`OWC_*` 环境变量、`-D` 系统属性；具体优先级与合法范围以配置参考为准。
- 配置变更后先运行 `bin/owc check`，再按各键的生效方式重启或重载。应用层 WAF 默认关闭；启用前请先使用 `detect` 模式验证误报。

## 7. 安全与运维基线

- 管理面默认只监听回环地址；远程管理需 `management.allowRemote=true` 与 TLS，并限制来源。
- `conf/mgmt-users`、keystore 等敏感文件保持最小权限（600）；不要把口令/私钥提交到版本库。
- 使用 `bin/owc check` 检查密钥库、口令强度、管理面暴露、WAF 与配置一致性。
- 证书、反向代理、TLS 终止、日志脱敏、备份与升级/回滚注意事项见安全文档与兼容矩阵。
- 漏洞报告方式见 [SECURITY.md](SECURITY.md)；不要在公开 Issue 中披露未修复漏洞。

## 8. 许可证与第三方

发行包随附：

- `LICENSE`：Apache License 2.0；
- `NOTICE`：版权与归属声明；
- `THIRD-PARTY-NOTICES.md`：第三方组件、规则数据与构建/测试依赖清单；
- `sbom/owc-0.9.0.cdx.json`：运行时分发组件的 CycloneDX SBOM（含 SPDX 许可表达式）。

第三方组件保留其各自许可与声明，不因随 OWC 分发而重新许可。发布前应核对实际打包的依赖版本与声明。
