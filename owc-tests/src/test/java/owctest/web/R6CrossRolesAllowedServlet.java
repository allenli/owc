package owctest.web;

import java.io.IOException;

import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** R6-B 安全复评夹具：@RolesAllowed("admin") 目标（R6 M-1 派发目标 JSR-250 复算）。 */
@RolesAllowed("admin")
public class R6CrossRolesAllowedServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write("JSR250-REACHED user=" + req.getRemoteUser()
                + " admin=" + req.isUserInRole("admin")
                + " uri=" + req.getRequestURI()
                + " dispatcher=" + req.getDispatcherType() + "\n");
    }
}
