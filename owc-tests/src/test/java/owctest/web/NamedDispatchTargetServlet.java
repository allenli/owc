package owctest.web;

import java.io.IOException;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 测试用：{@code getNamedDispatcher} 目标 Servlet（跨 Context 命名派发）。
 * 故意不声明 URL 映射，只通过 servlet 名可达（命名派发无 path 安全约束）。
 */
public class NamedDispatchTargetServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        ServletContext sc = req.getServletContext();
        resp.setHeader("X-Target", String.valueOf(sc.getInitParameter("who")));
        StringBuilder sb = new StringBuilder();
        sb.append("who=").append(sc.getInitParameter("who")).append('\n');
        sb.append("servletName=").append(getServletName()).append('\n');
        sb.append("requestURI=").append(req.getRequestURI()).append('\n');
        sb.append("contextPath=").append(req.getContextPath()).append('\n');
        sb.append("servletPath=").append(req.getServletPath()).append('\n');
        sb.append("pathInfo=").append(req.getPathInfo()).append('\n');
        sb.append("query=").append(req.getQueryString()).append('\n');
        sb.append("dispatcherType=").append(req.getDispatcherType()).append('\n');
        sb.append("forwardURI=").append(req.getAttribute(RequestDispatcher.FORWARD_REQUEST_URI)).append('\n');
        sb.append("forwardContext=").append(req.getAttribute(RequestDispatcher.FORWARD_CONTEXT_PATH)).append('\n');
        sb.append("forwardServletPath=").append(req.getAttribute(RequestDispatcher.FORWARD_SERVLET_PATH)).append('\n');
        sb.append("includeURI=").append(req.getAttribute(RequestDispatcher.INCLUDE_REQUEST_URI)).append('\n');
        sb.append("includeContext=").append(req.getAttribute(RequestDispatcher.INCLUDE_CONTEXT_PATH)).append('\n');
        sb.append("includeServletPath=").append(req.getAttribute(RequestDispatcher.INCLUDE_SERVLET_PATH)).append('\n');
        sb.append("ownContextPath=").append(sc.getContextPath()).append('\n');
        sb.append("filterRan=").append(req.getAttribute("owctest.markFilter")).append('\n');
        resp.getWriter().write(sb.toString());
    }
}
