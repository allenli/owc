package com.openweb.owc.demos.servlet;

import java.io.IOException;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

/**
 * 简单 Servlet 演示：{@code GET /session} → HttpSession 计数（JSESSIONID Cookie）。
 * 连续访问应看到 count 递增；新会话从 1 开始。
 */
public class SessionServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        HttpSession session = req.getSession(true);
        Integer count = (Integer) session.getAttribute("count");
        int next = count == null ? 1 : count + 1;
        session.setAttribute("count", next);
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write("sessionId=" + session.getId() + " count=" + next
                + " isNew=" + session.isNew() + " timeoutSec=" + session.getMaxInactiveInterval() + "\n");
    }
}
