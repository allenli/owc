# OWC 配置目录（conf/）导读

> 本目录随发行包分发。**生效配置与参考/示例分开**：`server.json` 是 OWC 启动时实际读取的严格 JSON；
> `server.reference.jsonc`、`examples/`、`waf/examples/` 是带注释的参考与场景示例，**不会被 OWC 直接加载**。

## 1. 文件一览

| 文件 / 目录 | 是否生效 | 用途 |
|---|---|---|
| `server.json` | **是** | 主配置（严格 JSON；启动时读取；修改后 `bin/owc restart`） |
| `server.reference.jsonc` | 否（参考） | **全量注释参考**：所有 `server.json` 键的默认值、类型、生效方式与说明（含可选 TLS/HTTP2/JDBC/JMX/JSP/WAF 键） |
| `examples/*.jsonc` | 否（示例） | 场景片段：HTTPS、远程管理+JMX、JDBC 会话、开发热更新、WAF block；注释说明如何合并到 `server.json` |
| `waf/README.md` + `waf/examples/` | 否（参考） | WAF 文件（规则/排除/blocklist/state）格式与注释示例 |
| `realm.properties.example` | 否（示例） | 容器管理认证 Realm（`<security-constraint>`）示例；改名为 `realm.properties` 才生效 |
| `service/{systemd,launchd,windows}/` | 否（样例） | 三平台服务托管样例（含注释）；按各平台说明安装 |
| `mgmt-users` | 运行期生成 | 管理面用户库（`owc-cli user-add` 写入，权限 600；**不预置**） |
| `waf/state.json`、`server.json.bak*` 等 | 运行期生成 | WAF 即时开关覆盖态、配置备份；不要手工当模板用 |

完整的键参考、默认值、生效矩阵、系统属性、环境变量、排障与配置变更流程见
**`CONFIGURATION.md`（发行包根目录）** / 源码仓库 `docs/deployment/configuration.md`。

## 2. 修改配置的标准步骤

```sh
# 1) 备份（管理台写配置时也会自动生成 server.json.bak / 时间戳备份）
cp conf/server.json conf/server.json.bak

# 2) 参考 conf/server.reference.jsonc，把需要的键复制进 conf/server.json（严格 JSON，不能有 // 注释）

# 3) 启动前校验（配置/安全自检；ERROR → exit 3）
bin/owc check                    # Windows: bin\owc-cli.bat check --baseDir <OWC_HOME>

# 4) 重启生效（server.json 在启动时读取，运行期不热加载）
bin/owc restart                  # Windows: bin\owc.bat restart
```

- **只有 WAF `enabled` / `mode` 可即时切换**：`bin/owc-cli waf enable|mode block`（写 `conf/waf/state.json`，覆盖 `server.json` 默认值；`waf reset` 清除覆盖）。其余 `server.json` 键均需重启。
- **`server.json` 必须是严格 JSON**：不能写 `//` 或 `/* */` 注释、不能有尾逗号。原因：OWC 服务端与管理台按严格 JSON 解析/重写该文件（管理台保存会重新格式化为规范 JSON），Windows 启动脚本也用 `ConvertFrom-Json` 读取 `pidFile`；注释会导致启动/保存失败或被丢弃。
- `host.reloadable`、`jsp.development`、`autoDeploy` 等与“文件更新是否重启 OWC”的关系见 `CONFIGURATION.md` 的「生效方式」与「目录部署与热更新」。
- 相对路径（keystore、日志目录、`session.storeDir`、WAF `rulesDir` 等）默认相对 `OWC_HOME`（`bin/owc` 所在发行目录）。

## 3. 参考文件怎么用

