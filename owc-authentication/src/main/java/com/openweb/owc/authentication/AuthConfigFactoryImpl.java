package com.openweb.owc.authentication;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.security.SecurityPermission;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.security.auth.message.config.AuthConfigFactory;
import jakarta.security.auth.message.config.AuthConfigProvider;
import jakarta.security.auth.message.config.RegistrationListener;
import jakarta.security.auth.message.module.ServerAuthModule;
import jakarta.servlet.ServletContext;

/**
 * OWC 的 {@link AuthConfigFactory} 实现（Jakarta Authentication 3.0 Servlet Container Profile）。
 *
 * <p>规范 §2 / §3.3：</p>
 * <ul>
 *   <li>内存注册表：按 {@code (layer, appContext)} 至多一条注册；重复注册同一组合替换 provider 并保留
 *       registration ID，同时通知已挂接的 {@link RegistrationListener}；</li>
 *   <li>匹配优先级：exact layer+app &gt; exact layer+wildcard app &gt; wildcard layer+exact app &gt; wildcard+wildcard；</li>
 *   <li>{@code getConfigProvider(layer, appContext, listener)} 把 listener 挂接到最佳匹配注册（即使 provider 为
 *       null / 返回 null）；注册被移除或替换、或 {@link #refresh()} 时通知；</li>
 *   <li>{@code registerServerAuthModule(module, ServletContext)}：layer={@code HttpServlet}，
 *       appContext={@code getVirtualServerName() + " " + getContextPath()}；把 registration ID 写入
 *       ServletContext 属性，{@code removeServerAuthModule(context)} 依此移除；</li>
 *   <li>{@code registerConfigProvider(className, props, ...)} 用规范要求的
 *       {@code (Map, AuthConfigFactory)} 构造器（factory 参数为 null）实例化 provider，退回无参构造器；</li>
 *   <li>持久化注册（磁盘/声明式）可选：本实现仅内存。</li>
 * </ul>
 *
 * <p>默认工厂安装：OWC 在 Context 启动（ServletContextListener 之前）调用
 * {@link #installDefaultFactory()}：设置安全属性 {@code authconfigprovider.factory} 并 setFactory，
 * 因此 TCK 的 {@code @WebListener} 里的 {@code AuthConfigFactory.getFactory()} 永远非 null。</p>
 */
public final class AuthConfigFactoryImpl extends AuthConfigFactory {

    private static final String PROVIDER_REGISTRATION_PERMISSION =
            AuthConfigFactory.PROVIDER_REGISTRATION_PERMISSION_NAME;
    private static final AtomicLong REGISTRATION_SEQUENCE = new AtomicLong();
    private static final AtomicLong ID_SEQUENCE = new AtomicLong();

    private final ConcurrentHashMap<String, Registration> registrations = new ConcurrentHashMap<>();
    private final Map<Object, String> contextRegistrations = Collections.synchronizedMap(new WeakHashMap<>());
    /**
     * 尚未匹配到任何注册的 {@link RegistrationListener}（按请求的 (layer, appContext) 归组）。
     * 规范 {@code getConfigProvider} 要求「返回 null 时 listener 仍被挂接」：后续出现匹配该
     * (layer, appContext) 的注册时通知并转挂到该注册（见 {@link #attachPendingListeners(Registration)}）。
     */
    private final Map<ListenerScope, CopyOnWriteArrayList<RegistrationListener>> pendingListeners =
            new ConcurrentHashMap<>();
    private final Object writeLock = new Object();

    /**
     * 安装 OWC 默认工厂（幂等；由 OWC 容器在部署 Context/触发 listener 之前调用）。
     * 若外部应用/测试已通过 {@code setFactory} 指定了工厂，不覆盖它。
     */
    public static void installDefaultFactory() {
        synchronized (AuthConfigFactoryImpl.class) {
            String property = java.security.Security.getProperty(DEFAULT_FACTORY_SECURITY_PROPERTY);
            if (property == null || property.isBlank()) {
                java.security.Security.setProperty(DEFAULT_FACTORY_SECURITY_PROPERTY, AuthConfigFactoryImpl.class.getName());
            }
            if (AuthConfigFactory.getFactory() == null) {
                AuthConfigFactory.setFactory(new AuthConfigFactoryImpl());
            }
        }
    }

