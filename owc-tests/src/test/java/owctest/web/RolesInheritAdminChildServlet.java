package owctest.web;

import java.io.IOException;

import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** 父类 doGet=@RolesAllowed("user")；子类类级 @RolesAllowed("admin") + override 无注解 → 仅 admin。 */
@RolesAllowed("admin")
public class RolesInheritAdminChildServlet extends RolesInheritUserBaseServlet {
    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write("child-admin-only");
    }
}
