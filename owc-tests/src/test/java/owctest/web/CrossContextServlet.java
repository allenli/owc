package owctest.web;

import java.io.IOException;
import java.io.PrintWriter;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** 测试用：跨 Context 派发（getContext / forward / include 目标与调用方）。 */
public class CrossContextServlet extends HttpServlet {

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
        String servletPath = req.getServletPath();
        if ("/probe".equals(servletPath)) {
            probe(req, resp);
        } else if ("/call".equals(servletPath)) {
            call(req, resp);
        } else if ("/target".equals(servletPath)) {
            target(req, resp);
        } else {
            resp.sendError(404);
        }
    }

    private void probe(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        ServletContext sc = req.getServletContext();
        resp.setContentType("text/plain;charset=UTF-8");
        StringBuilder sb = new StringBuilder();
        sb.append("self=").append(sc.getContextPath()).append('\n');
        sb.append("ctxB=").append(pathOf(sc.getContext("/ctxb"))).append('\n');
        sb.append("ctxBSub=").append(pathOf(sc.getContext("/ctxb/sub/path"))).append('\n');
        sb.append("ctxBTrail=").append(pathOf(sc.getContext("/ctxb/"))).append('\n');
        sb.append("ctxA=").append(pathOf(sc.getContext("/ctxa"))).append('\n');
        sb.append("ctxC=").append(pathOf(sc.getContext("/ctxc"))).append('\n');
        sb.append("ctxD=").append(pathOf(sc.getContext("/ctxd"))).append('\n');
        sb.append("ctxNone=").append(pathOf(sc.getContext("/nope"))).append('\n');
        sb.append("badRel=").append(pathOf(sc.getContext("ctxb"))).append('\n');
        sb.append("badNull=").append(pathOf(sc.getContext(null))).append('\n');
        ServletContext b = sc.getContext("/ctxb");
        sb.append("whoB=").append(b == null ? "null" : b.getInitParameter("who")).append('\n');
        sb.append("resB=").append(b != null && b.getResource("/WEB-INF/web.xml") != null).append('\n');
        resp.getWriter().write(sb.toString());
    }

    private static String pathOf(ServletContext context) {
        return context == null ? "null" : context.getContextPath();
    }

    private void call(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        String op = req.getParameter("op");
        if (op == null) {
            op = "forward";
        }
        String ctxPath = req.getParameter("ctx");
        if (ctxPath == null) {
            ctxPath = "/ctxb";
        }
        ServletContext other = req.getServletContext().getContext(ctxPath);
        if (other == null) {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("NO_OTHER:" + ctxPath);
            return;
        }
        String to = req.getParameter("to");
        if (to == null) {
            to = "/target?from=" + op;
        }
        if ("include".equals(op)) {
            resp.setContentType("text/plain;charset=UTF-8");
            PrintWriter w = resp.getWriter();
            w.print("before|");
            other.getRequestDispatcher(to).include(req, resp);
            w.print("|after;");
            w.print("uri=" + req.getRequestURI() + ";ctx=" + req.getContextPath()
                    + ";disp=" + req.getDispatcherType() + ";sc=" + req.getServletContext().getContextPath());
            w.flush();
        } else {
            other.getRequestDispatcher(to).forward(req, resp);
        }
    }

    private void target(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        ServletContext sc = req.getServletContext();
        resp.setHeader("X-Target", String.valueOf(sc.getInitParameter("who")));
        StringBuilder sb = new StringBuilder();
        sb.append("who=").append(sc.getInitParameter("who")).append('\n');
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
        sb.append("ownWho=").append(sc.getInitParameter("who")).append('\n');
        sb.append("ctxA=").append(pathOf(sc.getContext("/ctxa"))).append('\n');
        sb.append("filterRan=").append(req.getAttribute("owctest.markFilter")).append('\n');
        resp.getWriter().write(sb.toString());
    }
}
