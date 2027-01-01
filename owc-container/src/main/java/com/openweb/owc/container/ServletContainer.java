package com.openweb.owc.container;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import com.openweb.owc.core.exception.OwcException;
import com.openweb.owc.core.lifecycle.LifecycleBase;
import com.openweb.owc.core.scheduler.DefaultScheduler;
import com.openweb.owc.core.scheduler.Scheduler;
import com.openweb.owc.servlet.ApplicationContextImpl;
import com.openweb.owc.servlet.security.Realm;

/**
 * Servlet 容器装配器：Engine → Host → Contexts 结构 + Mapper + ContainerAdapter。
 *
 * <p>两种用法：① 嵌入式单应用（构造时创建指定 contextPath 的 Context，经 {@link #servletContext()} 注册）；
 * ② 主机级运行时（{@link #forHost(String, Scheduler)}），由 owc-deployer 动态
 * {@link #addContext(String) 添加} / {@link #removeContext(String) 移除} 应用上下文。</p>
 */
public final class ServletContainer extends LifecycleBase {

    private final StandardEngine engine;
    private final StandardHost host;
    private volatile Realm realm;
    private final Mapper mapper = new Mapper();
    private final ContainerAdapter adapter;
    private final Scheduler scheduler;
    private final boolean ownsScheduler;
    private final LinkedHashMap<String, StandardContext> contexts = new LinkedHashMap<>();
    /** m1（R6）：contexts / contextAttributes 的复合操作与快照迭代锁（热部署 vs metrics/请求并发）。 */
    private final Object contextsLock = new Object();
    private final Object contextAttributesLock = new Object();
    private volatile java.util.function.Supplier<com.openweb.owc.session.SessionStore> sessionStoreFactory;
    /** 每个 Context 的会话默认值（server.json session.*；2026-12-26 第四轮；null = 沿用 ApplicationContextImpl 默认）。 */
    private volatile com.openweb.owc.servlet.SessionDefaults sessionDefaults;
    /** 每个 Context 的 ServletContext 统一属性（已存在 + 之后 addContext 创建；如 WebSocket ServerContainer）。 */
    private final LinkedHashMap<String, Object> contextAttributes = new LinkedHashMap<>();

    public ServletContainer() {
        this("", "localhost", null);
    }

    public ServletContainer(String contextPath) {
        this(contextPath, "localhost", null);
    }

    public ServletContainer(String contextPath, String hostName, Scheduler scheduler) {
        this(scheduler, hostName);
        addContext(contextPath == null ? "" : contextPath);
    }

    private ServletContainer(Scheduler scheduler, String hostName) {
        this.scheduler = scheduler != null ? scheduler : new DefaultScheduler(1);
        this.ownsScheduler = scheduler == null;
        this.engine = new StandardEngine("owc-engine", mapper);
        this.host = (StandardHost) engine.addHost(hostName == null || hostName.isEmpty() ? "localhost" : hostName);
        this.adapter = new ContainerAdapter(engine, mapper);
    }

    /**
     * 会话持久化工厂：为之后 {@link #addContext(String)} 创建的应用上下文注入 {@code SessionStore}
     * （每个 Context 独立实例，避免多个应用共享同一存储目录）。
     */
    public void setSessionStoreFactory(java.util.function.Supplier<com.openweb.owc.session.SessionStore> factory) {
        this.sessionStoreFactory = factory;
        if (factory != null) {
            // 已存在的上下文（构造时即创建的单应用模式）同样注入
            for (StandardContext context : snapshotContexts()) {
                context.setSessionStore(factory.get());
            }
        }
    }

    /**
     * 会话默认值（server.json session.*；2026-12-26 第四轮）：应用到已存在 Context 与之后 {@link #addContext}
     * 创建的 Context；在 web.xml {@code session-config} 之前生效（web.xml 显式值覆盖）。
     */
    public void setSessionDefaults(com.openweb.owc.servlet.SessionDefaults defaults) {
        this.sessionDefaults = defaults;
        if (defaults != null) {
            for (StandardContext context : snapshotContexts()) {
                context.servletContext().applySessionDefaults(defaults);
            }
        }
    }

    /** 认证 Realm（OWC-DESIGN-014）：同时作用于已存在上下文与之后 {@link #addContext} 创建的上下文。 */
    public void setRealm(Realm realm) {
        this.realm = realm;
        for (StandardContext context : snapshotContexts()) {
            context.setRealm(realm);
        }
    }

    public Realm realm() {
        return realm;
    }

