package owctest.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 测试用（2026-12-26 DIGEST auth-int）：读取完整请求体并回显，验证 auth-int 校验读取 entity-body 后
 * Servlet 仍可正常读取请求体（未被消费/破坏）。
 */
public class DigestBodyProbeServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        handle(req, resp);
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        handle(req, resp);
    }

    private void handle(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        byte[] body = req.getInputStream().readAllBytes();
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write("bodyLength=" + body.length + "\n"
                + "body=" + new String(body, StandardCharsets.UTF_8) + "\n"
                + "authType=" + req.getAuthType() + "\n"
                + "remoteUser=" + req.getRemoteUser() + "\n"
                + "isAdmin=" + req.isUserInRole("admin") + "\n");
    }
}
