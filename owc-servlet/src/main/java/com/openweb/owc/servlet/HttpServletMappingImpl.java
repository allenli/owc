package com.openweb.owc.servlet;

import jakarta.servlet.http.HttpServletMapping;
import jakarta.servlet.http.MappingMatch;

/**
 * {@link HttpServletMapping} 实现（Servlet 4.0+）。
 */
public final class HttpServletMappingImpl implements HttpServletMapping {

    private final String matchValue;
    private final String pattern;
    private final String servletName;
    private final MappingMatch mappingMatch;

    public HttpServletMappingImpl(String matchValue, String pattern, String servletName,
                                  MappingMatch mappingMatch) {
        this.matchValue = matchValue == null ? "" : matchValue;
        this.pattern = pattern == null ? "" : pattern;
        this.servletName = servletName == null ? "" : servletName;
        this.mappingMatch = mappingMatch == null ? MappingMatch.DEFAULT : mappingMatch;
    }

    @Override
    public String getMatchValue() {
        return matchValue;
    }

    @Override
    public String getPattern() {
        return pattern;
    }

    @Override
    public String getServletName() {
        return servletName;
    }

    @Override
    public MappingMatch getMappingMatch() {
        return mappingMatch;
    }
}
