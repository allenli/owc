package owctest.web;

import java.io.IOException;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 测试用：应用在 web.xml 中自行声明 {@code <url-pattern>/</url-pattern>} 的「默认 Servlet」，
 * 验证 OWC 的默认静态 Servlet 自动注册会「让位」（与 Tomcat 一致：应用声明优先）。
 */
public class CustomDefaultServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write("custom-default:" + req.getServletPath());
    }
}
