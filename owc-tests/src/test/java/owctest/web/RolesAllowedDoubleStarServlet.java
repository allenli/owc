package owctest.web;

import java.io.IOException;

import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** 测试用：{@code @RolesAllowed("**")} —— 任意已认证用户（与 Servlet 规范 rolesAllowed 的 "**" 语义一致）。 */
@RolesAllowed("**")
public class RolesAllowedDoubleStarServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        RolesAllowedProbeServlet.writeState(req, resp, "doublestar");
    }
}
