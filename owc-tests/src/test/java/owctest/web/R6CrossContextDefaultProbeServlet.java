package owctest.web;

import java.io.IOException;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * R6 原逻辑影响审计回归夹具：{@code ServletContext.getContext()} 的「默认允许 / 显式拒绝」边界。
 *
 * <p>{@code /probe?to=/other[&op=forward]} 报告目标是否可见；{@code op=forward} 时经跨 Context
 * {@code RequestDispatcher} 转到目标 Context 的 {@code /target}（目标回显自己的 contextPath）。</p>
 */
public class R6CrossContextDefaultProbeServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        ServletContext self = req.getServletContext();
        resp.setContentType("text/plain;charset=UTF-8");
        if ("/target".equals(req.getServletPath())) {
            resp.getWriter().write("target:" + self.getContextPath());
            return;
        }
        String to = req.getParameter("to");
        ServletContext other = to == null ? null : self.getContext(to);
        String op = req.getParameter("op");
        if ("forward".equals(op)) {
            if (other == null) {
                resp.getWriter().write("NO_OTHER:" + to);
                return;
            }
            RequestDispatcher rd = other.getRequestDispatcher("/target");
            if (rd == null) {
                resp.getWriter().write("NO_DISPATCHER:" + to);
                return;
            }
            rd.forward(req, resp);
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("self=").append(self.getContextPath()).append('\n');
        sb.append("other=").append(other == null ? "null" : other.getContextPath()).append('\n');
        if (other != null) {
            sb.append("who=").append(other.getInitParameter("who")).append('\n');
            sb.append("res=").append(other.getResource("/WEB-INF/web.xml") != null).append('\n');
        }
        resp.getWriter().write(sb.toString());
    }
}
