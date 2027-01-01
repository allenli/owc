package com.openweb.owc.servlet;

import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.stream.Stream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.EventListener;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterRegistration;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextAttributeEvent;
import jakarta.servlet.ServletContextAttributeListener;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.ServletRequestAttributeListener;
import jakarta.servlet.ServletRequestListener;
import jakarta.servlet.http.HttpSessionAttributeListener;
import jakarta.servlet.http.HttpSessionIdListener;
import jakarta.servlet.http.HttpSessionListener;
import jakarta.servlet.SessionCookieConfig;
import jakarta.servlet.SessionTrackingMode;
import jakarta.servlet.descriptor.JspConfigDescriptor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.core.Version;
import com.openweb.owc.session.SessionCookiePolicy;

/**
 * {@link ServletContext} 实现：上下文属性/init-param/资源视图 + 程序化注册 API
 * （addServlet/addFilter/addListener）+ 会话 Cookie 配置。
 *
 * <p>注册 API 在 context 初始化（freeze）之前可用；之后调用按规范抛 IllegalStateException。</p>
 */
public final class ApplicationContextImpl implements ServletContext {

    private static final Logger LOG = LoggerFactory.getLogger(ApplicationContextImpl.class);

    private static final Map<String, String> MIME_TYPES = buildMimeTypes();

    private final String contextPath;
    private volatile String contextName;
    private volatile ClassLoader classLoader;
    /** {@code <mime-mapping>} 自定义扩展名→MIME 类型（覆盖内置表；部署期写入）。 */
    private final ConcurrentHashMap<String, String> mimeMappings = new ConcurrentHashMap<>();
    /** 有效 Servlet 规范版本（web.xml {@code version}；无 web.xml 时 = 容器版本 6.0）。 */
    private volatile int effectiveMajorVersion = 6;
    private volatile int effectiveMinorVersion = 0;
    /** Web 应用根目录（docBase）；部署器在部署时注入；未设置时资源 API 返回 null/空。 */
    private volatile Path docBase;

    private final ConcurrentHashMap<String, Object> attributes = new ConcurrentHashMap<>();
    private final Map<String, String> initParams = new LinkedHashMap<>();
    private final Map<String, ServletRegistrationImpl> servletRegistrations = new LinkedHashMap<>();
    private final Map<String, FilterRegistrationImpl> filterRegistrations = new LinkedHashMap<>();
    private final List<EventListener> listeners = new CopyOnWriteArrayList<>();
    private final SessionCookieConfigImpl sessionCookieConfig = new SessionCookieConfigImpl();
    private final Set<SessionTrackingMode> sessionTrackingModes = EnumSet.of(SessionTrackingMode.COOKIE);

    private volatile boolean frozen;

    // ---- Servlet 6.0 §4.4 监听器/SCI 阶段语义（TCK-D D1/D2 + SCI programmatic） ----
    /** 允许通过 addListener 注册的监听器接口（ServletContextListener 仅 SCI.onStartup 或部署期可用）。 */
    private static final Set<Class<?>> CONFIG_LISTENER_INTERFACES = Set.of(
            ServletContextAttributeListener.class, ServletRequestListener.class,
            ServletRequestAttributeListener.class, HttpSessionListener.class,
            HttpSessionAttributeListener.class, HttpSessionIdListener.class);
    /** 声明式监听器（web.xml / web-fragment / @WebListener / 部署前 builder 注册）。 */
    private final Set<EventListener> declaredListeners = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** 经 TLD {@code <listener>} 注册的监听器：非 web.xml/web-fragment/@WebListener 声明 → contextInitialized 中受限。 */
    private final Set<EventListener> tldListeners = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private boolean declaredListenersMarked;
    /** 当前线程正在执行某个 ServletContextListener.contextInitialized：值=是否「程序化加入的受限监听器」。 */
    private final ThreadLocal<Boolean> listenerContext = new ThreadLocal<>();
    /** 当前线程正在执行 ServletContainerInitializer.onStartup。 */
    private final ThreadLocal<Boolean> sciStartup = new ThreadLocal<>();

    // ---- 跨 Context 派发（OWC-DESIGN-017，2026-12-25） ----
    /** ServletContext 属性：设为 true 时允许其它 Context 通过 getContext 访问本 Context（亦可 web.xml context-param）。 */
    public static final String CROSS_CONTEXT_ATTRIBUTE = "com.openweb.owc.servlet.crossContext";
    /** 等价 context-param 名（web.xml {@code <context-param>}；便于部署式应用声明）。 */
    public static final String CROSS_CONTEXT_INIT_PARAM = "owc.crossContext";
    /**
    /**
     * 系统属性：显式开关跨 Context 访问（可选；未设置时由 Context 的 crossContextAllowed 决定）。
     */
    public static final String CROSS_CONTEXT_SYSTEM_PROPERTY = "owc.crossContext";
    /** 本 Context 是否允许被其它 Context 通过 getContext 访问（Servlet 6.0 / TCK 默认允许；可用 setCrossContext(false) / 属性 / context-param / 系统属性拒绝）。 */
    private volatile boolean crossContextAllowed = true;
    /** 本 Context 的容器派发入口（StandardContext；跨 Context RequestDispatcher 用）。 */
    private volatile DispatchSupport dispatchSupport;
    /** 同 Host 的 Context 解析器（由 StandardContext 注入；输入归一化 path，返回目标 ApplicationContextImpl）。 */
    private volatile Function<String, ApplicationContextImpl> contextResolver;
    /** JSP servlet 工厂（2026-12-26，addJspFile 用）：由部署器注入（owc-servlet 不依赖 owc-jsp）。 */
    private volatile Function<String, Servlet> jspServletFactory;
    private volatile String requestCharacterEncoding;
    private volatile String responseCharacterEncoding;
    private volatile int sessionTimeoutMinutes = 30;
    /** 每 Context 活动会话上限（server.json session.maxSessionsPerContext；2026-12-26 第四轮接线；默认 10000）。 */
    private volatile int maxSessionsPerContext = 10000;
    private final List<String> declaredRoles = new CopyOnWriteArrayList<>();
    /**
     * 程序化 {@link #declareRoles(String...)} 的桥接回调（2026-12-26 第四轮）：由 StandardContext 注入
     * （→ {@code StandardContext.addSecurityRole}），使声明的角色进入 {@code securityRoles()/securityRoleSet()}
     * （{@code SecurityContext} 的 declaredRoles 来源；与 {@code @DeclareRoles}/{@code <security-role>} 同一集合）。
     * null（独立构造的 ApplicationContextImpl / 单测）→ 仅记入本地列表。
     */
    private volatile Consumer<String> declaredRoleSink;
    /** {@code <security-role-ref>}：servlet 名 → (role-name → role-link)。2026-12-25。 */
    private final Map<String, Map<String, String>> servletRoleRefs = new ConcurrentHashMap<>();

