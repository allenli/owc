package owctest.web;

import java.io.IOException;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

/**
 * 测试用（2026-12-25 sendfile）：把响应包装成 {@link HttpServletResponseWrapper}（模拟应用自带 GZipFilter 等），
 * 验证 DefaultServlet 的 sendfile 在「响应被应用 Filter 包装」时自动回退到字节体路径。
 */
public class ResponseWrappingFilter implements Filter {

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        chain.doFilter(request, new HttpServletResponseWrapper((HttpServletResponse) response));
    }
}
