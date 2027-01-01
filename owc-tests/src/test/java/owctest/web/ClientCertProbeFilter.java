package owctest.web;

import java.io.IOException;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 测试用（2026-12-26 run-as）：在 Filter 链上记录所见的身份（应在 run-as 作用域之外 = 原始认证身份）。
 * 结果写入响应头 {@code X-Filter-Remote-User} / {@code X-Filter-Is-Admin}；响应体由目标 Servlet 写。
 */
public class ClientCertProbeFilter implements Filter {

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest req = (HttpServletRequest) request;
        HttpServletResponse resp = (HttpServletResponse) response;
        resp.setHeader("X-Filter-Remote-User", String.valueOf(req.getRemoteUser()));
        resp.setHeader("X-Filter-Is-Admin", String.valueOf(req.isUserInRole("admin")));
        chain.doFilter(request, response);
    }
}
