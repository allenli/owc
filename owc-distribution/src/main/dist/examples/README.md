# examples

## 最小示例

- `hello.war`：最小示例应用（`GET /hello` → `Hello from OpenWeb Container`）。
  由 `owc-examples` 模块编译产物 + 本目录 `WEB-INF/web.xml` 在 `scripts/build-distribution.py` 中打包。

## OWC 自研 WAR（`demos/`，共 8 个）

`demos/` 下为 **OWC 自研 WAR**（源码在仓库 `owc-demos/`，由 `scripts/build-demo-wars.py` 构建）：
ROOT 门户 + admin-console 管理台 + 6 个演示（servlet / jsp / struts2 / springmvc / springboot / waf）。

| WAR | 上下文 | 框架 | 演示要点 / 入口 |
|---|---|---|---|
| `demos/ROOT.war`（**默认部署** → `apps/ROOT.war`） | `/` | Servlet 6.0（无框架） | OWC 欢迎/导航/能力/验证/文档门户；`/api/info`（JSON 信息） |
| `demos/servlet-demo.war` | `/servlet-demo` | Servlet 6.0（无框架） | `/servlet-demo/`（首页）、`/hello`（纯文本）、`/echo?name=OWC`（JSON）、`/session`（HttpSession 计数） |
| `demos/jsp-demo.war` | `/jsp-demo` | OWC 自研 JSP（子集） | `/jsp-demo/`（index.jsp）、`hello.jsp?name=OWC`（EL+脚本）、`loop.jsp`、`include.jsp`、`/forward?name=OWC`（Servlet→JSP forward） |
| `demos/struts2-demo.war` | `/struts2-demo` | Apache Struts 7.5.1（struts2-core + json plugin） | `/struts2-demo/api/hello?name=OWC`（JSON result）、`/struts2-demo/hello?name=OWC`（dispatcher → JSP result） |
| `demos/springmvc-demo.war` | `/springmvc-demo` | Spring Web MVC 6.2.19（Java 配置 + Jackson） | `/springmvc-demo/api/hello?name=OWC`（@RestController JSON）、`/api/time`、`/page`（@Controller → JSP view） |
| `demos/springboot-demo.war` | `/springboot-demo` | Spring Boot 3.5.16（WAR 外部容器，`SpringBootServletInitializer`） | `/springboot-demo/api/hello?name=OWC`（JSON）、`/api/time`、`/api/hello/OWC`（@PathVariable） |
| `demos/waf-demo.war` | `/waf-demo` | OWC WAF（OWASP CRS 4.25.2 + 自研） | `/waf-demo/`（交互式演示：状态 / 一键探测 / 配置片段）、`/sqli`、`/xss`、`/benign`、`/status`、`/events` |
| `demos/admin-console.war` | `/admin-console` | OWC 自研管理台（Jackson 2.18.13） | `/admin-console/`（配置中心 108 字段 · 即时/重启/未接入 · 即时操作 · 应用 / WAF 状态 / 生效矩阵 / 日志） |

### 默认部署的 ROOT 门户（`/`）

发行包**默认部署** `apps/ROOT.war`（= `examples/demos/ROOT.war`，源码 `owc-demos/root-demo`）：
启动后打开 `http://127.0.0.1:8080/` 即见 OWC 欢迎/导航页（软件介绍、能力清单、验证与实测、快速上手、演示入口、对比 Tomcat 10.1、文档索引）；
`/api/info` 返回同源 JSON 信息；`/favicon.ico` → 204；其他路径 → 404 页。

### 快速试用

```sh
cp examples/hello.war apps/                  # 最小示例
cp examples/demos/*.war apps/                # 8 个 OWC 自研 WAR（自动部署，≤10s；ROOT.war 已默认部署）
# 浏览器/curl：
curl http://127.0.0.1:8080/                  # ← 默认 ROOT 欢迎/导航页
curl http://127.0.0.1:8080/admin-console/    # OWC 管理台
curl http://127.0.0.1:8080/servlet-demo/hello
curl http://127.0.0.1:8080/jsp-demo/hello.jsp?name=OWC
curl http://127.0.0.1:8080/struts2-demo/api/hello?name=OWC
curl http://127.0.0.1:8080/springmvc-demo/api/hello?name=OWC
curl http://127.0.0.1:8080/springboot-demo/api/hello?name=OWC
curl http://127.0.0.1:8080/waf-demo/benign
```

> **可选外部演示**：`monitoring-demo`（JavaMelody 2.9.0 监控示例）不随默认发行包提供；
> 如需体验，可按 `owc-demos/monitoring-demo` 构建并部署到同名上下文。第三方许可见发行包根目录 `THIRD-PARTY-NOTICES.md`。

> 说明：演示 WAR 含第三方框架依赖（Struts2/Spring/Spring Boot ~7–15MB/个），仅用于演示与兼容性验证；
> 生产应用请按需裁剪依赖。
> `ROOT.war` 由 `owc-demos/root-demo` 构建（`scripts/build-demo-wars.py` 产出 `dist/demo-wars/ROOT.war`，`build-distribution.py` 复制到 `apps/ROOT.war` 默认部署 + `examples/demos/ROOT.war`）。
> OWC 相关能力：自动注册 JSP Servlet（`jsp.enabled`，检测到 `.jsp` 时注册 `*.jsp`）、
> `ServletContext.getResource*`/`getRealPath`、无 Servlet 匹配时仍执行 `/*` Filter（Struts2 依赖）、
> 部署/请求期 TCCL=WebappClassLoader。详见源码仓库 `README.md` 与 `DEPLOYMENT.md`。