- `server.reference.jsonc` 中**与 `server.json` 同名的键使用默认值**；可选键用安全的空值/关闭值展示（如 `keyStore: ""`、`management.jmx.enabled: false`、`session.persistence: "memory"`、`accessLog.rotateSizeMb: 0`）。当前模板 `server.json` 为 **102 叶子（99 标量 + 3 空数组）**，参考 JSONC 为 **225 叶子**（含可选键；模板键全部包含于参考）。
- `keyPassword`（TLS/SNI、`management.tls`、`management.jmx`）：**省略/null/空串/纯空白均回退 `keyStorePassword`**，非空口令原样使用（不 trim）；显式错误非空口令仍导致私钥初始化失败。推荐省略该键或写 `"${ENV:NAME}"`；参考中已按此注释。
- **已删除键**（旧配置残留被静默忽略，不阻断；详见 `CONFIGURATION.md` §8.2）：`host.appBase`（应用目录固定 `$OWC_HOME/apps`）、`server.securityHeaders`（安全头强制输出）、`server.directoryListing`（仅 per-app DefaultServlet 控制）、`session.idGenerator`（固定 SecureRandom）、`waf.update.onFailure`（失败固定保留旧版 + 人工 `waf rollback`）；`monitor.*` 不再保留（旧段仅启动 WARN 忽略，JMX 用 `management.jmx.*`）。
- **访问日志轮转（可选，默认关闭）**：`accessLog.rotateSizeMb`（MiB，默认 0；>0 启用；<0 启动 fail-fast）与 `accessLog.keepFiles`（默认 5；0..1000；0=只留当前；越界启动 fail-fast）；模板未包含，需先写入 `server.json` 才能用 `OWC_*` 覆盖；与外部 logrotate 建议二选一。
- `host.reloadable` 等模板未包含的键需先写进 `server.json` 才能用 `OWC_*` 覆盖。参考可直接对照复制，**不要整文件改名为 `server.json`**（含注释；且会带上你不想要的示例/TLS 配置）。
- `examples/*.jsonc` 是**片段**（不是完整配置）：按注释把对应对象合并到 `server.json`（同层合并，例如只替换 `connectors[0]` 的 `tls` 或整个 `session`），不要直接覆盖整个文件而丢掉其它段。
- 示例中的密码/口令请使用 `${ENV:NAME}` 引用环境变量或自行替换为强口令；不要把真实口令提交到版本库。
- 实际 WAF 的 `exclusions.json` / `blocklist.json` 也是严格 JSON；把 `waf/examples/*.jsonc` 去掉注释后另存为对应文件名，再 `bin/owc-cli waf reload`。

## 4. 环境变量与命令行

- `${ENV:NAME}`：`server.json` 任意字符串值可写 `${ENV:NAME}`（缺失即启动失败）；例：`"keyStorePassword": "${ENV:OWC_KEYSTORE_PASSWORD}"`。
- `OWC_*` 覆盖：只覆盖 `server.json` 中**已存在**的标量键（`OWC_CONNECTORS_0_PORT=9090`、`OWC_HOST_AUTO_DEPLOY=false`）；未知键/类型错启动失败；保留的运行时变量（`OWC_HOME`、`OWC_JAVA_HOME`、`OWC_TOKEN`、`OWC_MGMT_URL` 等）不参与映射。
- 命令行：`bin/owc start|run --port N --config FILE --debug`、`--baseDir DIR`；`--config` 可指定另一份严格 JSON 配置文件（默认 `conf/server.json`）。`--config` / `--baseDir` 也会被管理台用于定位配置（`owc.configFile` / `owc.baseDir` 系统属性）。
- 其它：`OWC_HOME`（发行目录）、`OWC_JAVA_HOME`（外部 JDK 21）、`JAVA_OPTS`（JVM 参数，见 `CONFIGURATION.md` 系统属性）；`bin/owc runtime` 查看生效运行时。

## 5. 常见问题

| 现象 | 处理 |
|---|---|
| `Failed to parse config file ...` / 启动失败 | `server.json` 混入注释/尾逗号/缺逗号；用 JSON 校验器检查（`server.json` 必须严格 JSON） |
| `owc check` 报 M-03（`mgmt-users` 缺失/权限） | 先 `bin/owc-cli user-add --name admin --roles admin`（生成 600 权限用户库） |
| `${ENV:NAME}` 报错 | 启动环境未设置该变量；配置环境变量或改用字面量（避免把口令写进文件可用环境变量） |
| 修改 `server.json` 未生效 | `server.json` 非热加载；执行 `bin/owc restart`。WAF `enabled`/`mode` 例外（控制面） |
| 管理台保存后注释/格式变化 | 管理台按规范 JSON 重写；不要把注释写在 `server.json`，参考信息放 `server.reference.jsonc` |
| 需要 HTTPS / 远程管理 / JMX / JDBC 会话 | 直接套用 `examples/` 中对应片段，并核对 `CONFIGURATION.md` 的必填/校验条件 |
