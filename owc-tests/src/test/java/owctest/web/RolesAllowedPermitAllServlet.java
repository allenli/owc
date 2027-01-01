package owctest.web;

import java.io.IOException;

import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** 测试用：类级 {@code @PermitAll}；{@code doPost=@RolesAllowed("admin")} 方法级覆盖类级（需要认证 + admin）。 */
@PermitAll
public class RolesAllowedPermitAllServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        RolesAllowedProbeServlet.writeState(req, resp, "permitall-class");
    }

    @Override
    @RolesAllowed("admin")
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        RolesAllowedProbeServlet.writeState(req, resp, "admin-method-over-permitall-class");
    }
}