    /** 仅用于测试/清理：删除全部注册（不通知 listener）。 */
    public void clearAllRegistrations() {
        synchronized (writeLock) {
            registrations.clear();
            contextRegistrations.clear();
            pendingListeners.clear();
        }
    }

    // ------------------------------------------------------------------
    // getConfigProvider
    // ------------------------------------------------------------------

    @Override
    public AuthConfigProvider getConfigProvider(String layer, String appContext, RegistrationListener listener) {
        // listener 非 null 时与注册/替换/移除串行化：避免「刚查完无匹配、注册刚完成」时 listener
        // 既没挂到新注册、也没进 pending 而永远收不到通知的竞态。
        synchronized (writeLock) {
            Registration selected = bestMatch(layer, appContext);
            if (selected == null) {
                if (listener != null) {
                    // 规范：An argument listener is attached even if the return value is null.
                    // 同一 listener 实例只登记一次（容器对无 provider 的每个请求都会传同一个静态 listener，
                    // 否则 pending 列表会按请求无限增长）。
                    CopyOnWriteArrayList<RegistrationListener> waiters = pendingListeners.computeIfAbsent(
                            new ListenerScope(layer, appContext), k -> new CopyOnWriteArrayList<>());
                    boolean present = false;
                    for (RegistrationListener existing : waiters) {
                        if (existing == listener) {
                            present = true;
                            break;
                        }
                    }
                    if (!present) {
                        waiters.add(listener);
                    }
                }
                return null;
            }
            if (listener != null) {
                selected.addListener(listener);
            }
            return selected.provider;
        }
    }

    /**
     * 最佳匹配（规范 §3.3.3 优先级，从高到低）：
     * exact (layer, app) &gt; (null layer, exact app) &gt; (exact layer, null app) &gt; (null, null)；
     * 即 appContext 精确匹配（2 分）优先于 layer 精确匹配（1 分）——规范把「仅 appContext 匹配」排在
     * 「仅 layer 匹配」之前。同分取最新注册。null 表示通配。
     */
    private Registration bestMatch(String layer, String appContext) {
        Registration best = null;
        int bestScore = -1;
        for (Registration r : registrations.values()) {
            if (!matches(r.layer, layer) || !matches(r.appContext, appContext)) {
                continue;
            }
            // 规范优先级：exact(3) > app-only(2) > layer-only(1) > wildcard(0)。
            // 注意：app-only 必须高于 layer-only（规范 Javadoc 规则 2 先于规则 3）。
            int score = (r.layer != null && r.layer.equals(layer) ? 1 : 0)
                    + (r.appContext != null && r.appContext.equals(appContext) ? 2 : 0);
            if (score > bestScore || (score == bestScore && best != null && r.sequence > best.sequence)) {
                best = r;
                bestScore = score;
            }
        }
        return best;
    }

    private static boolean matches(String registered, String requested) {
        if (registered == null) {
            return true;
        }
        return registered.equals(requested);
    }

    // ------------------------------------------------------------------
    // registerConfigProvider (class name)
    // ------------------------------------------------------------------

    @Override
    public String registerConfigProvider(String className, Map<String, String> properties, String layer,
                                         String appContext, String description) {
        checkRegistrationPermission();
        AuthConfigProvider provider = null;
        if (className != null) {
            provider = instantiateProvider(className, properties);
        }
        Map<String, String> props = properties == null ? Map.of() : Map.copyOf(properties);
        return register(provider, className, props, layer, appContext, description, null, null);
    }

