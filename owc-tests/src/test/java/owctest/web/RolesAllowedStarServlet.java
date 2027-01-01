package owctest.web;

import java.io.IOException;

import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** 测试用：{@code @RolesAllowed("*")} —— Servlet 规范中 "*" 在 rolesAllowed 无特殊含义（isUserInRole("*") 恒 false）。 */
@RolesAllowed("*")
public class RolesAllowedStarServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        RolesAllowedProbeServlet.writeState(req, resp, "star");
    }
}
