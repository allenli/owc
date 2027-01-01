package owctest.web;

import java.io.IOException;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletResponse;

/** 测试用：在响应上加 `X-CtxB-Filter: yes` 头（验证跨 Context 派发会走目标 Context 的 Filter 链）。 */
public class MarkFilter implements Filter {

    @Override
    public void init(FilterConfig filterConfig) {
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        // include 派发中 setHeader 必须被容器忽略（Servlet 6.0 §8.3），故另以请求属性标记「Filter 链已执行」，
        // 目标 Servlet 回显该属性，保证 include 场景仍能证明目标 Context Filter 链确实运行。
        request.setAttribute("owctest.markFilter", "yes");
        if (response instanceof HttpServletResponse http) {
            http.setHeader("X-CtxB-Filter", "yes");
        }
        chain.doFilter(request, response);
    }

    @Override
    public void destroy() {
    }
}
