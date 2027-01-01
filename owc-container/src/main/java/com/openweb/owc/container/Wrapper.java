package com.openweb.owc.container;

import jakarta.servlet.Servlet;

/**
 * Servlet 包装器（单个 Servlet 的容器节点）。
 */
public interface Wrapper extends Container {

    String servletName();

    Servlet servlet() throws jakarta.servlet.ServletException;

    int loadOnStartup();

    boolean asyncSupported();
}
