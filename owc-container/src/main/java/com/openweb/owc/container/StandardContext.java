package com.openweb.owc.container;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.HttpMethodConstraintElement;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.annotation.ServletSecurity;
import jakarta.servlet.ServletSecurityElement;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestAttributeListener;
import jakarta.servlet.ServletRequestListener;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionAttributeListener;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionIdListener;
import jakarta.servlet.http.HttpSessionListener;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.core.exception.OwcException;
import com.openweb.owc.core.lifecycle.LifecycleException;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.core.scheduler.Scheduler;
import com.openweb.owc.servlet.ApplicationContextImpl;
import com.openweb.owc.servlet.DispatchSupport;
import com.openweb.owc.servlet.FilterChainImpl;
import com.openweb.owc.servlet.FilterConfigImpl;
import com.openweb.owc.servlet.FilterRegistrationImpl;
import com.openweb.owc.servlet.RequestImpl;
import com.openweb.owc.servlet.security.Realm;
import com.openweb.owc.servlet.security.SecurityContext;
import com.openweb.owc.servlet.ResponseImpl;
import com.openweb.owc.servlet.ServletRegistrationImpl;
import com.openweb.owc.servlet.ThrowableSupport;
import com.openweb.owc.session.DefaultSessionManager;
import com.openweb.owc.session.SessionCookiePolicy;
import com.openweb.owc.session.SessionListenerSupport;
import com.openweb.owc.session.SessionManager;

/**
 * 默认 Context 实现：装配 Servlet/Filter/Listener，管理会话、错误页、欢迎文件，
 * 并实现容器内派发（forward/include/error/async）。
 */
public final class StandardContext extends ContainerBase implements Context, DispatchSupport {

    /** 容器后台任务周期（设计：lifecycle.md §7 = 10s）。 */
    private static final long BACKGROUND_PROCESS_INTERVAL_MS = 10_000L;

    private static final Logger LOG = LoggerFactory.getLogger(StandardContext.class);

    private final String contextPath;
    private final StandardHost host;
    private final Mapper mapper;
    private final Scheduler scheduler;
    private final ApplicationContextImpl servletContext;

    private final Map<String, StandardWrapper> wrappers = new LinkedHashMap<>();
    private final Map<Integer, String> errorPagesByStatus = new HashMap<>();
    private final Map<String, String> errorPagesByException = new HashMap<>();
    private final List<String> welcomeFiles = new ArrayList<>();
    private final Map<String, Filter> filters = new LinkedHashMap<>();
    /** 已加入 Mapper 的 servlet 映射（servlet 名 → url-pattern 集；增量补建避免重复/丢映射）。 */
    private final Map<String, Set<String>> registeredServletMappings = new HashMap<>();

    private final List<ServletContextListener> contextListeners = new CopyOnWriteArrayList<>();
    private final List<ServletRequestListener> requestListeners = new CopyOnWriteArrayList<>();
    private final List<ServletRequestAttributeListener> requestAttributeListeners = new CopyOnWriteArrayList<>();
    private final List<HttpSessionListener> sessionListeners = new CopyOnWriteArrayList<>();
    private final List<HttpSessionAttributeListener> sessionAttributeListeners = new CopyOnWriteArrayList<>();
    private final List<HttpSessionIdListener> sessionIdListeners = new CopyOnWriteArrayList<>();

    private volatile DefaultSessionManager sessionManager;
    private volatile com.openweb.owc.session.SessionStore sessionStore;
    /** M4：stop/undeploy/reload drain 状态与在途请求计数（覆盖整个请求生命周期直至响应提交）。 */
    private final Object drainLock = new Object();
    private volatile boolean draining;
    private int activeRequests;
    /** 已成功执行 contextInitialized 的监听器（失败启动清理时只对它们逆序 contextDestroyed）。 */
    private final List<ServletContextListener> initializedContextListeners = new CopyOnWriteArrayList<>();
    /** 默认 drain 等待上限（毫秒）；可由系统属性覆盖（Tomcat unloadDelay 语义）。 */
    private static final long UNLOAD_DELAY_MS =
            Long.getLong("owc.container.unloadDelayMs", 2000L);

    /** 会话持久化存储（Phase 6：session.persistence=file 时由 ServletContainer 注入）。 */
    public void setSessionStore(com.openweb.owc.session.SessionStore sessionStore) {
        this.sessionStore = sessionStore;
    }
    private volatile ScheduledFuture<?> backgroundFuture;

    // ---- 容器管理认证（OWC-DESIGN-014，2026-12-25） ----
    private final List<SecurityConstraint> securityConstraints = new ArrayList<>();
    /** 程序化 setServletSecurity 约束是否已转换（initInternal 只做一次；防重启重复）。 */
    private boolean programmaticSecurityApplied;
    private final List<String> securityRoles = new ArrayList<>();
    /** 不可变安全角色快照（2026-12-26 性能优化：每请求 newContext 不再 List.copyOf + Set.copyOf；addSecurityRole 时更新）。 */
    private volatile Set<String> securityRolesSnapshot = Set.of();
    private volatile LoginConfig loginConfig;
    private volatile Realm realm;
    /**
     * 主 web.xml 的 {@code metadata-complete="true"}（2026-12-26 第三轮 M-3 桥接）：由 HostDeployer.applyWebXml 写入；
     * SecurityEnforcer 读取 → 规范要求忽略 {@code @RolesAllowed}/{@code @DenyAll}/{@code @PermitAll} 等注解。
     */
    private volatile boolean metadataComplete;

    public void setMetadataComplete(boolean metadataComplete) {
        this.metadataComplete = metadataComplete;
    }

    public boolean isMetadataComplete() {
        return metadataComplete;
    }

    public StandardContext(String contextPath, StandardHost host, Mapper mapper, Scheduler scheduler) {
        super(StandardHost.normalizeContextPath(contextPath));
        this.contextPath = StandardHost.normalizeContextPath(contextPath);
        this.host = host;
        this.mapper = mapper;
        this.scheduler = scheduler;
        String name = this.contextPath.isEmpty() ? "" : this.contextPath.substring(1);
        this.servletContext = new ApplicationContextImpl(this.contextPath, name);
        // 2026-12-26 第四轮：程序化 ServletContext.declareRoles() 桥接到安全角色集合（与 @DeclareRoles/<security-role> 同源）
        this.servletContext.setDeclaredRoleSink(this::addSecurityRole);
        // 跨 Context 派发（OWC-DESIGN-017）：注入派发入口与同 Host Context 解析器
        this.servletContext.setDispatchSupport(this);
        this.servletContext.setContextResolver(this::resolveSiblingContext);
        this.welcomeFiles.add("index.html");
        this.welcomeFiles.add("index.htm");
        this.welcomeFiles.add("index.jsp");

        StandardContextValve contextValve = new StandardContextValve(this);
        contextValve.setNext(new StandardWrapperValve(this));
        // M10（R6）：SecurityEnforcer 位于 Context Pipeline 第一环（Engine 的 WAF Valve 之后），
        // 使 FORM 登录 / 401 挑战 / 22 302 与受保护 URL 均先经 WAF 检查；未认证请求仍被拒。
        SecurityValve securityValve = new SecurityValve();
        securityValve.setNext(contextValve);
        pipeline().setBasic(securityValve);
    }