    public ApplicationContextImpl(String contextPath) {
        this(contextPath, "");
    }

    public ApplicationContextImpl(String contextPath, String contextName) {
        this.contextPath = contextPath == null ? "" : contextPath;
        this.contextName = contextName == null ? "" : contextName;
        this.classLoader = ApplicationContextImpl.class.getClassLoader();
    }

    // ------------------------------------------------------------------
    // 容器内部访问
    // ------------------------------------------------------------------

    public boolean isFrozen() {
        return frozen;
    }

    /** 部署器注入 Web 应用根目录（docBase），供 {@link #getResource} 等资源 API 使用。 */
    /**
     * 注入 JSP servlet 工厂（2026-12-26，Servlet 6.0 {@code addJspFile} 用）：由部署器（HostDeployer）在部署期设置——
     * 按 {@code jspFile} 创建配置好的 JSP servlet（webappRoot / workDir / JspOptions / taglib / property-group）。
     * owc-servlet 不依赖 owc-jsp → 以工厂注入避免模块反向依赖。
     */
    public void setJspServletFactory(Function<String, Servlet> factory) {
        this.jspServletFactory = factory;
    }

    public void setDocBase(Path docBase) {
        this.docBase = docBase == null ? null : docBase.toAbsolutePath().normalize();
    }

    public Path docBase() {
        return docBase;
    }

    public void freeze() {
        this.frozen = true;
        // 2026-12-26 R7-A4（R6 S-13）：ServletContext 初始化后 SessionCookieConfig 的 setter 必须抛 ISE。
        this.sessionCookieConfig.freeze();
    }

    // ------------------------------------------------------------------
    // 监听器/SCI 阶段（StandardContext / SciProcessor / HostDeployer 使用）
    // ------------------------------------------------------------------

    /** 快照当前已注册的监听器为「声明式」；必须在 SCI.onStartup 之前调用（之后加入的视为程序化）。 */
    public synchronized void markDeclaredListeners() {
        if (declaredListenersMarked) {
            return;
        }
        for (EventListener listener : listeners) {
            if (!tldListeners.contains(listener)) {
                declaredListeners.add(listener);
            }
        }
        declaredListenersMarked = true;
    }

    /** 部署前（initInternal 前）若未做快照（如嵌入式 builder 无 SCI 流程），则把现有监听器都视为声明式。 */
    public synchronized void markDeclaredListenersIfNeeded() {
        if (!declaredListenersMarked) {
            markDeclaredListeners();
        }
    }

    public boolean isDeclaredListener(EventListener listener) {
        return listener != null && declaredListeners.contains(listener);
    }

    /**
     * 注册 TLD {@code <listener>} 声明的监听器：与 web.xml 声明监听器一同在 contextInitialized 阶段调用，
     * 但按 Servlet 6.0 §4.4 视为「未在 web.xml/web-fragment 声明、也未标注 @WebListener」的监听器
     * （其 contextInitialized 中的程序化配置方法须抛 UnsupportedOperationException）。
     */
    public void addTldListener(String className) {
        if (className == null || className.isBlank()) {
            return;
        }
        try {
            Class<?> clazz = Class.forName(className.trim(), false, classLoader);
            if (!EventListener.class.isAssignableFrom(clazz)) {
                return;
            }
            // JSP 3.1 / Servlet 6.0 §4.4：TLD <listener> 是 web.xml 监听器的扩展，可为任意受支持的
            // 监听器接口（HttpSessionListener / ServletRequestListener / ServletContext*Listener ...），
            // 不能只接受 ServletContextListener（TCK tldres/listenerTldTest 的 TLD 监听器为 HttpSessionListener）。
            boolean supported = ServletContextListener.class.isAssignableFrom(clazz);
            for (Class<?> iface : CONFIG_LISTENER_INTERFACES) {
                if (iface.isAssignableFrom(clazz)) {
                    supported = true;
                    break;
                }
            }
            if (!supported) {
                return;
            }
            @SuppressWarnings("unchecked")
            Class<? extends EventListener> listenerClass = (Class<? extends EventListener>) clazz;
            EventListener listener = listenerClass.getDeclaredConstructor().newInstance();
            listeners.add(listener);
            tldListeners.add(listener);
        } catch (ReflectiveOperationException | LinkageError e) {
            LOG.warn("[{}] Unable to register TLD listener [{}]: {}", contextPath, className, e.toString());
        }
    }

    /** 进入/退出某监听器的 contextInitialized；restricted=true 表示程序化加入的监听器（§4.4 UOE 作用域）。 */
    public void enterListenerContext(boolean restricted) {
        listenerContext.set(restricted);
    }

    public void exitListenerContext() {
        listenerContext.remove();
    }

