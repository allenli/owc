package com.openweb.owc.demos.monitoring;

import java.io.IOException;
import java.io.PrintWriter;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

/**
 * 被 JavaMelody 监控的演示应用（{@code monitoring-demo.war} → 上下文 {@code /monitoring-demo}）。
 *
 * <p>javamelody-core 的 {@code META-INF/web-fragment.xml} 会随 web-fragment 合并自动注册
 * {@code MonitoringFilter}（{@code /*}）与 {@code SessionListener}；因此请求 {@code /monitoring}
 * 会由 JavaMelody 的仪表盘响应（JVM 内存 / CPU / 线程 / HTTP 请求 / 会话 / 系统错误 / 依赖 …）。
 * 本 Servlet 只提供一些「可压测」的普通端点，供仪表盘与 collector 采集到真实数据。</p>
 */
public class MonitoringDemoServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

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
        switch (path) {
            case "/", "/index.html" -> index(ctx, resp);
            case "/work" -> work(req, resp);
            case "/alloc" -> alloc(req, resp);
            case "/session" -> session(req, resp);
            case "/json" -> json(resp);
            case "/error" -> throw new RuntimeException(
                    "monitoring-demo deliberate error (for JavaMelody error statistics)");
            default -> notFound(ctx, path, resp);
        }
    }

    private void index(String ctx, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/html;charset=UTF-8");
        PrintWriter out = resp.getWriter();
        out.println("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><title>OWC monitoring-demo — JavaMelody</title></head>"
                + "<body style=\"font-family:-apple-system,'PingFang SC',sans-serif;max-width:860px;margin:32px auto;line-height:1.7\">");
        out.println("<h1>OWC monitoring-demo — JavaMelody 服务器资源监控</h1>");
        out.println("<p>本应用由 <b>JavaMelody 2.9.0</b> 监控：<code>javamelody-core</code> 的 <code>META-INF/web-fragment.xml</code> "
                + "自动注册了 <code>MonitoringFilter</code>（<code>/*</code>）与 <code>SessionListener</code>。"
                + "打开 <a href=\"" + ctx + "/monitoring\"><b>" + ctx + "/monitoring</b></a> 查看仪表盘"
                + "（JVM 内存、CPU、线程、HTTP 请求统计、会话、系统错误、Maven 依赖…）。</p>");
        out.println("<h2>可压测端点</h2><ul>");
        out.println("<li><a href=\"" + ctx + "/work?ms=100\">" + ctx + "/work?ms=100</a> — 模拟耗时请求（sleep）</li>");
        out.println("<li><a href=\"" + ctx + "/alloc?mb=8\">" + ctx + "/alloc?mb=8</a> — 分配并释放内存（触发堆曲线变化）</li>");
        out.println("<li><a href=\"" + ctx + "/session\">" + ctx + "/session</a> — 创建/复用 HttpSession（JSESSIONID）</li>");
        out.println("<li><a href=\"" + ctx + "/json\">" + ctx + "/json</a> — 小 JSON 响应</li>");
        out.println("<li><a href=\"" + ctx + "/error\">" + ctx + "/error</a> — 故意抛出异常（进入「系统错误」统计，返回 500）</li>");
        out.println("</ul>");
        out.println("<h2>配合集中监控（collector server）</h2>");
        out.println("<p>部署 <code>javamelody-collector-server-2.9.0.war</code>（上下文 <code>/javamelody-collector</code>）后，在它的首页表单填写："
                + "应用名 <code>monitoring-demo</code>、URL <code>http://&lt;host&gt;:8080" + ctx + "/</code>，"
                + "即可在 collector 的 <code>/monitoring?application=monitoring-demo</code> 查看聚合报告。</p>");
        out.println("<p style=\"color:#666;font-size:13px\">Server: " + getServletContext().getServerInfo()
                + " · contextPath: " + (ctx.isEmpty() ? "/" : ctx) + " · Java " + System.getProperty("java.version")
                + " · 作者 OpenWeb Container Project · <a href=\"mailto:allenli@users.noreply.github.com\">allenli@users.noreply.github.com</a></p>");
        out.println("</body></html>");
    }

    private void work(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        int ms = intParam(req, "ms", 50, 0, 2000);
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        plain(resp, "worked " + ms + " ms\n");
    }

    private void alloc(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        int mb = intParam(req, "mb", 4, 0, 64);
        byte[] block = new byte[mb * 1024 * 1024];
        for (int i = 0; i < block.length; i += 4096) {
            block[i] = (byte) i; // touch → 真正分配物理页
        }
        try {
            Thread.sleep(30); // 给 JavaMelody 采样窗口一点时间看到占用
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        block = null; // 尽快可回收
        plain(resp, "allocated & released " + mb + " MB\n");
    }

    private void session(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        HttpSession session = req.getSession(true);
        Integer count = (Integer) session.getAttribute("demo.count");
        count = count == null ? 1 : count + 1;
        session.setAttribute("demo.count", count);
        plain(resp, "sessionId=" + session.getId() + " count=" + count + " isNew=" + session.isNew() + "\n");
    }

    private void json(HttpServletResponse resp) throws IOException {
        resp.setContentType("application/json;charset=UTF-8");
        resp.getWriter().write("{\"app\":\"monitoring-demo\",\"monitoredBy\":\"JavaMelody 2.9.0\","
                + "\"report\":\"monitoring\",\"server\":\"" + getServletContext().getServerInfo() + "\"}\n");
    }

    private void notFound(String ctx, String path, HttpServletResponse resp) throws IOException {
        resp.setStatus(HttpServletResponse.SC_NOT_FOUND);
        resp.setContentType("text/html;charset=UTF-8");
        resp.getWriter().write("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><title>404 — monitoring-demo</title></head><body>"
                + "<h1>404 — " + esc(path) + "</h1><p>可用入口：<a href=\"" + ctx + "/\">" + ctx + "/</a> · "
                + "<a href=\"" + ctx + "/monitoring\">" + ctx + "/monitoring</a></p></body></html>");
    }

    private static void plain(HttpServletResponse resp, String text) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write(text);
    }

    private static int intParam(HttpServletRequest req, String name, int def, int min, int max) {
        String raw = req.getParameter(name);
        if (raw == null || raw.isEmpty()) {
            return def;
        }
        try {
            int v = Integer.parseInt(raw.trim());
            return Math.max(min, Math.min(max, v));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
