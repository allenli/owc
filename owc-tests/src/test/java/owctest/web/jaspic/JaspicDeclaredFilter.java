package owctest.web.jaspic;

import java.io.IOException;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** web.xml 声明的 Filter：观测 SAM 包装后的 request/response 是否到达 Filter。 */
public class JaspicDeclaredFilter implements Filter {

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest req = (HttpServletRequest) request;
        HttpServletResponse resp = (HttpServletResponse) response;
        resp.getWriter().write("declared filter request isWrapped: " + req.getAttribute("isWrapped") + "\n");
        resp.getWriter().write("declared filter response isWrapped: " + resp.getHeader("isWrapped") + "\n");
        chain.doFilter(request, response);
    }
}
