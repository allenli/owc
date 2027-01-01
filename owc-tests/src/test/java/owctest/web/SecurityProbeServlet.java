package owctest.web;

import java.io.IOException;
import java.security.Principal;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** 测试用：回显容器认证状态（authType / remoteUser / principal / roles）。 */
public class SecurityProbeServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        probe(req, resp);
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        probe(req, resp);
    }

    static void writeState(StringBuilder sb, HttpServletRequest req) {
        Principal p = req.getUserPrincipal();
        sb.append("authType=").append(req.getAuthType()).append('\n');
        sb.append("remoteUser=").append(req.getRemoteUser()).append('\n');
        sb.append("principal=").append(p == null ? "<null>" : p.getName()).append('\n');
        sb.append("isAdmin=").append(req.isUserInRole("admin")).append('\n');
        sb.append("isUser=").append(req.isUserInRole("user")).append('\n');
        sb.append("isStar=").append(req.isUserInRole("*")).append('\n');
        sb.append("isDoubleStar=").append(req.isUserInRole("**")).append('\n');
        sb.append("method=").append(req.getMethod()).append('\n');
        sb.append("uri=").append(req.getRequestURI()).append('\n');
    }

    private void probe(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        StringBuilder sb = new StringBuilder();
        writeState(sb, req);
        resp.getWriter().write(sb.toString());
    }
}
