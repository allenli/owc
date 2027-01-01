package com.openweb.owc.demos.root;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;

import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 默认部署的 ROOT 应用（{@code ROOT.war} → 上下文 {@code /}）：OWC 欢迎页 + 演示导航 + 使用说明。
 *
 * <ul>
 *   <li>{@code GET /}、{@code /index.html}：欢迎/导航页面（模板 {@code /WEB-INF/owc-home.html}，经
 *       {@link ServletContext#getResourceAsStream(String)} 读取，占位符注入版本/运行时信息）；</li>
 *   <li>{@code GET /api/info}：软件信息 + 演示应用清单（JSON）；</li>
 *   <li>{@code GET /favicon.ico}：204（避免 404 噪音）；其他路径：404 页面（带返回首页链接）。</li>
 * </ul>
 */
public class RootServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;
    private static final String TEMPLATE_PATH = "/WEB-INF/owc-home.html";

    private record Demo(String id, String title, String framework, String entry, List<String> links) {
    }

    private static final List<Demo> DEMOS = List.of(
            new Demo("servlet-demo", "简单 Servlet", "Servlet 6.0（无框架）", "/servlet-demo/",
                    List.of("/servlet-demo/", "/servlet-demo/hello", "/servlet-demo/echo?name=OWC",
                            "/servlet-demo/session")),
            new Demo("jsp-demo", "JSP 子集", "OWC 自研 JspServlet", "/jsp-demo/",
                    List.of("/jsp-demo/", "/jsp-demo/hello.jsp?name=OWC", "/jsp-demo/loop.jsp",
                            "/jsp-demo/include.jsp?who=OWC", "/jsp-demo/forward?name=OWC")),
            new Demo("struts2-demo", "Struts2", "Apache Struts 7.5.1（struts2-core + json plugin）",
                    "/struts2-demo/hello?name=OWC",
                    List.of("/struts2-demo/hello?name=OWC", "/struts2-demo/api/hello?name=OWC")),
            new Demo("springmvc-demo", "Spring MVC", "Spring Web MVC 6.2.19 + Jackson 2.18.13",
                    "/springmvc-demo/page",
                    List.of("/springmvc-demo/page", "/springmvc-demo/api/hello?name=OWC",
                            "/springmvc-demo/api/time", "/springmvc-demo/api/hello/OWC")),
            new Demo("springboot-demo", "Spring Boot（WAR）", "Spring Boot 3.5.16（外部容器，不内嵌 Tomcat）",
                    "/springboot-demo/api/hello?name=OWC",
                    List.of("/springboot-demo/api/hello?name=OWC", "/springboot-demo/api/time",
                            "/springboot-demo/api/hello/OWC")),
            new Demo("admin-console", "OWC 管理台", "OWC Admin Console（配置中心 / 即时操作 / 应用 / WAF / 日志）", "/admin-console/",
                    List.of("/admin-console/", "/admin-console/api/overview", "/admin-console/api/config")),
            new Demo("waf-demo", "WAF 演示", "OWC WAF（CRS 4.25.2 + 撞库/上传/响应侧/情报/自动封禁）", "/waf-demo/",
                    List.of("/waf-demo/", "/waf-demo/sqli?id=1%27%20OR%20%271%27%3D%271",
                            "/waf-demo/xss?q=%3Cscript%3Ealert(1)%3C%2Fscript%3E", "/waf-demo/leak",
                            "/waf-demo/events")));

    /** 启动时加载的页面模板（无模板则回退到内置的简短说明）。 */
    private volatile String template;

    @Override
    public void init() throws ServletException {
        ServletContext ctx = getServletContext();
        try (InputStream in = ctx.getResourceAsStream(TEMPLATE_PATH)) {
            if (in != null) {
                template = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            throw new ServletException("failed to read " + TEMPLATE_PATH, e);
        }
        if (template == null) {
            template = "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><title>OpenWeb Container</title></head>"
                    + "<body><h1>OpenWeb Container {{version}}</h1><p>默认 ROOT 应用已部署。"
                    + "<a href=\"/api/info\">/api/info</a></p></body></html>";
        }
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String ctx = req.getContextPath() == null ? "" : req.getContextPath();
        String path = req.getRequestURI() == null ? "/" : req.getRequestURI();
        if (!ctx.isEmpty() && path.startsWith(ctx)) {
            path = path.substring(ctx.length());
        }
        if (path.isEmpty()) {
            path = "/";
        }

        if ("/api/info".equals(path)) {
            writeInfo(resp);
            return;
        }
        if ("/favicon.ico".equals(path)) {
            resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
            return;
        }
        if ("/".equals(path) || "/index.html".equals(path)) {
            writeHome(req, resp);
            return;
        }
        // ROOT 应用内其他路径：404 页面（带返回首页链接）
        resp.setStatus(HttpServletResponse.SC_NOT_FOUND);
        resp.setContentType("text/html;charset=UTF-8");
        PrintWriter out = resp.getWriter();
        out.println("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><title>404 — OpenWeb Container</title></head>"
                + "<body style=\"font-family:-apple-system,'PingFang SC',sans-serif;padding:40px\">"
                + "<h1>404 — 页面不存在</h1><p>ROOT 应用只提供 <code>/</code>（欢迎页）、<code>/api/info</code>（JSON 信息）与 <code>/favicon.ico</code>。</p>"
                + "<p>演示应用位于各自上下文：<a href=\"/servlet-demo/\">/servlet-demo/</a> · <a href=\"/jsp-demo/\">/jsp-demo/</a> · "
                + "<a href=\"/struts2-demo/hello?name=OWC\">/struts2-demo/hello?name=OWC</a> · "
                + "<a href=\"/springmvc-demo/page\">/springmvc-demo/page</a> · "
                + "<a href=\"/springboot-demo/api/hello?name=OWC\">/springboot-demo/api/hello?name=OWC</a> · "
                + "<a href=\"/admin-console/\">/admin-console/（OWC 管理台）</a> · "
                + "<a href=\"/waf-demo/\">/waf-demo/（WAF 演示）</a></p>"
                + "<p><a href=\"/\">← 返回 OWC 首页</a></p></body></html>");
    }

    private void writeHome(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String serverInfo = String.valueOf(getServletContext().getServerInfo());
        String version = versionOf(serverInfo);
        String javaVersion = System.getProperty("java.version", "?");
        String contextPath = req.getContextPath() == null || req.getContextPath().isEmpty() ? "/" : req.getContextPath();
        String html = template
                .replace("{{version}}", esc(version))
                .replace("{{serverInfo}}", esc(serverInfo))
                .replace("{{javaVersion}}", esc(javaVersion))
                .replace("{{contextPath}}", esc(contextPath));
        resp.setContentType("text/html;charset=UTF-8");
        resp.setCharacterEncoding("UTF-8");
        resp.setHeader("Cache-Control", "no-cache");
        resp.getWriter().write(html);
    }

    private void writeInfo(HttpServletResponse resp) throws IOException {
        String serverInfo = String.valueOf(getServletContext().getServerInfo());
        String version = versionOf(serverInfo);
        String javaVersion = System.getProperty("java.version", "?");
        StringBuilder sb = new StringBuilder(2048);
        sb.append("{\n");
        sb.append("  \"name\": \"OpenWeb Container\",\n");
        sb.append("  \"version\": \"").append(jsonEsc(version)).append("\",\n");
        sb.append("  \"serverInfo\": \"").append(jsonEsc(serverInfo)).append("\",\n");
        sb.append("  \"java\": \"").append(jsonEsc(javaVersion)).append("\",\n");
        sb.append("  \"contextPath\": \"\",\n");
        sb.append("  \"rootApp\": \"ROOT.war\",\n");
        sb.append("  \"rootAppSource\": \"owc-demos/root-demo\",\n");
        sb.append("  \"home\": \"/\",\n");
        sb.append("  \"description\": \"自主实现的 Java Web 容器与运行中间件（JDK 21 · Servlet 6.0 · JSP 子集 · WebSocket · TLS · 管理面/CLI）\",\n");
        sb.append("  \"author\": {\"name\": \"OpenWeb Container Project\", \"email\": \"allenli@users.noreply.github.com\"},\n");
        sb.append("  \"adminConsole\": {\"name\": \"OWC 自研管理台\", \"path\": \"/admin-console/\", \"war\": \"admin-console.war\",")
                .append(" \"fields\": 92, \"effects\": {\"hot\": 2, \"restart\": 78, \"unwired\": 12},")
                .append(" \"docs\": \"docs/design/admin-console-design.md\"},\n");
        sb.append("  \"compare\": {\"doc\": \"docs/benchmarks/benchmark-report.md\", \"target\": \"Apache Tomcat 10.1.x (Servlet 6.0)\", \"status\": \"measured\"},\n");
        sb.append("  \"demos\": [\n");
        for (int i = 0; i < DEMOS.size(); i++) {
            Demo d = DEMOS.get(i);
            sb.append("    {\"id\": \"").append(jsonEsc(d.id())).append("\", \"title\": \"").append(jsonEsc(d.title()))
                    .append("\", \"framework\": \"").append(jsonEsc(d.framework())).append("\", \"entry\": \"")
                    .append(jsonEsc(d.entry())).append("\", \"links\": [");
            for (int j = 0; j < d.links().size(); j++) {
                if (j > 0) {
                    sb.append(", ");
                }
                sb.append('"').append(jsonEsc(d.links().get(j))).append('"');
            }
            sb.append("]}").append(i < DEMOS.size() - 1 ? ",\n" : "\n");
        }
        sb.append("  ],\n");
        sb.append("  \"examples\": {\"dir\": \"examples/demos/\", \"rootWar\": \"apps/ROOT.war\"},\n");
        sb.append("  \"management\": {\"health\": \"http://127.0.0.1:9080/api/v1/health\"},\n");
        sb.append("  \"docs\": [\"README.md\", \"examples/README.md\", \"docs/benchmarks/benchmark-report.md (源码仓库)\",")
                .append(" \"docs/releases/compat-matrix-0.9.0.md (源码仓库)\", \"docs/design/technology-selection.md (源码仓库)\"]\n");
        sb.append("}\n");
        resp.setContentType("application/json;charset=UTF-8");
        resp.setHeader("Cache-Control", "no-cache");
        resp.getWriter().write(sb.toString());
    }

    private static String versionOf(String serverInfo) {
        int idx = serverInfo == null ? -1 : serverInfo.indexOf('/');
        return idx >= 0 && idx + 1 < serverInfo.length() ? serverInfo.substring(idx + 1) : serverInfo;
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String jsonEsc(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        return b.toString();
    }
}
