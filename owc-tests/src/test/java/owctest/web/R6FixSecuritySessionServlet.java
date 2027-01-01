package owctest.web;

import java.io.IOException;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

/** R6 修复回归夹具：创建会话并回显 maxInactiveInterval（用于 session-timeout/cookie-config 测试）。 */
public class R6FixSecuritySessionServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        HttpSession session = req.getSession(true);
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write("maxInactive=" + session.getMaxInactiveInterval() + ";id=" + session.getId());
    }
}
