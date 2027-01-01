package com.openweb.owc.servlet;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.ServletSecurityElement;

/**
 * {@link ServletRegistration.Dynamic} 实现（程序化注册 API，Phase 4）。
 */
public final class ServletRegistrationImpl implements ServletRegistration.Dynamic {

    private static final AtomicInteger SEQ = new AtomicInteger(1);

    private final ApplicationContextImpl context;
    private final String name;
    private final String className;
    private final Class<? extends Servlet> servletClass;
    private final Servlet servletInstance;
    private final Map<String, String> initParams = new LinkedHashMap<>();
    private final LinkedHashSet<String> mappings = new LinkedHashSet<>();
    private final AtomicBoolean asyncSupported = new AtomicBoolean(false);

    private volatile int loadOnStartup = -1;
    private volatile String runAsRole;
    private volatile MultipartConfigElement multipartConfig;
    /** 2026-12-26 R6 审查 S-01（Blocker）：程序化 setServletSecurity 的约束；由 StandardContext 启动前转成 SecurityConstraint。 */
    private volatile ServletSecurityElement servletSecurity;

    ServletRegistrationImpl(ApplicationContextImpl context, String name, Class<? extends Servlet> servletClass,
                            Servlet servletInstance) {
        this.context = context;
        this.name = name;
        this.servletClass = servletClass;
        this.servletInstance = servletInstance;
        this.className = servletClass != null ? servletClass.getName()
                : (servletInstance != null ? servletInstance.getClass().getName() : null);
    }

    private void checkNotFrozen() {
        if (context.isFrozen()) {
            throw new IllegalStateException("ServletContext has already been initialized");
        }
    }

    @Override
    public Set<String> addMapping(String... urlPatterns) {
        checkNotFrozen();
        if (urlPatterns == null || urlPatterns.length == 0) {
            throw new IllegalArgumentException("urlPatterns must not be empty");
        }
        Set<String> conflicts = new LinkedHashSet<>();
        for (String pattern : urlPatterns) {
            if (!UrlPatternSupport.isCanonicalPattern(pattern)) {
                throw new IllegalArgumentException("Invalid url pattern: " + pattern);
            }
            ServletRegistrationImpl owner = context.findServletByMapping(pattern);
            if (owner != null && owner != this) {
                conflicts.add(pattern);
            }
        }
        // Servlet 6.0 ServletRegistration.addMapping：若存在冲突，返回冲突集合且不应用任何映射
        // （TCK servletcontext30/305#testAddServletNotFound 期望冲突后该 servlet 完全不可达 → 404）。
        if (conflicts.isEmpty()) {
            Collections.addAll(mappings, urlPatterns);
        }
        return conflicts;
    }

    @Override
    public Collection<String> getMappings() {
        return Collections.unmodifiableSet(mappings);
    }

    @Override
    public String getRunAsRole() {
        return runAsRole;
    }

    @Override
    public void setLoadOnStartup(int loadOnStartup) {
        checkNotFrozen();
        this.loadOnStartup = loadOnStartup;
    }

    @Override
    public Set<String> setServletSecurity(ServletSecurityElement constraint) {
        checkNotFrozen();
        if (constraint == null) {
            throw new IllegalArgumentException("constraint must not be null");
        }
        // 2026-12-26 R6 审查 S-01（Blocker）：旧实现静默 no-op 返回空集 → 匿名可访问受保护 servlet（假实现）。
        // 现暂存约束，由 StandardContext.initInternal（freeze 后、启动前）按最终 mappings 转为 SecurityConstraint；
        // 所有合法 URL 模式均可应用（不支持的模式在 addMapping 已拒绝）→ 返回空冲突集。
        this.servletSecurity = constraint;
        return Collections.emptySet();
    }

    /** 程序化安全约束（容器内部；StandardContext 启动前读取；未设置 → null）。 */
    public ServletSecurityElement servletSecurity() {
        return servletSecurity;
    }

    @Override
    public void setMultipartConfig(MultipartConfigElement multipartConfig) {
        checkNotFrozen();
        this.multipartConfig = multipartConfig;
    }

    @Override
    public void setRunAsRole(String roleName) {
        checkNotFrozen();
        this.runAsRole = roleName;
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
        Set<String> conflicts = new LinkedHashSet<>();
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

    public int loadOnStartup() {
        return loadOnStartup;
    }

    public boolean asyncSupported() {
        return asyncSupported.get();
    }

    public Class<? extends Servlet> servletClass() {
        return servletClass;
    }

    public Servlet servletInstance() {
        return servletInstance;
    }

    public MultipartConfigElement multipartConfig() {
        return multipartConfig;
    }

    public String runAsRoleValue() {
        return runAsRole;
    }

    /** 该 registration 的 servlet 名（name）。 */
    public String servletName() {
        return name;
    }

    @Override
    public String toString() {
        return "ServletRegistration[name=" + name + ", class=" + className + ", mappings=" + mappings + ']';
    }
}
