package com.openweb.owc.servlet;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletMapping;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link AsyncContext} 实现。
 *
 * <p>Phase 4 语义：startAsync → 业务线程异步完成后 complete()/dispatch()/setTimeout 超时处理；
 * 容器 Worker 线程在适配器层等待完成（功能完整，线程释放优化留待后续阶段）。</p>
 */
public final class AsyncContextImpl implements AsyncContext {

    private static final Logger LOG = LoggerFactory.getLogger(AsyncContextImpl.class);

    private final RequestImpl request;
    private final ServletRequest originalRequest;
    private final ServletResponse originalResponse;
    /** startAsync()/startAsync(req,res) 传入的是否就是容器原始 request/response（非应用包装器）。 */
    private final boolean originalRequestAndResponse;
    /** 监听器连同注册时传入/绑定的 request/response（Servlet 6.0：3 参 addListener 的事件必须携带传入对象）。 */
    private final List<ListenerEntry> listeners = new CopyOnWriteArrayList<>();
    private final CountDownLatch done = new CountDownLatch(1);
    /**
     * R9-SERVLET-02：startAsync() 时的原始请求路径元素快照（{@code jakarta.servlet.async.*} 来源）。
     * 之后可能先经 error-page / forward 等派发再调用 {@code AsyncContext.dispatch(path)}，当前请求字段已是
     * 错误页的映射；异步属性必须始终反映「进入异步周期时的原始请求」，故在 startAsync 时快照。
     */
    private final String asyncRequestUri;
    private final String asyncContextPath;
    private final String asyncServletPath;
    private final String asyncPathInfo;
    private final String asyncQueryString;
    private final HttpServletMapping asyncMapping;
    /** R9-SERVLET-02：异步派发属性是否已写入（内部 boolean，不用属性非 null 判断：应用可预置同名属性）。 */
    private boolean asyncDispatchAttributesSet;

    /**
     * 异步周期状态：ACTIVE →（DISPATCHING →）COMPLETED（F5：CAS 保证唯一胜者，onComplete 至多一次）。
     * R8 m3：超时未被 onTimeout 处理时先进入 TIMEOUT_ERROR（已 sendError(500)，等待容器做 500 error dispatch；
     * 该 error page 仍可 complete()/dispatch()），由容器或 error page 转入 COMPLETED。
     */
    private static final int STATE_ACTIVE = 0;
    private static final int STATE_DISPATCHING = 1;
    private static final int STATE_COMPLETED = 2;
    private static final int STATE_TIMEOUT_ERROR = 3;
    private final AtomicInteger state = new AtomicInteger(STATE_ACTIVE);

    private volatile long timeout = 30000L;
    private volatile boolean timeoutFired;
    private ScheduledFuture<?> timerFuture;

    private record ListenerEntry(AsyncListener listener, ServletRequest request, ServletResponse response) {
    }

    AsyncContextImpl(RequestImpl request, ServletRequest originalRequest, ServletResponse originalResponse) {
        this.request = request;
        // 2026-12-26 R6 S-14(a)/S-08：无参 startAsync() 由 RequestImpl 传入内部 RequestImpl/ResponseImpl，
        // 规范要求 getRequest()/getResponse() 返回应用可见的 facade；若应用传入包装器则原样保留（S-08）。
        ServletRequest req = originalRequest;
        ServletResponse resp = originalResponse;
        boolean reqIsInternal = req == request;
        boolean respIsInternal = resp == request.responseImpl();
        this.originalRequestAndResponse = (reqIsInternal || req == request.facade())
                && (respIsInternal || resp == request.responseImpl().facade());
        this.originalRequest = reqIsInternal ? request.facade() : req;
        this.originalResponse = respIsInternal ? request.responseImpl().facade() : resp;
        // R9-SERVLET-02：快照 startAsync 时的原始路径元素（后续 error-page/forward 派发不得污染异步属性）。
        this.asyncRequestUri = request.getRequestURI();
        this.asyncContextPath = request.getContextPath();
        this.asyncServletPath = request.getServletPath();
        this.asyncPathInfo = request.getPathInfo();
        this.asyncQueryString = request.getQueryString();
        this.asyncMapping = request.getHttpServletMapping();
    }

