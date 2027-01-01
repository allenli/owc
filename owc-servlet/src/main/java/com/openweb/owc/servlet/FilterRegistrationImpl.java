package com.openweb.owc.servlet;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterRegistration;

/**
 * {@link FilterRegistration.Dynamic} 实现（url-pattern 与 servlet-name 映射，含 dispatcher 类型）。
 */
public final class FilterRegistrationImpl implements FilterRegistration.Dynamic {

    private final ApplicationContextImpl context;
    private final String name;
    private final String className;
    private final Class<? extends Filter> filterClass;
    private final Filter filterInstance;
    private final Map<String, String> initParams = new LinkedHashMap<>();
    private final List<UrlMapping> urlMappings = new ArrayList<>();
    private final List<NameMapping> nameMappings = new ArrayList<>();
    private final AtomicBoolean asyncSupported = new AtomicBoolean(false);

    FilterRegistrationImpl(ApplicationContextImpl context, String name, Class<? extends Filter> filterClass,
                           Filter filterInstance, String className) {
        this.context = context;
        this.name = name;
        this.filterClass = filterClass;
        this.filterInstance = filterInstance;
        this.className = className != null ? className
                : (filterClass != null ? filterClass.getName()
                : (filterInstance != null ? filterInstance.getClass().getName() : null));
    }

    private void checkNotFrozen() {
        if (context.isFrozen()) {
            throw new IllegalStateException("ServletContext has already been initialized");
        }
    }

    record UrlMapping(EnumSet<DispatcherType> types, boolean matchAfter, String pattern) {
    }

    record NameMapping(EnumSet<DispatcherType> types, boolean matchAfter, String servletName) {
    }

    @Override
    public void addMappingForUrlPatterns(EnumSet<DispatcherType> dispatcherTypes, boolean isMatchAfter,
                                         String... urlPatterns) {
        checkNotFrozen();
        if (urlPatterns == null || urlPatterns.length == 0) {
            throw new IllegalArgumentException("urlPatterns must not be empty");
        }
        EnumSet<DispatcherType> types = dispatcherTypes == null || dispatcherTypes.isEmpty()
                ? EnumSet.of(DispatcherType.REQUEST) : EnumSet.copyOf(dispatcherTypes);
        for (String pattern : urlPatterns) {
            if (!UrlPatternSupport.isCanonicalPattern(pattern)) {
                throw new IllegalArgumentException("Invalid url pattern: " + pattern);
            }
            urlMappings.add(new UrlMapping(types, isMatchAfter, pattern));
        }
    }

    @Override
    public void addMappingForServletNames(EnumSet<DispatcherType> dispatcherTypes, boolean isMatchAfter,
                                          String... servletNames) {
        checkNotFrozen();
        if (servletNames == null || servletNames.length == 0) {
            throw new IllegalArgumentException("servletNames must not be empty");
        }
        EnumSet<DispatcherType> types = dispatcherTypes == null || dispatcherTypes.isEmpty()
                ? EnumSet.of(DispatcherType.REQUEST) : EnumSet.copyOf(dispatcherTypes);
        for (String servletName : servletNames) {
            nameMappings.add(new NameMapping(types, isMatchAfter, servletName));
        }
    }

    @Override
    public Collection<String> getServletNameMappings() {
        List<String> names = new ArrayList<>();
        for (NameMapping mapping : nameMappings) {
            names.add(mapping.servletName());
        }
        return Collections.unmodifiableList(names);
    }

    @Override
    public Collection<String> getUrlPatternMappings() {
        List<String> patterns = new ArrayList<>();
        for (UrlMapping mapping : urlMappings) {
            patterns.add(mapping.pattern());
        }
        return Collections.unmodifiableList(patterns);
    }

    @Override
    public void setAsyncSupported(boolean isAsyncSupported) {
        checkNotFrozen();
        this.asyncSupported.set(isAsyncSupported);
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public String getClassName() {
        return className;
    }

    @Override
    public boolean setInitParameter(String name, String value) {
        checkNotFrozen();
        return initParams.putIfAbsent(name, value) == null;
    }

    @Override
    public String getInitParameter(String name) {
        return initParams.get(name);
    }

    @Override
    public Set<String> setInitParameters(Map<String, String> initParameters) {
        checkNotFrozen();
        Set<String> conflicts = new java.util.LinkedHashSet<>();
        for (Map.Entry<String, String> entry : initParameters.entrySet()) {
            if (initParams.putIfAbsent(entry.getKey(), entry.getValue()) != null) {
                conflicts.add(entry.getKey());
            }
        }
        return conflicts;
    }

    @Override
    public Map<String, String> getInitParameters() {
        return Collections.unmodifiableMap(initParams);
    }

    // ------------------------------------------------------------------
    // 容器内部访问
    // ------------------------------------------------------------------

    public Filter filterInstance() {
        return filterInstance;
    }

    public Class<? extends Filter> filterClass() {
        return filterClass;
    }

    public boolean asyncSupported() {
        return asyncSupported.get();
    }

    public boolean matches(String pathWithinContext, String wrapperName, DispatcherType type) {
        for (UrlMapping mapping : urlMappings) {
            if (mapping.types().contains(type) && patternMatches(mapping.pattern(), pathWithinContext)) {
                return true;
            }
        }
        for (NameMapping mapping : nameMappings) {
            if (mapping.types().contains(type) && mapping.servletName().equals(wrapperName)) {
                return true;
            }
        }
        return false;
    }

    /** 过滤器 URL pattern 匹配（与 Servlet 映射规则同源，"/" 视为默认匹配全部）。 */
    static boolean patternMatches(String pattern, String path) {
        if (pattern == null || path == null) {
            return false;
        }
        if (pattern.equals(path)) {
            return true;
        }
        if (pattern.equals("/")) {
            return true;
        }
        if (pattern.endsWith("/*")) {
            String prefix = pattern.substring(0, pattern.length() - 2);
            if (prefix.isEmpty()) {
                return true;
            }
            return path.equals(prefix) || path.startsWith(prefix + "/");
        }
        if (pattern.startsWith("*.")) {
            return path.endsWith(pattern.substring(1));
        }
        return false;
    }
}
