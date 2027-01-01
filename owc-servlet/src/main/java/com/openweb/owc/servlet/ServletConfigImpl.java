package com.openweb.owc.servlet;

import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;

/**
 * {@link ServletConfig} 实现（servlet 名 + init-param + ServletContext）。
 */
public final class ServletConfigImpl implements ServletConfig {

    private final String servletName;
    private final Map<String, String> initParams;
    private final ServletContext servletContext;

    public ServletConfigImpl(String servletName, Map<String, String> initParams, ServletContext servletContext) {
        this.servletName = servletName;
        this.initParams = Collections.unmodifiableMap(new LinkedHashMap<>(initParams));
        this.servletContext = servletContext;
    }

    @Override
    public String getServletName() {
        return servletName;
    }

    @Override
    public ServletContext getServletContext() {
        return servletContext;
    }

    @Override
    public String getInitParameter(String name) {
        return initParams.get(name);
    }

    @Override
    public Enumeration<String> getInitParameterNames() {
        return Collections.enumeration(initParams.keySet());
    }
}
