# owc-cli

> **作者 / 维护者**：OpenWeb Container Project

命令行管理模块（发行包内 `bin/owc-cli` / `bin/owc-cli.bat`；自动优先内置 `runtime/`）。

- 职责：启动、停止、重启、查看状态、查看日志、部署应用、卸载应用、查看版本、检查配置（`owc check`）、管理面用户（`user-add`）、WAF 控制面（`waf`）、JSP 预编译（`jspc`）、应用脚手架（`owc init`）
- 依赖：owc-core, owc-waf, owc-security, owc-jsp, jackson-databind, picocli
- 状态：✅ Phase 6 交付 + 2026-12-30 OWC-DX（`init`）；单测 `CliMainTest` / `JspcCommandTest` / `UserAddCommandTest` / `InitCommandTest`（7 项）+ 端到端

## 命令一览

`version | help | check | init | health | status | apps | deploy | reload | undeploy | shutdown | user-add | waf ... | jspc ...`

`bin/owc init` 与 `bin/owc-cli init` 等价（`owc` 包装器只额外提供 run/start/stop/restart/status/check/init/version/runtime）。

## 应用脚手架：`owc init <app>`（OWC-DX，2026-12-30）

在任意目录生成最小可运行的 Maven WAR 工程（Java 21、Jakarta Servlet 6.0、`@WebServlet("/hello")`）：

```sh
$OWC_HOME/bin/owc-cli init demo          # 或：$OWC_HOME/bin/owc init demo
cd demo && mvn package
cp target/demo.war "$OWC_HOME/apps/"
curl -s http://127.0.0.1:8080/demo/hello
```

- **默认目标**：调用方当前目录下的 `./<app>/`（启动脚本把调用方 cwd 经 `-Dowc.cwd` 传入，不因内部 `cd $OWC_HOME` 而改变）；`--dir DIR` 可指定目标（相对调用方 cwd 解析）。目标必须**不存在或为空目录**；非空目录/已存在文件一律拒绝（退出码 2），不覆盖任何已有内容。
- **选项**：`--dir DIR`、`--group-id ID`（默认 `com.example`）、`--artifact-id ID`（默认 `<app>`）、`--package PKG`（默认 `<group-id>.<app>`）、`--version VER`（默认 `1.0.0-SNAPSHOT`）、`--no-webxml`（不生成 `web.xml`，`@WebServlet` 仍生效）、`--help`。
- **生成文件**：`pom.xml`（WAR、`finalName=artifactId`、Servlet API 6.0.0 `provided`、compiler 3.13.0、war 3.4.0）、`src/main/java/<pkg>/HelloServlet.java`、`src/main/webapp/WEB-INF/web.xml`（Servlet 6.0 描述符；`--no-webxml` 时省略）、`src/main/webapp/index.html`、`README.md`、`.gitignore`。
- **包名归一**：artifactId 小写并移除非标识符字符（`hello-world` → `com.example.helloworld`）；Java 关键字段追加 `app`（如 `class` → `com.example.classapp`）。
- **退出码**：0 成功；1 写入失败；2 用法错误或目标不可用。
- **构建要求**：生成的工程独立，构建需 JDK 21 + Maven 3.9+；`owc init` 自身只需 OWC 内置 runtime。生成的 WAR 默认 `finalName=artifactId`，部署后在 `/<artifactId>/hello`。
