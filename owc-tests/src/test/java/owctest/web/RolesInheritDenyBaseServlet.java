package owctest.web;

import java.io.IOException;

import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** 2026-12-26 P2 审查 B-1 回归：父类 doGet=@RolesAllowed("admin")。 */
public class RolesInheritDenyBaseServlet extends HttpServlet {
    @RolesAllowed("admin")
    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write("base-admin");
    }
}