    /** 上下文级认证/授权 Valve（M10）：WAF（Engine Pipeline）→ 本 Valve → Context/Wrapper Valve。 */
    private final class SecurityValve implements Valve {
        private Valve next;

        @Override
        public Valve next() {
            return next;
        }

        @Override
        public void setNext(Valve valve) {
            this.next = valve;
        }

        @Override
        public void invoke(RequestImpl request, ResponseImpl response) throws Exception {
            // SR-7：SecurityValve 在 Wrapper 的 invokeWrapper 之前运行（后者才切 webapp CL）。JASPIC SAM 的
            // validateRequest/secureResponse、CallbackHandler 与认证回调都是应用代码，必须与 Tomcat 一样
            // 以 webapp ClassLoader 为 TCCL（否则 SAM 里 ServiceLoader/Class.forName/资源加载拿到的是容器 CL）。
            ClassLoader previousTccl = Thread.currentThread().getContextClassLoader();
            ClassLoader webappCl = servletContext.getClassLoader();
            if (webappCl != null && webappCl != previousTccl) {
                Thread.currentThread().setContextClassLoader(webappCl);
            }
            try {
                invokeWithWebappContext(request, response);
            } finally {
                if (webappCl != null && webappCl != previousTccl) {
                    Thread.currentThread().setContextClassLoader(previousTccl);
                }
            }
        }

        private void invokeWithWebappContext(RequestImpl request, ResponseImpl response) throws Exception {
            SecurityContext security = SecurityEnforcer.newContext(StandardContext.this);
            request.setSecurityContext(security);
            Object attachment = request.containerAttachment();
            Wrapper target = attachment instanceof MappingResult mapping ? mapping.wrapper() : null;
            // Jakarta Authentication 3.0 Servlet Container Profile（P1/P2）：
            //   存在已注册 provider → validateRequest（公开+受保护资源都调用）→ 回调身份 → 授权 → 派发 →
            //   secureResponse；未配置 provider → JaspicSupport.prepare 返回 null → 走既有容器管理认证，行为不变。
            JaspicSupport.Prepared prepared = JaspicSupport.prepare(
                    StandardContext.this, request, response, security, target);
            if (prepared == null) {
                if (!SecurityEnforcer.enforce(StandardContext.this, request, response, security, target)) {
                    return;
                }
                Valve n = next;
                if (n != null) {
                    n.invoke(request, response);
                }
                return;
            }
            if (!prepared.dispatch()) {
                return;
            }
            JaspicSupport.enterDispatch(prepared);
            try {
                Valve n = next;
                if (n != null) {
                    n.invoke(request, response);
                }
                // 资源正常执行完毕后才调用 secureResponse（异常路径不调用）；同一 ServerAuthContext + 同一 MessageInfo。
                JaspicSupport.secureResponse(prepared);
            } finally {
                JaspicSupport.exitDispatch();
            }
        }
    }

    /** 当前 Context 是否正在 drain（stop 已开始，拒绝新请求）。 */
    public boolean isDraining() {
        return draining;
    }

    /** M4：请求进入 Context 的 drain 计数入口；stop 已开始则返回 false（调用方 503）。 */
    public boolean tryBeginRequest() {
        synchronized (drainLock) {
            if (draining) {
                return false;
            }
            activeRequests++;
            return true;
        }
    }

    public void endRequest() {
        synchronized (drainLock) {
            if (activeRequests > 0) {
                activeRequests--;
            }
            if (activeRequests == 0) {
                drainLock.notifyAll();
            }
        }
    }

    public int activeRequests() {
        synchronized (drainLock) {
            return activeRequests;
        }
    }

