package owctest.web;

import java.io.IOException;

import jakarta.annotation.security.DenyAll;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** 子类类级 @DenyAll，override doGet 无注解 → 应拒绝所有（不得被父类 @RolesAllowed("admin") 绕过）。 */
@DenyAll
public class RolesInheritDenyChildServlet extends RolesInheritDenyBaseServlet {
    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write("child-denyall-override");
    }
}
