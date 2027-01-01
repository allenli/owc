# OpenWeb Container (OWC) 发行包

> 版本见 `VERSION` 文件。解压即安装（无需管理员权限；`$OWC_HOME` = 解压目录）。

## 快速上手（10 分钟）

**0. 环境**：**无需安装 JDK / 设置 JAVA_HOME 或 PATH**——发行包自带精简 Java 21 运行时 `runtime/`（jlink 生成，约 66MB；含 `jdk.compiler` 供 JSP 编译、`jdk.crypto.ec`/`jdk.charsets` 等）。`bin/owc` / `bin/owc-cli` 自动优先使用它（`bin/owc runtime` 可查看实际使用的运行时）。
- 可选覆盖：`OWC_JAVA_HOME`（显式指定外部 JDK/JRE 21+）→ 其次 `JAVA_HOME` → `PATH` 中的 `java`（兼容旧部署）。
- `runtime/` 是**平台相关**的（由构建机 jlink 生成：本次构建 `Mac OS X / aarch64`，见 `runtime/owc-runtime.json`）；在其它平台请在该平台重跑 `scripts/build-runtime.py` + `scripts/build-distribution.py --no-build`，或使用外部 Java 21（`OWC_JAVA_HOME`/`JAVA_HOME`/`PATH`）。
- Windows 使用 `bin\owc.bat` / `bin\owc-cli.bat` 或 PowerShell `bin\owc.ps1`（Windows 的 `runtime\bin\java.exe` 同理优先）。

**1. 创建管理员（一次性 token）**

```sh
bin/owc-cli user-add --name admin --roles admin
# → 输出 Token (shown once; store securely): xxxxx   （写入 conf/mgmt-users，权限 600）
```

**2. 启动**

```sh
bin/owc start          # 后台启动；PID → logs/owc.pid；日志 logs/owc.log
bin/owc status         # 运行状态
# 或前台：bin/owc run（Ctrl+C 优雅退出）
```

**3. 健康检查**

```sh
curl http://127.0.0.1:9080/api/v1/health          # 管理面（默认 127.0.0.1:9080，健康检查免认证）
bin/owc-cli health --url http://127.0.0.1:9080
```

> **OWC 管理台**：随交付方式提供（对外交付方式 2/3 已预部署在 `apps/`；内部测试包可 `cp examples/demos/admin-console.war apps/`）→ **http://127.0.0.1:8080/admin-console/**（配置中心 / 即时操作 / 应用 / WAF / 生效矩阵 / 日志）。改配置前先看「生效矩阵」：保存 `server.json` 不热加载 —— 除 `waf.enabled` / `waf.mode`（WAF 控制面即时，state.json 覆盖）与 `waf reload` 外均需 `bin/owc restart`；13 个保留键未接入（只读）。即时操作需在页面输入管理面 token（`bin/owc-cli user-add --name admin --roles admin`）。
>
> 启动后打开 **http://127.0.0.1:8080/** 即见默认部署的 ROOT 欢迎/导航页（软件介绍、演示入口、使用说明）。**`ROOT.war` 固定为 OWC 介绍/使用说明**；其它应用按各自 war 名部署到同名上下文（`xxx.war` → `/xxx/`，如 `waf-demo.war`→`/waf-demo/`），不要把其它应用改名为 `ROOT.war`。

**4. 部署示例应用**

```sh
cp examples/hello.war apps/                         # 方式 A：自动部署（≤10s）
curl http://127.0.0.1:8080/hello/                    # → Hello from OpenWeb Container

# OWC 自研 WAR（共 8 个）：ROOT 门户 + admin-console 管理台 + 6 个演示
#   （servlet-demo / jsp-demo / struts2-demo / springmvc-demo / springboot-demo / waf-demo）
cp examples/demos/*.war apps/                      # ROOT.war 已默认部署（可只拷需要的）
# WAF 演示：cp examples/demos/waf-demo.war apps/ → http://127.0.0.1:8080/waf-demo/
#           bin/owc-cli waf enable（或 waf mode block）→ 页面内一键探测 / 配置片段
curl http://127.0.0.1:8080/                          # 欢迎/导航页（含全部入口）
# 方式 B：管理面 CLI（需 --token）
bin/owc-cli deploy "$PWD/examples/hello.war" --token <token>
curl http://127.0.0.1:8080/hello/
```

**5. 优雅停止**

```sh
bin/owc stop           # SIGTERM → 优雅关闭（最多等 60s；grace 默认 30s）
```

**6. 安全自检**

```sh
bin/owc check          # = owc-cli check；ERROR 退出码 3
```

## 目录结构

```
owc-<version>/
├── bin/            owc（run/start/stop/restart/status/check/version）、owc-cli、Windows 启动脚本
├── conf/           server.json（生效，严格 JSON）、server.reference.jsonc（全量注释参考）、README.md、
│                   examples/*.jsonc（场景示例）、waf/（README + 示例）、realm.properties.example、
│                   service/（systemd、launchd、WinSW 样例；mgmt-users 由 user-add 生成）
├── lib/            OWC 模块 + 第三方依赖 jar
├── examples/       hello.war + demos/（OWC 自研 WAR：ROOT.war + 6 个演示 + admin-console.war）
├── apps/           部署目录（WAR/目录自动部署；默认含 ROOT.war → 欢迎/导航页）
├── logs/           owc.log、access.log、audit.jsonl
├── work/ temp/     工作目录 / 临时目录
├── CONFIGURATION.md  全面配置参考（所有配置键、示例、生效方式、系统属性、环境变量与排障）
├── VERSION  README.md  LICENSE
```

