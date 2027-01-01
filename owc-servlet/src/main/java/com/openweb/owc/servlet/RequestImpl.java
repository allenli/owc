package com.openweb.owc.servlet;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletConnection;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestAttributeEvent;
import jakarta.servlet.ServletRequestAttributeListener;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletMapping;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpUpgradeHandler;
import jakarta.servlet.http.MappingMatch;
import jakarta.servlet.http.Part;
import jakarta.servlet.http.PushBuilder;

import com.openweb.owc.servlet.security.JaspicHandler;
import com.openweb.owc.servlet.security.JaspicSessionStore;
import com.openweb.owc.servlet.security.RealmPrincipal;
import com.openweb.owc.servlet.security.SecurityContext;
import com.openweb.owc.session.Session;
import com.openweb.owc.session.SessionCookiePolicy;
import com.openweb.owc.session.SessionManager;

/**
 * {@link HttpServletRequest} 实现（Servlet 6.0 兼容边界的 Phase 4 落地）。
 */
public final class RequestImpl implements HttpServletRequest {

    private static final AtomicLong REQUEST_ID_SEQ = new AtomicLong(1);

    private final RequestData data;
    private volatile ApplicationContextImpl servletContext;
    private final SessionManager sessionManager;
    private final ResponseImpl response;
    private final String requestId;

    private final ConcurrentHashMap<String, Object> attributes = new ConcurrentHashMap<>();
    private volatile List<ServletRequestAttributeListener> attributeListeners = Collections.emptyList();

    // 当前映射字段（forward/include/async 派发时可变）
    /** 公开的 getRequestURI()：原始（未解码、未规范化）request-target path（S-11）。 */
    private volatile String requestURI;
    /**
     * 容器内部使用的解码/规范化后的派发路径（与 requestURI 初始值来自 data.requestURI()；派发时为目标
     * 解码路径）。路由/安全约束/Filter 匹配必须继续使用本值，不能使用公开的原始 requestURI。
     */
    private volatile String decodedRequestURI;
    private volatile String contextPath;
    private volatile String servletPath;
    private volatile String pathInfo;
    private volatile String queryString;
    private volatile String mappingPattern;
    private volatile String servletName;
    private volatile String matchValue;
    private volatile MappingMatch mappingMatch;

    private volatile DispatcherType dispatcherType = DispatcherType.REQUEST;
    private volatile DispatchSupport dispatchSupport;
    private volatile Object containerAttachment;
    /** Servlet 3.1/6.0 HTTP 升级支持（owc-container 在派发前注入；null → upgrade() 不支持）。 */
    private volatile ServletUpgradeSupport upgradeSupport;
    /** 当前请求是否已升级（HttpUpgradeHandler 或 WebSocket 程序化升级接管了连接）。 */
    private volatile boolean upgraded;
    private final Object upgradeLock = new Object();
    /**
     * 当前派发链是否支持异步（Servlet 6.0：注册默认 async-supported=false；容器在每次派发前按
     * 目标 Servlet + 匹配 Filter 的 asyncSupported 重新计算并写入，见 StandardContext.invokeWrapper）。
     */
    private volatile boolean asyncSupported = false;
    private volatile AsyncContextImpl asyncContext;
    /** 异步周期尚未结束（startAsync 置 true；AsyncContext 的获胜完成路径在 markAsyncComplete 清 false）。
     *  isAsyncStarted() 按规范在 dispatch 后即返回 false，但容器仍须等待异步周期完成，故单独记账（R8 S-14b）。 */
    private volatile boolean asyncPending;
    private volatile boolean asyncStarted;
    /** 启动当前异步周期的线程（R2：complete() 同线程调用时 isAsyncStarted 保持 true 到 service 返回容器）。 */
    private volatile Thread asyncStartThread;
    /** R2 async：已调度、待容器等待线程执行的 async dispatch（单一槽；dispatch 由状态机保证串行）。 */
    private volatile AsyncContextImpl.PendingDispatch pendingAsyncDispatch;
    /** R2 async：当前正在执行的 ASYNC 派发目标所对应的 AsyncContext（用于限制目标内只能重启一次异步周期）。 */
    private volatile AsyncContextImpl activeDispatchContext;
    /** R2 async：等待/唤醒异步完成、超时与待执行 dispatch 的监听器（替代仅等待 done latch）。 */
    private final Object asyncMonitor = new Object();
    /** 请求真正结束（异步完成/超时、错误页、提交写回之后）时触发的容器内部回调（访问日志等）。 */
    private final List<Runnable> completionHooks = new CopyOnWriteArrayList<>();

    private volatile String characterEncoding;
    private ServletInputStream inputStream;
    private BufferedReader reader;
    private boolean inputStreamObtained;
    private boolean readerObtained;

    private Map<String, String[]> parameters;
    private boolean parametersParsed;
    /**
     * 原始请求 query string：派发（forward/include）会覆盖 {@link #queryString} 字段，
     * 但基础参数解析始终以原始 query 为基线（否则 include 目标 query 会顶掉原参数）。
     */
    private final String originalQueryString;
    /**
     * 派发附加的查询参数层（forward/include 目标 query；后进先出，include 返回 / forward 完成时出栈）。
     * 该层只影响当前派发期间的有效参数，不修改基础参数 map，故 include 返回后不会泄漏。
     */
    private final ArrayDeque<String> dispatchQueryLayers = new ArrayDeque<>();
    /** 基础参数 + 当前附加层的合并结果缓存；层变化（或基础参数解析）时置 null。 */
    private Map<String, String[]> effectiveParameters;

    /** 容器在派发前设置的请求级认证上下文（null → 未配置 Realm / 无安全约束）。 */
    private volatile SecurityContext securityContext;

    /**
     * {@code <run-as>} 身份覆盖（2026-12-26）：仅在目标 Servlet 的 {@code service()} 执行期间非 null。
     * 由 {@code FilterChainImpl} 在调用 Servlet 前 {@link #beginRunAs(String)}、之后 {@link #endRunAs(String)}；
     * 每请求独立字段（不跨请求共享），嵌套派发按栈式保存/恢复。null → 使用原始认证身份。
     */
    private volatile String runAsRole;

    /** 当前目标 servlet 的 multipart 配置（StandardContext.invokeWrapper 按 wrapper 设置；null → 回退按 servletName 查注册）。 */
    private volatile MultipartConfigElement multipartConfig;
    private volatile List<Part> multipartParts = Collections.emptyList();
    private Map<String, Part> multipartByName = Collections.emptyMap();
    private volatile boolean multipartParsed;

    private Cookie[] cookies;
    private String requestedSessionId;
    private boolean requestedSessionIdFromCookie;
    private boolean requestedSessionIdFromURL;
    private HttpSession cachedSession;
    private boolean sessionIdValid;

    /**
     * include 期间的「原始（调用方）请求」快照（Servlet 6.0 §8.3）：路径型 include 不改变
     * getRequestURI()/getQueryString()/getHttpServletMapping()，目标值通过 jakarta.servlet.include.* 属性暴露。
     * 由 RequestDispatcherImpl.include 压栈/出栈（支持嵌套）。
     */
    private record IncludeSnapshot(String requestURI, String queryString,
                                   jakarta.servlet.http.HttpServletMapping mapping) {
    }

    private final ArrayDeque<IncludeSnapshot> includeStack = new ArrayDeque<>();
    /** 命名 include（getNamedDispatcher）：规范规定不设置 jakarta.servlet.include.* 属性。 */
    private int namedIncludeDepth;

    // ------------------------------------------------------------------
    // 构造
    // ------------------------------------------------------------------

    public RequestImpl(RequestData data, ApplicationContextImpl servletContext,
                       SessionManager sessionManager, ResponseImpl response) {
        this.data = data;
        this.servletContext = servletContext;
        this.sessionManager = sessionManager;
        this.response = response;
        this.requestId = "owc-" + REQUEST_ID_SEQ.getAndIncrement();
        // R6 S-11：getRequestURI() 返回原始（未解码/未规范化）request-target path（%20/%3F/../ // 原样）；
        // 容器路由、约束与 Filter 匹配使用解码/规范化后的 decodedRequestURI。
        this.requestURI = data.rawRequestPath();
        this.decodedRequestURI = data.requestURI();
        this.contextPath = data.contextPath() == null ? "" : data.contextPath();
        this.servletPath = data.servletPath() == null ? "" : data.servletPath();
        this.pathInfo = data.pathInfo();
        this.queryString = data.queryString();
        this.originalQueryString = data.queryString();
        this.mappingPattern = data.mappingPattern() == null ? "" : data.mappingPattern();
        this.servletName = data.servletName() == null ? "" : data.servletName();
        this.matchValue = data.matchValue() == null ? "" : data.matchValue();
        this.mappingMatch = data.mappingMatch() == null ? MappingMatch.DEFAULT : data.mappingMatch();
        // 2026-12-26 R8 S-20：请求未带 charset 时回退到 ServletContext 的 request-character-encoding 默认值
        // （与 Tomcat 一致：getCharacterEncoding() 先看显式值，再看 context 默认；读 reader / 解析 body 同样生效）。
        String headerEncoding = extractCharset(data.headers());
        this.characterEncoding = headerEncoding != null ? headerEncoding
                : (servletContext == null ? null : servletContext.getRequestCharacterEncoding());
        this.requestedSessionId = extractSessionId();
        if (response != null) {
            response.attachRequest(this);
        }
    }

