package com.openweb.owc.demos.servlet;

import java.io.IOException;
import java.io.PrintWriter;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 简单 Servlet 演示：首页（映射 {@code /}），列出全部演示端点。
 * 纯 Servlet 6.0 + web.xml，无第三方框架 —— 验证 OWC 基础 Servlet 能力。
 */
public class IndexServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/html;charset=UTF-8");
        PrintWriter out = resp.getWriter();
        String ctx = req.getContextPath();
        out.println("<!doctype html><html><head><meta charset=\"utf-8\"><title>OWC servlet-demo</title></head><body>");
        out.println("<h1>OWC servlet-demo</h1>");
        out.println("<p>最小 Servlet 6.0 演示应用（部署为 <code>servlet-demo.war</code> → 上下文 <code>"
                + ctx + "</code>）。</p>");
        out.println("<ul>");
        out.println("<li><a href=\"" + ctx + "/hello\">" + ctx + "/hello</a> — 纯文本 Hello</li>");
        out.println("<li><a href=\"" + ctx + "/echo?name=OWC\">" + ctx
                + "/echo?name=OWC</a> — 参数回显（JSON）</li>");
        out.println("<li><a href=\"" + ctx + "/session\">" + ctx
                + "/session</a> — HttpSession 计数（Cookie JSESSIONID）</li>");
        out.println("<li>POST " + ctx + "/echo — 表单/文本回显</li>");
        out.println("</ul>");
        out.println("<p>Servlet: " + getServletContext().getServerInfo()
                + " | contextPath: " + ctx + " | Java " + System.getProperty("java.version") + "</p>");
        out.println("<p style=\"color:#666;font-size:12px\">OWC 演示应用 · 作者 OpenWeb Container Project · <a href=\"mailto:allenli@users.noreply.github.com\">allenli@users.noreply.github.com</a></p>");
        out.println("</body></html>");
    }
}
