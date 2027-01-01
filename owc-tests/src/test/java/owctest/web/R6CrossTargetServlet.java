package owctest.web;

import java.io.IOException;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** R6-B 安全复评夹具：跨 Context 派发目标（输出可达标记与容器认证身份）。 */
public class R6CrossTargetServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write("TARGET-REACHED user=" + req.getRemoteUser()
                + " admin=" + req.isUserInRole("admin")
                + " authType=" + req.getAuthType()
                + " uri=" + req.getRequestURI()
                + " dispatcher=" + req.getDispatcherType() + "\n");
    }
}
