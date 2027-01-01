package owctest.web;

import java.io.IOException;
import java.util.Set;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import com.openweb.owc.authentication.AuthSessionState;
import com.openweb.owc.servlet.security.JaspicSessionStore;
import com.openweb.owc.servlet.security.RealmPrincipal;

/** 测试用：程序化认证 API —— login / logout / authenticate / whoami。 */
public class ProgrammaticAuthServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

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
        StringBuilder sb = new StringBuilder();
        if ("login".equals(action)) {
            try {
                req.login(req.getParameter("u"), req.getParameter("p"));
                sb.append("login=ok\n");
            } catch (ServletException e) {
                sb.append("login=ServletException:").append(e.getMessage()).append('\n');
            }
        } else if ("login2".equals(action)) {
            try {
                req.login(req.getParameter("u"), req.getParameter("p"));
                sb.append("login1=ok\n");
            } catch (ServletException e) {
                sb.append("login1=ServletException:").append(e.getMessage()).append('\n');
            }
            try {
                req.login(req.getParameter("u"), req.getParameter("p"));
                sb.append("login2=ok\n");
            } catch (ServletException e) {
                sb.append("login2=ServletException:").append(e.getMessage()).append('\n');
            }
        } else if ("seedJaspicSession".equals(action)) {
            // P2-7 测试：在 HttpSession 中预置 JASPIC registerSession 属性（不配置 provider），
            // 验证无 provider 旧路径的 logout 仍经 JaspicSessionStore 清理该属性。
            req.getSession(true).setAttribute(JaspicSessionStore.ATTRIBUTE,
                    new AuthSessionState(new RealmPrincipal("alice"), Set.of("admin"), "JASPIC"));
            sb.append("jaspicSeeded=").append(req.getSession(false)
                    .getAttribute(JaspicSessionStore.ATTRIBUTE) != null).append('\n');
        } else if ("logout".equals(action)) {
            try {
                req.logout();
                sb.append("logout=ok\n");
            } catch (ServletException e) {
                sb.append("logout=ServletException:").append(e.getMessage()).append('\n');
            }
            HttpSession afterLogout = req.getSession(false);
            sb.append("jaspicRemoved=").append(afterLogout == null
                    || afterLogout.getAttribute(JaspicSessionStore.ATTRIBUTE) == null).append('\n');
        } else if ("auth".equals(action)) {
            boolean ok = req.authenticate(resp);
            sb.append("authenticate=").append(ok).append('\n');
            if (!ok) {
                return; // 401 已由 authenticate 写入（sendError）
            }
        }
        SecurityProbeServlet.writeState(sb, req);
        resp.getWriter().write(sb.toString());
    }
}