    /** 进入/退出 ServletContainerInitializer.onStartup（允许 addListener 注册 ServletContextListener）。 */
    public void enterSciStartup() {
        sciStartup.set(Boolean.TRUE);
    }

    public void exitSciStartup() {
        sciStartup.remove();
    }

    private boolean isSciStartup() {
        return Boolean.TRUE.equals(sciStartup.get());
    }

    /**
     * Servlet 6.0 §4.4：若 ServletContext 被传给「既未在 web.xml/web-fragment 声明、也未标注 @WebListener」
     * 的 ServletContextListener（典型：SCI 中 addListener(Class) 程序化加入的监听器），其 contextInitialized
     * 调用所有程序化配置方法必须抛 {@link UnsupportedOperationException}。
     */
    private void checkProgrammaticConfigAllowed() {
        if (Boolean.TRUE.equals(listenerContext.get())) {
            throw new UnsupportedOperationException(
                    "ServletContext programmatic configuration is not supported from the contextInitialized "
                            + "method of a ServletContextListener that was not declared in web.xml or a "
                            + "web-fragment, nor annotated with @WebListener");
        }
    }

    /**
     * 校验 addListener/createListener 的接口约束：必须实现 ServletContextAttributeListener /
     * ServletRequestListener / ServletRequestAttributeListener / HttpSessionListener /
     * HttpSessionAttributeListener / HttpSessionIdListener 之一；仅实现 ServletContextListener
     * 的类只在 SCI.onStartup 或部署期（声明式注册）允许。
     */
    private boolean isSupportedListenerType(Class<?> clazz) {
        for (Class<?> iface : CONFIG_LISTENER_INTERFACES) {
            if (iface.isAssignableFrom(clazz)) {
                return true;
            }
        }
        return ServletContextListener.class.isAssignableFrom(clazz)
                && (isSciStartup() || listenerContext.get() == null);
    }

    public List<EventListener> listeners() {
        return listeners;
    }

    public Map<String, ServletRegistrationImpl> servletRegistrationsInternal() {
        return servletRegistrations;
    }

    public Map<String, FilterRegistrationImpl> filterRegistrationsInternal() {
        return filterRegistrations;
    }

    public ServletRegistrationImpl findServletByMapping(String pattern) {
        for (ServletRegistrationImpl reg : servletRegistrations.values()) {
            if (reg.getMappings().contains(pattern)) {
                return reg;
            }
        }
        return null;
    }

    /** 把 SessionCookieConfig 转为 owc-session 的 Cookie 策略。 */
    public SessionCookiePolicy toSessionCookiePolicy() {
        String sameSite = sessionCookieConfig.getAttribute("SameSite");
        return new SessionCookiePolicy(sessionCookieConfig.getName(), sessionCookieConfig.getPath(),
                sessionCookieConfig.isHttpOnly(), sameSite == null ? "Lax" : sameSite,
                sessionCookieConfig.isSecure(), sessionCookieConfig.getDomain(),
                sessionCookieConfig.getMaxAge());
    }

    public void setContextName(String name) {
        // 部署器注入 web.xml <display-name>（ServletContext.getServletContextName）；freeze 后不可改。
        checkNotFrozen();
        if (name != null && !name.isBlank()) {
            this.contextName = name.trim();
        }
    }

    // ------------------------------------------------------------------
    // ServletContext：基础
    // ------------------------------------------------------------------

    @Override
    public String getContextPath() {
        return contextPath;
    }

    /** 容器注入：本 Context 的派发入口（跨 Context RequestDispatcher 用）。 */
    public void setDispatchSupport(DispatchSupport dispatchSupport) {
        this.dispatchSupport = dispatchSupport;
    }

    public DispatchSupport dispatchSupport() {
        return dispatchSupport;
    }

    /** 容器注入：同 Host 的 Context 解析器（输入归一化 path，如 "/ctxb" 或 "/"）。 */
    public void setContextResolver(Function<String, ApplicationContextImpl> contextResolver) {
        this.contextResolver = contextResolver;
    }

    /** 程序化开启/关闭「允许其它 Context 访问本 Context」（default false）。 */
    public void setCrossContext(boolean allowed) {
        this.crossContextAllowed = allowed;
    }

    /**
     * 本 Context 是否允许被其它 Context 通过 getContext 访问：显式属性/context-param（false 可拒绝）→
     * 程序化/容器设置字段（默认 true，Servlet 6.0 跨 Context 语义 + TCK httpsessionx）。
     */
    public boolean isCrossContextAllowed() {
        Object attr = attributes.get(CROSS_CONTEXT_ATTRIBUTE);
        if (attr != null) {
            return parseBool(String.valueOf(attr), true);
        }
        String p = initParams.get(CROSS_CONTEXT_INIT_PARAM);
        if (p != null) {
            return parseBool(p, true);
        }
        // 系统属性仅在显式设置时覆盖默认策略（可选；TCK 环境可用）。
        String sys = System.getProperty(CROSS_CONTEXT_SYSTEM_PROPERTY);
        if (sys != null && !sys.isBlank()) {
            return parseBool(sys, true);
        }
        return crossContextAllowed;
    }

    private static boolean parseBool(String raw, boolean defaultValue) {
        String v = raw == null ? "" : raw.trim();
        if (v.isEmpty()) {
            return defaultValue;
        }
        return "true".equalsIgnoreCase(v) || "1".equals(v) || "yes".equalsIgnoreCase(v);
    }

    // ---- 请求参数数量上限（Tomcat 10.1 对齐加固，2026-12-25；Servlet 6.0 / EE 10 语义：超限参数忽略） ----
    /** ServletContext 属性：请求参数总数上限（默认 10,000；<0 表示不限）。 */
    public static final String MAX_PARAMETER_COUNT_ATTRIBUTE = "com.openweb.owc.servlet.maxParameterCount";
    /** 等价 context-param 名（web.xml `<context-param>`）。 */
    public static final String MAX_PARAMETER_COUNT_INIT_PARAM = "owc.maxParameterCount";
    /** 默认最大参数总数（含查询串、表单体、multipart 表单字段与文件 part；Tomcat 10.1 默认 10,000）。 */
    public static final int DEFAULT_MAX_PARAMETER_COUNT = 10_000;

