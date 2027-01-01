package owctest.web;

import java.io.IOException;
import java.io.PrintWriter;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 测试用：在源 Context 中调用目标 Context 的 {@code ServletContext.getContext(...).getNamedDispatcher(name)}，
 * 执行跨 Context 的命名 forward / include。{@code ctx} 可传自身路径验证同 Context 命名派发。
 */
public class CrossContextNamedCallerServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        String op = req.getParameter("op");
        if (op == null) {
            op = "forward";
        }
        String ctxPath = req.getParameter("ctx");
        if (ctxPath == null) {
            ctxPath = "/ctxb";
        }
        String name = req.getParameter("name");
        if (name == null) {
            name = "named-target";
        }
        ServletContext other = req.getServletContext().getContext(ctxPath);
        if (other == null) {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("NO_OTHER:" + ctxPath);
            return;
        }
        if ("probe".equals(op)) {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("nullName=" + (other.getNamedDispatcher(null) == null)
                    + ";missing=" + (other.getNamedDispatcher("does-not-exist") == null)
                    + ";present=" + (other.getNamedDispatcher(name) != null));
            return;
        }
        RequestDispatcher rd = other.getNamedDispatcher(name);
        if (rd == null) {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("NO_DISPATCHER:" + ctxPath + ":" + name);
            return;
        }
        if ("include".equals(op)) {
            resp.setContentType("text/plain;charset=UTF-8");
            PrintWriter w = resp.getWriter();
            w.print("before|");
            rd.include(req, resp);
            w.print("|after;uri=" + req.getRequestURI() + ";ctx=" + req.getContextPath()
                    + ";disp=" + req.getDispatcherType() + ";sc=" + req.getServletContext().getContextPath());
            w.flush();
        } else {
            rd.forward(req, resp);
        }
    }
}