    /**
     * 为已存在与之后 {@link #addContext} 创建的 Context 的 ServletContext 设置同一属性
     * （如 WebSocket 规范属性 {@code jakarta.websocket.server.ServerContainer}）；value 为 null 表示移除。
     */
    public void setContextAttribute(String name, Object value) {
        if (name == null || name.isEmpty()) {
            return;
        }
        List<StandardContext> snapshot = snapshotContexts();
        synchronized (contextAttributesLock) {
            if (value == null) {
                contextAttributes.remove(name);
            } else {
                contextAttributes.put(name, value);
            }
        }
        for (StandardContext context : snapshot) {
            context.servletContext().setAttribute(name, value);
        }
    }

    /** 主机级运行时（不含默认 Context）：供部署器动态添加应用。 */
    public static ServletContainer forHost(String hostName, Scheduler scheduler) {
        return new ServletContainer(scheduler, hostName);
    }

    /** 新增一个应用上下文（初始化/启动由调用方负责，部署器在 init/start 后调用）。 */
    public StandardContext addContext(String contextPath) {
        String cp = StandardHost.normalizeContextPath(contextPath);
        // m1：check-then-add 与 host/mapper 注册在同一锁内（并发 addContext 不产生重复/丢更新）。
        synchronized (contextsLock) {
            StandardContext existing = contexts.get(cp);
            if (existing != null) {
                return existing;
            }
            StandardContext context = new StandardContext(cp, host, mapper, scheduler);
            Realm currentRealm = realm;
            if (currentRealm != null) {
                context.setRealm(currentRealm);
            }
            java.util.function.Supplier<com.openweb.owc.session.SessionStore> factory = sessionStoreFactory;
            if (factory != null) {
                context.setSessionStore(factory.get());
            }
            synchronized (contextAttributesLock) {
                for (java.util.Map.Entry<String, Object> entry : contextAttributes.entrySet()) {
                    context.servletContext().setAttribute(entry.getKey(), entry.getValue());
                }
            }
            com.openweb.owc.servlet.SessionDefaults defaults = sessionDefaults;
            if (defaults != null) {
                context.servletContext().applySessionDefaults(defaults);
            }
            host.addContext(cp, context);
            contexts.put(cp, context);
            return context;
        }
    }

    /** 移除应用上下文（从宿主与路由中摘除；生命周期由调用方先停止/销毁）。 */
    public StandardContext removeContext(String contextPath) {
        String cp = StandardHost.normalizeContextPath(contextPath);
        synchronized (contextsLock) {
            StandardContext context = contexts.remove(cp);
            if (context != null) {
                host.removeContext(cp);
                mapper.removeContext(host.name(), cp);
            }
            return context;
        }
    }

    public StandardContext context(String contextPath) {
        synchronized (contextsLock) {
            return contexts.get(StandardHost.normalizeContextPath(contextPath));
        }
    }

    public List<StandardContext> contexts() {
        return snapshotContexts();
    }

    /** 默认上下文：根上下文（""）或首个上下文；无上下文时为 null。 */
    public StandardContext context() {
        synchronized (contextsLock) {
            StandardContext root = contexts.get("");
            if (root != null) {
                return root;
            }
            return contexts.isEmpty() ? null : contexts.values().iterator().next();
        }
    }

    /** m1：consistently 的上下文快照（避免 LinkedHashMap 迭代与并发 put/remove 的 AIOOBE）。 */
    private List<StandardContext> snapshotContexts() {
        synchronized (contextsLock) {
            return new ArrayList<>(contexts.values());
        }
    }

    public ApplicationContextImpl servletContext() {
        StandardContext context = context();
        if (context == null) {
            throw new IllegalStateException("ServletContainer has no context");
        }
        return context.servletContext();
    }

    public StandardHost host() {
        return host;
    }

    public StandardEngine engine() {
        return engine;
    }

    public ContainerAdapter adapter() {
        return adapter;
    }

    public Mapper mapper() {
        return mapper;
    }

    public String contextPath() {
        StandardContext context = context();
        return context == null ? "" : context.path();
    }

    @Override
    protected String componentName() {
        return "ServletContainer";
    }

    @Override
    protected void initInternal() throws OwcException {
        engine.init();
    }

    @Override
    protected void startInternal() throws OwcException {
        engine.start();
    }

    @Override
    protected void stopInternal() throws OwcException {
        engine.stop();
    }

    @Override
    protected void destroyInternal() throws OwcException {
        try {
            engine.destroy();
        } finally {
            if (ownsScheduler) {
                scheduler.shutdown();
            }
        }
    }
}