    /** 由 RequestImpl.startAsync 调用：启动超时计时。 */
    void startTimer() {
        synchronized (this) {
            if (timerFuture != null) {
                timerFuture.cancel(false);
                timerFuture = null;
            }
            if (timeout > 0 && state.get() == STATE_ACTIVE) {
                try {
                    // 定时器线程固定为 owc-async-timer（见 AsyncExecutor）；stop 期间可能已关闭 → 忽略
                    timerFuture = AsyncExecutor.timer().schedule(this::fireTimeout, timeout, TimeUnit.MILLISECONDS);
                } catch (RejectedExecutionException e) {
                    LOG.debug("Async timer unavailable (executor shut down); timeout not scheduled");
                }
            }
        }
    }

    private void cancelTimer() {
        synchronized (this) {
            if (timerFuture != null) {
                timerFuture.cancel(false);
                timerFuture = null;
            }
        }
    }

    // ------------------------------------------------------------------
    // TCCL（SR-7 横切）：异步线程上的应用回调必须运行在 webapp ClassLoader 下
    // ------------------------------------------------------------------

    /** 本请求所属 webapp 的 ClassLoader（不可得 → null）。 */
    private ClassLoader webappClassLoader() {
        try {
            ServletContext sc = request.getServletContext();
            return sc == null ? null : sc.getClassLoader();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /** 在给定 ClassLoader 下执行回调并恢复调用前 TCCL（null → 原样执行，不做切换）。 */
    static void withWebappClassLoader(ClassLoader webappCl, Runnable action) {
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        boolean switched = webappCl != null && webappCl != previous;
        if (switched) {
            Thread.currentThread().setContextClassLoader(webappCl);
        }
        try {
            action.run();
        } finally {
            if (switched) {
                Thread.currentThread().setContextClassLoader(previous);
            }
        }
    }

    /** 以本请求 webapp 的 ClassLoader 执行应用回调。 */
    private void withWebappClassLoader(Runnable action) {
        withWebappClassLoader(webappClassLoader(), action);
    }

    private void fireTimeout() {
        // F5：dispatch 已接管（DISPATCHING）或已完成 → 超时定时器不得再完成该异步周期。
        if (state.get() != STATE_ACTIVE) {
            return;
        }
        timeoutFired = true;
        // 2026-12-26 R6 S-07：定时器线程（单线程 owc-async-timer）只调度，不执行应用回调/派发目标——
        // 否则某个请求的 onTimeout 里 dispatch() 到慢目标会拖住全 JVM 其它 async 超时。
        // 2026-12-26 R7-SERVLET-01：超时回调必须与 app AsyncContext.start() 共用的 owc-async 池隔离——
        // 使用 AsyncExecutor 的独立有界超时执行器（owc-timeout-N）；应用池被阻塞任务占满时超时仍按时生效。
        // 执行器饱和/关闭（拒绝）时走兜底：不丢超时（按时 500 完成请求），且应用 onComplete 不回到 timer 线程执行。
        // SR-7：超时执行器是进程级共享线程池（中性 TCCL）→ 在这里显式切到本请求 webapp 的 ClassLoader，
        // 使 onTimeout / onComplete 等应用回调拿到正确的 TCCL（同时避免共享线程钉住某个 webapp 的 CL）。
        ClassLoader webappCl = webappClassLoader();
        if (!AsyncExecutor.executeTimeout(() -> withWebappClassLoader(webappCl, this::handleTimeout))) {
            LOG.warn("Async timeout callback rejected (timeout executor saturated/shutting down)");
            handleTimeoutRejected();
        }
    }

    /** 超时处理主体（运行于 AsyncExecutor 线程，绝不占用 owc-async-timer）。 */
    private void handleTimeout() {
        if (state.get() != STATE_ACTIVE) {
            return;
        }
        for (ListenerEntry entry : listeners) {
            try {
                entry.listener().onTimeout(new AsyncEvent(this, entry.request(), entry.response()));
            } catch (IOException | RuntimeException e) {
                LOG.warn("AsyncListener.onTimeout failed: {}", e.toString());
            }
        }
        if (state.get() == STATE_ACTIVE) {
            // 超时未被应用处理：Servlet 6.0 §2.3.3.4 要求「perform an error dispatch with status 500」。
            // 进入 TIMEOUT_ERROR 并唤醒容器线程 → ContainerAdapter.handleErrorStatus 派发 <error-page>500</error-page>；
            // onComplete 延后到 error page 返回之后（onTimeout → error dispatch → onComplete，对齐 Tomcat）。
            enterTimeoutError();
        }
    }

    /** 超时回调无法入队（线程池饱和/关闭）时的兜底：仍以 500 结束并唤醒等待中的容器线程。 */
    private void handleTimeoutRejected() {
        if (state.get() != STATE_ACTIVE) {
            return;
        }
        // R7-SERVLET-01：绝不在单线程 owc-async-timer 上运行应用回调。这里只做状态转换 + 500 标记 + 唤醒容器；
        // 500 error dispatch 与 onComplete 由容器线程在 await 返回后执行（同样不在 timer 线程）。
        enterTimeoutError();
    }

    /**
     * R8 m3：超时未被应用处理（onTimeout 未 complete()/dispatch()）→ 标记 500 并进入 TIMEOUT_ERROR，
     * 唤醒 ContainerAdapter 执行 500 error dispatch。完成后由容器（或 error page 的 complete()/dispatch()）
     * 触发 onComplete，因此顺序为 onTimeout → error dispatch → onComplete。
     */
    private void enterTimeoutError() {
        if (!state.compareAndSet(STATE_ACTIVE, STATE_TIMEOUT_ERROR)) {
            return;
        }
        markTimeoutError();
        cancelTimer();
        // 超时后请求已离开异步模式（error dispatch 为 ERROR 类型）；getAsyncContext() 仍可用，供 error page
        // 调用 complete()/dispatch()。
        request.markAsyncDispatchEntered();
        // 唤醒等待中的容器线程（不丢超时）：await 返回 true 后走 handleErrorStatus 的 error-page 派发。
        request.signalAsyncChange();
        done.countDown();
    }

    /** 容器内部：500 error dispatch 已返回，错误页未 complete()/dispatch() → 由容器 complete（触发 onComplete）。 */
    void completeFromContainer() {
        if (state.compareAndSet(STATE_TIMEOUT_ERROR, STATE_COMPLETED)) {
            finishCompletion();
        }
    }

    /** 是否处于「超时 500 error dispatch 进行中」（容器据此在 error handling 后完成异步周期）。 */
    boolean isTimeoutErrorPending() {
        return state.get() == STATE_TIMEOUT_ERROR;
    }

    /**
     * R8 m3：async 超时的 500 错误标记。优先 sendError(500)（使容器走 500 error dispatch / 默认错误体）；
     * 响应已提交时无法改写错误体，仅尽力 setStatus(500) 后完成（已发送内容无法替换）。
     */
    private void markTimeoutError() {
        ResponseImpl response = request.responseImpl();
        try {
            if (!response.isErrorSent()) {
                response.sendError(500);
            }
        } catch (RuntimeException | IOException e) {
            try {
                response.setStatus(500);
            } catch (RuntimeException ignored) {
                // 已提交则忽略
            }
        }
    }

    /** 异步派发（ASYNC dispatcher）目标返回后的收尾：DISPATCHING → COMPLETED，然后触发一次 onComplete。 */
    private void finishDispatchCompletion() {
        if (!state.compareAndSet(STATE_DISPATCHING, STATE_COMPLETED)) {
            return;
        }
        finishCompletion();
    }

    /** 唯一胜者（COMPLETED 状态所有者）调用：取消定时器、通知 onComplete（至多一次）、唤醒等待线程。 */
    private void finishCompletion() {
        cancelTimer();
        notifyCompleteListeners();
        request.markAsyncComplete(this);
        request.signalAsyncChange();
        done.countDown();
    }

    /** 仅通知 onComplete 监听器（不改变状态/不 countDown）；正常完成与拒绝兜底延后通知共用。 */
    private void notifyCompleteListeners() {
        for (ListenerEntry entry : listeners) {
            // SR-7：onComplete 可能由 owc-async / owc-timeout / 容器线程触发，统一在 webapp ClassLoader 下执行。
            withWebappClassLoader(() -> {
                try {
                    entry.listener().onComplete(new AsyncEvent(this, entry.request(), entry.response()));
                } catch (IOException | RuntimeException e) {
                    LOG.warn("AsyncListener.onComplete failed: {}", e.toString());
                }
            });
        }
    }

    /** R2 async：在 ASYNC 派发目标内重新 startAsync 时通知旧 AsyncContext 的监听器（Servlet 6.0 onStartAsync）。 */
    void notifyStartAsyncListeners() {
        for (ListenerEntry entry : listeners) {
            withWebappClassLoader(() -> {
                try {
                    entry.listener().onStartAsync(new AsyncEvent(this, entry.request(), entry.response()));
                } catch (IOException | RuntimeException e) {
                    LOG.warn("AsyncListener.onStartAsync failed: {}", e.toString());
                }
            });
        }
    }

    private void fireError(Throwable error) {
        for (ListenerEntry entry : listeners) {
            withWebappClassLoader(() -> {
                try {
                    entry.listener().onError(new AsyncEvent(this, entry.request(), entry.response(), error));
                } catch (IOException | RuntimeException e) {
                    LOG.warn("AsyncListener.onError failed: {}", e.toString());
                }
            });
        }
    }

    boolean await(long timeoutMillis) throws InterruptedException {
        return done.await(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    // ------------------------------------------------------------------
    // AsyncContext
    // ------------------------------------------------------------------

    @Override
    public ServletRequest getRequest() {
        return originalRequest;
    }

    @Override
    public ServletResponse getResponse() {
        return originalResponse;
    }

    @Override
    public boolean hasOriginalRequestAndResponse() {
        return originalRequestAndResponse;
    }

    @Override
    public void dispatch() {
        String contextPath = request.getContextPath();
        // 2026-12-26 R7-A4（承接 R6 S-11）：公开 getRequestURI() 现在是原始（未解码）路径；无参 dispatch 的
        // 映射目标必须是解码/规范化后的路径，否则含 %20/%3F/点段 的 URI 会派发到错误目标（或 404）。
        String uri = request.decodedRequestURI();
        String path = uri;
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            path = uri.substring(contextPath.length());
            if (path.isEmpty()) {
                path = "/";
            }
        }
        dispatchPath(request.servletContextImpl(), path);
    }

    @Override
    public void dispatch(String path) {
        dispatchPath(request.servletContextImpl(), path);
    }

    @Override
    public void dispatch(ServletContext context, String path) {
        // R2 async：Servlet 6.0 的 AsyncContext.dispatch(ServletContext, path) 支持跨 Context 异步派发
        // （TCK dispatchtest#dispatchReturnTest4/5、startAsyncAgainTest12-17、negativeDispatchTest8/9/12/13）。
        // 之前这里直接拒绝所有非当前 Context → IllegalArgumentException: Cross-context dispatch is not supported。
        ApplicationContextImpl target = null;
        if (context != null && context == request.getServletContext()) {
            target = request.servletContextImpl();
        } else if (context instanceof ApplicationContextImpl impl) {
            target = impl;
        }
        if (target == null) {
            throw new IllegalArgumentException("ServletContext was not created by OWC");
        }
        dispatchPath(target, path);
    }

    /**
     * 异步派发入口（R2 async）：只做状态校验/抢占（ACTIVE/TIMEOUT_ERROR → DISPATCHING）、取消超时、
     * 暴露原始异步属性，并把目标交给容器等待线程延迟执行——<b>绝不在调用线程内同步执行目标</b>。
     * 这样 dispatch() 立即返回，调用方后续输出（"dispatch return"）先于目标输出（"After dispatch"）；
     * 目标由 AsyncExecutor 异步线程运行，原 service() 调用已返回（对齐 Tomcat 的 ASYNC_DISPATCH 语义）。
     */
    private void dispatchPath(ApplicationContextImpl targetContext, String path) {
        int fromState = state.get();
        // R8 m3：正常周期 ACTIVE 可 dispatch；超时 error dispatch 期间（TIMEOUT_ERROR）error page 也可 dispatch
        //（规范：错误页可调用 AsyncContext.dispatch()，容器不再额外 complete）。
        if (fromState != STATE_ACTIVE && fromState != STATE_TIMEOUT_ERROR) {
            throw new IllegalStateException("AsyncContext has already completed");
        }
        if (path == null) {
            throw new IllegalArgumentException("path must not be null");
        }
        if (!path.startsWith("/")) {
            throw new IllegalArgumentException("path must start with '/'");
        }
        // F5/R2：抢占异步周期（ACTIVE/TIMEOUT_ERROR → DISPATCHING）；并发的 dispatch/complete/超时只能有一个生效。
        // 目标返回后由 finishDispatchCompletion() 转入 COMPLETED；期间再次 dispatch()（同一 AsyncContext）抛 ISE。
        if (!state.compareAndSet(fromState, STATE_DISPATCHING)) {
            throw new IllegalStateException("AsyncContext has already completed or is dispatching");
        }
        // 派发已接管该异步周期：取消超时定时器（避免目标执行期间超时再次触发 complete）。
        cancelTimer();
        DispatchSupport support = targetContext != null ? targetContext.dispatchSupport() : request.dispatchSupport();
        if (support == null) {
            state.compareAndSet(STATE_DISPATCHING, fromState);
            throw new IllegalStateException("No dispatcher available");
        }
        // R8 S-14(b)：dispatch 已使请求离开异步模式（Servlet 6.0 §2.3.3.4：isAsyncStarted() 在 dispatch 后返回
        // false）；asyncPending 仍为 true，容器继续 await。getAsyncContext() 仍可用（旧 AsyncContext 保留）。
        request.markAsyncDispatchEntered();
        // R8 m3：AsyncContext.dispatch 必须暴露原始请求路径属性（Servlet 6.0 §2.3.3.3 / "Dispatched Request
        // Parameters"）；只在首次异步派发时写入，重复派发始终保留原始路径元素（对齐 Tomcat 实现）。
        setAsyncDispatchAttributes();
        // 2026-12-26 R6 S-08：保留 startAsync(req,res) 传入的（可能被 Filter 包装的）request/response，
        // 由待执行任务在 ASYNC 派发时交给目标（7 参 dispatch）。
        request.scheduleAsyncDispatch(new PendingDispatch(this, targetContext, withCurrentQuery(path)));
    }

    /**
     * 异步派发目标路径的 query 语义：路径显式带 query 时以路径为准；否则沿用调用 dispatch() 时请求的
     * 当前 query（例如 forward 到 /AsyncTestServlet?testname=forwardDummy1 后在目标内无参 dispatch()，
     * forward 返回时状态虽被恢复，ASYC 目标仍必须看到 forwardDummy1 的 query）。
     */
    private String withCurrentQuery(String path) {
        if (path.indexOf('?') >= 0) {
            return path;
        }
        String queryString = request.getQueryString();
        return (queryString == null || queryString.isEmpty()) ? path : path + "?" + queryString;
    }

    /**
     * 由容器异步等待线程执行一个已调度的 async dispatch（经 AsyncExecutor 线程运行）。
     * 目标返回（或抛错）后 finishDispatchCompletion() 收尾；跨 Context 派发期间临时切换
     * request 所属 ServletContext / DispatchSupport，返回后恢复（对齐 RequestDispatcherImpl 跨 Context 方案）。
     */
    void executePendingDispatch(PendingDispatch pending) {
        ApplicationContextImpl originContext = request.servletContextImpl();
        DispatchSupport originSupport = request.dispatchSupport();
        DispatchSupport support = pending.targetContext() != null
                ? pending.targetContext().dispatchSupport() : originSupport;
        boolean crossContext = pending.targetContext() != null && pending.targetContext() != originContext;
        try {
            if (support == null) {
                throw new ServletException("No dispatcher available");
            }
            if (crossContext) {
                request.setServletContext(pending.targetContext());
                request.setDispatchSupport(support);
            }
            support.dispatch(request, request.responseImpl(), originalRequest, originalResponse,
                    pending.path(), DispatcherType.ASYNC, false);
        } catch (Throwable t) {
            // 目标抛错：通知 onError，并让容器走 500 error-page 处理（与普通请求失败语义一致）。
            fireError(t);
            try {
                if (!request.responseImpl().isErrorSent()) {
                    request.responseImpl().sendError(500);
                }
            } catch (Throwable ignored) {
                // 响应已提交：保留已写内容
            }
        } finally {
            if (crossContext) {
                request.setServletContext(originContext);
                request.setDispatchSupport(originSupport);
            }
            finishDispatchCompletion();
        }
    }

    /** 由容器等待线程调度的待执行 async dispatch（目标在 AsyncExecutor 线程运行，不在 dispatch 调用线程）。 */
    record PendingDispatch(AsyncContextImpl context, ApplicationContextImpl targetContext, String path) {
    }

    /**
     * 设置 {@code jakarta.servlet.async.*} 请求属性（mapping / request_uri / context_path / servlet_path /
     * path_info / query_string）：值来自 startAsync() 时快照的原始路径元素（R9-SERVLET-02：错误页内
     * {@code AsyncContext.dispatch(path)} 不得取错误页映射）；内部 boolean 记录已写入，应用预置同名属性
     * 不会导致其余属性被跳过；后续重复调用不覆盖（维持原始快照）。
     */
    private void setAsyncDispatchAttributes() {
        if (asyncDispatchAttributesSet) {
            return;
        }
        asyncDispatchAttributesSet = true;
        request.setAttribute(AsyncContext.ASYNC_REQUEST_URI, asyncRequestUri);
        request.setAttribute(AsyncContext.ASYNC_CONTEXT_PATH, asyncContextPath);
        request.setAttribute(AsyncContext.ASYNC_SERVLET_PATH, asyncServletPath);
        request.setAttribute(AsyncContext.ASYNC_PATH_INFO, asyncPathInfo);
        request.setAttribute(AsyncContext.ASYNC_QUERY_STRING, asyncQueryString);
        request.setAttribute(AsyncContext.ASYNC_MAPPING, asyncMapping);
    }

    @Override
    public void complete() {
        // F5：先到者（CAS ACTIVE → COMPLETED）成功并触发唯一一次 onComplete；后到者抛 ISE。
        int fromState = state.get();
        if (fromState == STATE_DISPATCHING || fromState == STATE_TIMEOUT_ERROR) {
            // 异步派发目标执行期间调用 complete()（兼容既有行为）：允许其立即完成；dispatch 收尾时 CAS 失败，
            // 不会重复触发 onComplete / 重复 countDown。R8 m3：超时 error page 内调用 complete() 同样合法。
            if (!state.compareAndSet(fromState, STATE_COMPLETED)) {
                throw new IllegalStateException("AsyncContext has already completed");
            }
            finishCompletion();
            return;
        }
        if (!state.compareAndSet(STATE_ACTIVE, STATE_COMPLETED)) {
            throw new IllegalStateException("AsyncContext has already completed");
        }
        finishCompletion();
    }

    @Override
    public void start(Runnable run) {
        if (state.get() == STATE_COMPLETED) {
            throw new IllegalStateException("AsyncContext has already completed");
        }
        // 有界线程池（上界 owc.async.maxThreads / 队列 owc.async.queueSize）；饱和 → AsyncExecutionRejectedException
        // → 容器规范化为 503（见 ContainerAdapter），不再无界创建 owc-async-N 线程。
        // SR-7：owc-async 是进程级共享池（线程 TCCL 中性）→ 显式以本请求 webapp 的 ClassLoader 执行 runnable。
        ClassLoader webappCl = webappClassLoader();
        AsyncExecutor.execute(() -> withWebappClassLoader(webappCl, run));
    }

    @Override
    public void addListener(AsyncListener listener) {
        if (listener == null) {
            throw new IllegalArgumentException("listener must not be null");
        }
        if (state.get() == STATE_COMPLETED) {
            throw new IllegalStateException("AsyncContext has already completed");
        }
        listeners.add(new ListenerEntry(listener, originalRequest, originalResponse));
    }

    @Override
    public void addListener(AsyncListener listener, ServletRequest servletRequest, ServletResponse servletResponse) {
        if (listener == null) {
            throw new IllegalArgumentException("listener must not be null");
        }
        if (state.get() == STATE_COMPLETED) {
            throw new IllegalStateException("AsyncContext has already completed");
        }
        // 2026-12-26 R7-A4（R6 S-14c）：该监听器的事件必须携带这里传入的 req/res（缺省回退原始对象）。
        listeners.add(new ListenerEntry(listener,
                servletRequest != null ? servletRequest : originalRequest,
                servletResponse != null ? servletResponse : originalResponse));
    }

    @Override
    public <T extends AsyncListener> T createListener(Class<T> clazz) throws ServletException {
        try {
            return clazz.getDeclaredConstructor().newInstance();
        } catch (Exception e) {
            throw new ServletException("Failed to create AsyncListener: " + clazz.getName(), e);
        }
    }

    @Override
    public void setTimeout(long timeout) {
        if (state.get() != STATE_ACTIVE) {
            throw new IllegalStateException("AsyncContext has already completed");
        }
        if (timeout < 0) {
            throw new IllegalArgumentException("timeout must be >= 0");
        }
        this.timeout = timeout;
        startTimer();
    }

    @Override
    public long getTimeout() {
        return timeout;
    }

    boolean isCompleted() {
        return state.get() == STATE_COMPLETED;
    }

    /** 当前异步周期是否正处于 ASYNC 派发（目标执行）阶段（R2 restart：ASYNC 目标内允许重新 startAsync）。 */
    boolean isDispatching() {
        return state.get() == STATE_DISPATCHING;
    }

    boolean isTimeoutFired() {
        return timeoutFired;
    }
}