    /** 程序化覆盖（null = 未设置，继续读属性 / context-param / 默认值）。 */
    private volatile Integer maxParameterCountOverride;

    /** 程序化设置请求参数总数上限（<0 表示不限）。 */
    public void setMaxParameterCount(int max) {
        this.maxParameterCountOverride = max;
    }

    /**
     * 请求参数总数上限：程序化 override → ServletContext 属性 → {@code owc.maxParameterCount} context-param → 默认 10,000。
     * 解析失败按默认值处理；值 {@code <0} 表示不限。
     */
    public int getMaxParameterCount() {
        Integer override = maxParameterCountOverride;
        if (override != null) {
            return override;
        }
        Object attr = attributes.get(MAX_PARAMETER_COUNT_ATTRIBUTE);
        if (attr != null) {
            Integer parsed = parseParameterLimit(String.valueOf(attr));
            if (parsed != null) {
                return parsed;
            }
        }
        String p = initParams.get(MAX_PARAMETER_COUNT_INIT_PARAM);
        if (p != null) {
            Integer parsed = parseParameterLimit(p);
            if (parsed != null) {
                return parsed;
            }
        }
        return DEFAULT_MAX_PARAMETER_COUNT;
    }

    private static Integer parseParameterLimit(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public ServletContext getContext(String uripath) {
        if (uripath == null || !uripath.startsWith("/")) {
            return null;
        }
        String p = uripath;
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        if (p.equals(contextPath) || (contextPath.isEmpty() && "/".equals(p))) {
            return this;
        }
        Function<String, ApplicationContextImpl> resolver = contextResolver;
        if (resolver == null) {
            return null; // 非容器创建（或未注入解析器）→ 跨 Context 不可用
        }
        ApplicationContextImpl target;
        try {
            target = resolver.apply(p);
        } catch (RuntimeException e) {
            return null;
        }
        if (target == null) {
            return null;
        }
        if (target == this) {
            return this;
        }
        // 目标 Context 可显式拒绝跨 Context 访问（默认允许；Servlet 6.0 / TCK httpsessionx 语义）
        return target.isCrossContextAllowed() ? target : null;
    }

    @Override
    public int getMajorVersion() {
        return 6;
    }

    @Override
    public int getMinorVersion() {
        return 0;
    }

    @Override
    public int getEffectiveMajorVersion() {
        return effectiveMajorVersion;
    }

    @Override
    public int getEffectiveMinorVersion() {
        return effectiveMinorVersion;
    }

    /** 部署器注入 web.xml {@code version}（如 "5.0" → 5/0）；未声明版本时保持容器默认 6.0。 */
    public void setEffectiveVersion(String version) {
        if (version == null || version.isBlank()) {
            return;
        }
        String[] parts = version.trim().split("\\.");
        try {
            int major = Integer.parseInt(parts[0].trim());
            int minor = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : 0;
            if (major > 0) {
                this.effectiveMajorVersion = major;
                this.effectiveMinorVersion = Math.max(0, minor);
            }
        } catch (NumberFormatException ignored) {
            // 非法版本串：忽略，保持默认
        }
    }

    /** 部署器注入 web.xml {@code <mime-mapping>}（扩展名 → MIME 类型）。 */
    public void addMimeMapping(String extension, String mimeType) {
        if (extension == null || mimeType == null) {
            return;
        }
        String ext = extension.trim();
        while (ext.startsWith(".")) {
            ext = ext.substring(1);
        }
        if (!ext.isEmpty()) {
            mimeMappings.put(ext.toLowerCase(Locale.ROOT), mimeType.trim());
        }
    }

    @Override
    public String getMimeType(String file) {
        if (file == null) {
            return null;
        }
        int dot = file.lastIndexOf('.');
        if (dot < 0 || dot == file.length() - 1) {
            return null;
        }
        String ext = file.substring(dot + 1).toLowerCase(Locale.ROOT);
        String custom = mimeMappings.get(ext);
        return custom != null ? custom : MIME_TYPES.get(ext);
    }

    @Override
    public Set<String> getResourcePaths(String path) {
        if (docBase == null || path == null || !path.startsWith("/")) {
            return null;
        }
        Path dir = resolveUnderDocBase(path);
        if (dir == null || !Files.isDirectory(dir)) {
            return null;
        }
        String prefix = path.endsWith("/") ? path : path + "/";
        Set<String> result = new LinkedHashSet<>();
        try (Stream<Path> children = Files.list(dir)) {
            children.sorted().forEach(child -> {
                String name = child.getFileName().toString();
                result.add(prefix + name + (Files.isDirectory(child) ? "/" : ""));
            });
        } catch (IOException e) {
            return null;
        }
        return result;
    }

    @Override
    public URL getResource(String path) throws MalformedURLException {
        if (path == null || !path.startsWith("/")) {
            throw new MalformedURLException("path must start with '/': " + path);
        }
        if (docBase == null) {
            return null;
        }
        Path file = resolveUnderDocBase(path);
        if (file == null || !Files.exists(file)) {
            return null;
        }
        return file.toUri().toURL();
    }

    @Override
    public InputStream getResourceAsStream(String path) {
        if (docBase == null || path == null || !path.startsWith("/")) {
            return null;
        }
        Path file = resolveUnderDocBase(path);
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            return Files.newInputStream(file);
        } catch (IOException e) {
            return null;
        }
    }

