# owc-bootstrap

> **作者 / 维护者**：OpenWeb Container Project

组装入口模块（唯一“全知”装配层，无任何模块依赖它）。

- 职责：Bootstrap main（发行版主类）、OwcServerBuilder（嵌入式 API，ADR-012）、OwcServer（顶层生命周期组件）、ShutdownHook（三平台优雅关闭）、日志初始化（logback）
- 依赖：全部 14 个内部模块 + logback-classic + jackson-databind（白名单见 docs/architecture/module-dependencies.md）
- 状态：**Phase 2 已交付**最小内核；**Phase 3 已交付** HTTP 服务接入（Http11Connector、默认 EchoRequestAdapter、port(0) 随机端口、`.adapter(...)` 自定义适配器）
- 用法：
  - 发行运行：`java -jar owc-server.jar [--baseDir DIR] [--config FILE] [--port N] [--debug]`
- 嵌入式：`OwcServerBuilder.create().baseDir(dir).port(0).start()`
- Servlet 应用：`OwcServerBuilder.create().baseDir(dir).port(0).webapp(ctx -> { ctx.addServlet("hello", HelloServlet.class).addMapping("/hello"); }).start()`（可选 `.context(c -> c.addErrorPage(404, "/errors/404"))`）
- 应用部署：`OwcServerBuilder.create().baseDir(dir).port(0).deploy()`（默认 `baseDir/apps`，或 `.deploy(appBasePath)`）启动后自动部署 `*.war`/展开目录并轮询热部署；`server.deployer().statuses()` / `deploy(war)` / `undeploy("/app")` / `reload("/app")`
- 管理面（P6）：`.management()` / `.management(port)` / `.managementDisabled()` → `server.management().port()`；管理 API 见 API.md
- 指标（P6）：`server.metricsRegistry()` / `server.metricsSnapshot()`；JMX `owc:type=Metrics,port=<port>`
- 访问日志（P6）：`accessLog.enabled`（默认 true）/`pattern`（combined|clf|自定义）/`dir`；`server.accessLogValve()`
- 会话持久化（P6）：`session.persistence=file`（`storeDir` 默认 work/sessions）
- Phase 3 起在此装配 Connector（业务面），Phase 6 起装配管理面。
