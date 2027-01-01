package owctest.web.jaspic;

import java.io.IOException;
import java.security.Principal;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 对齐 TCK 的 protected/public servlet、AuthenticateServlet 与 forward/include 目标。
 * 所有回显文本刻意与 TCK 的 servlet 输出一致，便于逐条对照。
 */
public class JaspicProbeServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        resp.setContentType("text/plain;charset=UTF-8");
        // 回归用：在认证前创建一个匿名会话（模拟会话固定/登录前已有会话的场景）。
        if (req.getParameter("createSession") != null) {
            req.getSession(true);
        }
        // include 目标：Servlet 规范要求 getRequestURI() 保持调用方 URI，目标 URI 在 include.* 属性里。
        Object includeTarget = req.getAttribute(RequestDispatcher.INCLUDE_REQUEST_URI);
        String target = includeTarget instanceof String s ? s : req.getRequestURI();
        String within = target.substring(req.getContextPath().length());

        if (within.endsWith("/forwardedServlet")) {
            resp.getWriter().write("response from forwardedServlet\n");
            return;
        }
        if (within.endsWith("/includedServlet")) {
            resp.getWriter().write("response from includedServlet\n");
            return;
        }
        if (within.endsWith("/public/authenticate")) {
            authenticateFlow(req, resp);
            return;
        }
        if (within.endsWith("/public/asyncAuthenticate")) {
            asyncAuthenticate(req, resp);
            return;
        }

        if (within.startsWith("/protected/")) {
            resp.getWriter().write("This is a protected servlet \n");
        } else if (within.startsWith("/public/")) {
            resp.getWriter().write("This is a public servlet \n");
        }
        resp.getWriter().write("Resource invoked\n");

        Principal principal = req.getUserPrincipal();
        resp.getWriter().write("isWrapped: " + req.getAttribute("isWrapped") + "\n");
        resp.getWriter().write("responseIsWrapped: " + resp.getHeader("isWrapped") + "\n");
        resp.getWriter().write("isCustomPrincipal: " + (principal instanceof MyPrincipal) + "\n");
        resp.getWriter().write("web username: " + (principal == null ? "null" : principal.getName()) + "\n");
        resp.getWriter().write("remoteUser: " + req.getRemoteUser() + "\n");
        resp.getWriter().write("authType: " + req.getAuthType() + "\n");
        resp.getWriter().write("web user has role \"architect\": " + req.isUserInRole("architect") + "\n");

        if (req.getParameter("loginAttempt") != null) {
            try {
                req.login("test", "secret");
                resp.getWriter().write("login accepted\n");
            } catch (ServletException e) {
                resp.getWriter().write("login rejected\n");
            }
        }

        if (req.getParameter("doLogout") != null) {
            req.logout();
            resp.getWriter().write("after logout username: "
                    + (req.getUserPrincipal() == null ? "null" : req.getUserPrincipal().getName()) + "\n");
        }
    }

    /**
     * 在 {@code startAsync()} 之后由异步线程调用 {@code HttpServletRequest.authenticate(response)}：
     * 验证异步周期内 JASPIC handle/security context 仍有效，authenticate 子协议仍以
     * {@code isAuthenticationRequest=true} 引导同一 provider 并要求 SAM 建立身份。
     */
    private void asyncAuthenticate(HttpServletRequest request, HttpServletResponse response) {
        response.setContentType("text/plain;charset=UTF-8");
        AsyncContext async = request.startAsync();
        async.setTimeout(5000);
        async.start(() -> {
            try {
                request.setAttribute("doLogin", Boolean.TRUE);
                boolean outcome = request.authenticate(response);
                response.getWriter().write("async request.authenticate outcome: " + outcome + "\n");
                response.getWriter().write("async web username: "
                        + (request.getUserPrincipal() == null ? "null" : request.getUserPrincipal().getName()) + "\n");
                response.getWriter().write("async web user has role \"architect\": "
                        + request.isUserInRole("architect") + "\n");
            } catch (Exception e) {
                try {
                    response.getWriter().write("async error: " + e + "\n");
                } catch (IOException ignored) {
                    // response unavailable
                }
            } finally {
                async.complete();
            }
        });
    }

    private void authenticateFlow(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.getWriter().write("This is a public servlet \n");

        String webName = null;
        if (request.getUserPrincipal() != null) {
            webName = request.getUserPrincipal().getName();
        }
        response.getWriter().write("before web username: " + webName + "\n");
        response.getWriter().write("before web user has role \"architect\": "
                + request.isUserInRole("architect") + "\n");

        if (request.getParameter("failFirst") != null) {
            try {
                request.authenticate(response);
            } catch (IOException | ServletException ignored) {
                // 对齐 TCK：初始失败不阻止后续成功
            }
        }
        if ("2".equals(request.getParameter("failFirst"))) {
            try {
                request.authenticate(response);
            } catch (IOException | ServletException ignored) {
                // ignore
            }
        }

        request.setAttribute("doLogin", Boolean.TRUE);
        boolean outcome = false;
        try {
            outcome = request.authenticate(response);
        } catch (ServletException e) {
            response.getWriter().write("request.authenticate exception: " + e.getMessage() + "\n");
        }
        response.getWriter().write("request.authenticate outcome: " + outcome + "\n");

        if (request.getUserPrincipal() != null) {
            webName = request.getUserPrincipal().getName();
        }
        response.getWriter().write("after web username: " + webName + "\n");
        response.getWriter().write("after web user has role \"architect\": "
                + request.isUserInRole("architect") + "\n");
    }
}