    /** 等待在途请求归零（有界；返回是否成功排空）。 */
    private boolean awaitDrain(long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        synchronized (drainLock) {
            while (activeRequests > 0) {
                long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remaining <= 0) {
                    return false;
                }
                try {
                    drainLock.wait(Math.min(remaining, 50L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    /** 以 WebappClassLoader 作为 TCCL 执行应用回调（M8；finally 恢复调用前 TCCL）。 */
    static void withWebappClassLoader(ClassLoader webappClassLoader, Runnable action) {
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        if (webappClassLoader != null) {
            Thread.currentThread().setContextClassLoader(webappClassLoader);
        }
        try {
            action.run();
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    // ------------------------------------------------------------------
    // 配置 API（start 前）
    // ------------------------------------------------------------------

    public StandardContext addErrorPage(int statusCode, String location) {
        validateLocation(location);
        errorPagesByStatus.put(statusCode, location);
        return this;
    }

    public StandardContext addErrorPage(Class<? extends Throwable> exceptionType, String location) {
        validateLocation(location);
        errorPagesByException.put(exceptionType.getName(), location);
        return this;
    }

    public StandardContext addWelcomeFile(String welcomeFile) {
        if (welcomeFile != null && !welcomeFile.isEmpty() && !welcomeFiles.contains(welcomeFile)) {
            welcomeFiles.add(welcomeFile);
        }
        return this;
    }

    // ---- 跨 Context 派发（OWC-DESIGN-017，2026-12-25） ----

    /** 是否允许其它 Context 通过 {@code ServletContext.getContext(path)} 访问本 Context（默认 false）。 */
    public void setCrossContext(boolean allowed) {
        servletContext.setCrossContext(allowed);
    }

    public boolean isCrossContext() {
        return servletContext.isCrossContextAllowed();
    }

    // ---- 请求参数数量上限（Tomcat 10.1 对齐加固，2026-12-25） ----

    /** 程序化设置请求参数总数上限（默认 10,000；<0 不限；超限参数忽略——Servlet 6.0 / Tomcat 10.1 语义）。 */
    public void setMaxParameterCount(int max) {
        servletContext.setMaxParameterCount(max);
    }

    public int getMaxParameterCount() {
        return servletContext.getMaxParameterCount();
    }

    /**
     * 同 Host Context 解析（最长前缀匹配）：{@code "/"} → 根 Context；{@code "/a/b"} → /a/b 上下文（若存在）否则 /a。
     * 只解析同 Host；跨 Host 永不解析。
     */
    private ApplicationContextImpl resolveSiblingContext(String uripath) {
        if (uripath == null || !uripath.startsWith("/")) {
            return null;
        }
        String candidate = uripath;
        while (true) {
            if ("/".equals(candidate)) {
                Context root = host.findContext("");
                return root instanceof StandardContext sc ? sc.servletContext : null;
            }
            Context found = host.findContext(candidate);
            if (found instanceof StandardContext sc) {
                return sc.servletContext;
            }
            int slash = candidate.lastIndexOf('/');
            if (slash <= 0) {
                return null;
            }
            candidate = candidate.substring(0, slash);
        }
    }

    // ---- 容器管理认证（OWC-DESIGN-014） ----

    /**
     * 2026-12-26 R6 审查 S-01（Blocker）：把 ServletRegistration.Dynamic.setServletSecurity 暂存的 ServletSecurityElement
     * 转为 SecurityConstraint（与 @ServletSecurity 扫描语义一致：类级默认约束以 http-method-omission 表达；每个
     * HttpMethodConstraintElement 一条带 http-method 的约束；rolesAllowed → 允许角色；空角色 + PERMIT → 不要求认证，
     * 否则 DENY；transportGuarantee 映射）。返回冲突集恒为空（所有合法映射均可应用）。
     */
    private void applyProgrammaticSecurityConstraints() {
        if (programmaticSecurityApplied) {
            return;
        }
        programmaticSecurityApplied = true;
        for (var reg : servletContext.servletRegistrationsInternal().values()) {
            ServletSecurityElement sse = reg.servletSecurity();
            if (sse == null || reg.getMappings().isEmpty()) {
                continue;
            }
            List<String> patterns = List.copyOf(reg.getMappings());
            java.util.Set<String> omissions = new java.util.LinkedHashSet<>();
            java.util.Collection<HttpMethodConstraintElement> methodConstraints = sse.getHttpMethodConstraints();
            if (methodConstraints != null) {
                for (HttpMethodConstraintElement mc : methodConstraints) {
                    if (mc != null && mc.getMethodName() != null && !mc.getMethodName().isBlank()) {
                        omissions.add(mc.getMethodName().trim());
                    }
                }
            }
            addSecurityConstraint(programmaticConstraint(patterns, java.util.Set.of(), omissions,
                    sse.getRolesAllowed(), sse.getEmptyRoleSemantic(), sse.getTransportGuarantee()));
            if (methodConstraints != null) {
                for (HttpMethodConstraintElement mc : methodConstraints) {
                    if (mc == null || mc.getMethodName() == null || mc.getMethodName().isBlank()) {
                        continue;
                    }
                    addSecurityConstraint(programmaticConstraint(patterns, java.util.Set.of(mc.getMethodName().trim()),
                            java.util.Set.of(), mc.getRolesAllowed(), mc.getEmptyRoleSemantic(),
                            mc.getTransportGuarantee()));
                }
            }
        }
    }

    private SecurityConstraint programmaticConstraint(List<String> patterns, java.util.Set<String> methods,
            java.util.Set<String> omissions, String[] roles, ServletSecurity.EmptyRoleSemantic empty,
            ServletSecurity.TransportGuarantee guarantee) {
        java.util.Set<String> roleSet = new java.util.LinkedHashSet<>();
        if (roles != null) {
            for (String r : roles) {
                if (r != null && !r.isEmpty()) {
                    roleSet.add(r);
                    if (!"*".equals(r)) {
                        addSecurityRole(r);
                    }
                }
            }
        }
        boolean authConstrained = !roleSet.isEmpty() || empty != ServletSecurity.EmptyRoleSemantic.PERMIT;
        SecurityConstraint.TransportGuarantee tg = SecurityConstraint.TransportGuarantee.NONE;
        if (guarantee == ServletSecurity.TransportGuarantee.CONFIDENTIAL) {
            tg = SecurityConstraint.TransportGuarantee.CONFIDENTIAL;
        }
        return new SecurityConstraint(patterns, methods, omissions, authConstrained, roleSet, tg);
    }

    public StandardContext addSecurityConstraint(SecurityConstraint constraint) {
        if (constraint != null) {
            securityConstraints.add(constraint);
        }
        return this;
    }

    public List<SecurityConstraint> securityConstraints() {
        return List.copyOf(securityConstraints);
    }

    public synchronized StandardContext addSecurityRole(String role) {
        if (role != null && !role.isEmpty() && !securityRoles.contains(role)) {
            securityRoles.add(role);
            // 与 add 同一把锁内更新快照（volatile 发布）→ 并发 add 不会丢更新（2026-12-26 审查 M2）
            securityRolesSnapshot = Set.copyOf(securityRoles);
        }
        return this;
    }

    public synchronized List<String> securityRoles() {
        return List.copyOf(securityRoles);
    }

    /** 不可变安全角色集合快照（包内使用；与 {@link #securityRoles()} 同锁更新，内容一致）。 */
    Set<String> securityRoleSet() {
        return securityRolesSnapshot;
    }

    public void setLoginConfig(LoginConfig loginConfig) {
        this.loginConfig = loginConfig;
    }

    public LoginConfig loginConfig() {
        return loginConfig;
    }

    /** 认证 Realm（null = 未配置；BASIC/DIGEST 无法登录）。 */
    public void setRealm(Realm realm) {
        this.realm = realm;
    }

    public Realm realm() {
        return realm;
    }

    private static void validateLocation(String location) {
        if (location == null || !location.startsWith("/")) {
            throw new IllegalArgumentException("Error page location must start with '/': " + location);
        }
    }

    public String findErrorPage(int status, Throwable failure) {
        if (failure != null) {
            java.util.Set<Throwable> visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            Throwable current = failure;
            while (current != null && visited.add(current)) {
                // 先精确匹配当前异常类；再沿父类层级找最近匹配（Servlet 6.0 §10.1；TCK heirarchyErrorMatchTest：
                // IllegalThreadStateException → 已注册的 IllegalArgumentException / IllegalStateException 错误页）。
                for (Class<?> type = current.getClass(); type != null && type != Throwable.class;
                        type = type.getSuperclass()) {
                    String location = errorPagesByException.get(type.getName());
                    if (location != null) {
                        return location;
                    }
                }
                current = ThrowableSupport.nextErrorChainLink(current);
            }
        }
        return errorPagesByStatus.get(status);
    }

    /**
     * error-page 派发时应写入 {@code jakarta.servlet.error.exception} 的异常（Servlet 6.0 §10.1 / TCK）：
     * 若异常链中某个异常（含父类层级）命中 {@code <exception-type>} 错误页，则报告该异常本身
     * （errorpage1：TestServletException 包装 TestException，但错误页按 TestServletException 注册 → 报告
     * TestServletException）；否则（如仅按 root cause TestException 命中）报告 root cause（errorpage
     * wrappedExceptionTest）。无异常映射命中（仅 status 页）也回退 root cause。
     */
    public Throwable errorPageException(Throwable failure) {
        if (failure == null) {
            return null;
        }
        Set<Throwable> visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        Throwable current = failure;
        while (current != null && visited.add(current)) {
            for (Class<?> type = current.getClass(); type != null && type != Throwable.class;
                    type = type.getSuperclass()) {
                if (errorPagesByException.containsKey(type.getName())) {
                    return current;
                }
            }
            current = ThrowableSupport.nextErrorChainLink(current);
        }
        return ThrowableSupport.rootCause(failure);
    }

    // ------------------------------------------------------------------
    // Context 接口
    // ------------------------------------------------------------------

    @Override
    public String path() {
        return contextPath;
    }

    @Override
    public ApplicationContextImpl servletContext() {
        return servletContext;
    }

    @Override
    public SessionManager sessionManager() {
        return sessionManager;
    }

    @Override
    public List<String> welcomeFiles() {
        return welcomeFiles;
    }

    public StandardHost host() {
        return host;
    }

    public List<ServletRequestListener> requestListeners() {
        return requestListeners;
    }

    public List<ServletRequestAttributeListener> requestAttributeListeners() {
        return requestAttributeListeners;
    }

    public StandardWrapper wrapper(String name) {
        return wrappers.get(name);
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    /**
     * 会话管理器使用的 Cookie 策略：未显式配置 {@code <cookie-config><path>}（或
     * {@code SessionCookieConfig.setPath}）时，把默认 Path 绑定到**本 Context** 的 contextPath
     * （而非派发时请求当前的 contextPath）。跨 Context include/forward 中目标 servlet 首次
     * {@code request.getSession(true)} 时，会话属于源 Context，Set-Cookie 的 Path 必须是源 Context 路径
     * （TCK httpsessionx invalidateHttpSessionxTest：cookie Path 为 httpsessionx2 时被客户端拒绝）。
     */
    private SessionCookiePolicy sessionCookiePolicy() {
        SessionCookiePolicy policy = servletContext.toSessionCookiePolicy();
        if (policy.path() == null) {
            policy = policy.withPath(servletContext.getContextPath());
        }
        return policy;
    }

    @Override
    protected void initInternal() throws OwcException {
        // Servlet 6.0 §4.4：ServletContext 在 contextInitialized 监听器执行期间仍可编程式注册/配置
        // （addServlet/addFilter/addListener/setInitParameter/setSessionTrackingModes/SessionCookieConfig 等）；
        // 只有所有 contextInitialized 完成之后才冻结（见 startInternal）。SCI.onStartup 在 init 之前运行，
        // 同样需要未冻结的 ServletContext。因此这里只做不依赖最终注册集合的初始化。
        servletContext.markDeclaredListenersIfNeeded();

        collectListeners();
        registerServletWrappers();

        // 会话管理器（监听器在 contextInitialized 中可能修改 SessionCookieConfig / session-timeout，
        // startInternal 会在监听器之后按最终配置刷新策略）
        DefaultSessionManager sm = new DefaultSessionManager();
        if (sessionStore != null) {
            sm.setSessionStore(sessionStore);
        }
        sm.setServletContext(servletContext);
        sm.setCookiePolicy(sessionCookiePolicy());
        sm.setDefaultMaxInactiveInterval(servletContext.getSessionTimeout() * 60);
        // 2026-12-26 第四轮：每 Context 会话上限（server.json session.maxSessionsPerContext；默认 10000）
        sm.setMaxSessions(servletContext.maxSessionsPerContext());
        sm.setListenerSupport(new SessionBridge());
        sm.init();
        this.sessionManager = sm;

        super.initInternal(); // wrappers init（无操作）
    }

    /** 从 ServletContext 的监听器集合重建分类监听器列表（幂等；contextInitialized 中新增的监听器也生效）。 */
    private void collectListeners() {
        contextListeners.clear();
        requestListeners.clear();
        requestAttributeListeners.clear();
        sessionListeners.clear();
        sessionAttributeListeners.clear();
        sessionIdListeners.clear();
        for (var listener : servletContext.listeners()) {
            if (listener instanceof ServletContextListener cl) {
                contextListeners.add(cl);
            }
            if (listener instanceof ServletRequestListener rl) {
                requestListeners.add(rl);
            }
            if (listener instanceof ServletRequestAttributeListener ral) {
                requestAttributeListeners.add(ral);
            }
            if (listener instanceof HttpSessionListener sl) {
                sessionListeners.add(sl);
            }
            if (listener instanceof HttpSessionAttributeListener sal) {
                sessionAttributeListeners.add(sal);
            }
            if (listener instanceof HttpSessionIdListener sil) {
                sessionIdListeners.add(sil);
            }
        }
    }

    /**
     * 把当前 ServletRegistration 集合映射为 Wrapper + Mapper（增量、幂等）。
     * initInternal 先为已声明的 servlet 建立映射；contextInitialized 监听器可能继续 addServlet/addMapping，
     * 因此在监听器执行后再调用一次补建新增项。
     */
    private void registerServletWrappers() throws OwcException {
        for (ServletRegistrationImpl reg : servletContext.servletRegistrationsInternal().values()) {
            StandardWrapper wrapper = wrappers.get(reg.getName());
            if (wrapper == null) {
                wrapper = new StandardWrapper(reg.getName(), reg, this);
                wrappers.put(reg.getName(), wrapper);
                try {
                    addChild(wrapper);
                } catch (ContainerException e) {
                    throw new LifecycleException("Failed to add wrapper [" + reg.getName() + "]", e);
                }
            }
            Set<String> done = registeredServletMappings.computeIfAbsent(reg.getName(),
                    k -> new java.util.HashSet<>());
            for (String pattern : reg.getMappings()) {
                if (done.add(pattern)) {
                    mapper.addWrapper(host.name(), contextPath, pattern, wrapper);
                }
            }
        }
        // 2026-12-27：JSP property-group 的 URL 模式参与路由特异性比较（JSP 3.1 §JSP.6.2）。
        // JSP Wrapper = 映射 *.jsp / *.jspx 的 servlet（自动注册的 owc-jsp 或应用声明的 JSP servlet）。
        if (!jspPropertyGroupPatterns.isEmpty()) {
            StandardWrapper jspWrapper = null;
            for (ServletRegistrationImpl reg : servletContext.servletRegistrationsInternal().values()) {
                java.util.Collection<String> mappings = reg.getMappings();
                if (mappings.contains("*.jsp") || mappings.contains("*.jspx")) {
                    StandardWrapper w = wrappers.get(reg.getName());
                    if (w != null) {
                        jspWrapper = w;
                        break;
                    }
                }
            }
            if (jspWrapper != null) {
                for (String p : jspPropertyGroupPatterns) {
                    if (registeredJspPropertyGroups.add(p + "|" + jspWrapper.name())) {
                        mapper.addJspPropertyGroupMapping(host.name(), contextPath, p, jspWrapper);
                    }
                }
            }
        }
    }

    /** JSP property-group URL patterns（web.xml，2026-12-27）：参与 Mapper 特异性比较，JSP 页面优先于同等/较弱 servlet 映射。 */
    private final List<String> jspPropertyGroupPatterns = new ArrayList<>();
    private final Set<String> registeredJspPropertyGroups = new java.util.HashSet<>();

    /** 设置 web.xml jsp-property-group 的 URL 模式（HostDeployer 在部署期调用；可多次覆盖）。 */
    public void setJspPropertyGroupPatterns(List<String> patterns) {
        jspPropertyGroupPatterns.clear();
        if (patterns != null) {
            for (String p : patterns) {
                if (p != null && !p.isBlank()) {
                    jspPropertyGroupPatterns.add(p.trim());
                }
            }
        }
    }

    /** 监听器 contextInitialized 后按最终配置刷新会话管理器策略（freeze 前允许修改）。 */
    private void refreshSessionManagerConfig() {
        DefaultSessionManager sm = this.sessionManager;
        if (sm == null) {
            return;
        }
        sm.setCookiePolicy(sessionCookiePolicy());
        sm.setDefaultMaxInactiveInterval(servletContext.getSessionTimeout() * 60);
        sm.setMaxSessions(servletContext.maxSessionsPerContext());
    }

    /**
     * Filter 实例化 + init —— 必须在 {@link ServletContextListener#contextInitialized} 之后
     * （Servlet 6.0 §6.2/§10：监听器初始化 → Filter.init → load-on-startup Servlet）。
     * 例：Spring 的 ContextLoaderListener 在 contextInitialized 建立 ApplicationContext，
     * Struts 的 StrutsPrepareAndExecuteFilter.init 会用到它；若 Filter.init 早于监听器 → NPE。
     */
    private void initFilters() throws OwcException {
        for (FilterRegistrationImpl reg : servletContext.filterRegistrationsInternal().values()) {
            Filter filter = reg.filterInstance();
            if (filter == null) {
                try {
                    filter = reg.filterClass().getDeclaredConstructor().newInstance();
                } catch (Exception e) {
                    throw new LifecycleException("Failed to create filter [" + reg.getName() + "]", e);
                }
            }
            try {
                filter.init(new FilterConfigImpl(reg.getName(), servletContext, reg.getInitParameters()));
            } catch (ServletException e) {
                throw new LifecycleException("Failed to initialize filter [" + reg.getName() + "]", e);
            }
            filters.put(reg.getName(), filter);
        }
    }

    @Override
    protected void startInternal() throws OwcException {
        synchronized (drainLock) {
            draining = false;
            activeRequests = 0;
        }
        initializedContextListeners.clear();
        ClassLoader previousTccl = Thread.currentThread().getContextClassLoader();
        ClassLoader webappCl = servletContext.getClassLoader();
        if (webappCl != null) {
            Thread.currentThread().setContextClassLoader(webappCl);
        }
        try {
            // Jakarta Authentication 3.0：在 ServletContextListener（含 TCK @WebListener 的 SAM 自动注册）之前
            // 安装默认 AuthConfigFactory（设置 authconfigprovider.factory 安全属性 + setFactory 单例）。
            try {
                com.openweb.owc.authentication.AuthConfigFactoryImpl.installDefaultFactory();
            } catch (RuntimeException | LinkageError e) {
                LOG.warn("Unable to install default JASPIC AuthConfigFactory: {}", e.toString());
            }
            ServletContextEvent event = new ServletContextEvent(servletContext);
            for (ServletContextListener listener : contextListeners) {
                // 通过 SCI / 其他监听器编程式加入的监听器不是「声明式」监听器：其 contextInitialized
                // 中的程序化配置方法按 Servlet 6.0 §4.4 必须抛 UnsupportedOperationException；
                // web.xml / web-fragment / @WebListener 声明的监听器则允许注册与配置。
                boolean restricted = !servletContext.isDeclaredListener(listener);
                servletContext.enterListenerContext(restricted);
                try {
                    listener.contextInitialized(event);
                } catch (RuntimeException e) {
                    LOG.error("ServletContextListener.contextInitialized failed", e);
                    throw new LifecycleException("contextInitialized failed: " + e.getMessage(), e);
                } finally {
                    servletContext.exitListenerContext();
                }
                // 只有成功完成 contextInitialized 的监听器才会在清理/停止时收到 contextDestroyed。
                initializedContextListeners.add(listener);
            }

            // 所有 contextInitialized 完成 → ServletContext 才是「已初始化」：此后 add*/set* 抛 ISE，
            // SessionCookieConfig 也不可再修改（Servlet 6.0 ServletContext Javadoc）。
            servletContext.freeze();
            // 2026-12-26 R6 审查 S-01：程序化 ServletRegistration.setServletSecurity 的约束在 freeze 后按最终 mappings 生效。
            applyProgrammaticSecurityConstraints();
            // 监听器可能注册了新 Servlet/Filter/Listener：重建监听器分类并补建 Wrapper/Mapper。
            collectListeners();
            registerServletWrappers();
            refreshSessionManagerConfig();

            // m4（R6）：会话恢复（restoreSessions → HttpSessionActivationListener.sessionDidActivate）
            // 必须在 contextInitialized 之后执行，应用初始化（Spring 等）先就绪。
            sessionManager.start();

            // Servlet 规范顺序：contextInitialized → Filter.init → load-on-startup Servlet
            initFilters();

            super.startInternal();

            // load-on-startup
            List<StandardWrapper> ordered = new ArrayList<>(wrappers.values());
            ordered.sort(Comparator.comparingInt(StandardWrapper::loadOnStartup));
            for (StandardWrapper wrapper : ordered) {
                if (wrapper.loadOnStartup() >= 0) {
                    try {
                        wrapper.load();
                    } catch (ServletException e) {
                        throw new LifecycleException("Failed to load servlet [" + wrapper.name() + "]", e);
                    }
                }
            }

            if (scheduler != null) {
                // 设计（lifecycle.md §7）：容器后台任务（会话清理等）周期 10s（统一走全局 Scheduler）
                backgroundFuture = scheduler.scheduleAtFixedRate(this::backgroundProcess,
                        BACKGROUND_PROCESS_INTERVAL_MS, BACKGROUND_PROCESS_INTERVAL_MS, TimeUnit.MILLISECONDS);
            }
            LOG.info("Context [{}] started (servlets={}, filters={}, listeners={})",
                    contextPath.isEmpty() ? "/" : contextPath, wrappers.size(), filters.size(),
                    contextListeners.size() + requestListeners.size() + sessionListeners.size());
        } catch (Throwable t) {
            // M5（R6）：启动失败 → 回滚清理已初始化的组件（监听器逆序 contextDestroyed、filter/servlet
            // destroy、sessionManager stop/destroy、后台任务取消），不留给 FAILED 态“半销毁”。
            cleanupPartialStart();
            if (t instanceof OwcException oe) {
                throw oe;
            }
            if (t instanceof Error err) {
                throw err;
            }
            throw new LifecycleException("Context [" + contextPath + "] start failed: " + t, t);
        } finally {
            Thread.currentThread().setContextClassLoader(previousTccl);
        }
    }

    /** 启动失败时的对称清理（幂等；不改变 Context 生命周期状态，由 LifecycleBase 置 FAILED）。 */
    private void cleanupPartialStart() {
        ScheduledFuture<?> future = backgroundFuture;
        if (future != null) {
            future.cancel(false);
            backgroundFuture = null;
        }
        ClassLoader webappCl = servletContext.getClassLoader();
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        if (webappCl != null) {
            Thread.currentThread().setContextClassLoader(webappCl);
        }
        try {
            destroyFiltersAndServlets();
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
        stopSessionManager();
        notifyContextDestroyed();
    }

    /** 逆序销毁所有已加载 Servlet 与已初始化 Filter（幂等）。 */
    private void destroyFiltersAndServlets() {
        List<StandardWrapper> wrapperList = new ArrayList<>(wrappers.values());
        for (int i = wrapperList.size() - 1; i >= 0; i--) {
            try {
                wrapperList.get(i).destroyServlet();
            } catch (RuntimeException e) {
                LOG.warn("Servlet destroy failed [{}]: {}", wrapperList.get(i).name(), e.toString());
            }
        }
        List<Map.Entry<String, Filter>> filterList = new ArrayList<>(filters.entrySet());
        for (int i = filterList.size() - 1; i >= 0; i--) {
            try {
                filterList.get(i).getValue().destroy();
            } catch (RuntimeException e) {
                LOG.warn("Filter.destroy failed [{}]: {}", filterList.get(i).getKey(), e.toString());
            }
        }
        filters.clear();
    }

    /** 停止 sessionManager（不销毁：允许 Context stop → start 重启复用；M6：sessionDestroyed 先于 contextDestroyed）。 */
    private void stopSessionManager() {
        DefaultSessionManager sm = sessionManager;
        if (sm == null) {
            return;
        }
        try {
            if (sm.getState() == com.openweb.owc.core.lifecycle.LifecycleState.STARTED) {
                sm.stop();
            }
        } catch (LifecycleException e) {
            LOG.warn("SessionManager stop failed: {}", e.getMessage());
        }
    }

    /** 销毁 sessionManager（按当前状态安全转移；M5：FAILED/INITIALIZED/STOPPED 也回收）。 */
    private void destroySessionManager() {
        DefaultSessionManager sm = sessionManager;
        if (sm == null) {
            return;
        }
        try {
            if (sm.getState() == com.openweb.owc.core.lifecycle.LifecycleState.STARTED) {
                sm.stop();
            }
            LifecycleState st = sm.getState();
            if (st == LifecycleState.STOPPED || st == LifecycleState.FAILED
                    || st == LifecycleState.INITIALIZED) {
                sm.destroy();
            }
        } catch (LifecycleException e) {
            LOG.warn("SessionManager stop/destroy failed: {}", e.getMessage());
        }
    }

    /** 逆序通知已初始化的 contextListeners（幂等；每监听器只通知一次）。 */
    private void notifyContextDestroyed() {
        if (!initializedContextListeners.isEmpty()) {
            ServletContextEvent event = new ServletContextEvent(servletContext);
            ClassLoader webappCl = servletContext.getClassLoader();
            ClassLoader previous = Thread.currentThread().getContextClassLoader();
            if (webappCl != null) {
                Thread.currentThread().setContextClassLoader(webappCl);
            }
            try {
                List<ServletContextListener> snapshot = new ArrayList<>(initializedContextListeners);
                initializedContextListeners.clear();
                for (int i = snapshot.size() - 1; i >= 0; i--) {
                    try {
                        snapshot.get(i).contextDestroyed(event);
                    } catch (RuntimeException e) {
                        LOG.warn("ServletContextListener.contextDestroyed failed: {}", e.toString());
                    }
                }
            } finally {
                Thread.currentThread().setContextClassLoader(previous);
            }
        }
        // Jakarta Authentication：context 结束 → 移除通过 registerServerAuthModule 为该 ServletContext
        // 注册的 ServerAuthModule/provider（规范：removeServerAuthModule 在 context 结束时调用）。
        try {
            com.openweb.owc.authentication.AuthConfigFactoryImpl.installDefaultFactory();
            jakarta.security.auth.message.config.AuthConfigFactory factory =
                    jakarta.security.auth.message.config.AuthConfigFactory.getFactory();
            if (factory != null) {
                factory.removeServerAuthModule(servletContext);
            }
        } catch (RuntimeException | LinkageError e) {
            LOG.warn("Unable to remove JASPIC ServerAuthModule registration on context destroy: {}", e.toString());
        }
    }

    @Override
    protected void stopInternal() throws OwcException {
        ScheduledFuture<?> future = backgroundFuture;
        if (future != null) {
            future.cancel(false);
            backgroundFuture = null;
        }
        // M4（R6）：先关闭请求入口并等待在途请求（含 service()/异步等待/错误页/响应提交）完成，
        // 超时（默认 2s，可 -Dowc.container.unloadDelayMs 覆盖）后记录告警并继续销毁（有界兜底）。
        synchronized (drainLock) {
            draining = true;
        }
        boolean drained = awaitDrain(UNLOAD_DELAY_MS);
        if (!drained) {
            LOG.warn("Context [{}] stop: {} in-flight request(s) still active after {} ms; proceeding with destroy",
                    contextPath.isEmpty() ? "/" : contextPath, activeRequests(), UNLOAD_DELAY_MS);
        }
        // M8（R6）：销毁回调（servlet.destroy / filter.destroy / sessionDestroyed / contextDestroyed）
        // 全部以 WebappClassLoader 为 TCCL。M6：顺序为 servlet(逆序) → filter(逆序) →
        // sessionManager.stop()（sessionDestroyed 逆序）→ contextDestroyed（逆序）。
        ClassLoader previousTccl = Thread.currentThread().getContextClassLoader();
        ClassLoader webappCl = servletContext.getClassLoader();
        if (webappCl != null) {
            Thread.currentThread().setContextClassLoader(webappCl);
        }
        try {
            destroyFiltersAndServlets();
            stopSessionManager();
            notifyContextDestroyed();
        } finally {
            Thread.currentThread().setContextClassLoader(previousTccl);
        }
        super.stopInternal();
    }

    @Override
    protected void destroyInternal() throws OwcException {
        ScheduledFuture<?> future = backgroundFuture;
        if (future != null) {
            future.cancel(false);
            backgroundFuture = null;
        }
        // M5（R6）：FAILED / INITIALIZED / STOPPED 的 destroy 均执行对称清理（幂等；已清理则无操作）。
        // 这保证启动失败（listener/filter/servlet 已初始化、sessionManager STARTED）不会半销毁。
        ClassLoader previousTccl = Thread.currentThread().getContextClassLoader();
        ClassLoader webappCl = servletContext.getClassLoader();
        if (webappCl != null) {
            Thread.currentThread().setContextClassLoader(webappCl);
        }
        try {
            destroyFiltersAndServlets();
            destroySessionManager();
            notifyContextDestroyed();
        } finally {
            Thread.currentThread().setContextClassLoader(previousTccl);
        }
        super.destroyInternal();
    }

    @Override
    public void backgroundProcess() {
        DefaultSessionManager sm = sessionManager;
        if (sm != null && sm.getState() == com.openweb.owc.core.lifecycle.LifecycleState.STARTED) {
            // M8：后台过期线程触发 sessionDestroyed/valueUnbound 等应用回调时必须使用 WebappClassLoader。
            withWebappClassLoader(servletContext.getClassLoader(), () -> {
                try {
                    sm.backgroundProcess();
                } catch (RuntimeException e) {
                    LOG.debug("session backgroundProcess error: {}", e.toString());
                }
            });
        }
        super.backgroundProcess();
    }

    // ------------------------------------------------------------------
    // 派发（DispatchSupport）
    // ------------------------------------------------------------------

    @Override
    public void dispatch(RequestImpl request, ResponseImpl response, String target,
                         DispatcherType type, boolean named) throws ServletException, IOException {
        dispatch(request, response, request.facade(), response.facade(), target, type, named);
    }

    /**
     * 派发并保留调用方传入的 request/response 包装器（forward/include）：
     * 规范要求把传入的（可能是 Filter 注册的包装）对象交给目标资源，过滤器包装器必须能贯穿派发。
     */
    @Override
    public void dispatch(RequestImpl request, ResponseImpl response,
                         ServletRequest dispatchRequest, ServletResponse dispatchResponse,
                         String target, DispatcherType type, boolean named)
            throws ServletException, IOException {
        if (target == null) {
            throw new ServletException("Dispatch target is null");
        }
        request.setDispatcherType(type);
        StandardWrapper wrapper;
        String fullPath = null;
        String queryPart = null;

        if (named) {
            wrapper = wrappers.get(target);
            if (wrapper == null) {
                throw new ServletException("No servlet named [" + target + "]");
            }
        } else {
            int q = target.indexOf('?');
            String pathPart = q >= 0 ? target.substring(0, q) : target;
            queryPart = q >= 0 ? target.substring(q + 1) : null;
            if (pathPart.isEmpty()) {
                pathPart = "/";
            }
            if (!pathPart.startsWith("/")) {
                throw new ServletException("Dispatch path must start with '/': " + target);
            }
            fullPath = contextPath.isEmpty() ? pathPart
                    : (pathPart.equals(contextPath) || pathPart.startsWith(contextPath + "/")
                    ? pathPart : contextPath + pathPart);
            MappingResult mapping = mapper.map(host.name(), fullPath);
            if (!(mapping.wrapper() instanceof StandardWrapper sw)) {
                throw new ServletException("No servlet mapped for dispatch target: " + target);
            }
            wrapper = sw;
            request.setRequestURI(fullPath);
            request.setDecodedRequestURI(fullPath);
            request.setMappingFields(contextPath, mapping.servletPath(), mapping.pathInfo(),
                    wrapper.servletName(), mapping.matchValue(), mapping.pattern(), mapping.mappingMatch());
            if (queryPart != null) {
                request.setQueryString(queryPart);
                request.addQueryParameters(queryPart);
            }
        }

        // 2026-12-26 第三轮 M-1（P2 审查 M-1）：派发目标（FORWARD / INCLUDE / ERROR / ASYNC）的 JSR-250
        // 重新求值。未被 URL 约束覆盖的 public Servlet 通过 forward/include/error-page/AsyncContext.dispatch
        // 进入 @RolesAllowed / @DenyAll 目标时必须按原始认证身份 + 目标 Servlet 的注解/role-ref 重新判定；
        // 拒绝 → 写 401/403（已提交则仅记录）并直接返回，不调用目标 Servlet/Filter。
        // 仅 JSR-250 注解层（URL 约束按原始请求 URI 在初始 REQUEST 判定，不在派发目标重算）。
        if (!SecurityEnforcer.enforceDispatchTarget(this, request, response, wrapper)) {
            return;
        }

        if (type == DispatcherType.INCLUDE) {
            Map<String, Object> old = new HashMap<>();
            String targetUri = named ? request.getRequestURI() : fullPath;
            saveAndSet(request, old, RequestDispatcher.INCLUDE_REQUEST_URI, targetUri);
            saveAndSet(request, old, RequestDispatcher.INCLUDE_CONTEXT_PATH, contextPath);
            saveAndSet(request, old, RequestDispatcher.INCLUDE_SERVLET_PATH, request.getServletPath());
            saveAndSet(request, old, RequestDispatcher.INCLUDE_PATH_INFO, request.getPathInfo());
            // include 期间 getQueryString()/getHttpServletMapping() 返回调用方值（Servlet 6.0 §8.3），
            // 目标值必须显式取自目标映射/目标 query（不能用上面的 getter）。
            saveAndSet(request, old, RequestDispatcher.INCLUDE_QUERY_STRING, queryPart);
            saveAndSet(request, old, RequestDispatcher.INCLUDE_MAPPING,
                    new com.openweb.owc.servlet.HttpServletMappingImpl(request.matchValue(),
                            request.mappingPattern(), request.currentServletName(), request.mappingMatch()));
            // 被 include 的资源不得修改响应头/状态/内容类型（Servlet 6.0 §8.3）；安全挑战（enforceDispatchTarget）
            // 在进入本分支之前已发出，不受抑制。仅包裹目标调用。
            response.beginInclude();
            try {
                invokeWrapper(wrapper, request, response, dispatchRequest, dispatchResponse);
            } finally {
                response.endInclude();
                for (Map.Entry<String, Object> entry : old.entrySet()) {
                    if (entry.getValue() == null) {
                        request.removeAttribute(entry.getKey());
                    } else {
                        request.setAttribute(entry.getKey(), entry.getValue());
                    }
                }
            }
        } else {
            invokeWrapper(wrapper, request, response, dispatchRequest, dispatchResponse);
        }
    }

    private static void saveAndSet(RequestImpl request, Map<String, Object> old, String name, Object value) {
        old.put(name, request.getAttribute(name));
        if (value == null) {
            request.removeAttribute(name);
        } else {
            request.setAttribute(name, value);
        }
    }

    /**
     * 无 Servlet 映射时的派发（Servlet 规范：Filter 按 URL 模式匹配，与 Servlet 映射无关）：
     * 仍按 URL 模式执行匹配的 Filter 链，链末端发送 404（与无 Filter 时一致）。
     * 用于 Struts2 等以 {@code /*} Filter 接管请求、再由框架自行路由的框架。
     */
    public void invokeNoMatch(RequestImpl request, ResponseImpl response) throws IOException, ServletException {
        // S-11：Filter 匹配使用解码/规范化后的派发路径（公开 getRequestURI() 现为原始编码 path）。
        String pathWithin = pathWithinContext(request.decodedRequestURI());
        DispatcherType type = request.getDispatcherType();
        List<Filter> matched = new ArrayList<>();
        boolean chainAsyncSupported = true;
        for (FilterRegistrationImpl reg : servletContext.filterRegistrationsInternal().values()) {
            if (reg.matches(pathWithin, null, type)) {
                Filter filter = filters.get(reg.getName());
                if (filter != null) {
                    matched.add(filter);
                    if (!reg.asyncSupported()) {
                        chainAsyncSupported = false;
                    }
                }
            }
        }
        // M9（R6）：每次派发按目标 Servlet + 匹配 Filter 的 async-supported 重新计算
        // （未匹配 Servlet 时只看 Filter 链；注册缺省 false）。
        // R2 async（TCK spec/async#StartAsyncTest17/20）：asyncSupported 必须沿派发链传播——
        // forward/include 目标不能绕过原派发链中 async-supported=false 的 Filter/Servlet。
        request.setAsyncSupported(type == DispatcherType.REQUEST
                ? chainAsyncSupported : (request.isAsyncSupported() && chainAsyncSupported));
        if (matched.isEmpty()) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        ClassLoader previousTccl = Thread.currentThread().getContextClassLoader();
        ClassLoader webappClassLoader = servletContext.getClassLoader();
        try {
            if (webappClassLoader != null) {
                Thread.currentThread().setContextClassLoader(webappClassLoader);
            }
            FilterChain chain = new FilterChainImpl(matched, NO_MATCH_SERVLET);
            chain.doFilter(JaspicSupport.dispatchRequest(request.facade()),
                    JaspicSupport.dispatchResponse(response.facade()));
        } finally {
            Thread.currentThread().setContextClassLoader(previousTccl);
        }
    }

    /** 无匹配 Servlet 时的 Filter 链末端：发送 404。 */
    private static final HttpServlet NO_MATCH_SERVLET = new HttpServlet() {
        private static final long serialVersionUID = 1L;

        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.sendError(HttpServletResponse.SC_NOT_FOUND);
        }
    };

    /** 构建匹配的 Filter 链并调用目标 Servlet（REQUEST/ERROR/ASYNC 共用；request/response 用容器 facade）。 */
    public void invokeWrapper(StandardWrapper wrapper, RequestImpl request, ResponseImpl response)
            throws IOException, ServletException {
        // Jakarta Authentication wrapping（P2）：validateRequest 可通过 MessageInfo.setRequestMessage/
        // setResponseMessage 包装 request/response；下游 Filter/Servlet 必须看到最终 wrapper。
        // 无 JASPIC 请求时 JaspicSupport.dispatchRequest/Response 原样返回 facade → 既有行为不变。
        ServletRequest dispatchRequest = JaspicSupport.dispatchRequest(request.facade());
        ServletResponse dispatchResponse = JaspicSupport.dispatchResponse(response.facade());
        invokeWrapper(wrapper, request, response, dispatchRequest, dispatchResponse);
    }

    /**
     * 构建匹配的 Filter 链并调用目标 Servlet（REQUEST/FORWARD/ERROR/ASYNC 共用）。
     * {@code dispatchRequest}/{@code dispatchResponse} 为交给 Filter 链的对象（forward/include 时为调用方传入的、
     * 可能已被 Filter 包装的对象；其余场景为 facade）。
     */
    public void invokeWrapper(StandardWrapper wrapper, RequestImpl request, ResponseImpl response,
                              ServletRequest dispatchRequest, ServletResponse dispatchResponse)
            throws IOException, ServletException {
        // 目标 servlet 的 multipart 配置（@MultipartConfig / web.xml <multipart-config> / 程序化 setMultipartConfig）
        request.setMultipartConfig(wrapper.registration() == null ? null : wrapper.registration().multipartConfig());
        // S-11：Filter 匹配使用解码/规范化后的派发路径（公开 getRequestURI() 现为原始编码 path）。
        String pathWithin = pathWithinContext(request.decodedRequestURI());
        DispatcherType type = request.getDispatcherType();
        List<Filter> matched = new ArrayList<>();
        boolean chainAsyncSupported = wrapper.asyncSupported();
        for (FilterRegistrationImpl reg : servletContext.filterRegistrationsInternal().values()) {
            if (reg.matches(pathWithin, wrapper.servletName(), type)) {
                Filter filter = filters.get(reg.getName());
                if (filter != null) {
                    matched.add(filter);
                    if (!reg.asyncSupported()) {
                        chainAsyncSupported = false;
                    }
                }
            }
        }
        // M9（R6）：asyncSupported = 目标 Servlet 与全部匹配 Filter 的 async-supported 之与；
        // RequestImpl.startAsync() 在 false 时抛 IllegalStateException（Servlet 6.0 §2.3.3.3）。
        // R2 async（TCK spec/async#StartAsyncTest17/20）：asyncSupported 沿派发链传播（AND）：
        // REQUEST 为初始链，直接设置；forward/include/error/async 目标继承当前链的 asyncSupported。
        request.setAsyncSupported(type == DispatcherType.REQUEST
                ? chainAsyncSupported : (request.isAsyncSupported() && chainAsyncSupported));
        // 请求处理期间 TCCL = WebappClassLoader（框架用 TCCL 加载类/资源）；处理完恢复
        ClassLoader previousTccl = Thread.currentThread().getContextClassLoader();
        ClassLoader webappClassLoader = servletContext.getClassLoader();
        try {
            if (webappClassLoader != null) {
                Thread.currentThread().setContextClassLoader(webappClassLoader);
            }
            // <run-as>（2026-12-26）：目标 Servlet 的 run-as 角色交给 FilterChainImpl，仅在 service() 期间生效
            String runAsRole = wrapper.registration() == null ? null : wrapper.registration().runAsRoleValue();
            FilterChain chain = new FilterChainImpl(matched, wrapper.servlet(), runAsRole);
            chain.doFilter(dispatchRequest, dispatchResponse);
        } finally {
            Thread.currentThread().setContextClassLoader(previousTccl);
        }
    }

    private String pathWithinContext(String uri) {
        if (uri == null || uri.isEmpty()) {
            return "/";
        }
        String p = uri;
        if (!contextPath.isEmpty() && p.startsWith(contextPath)) {
            p = p.substring(contextPath.length());
        }
        if (p.isEmpty()) {
            p = "/";
        }
        return p;
    }

    // ------------------------------------------------------------------
    // 会话事件桥接
    // ------------------------------------------------------------------

    private final class SessionBridge implements SessionListenerSupport {

        @Override
        public void sessionCreated(HttpSession session) {
            withWebappClassLoader(servletContext.getClassLoader(), () -> {
                HttpSessionEvent event = new HttpSessionEvent(session);
                for (HttpSessionListener listener : sessionListeners) {
                    try {
                        listener.sessionCreated(event);
                    } catch (RuntimeException e) {
                        LOG.warn("HttpSessionListener.sessionCreated failed: {}", e.toString());
                    }
                }
            });
        }

        @Override
        public void sessionDestroyed(HttpSession session) {
            // M6：销毁回调逆序；M8：TCCL = WebappClassLoader（含后台过期线程）。
            withWebappClassLoader(servletContext.getClassLoader(), () -> {
                HttpSessionEvent event = new HttpSessionEvent(session);
                for (int i = sessionListeners.size() - 1; i >= 0; i--) {
                    try {
                        sessionListeners.get(i).sessionDestroyed(event);
                    } catch (RuntimeException e) {
                        LOG.warn("HttpSessionListener.sessionDestroyed failed: {}", e.toString());
                    }
                }
            });
        }

        @Override
        public void sessionIdChanged(HttpSession session, String oldId) {
            withWebappClassLoader(servletContext.getClassLoader(), () -> {
                HttpSessionEvent event = new HttpSessionEvent(session);
                for (HttpSessionIdListener listener : sessionIdListeners) {
                    try {
                        listener.sessionIdChanged(event, oldId);
                    } catch (RuntimeException e) {
                        LOG.warn("HttpSessionIdListener.sessionIdChanged failed: {}", e.toString());
                    }
                }
            });
        }

        @Override
        public void attributeAdded(HttpSession session, String name, Object value) {
            withWebappClassLoader(servletContext.getClassLoader(), () -> {
                HttpSessionBindingEvent event = new HttpSessionBindingEvent(session, name, value);
                for (HttpSessionAttributeListener listener : sessionAttributeListeners) {
                    try {
                        listener.attributeAdded(event);
                    } catch (RuntimeException e) {
                        LOG.warn("HttpSessionAttributeListener failed: {}", e.toString());
                    }
                }
            });
        }

        @Override
        public void attributeReplaced(HttpSession session, String name, Object oldValue) {
            withWebappClassLoader(servletContext.getClassLoader(), () -> {
                HttpSessionBindingEvent event = new HttpSessionBindingEvent(session, name, oldValue);
                for (HttpSessionAttributeListener listener : sessionAttributeListeners) {
                    try {
                        listener.attributeReplaced(event);
                    } catch (RuntimeException e) {
                        LOG.warn("HttpSessionAttributeListener failed: {}", e.toString());
                    }
                }
            });
        }

        @Override
        public void attributeRemoved(HttpSession session, String name, Object value) {
            withWebappClassLoader(servletContext.getClassLoader(), () -> {
                HttpSessionBindingEvent event = new HttpSessionBindingEvent(session, name, value);
                // Servlet 6.0 / TCK servletcontext305 addListenerTest：attributeRemoved 按监听器注册顺序回调
                // （此前逆序 → 返回数组顺序与 TCK 期望相反）。
                for (HttpSessionAttributeListener listener : sessionAttributeListeners) {
                    try {
                        listener.attributeRemoved(event);
                    } catch (RuntimeException e) {
                        LOG.warn("HttpSessionAttributeListener failed: {}", e.toString());
                    }
                }
            });
        }
    }
}
