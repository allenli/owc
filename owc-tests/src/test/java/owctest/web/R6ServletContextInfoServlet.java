package owctest.web;

import java.io.File;
import java.io.IOException;

import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 回归夹具：输出 ServletContext 6.0 语义信息（display-name / 有效版本 / mime-mapping /
 * jakarta.servlet.context.tempdir），供 R6FixServletContextDeployIntegrationTest 断言。
 */
public class R6ServletContextInfoServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp)
            throws ServletException, IOException {
        ServletContext sc = getServletContext();
        Object tmp = sc.getAttribute("jakarta.servlet.context.tempdir");
        boolean tmpExists = tmp instanceof File f && f.isDirectory();
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().print("ctxPath=" + sc.getContextPath() + "\n"
                + "name=" + sc.getServletContextName() + "\n"
                + "version=" + sc.getEffectiveMajorVersion() + "." + sc.getEffectiveMinorVersion() + "\n"
                + "mime=" + sc.getMimeType("/a/b.class") + "\n"
                + "tempdir=" + (tmpExists ? "exists" : "missing") + "\n");
    }
}
