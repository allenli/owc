package owctest.web;

import java.io.IOException;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 第三轮 J 评估夹具：在请求处理中（context 已初始化）调用 ServletContext 程序化注册 API，
 * 记录当前实现抛出的异常类型（既有行为：IllegalStateException；规范 Servlet 6.0 对 Servlet/Filter
 * 调用 add* 另有 UnsupportedOperationException 语义，见 docs/design/default-servlet-design.md）。
 */
public class LateRegistrationProbeServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String addServlet;
        String addFilter;
        String addListener;
        try {
            getServletContext().addServlet("late-servlet", this);
            addServlet = "ok";
        } catch (Throwable t) {
            addServlet = t.getClass().getSimpleName();
        }
        try {
            getServletContext().addFilter("late-filter", new NoopFilter());
            addFilter = "ok";
        } catch (Throwable t) {
            addFilter = t.getClass().getSimpleName();
        }
        try {
            getServletContext().addListener(new NoopListener());
            addListener = "ok";
        } catch (Throwable t) {
            addListener = t.getClass().getSimpleName();
        }
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write("addServlet=" + addServlet + ";addFilter=" + addFilter + ";addListener=" + addListener);
    }

    /** 无操作 Filter（仅用于触发 addFilter）。 */
    public static class NoopFilter implements Filter {
        @Override
        public void init(FilterConfig filterConfig) {
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, jakarta.servlet.ServletException {
            chain.doFilter(request, response);
        }

        @Override
        public void destroy() {
        }
    }

    /** 无操作 ServletContextListener（仅用于触发 addListener）。 */
    public static class NoopListener implements jakarta.servlet.ServletContextListener {
        @Override
        public void contextInitialized(jakarta.servlet.ServletContextEvent sce) {
        }

        @Override
        public void contextDestroyed(jakarta.servlet.ServletContextEvent sce) {
        }
    }
}
