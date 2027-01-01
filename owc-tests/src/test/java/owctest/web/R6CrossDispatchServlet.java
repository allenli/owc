package owctest.web;

import java.io.IOException;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * R6-B 安全复评夹具：从源 Context 跨 Context forward/include 到目标 Context 的路径。
 * init-param：target=目标 Context 路径（如 /sec）；path=目标内路径；mode=forward|include。
 */
public class R6CrossDispatchServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        String target = getInitParameter("target");
        String path = getInitParameter("path");
        String mode = getInitParameter("mode");
        ServletContext targetCtx = getServletContext().getContext(target);
        if (targetCtx == null) {
            resp.setStatus(500);
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("NO_TARGET_CONTEXT:" + target);
            return;
        }
        RequestDispatcher rd = targetCtx.getRequestDispatcher(path);
        if (rd == null) {
            resp.setStatus(500);
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("NO_DISPATCHER:" + path);
            return;
        }
        if ("include".equalsIgnoreCase(mode)) {
            rd.include(req, resp);
        } else {
            rd.forward(req, resp);
        }
    }
}