    /** 把 ServletContext 路径（以 / 开头）解析为 docBase 下的规范化路径；越界（../）返回 null。 */
    private Path resolveUnderDocBase(String path) {
        if (docBase == null || path == null || !path.startsWith("/")) {
            return null;
        }
        String relative = path.replace('\\', '/');
        while (relative.startsWith("/")) {
            relative = relative.substring(1);
        }
        Path resolved = docBase.resolve(relative).normalize();
        if (!resolved.startsWith(docBase)) {
            return null;
        }
        return resolved;
    }

    @Override
    public RequestDispatcher getRequestDispatcher(String path) {
        if (path == null || !path.startsWith("/")) {
            return null;
        }
        return new RequestDispatcherImpl(path, false, this);
    }

    /**
     * 命名派发器（Servlet 6.0 §9.4）：仅解析<b>本 Context</b> 中已注册的 servlet 名；null 或未注册 →
     * {@code null}（Tomcat {@code ApplicationContext.getNamedDispatcher} 语义）。
     *
     * <p>跨 Context 命名派发（P2-10）：先经 {@link #getContext(String)} 取得同 Host 且已 opt-in 的目标
     * Context（未 opt-in → {@code getContext} 返回 null），再在目标 ServletContext 上调用本方法：
     * 返回的 {@link RequestDispatcherImpl} 绑定目标 Context（{@code context = this}），
     * {@code forward}/{@code include} 由 {@link RequestDispatcherImpl} 临时切换 ServletContext /
     * DispatchSupport 到目标 Context 并调用目标 Context 的 {@code DispatchSupport.dispatch(..., named=true)}
     * → 目标 Context 的命名 servlet 与目标 Context 的 Filter 链（按 dispatcher 声明）。命名派发不改变
     * 请求路径映射字段、无 path 安全约束（目标 servlet 无需 URL 映射）；{@code FORWARD_*} 为源请求值，
     * {@code INCLUDE_*} 为源请求值 + 目标 Context 路径。</p>
     */
    @Override
    public RequestDispatcher getNamedDispatcher(String name) {
        if (name == null || !servletRegistrations.containsKey(name)) {
            return null;
        }
        return new RequestDispatcherImpl(name, true, this);
    }

    @Override
    public void log(String msg) {
        LOG.info("[{}] {}", contextPath.isEmpty() ? "/" : contextPath, msg);
    }

    @Override
    public void log(String message, Throwable throwable) {
        LOG.error("[{}] {}", contextPath.isEmpty() ? "/" : contextPath, message, throwable);
    }

    @Override
    public String getRealPath(String path) {
        if (docBase == null || path == null || path.isEmpty()) {
            return null;
        }
        // Servlet 6.0：前导 '/' 可选（TCK GetRealPathTest："/x" 与 "x" 返回一致）。
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        // packed WAR / zipfs 语义（Tomcat StandardContext.getRealPath）：未解压直接运行（unpackWars=false，
        // docBase 挂载在 zipfs 而非默认文件系统）时没有可用的真实文件系统路径 → null；
        // getResource/getResourceAsStream/getResourcePaths 仍走 zipfs 读取，不受影响。
        if (docBase.getFileSystem() != FileSystems.getDefault()) {
            return null;
        }
        Path file = resolveUnderDocBase(path);
        if (file == null) {
            return null;
        }
        String real = file.toString();
        // Tomcat 语义（StandardContext.getRealPath）：请求路径以 "/" 结尾且该资源存在（目录）时，
        // 返回值带系统文件分隔符。真实应用大量使用 getRealPath("/") + "system/img/..." 这类拼接。
        if (path.endsWith("/") && Files.exists(file) && !real.endsWith(java.io.File.separator)) {
            real = real + java.io.File.separator;
        }
        return real;
    }

    @Override
    public String getServerInfo() {
        return Version.SERVER_INFO;
    }

    // ------------------------------------------------------------------
    // 初始化参数
    // ------------------------------------------------------------------

    @Override
    public String getInitParameter(String name) {
        if (name == null) {
            throw new NullPointerException("name is null");
        }
        return initParams.get(name);
    }

    @Override
    public Enumeration<String> getInitParameterNames() {
        return Collections.enumeration(new ArrayList<>(initParams.keySet()));
    }

    @Override
    public boolean setInitParameter(String name, String value) {
        checkProgrammaticConfigAllowed();
        if (name == null) {
            throw new NullPointerException("name is null");
        }
        if (frozen) {
            throw new IllegalStateException("ServletContext has already been initialized");
        }
        return initParams.putIfAbsent(name, value) == null;
    }

    // ------------------------------------------------------------------
    // 属性
    // ------------------------------------------------------------------

    @Override
    public Object getAttribute(String name) {
        if (name == null) {
            throw new NullPointerException("name is null");
        }
        return attributes.get(name);
    }

    @Override
    public Enumeration<String> getAttributeNames() {
        return Collections.enumeration(attributes.keySet());
    }

    @Override
    public void setAttribute(String name, Object object) {
        if (name == null) {
            throw new NullPointerException("name is null");
        }
        if (object == null) {
            removeAttribute(name);
            return;
        }
        Object old = attributes.put(name, object);
        for (EventListener listener : listeners) {
            if (listener instanceof ServletContextAttributeListener attrListener) {
                try {
                    if (old == null) {
                        attrListener.attributeAdded(new ServletContextAttributeEvent(this, name, object));
                    } else {
                        attrListener.attributeReplaced(new ServletContextAttributeEvent(this, name, old));
                    }
                } catch (RuntimeException ignored) {
                    // 监听器异常不阻断
                }
            }
        }
    }

    @Override
    public void removeAttribute(String name) {
        if (name == null) {
            return;
        }
        Object old = attributes.remove(name);
        if (old != null) {
            for (EventListener listener : listeners) {
                if (listener instanceof ServletContextAttributeListener attrListener) {
                    try {
                        attrListener.attributeRemoved(new ServletContextAttributeEvent(this, name, old));
                    } catch (RuntimeException ignored) {
                        // 监听器异常不阻断
                    }
                }
            }
        }
    }