    private String extractCharset(Map<String, List<String>> headers) {
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey().equalsIgnoreCase("content-type")) {
                for (String value : entry.getValue()) {
                    int idx = indexOfIgnoreCase(value, "charset=");
                    if (idx >= 0) {
                        String cs = value.substring(idx + 8).trim();
                        int semi = cs.indexOf(';');
                        if (semi >= 0) {
                            cs = cs.substring(0, semi).trim();
                        }
                        if (!cs.isEmpty()) {
                            return cs;
                        }
                    }
                }
            }
        }
        return null;
    }

    /**
     * 大小写不敏感子串查找。纯 ASCII 走零分配快路径；含非 ASCII 时回退旧
     * {@code toLowerCase(Locale.ROOT).indexOf}（保证 Unicode 折叠逐例等价，2026-12-26 审查 M1）。
     */
    private static int indexOfIgnoreCase(String s, String needle) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) >= 0x80) {
                return s.toLowerCase(Locale.ROOT).indexOf(needle);
            }
        }
        int max = s.length() - needle.length();
        for (int i = 0; i <= max; i++) {
            if (s.regionMatches(true, i, needle, 0, needle.length())) {
                return i;
            }
        }
        return -1;
    }

    private String extractSessionId() {
        if (sessionManager == null) {
            return null;
        }
        String cookieName = sessionManager.cookiePolicy().name();
        Cookie[] parsed = getCookies();
        if (parsed != null) {
            for (Cookie cookie : parsed) {
                if (cookieName.equals(cookie.getName())) {
                    requestedSessionIdFromCookie = true;
                    return cookie.getValue();
                }
            }
        }
        // URL 重写（Servlet 6.0 §7.1.3）：/ctx/foo;jsessionid=ID；解析规则与路由层共用 SessionIdSupport。
        String sessionId = SessionIdSupport.extractSessionId(data.rawRequestPath());
        if (sessionId != null) {
            requestedSessionIdFromURL = true;
            return sessionId;
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 容器内部使用的 setter / 状态接口
    // ------------------------------------------------------------------

    public RequestData data() {
        return data;
    }

    private volatile HttpServletRequest facade;

    /** 应用可见门面（RequestFacade）。 */
    public HttpServletRequest facade() {
        HttpServletRequest current = facade;
        if (current == null) {
            current = new RequestFacade(this);
            facade = current;
        }
        return current;
    }

    public String matchValue() {
        return matchValue;
    }

    public String mappingPattern() {
        return mappingPattern;
    }

    public MappingMatch mappingMatch() {
        return mappingMatch;
    }

    /** forward 前刷新 Writer 缓冲。 */
    public void flushWriterIfAny() {
        if (response != null) {
            response.flushWriter();
        }
    }

    public ResponseImpl responseImpl() {
        return response;
    }

    public ApplicationContextImpl servletContextImpl() {
        return servletContext;
    }

    /** 跨 Context 派发期间临时切换所属 ServletContext（结束后恢复；OWC-DESIGN-017）。 */
    public void setServletContext(ApplicationContextImpl servletContext) {
        this.servletContext = servletContext;
    }

    public void setDispatchSupport(DispatchSupport dispatchSupport) {
        this.dispatchSupport = dispatchSupport;
    }

    /** 容器层路由结果等不透明附件（owc-container 使用）。 */
    public Object containerAttachment() {
        return containerAttachment;
    }

    public void containerAttachment(Object containerAttachment) {
        this.containerAttachment = containerAttachment;
    }

    /** 容器注入 HTTP 升级支持（owc-container 在派发前设置；普通请求 upgrade() 会抛 ServletException）。 */
    public void setUpgradeSupport(ServletUpgradeSupport upgradeSupport) {
        this.upgradeSupport = upgradeSupport;
    }

    /** 当前请求是否已升级（连接已被 HttpUpgradeHandler 或 WebSocket 程序化升级接管）。 */
    public boolean isUpgraded() {
        if (upgraded) {
            return true;
        }
        ServletUpgradeSupport support = upgradeSupport;
        return support != null && support.isUpgraded();
    }

    /** 设置当前 servlet 的 multipart 配置（容器在 invokeWrapper 时按目标 wrapper 设置）。 */
    public void setMultipartConfig(MultipartConfigElement multipartConfig) {
        this.multipartConfig = multipartConfig;
    }

    public MultipartConfigElement multipartConfig() {
        return multipartConfig;
    }

    public DispatchSupport dispatchSupport() {
        return dispatchSupport;
    }

    public void setAsyncSupported(boolean asyncSupported) {
        this.asyncSupported = asyncSupported;
    }

    public void setAttributeListeners(List<ServletRequestAttributeListener> listeners) {
        this.attributeListeners = listeners == null ? Collections.emptyList() : listeners;
    }

    public void setDispatcherType(DispatcherType dispatcherType) {
        this.dispatcherType = dispatcherType;
    }

    /** 容器在映射/派发后更新请求映射字段。 */
    public void setMappingFields(String contextPath, String servletPath, String pathInfo,
                                 String servletName, String matchValue, String pattern, MappingMatch match) {
        this.contextPath = contextPath == null ? "" : contextPath;
        this.servletPath = servletPath == null ? "" : servletPath;
        this.pathInfo = pathInfo;
        this.servletName = servletName == null ? "" : servletName;
        this.matchValue = matchValue == null ? "" : matchValue;
        this.mappingPattern = pattern == null ? "" : pattern;
        this.mappingMatch = match == null ? MappingMatch.DEFAULT : match;
    }

    public void setRequestURI(String requestURI) {
        this.requestURI = requestURI;
    }

    /** 容器内部：设置解码/规范化后的派发路径（路由/约束/Filter 匹配使用）。 */
    public void setDecodedRequestURI(String decodedRequestURI) {
        this.decodedRequestURI = decodedRequestURI;
    }

    /** include 派发开始：记录调用方可见的原始 URI/query/mapping（嵌套时压栈）。 */
    public void beginInclude(jakarta.servlet.http.HttpServletMapping mapping, String originalURI,
                             String originalQuery) {
        includeStack.push(new IncludeSnapshot(originalURI, originalQuery, mapping));
    }

    /** include 派发结束：恢复调用方快照。 */
    public void endInclude() {
        if (!includeStack.isEmpty()) {
            includeStack.pop();
        }
    }

    /** 命名 include 开始：期间忽略 jakarta.servlet.include.* 属性写入（含容器内部 saveAndSet）。 */
    public void beginNamedInclude() {
        namedIncludeDepth++;
    }

    public void endNamedInclude() {
        if (namedIncludeDepth > 0) {
            namedIncludeDepth--;
        }
    }

    private IncludeSnapshot activeIncludeSnapshot() {
        if (dispatcherType == DispatcherType.INCLUDE && !includeStack.isEmpty()) {
            return includeStack.peek();
        }
        return null;
    }

    /**
     * 容器内部：当前解码/规范化后的派发路径（含 contextPath；forward/include/async/error 派发后为目标
     * 解码路径）。公开 API {@link #getRequestURI()} 始终是原始 request-target path。
     */
    public String decodedRequestURI() {
        String d = decodedRequestURI;
        return d != null ? d : requestURI;
    }

    public void setQueryString(String queryString) {
        this.queryString = queryString;
    }

    /**
     * 追加本次派发目标的查询参数（forward/include 目标 query 合并；不改变 queryString 字段）。
     *
     * <p>参数作为独立“层”压栈，不改写基础参数 map：include 期间 {@code getParameter*} 看到
     * 「原始请求参数 + 目标 query 参数」，返回时由 {@link #restoreDispatchParameters(int)} 出栈，
     * 调用页面回到原始请求参数（不泄漏；原参数无论此前是否已解析都保留）。</p>
     */
    public void addQueryParameters(String query) {
        if (query == null || query.isEmpty()) {
            return;
        }
        dispatchQueryLayers.addLast(query);
        effectiveParameters = null;
    }

    /** 当前派发附加参数层数（include/forward 进入前快照，返回后恢复）。 */
    public int dispatchParameterDepth() {
        return dispatchQueryLayers.size();
    }

    /** 恢复派发附加参数层到快照深度（不影响原始请求参数与已解析的基础参数）。 */
    public void restoreDispatchParameters(int depth) {
        int target = Math.max(depth, 0);
        boolean changed = false;
        while (dispatchQueryLayers.size() > target) {
            dispatchQueryLayers.removeLast();
            changed = true;
        }
        if (changed) {
            effectiveParameters = null;
        }
    }

    public void clearSessionCache() {
        cachedSession = null;
        requestedSessionId = null;
        sessionIdValid = false;
        requestedSessionIdFromCookie = false;
    }

    public boolean awaitAsyncCompletion(long timeoutMillis) throws InterruptedException {
        // R8 S-14(b)：容器等待的是独立的 asyncPending 记账（而非 isAsyncStarted()——它在 ASYNC 派发目标内为
        // false）。R2 async：循环中若存在待执行 async dispatch，则交由 AsyncExecutor 线程运行目标后再继续等待；
        // 目标内可重新 startAsync + dispatch（startAsyncAgainTest），故循环覆盖多轮异步周期。
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
        for (;;) {
            if (!asyncPending) {
                return true;
            }
            AsyncContextImpl.PendingDispatch pending = pendingAsyncDispatch;
            if (pending != null) {
                pendingAsyncDispatch = null;
                if (!runPendingAsyncDispatch(pending, deadline)) {
                    return false;
                }
                continue;
            }
            AsyncContextImpl ctx = asyncContext;
            if (ctx == null) {
                return true;
            }
            // R8 m3：超时已进入 500 error dispatch 阶段 → 先让容器线程醒来执行 error-page 派发（此后由容器/错误页
            // complete 异步周期）；不得在此把该阶段误认为「超时未完成」继续阻塞。
            if (ctx.isTimeoutErrorPending()) {
                return true;
            }
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0L) {
                return false;
            }
            long remainingMillis = Math.max(1L, remainingNanos / 1_000_000L);
            synchronized (asyncMonitor) {
                // 重新检查（持锁）避免丢失 dispatch / 完成 / 超时信号。
                if (asyncPending && pendingAsyncDispatch == null) {
                    AsyncContextImpl current = asyncContext;
                    if (current != null && !current.isTimeoutErrorPending()) {
                        asyncMonitor.wait(remainingMillis);
                    }
                }
            }
        }
    }

    /**
     * R2 async：在 AsyncExecutor 线程上运行一个待执行的 async dispatch 目标，并等待其返回。
     * 调度发生在 dispatch() 调用线程返回之后（由容器等待线程触发），因此目标输出必然晚于调用方
     * dispatch() 之后写的输出；线程池饱和/关闭时回退为容器等待线程内联执行（仍不在 dispatch 调用线程）。
     *
     * @return {@code false} 表示等待超过总超时（容器按 500 处理）
     */
    private boolean runPendingAsyncDispatch(AsyncContextImpl.PendingDispatch pending, long deadlineNanos)
            throws InterruptedException {
        CountDownLatch taskDone = new CountDownLatch(1);
        Runnable task = () -> {
            AsyncContextImpl previousActive = activeDispatchContext;
            activeDispatchContext = pending.context();
            try {
                pending.context().executePendingDispatch(pending);
            } finally {
                activeDispatchContext = previousActive;
                taskDone.countDown();
                signalAsyncChange();
            }
        };
        try {
            AsyncExecutor.execute(task);
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                return false;
            }
            return taskDone.await(remainingNanos, TimeUnit.NANOSECONDS);
        } catch (AsyncExecutionRejectedException rejected) {
            // 线程池饱和/关闭：dispatch 语义不应丢目标；回退在容器等待线程（service() 已返回）运行。
            task.run();
            return true;
        }
    }

    /** R2 async：登记一个待执行 async dispatch 并唤醒等待中的容器线程。 */
    void scheduleAsyncDispatch(AsyncContextImpl.PendingDispatch pending) {
        pendingAsyncDispatch = pending;
        signalAsyncChange();
    }

    /** R2 async：异步状态（dispatch 入队 / 完成 / 超时）变化时唤醒等待中的容器线程。 */
    void signalAsyncChange() {
        synchronized (asyncMonitor) {
            asyncMonitor.notifyAll();
        }
    }

    /** 注册请求结束回调（容器内部使用；在最终响应提交之后、cleanupMultipart 之前执行）。 */
    public void addCompletionHook(Runnable hook) {
        if (hook != null) {
            completionHooks.add(hook);
        }
    }

    /** 触发并清空请求结束回调（由 ContainerAdapter 在响应真正结束时调用；幂等）。 */
    public void fireCompletionHooks() {
        if (completionHooks.isEmpty()) {
            return;
        }
        for (Runnable hook : completionHooks) {
            try {
                hook.run();
            } catch (RuntimeException ignored) {
                // 结束回调失败不得影响响应
            }
        }
        completionHooks.clear();
    }

    // ------------------------------------------------------------------
    // ServletRequest
    // ------------------------------------------------------------------

    @Override
    public Object getAttribute(String name) {
        if (name == null) {
            return null;
        }
        return attributes.get(name);
    }

    @Override
    public Enumeration<String> getAttributeNames() {
        return Collections.enumeration(attributes.keySet());
    }

    @Override
    public String getCharacterEncoding() {
        return characterEncoding;
    }

    @Override
    public void setCharacterEncoding(String env) throws UnsupportedEncodingException {
        if (readerObtained || inputStreamObtained) {
            return;
        }
        if (env == null) {
            // R8 S-20：null 恢复为容器/context 默认（Tomcat 中 coyote 显式编码清空后 getCharacterEncoding()
            // 仍回退到 context 的 request-character-encoding）。
            this.characterEncoding = servletContext == null ? null : servletContext.getRequestCharacterEncoding();
            return;
        }
        try {
            Charset.forName(env);
        } catch (Exception e) {
            throw new UnsupportedEncodingException("Unsupported character encoding: " + env);
        }
        this.characterEncoding = env;
    }

    @Override
    public int getContentLength() {
        long value = getContentLengthLong();
        return value > Integer.MAX_VALUE ? -1 : (int) value;
    }

    @Override
    public long getContentLengthLong() {
        String header = getHeader("Content-Length");
        if (header != null) {
            try {
                return Long.parseLong(header.trim());
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        long declared = data.streamingContentLength();
        if (declared >= 0) {
            return declared; // 流式请求体：不触发 body() 物化（2026-12-26）
        }
        if (data.isStreamingRequest()) {
            // 2026-12-26（P2 审查 F2）：chunked 流式请求体无 Content-Length → -1；
            // 不能落到 data.body()（会把 StreamingRequestBody 整包读尽并缓存，否定流式/有界队列语义）。
            return -1;
        }
        return data.body().length;
    }

    @Override
    public String getContentType() {
        return getHeader("Content-Type");
    }

    @Override
    public ServletInputStream getInputStream() throws IOException {
        if (readerObtained) {
            throw new IllegalStateException("getReader() has already been called for this request");
        }
        if (inputStream == null) {
            if (data.hasStreamingBody()) {
                // HTTP/1.1 流式请求体（2026-12-26）：直接消费连接器请求体流，不物化整包 byte[]
                inputStream = new ServletInputStreamImpl(this, data.openStreamingBody());
            } else {
                inputStream = new ServletInputStreamImpl(this, data.body());
            }
        }
        inputStreamObtained = true;
        return inputStream;
    }

    /**
     * 请求 trailer 字段（Servlet 4.0；2026-12-26 第三轮 E + 第四轮 HTTP/1.1）：返回不可变 Map；HTTP/2 尾随
     * HEADERS 与 **HTTP/1.1 chunked trailers** 解析校验后的字段（字段名小写；同名多值按到达顺序以 {@code ", "} 连接）。
     *
     * <p>规范语义：仅当 {@link #isTrailerFieldsReady()} 为 true 时可用，否则抛 {@link IllegalStateException}；
     * 请求无 trailers（含 h2 无尾随 HEADERS、HTTP/1.1 非 chunked）→ 就绪且返回空 map。</p>
     */
    @Override
    @CompatibilityStatus(value = CompatibilityStatus.Status.SUPPORTED, phase = "Phase 8",
            note = "Servlet 4.0 请求 trailers：HTTP/2 trailing HEADERS（第三轮）+ HTTP/1.1 chunked trailers（2026-12-26 第四轮）暴露为不可变 Map")
    public java.util.Map<String, String> getTrailerFields() {
        if (!data.trailerFieldsReady()) {
            throw new IllegalStateException("Trailer fields are not yet ready");
        }
        return data.trailerFields();
    }

    /**
     * 请求 trailers 是否已就绪（Servlet 4.0）：HTTP/2 在收到 {@code END_STREAM}（或带 END_STREAM 的尾随
     * HEADERS）后为 true；HTTP/1.1 chunked 流式请求在终止 chunk + trailers 解析后为 true；流式请求体在请求体
     * 未结束时为 false。非流式缓冲请求派发时已就绪（trailers 已随请求解析完成）。
     */
    @Override
    public boolean isTrailerFieldsReady() {
        return data.trailerFieldsReady();
    }

    @Override
    public String getParameter(String name) {
        String[] values = getParameterValues(name);
        return values == null || values.length == 0 ? null : values[0];
    }

    @Override
    public Enumeration<String> getParameterNames() {
        return Collections.enumeration(parameterMap().keySet());
    }

    @Override
    public String[] getParameterValues(String name) {
        // R8-SERVLET-01：返回副本（value 数组为容器内部状态；应用修改不得回写后续 getParameter/getParameterValues）。
        String[] values = parameterMap().get(name);
        return values == null ? null : values.clone();
    }

    @Override
    public Map<String, String[]> getParameterMap() {
        // R6 S-19：规范要求返回不可变 Map；value 数组也必须是副本（应用修改不得回写容器内部参数）。
        Map<String, String[]> source = parameterMap();
        if (source == null || source.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String[]> copy = new LinkedHashMap<>(source.size() * 2);
        for (Map.Entry<String, String[]> entry : source.entrySet()) {
            String[] values = entry.getValue();
            copy.put(entry.getKey(), values == null ? new String[0] : values.clone());
        }
        return Collections.unmodifiableMap(copy);
    }

    private Map<String, String[]> parameterMap() {
        if (!parametersParsed) {
            ensureParametersParsed();
        }
        if (dispatchQueryLayers.isEmpty()) {
            return parameters;
        }
        // 派发附加参数只影响当前层：基础参数（原始 query + body + multipart）保持不可变，
        // 合并结果按当前层栈缓存，出栈后回到纯基础参数（include 不泄漏）。
        //
        // 合并顺序按 Servlet 规范：RequestDispatcher query 指定的参数优先于同名原始参数
        // （getParameter 取首值 → 派发目标值在前）；嵌套派发时最内层目标优先，其次外层目标，最后原请求。
        Map<String, String[]> effective = effectiveParameters;
        if (effective == null) {
            Map<String, String[]> merged = new LinkedHashMap<>();
            int[] count = {0};
            // 派发目标 query 属于 query string：与原始 query 一样按 UTF-8 解码（对齐 Tomcat URIEncoding 默认）。
            String charset = "UTF-8";
            int maxParameterCount = servletContext.getMaxParameterCount();
            java.util.Iterator<String> layers = dispatchQueryLayers.descendingIterator();
            while (layers.hasNext()) {
                mergeQuery(layers.next(), merged, charset, maxParameterCount, count);
            }
            // 原始请求参数（query + body + multipart）按原顺序追加在派发参数之后
            for (Map.Entry<String, String[]> entry : parameters.entrySet()) {
                for (String value : entry.getValue()) {
                    if (maxParameterCount >= 0 && count[0] >= maxParameterCount) {
                        break;
                    }
                    count[0]++;
                    appendParameter(merged, entry.getKey(), value);
                }
            }
            effective = merged;
            effectiveParameters = effective;
        }
        return effective;
    }

    private static void appendParameter(Map<String, String[]> map, String name, String value) {
        String[] existing = map.get(name);
        if (existing == null) {
            map.put(name, new String[] {value});
            return;
        }
        String[] next = new String[existing.length + 1];
        System.arraycopy(existing, 0, next, 0, existing.length);
        next[existing.length] = value;
        map.put(name, next);
    }

    private synchronized void ensureParametersParsed() {
        if (parametersParsed) {
            return;
        }
        Map<String, String[]> map = new LinkedHashMap<>();
        // R8 S-20：query string 恒按 UTF-8 解码（对齐 Tomcat URIEncoding 默认 UTF-8，不受 request charset 影响）；
        // body（application/x-www-form-urlencoded）用请求显式 charset / context request-character-encoding，
        // 都没有时按 Servlet 规范默认 ISO-8859-1。
        String requestCharset = characterEncoding;
        String queryCharset = "UTF-8";
        // 请求参数总数上限（Tomcat 10.1 对齐：默认 10,000；超限参数忽略，不抛异常）
        int maxParameterCount = servletContext.getMaxParameterCount();
        int[] count = {0};
        // 始终解析原始 query（而非派发后被覆盖的 queryString）：include/forward 的目标 query 走附加层
        if (originalQueryString != null && !originalQueryString.isEmpty()) {
            mergeQuery(originalQueryString, map, queryCharset, maxParameterCount, count);
        }
        String method = getMethod();
        String contentType = getContentType();
        if ("POST".equalsIgnoreCase(method) && contentType != null
                && contentType.toLowerCase(Locale.ROOT).startsWith("application/x-www-form-urlencoded")) {
            String bodyCharset = requestCharset != null ? requestCharset : "ISO-8859-1";
            String bodyText = new String(data.body(), Charset.forName(bodyCharset));
            mergeQuery(bodyText, map, bodyCharset, maxParameterCount, count);
        }
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("multipart/form-data")
                && resolveMultipartConfig() != null) {
            try {
                parseMultipart();
                // multipart 文本字段：请求/context charset；未配置时保持 OWC 既有 UTF-8 默认（不扩大行为变更面）。
                mergeMultipartFields(map, requestCharset != null ? requestCharset : "UTF-8",
                        maxParameterCount, count);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to parse multipart/form-data request", e);
            } catch (ServletException ignored) {
                // getParameter* 不抛 ServletException：无法解析的 multipart 请求体忽略（getParts 会抛）
            }
        }
        this.parameters = map;
        this.parametersParsed = true;
        this.effectiveParameters = null;
    }

    /** 把 multipart 表单字段（无 filename 的 part）并入 parameters（供 getParameter* 使用）。 */
    private void mergeMultipartFields(Map<String, String[]> map, String charset,
                                      int maxParameterCount, int[] parameterCount) throws IOException {
        Charset cs;
        try {
            cs = Charset.forName(charset);
        } catch (RuntimeException e) {
            cs = StandardCharsets.UTF_8;
        }
        for (Part part : multipartParts) {
            if (!(part instanceof PartImpl pi)) {
                continue;
            }
            if (maxParameterCount >= 0 && parameterCount[0] >= maxParameterCount) {
                break; // 超限参数忽略（含文件 part 计数）
            }
            parameterCount[0]++;
            if (pi.getSubmittedFileName() != null) {
                continue;
            }
            String value = new String(pi.bytes(), cs);
            String name = pi.getName();
            String[] existing = map.get(name);
            if (existing == null) {
                map.put(name, new String[] {value});
            } else {
                String[] next = new String[existing.length + 1];
                System.arraycopy(existing, 0, next, 0, existing.length);
                next[existing.length] = value;
                map.put(name, next);
            }
        }
    }

    private static void mergeQuery(String query, Map<String, String[]> map, String charset,
                                   int maxParameterCount, int[] parameterCount) {
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            if (maxParameterCount >= 0 && parameterCount[0] >= maxParameterCount) {
                break; // 超限参数忽略（Tomcat 10.1 / Servlet 6.0 语义；不抛异常）
            }
            int eq = pair.indexOf('=');
            String rawName = eq >= 0 ? pair.substring(0, eq) : pair;
            String rawValue = eq >= 0 ? pair.substring(eq + 1) : "";
            String name = urlDecode(rawName, charset);
            String value = urlDecode(rawValue, charset);
            parameterCount[0]++;
            String[] existing = map.get(name);
            if (existing == null) {
                map.put(name, new String[] {value});
            } else {
                String[] next = new String[existing.length + 1];
                System.arraycopy(existing, 0, next, 0, existing.length);
                next[existing.length] = value;
                map.put(name, next);
            }
        }
    }

    private static String urlDecode(String s, String charset) {
        try {
            return URLDecoder.decode(s, charset);
        } catch (Exception e) {
            return s;
        }
    }

    @Override
    public String getProtocol() {
        return data.protocol();
    }

    @Override
    public String getScheme() {
        return data.secure() ? "https" : "http";
    }

    @Override
    public String getServerName() {
        return data.serverName();
    }

    @Override
    public int getServerPort() {
        return data.serverPort();
    }

    @Override
    public BufferedReader getReader() throws IOException {
        // R9-SERVLET-01：Servlet 6.0 允许重复 getReader()，必须返回同一个 Reader（不重复包装/不重置读取位置）。
        // 首次 getReader() 内部会调用 getInputStream()（置 inputStreamObtained=true），故必须先看 readerObtained。
        if (readerObtained) {
            return reader;
        }
        if (inputStreamObtained) {
            throw new IllegalStateException("getInputStream() has already been called for this request");
        }
        if (reader == null) {
            Charset charset;
            try {
                charset = characterEncoding == null ? StandardCharsets.ISO_8859_1 : Charset.forName(characterEncoding);
            } catch (IllegalArgumentException e) {
                // Servlet 6.0：getReader() 对不支持的字符集必须抛 UnsupportedEncodingException
                throw new UnsupportedEncodingException("Unsupported character encoding: " + characterEncoding);
            }
            reader = new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }
        readerObtained = true;
        return reader;
    }

    @Override
    public String getRemoteAddr() {
        return data.remoteAddr();
    }

    @Override
    public String getRemoteHost() {
        return data.remoteHost();
    }

    @Override
    public void setAttribute(String name, Object o) {
        if (name == null) {
            throw new IllegalArgumentException("Attribute name must not be null");
        }
        if (namedIncludeDepth > 0 && name.startsWith("jakarta.servlet.include.")) {
            return; // 命名 include：规范不设置 jakarta.servlet.include.* 属性（TCK getRequestAttributes2）
        }
        if (o == null) {
            removeAttribute(name);
            return;
        }
        Object old = attributes.put(name, o);
        for (ServletRequestAttributeListener listener : attributeListeners) {
            try {
                if (old == null) {
                    listener.attributeAdded(new ServletRequestAttributeEvent(servletContext, facade(), name, o));
                } else {
                    listener.attributeReplaced(new ServletRequestAttributeEvent(servletContext, facade(), name, old));
                }
            } catch (RuntimeException ignored) {
                // 监听器异常不阻断请求
            }
        }
    }

    @Override
    public void removeAttribute(String name) {
        if (name == null) {
            return;
        }
        if (namedIncludeDepth > 0 && name.startsWith("jakarta.servlet.include.")) {
            return;
        }
        Object old = attributes.remove(name);
        if (old != null) {
            for (ServletRequestAttributeListener listener : attributeListeners) {
                try {
                    listener.attributeRemoved(new ServletRequestAttributeEvent(servletContext, facade(), name, old));
                } catch (RuntimeException ignored) {
                    // 监听器异常不阻断请求
                }
            }
        }
    }

    @Override
    public Locale getLocale() {
        String accept = getHeader("Accept-Language");
        if (accept != null && !accept.isEmpty()) {
            String first = accept.split(",")[0].trim();
            int semi = first.indexOf(';');
            if (semi >= 0) {
                first = first.substring(0, semi).trim();
            }
            if (!first.isEmpty()) {
                try {
                    return Locale.forLanguageTag(first.replace('_', '-'));
                } catch (RuntimeException ignored) {
                    // 退回默认
                }
            }
        }
        return Locale.getDefault();
    }

    @Override
    public Enumeration<Locale> getLocales() {
        List<Locale> locales = new ArrayList<>();
        String accept = getHeader("Accept-Language");
        if (accept != null && !accept.isEmpty()) {
            for (String part : accept.split(",")) {
                String tag = part.trim();
                int semi = tag.indexOf(';');
                if (semi >= 0) {
                    tag = tag.substring(0, semi).trim();
                }
                if (!tag.isEmpty()) {
                    try {
                        locales.add(Locale.forLanguageTag(tag.replace('_', '-')));
                    } catch (RuntimeException ignored) {
                        // 忽略非法项
                    }
                }
            }
        }
        if (locales.isEmpty()) {
            locales.add(Locale.getDefault());
        }
        return Collections.enumeration(locales);
    }

    @Override
    public boolean isSecure() {
        return data.secure();
    }

    @Override
    public RequestDispatcher getRequestDispatcher(String path) {
        if (path == null) {
            return null;
        }
        // R6 S-15：ServletRequest.getRequestDispatcher 允许相对路径（相对当前请求 URI 目录）；
        // ServletContext.getRequestDispatcher 才要求以 '/' 开头。
        if (!path.isEmpty() && path.charAt(0) != '/') {
            path = resolveRelativeDispatchPath(path);
        }
        return new RequestDispatcherImpl(path, false, servletContext);
    }

    /**
     * 相对派发路径解析：以当前解码后的请求 URI 所在目录为基准，规范化 '.'/'..'，保留 query。
     */
    private String resolveRelativeDispatchPath(String path) {
        int q = path.indexOf('?');
        String pathPart = q >= 0 ? path.substring(0, q) : path;
        String query = q >= 0 ? path.substring(q) : "";
        String base = decodedRequestURI();
        if (base == null || base.isEmpty()) {
            base = "/";
        }
        int lastSlash = base.lastIndexOf('/');
        String dir = lastSlash >= 0 ? base.substring(0, lastSlash + 1) : "/";
        String joined = dir + pathPart;
        return normalizeDotSegments(joined) + query;
    }

    private static String normalizeDotSegments(String path) {
        if (path == null || path.isEmpty()) {
            return "/";
        }
        if (path.indexOf('.') < 0) {
            return path;
        }
        java.util.ArrayDeque<String> stack = new java.util.ArrayDeque<>();
        boolean trailingSlash = path.endsWith("/");
        for (String seg : path.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                if (!stack.isEmpty()) {
                    stack.removeLast();
                }
            } else {
                stack.addLast(seg);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String seg : stack) {
            sb.append('/').append(seg);
        }
        if (sb.length() == 0) {
            return "/";
        }
        if (trailingSlash) {
            sb.append('/');
        }
        return sb.toString();
    }

    @Override
    public int getRemotePort() {
        return data.remotePort();
    }

    @Override
    public String getLocalName() {
        return data.localName();
    }

    @Override
    public String getLocalAddr() {
        return data.localAddr();
    }

    @Override
    public int getLocalPort() {
        return data.localPort();
    }

    @Override
    public ServletContext getServletContext() {
        return servletContext;
    }

    @Override
    public AsyncContext startAsync() {
        return startAsync(this, response);
    }

    @Override
    public AsyncContext startAsync(ServletRequest servletRequest, ServletResponse servletResponse) {
        // R2 async：Servlet 6.0 允许在 ASYNC 派发目标内重新 startAsync（dispatchtest#startAsyncAgainTest*：
        // 第一个 dispatch 目标内再次 startAsync + dispatch）。此时旧 AsyncContext 仍处于 DISPATCHING、
        // asyncPending=true；仅在「ASYNC 派发目标执行中」放行，其余 asyncPending 状态（例如服务线程调用
        // dispatch() 后立刻再次 startAsync，servletrequest30#startAsyncTest2）仍抛 IllegalStateException。
        if (asyncStarted) {
            throw new IllegalStateException("AsyncContext has already been started");
        }
        if (asyncPending) {
            AsyncContextImpl current = asyncContext;
            AsyncContextImpl active = activeDispatchContext;
            // 仅在「当前正在执行的 ASYNC 派发目标」内、且尚未重启过异步周期（asyncContext 仍是该目标对应的
            // AsyncContext）时放行一次 restart；目标内 dispatch 之后再次 startAsync（TCK startAsyncTest2）或
            // 服务线程 dispatch 后再次 startAsync 均抛 ISE。
            boolean inAsyncDispatchTarget = dispatcherType == DispatcherType.ASYNC
                    && active != null && current == active && current.isDispatching();
            if (!inAsyncDispatchTarget) {
                throw new IllegalStateException("AsyncContext has already been started");
            }
        }
        if (!asyncSupported) {
            throw new IllegalStateException("Async is not supported for this request");
        }
        AsyncContextImpl previous = asyncContext;
        AsyncContextImpl context = new AsyncContextImpl(this, servletRequest, servletResponse);
        if (previous != null && previous != context && asyncPending && previous.isDispatching()) {
            previous.notifyStartAsyncListeners();
        }
        this.asyncContext = context;
        this.asyncStarted = true;
        this.asyncStartThread = Thread.currentThread();
        this.asyncPending = true;
        context.startTimer();
        return context;
    }

    @Override
    public boolean isAsyncStarted() {
        return asyncStarted;
    }

    @Override
    public boolean isAsyncSupported() {
        return asyncSupported;
    }

    @Override
    public AsyncContext getAsyncContext() {
        // 2026-12-26 R8 S-14(b)：ASYNC 派发目标内 isAsyncStarted()==false，但 AsyncContext 仍可用（对齐 Tomcat：
        // getAsyncContext 只要求请求「曾进入异步模式」，与 isAsyncStarted 解耦）。
        if (asyncContext == null) {
            throw new IllegalStateException("AsyncContext has not been started");
        }
        return asyncContext;
    }

    @Override
    public DispatcherType getDispatcherType() {
        return dispatcherType;
    }

    @Override
    public String getRequestId() {
        return requestId;
    }

    @Override
    public String getProtocolRequestId() {
        return "";
    }

    @Override
    public ServletConnection getServletConnection() {
        return new ServletConnection() {
            @Override
            public String getConnectionId() {
                return data.connectionId();
            }

            @Override
            public String getProtocol() {
                return data.protocol();
            }

            @Override
            public String getProtocolConnectionId() {
                return "";
            }

            @Override
            public boolean isSecure() {
                return data.secure();
            }
        };
    }

    // ------------------------------------------------------------------
    // HttpServletRequest
    // ------------------------------------------------------------------

    @Override
    public String getAuthType() {
        SecurityContext sec = securityContext;
        return sec == null ? null : sec.getAuthType();
    }

    /** 容器在派发前设置本请求的认证上下文（每请求一个；不跨请求共享身份）。 */
    public void setSecurityContext(SecurityContext securityContext) {
        this.securityContext = securityContext;
    }

    public SecurityContext securityContext() {
        return securityContext;
    }

    /**
     * 进入目标 Servlet 的 {@code run-as} 作用域：保存并覆盖当前 run-as 角色（{@code role} 为 null/空白 →
     * 本 Servlet 不使用 run-as，但记住外层值以便嵌套派发后恢复）。返回先前值，供 {@link #endRunAs(String)} 恢复。
     */
    public String beginRunAs(String role) {
        String previous = runAsRole;
        runAsRole = role == null || role.isBlank() ? null : role.trim();
        return previous;
    }

    /** 退出目标 Servlet 的 {@code run-as} 作用域：恢复进入前的身份覆盖。 */
    public void endRunAs(String previous) {
        runAsRole = previous == null || previous.isBlank() ? null : previous;
    }

    /** 当前生效的 run-as 角色（null = 未启用）。 */
    public String runAsRole() {
        return runAsRole;
    }

    private static final Cookie[] NO_COOKIES = new Cookie[0];

    @Override
    public Cookie[] getCookies() {
        if (cookies == null) {
            List<String> cookieHeaders = headerValues("Cookie");
            if (cookieHeaders.isEmpty()) {
                cookies = NO_COOKIES;
                return null; // Servlet 6.0：客户端未发送 Cookie 时返回 null
            }
            List<Cookie> list = new ArrayList<>();
            for (String header : cookieHeaders) {
                // R8 S-22：按引号外分号分割，并去掉 RFC 6265 允许的 DQUOTE 包裹（对齐 Tomcat：值不含外层引号）。
                for (String part : splitCookieHeader(header)) {
                    String item = part.trim();
                    if (item.isEmpty()) {
                        continue;
                    }
                    int eq = item.indexOf('=');
                    if (eq <= 0) {
                        continue;
                    }
                    String name = item.substring(0, eq).trim();
                    String value = unquoteCookieValue(item.substring(eq + 1).trim());
                    try {
                        list.add(new Cookie(name, value));
                    } catch (IllegalArgumentException ignored) {
                        // 非法 cookie 名忽略
                    }
                }
            }
            cookies = list.toArray(new Cookie[0]);
        }
        // 空数组（无 Cookie / 仅含非法项）→ null；非空 clone 防止调用方改动缓存
        return cookies.length == 0 ? null : cookies.clone();
    }

    /** 按引号外的分号切分 Cookie 头（引号内的 {@code ;} 不切分）。 */
    private static List<String> splitCookieHeader(String header) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < header.length(); i++) {
            char c = header.charAt(i);
            if (c == '"') {
                inQuotes = !inQuotes;
                current.append(c);
            } else if (c == ';' && !inQuotes) {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        parts.add(current.toString());
        return parts;
    }

    /** 去掉 cookie-value 外层成对的双引号（RFC 6265 cookie-value 允许 DQUOTE 包裹；Tomcat 同样去引号）。 */
    private static String unquoteCookieValue(String value) {
        if (value.length() >= 2 && value.charAt(0) == '"' && value.charAt(value.length() - 1) == '"') {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    @Override
    public long getDateHeader(String name) {
        String value = getHeader(name);
        if (value == null) {
            return -1L;
        }
        try {
            return java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant().toEpochMilli();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid date header: " + value);
        }
    }

    @Override
    public String getHeader(String name) {
        List<String> values = headerValues(name);
        return values.isEmpty() ? null : values.get(0);
    }

    @Override
    public Enumeration<String> getHeaders(String name) {
        return Collections.enumeration(headerValues(name));
    }

    private List<String> headerValues(String name) {
        // 2026-12-26 性能优化：不存在时不分配 ArrayList（getHeader("Authorization") 等每请求调用常见未命中）
        List<String> values = null;
        for (Map.Entry<String, List<String>> entry : data.headers().entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name)) {
                if (values == null) {
                    values = new ArrayList<>(2);
                }
                values.addAll(entry.getValue());
            }
        }
        return values == null ? Collections.emptyList() : values;
    }

    @Override
    public Enumeration<String> getHeaderNames() {
        return Collections.enumeration(new ArrayList<>(data.headers().keySet()));
    }

    @Override
    public int getIntHeader(String name) {
        String value = getHeader(name);
        if (value == null) {
            return -1;
        }
        return Integer.parseInt(value.trim());
    }

    @Override
    public HttpServletMapping getHttpServletMapping() {
        IncludeSnapshot snap = activeIncludeSnapshot();
        if (snap != null && snap.mapping() != null) {
            return snap.mapping(); // include 目标的映射经 INCLUDE_MAPPING 属性暴露；getter 返回调用方映射
        }
        return new HttpServletMappingImpl(matchValue, mappingPattern, servletName, mappingMatch);
    }

    @Override
    public String getMethod() {
        return data.method();
    }

    @Override
    public String getPathInfo() {
        return pathInfo;
    }

    @Override
    public String getPathTranslated() {
        // R6 S-12：pathInfo 非 null 时返回经 ServletContext 映射的真实路径；无 pathInfo/docBase → null。
        String pi = getPathInfo();
        if (pi == null || pi.isEmpty()) {
            return null;
        }
        return servletContext.getRealPath(pi);
    }

    @Override
    public String getContextPath() {
        return contextPath;
    }

    @Override
    public String getQueryString() {
        IncludeSnapshot snap = activeIncludeSnapshot();
        if (snap != null) {
            return snap.queryString();
        }
        return queryString;
    }

    @Override
    public String getRemoteUser() {
        String runAs = runAsRole;
        if (runAs != null) {
            return runAs; // run-as（2026-12-26）：目标 Servlet 以 run-as 角色运行期间
        }
        SecurityContext sec = securityContext;
        return sec == null ? null : sec.getRemoteUser();
    }

    @Override
    public boolean isUserInRole(String role) {
        String runAs = runAsRole;
        if (runAs != null) {
            // run-as（2026-12-26）：以 run-as 角色判断（<security-role-ref> 映射仍生效；* 恒 false；** 同既有语义）
            if (role == null || "*".equals(role)) {
                return false;
            }
            SecurityContext sec = securityContext;
            if ("**".equals(role)) {
                return sec != null && !sec.declaredRoles().contains("**");
            }
            String mapped = role;
            ApplicationContextImpl ctx = servletContext;
            String svc = currentServletName();
            if (ctx != null && svc != null && !svc.isEmpty()) {
                Map<String, String> refs = ctx.servletRoleRefs(svc);
                if (refs != null && refs.containsKey(role)) {
                    String link = refs.get(role);
                    if (link == null || link.isEmpty()) {
                        return false;
                    }
                    mapped = link;
                }
            }
            return runAs.equals(mapped);
        }
        SecurityContext sec = securityContext;
        if (sec == null) {
            return false;
        }
        // <security-role-ref> 映射（2026-12-25）：按当前 servlet 的 role-name → role-link 转换后再判角色。
        if (role != null && !"*".equals(role) && !"**".equals(role)) {
            ApplicationContextImpl ctx = servletContext;
            String svc = currentServletName();
            if (ctx != null && svc != null && !svc.isEmpty()) {
                Map<String, String> refs = ctx.servletRoleRefs(svc);
                if (refs != null && refs.containsKey(role)) {
                    String link = refs.get(role);
                    return link != null && !link.isEmpty() && sec.isUserInRole(link);
                }
            }
        }
        return sec.isUserInRole(role);
    }

    @Override
    public Principal getUserPrincipal() {
        String runAs = runAsRole;
        if (runAs != null) {
            return new RealmPrincipal(runAs); // run-as（2026-12-26）：代表 run-as 角色的 principal
        }
        SecurityContext sec = securityContext;
        return sec == null ? null : sec.getUserPrincipal();
    }

    private static ResponseImpl unwrapResponseImpl(HttpServletResponse response) {
        HttpServletResponse current = response;
        for (int depth = 0; depth < 16 && current instanceof HttpServletResponseWrapper wrapper; depth++) {
            current = (HttpServletResponse) wrapper.getResponse();
        }
        return current instanceof ResponseImpl impl ? impl : null;
    }

    @Override
    public String getRequestedSessionId() {
        return requestedSessionId;
    }

    @Override
    public String getRequestURI() {
        IncludeSnapshot snap = activeIncludeSnapshot();
        if (snap != null) {
            return snap.requestURI();
        }
        return requestURI;
    }

    @Override
    public StringBuffer getRequestURL() {
        StringBuffer url = new StringBuffer();
        url.append(getScheme()).append("://").append(data.serverName());
        int port = data.serverPort();
        boolean defaultPort = ("http".equals(getScheme()) && port == 80)
                || ("https".equals(getScheme()) && port == 443);
        if (!defaultPort && port > 0) {
            url.append(':').append(port);
        }
        url.append(getRequestURI());
        return url;
    }

    @Override
    public String getServletPath() {
        return servletPath;
    }

    /**
     * 容器在请求进入时调用：若请求携带 JSESSIONID 且对应会话有效，解析并访问（更新最近访问时刻/过期判断），
     * 即使应用本次请求未显式调用 {@code getSession()}（TCK httpsession expireHttpSessionTest：对静态
     * index.html 的请求也计入 lastAccessedTime）。解析结果缓存，后续 {@code getSession(false)} 复用。
     */
    public void touchRequestedSession() {
        if (cachedSession != null || requestedSessionId == null || sessionManager == null) {
            return;
        }
        Session found = sessionManager.findSession(requestedSessionId);
        if (found != null) {
            cachedSession = (HttpSession) found;
            sessionIdValid = true;
        } else {
            sessionIdValid = false;
        }
    }

    @Override
    public HttpSession getSession(boolean create) {
        // R6-AUDIT-01：应用显式 invalidate() 后必须清掉本请求缓存会话（getSession(false)→null，
        // getSession(true)→新建）；后台超时（invalidateByContainer）不置此标记，保留当前请求
        // 中途的会话缓存（TCK sessionTimeoutTest）。
        if (cachedSession instanceof Session cached && cached.invalidatedByApplication()) {
            cachedSession = null;
            // 保留 requestedSessionId：Servlet 6.0 getRequestedSessionId() 返回客户端携带的原始 ID
            // （可与当前新会话不同）；isRequestedSessionIdValid() 会按 sessionManager 重新判定。
            sessionIdValid = false;
        }
        if (cachedSession != null) {
            // 同一请求内已解析的会话直接返回：后台超时不应让当前请求中途丢失会话
            // （TCK sessionTimeoutTest）；跨请求过期由 findSession 过滤；显式失效已在上方清除。
            return cachedSession;
        }
        if (requestedSessionId != null && sessionManager != null) {
            Session found = sessionManager.findSession(requestedSessionId);
            if (found != null) {
                cachedSession = (HttpSession) found;
                sessionIdValid = true;
                return cachedSession;
            }
            sessionIdValid = false;
        }
        if (!create || sessionManager == null) {
            return null;
        }
        Session created = sessionManager.createSession();
        cachedSession = (HttpSession) created;
        sessionIdValid = true;
        sendSessionCookie(created.id());
        return cachedSession;
    }

    @Override
    public HttpSession getSession() {
        return getSession(true);
    }

    /**
     * Servlet 6.0 服务端推送：仅当请求经支持 push 的 HTTP/2 连接到达（{@link RequestData#pushHandler()} 非 null）
     * 时返回新的 {@link PushBuilder}，否则返回 null（HTTP/1.1、管理面、回显适配器等）。每次调用返回独立实例。
     */
    @Override
    public PushBuilder newPushBuilder() {
        if (data.pushHandler() == null) {
            return null;
        }
        return new PushBuilderImpl(this, data, response, sessionManager);
    }

    /** 会话 Cookie 名（{@code PushBuilder} 在 cookie 模式下写入 JSESSIONID 用；无 SessionManager → JSESSIONID）。 */
    String pushSessionCookieName() {
        if (sessionManager != null && sessionManager.cookiePolicy() != null
                && sessionManager.cookiePolicy().name() != null) {
            return sessionManager.cookiePolicy().name();
        }
        return "JSESSIONID";
    }

    @Override
    public String changeSessionId() {
        HttpSession session = getSession(false);
        if (session == null) {
            throw new IllegalStateException("No session associated with this request");
        }
        sessionManager.changeSessionId((Session) session);
        String newId = session.getId();
        requestedSessionId = newId;
        sessionIdValid = true;
        sendSessionCookie(newId);
        return newId;
    }

    /** 会话 Cookie 的 {@code Expires} 值：RFC 1123 日期（GMT）。 */
    private static String httpDate(int maxAgeSeconds) {
        java.time.ZonedDateTime expires = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)
                .plusSeconds(maxAgeSeconds);
        return expires.format(java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME);
    }

    private void sendSessionCookie(String sessionId) {
        if (response == null || sessionManager == null) {
            return;
        }
        SessionCookiePolicy policy = sessionManager.cookiePolicy();
        String path = policy.path() != null ? policy.path()
                : (contextPath == null || contextPath.isEmpty() ? "/" : contextPath);
        StringBuilder cookie = new StringBuilder();
        cookie.append(policy.name()).append('=').append(sessionId);
        // 顺序按 Servlet SessionCookieConfig / TCK（sessioncookieconfig constructortest1）：
        // name=value; Expires=<HTTP date>; Path=...; Domain=...; Max-Age=...; HttpOnly; SameSite; Secure。
        if (policy.maxAge() >= 0) {
            cookie.append("; Expires=").append(httpDate(policy.maxAge()));
        }
        cookie.append("; Path=").append(path);
        // R6 M13/S-13：<cookie-config> domain / max-age 生效（SessionCookiePolicy 已携带；-1=会话 Cookie）。
        if (policy.domain() != null && !policy.domain().isEmpty()) {
            cookie.append("; Domain=").append(policy.domain());
        }
        if (policy.maxAge() >= 0) {
            cookie.append("; Max-Age=").append(policy.maxAge());
        }
        if (policy.httpOnly()) {
            cookie.append("; HttpOnly");
        }
        if (policy.sameSite() != null) {
            cookie.append("; SameSite=").append(policy.sameSite());
        }
        if (policy.secure() || data.secure()) {
            cookie.append("; Secure");
        }
        // R7（TCK invalidateHttpSessionxTest）：容器会话 Cookie 不受 include 目标响应头隔离限制
        // （见 ResponseImpl.addSessionCookieHeader）；应用 addCookie/addHeader 仍被 includeDepth 拦截。
        response.addSessionCookieHeader(cookie.toString());
    }

    @Override
    public boolean isRequestedSessionIdValid() {
        if (requestedSessionId == null || sessionManager == null) {
            return false;
        }
        return sessionManager.findSession(requestedSessionId) != null;
    }

    @Override
    public boolean isRequestedSessionIdFromCookie() {
        return requestedSessionIdFromCookie;
    }

    @Override
    public boolean isRequestedSessionIdFromURL() {
        return requestedSessionIdFromURL;
    }

    @Override
    public boolean authenticate(HttpServletResponse response) throws IOException, ServletException {
        SecurityContext sec = securityContext;
        if (sec == null) {
            return false;
        }
        // Jakarta Authentication Servlet profile §3.10：配置了 provider 时 authenticate() 必须走
        // JASPIC validateRequest（isMandatory=true + isAuthenticationRequest=true），而不是容器管理认证。
        JaspicHandler jaspic = sec.jaspicHandler();
        if (jaspic != null) {
            return jaspic.authenticate(response);
        }
        if (sec.isAuthenticated()) {
            return true;
        }
        // 2026-12-26 第三轮审查 M-2：3 参 authenticate(response) 也走 detailed 路径：
        // 非流式 body 支持 auth-int（流式 → null，与 SecurityEnforcer 同取舍 → 401）；成功写 Authentication-Info。
        SecurityContext.HeaderAuthResult authResult = sec.tryHeaderAuthDetailed(getHeader("Authorization"),
                getMethod(), authRequestTarget(), data.hasStreamingBody() ? null : data.body());
        if (authResult.authenticated()) {
            if (response != null && !response.isCommitted() && authResult.authenticationInfo() != null) {
                response.setHeader("Authentication-Info", authResult.authenticationInfo());
            }
            return true;
        }
        if (SecurityContext.FORM.equals(sec.authMethod())) {
            // FORM（2026-12-25）：保存当前请求并 302 到 form-login-page；返回 false（尚未认证）。
            String loginPage = sec.formLoginPage();
            if (loginPage == null || loginPage.isBlank()) {
                return false;
            }
            HttpSession session = getSession(true);
            if (session != null) {
                String q = getQueryString();
                session.setAttribute(SecurityContext.FORM_SAVED_REQUEST_ATTR,
                        q == null || q.isEmpty() ? getRequestURI() : getRequestURI() + "?" + q);
            }
            if (response != null) {
                if (response.isCommitted()) {
                    throw new IllegalStateException("Response is already committed");
                }
                String cp = getContextPath() == null ? "" : getContextPath();
                ResponseImpl target = unwrapResponseImpl(response);
                if (target != null) {
                    // Servlet 6.0 §5.5：FORM 登录 302 Location 必须为绝对 URL（TCK secform 客户端用 new URL(location)）。
                    target.sendRedirect(cp + loginPage);
                } else {
                    response.sendRedirect(cp + loginPage);
                }
            }
            return false;
        }
        if (SecurityContext.CLIENT_CERT.equals(sec.authMethod())) {
            // CLIENT-CERT（2026-12-26）：无 challenge scheme；未认证 → 直接 401（无 WWW-Authenticate）
            if (response != null) {
                if (response.isCommitted()) {
                    throw new IllegalStateException("Response is already committed");
                }
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
            }
            return false;
        }
        if (!sec.supportsChallenge()) {
            return false;
        }
        String challenge = sec.challenge();
        if (response != null && challenge != null) {
            if (response.isCommitted()) {
                throw new IllegalStateException("Response is already committed");
            }
            response.setHeader("WWW-Authenticate", challenge);
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
        }
        return false;
    }

    @Override
    public void login(String username, String password) throws ServletException {
        SecurityContext sec = securityContext;
        if (sec == null) {
            throw new ServletException("No realm configured for this context");
        }
        if (sec.isJaspic()) {
            // 规范 §3.10：配置了 provider 时 login(user,pass) 与 JASPIC 机制不兼容 → ServletException。
            throw new ServletException(
                    "HttpServletRequest.login is not supported when Jakarta Authentication is configured for this context");
        }
        if (sec.isAuthenticated()) {
            throw new ServletException("The request is already authenticated");
        }
        if (!sec.login(username, password)) {
            throw new ServletException("Authentication failed");
        }
        if (SecurityContext.FORM.equals(sec.authMethod())) {
            boolean hadSession = getSession(false) != null;
            HttpSession session = getSession(true);
            if (session != null) {
                session.setAttribute(SecurityContext.FORM_USER_ATTR, sec.getRemoteUser());
                if (hadSession) {
                    // session fixation 防护（2026-12-26）：已有会话登录成功 → 更换会话 ID（属性保留、旧 ID 失效）；
                    // 新建会话的 ID 本身随机（且 changeSessionId 会再发一次 Set-Cookie）→ 不换。
                    changeSessionId();
                }
            }
        }
    }

    @Override
    public void logout() throws ServletException {
        SecurityContext sec = securityContext;
        if (sec != null) {
            // Jakarta Authentication §3.10：配置了 provider 时 logout() 先对当前请求的 ServerAuthContext
            // 调 cleanSubject（同一 MessageInfo / Subject），再清理容器身份与会话注册状态。
            // R7：cleanSubject 抛异常时也必须清除容器侧身份/会话注册（try/finally）——否则 SAM 失败会让
            // 已注册 JASPIC 会话继续可认证（logout 失败但旧会话仍有效）；异常仍向调用方 ServletException 传播。
            try {
                JaspicHandler jaspic = sec.jaspicHandler();
                if (jaspic != null) {
                    jaspic.logout();
                }
            } finally {
                sec.logout();
                // 会话身份清理唯一出口（P2-7）：FORM 会话身份 + JASPIC registerSession 注册状态（经
                // JaspicSessionStore 单一实现清除；无 provider 的旧路径同样清理）。
                HttpSession session = getSession(false);
                if (session != null) {
                    session.removeAttribute(SecurityContext.FORM_USER_ATTR);
                    session.removeAttribute(SecurityContext.FORM_SAVED_REQUEST_ATTR);
                    JaspicSessionStore.clear(session);
                }
            }
        }
    }

    /** DIGEST 的 {@code uri} 参数比对用：request-target = path + "?query"（与 HTTP/1.1 request-line 同形）。 */
    private String authRequestTarget() {
        String uri = getRequestURI();
        String q = getQueryString();
        return q == null || q.isEmpty() ? uri : uri + "?" + q;
    }

    @Override
    public Collection<Part> getParts() throws IOException, ServletException {
        ensureParametersParsed();
        if (!multipartParsed) {
            // 未被 ensureParametersParsed 解析：按规范抛 ServletException
            if (!isMultipartRequest()) {
                throw new ServletException("Request is not multipart/form-data");
            }
            if (resolveMultipartConfig() == null) {
                throw new ServletException(
                        "No multipart config (@MultipartConfig or <multipart-config>) for this servlet");
            }
            parseMultipart();
        }
        return multipartParts;
    }

    @Override
    public Part getPart(String name) throws IOException, ServletException {
        Collection<Part> all = getParts();
        if (name == null) {
            return null;
        }
        for (Part part : all) {
            if (name.equals(part.getName())) {
                return part;
            }
        }
        return null;
    }

    /**
     * 请求结束（含异步完成、错误页与失败路径）后由容器调用：删除 {@code fileSizeThreshold} 自动落盘的
     * multipart 临时文件；显式 {@link Part#write(String)} 写出的目标文件保留。幂等；不会抛出异常。
     *
     * <p>由 {@code ContainerAdapter.service(...)} 在 finally 中调用；异步请求的清理发生在
     * {@code awaitAsyncCompletion(...)} 返回（异步完成/超时）之后，因此异步处理期间临时文件保持可用。</p>
     */
    public void cleanupMultipart() {
        for (Part part : multipartParts) {
            if (part instanceof PartImpl pi) {
                pi.cleanupSpill();
            }
        }
    }

    // ------------------------------------------------------------------
    // multipart/form-data 支持（OWC-DESIGN-012）

    private boolean isMultipartRequest() {
        String contentType = getContentType();
        return contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("multipart/form-data");
    }

    /** 当前 servlet 的 multipart 配置：字段优先 → 按 servletName 从注册表回退。 */
    private MultipartConfigElement resolveMultipartConfig() {
        MultipartConfigElement cfg = this.multipartConfig;
        if (cfg != null) {
            return cfg;
        }
        try {
            ServletRegistration reg = servletContext.getServletRegistration(currentServletName());
            if (reg instanceof ServletRegistrationImpl sri) {
                return sri.multipartConfig();
            }
        } catch (RuntimeException ignored) {
            // fall through
        }
        return null;
    }

    /** 解析 multipart 请求体（幂等）；失败不置 parsed（下次仍会重试并抛出）。 */
    private synchronized void parseMultipart() throws ServletException, IOException {
        if (multipartParsed) {
            return;
        }
        if (inputStreamObtained || readerObtained) {
            throw new IllegalStateException(
                    "getParts/getPart cannot be called after getInputStream()/getReader()");
        }
        MultipartConfigElement cfg = resolveMultipartConfig();
        if (cfg == null) {
            throw new ServletException(
                    "No multipart config (@MultipartConfig or <multipart-config>) for this servlet");
        }
        String contentType = getContentType();
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("multipart/form-data")) {
            throw new ServletException("Request is not multipart/form-data");
        }
        String location = multipartLocation(cfg);
        MultipartProgressListener progress = resolveProgressListener();
        // 过期临时文件兜底清扫：每个 location 每 JVM 一次（启动时另对 java.io.tmpdir 清扫一次）
        MultipartTempFiles.sweepStaleOnce(location);
        List<PartImpl> parsed;
        if (data.hasStreamingBody()) {
            // HTTP/1.1 固定 Content-Length 流式请求体（2026-12-26）：边读边解析，不把整包复制成 byte[]
            InputStream bodyStream = data.openStreamingBody();
            long declared = data.streamingContentLength();
            try {
                parsed = MultipartParser.parseStream(bodyStream, contentType, cfg, location, progress, declared);
            } finally {
                // 读完残余请求体（epilogue / 解析失败后的剩余字节）：连接器据此完成流式 body 并保持 keep-alive
                drainQuietly(bodyStream);
            }
        } else {
            parsed = MultipartParser.parse(data.body(), contentType, cfg, location, progress);
        }
        List<Part> parts = new ArrayList<>(parsed.size());
        Map<String, Part> byName = new LinkedHashMap<>();
        for (PartImpl part : parsed) {
            parts.add(part);
            byName.putIfAbsent(part.getName(), part);
        }
        this.multipartParts = Collections.unmodifiableList(parts);
        this.multipartByName = byName;
        this.multipartParsed = true;
    }

    /** 进度监听器（OWC 扩展）：请求属性优先 → ServletContext 属性；均无 → null（零开销）。 */
    private MultipartProgressListener resolveProgressListener() {
        Object attr = attributes.get(MultipartProgressListener.REQUEST_ATTRIBUTE);
        if (attr instanceof MultipartProgressListener listener) {
            return listener;
        }
        try {
            Object ctxAttr = servletContext.getAttribute(MultipartProgressListener.CONTEXT_ATTRIBUTE);
            if (ctxAttr instanceof MultipartProgressListener listener) {
                return listener;
            }
        } catch (RuntimeException ignored) {
            // fall through
        }
        return null;
    }

    /**
     * 流式 multipart 解析结束后把请求体流读尽（epilogue 或失败后的残余）：保证连接器请求体流正常结束，
     * 使 keep-alive 连接可复用；失败尽力而为，不覆盖原始解析结果/异常。
     */
    private static void drainQuietly(InputStream in) {
        if (in == null) {
            return;
        }
        try {
            byte[] buf = new byte[8192];
            while (in.read(buf) > 0) {
                // discard
            }
        } catch (IOException | RuntimeException ignored) {
            // 排空失败：连接器会在请求结束时按未消费处理（必要时关闭连接）
        }
    }

    /** Part.write 的相对路径基准：MultipartConfigElement.location → ServletContext 临时目录 → java.io.tmpdir。 */
    private String multipartLocation(MultipartConfigElement cfg) {
        String location = cfg.getLocation();
        if (location != null && !location.isBlank()) {
            return location;
        }
        try {
            Object tmp = servletContext.getAttribute("jakarta.servlet.context.tempdir");
            if (tmp != null) {
                return String.valueOf(tmp);
            }
        } catch (RuntimeException ignored) {
            // fall through
        }
        return System.getProperty("java.io.tmpdir", ".");
    }

    @Override
    @CompatibilityStatus(value = CompatibilityStatus.Status.SUPPORTED, phase = "Phase 8",
            note = "Servlet 3.1/6.0 HTTP upgrade：连接器延迟接管，HttpUpgradeHandler 经 WebConnection 读写原始字节（2026-12-26）")
    public <T extends HttpUpgradeHandler> T upgrade(Class<T> handlerClass) throws IOException, ServletException {
        if (handlerClass == null) {
            throw new ServletException("handlerClass must not be null");
        }
        ServletUpgradeSupport support = upgradeSupport;
        if (support == null) {
            throw new ServletException("upgrade() is not supported for this request");
        }
        synchronized (upgradeLock) {
            if (upgraded) {
                throw new IllegalStateException("Request has already been upgraded");
            }
            if (response != null && response.isCommitted()) {
                throw new IllegalStateException("Cannot upgrade: the response has already been committed");
            }
        }
        T handler;
        try {
            java.lang.reflect.Constructor<T> ctor = handlerClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            handler = ctor.newInstance();
        } catch (ReflectiveOperationException e) {
            throw new ServletException("Cannot instantiate HttpUpgradeHandler " + handlerClass.getName(), e);
        }

        UpgradeWebConnection webConnection = new UpgradeWebConnection(this);
        AtomicBoolean initDone = new AtomicBoolean();
        AtomicBoolean closedSeen = new AtomicBoolean();
        AtomicBoolean destroyed = new AtomicBoolean();
        Runnable doDestroy = () -> {
            if (destroyed.compareAndSet(false, true)) {
                try {
                    handler.destroy();
                } catch (Throwable ignored) {
                    // 关闭回调线程：destroy 失败不得影响连接清理
                }
            }
        };
        ServletUpgradeSupport.Listener listener = new ServletUpgradeSupport.Listener() {
            @Override
            public void onData(byte[] data, int offset, int length) {
                webConnection.onData(data, offset, length);
            }

            @Override
            public void onClosed() {
                closedSeen.set(true);
                webConnection.onClosed();
                if (initDone.get()) {
                    doDestroy.run();
                }
            }
        };
        ServletUpgradeSupport.Connection handle;
        try {
            handle = support.takeover(listener);
        } catch (RuntimeException e) {
            throw new ServletException("Failed to upgrade the connection: " + e.getMessage(), e);
        }
        if (handle == null) {
            throw new ServletException("The connection can no longer be upgraded");
        }
        webConnection.bind(handle);
        synchronized (upgradeLock) {
            upgraded = true;
        }
        if (response != null) {
            // 升级后禁止写正常 HTTP 响应：视为已提交；容器（ContainerAdapter）据此跳过正常响应写回。
            response.markCommitted();
        }
        try {
            handler.init(webConnection);
        } catch (RuntimeException e) {
            initDone.set(true);
            try {
                webConnection.close();
            } catch (Exception ignored) {
                // best effort
            }
            doDestroy.run();
            throw new ServletException("HttpUpgradeHandler.init failed", e);
        }
        initDone.set(true);
        if (closedSeen.get()) {
            doDestroy.run();
        }
        return handler;
    }

    // ------------------------------------------------------------------
    // 测试/容器辅助
    // ------------------------------------------------------------------

    /** 当前 servlet 实例名（容器用于错误属性）。 */
    public String currentServletName() {
        return servletName;
    }

    public void markAsyncComplete() {
        this.asyncStarted = false;
        this.asyncPending = false;
    }

    /**
     * 异步周期（可能被新周期取代）的获胜完成路径调用：仅当仍是当前 AsyncContext 时清除 asyncStarted /
     * asyncPending（R8 S-14b）。旧周期完成不得清掉新周期的等待记账。
     */
    public void markAsyncComplete(AsyncContextImpl completedContext) {
        if (completedContext == null || asyncContext == completedContext) {
            this.asyncPending = false;
            // R2 async（TCK servletrequest30#asyncStartedTest3）：在启动异步的同一 service 线程里调用
            // complete() 后、返回容器前，isAsyncStarted() 仍须为 true；容器重新获得控制权时清除
            // （ContainerAdapter.clearAsyncStarted() / 派发目标进入时 markAsyncDispatchEntered()）。
            if (Thread.currentThread() != asyncStartThread) {
                this.asyncStarted = false;
            }
        }
    }

    /** R2 async：顶层 service() 返回容器后清除 isAsyncStarted（异步仍在等待/已同步 complete 两种路径）。 */
    public void clearAsyncStarted() {
        this.asyncStarted = false;
    }

    /** R8 S-14(b)：进入 ASYNC 派发目标前清除「异步模式」标志；asyncPending 保持 true 供容器继续等待。 */
    public void markAsyncDispatchEntered() {
        this.asyncStarted = false;
    }

    /** 容器内部：异步周期是否尚未结束（用于 ContainerAdapter 在 pipeline 返回后决定是否 await）。 */
    public boolean isAsyncPending() {
        return asyncPending;
    }

    /**
     * R8 m3：async 超时的 500 error dispatch 已完成；若错误页未调用 complete()/dispatch()，由容器 complete
     * 异步周期（触发 onComplete 并清除 asyncPending）。非超时路径 no-op。
     */
    public void completeTimedOutAsyncIfPending() {
        AsyncContextImpl ctx = asyncContext;
        if (ctx != null && ctx.isTimeoutErrorPending()) {
            ctx.completeFromContainer();
        }
    }

    public void resetAsyncContext() {
        this.asyncContext = null;
        this.asyncStarted = false;
        this.asyncPending = false;
        this.asyncStartThread = null;
        this.pendingAsyncDispatch = null;
        this.activeDispatchContext = null;
    }

    /** 供 AsyncContextImpl 访问（同包）。 */
    AsyncContextImpl asyncContextImpl() {
        return asyncContext;
    }

    @Override
    public String toString() {
        return "RequestImpl[" + data.method() + " " + requestURI + "]";
    }
}
