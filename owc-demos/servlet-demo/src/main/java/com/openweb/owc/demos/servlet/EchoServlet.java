package com.openweb.owc.demos.servlet;

import java.io.IOException;
import java.io.PrintWriter;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 简单 Servlet 演示：{@code GET/POST /echo?name=...} → JSON（手写，无依赖）。
 * 展示参数读取、请求方法、请求头、context/servlet path。
 */
public class EchoServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        write(req, resp);
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        write(req, resp);
    }

    private void write(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String name = req.getParameter("name");
        if (name == null || name.isEmpty()) {
            name = "(missing)";
        }
        resp.setContentType("application/json;charset=UTF-8");
        PrintWriter out = resp.getWriter();
        out.printf("{\"method\":\"%s\",\"name\":\"%s\",\"contextPath\":\"%s\",\"servletPath\":\"%s\","
                        + "\"query\":\"%s\",\"userAgent\":\"%s\"}%n",
                esc(req.getMethod()), esc(name), esc(req.getContextPath()), esc(req.getServletPath()),
                esc(req.getQueryString() == null ? "" : req.getQueryString()),
                esc(req.getHeader("User-Agent") == null ? "" : req.getHeader("User-Agent")));
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