    @Override
    public String getServletContextName() {
        return contextName;
    }

    // ------------------------------------------------------------------
    // 程序化注册：Servlet
    // ------------------------------------------------------------------

    private void checkNotFrozen() {
        if (frozen) {
            throw new IllegalStateException("ServletContext has already been initialized");
        }
    }

    @Override
    public ServletRegistration.Dynamic addServlet(String servletName, String className) {
        checkProgrammaticConfigAllowed();
        checkNotFrozen();
        validateServletName(servletName);
        try {
            Class<?> clazz = Class.forName(className, false, classLoader);
            if (!Servlet.class.isAssignableFrom(clazz)) {
                throw new IllegalArgumentException("Class " + className + " does not implement Servlet");
            }
            @SuppressWarnings("unchecked")
            Class<? extends Servlet> servletClass = (Class<? extends Servlet>) clazz;
            return addServlet(servletName, servletClass);
        } catch (ClassNotFoundException e) {
            throw new IllegalArgumentException("Servlet class not found: " + className, e);
        }
    }

    @Override
    public ServletRegistration.Dynamic addServlet(String servletName, Servlet servlet) {
        checkProgrammaticConfigAllowed();
        checkNotFrozen();
        validateServletName(servletName);
        if (servlet == null) {
            throw new IllegalArgumentException("servlet is null");
        }
        if (servletRegistrations.containsKey(servletName)) {
            return null; // 规范：同名已存在则不覆盖，返回 null
        }
        ServletRegistrationImpl registration = new ServletRegistrationImpl(this, servletName, null, servlet);
        servletRegistrations.put(servletName, registration);
        return registration;
    }

    @Override
    public ServletRegistration.Dynamic addServlet(String servletName, Class<? extends Servlet> servletClass) {
        checkProgrammaticConfigAllowed();
        checkNotFrozen();
        validateServletName(servletName);
        if (servletClass == null) {
            throw new IllegalArgumentException("servletClass is null");
        }
        if (servletRegistrations.containsKey(servletName)) {
            return null;
        }
        ServletRegistrationImpl registration = new ServletRegistrationImpl(this, servletName, servletClass, null);
        servletRegistrations.put(servletName, registration);
        return registration;
    }

    /**
     * Servlet 6.0 {@code ServletContext.addJspFile}（2026-12-26 实现；清除最后一个 PLANNED 标注）：
     * 注册一个 servlet（{@code servletName}），由 JSP 引擎固定渲染 {@code jspFile}（须以 {@code /} 开头）；
     * 调用方再经返回的 {@link ServletRegistration.Dynamic} 添加映射（与 Tomcat 语义一致：注册 JSP servlet
     * 并设 {@code jspFile} init-param；旧实现仅抛 {@code UnsupportedOperationException}）。
     */
    @Override
    public ServletRegistration.Dynamic addJspFile(String servletName, String jspFile) {
        checkProgrammaticConfigAllowed();
        checkNotFrozen();
        validateServletName(servletName);
        if (jspFile == null || !jspFile.startsWith("/")) {
            throw new IllegalArgumentException("jspFile must start with '/': " + jspFile);
        }
        if (servletRegistrations.containsKey(servletName)) {
            return null; // 规范：同名已存在则不覆盖，返回 null（与 addServlet 一致）
        }
        Function<String, Servlet> factory = jspServletFactory;
        if (factory == null) {
            throw new IllegalStateException("JSP servlet is not available in this context (no JSP engine wired)");
        }
        Servlet jsp = factory.apply(jspFile);
        if (jsp == null) {
            throw new IllegalStateException("JSP servlet factory returned null for " + jspFile);
        }
        ServletRegistrationImpl registration = new ServletRegistrationImpl(this, servletName, null, jsp);
        registration.setInitParameter("jspFile", jspFile);
        servletRegistrations.put(servletName, registration);
        return registration;
    }

    @Override
    public <T extends Servlet> T createServlet(Class<T> clazz) throws jakarta.servlet.ServletException {
        checkProgrammaticConfigAllowed();
        try {
            return clazz.getDeclaredConstructor().newInstance();
        } catch (Exception e) {
            throw new jakarta.servlet.ServletException("Failed to create servlet " + clazz.getName(), e);
        }
    }

    @Override
    public ServletRegistration getServletRegistration(String servletName) {
        checkProgrammaticConfigAllowed();
        return servletRegistrations.get(servletName);
    }

    @Override
    public Map<String, ? extends ServletRegistration> getServletRegistrations() {
        checkProgrammaticConfigAllowed();
        return Collections.unmodifiableMap(servletRegistrations);
    }

    // ------------------------------------------------------------------
    // 程序化注册：Filter
    // ------------------------------------------------------------------

    @Override
    public FilterRegistration.Dynamic addFilter(String filterName, String className) {
        checkProgrammaticConfigAllowed();
        checkNotFrozen();
        validateFilterName(filterName);
        try {
            Class<?> clazz = Class.forName(className, false, classLoader);
            if (!Filter.class.isAssignableFrom(clazz)) {
                throw new IllegalArgumentException("Class " + className + " does not implement Filter");
            }
            @SuppressWarnings("unchecked")
            Class<? extends Filter> filterClass = (Class<? extends Filter>) clazz;
            return addFilter(filterName, filterClass);
        } catch (ClassNotFoundException e) {
            throw new IllegalArgumentException("Filter class not found: " + className, e);
        }
    }

