package owctest.web;

import java.io.IOException;

import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** 子类类级 @RolesAllowed("admin")，override doGet 无注解 → 应按子类类级（admin）判定。 */
@RolesAllowed("admin")
public class RolesInheritChildServlet extends RolesInheritPermitBaseServlet {
    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write("child-admin-override");
    }
}
