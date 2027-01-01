package com.openweb.owc.servlet;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

/**
 * 请求门面：应用可见的 HttpServletRequest（包装内部 RequestImpl，避免直接暴露容器实现）。
 */
public final class RequestFacade extends HttpServletRequestWrapper {

    public RequestFacade(HttpServletRequest request) {
        super(request);
    }
}
