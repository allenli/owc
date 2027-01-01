package owctest.web;

import java.io.IOException;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

/**
 * R6 原逻辑影响审计回归夹具：回显 URL 重写会话跟踪（{@code ;jsessionid=}）的请求侧状态。
 *
 * <p>无 Cookie 时 {@code getSession(true)} 建立新会话；随后用 {@code ;jsessionid=<id>} 重放同一请求，
 * 验证路由剥离路径参数、会话查找、{@code getRequestedSessionId()/isRequestedSessionIdFromURL()}
 * 与公开 {@code getRequestURI()}/{@code getServletPath()} 的边界。</p>
 */
public class R6SessionUrlProbeServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if ("invalidate".equals(req.getParameter("op"))) {
            invalidateProbe(req, resp);
            return;
        }
        HttpSession existing = req.getSession(false);
        boolean created = existing == null;
        HttpSession session = req.getSession(true);
        if (session.getAttribute("marker") == null) {
            session.setAttribute("marker", "m1");
        }
        resp.setContentType("text/plain;charset=UTF-8");
        StringBuilder sb = new StringBuilder();
        sb.append("id=").append(session.getId()).append('\n');
        sb.append("created=").append(created).append('\n');
        sb.append("attr=").append(session.getAttribute("marker")).append('\n');
        sb.append("reqId=").append(req.getRequestedSessionId()).append('\n');
        sb.append("fromURL=").append(req.isRequestedSessionIdFromURL()).append('\n');
        sb.append("fromCookie=").append(req.isRequestedSessionIdFromCookie()).append('\n');
        sb.append("valid=").append(req.isRequestedSessionIdValid()).append('\n');
        sb.append("uri=").append(req.getRequestURI()).append('\n');
        sb.append("url=").append(req.getRequestURL()).append('\n');
        sb.append("servletPath=").append(req.getServletPath()).append('\n');
        sb.append("pathInfo=").append(req.getPathInfo()).append('\n');
        sb.append("query=").append(req.getQueryString()).append('\n');
        resp.getWriter().write(sb.toString());
    }

    /**
     * 同一请求内 {@code invalidate()} 之后再次 {@code getSession(...)} 的行为探针
     * （R6-AUDIT-01：R6 的 getSession 缓存不再校验 isValid，显式失效后仍返回失效会话）。
     */
    private void invalidateProbe(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        HttpSession first = req.getSession(true);
        String oldId = first.getId();
        first.invalidate();
        HttpSession afterFalse = req.getSession(false);
        String afterTrueId;
        String attrResult;
        try {
            HttpSession afterTrue = req.getSession(true);
            afterTrueId = afterTrue == null ? "null" : afterTrue.getId();
            try {
                Object value = afterTrue == null ? null : afterTrue.getAttribute("marker");
                attrResult = "ok:" + value;
            } catch (RuntimeException e) {
                attrResult = "throws:" + e.getClass().getSimpleName();
            }
        } catch (RuntimeException e) {
            afterTrueId = "throws:" + e.getClass().getSimpleName();
            attrResult = "n/a";
        }
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write("oldId=" + oldId + "\n"
                + "afterFalseNull=" + (afterFalse == null) + "\n"
                + "afterTrueId=" + afterTrueId + "\n"
                + "attr=" + attrResult + "\n"
                + "requestedId=" + req.getRequestedSessionId() + "\n"
                + "fromURL=" + req.isRequestedSessionIdFromURL() + "\n"
                + "fromCookie=" + req.isRequestedSessionIdFromCookie() + "\n"
                + "valid=" + req.isRequestedSessionIdValid() + "\n");
    }
}