    private static AuthConfigProvider instantiateProvider(String className, Map<String, String> properties) {
        try {
            ClassLoader tccl = Thread.currentThread().getContextClassLoader();
            Class<?> type = Class.forName(className, true, tccl == null ? AuthConfigFactoryImpl.class.getClassLoader() : tccl);
            if (!AuthConfigProvider.class.isAssignableFrom(type)) {
                throw new SecurityException("Class does not implement AuthConfigProvider: " + className);
            }
            // 规范要求支持 (Map, AuthConfigFactory) 构造器，factory 参数传 null。
            try {
                Constructor<?> ctor = type.getConstructor(Map.class, AuthConfigFactory.class);
                return (AuthConfigProvider) ctor.newInstance(properties == null ? Map.of() : properties, null);
            } catch (NoSuchMethodException ignored) {
                // 退回更宽松的构造器（(Map) / 无参）
            }
            try {
                Constructor<?> ctor = type.getConstructor(Map.class);
                return (AuthConfigProvider) ctor.newInstance(properties == null ? Map.of() : properties);
            } catch (NoSuchMethodException ignored) {
                // fall through
            }
            return (AuthConfigProvider) type.getDeclaredConstructor().newInstance();
        } catch (SecurityException e) {
            throw e;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new SecurityException("AuthConfigProvider constructor failed for " + className + ": " + cause, cause);
        } catch (Exception e) {
            throw new SecurityException("Unable to instantiate AuthConfigProvider " + className + ": " + e, e);
        }
    }

    // ------------------------------------------------------------------
    // registerConfigProvider (instance)
    // ------------------------------------------------------------------

    @Override
    public String registerConfigProvider(AuthConfigProvider provider, String layer, String appContext,
                                         String description) {
        checkRegistrationPermission();
        return register(provider, provider == null ? null : provider.getClass().getName(), Map.of(),
                layer, appContext, description, null, null);
    }

    private String register(AuthConfigProvider provider, String providerClass, Map<String, String> properties,
                            String layer, String appContext, String description,
                            ServerAuthModule module, Object context) {
        synchronized (writeLock) {
            Registration existing = findByScope(layer, appContext);
            if (existing != null) {
                existing.replace(provider, providerClass, properties, description, module, context);
                existing.notifyListeners();
                return existing.id;
            }
            String id = "owc-auth-" + ID_SEQUENCE.incrementAndGet();
            Registration reg = new Registration(id, layer, appContext, description, provider, providerClass,
                    properties, module, context, REGISTRATION_SEQUENCE.incrementAndGet());
            registrations.put(id, reg);
            attachPendingListeners(reg);
            return id;
        }
    }

    /**
     * 把此前因「无匹配注册」而等待的 listener 转挂到刚出现的最佳注册并通知一次。
     * 调用方持有 {@link #writeLock}。
     */
    private void attachPendingListeners(Registration registration) {
        if (pendingListeners.isEmpty()) {
            return;
        }
        List<ListenerScope> matched = new ArrayList<>();
        for (Map.Entry<ListenerScope, CopyOnWriteArrayList<RegistrationListener>> entry : pendingListeners.entrySet()) {
            ListenerScope scope = entry.getKey();
            if (!matches(registration.layer, scope.layer())
                    || !matches(registration.appContext, scope.appContext())) {
                continue;
            }
            matched.add(scope);
            for (RegistrationListener listener : entry.getValue()) {
                registration.addListener(listener);
                try {
                    listener.notify(registration.layer, registration.appContext);
                } catch (RuntimeException ignored) {
                    // listener 失败不得破坏工厂/注册操作
                }
            }
        }
        for (ListenerScope scope : matched) {
            pendingListeners.remove(scope);
        }
    }