## 常用操作

| 操作 | 命令 |
|---|---|
| 前台运行（systemd/launchd/docker 入口） | `bin/owc run` |
| 后台启动 / 停止 / 重启 / 状态 | `bin/owc start` / `stop` / `restart` / `status` |
| 管理面 CLI | `bin/owc-cli health|status|apps|deploy|reload|undeploy|shutdown|check|user-add|waf|jspc` |
| 创建新应用（Maven WAR 脚手架） | `bin/owc-cli init demo`（或 `bin/owc init demo`）→ `cd demo && mvn package` → 复制 `target/demo.war` 到 `apps/` → `/demo/hello`；`owc init --help` 查看选项 |
| 指定端口/配置 | `bin/owc start --port 18080`；或编辑 `conf/server.json` |
| 服务托管样例 | `conf/service/systemd/owc.service`、`conf/service/launchd/com.openweb.owc.plist`、`conf/service/windows/owc-service.xml` |

## 配置要点

- **全面配置参考**：根目录 `CONFIGURATION.md`（源码仓库 `docs/deployment/configuration.md`）——所有 `server.json` 键、WAF 文件、系统属性、环境变量、示例与生效方式；`conf/server.reference.jsonc` 是带注释的全量参考（225 叶子）；`conf/examples/*.jsonc` 是 HTTPS/JMX/JDBC/开发热更新/WAF 场景片段；`conf/README.md` 是配置目录导读。当前模板 `conf/server.json` 为 **102 叶子（99 标量 + 3 空数组）**，管理台 schema **12 组 108 字段**（即时 2 / 重启 106 / 未接入 0）。
- 主配置：`conf/server.json`（**严格 JSON，不能写注释/尾逗号**；默认 HTTP 8080、管理面 127.0.0.1:9080、访问日志开启、自动部署开启）。修改后 `bin/owc check`（默认模板 **46 项**；无 WAF 段 **35 项**；ERROR 退出码 3）→ `bin/owc restart`；仅 WAF `enabled`/`mode` 可控制面即时切换。
- 管理面默认仅绑回环地址 + Bearer token 认证（用户库 `conf/mgmt-users`，用 `owc-cli user-add` 生成）；远程管理需 `management.allowRemote=true` + `management.tls`（支持 mTLS：`clientAuth=want|need` + `trustStore`）。
- 应用层 WAF 默认关闭；`conf/waf/README.md` 说明规则/排除/blocklist/state 文件与热加载；`conf/waf/examples/` 提供注释示例。
- 生产环境请按 `bin/owc check` 的 ERROR 项整改（mgmt-users 权限 600、非 loopback 绑定需 TLS 等）；配置变更与发布同步流程见 `CONFIGURATION.md`。
- 行为提醒（OWC-CONFIG2）：`management.auth` 仅接受 `token`（`none`/`off` 启动 fail-fast）；`keyPassword` 省略/null/空串/纯空白回退 `keyStorePassword`；`host.deployCheckIntervalSec` 缺键默认 10s、显式 1..3600；`server.development`/`--debug` 为诊断模式（DEBUG 日志；错误页仍脱敏）；删除键（`host.appBase`/`server.securityHeaders`/`server.directoryListing`/`session.idGenerator`/`waf.update.onFailure`）残留被忽略；`monitor.*` 不支持。
- 更多：`CONFIGURATION.md`、`conf/README.md`、`README.md`；源码仓库另提供 `DEPLOYMENT.md` 与 `docs/` 设计/安全文档。

## 许可证与第三方声明

本项目采用 Apache License 2.0 许可。随包附带：

- `LICENSE`：Apache License 2.0 全文；
- `NOTICE`：版权与归属声明；
- `THIRD-PARTY-NOTICES.md`：运行时第三方库、OWASP CRS 规则数据、演示 WAR 依赖与构建/测试依赖的许可清单。

第三方组件仍适用其各自许可，不因随 OWC 分发而重新许可；详细许可见 `THIRD-PARTY-NOTICES.md` 及各 JAR 内保留的许可/声明文件。更多配置与使用说明见 `CONFIGURATION.md`。

## 限制 / 注意（0.9.0）

- 管理面默认不监听外部地址；远程管理需 `management.allowRemote=true` + `management.tls`（mTLS 可用）；非回环远程 JMX 需 `management.jmx.ssl=true`。
- 仅使用 `connectors[0]` 一个业务连接器；应用目录固定 `$OWC_HOME/apps`（`host.appBase` 已删除；设置 `OWC_HOST_APP_BASE` 会启动失败）；`accessLog` 默认不轮转，可选 `accessLog.rotateSizeMb`（MiB，默认 0=关；<0 启动失败）与 `accessLog.keepFiles`（默认 5；0..1000；越界启动失败），模板未包含、`owc check` 不校验、启用后与外部 logrotate 建议二选一；`monitor.*` 不支持（旧段仅启动 WARN 忽略；JMX 用 `management.jmx.*`、指标用 `/api/v1/metrics`）；`waf.update.onFailure` 已删除（更新失败固定保留旧版 + 人工 `waf rollback`）。
- 系统属性（`-D`）与 `OWC_*` 环境变量覆盖规则见 `CONFIGURATION.md`；`OWC_*` 只覆盖 `server.json` 已存在的标量键。
- `owc-cli deploy` 的 `<path>` 是**服务端路径**（相对 `$OWC_HOME` 或绝对路径），不是本地上传。
- Windows 启动脚本（`owc.bat`/`owc.ps1`）与 systemd/launchd/WinSW 样例提供但未在本次构建主机（macOS）实测；请在对应平台验证。