    @Override
    public FilterRegistration.Dynamic addFilter(String filterName, Filter filter) {
        checkProgrammaticConfigAllowed();
        checkNotFrozen();
        validateFilterName(filterName);
        if (filter == null) {
            throw new IllegalArgumentException("filter is null");
        }
        if (filterRegistrations.containsKey(filterName)) {
            return null;
        }
        FilterRegistrationImpl registration = new FilterRegistrationImpl(this, filterName, null, filter, null);
        filterRegistrations.put(filterName, registration);
        return registration;
    }

    @Override
    public FilterRegistration.Dynamic addFilter(String filterName, Class<? extends Filter> filterClass) {
        checkProgrammaticConfigAllowed();
        checkNotFrozen();
        validateFilterName(filterName);
        if (filterClass == null) {
            throw new IllegalArgumentException("filterClass is null");
        }
        if (filterRegistrations.containsKey(filterName)) {
            return null;
        }
        FilterRegistrationImpl registration = new FilterRegistrationImpl(this, filterName, filterClass, null, null);
        filterRegistrations.put(filterName, registration);
        return registration;
    }

    @Override
    public <T extends Filter> T createFilter(Class<T> clazz) throws jakarta.servlet.ServletException {
        checkProgrammaticConfigAllowed();
        try {
            return clazz.getDeclaredConstructor().newInstance();
        } catch (Exception e) {
            throw new jakarta.servlet.ServletException("Failed to create filter " + clazz.getName(), e);
        }
    }

    @Override
    public FilterRegistration getFilterRegistration(String filterName) {
        checkProgrammaticConfigAllowed();
        return filterRegistrations.get(filterName);
    }

    @Override
    public Map<String, ? extends FilterRegistration> getFilterRegistrations() {
        checkProgrammaticConfigAllowed();
        return Collections.unmodifiableMap(filterRegistrations);
    }

    // ------------------------------------------------------------------
    // 会话配置
    // ------------------------------------------------------------------

    @Override
    public SessionCookieConfig getSessionCookieConfig() {
        checkProgrammaticConfigAllowed();
        return sessionCookieConfig;
    }

    @Override
    public void setSessionTrackingModes(Set<SessionTrackingMode> sessionTrackingModes) {
        checkProgrammaticConfigAllowed();
        checkNotFrozen();
        if (sessionTrackingModes == null || sessionTrackingModes.isEmpty()) {
            throw new IllegalArgumentException("sessionTrackingModes must not be empty");
        }
        for (SessionTrackingMode mode : sessionTrackingModes) {
            if (mode != SessionTrackingMode.COOKIE) {
                throw new IllegalArgumentException("Only COOKIE session tracking is supported: " + mode);
            }
        }
        this.sessionTrackingModes.clear();
        this.sessionTrackingModes.add(SessionTrackingMode.COOKIE);
    }

    @Override
    public Set<SessionTrackingMode> getDefaultSessionTrackingModes() {
        return Collections.unmodifiableSet(EnumSet.of(SessionTrackingMode.COOKIE));
    }

    @Override
    public Set<SessionTrackingMode> getEffectiveSessionTrackingModes() {
        return Collections.unmodifiableSet(sessionTrackingModes);
    }

    // ------------------------------------------------------------------
    // 监听器
    // ------------------------------------------------------------------

    @Override
    public void addListener(String className) {
        checkProgrammaticConfigAllowed();
        checkNotFrozen();
        try {
            Class<?> clazz = Class.forName(className, false, classLoader);
            if (!EventListener.class.isAssignableFrom(clazz)) {
                throw new IllegalArgumentException("Class " + className + " is not an EventListener");
            }
            addListener((Class<? extends EventListener>) clazz);
        } catch (ClassNotFoundException e) {
            throw new IllegalArgumentException("Listener class not found: " + className, e);
        }
    }

    @Override
    public <T extends EventListener> void addListener(T t) {
        checkProgrammaticConfigAllowed();
        checkNotFrozen();
        if (t == null) {
            throw new IllegalArgumentException("listener is null");
        }
        if (!isSupportedListenerType(t.getClass())) {
            throw new IllegalArgumentException(
                    "Listener " + t.getClass().getName() + " does not implement a supported listener interface");
        }
        listeners.add(t);
    }

    @Override
    public void addListener(Class<? extends EventListener> listenerClass) {
        checkProgrammaticConfigAllowed();
        checkNotFrozen();
        if (listenerClass == null) {
            throw new IllegalArgumentException("listener class is null");
        }
        if (!isSupportedListenerType(listenerClass)) {
            throw new IllegalArgumentException(
                    "Listener class " + listenerClass.getName() + " does not implement a supported listener interface");
        }
        try {
            addListener(listenerClass.getDeclaredConstructor().newInstance());
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to instantiate listener " + listenerClass.getName(), e);
        }
    }

    @Override
    public <T extends EventListener> T createListener(Class<T> clazz) throws jakarta.servlet.ServletException {
        checkProgrammaticConfigAllowed();
        if (clazz == null) {
            throw new IllegalArgumentException("listener class is null");
        }
        if (!isSupportedListenerType(clazz)) {
            throw new IllegalArgumentException(
                    "Listener class " + clazz.getName() + " does not implement a supported listener interface");
        }
        try {
            return clazz.getDeclaredConstructor().newInstance();
        } catch (Exception e) {
            throw new jakarta.servlet.ServletException("Failed to create listener " + clazz.getName(), e);
        }
    }

    // ------------------------------------------------------------------
    // 其他
    // ------------------------------------------------------------------

    @Override
    public JspConfigDescriptor getJspConfigDescriptor() {
        return null;
    }

    @Override
    public ClassLoader getClassLoader() {
        return classLoader;
    }

    /** 部署器注入 WebappClassLoader（必须在 freeze 之前调用）。 */
    public void setClassLoader(ClassLoader classLoader) {
        checkNotFrozen();
        if (classLoader != null) {
            this.classLoader = classLoader;
        }
    }

