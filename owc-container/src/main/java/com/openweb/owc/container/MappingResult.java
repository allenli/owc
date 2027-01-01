package com.openweb.owc.container;

import jakarta.servlet.http.MappingMatch;

/**
 * 路由结果：Host → Context → Wrapper 及 servletPath/pathInfo（Servlet 映射规则）。
 */
public final class MappingResult {

    private final Host host;
    private final Context context;
    private final Wrapper wrapper;
    private final String contextPath;
    private final String servletPath;
    private final String pathInfo;
    private final String pattern;
    private final String matchValue;
    private final MappingMatch mappingMatch;
    private final boolean welcome;

    MappingResult(Host host, Context context, Wrapper wrapper, String contextPath,
                  String servletPath, String pathInfo, String pattern, String matchValue,
                  MappingMatch mappingMatch, boolean welcome) {
        this.host = host;
        this.context = context;
        this.wrapper = wrapper;
        this.contextPath = contextPath;
        this.servletPath = servletPath;
        this.pathInfo = pathInfo;
        this.pattern = pattern;
        this.matchValue = matchValue;
        this.mappingMatch = mappingMatch;
        this.welcome = welcome;
    }

    public Host host() {
        return host;
    }

    public Context context() {
        return context;
    }

    public Wrapper wrapper() {
        return wrapper;
    }

    public String contextPath() {
        return contextPath;
    }

    public String servletPath() {
        return servletPath;
    }

    public String pathInfo() {
        return pathInfo;
    }

    public String pattern() {
        return pattern;
    }

    public String matchValue() {
        return matchValue;
    }

    public MappingMatch mappingMatch() {
        return mappingMatch;
    }

    public boolean welcome() {
        return welcome;
    }

    public boolean matched() {
        return wrapper != null;
    }

    @Override
    public String toString() {
        return "MappingResult[context=" + contextPath + ", servletPath=" + servletPath
                + ", pathInfo=" + pathInfo + ", pattern=" + pattern + ", match=" + mappingMatch + ']';
    }
}
