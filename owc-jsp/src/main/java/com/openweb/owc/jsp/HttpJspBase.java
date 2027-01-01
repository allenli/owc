package com.openweb.owc.jsp;

import java.io.IOException;

import jakarta.servlet.ServletException;
import jakarta.servlet.jsp.JspException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * JSP 生成 Servlet 的基类：把 HTTP 请求直接转交 {@code _jspService}。
 */
public abstract class HttpJspBase extends HttpServlet {

    private static final long serialVersionUID = 1L;

    /**
     * JSP 页面主体（由 {@link JspTranslator} 生成的子类实现）。
     */
    public abstract void _jspService(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException, JspException;

    @Override
    protected final void service(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        try {
            _jspService(request, response);
        } catch (JspException e) {
            throw new ServletException(e.getMessage(), e);
        }
    }

    @Override
    public String getServletInfo() {
        return "OWC JSP generated servlet";
    }
}
