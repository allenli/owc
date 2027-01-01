package owctest.web;

import java.io.IOException;

import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 测试用：类级 {@code @RolesAllowed("admin")}；覆写的 {@code service(HttpServletRequest, HttpServletResponse)}
 * 标注 {@code @RolesAllowed("operator")} → 方法级覆盖类级（operator 可访问，admin 反而 403）。
 */
@RolesAllowed("admin")
public class RolesAllowedServiceServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    @RolesAllowed("operator")
    protected void service(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        RolesAllowedProbeServlet.writeState(req, resp, "service-operator");
    }
}
