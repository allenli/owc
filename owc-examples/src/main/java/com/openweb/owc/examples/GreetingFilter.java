package com.openweb.owc.examples;

import java.io.IOException;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;

/**
 * 示例 Filter：为响应添加 X-Example-Filter 头（演示 init-param 与链式调用）。
 */
public class GreetingFilter implements Filter {

    private String greeting = "owc";

    @Override
    public void init(FilterConfig filterConfig) {
        String value = filterConfig.getInitParameter("greeting");
        if (value != null && !value.isEmpty()) {
            greeting = value;
        }
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        response.setCharacterEncoding("UTF-8");
        response.setContentType("text/plain;charset=UTF-8");
        chain.doFilter(request, response);
    }

    @Override
    public void destroy() {
    }

    public String greeting() {
        return greeting;
    }
}
