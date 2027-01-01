package owctest.web;

import java.io.IOException;
import java.security.Principal;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

/**
 * 测试用（2026-12-25 认证后续）：回显认证状态 + role-ref（manager）+ logout/login/authenticate 动作。
 */
public class AuthFollowupProbeServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        handle(req, resp);
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        handle(req, resp);
    }

    private void handle(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        String action = req.getParameter("action");
        if ("logout".equals(action)) {
            req.logout();
        } else if ("login".equals(action)) {
            try {
                req.login(req.getParameter("u"), req.getParameter("p"));
            } catch (ServletException e) {
                resp.setStatus(401);
                resp.setContentType("text/plain;charset=UTF-8");
                resp.getWriter().write("login-failed\n");
                return;
            }
        } else if ("authenticate".equals(action)) {
            boolean ok = req.authenticate(resp);
            if (ok) {
                writeState(req, resp);
            }
            return;
        }
        writeState(req, resp);
    }

    private void writeState(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        Principal p = req.getUserPrincipal();
        StringBuilder sb = new StringBuilder();
        sb.append("authType=").append(req.getAuthType()).append('\n');
        sb.append("remoteUser=").append(req.getRemoteUser()).append('\n');
        sb.append("principal=").append(p == null ? "<null>" : p.getName()).append('\n');
        sb.append("isAdmin=").append(req.isUserInRole("admin")).append('\n');
        sb.append("isUser=").append(req.isUserInRole("user")).append('\n');
        sb.append("isManager=").append(req.isUserInRole("manager")).append('\n');
        sb.append("isStar=").append(req.isUserInRole("*")).append('\n');
        sb.append("isDoubleStar=").append(req.isUserInRole("**")).append('\n');
        sb.append("method=").append(req.getMethod()).append('\n');
        sb.append("uri=").append(req.getRequestURI()).append('\n');
        HttpSession s = req.getSession(false);
        sb.append("session=").append(s == null ? "<none>" : "present").append('\n');
        resp.getWriter().write(sb.toString());
    }
}