    /** 设置某 servlet 的 {@code <security-role-ref>} 映射（HostDeployer 部署时写入）。 */
    public void setServletRoleRefs(String servletName, Map<String, String> refs) {
        if (servletName == null || servletName.isEmpty() || refs == null || refs.isEmpty()) {
            return;
        }
        servletRoleRefs.put(servletName, Map.copyOf(refs));
    }

    /** 取某 servlet 的 role-ref 映射；无 → null。 */
    public Map<String, String> servletRoleRefs(String servletName) {
        return servletName == null ? null : servletRoleRefs.get(servletName);
    }

    @Override
    public void declareRoles(String... roleNames) {
        checkProgrammaticConfigAllowed();
        checkNotFrozen();
        for (String role : roleNames) {
            if (role == null || role.isEmpty()) {
                throw new IllegalArgumentException("role name must not be empty");
            }
            declaredRoles.add(role);
            Consumer<String> sink = declaredRoleSink;
            if (sink != null) {
                sink.accept(role);
            }
        }
    }

    /** 由 StandardContext 注入：程序化 declareRoles → 容器安全角色集合（2026-12-26 第四轮）。 */
    public void setDeclaredRoleSink(Consumer<String> sink) {
        this.declaredRoleSink = sink;
    }

    /**
     * 应用 {@code server.json} 的 {@code session.*} 默认值（2026-12-26 第四轮接线；在 web.xml session-config
     * 之前调用 → web.xml 显式 session-timeout 覆盖）。仅允许在 Context 初始化（freeze）之前调用。
     */
    public void applySessionDefaults(SessionDefaults defaults) {
        if (defaults == null) {
            return;
        }
        checkNotFrozen();
        this.sessionTimeoutMinutes = defaults.timeoutMin();
        this.sessionCookieConfig.setName(defaults.cookieName());
        this.sessionCookieConfig.setHttpOnly(defaults.httpOnly());
        this.sessionCookieConfig.setAttribute("SameSite", defaults.sameSite());
        this.maxSessionsPerContext = defaults.maxSessionsPerContext();
    }

    /** 每 Context 活动会话上限（{@code session.maxSessionsPerContext}；默认 10000）。 */
    public int maxSessionsPerContext() {
        return maxSessionsPerContext;
    }

    @Override
    public String getVirtualServerName() {
        // 2026-12-26 R7-A4（F-m2）：host.name 接线后仍硬编码 localhost。容器（OwcServer）通过
        // ServletContainer.setContextAttribute 把配置的 host 名写入本属性（对已存在与之后 addContext 的
        // Context 均生效，含部署目录动态部署的应用）；未配置/独立构造的 Context 仍回退 "localhost"。
        Object configured = attributes.get(VIRTUAL_SERVER_NAME_ATTRIBUTE);
        if (configured instanceof String s && !s.isEmpty()) {
            return s;
        }
        return "localhost";
    }

    /** ServletContext 属性：虚拟服务器（host）名（由容器按 server.json 的 host.name 注入；默认 localhost）。 */
    public static final String VIRTUAL_SERVER_NAME_ATTRIBUTE = "com.openweb.owc.servlet.virtualServerName";

    @Override
    public int getSessionTimeout() {
        return sessionTimeoutMinutes;
    }

    @Override
    public void setSessionTimeout(int sessionTimeout) {
        checkProgrammaticConfigAllowed();
        // 2026-12-26 R6 审查 M13：Servlet 6.0 ServletContext#setSessionTimeout：
        // "If the timeout is 0 or less, the container ensures the default behavior of sessions is never to
        // time out."；且 "may only be called before the ServletContext is initialized" → 初始化后抛 ISE。
        checkNotFrozen();
        this.sessionTimeoutMinutes = sessionTimeout;
    }

    @Override
    public String getRequestCharacterEncoding() {
        return requestCharacterEncoding;
    }

    @Override
    public void setRequestCharacterEncoding(String encoding) {
        checkProgrammaticConfigAllowed();
        checkNotFrozen();
        // R8 S-20：非法/不支持的字符集名立即拒绝（原本只存字段，request 侧首次使用时才炸）。
        this.requestCharacterEncoding = validateCharacterEncoding(encoding);
    }

    @Override
    public String getResponseCharacterEncoding() {
        return responseCharacterEncoding;
    }

    @Override
    public void setResponseCharacterEncoding(String encoding) {
        checkProgrammaticConfigAllowed();
        checkNotFrozen();
        this.responseCharacterEncoding = validateCharacterEncoding(encoding);
    }

    private static String validateCharacterEncoding(String encoding) {
        if (encoding == null) {
            return null;
        }
        String trimmed = encoding.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        try {
            Charset.forName(trimmed);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Unsupported character encoding: " + encoding, e);
        }
        return trimmed;
    }

    // ------------------------------------------------------------------
    // 校验辅助
    // ------------------------------------------------------------------

    private void validateServletName(String name) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("servletName must not be null or empty");
        }
    }

    private void validateFilterName(String name) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("filterName must not be null or empty");
        }
    }

    private static Map<String, String> buildMimeTypes() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("html", "text/html");
        m.put("htm", "text/html");
        m.put("txt", "text/plain");
        m.put("css", "text/css");
        m.put("js", "text/javascript");
        m.put("mjs", "text/javascript");
        m.put("json", "application/json");
        m.put("xml", "application/xml");
        m.put("png", "image/png");
        m.put("jpg", "image/jpeg");
        m.put("jpeg", "image/jpeg");
        m.put("gif", "image/gif");
        m.put("svg", "image/svg+xml");
        m.put("ico", "image/x-icon");
        m.put("pdf", "application/pdf");
        m.put("zip", "application/zip");
        m.put("wasm", "application/wasm");
        m.put("csv", "text/csv");
        m.put("webp", "image/webp");
        return Collections.unmodifiableMap(m);
    }
}