    private Registration findByScope(String layer, String appContext) {
        for (Registration r : registrations.values()) {
            if (Objects.equals(r.layer, layer) && Objects.equals(r.appContext, appContext)) {
                return r;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // registerServerAuthModule / removeServerAuthModule
    // ------------------------------------------------------------------

    @Override
    public String registerServerAuthModule(ServerAuthModule serverAuthModule, Object context) {
        checkRegistrationPermission();
        if (serverAuthModule == null) {
            throw new IllegalArgumentException("serverAuthModule is null");
        }
        if (!(context instanceof ServletContext servletContext)) {
            throw new IllegalArgumentException(
                    "OWC Servlet profile requires a jakarta.servlet.ServletContext context, got: "
                            + (context == null ? "null" : context.getClass().getName()));
        }
        String layer = JaspicConstants.LAYER_HTTP_SERVLET;
        String appContext = JaspicConstants.appContextID(servletContext);
        DefaultAuthConfigProvider provider = new DefaultAuthConfigProvider(serverAuthModule,
                Map.of(), layer, appContext, true);
        String id;
        synchronized (writeLock) {
            id = register(provider, DefaultAuthConfigProvider.class.getName(),
                    Map.of("module.class", serverAuthModule.getClass().getName()), layer, appContext,
                    "OWC ServerAuthModule: " + serverAuthModule.getClass().getName(), serverAuthModule, context);
            contextRegistrations.put(context, id);
        }
        // 规范：registration ID 关联到 profile-specific context —— 写入 ServletContext 属性。
        try {
            servletContext.setAttribute(JaspicConstants.SERVLET_CONTEXT_REGISTRATION_ID, id);
        } catch (RuntimeException ignored) {
            // context 已销毁/只读：WeakHashMap 兜底仍可 removeServerAuthModule。
        }
        return id;
    }

    @Override
    public void removeServerAuthModule(Object context) {
        checkRegistrationPermission();
        if (context == null) {
            return;
        }
        String id = contextRegistrations.remove(context);
        if (id == null && context instanceof ServletContext sc) {
            try {
                Object attr = sc.getAttribute(JaspicConstants.SERVLET_CONTEXT_REGISTRATION_ID);
                if (attr instanceof String s && !s.isEmpty()) {
                    id = s;
                }
            } catch (RuntimeException ignored) {
                // ignore
            }
        }
        if (id != null) {
            removeRegistration(id);
        }
        // 兜底：移除任何仍指向该 context 的注册（例如通过其他方式注册/替换后 ID 变化）。
        for (Registration r : new ArrayList<>(registrations.values())) {
            if (r.context == context) {
                removeRegistration(r.id);
            }
        }
        if (context instanceof ServletContext sc) {
            try {
                sc.setAttribute(JaspicConstants.SERVLET_CONTEXT_REGISTRATION_ID, null);
            } catch (RuntimeException ignored) {
                // ignore
            }
        }
    }

    // ------------------------------------------------------------------
    // removeRegistration / detachListener / getRegistrationIDs / getRegistrationContext / refresh
    // ------------------------------------------------------------------

    @Override
    public boolean removeRegistration(String registrationID) {
        checkRegistrationPermission();
        if (registrationID == null) {
            return false;
        }
        Registration removed;
        synchronized (writeLock) {
            removed = registrations.remove(registrationID);
        }
        if (removed == null) {
            return false;
        }
        if (removed.context != null) {
            contextRegistrations.remove(removed.context, registrationID);
            if (removed.context instanceof ServletContext sc) {
                try {
                    Object current = sc.getAttribute(JaspicConstants.SERVLET_CONTEXT_REGISTRATION_ID);
                    if (registrationID.equals(current)) {
                        sc.setAttribute(JaspicConstants.SERVLET_CONTEXT_REGISTRATION_ID, null);
                    }
                } catch (RuntimeException ignored) {
                    // ignore
                }
            }
        }
        removed.notifyListeners();
        return true;
    }

    @Override
    public String[] detachListener(RegistrationListener listener, String layer, String appContext) {
        checkRegistrationPermission();
        if (listener == null) {
            return new String[0];
        }
        // 尚未挂接到注册的 pending listener 也按同样的 layer/appContext 匹配语义移除。
        for (Map.Entry<ListenerScope, CopyOnWriteArrayList<RegistrationListener>> entry : pendingListeners.entrySet()) {
            ListenerScope scope = entry.getKey();
            if ((layer == null || Objects.equals(layer, scope.layer()))
                    && (appContext == null || Objects.equals(appContext, scope.appContext()))) {
                entry.getValue().remove(listener);
            }
        }
        List<String> detached = new ArrayList<>();
        for (Registration r : registrations.values()) {
            if ((layer == null || Objects.equals(layer, r.layer))
                    && (appContext == null || Objects.equals(appContext, r.appContext))) {
                if (r.removeListener(listener)) {
                    detached.add(r.id);
                }
            }
        }
        return detached.toArray(new String[0]);
    }

    @Override
    public String[] getRegistrationIDs(AuthConfigProvider provider) {
        List<String> ids = new ArrayList<>();
        for (Registration r : registrations.values()) {
            if (provider == null || r.provider == provider) {
                ids.add(r.id);
            }
        }
        return ids.toArray(new String[0]);
    }

    @Override
    public RegistrationContext getRegistrationContext(String registrationID) {
        if (registrationID == null) {
            return null;
        }
        Registration r = registrations.get(registrationID);
        if (r == null) {
            return null;
        }
        return new RegistrationContext() {
            @Override
            public String getMessageLayer() {
                return r.layer;
            }

            @Override
            public String getAppContext() {
                return r.appContext;
            }

            @Override
            public String getDescription() {
                return r.description;
            }

            @Override
            public boolean isPersistent() {
                return false; // 内存注册（持久化是可选的实现细节）
            }
        };
    }

    @Override
    public void refresh() {
        checkRegistrationPermission();
        // 内存实现没有持久化声明式配置需要重读；通知所有已挂接 listener 重新获取配置即可。
        for (Registration r : registrations.values()) {
            r.notifyListeners();
        }
    }

    private static void checkRegistrationPermission() {
        SecurityManager sm = System.getSecurityManager();
        if (sm != null) {
            sm.checkPermission(new SecurityPermission(PROVIDER_REGISTRATION_PERMISSION));
        }
    }

    // ------------------------------------------------------------------
    // Registration record
    // ------------------------------------------------------------------

    private static final class Registration {
        final String id;
        final String layer;
        final String appContext;
        final long sequence;
        final CopyOnWriteArrayList<RegistrationListener> listeners = new CopyOnWriteArrayList<>();

        volatile AuthConfigProvider provider;
        volatile String providerClass;
        volatile Map<String, String> properties;
        volatile String description;
        volatile ServerAuthModule module;
        volatile Object context;

        Registration(String id, String layer, String appContext, String description,
                     AuthConfigProvider provider, String providerClass, Map<String, String> properties,
                     ServerAuthModule module, Object context, long sequence) {
            this.id = id;
            this.layer = layer;
            this.appContext = appContext;
            this.description = description;
            this.provider = provider;
            this.providerClass = providerClass;
            this.properties = properties;
            this.module = module;
            this.context = context;
            this.sequence = sequence;
        }

        void replace(AuthConfigProvider provider, String providerClass, Map<String, String> properties,
                     String description, ServerAuthModule module, Object context) {
            this.provider = provider;
            this.providerClass = providerClass;
            this.properties = properties;
            this.description = description;
            this.module = module;
            this.context = context;
        }

        void addListener(RegistrationListener listener) {
            for (RegistrationListener existing : listeners) {
                if (existing == listener) {
                    return;
                }
            }
            listeners.add(listener);
        }

        boolean removeListener(RegistrationListener listener) {
            for (RegistrationListener existing : listeners) {
                if (existing == listener) {
                    return listeners.remove(existing);
                }
            }
            return false;
        }

        void notifyListeners() {
            if (listeners.isEmpty()) {
                return;
            }
            for (RegistrationListener listener : listeners) {
                try {
                    listener.notify(layer, appContext);
                } catch (RuntimeException ignored) {
                    // listener 失败不得破坏工厂/注册操作
                }
            }
        }
    }

    /** pending listener 的查询作用域（允许 null 的 layer / appContext）。 */
    private record ListenerScope(String layer, String appContext) {
    }
}
