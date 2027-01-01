package com.openweb.owc.servlet;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

/**
 * 响应门面：应用可见的 HttpServletResponse（包装内部 ResponseImpl）。
 */
public final class ResponseFacade extends HttpServletResponseWrapper {

    public ResponseFacade(HttpServletResponse response) {
        super(response);
    }
}
