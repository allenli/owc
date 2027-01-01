package owctest.web;

import java.io.IOException;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

/**
 * 测试用（2026-12-26 P1′C）：程序化 {@code request.login()} 在已有会话（FORM）上的会话 ID 轮换。
 * 动作：{@code mark} 写会话属性；{@code login&u=&p=} 调 {@code request.login}；其余回显状态/会话 ID/属性。
 */
public class LoginRotationProbeServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;
    static final String MARKER_ATTR = "owc.test.login.marker";

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        handle(req, resp);
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        handle(req, resp);
    }

    private void handle(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        resp.setContentType("text/plain;charset=UTF-8");
        String action = req.getParameter("action");
        if ("mark".equals(action)) {
            req.getSession(true).setAttribute(MARKER_ATTR, "keep");
        } else if ("login".equals(action)) {
            try {
                req.login(req.getParameter("u"), req.getParameter("p"));
            } catch (ServletException e) {
                resp.setStatus(401);
                resp.getWriter().write("login-failed:" + e.getMessage() + "\n");
                return;
            }
        }
        writeState(req, resp);
    }

    private void writeState(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        HttpSession s = req.getSession(false);
        StringBuilder sb = new StringBuilder();
        sb.append("authType=").append(req.getAuthType()).append('\n');
        sb.append("remoteUser=").append(req.getRemoteUser()).append('\n');
        sb.append("isAdmin=").append(req.isUserInRole("admin")).append('\n');
        sb.append("isUser=").append(req.isUserInRole("user")).append('\n');
        sb.append("sessionId=").append(s == null ? "<none>" : s.getId()).append('\n');
        sb.append("marker=").append(s == null ? "<none>" : String.valueOf(s.getAttribute(MARKER_ATTR))).append('\n');
        sb.append("saved=").append(s == null ? "<none>" : String.valueOf(s.getAttribute("com.openweb.owc.auth.form.saved")))
                .append('\n');
        resp.getWriter().write(sb.toString());
    }
}
