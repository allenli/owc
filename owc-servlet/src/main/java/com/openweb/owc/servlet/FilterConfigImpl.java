package com.openweb.owc.servlet;

import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletContext;

/**
 * {@link FilterConfig} 实现。
 */
public final class FilterConfigImpl implements FilterConfig {

    private final String filterName;
    private final ServletContext servletContext;
    private final Map<String, String> initParams;

    public FilterConfigImpl(String filterName, ServletContext servletContext, Map<String, String> initParams) {
        this.filterName = filterName;
        this.servletContext = servletContext;
        this.initParams = Collections.unmodifiableMap(new LinkedHashMap<>(initParams));
    }

    @Override
    public String getFilterName() {
        return filterName;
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
