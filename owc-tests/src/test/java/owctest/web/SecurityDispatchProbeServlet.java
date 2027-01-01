package owctest.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 测试用（2026-12-26 第三轮 M-1：派发目标 JSR-250 重算）：<b>未加任何安全注解</b>的 public Servlet，
 * 按查询参数把请求 forward / include / named dispatch / error / AsyncContext.dispatch 到目标资源。
 *
 * <p>参数：{@code mode}=forward|include|namedForward|namedInclude|error|throw|async|asyncCommitted|
 * includeCommitted|plain；{@code to}=目标路径（相对 context root，以 / 开头）或 servlet 名（named*）；
 * {@code status}=error 模式的状态码（默认 404）。</p>
 */
public class SecurityDispatchProbeServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        String mode = req.getParameter("mode");
        String to = req.getParameter("to");
        if (mode == null) {
            mode = "plain";
        }
        switch (mode) {
            case "forward" -> {
                RequestDispatcher d = req.getRequestDispatcher(to);
                if (d == null) {
                    throw new ServletException("no dispatcher for " + to);
                }
                d.forward(req, resp);
            }
            case "include" -> {
                RequestDispatcher d = req.getRequestDispatcher(to);
                if (d == null) {
                    throw new ServletException("no dispatcher for " + to);
                }
                d.include(req, resp);
                if (!resp.isCommitted()) {
                    resp.getWriter().write("include=returned\n");
                }
            }
            case "namedForward" -> {
                RequestDispatcher d = req.getServletContext().getNamedDispatcher(to);
                if (d == null) {
                    throw new ServletException("no named dispatcher for " + to);
                }
                d.forward(req, resp);
            }
            case "namedInclude" -> {
                RequestDispatcher d = req.getServletContext().getNamedDispatcher(to);
                if (d == null) {
                    throw new ServletException("no named dispatcher for " + to);
                }
                d.include(req, resp);
                if (!resp.isCommitted()) {
                    resp.getWriter().write("include=returned\n");
                }
            }
            case "error" -> {
                String s = req.getParameter("status");
                resp.sendError(s == null ? 404 : Integer.parseInt(s));
            }
            case "throw" -> throw new ServletException("dispatch-probe-boom");
            case "async" -> {
                AsyncContext ac = req.startAsync();
                ac.start(() -> {
                    try {
                        ac.dispatch(to);
                    } catch (Throwable ignored) {
                        // 拒绝已由容器写入 401/403；dispatch 的 finally 已完成 AsyncContext
                    }
                });
            }
            case "asyncCommitted" -> {
                // 异步任务先写部分响应并 flush（提交响应），再 dispatch 到受保护目标：
                // 目标必须不被调用（无法再改 401/403 时容器只记录并拒绝）。
                AsyncContext ac = req.startAsync();
                ac.start(() -> {
                    try {
                        ServletResponse r = ac.getResponse();
                        r.setContentType("text/plain;charset=UTF-8");
                        r.getOutputStream().write("async=committed-partial\n".getBytes(StandardCharsets.UTF_8));
                        r.flushBuffer();
                        ac.dispatch(to);
                    } catch (Throwable ignored) {
                        // 已被拒绝 / 已提交：仅保持已有响应
                    }
                });
            }
            case "includeCommitted" -> {
                // include 前响应已提交：目标必须不被调用（无法写 401/403 时容器只记录并拒绝）。
                resp.setContentType("text/plain;charset=UTF-8");
                resp.getOutputStream().write("include-committed=before\n".getBytes(StandardCharsets.UTF_8));
                resp.flushBuffer();
                RequestDispatcher d = req.getRequestDispatcher(to);
                if (d == null) {
                    throw new ServletException("no dispatcher for " + to);
                }
                d.include(req, resp);
            }
            default -> {
                resp.setContentType("text/plain;charset=UTF-8");
                resp.getOutputStream().write("dispatch=public\n".getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        doGet(req, resp);
    }
}
