package owctest.web;

import java.io.IOException;
import java.security.Principal;

import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 测试用（2026-12-26 JSR-250 @RolesAllowed）：类级 {@code @RolesAllowed("admin")}；
 * {@code doPost=@PermitAll}、{@code doPut=@DenyAll}、{@code doDelete=@RolesAllowed("operator")}。
 */
@RolesAllowed("admin")
public class RolesAllowedProbeServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        writeState(req, resp, "admin-class");
    }

    @Override
    @PermitAll
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        writeState(req, resp, "permitall-method");
    }

    @Override
    @DenyAll
    protected void doPut(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        writeState(req, resp, "denyall-method");
    }

    @Override
    @RolesAllowed("operator")
    protected void doDelete(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        writeState(req, resp, "operator-method");
    }

    static void writeState(HttpServletRequest req, HttpServletResponse resp, String tag) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        Principal p = req.getUserPrincipal();
        StringBuilder sb = new StringBuilder();
        sb.append("tag=").append(tag).append('\n');
        sb.append("method=").append(req.getMethod()).append('\n');
        sb.append("authType=").append(req.getAuthType()).append('\n');
        sb.append("remoteUser=").append(req.getRemoteUser()).append('\n');
        sb.append("principal=").append(p == null ? "<null>" : p.getName()).append('\n');
        sb.append("isAdmin=").append(req.isUserInRole("admin")).append('\n');
        sb.append("isUser=").append(req.isUserInRole("user")).append('\n');
        sb.append("isOperator=").append(req.isUserInRole("operator")).append('\n');
        sb.append("isManager=").append(req.isUserInRole("manager")).append('\n');
        resp.getWriter().write(sb.toString());
    }
}
