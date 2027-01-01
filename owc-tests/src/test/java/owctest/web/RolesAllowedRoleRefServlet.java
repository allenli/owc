package owctest.web;

import java.io.IOException;

import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** 测试用：{@code @RolesAllowed("manager")} —— 依赖当前 servlet 的 {@code <security-role-ref>}（manager→admin）映射。 */
@RolesAllowed("manager")
public class RolesAllowedRoleRefServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        RolesAllowedProbeServlet.writeState(req, resp, "role-ref-manager");
    }
}
