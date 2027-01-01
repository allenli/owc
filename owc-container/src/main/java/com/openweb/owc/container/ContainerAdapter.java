package com.openweb.owc.container;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequestEvent;
import jakarta.servlet.ServletRequestListener;
import jakarta.servlet.UnavailableException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.connector.ConnectorRequest;
import com.openweb.owc.connector.ConnectorResponse;
import com.openweb.owc.connector.RequestAdapter;
import com.openweb.owc.connector.RequestUpgrade;
import com.openweb.owc.connector.WsHandshakeAuthorizer;
import com.openweb.owc.http.HttpRequestMessage;
import com.openweb.owc.http.HttpResponseMessage;
import com.openweb.owc.http.HttpMethod;
import com.openweb.owc.http.HttpStatus;
import com.openweb.owc.http.HttpVersion;
import com.openweb.owc.security.SecurityHeaders;
import com.openweb.owc.servlet.AsyncExecutionRejectedException;
import com.openweb.owc.servlet.MultipartSettings;
import com.openweb.owc.servlet.MultipartTempFiles;
import com.openweb.owc.servlet.RequestData;
import com.openweb.owc.servlet.RequestImpl;
import com.openweb.owc.servlet.security.SecurityContext;
import com.openweb.owc.servlet.ResponseImpl;
import com.openweb.owc.servlet.SessionIdSupport;
import com.openweb.owc.servlet.ThrowableSupport;

/**
 * 容器适配器：连接器 {@link RequestAdapter} 的容器层实现（Adapter 反转依赖）。
 *
 * <p>职责：ConnectorRequest → RequestImpl/ResponseImpl；引擎管线调用；错误页派发；
 * 异步等待；把响应结果写回 ConnectorResponse。</p>
 */
public final class ContainerAdapter implements RequestAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(ContainerAdapter.class);
    private static final long ASYNC_WAIT_MAX_MS = 120_000L;

    private final StandardEngine engine;
    private final Mapper mapper;
    private volatile boolean hstsEnabled;
    /** R9-SEC-04：默认 false = 拒绝 TRACE（Tomcat allowTrace 语义）；server.allowTrace=true 才放行既有行为。 */
    private volatile boolean allowTrace;

    /** HTTPS + tls.hsts=true 时对安全响应附加 HSTS 头。 */
    public void setHstsEnabled(boolean hstsEnabled) {
        this.hstsEnabled = hstsEnabled;
    }

    public boolean hstsEnabled() {
        return hstsEnabled;
    }

    public void setAllowTrace(boolean allowTrace) {
        this.allowTrace = allowTrace;
    }

    public boolean allowTrace() {
        return allowTrace;
    }

    public ContainerAdapter(StandardEngine engine, Mapper mapper) {
        this.engine = engine;
        this.mapper = mapper;
        // 启动清扫（2026-12-26，OWC-DESIGN-012 §8）：清理默认临时目录中过期的 owc_mp_* 临时文件
        // （进程被强杀后可能残留；按 mtime 阈值，默认 1h，不会删除正在写入的新文件）。
        try {
            MultipartTempFiles.sweepStaleOnce(Path.of(System.getProperty("java.io.tmpdir", ".")));
        } catch (RuntimeException ignored) {
            // 清扫失败不阻塞启动
        }
    }

    /**
     * 流式请求体（2026-12-26，OWC-DESIGN-012 §8）：HTTP/1.1 固定 Content-Length 的
     * {@code multipart/form-data} 请求（且无 Expect / Upgrade / Transfer-Encoding）走流式——
     * 只解析请求头即派发 Servlet，Part 内容边读边写内存/落盘（不把整包 body 复制成 {@code byte[]}）。
     * 其余请求（chunked、非 multipart、带 Expect/Upgrade、或系统属性
     * {@code owc.multipart.streaming=false}）保持全量缓冲路径。
     */
    @Override
    public boolean supportsStreamingRequestBody(HttpRequestMessage request) {
        if (request == null || !MultipartSettings.streamingEnabled()) {
            return false;
        }
        if (request.header("Transfer-Encoding") != null || request.header("Expect") != null
                || request.header("Upgrade") != null) {
            return false;
        }
        String contentType = request.header("Content-Type");
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("multipart/form-data")) {
            return false;
        }
        String contentLength = request.header("Content-Length");
        if (contentLength == null) {
            return false;
        }
        try {
            return Long.parseLong(contentLength.trim()) > 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    @Override
    public void service(ConnectorRequest connectorRequest, ConnectorResponse connectorResponse) throws Exception {
        HttpRequestMessage message = connectorRequest.message();
        // R9-SEC-04（2026-12-26）：默认拒绝 TRACE（h1/h2 均经此入口），不回显 Authorization/Cookie 等请求头；
        // 仅当显式 server.allowTrace=true 时才允许既有 HttpServlet.doTrace 行为（显式 opt-in，非默认）。
        if (!allowTrace && message.method() == HttpMethod.TRACE) {
            writeTraceMethodNotAllowed(connectorResponse);
            return;
        }
        String hostHeader = message.header("host");
        String hostName = extractHost(hostHeader);
        String path = message.path() == null ? "/" : message.path();
        // URL 重写会话跟踪（Servlet 6.0 §7.1.3）：/ctx/foo;jsessionid=ID → 路由到 /ctx/foo（路径参数不参与映射）。
        path = SessionIdSupport.stripPathParameter(path);

        MappingResult mapping = mapper.map(hostName, path);
        StandardHost host = mapping.host() instanceof StandardHost h
                ? h : (StandardHost) engine.defaultHost();
        StandardContext context = mapping.context() instanceof StandardContext c
                ? c : (host == null ? null : (StandardContext) host.defaultContext());

        if (context == null) {
            writeSimpleError(connectorResponse, 404, "404 Not Found\n");
            return;
        }
        // R7-CROSS-02（2026-12-26）：stop/undeploy/reload 的 drain 窗口（state=STOPPING/STOPPING_PREP，
        // 或 STARTED 但 draining 已置位）内到达的新请求必须得到可重试的 503 + Retry-After，而不是 404。
        // 注意必须在 state!=STARTED 的 404 检查之前判断；STOPPED / 未启动 / 已销毁仍返回 404（不可达）。
        com.openweb.owc.core.lifecycle.LifecycleState state = context.getState();
        boolean stopping = state == com.openweb.owc.core.lifecycle.LifecycleState.STOPPING
                || state == com.openweb.owc.core.lifecycle.LifecycleState.STOPPING_PREP;
        if (stopping || (context.isDraining()
                && state == com.openweb.owc.core.lifecycle.LifecycleState.STARTED)) {
            writeServiceUnavailable(connectorResponse);
            return;
        }
        // 已停止（STOPPED）的应用上下文不再服务请求（管理面 stop → 404；start 后恢复）— 2026-12-25
        if (state != com.openweb.owc.core.lifecycle.LifecycleState.STARTED) {
            writeSimpleError(connectorResponse, 404, "404 Not Found\n");
            return;
        }
        // M4（R6）：请求级 drain 计数——stop/undeploy/reload 在 destroy 前等待所有已进入的请求
        // （含 service() 执行、异步等待、错误页、响应提交）完成；drain 开始后新请求直接 503
        // （R7-CROSS-02：503 带 Retry-After: 1；进入此处时若 draining 恰已置位 → 同样 503）。
        if (!context.tryBeginRequest()) {
            writeServiceUnavailable(connectorResponse);
            return;
        }

        try {
        ResponseImpl response = new ResponseImpl();
        RequestData data = buildRequestData(connectorRequest, message, mapping, path, hostHeader);
        RequestImpl request = new RequestImpl(data, context.servletContext(), context.sessionManager(), response);
        // TCK expireHttpSessionTest：携带 JSESSIONID 的请求（含静态资源）都算一次会话访问；在进入 pipeline 前
        // 解析并 touch（更新 lastAccessedTime / 过期判断），应用未显式 getSession() 也生效。
        request.touchRequestedSession();
        // TLS 对端客户端证书链（leaf 第一）→ Servlet 规范请求属性 jakarta.servlet.request.X509Certificate。
        // 只要对端提供了证书就填充（不限于 CLIENT-CERT 登录；非 TLS / 无证书 → 不设置该属性）。
        X509Certificate[] peerCertificates = connectorRequest.peerCertificates();
        if (peerCertificates != null && peerCertificates.length > 0) {
            request.setAttribute(SecurityContext.X509_CERTIFICATE_ATTR, peerCertificates.clone());
        }
        // Servlet 6.0 §6.5：TLS 连接还需暴露 cipher-suite 与 key-size 请求属性（TCK clientcert 断言）。
        String cipherSuite = connectorRequest.cipherSuite();
        if (cipherSuite != null && !cipherSuite.isBlank()) {
            request.setAttribute(SecurityContext.CIPHER_SUITE_ATTR, cipherSuite);
        }
        Integer keySize = connectorRequest.keySize();
        if (keySize != null) {
            request.setAttribute(SecurityContext.KEY_SIZE_ATTR, keySize);
        }
        request.setDispatchSupport(context);
        request.setAttributeListeners(context.requestAttributeListeners());
        // asyncSupported 由 StandardContext.invokeWrapper 按目标 Servlet + 匹配 Filter 的
        // async-supported 计算（注册默认 false；Servlet 6.0 §2.3.3.3）。
        request.containerAttachment(mapping);
        // 请求处理期间的延迟连接接管（Servlet 3.1 upgrade / WebSocket 程序化升级）：
        // Servlet 层注入升级支持；WebSocket 容器经 Servlet 请求属性取得连接器 RequestUpgrade。
        request.setUpgradeSupport(new ConnectorUpgradeSupport(connectorRequest));
        request.setAttribute(RequestUpgrade.REQUEST_ATTRIBUTE, connectorRequest);
        // HTTP/2 应用层流式响应（2026-12-26）：连接器支持增量输出时（h2）安装流式桥——首次 flush 先发
        // HEADERS，之后增量 DATA；HEAD 请求的响应体按规范不发（保持整包缓冲，由 Http2Handler 处理 HEAD）。
        // HTTP/1.1 / Filter 包装器（应用自行缓冲）不安装 → 走原有整包路径。
        if (connectorResponse.supportsStreaming() && message.method() != HttpMethod.HEAD) {
            response.setStreamListener(new ConnectorStreamBridge(connectorResponse, request));
        }

        ServletRequestEvent startEvent = new ServletRequestEvent(context.servletContext(), request.facade());
        StandardContext.withWebappClassLoader(context.servletContext().getClassLoader(), () -> {
            for (ServletRequestListener listener : context.requestListeners()) {
                try {
                    listener.requestInitialized(startEvent);
                } catch (RuntimeException e) {
                    LOG.warn("ServletRequestListener.requestInitialized failed: {}", e.toString());
                }
            }
        });

        Throwable failure = null;
        try {
            // M10（R6）：认证/授权（SecurityEnforcer）已移入 Context Pipeline（WAF 之后），
            // 使 /j_security_check、401 挑战、FORM 302 等同样先经 WAF 检查。
            engine.pipeline().invoke(request, response);
            // R2 async：service() 返回容器后（含同线程 complete() 的 TCK asyncStartedTest3 场景），
            // isAsyncStarted() 不再为 true；异步等待与 ASYNC 目标执行由 awaitAsyncCompletion 负责。
            request.clearAsyncStarted();
            // R8 S-14(b)：ASYNC 派发目标内 isAsyncStarted() 按规范为 false，但异步周期尚未结束；
            // 容器必须用独立的 asyncPending 记账等待（否则会提前 commit/返回，响应被截断）。
            if (request.isAsyncPending()) {
                boolean done = request.awaitAsyncCompletion(ASYNC_WAIT_MAX_MS);
                if (!done) {
                    failure = new ServletException("Async request did not complete in time");
                    response.setStatus(500);
                }
            }
        } catch (Throwable t) {
            failure = t;
        }

        try {
            try {
                // 连接已在请求处理中升级：不再写正常 HTTP 响应（错误页 / 默认错误体都不写回）。
                if (!request.isUpgraded()) {
                    if (failure != null) {
                        if (response.isStreamingActive()) {
                            // 流式响应已发出 HEADERS / 部分 DATA：不能替换错误页 / 错误体；收尾由 commit 完成
                            LOG.warn("Request [{}] failed after HTTP/2 streaming response started: {}",
                                    request.getRequestURI(), failure.toString());
                        } else if (isAsyncRejection(failure)) {
                            handleAsyncRejection(context, request, response);
                        } else {
                            handleFailure(context, request, response, failure);
                        }
                    } else if (response.isErrorSent()) {
                        handleErrorStatus(context, request, response);
                    }
                }
            } catch (Throwable t) {
                LOG.error("Error handling failed: {}", t.toString(), t);
                writeFallbackError(response, 500);
            }

            // R8 m3：async 超时的 500 error dispatch 已完成；若错误页未调用 complete()/dispatch()，由容器
            // complete 异步周期（触发 onComplete）。顺序：onTimeout → error-page 派发 → onComplete。
            try {
                request.completeTimedOutAsyncIfPending();
            } catch (Throwable t) {
                LOG.warn("Completing timed-out async request failed: {}", t.toString());
            }

            // R2 async：超时 error-page 内可调用 AsyncContext.dispatch()（TCK/R9 语义）；dispatch 现为延迟执行，
            // 必须在此再次驱动容器等待循环（执行待执行 ASYNC 派发目标并等待其完成），否则会在目标写入前提交响应。
            if (failure == null && request.isAsyncPending()) {
                try {
                    boolean done = request.awaitAsyncCompletion(ASYNC_WAIT_MAX_MS);
                    if (!done) {
                        response.setStatus(500);
                    }
                } catch (Throwable t) {
                    LOG.warn("Async dispatch after error handling failed: {}", t.toString());
                    if (!response.isErrorSent()) {
                        response.setStatus(500);
                    }
                }
            }

            try {
                ServletRequestEvent endEvent = new ServletRequestEvent(context.servletContext(), request.facade());
                StandardContext.withWebappClassLoader(context.servletContext().getClassLoader(), () -> {
                    List<ServletRequestListener> listeners = context.requestListeners();
                    // M6：销毁回调逆序（Servlet 6.0）。
                    for (int i = listeners.size() - 1; i >= 0; i--) {
                        try {
                            listeners.get(i).requestDestroyed(endEvent);
                        } catch (RuntimeException e) {
                            LOG.warn("ServletRequestListener.requestDestroyed failed: {}", e.toString());
                        }
                    }
                });
            } catch (RuntimeException e) {
                LOG.warn("requestDestroyed listener dispatch failed: {}", e.toString());
            }

            if (!request.isUpgraded()) {
                commit(connectorResponse, request, response);
            }
        } finally {
            try {
                // 访问日志等结束回调：此时异步已完成、错误页已派发、响应已提交 → 取最终 status/bytes/耗时
                request.fireCompletionHooks();
            } finally {
                // 请求结束（含异步完成/超时、错误页与失败路径）：清理 multipart fileSizeThreshold 自动落盘的临时文件
                request.cleanupMultipart();
            }
        }
        } finally {
            context.endRequest();
        }
    }

    // ------------------------------------------------------------------
    // R6B-WS-01 方案 A：WebSocket 握手鉴权门（连接器预升级路径）
    // ------------------------------------------------------------------

    /**
     * WebSocket 握手鉴权门（R6B-WS-01 方案 A，2026-12-27）：连接器预升级路径在匹配到端点之后、写
     * 101（HTTP/1.1）或 200（RFC 8441 扩展 CONNECT）之前调用。按目标 Context 的
     * {@code <security-constraint>} / {@code @ServletSecurity} 产物执行与普通请求同源的身份建立
     * （BASIC/DIGEST/FORM/CLIENT-CERT）与 URL 约束判定；返回 allow 时继续升级，reject 时由协议层把
     * 临时 Response 的 status/headers/body（401 {@code WWW-Authenticate}、403、FORM 302
     * {@code Location}/{@code Set-Cookie}、503 {@code Retry-After}）写成普通 HTTP 响应。
     *
     * <p>复用 {@link #service} 的请求构造：host → {@code mapper.map} → {@code StandardContext}
     * （STARTED/drain 检查）→ {@code RequestImpl}/{@code ResponseImpl}（touchRequestedSession、TLS 证书/
     * cipher/key 属性、dispatch support、container attachment）→ {@code SecurityEnforcer.newContext} →
     * {@code JaspicSupport.prepare} → {@code SecurityEnforcer.enforce(target=null)}。</p>
     *
     * <p><b>边界</b>：不经过应用 Filter 链、Engine Valve（WAF/AccessLog）、{@code ServletRequestListener}；
     * JASPIC provider 配置下未做握手适配 → fail-closed（SAM 已写明确错误/重定向响应时透传，否则 403）；
     * {@code @ServerEndpoint} 不是 Servlet，JSR-250 注解层不适用（target=null）；已认证身份不写入
     * {@code WsSession.getUserPrincipal}（既有边界）。</p>
     */
    public WsHandshakeAuthorizer.Decision authorizeUpgrade(WsHandshakeAuthorizer.Request handshake) {
        if (handshake == null || handshake.message() == null) {
            return rejectUpgrade(400, "400 Bad Request\n", Map.of());
        }
        HttpRequestMessage message = handshake.message();
        try {
            String hostHeader = message.header("host");
            String hostName = extractHost(hostHeader);
            String path = message.path() == null ? "/" : message.path();
            // 与 service 一致：URL 重写会话跟踪的路径参数不参与映射（/ws/echo;jsessionid=... → /ws/echo）。
            path = SessionIdSupport.stripPathParameter(path);
            MappingResult mapping = mapper.map(hostName, path);
            StandardHost host = mapping.host() instanceof StandardHost h
                    ? h : (StandardHost) engine.defaultHost();
            StandardContext context = mapping.context() instanceof StandardContext c
                    ? c : (host == null ? null : (StandardContext) host.defaultContext());
            if (context == null) {
                // 未映射到任何 webapp Context（纯连接器级端点，或仅嵌入 websocket(...) 且无 webapp 配置）：
                // 没有 security-constraint 来源 → 保持既有放行，不改变无 webapp 配置的嵌入用法。
                return WsHandshakeAuthorizer.Decision.allow();
            }
            // 与 service 相同的生命周期判定（R7-CROSS-02）：drain → 503 + Retry-After；未启动 → 404。
            com.openweb.owc.core.lifecycle.LifecycleState state = context.getState();
            boolean stopping = state == com.openweb.owc.core.lifecycle.LifecycleState.STOPPING
                    || state == com.openweb.owc.core.lifecycle.LifecycleState.STOPPING_PREP;
            if (stopping || (context.isDraining()
                    && state == com.openweb.owc.core.lifecycle.LifecycleState.STARTED)) {
                return rejectUpgrade(503, "503 Service Unavailable\n",
                        Map.of("Retry-After", List.of("1")));
            }
            if (state != com.openweb.owc.core.lifecycle.LifecycleState.STARTED) {
                return rejectUpgrade(404, "404 Not Found\n", Map.of());
            }
            // 与 service 一样计入 Context 的 drain 计数：鉴权期间若 stop 开始，stop 会等待本轮判定结束。
            if (!context.tryBeginRequest()) {
                return rejectUpgrade(503, "503 Service Unavailable\n",
                        Map.of("Retry-After", List.of("1")));
            }
            try {
                ResponseImpl response = new ResponseImpl();
                RequestData data = buildUpgradeRequestData(handshake, mapping, path, hostHeader);
                RequestImpl request = new RequestImpl(data, context.servletContext(),
                        context.sessionManager(), response);
                // 与 service 一致：解析并 touch 携带的会话（FORM 身份恢复 / Cookie 会话）。
                request.touchRequestedSession();
                X509Certificate[] peerCertificates = handshake.peerCertificates();
                if (peerCertificates != null && peerCertificates.length > 0) {
                    request.setAttribute(SecurityContext.X509_CERTIFICATE_ATTR, peerCertificates.clone());
                }
                String cipherSuite = handshake.cipherSuite();
                if (cipherSuite != null && !cipherSuite.isBlank()) {
                    request.setAttribute(SecurityContext.CIPHER_SUITE_ATTR, cipherSuite);
                }
                Integer keySize = handshake.keySize();
                if (keySize != null) {
                    request.setAttribute(SecurityContext.KEY_SIZE_ATTR, keySize);
                }
                request.setDispatchSupport(context);
                request.setAttributeListeners(context.requestAttributeListeners());
                request.containerAttachment(mapping);
                SecurityContext sec = SecurityEnforcer.newContext(context);
                request.setSecurityContext(sec);

                // SR-7：握手鉴权在连接器线程执行（不是请求 worker）；SAM 的 validateRequest 等应用回调
                // 必须与 SecurityValve 一致地在 webapp ClassLoader 下运行。
                ClassLoader previousTccl = Thread.currentThread().getContextClassLoader();
                ClassLoader webappCl = context.servletContext().getClassLoader();
                if (webappCl != null && webappCl != previousTccl) {
                    Thread.currentThread().setContextClassLoader(webappCl);
                }
                try {
                    // JASPIC：与 SecurityValve 同源调用 prepare（validateRequest → 身份 → enforce）。
                    // R6B-WS-01 方案 A 未实现 WS 握手的 JASPIC 适配（validateRequest 后还需 secureResponse /
                    // wrapper 下传），因此只要该 Context 配置了 provider 且 prepare 返回非 null → fail-closed：
                    // 若 SAM 已写明确错误/重定向（>=300）则透传其响应，否则 403。绝不放行。
                    JaspicSupport.Prepared prepared;
                    try {
                        prepared = JaspicSupport.prepare(context, request, response, sec, null);
                    } catch (Exception e) {
                        LOG.warn("WebSocket handshake JASPIC prepare failed for [{}]: {}", path, e.toString());
                        return rejectUpgrade(500, "500 Internal Server Error\n", Map.of());
                    }
                    if (prepared != null) {
                        if (!prepared.dispatch() && response.getStatus() >= 300) {
                            return decisionFromResponse(response);
                        }
                        LOG.warn("WebSocket handshake to [{}] rejected (fail-closed 403): JASPIC provider is "
                                + "configured for this context and WebSocket handshake JASPIC integration is "
                                + "not implemented", path);
                        return rejectUpgrade(403, "403 Forbidden\n", Map.of());
                    }

                    // 容器管理认证 + URL 约束（target=null：@ServerEndpoint 不是 Servlet，JSR-250 注解层不适用）。
                    if (SecurityEnforcer.enforce(context, request, response, sec, null)) {
                        return WsHandshakeAuthorizer.Decision.allow();
                    }
                    return decisionFromResponse(response);
                } finally {
                    if (webappCl != null && webappCl != previousTccl) {
                        Thread.currentThread().setContextClassLoader(previousTccl);
                    }
                }
            } finally {
                context.endRequest();
            }
        } catch (Throwable t) {
            // fail-closed：鉴权门自身失败绝不升级（不写 101/200）。
            LOG.warn("WebSocket handshake authorization failed for [{}]: {}", message.path(), t.toString(), t);
            return rejectUpgrade(500, "500 Internal Server Error\n", Map.of());
        }
    }

    /** 构造拒绝判定（status 的 reason 取 HttpStatus；body 为 UTF-8 文本字节）。 */
    private static WsHandshakeAuthorizer.Decision rejectUpgrade(int status, String bodyText,
                                                                Map<String, List<String>> headers) {
        HttpStatus known = HttpStatus.fromCode(status);
        String reason = known == null || known.reason() == null || known.reason().isEmpty()
                ? "Error" : known.reason();
        byte[] body = bodyText == null ? new byte[0] : bodyText.getBytes(StandardCharsets.UTF_8);
        return WsHandshakeAuthorizer.Decision.reject(status, reason, headers, body);
    }

    /** 临时 Response（SecurityEnforcer 已写 401/403/302/503）→ 拒绝判定；status&lt;300 时兜底 403（绝不当 2xx 放行）。 */
    private static WsHandshakeAuthorizer.Decision decisionFromResponse(ResponseImpl response) {
        int status = response.getStatus();
        if (status < 300) {
            status = 403;
        }
        Map<String, List<String>> headers = new LinkedHashMap<>();
        for (String[] pair : response.headerPairs()) {
            headers.computeIfAbsent(pair[0], k -> new ArrayList<>()).add(pair[1]);
        }
        HttpStatus known = HttpStatus.fromCode(status);
        String reason = known == null || known.reason() == null || known.reason().isEmpty()
                ? "Forbidden" : known.reason();
        return WsHandshakeAuthorizer.Decision.reject(status, reason, headers, response.bodyBytes());
    }

    /**
     * 握手鉴权用的最小 {@link RequestData}（不经过 ConnectorRequest：H2 扩展 CONNECT 没有 ConnectorRequest）：
     * 与 {@link #buildRequestData} 同源的 contextPath / servletPath / mapping / headers / serverName 计算，
     * 连接地址 / TLS 信息来自 {@link WsHandshakeAuthorizer.Request}。
     */
    private RequestData buildUpgradeRequestData(WsHandshakeAuthorizer.Request handshake, MappingResult mapping,
                                                String path, String hostHeader) {
        HttpRequestMessage message = handshake.message();
        String contextPath = mapping != null && mapping.contextPath() != null ? mapping.contextPath() : "";
        String servletPath;
        String pathInfo = null;
        String servletName = "";
        String pattern = "";
        String matchValue = "";
        jakarta.servlet.http.MappingMatch match = jakarta.servlet.http.MappingMatch.DEFAULT;
        if (mapping != null && mapping.wrapper() != null) {
            servletPath = mapping.servletPath() == null ? "" : mapping.servletPath();
            pathInfo = mapping.pathInfo();
            servletName = mapping.wrapper().servletName();
            pattern = mapping.pattern() == null ? "" : mapping.pattern();
            matchValue = mapping.matchValue() == null ? "" : mapping.matchValue();
            match = mapping.mappingMatch() == null
                    ? jakarta.servlet.http.MappingMatch.DEFAULT : mapping.mappingMatch();
        } else {
            String cp = contextPath == null ? "" : contextPath;
            String p = path == null ? "/" : path;
            servletPath = (!cp.isEmpty() && p.startsWith(cp)) ? p.substring(cp.length()) : p;
            if (servletPath.isEmpty()) {
                servletPath = "/";
            }
        }
        String remoteAddr = handshake.remoteAddr() == null || handshake.remoteAddr().isEmpty()
                ? "127.0.0.1" : handshake.remoteAddr();
        String localAddr = handshake.localAddr() == null || handshake.localAddr().isEmpty()
                ? "127.0.0.1" : handshake.localAddr();
        String serverName = hostHeader != null ? extractHost(hostHeader) : localAddr;
        if (serverName == null || serverName.isEmpty()) {
            serverName = "localhost";
        }
        int serverPort = portFromHost(hostHeader);
        if (serverPort <= 0) {
            serverPort = handshake.localPort();
        }
        if (serverPort <= 0) {
            serverPort = handshake.secure() ? 443 : 80;
        }
        RequestData.Builder builder = RequestData.builder()
                .method(message.method() == null ? "GET" : message.method().name())
                .requestURI(path)
                .rawRequestPath(rawPath(message.requestTarget()))
                .rawRequestTarget(message.requestTarget())
                .contextPath(contextPath)
                .servletPath(servletPath)
                .pathInfo(pathInfo)
                .queryString(message.queryString())
                .protocol(message.version() == null ? HttpVersion.HTTP_1_1.text() : message.version().text())
                .body(message.body() == null ? new byte[0] : message.body())
                .remoteAddr(remoteAddr)
                .remoteHost(remoteAddr)
                .remotePort(handshake.remotePort())
                .localAddr(localAddr)
                .localName(localAddr)
                .localPort(handshake.localPort())
                .serverName(serverName)
                .serverPort(serverPort)
                .secure(handshake.secure())
                .mapping(pattern, servletName, matchValue, match)
                .connectionId("");
        message.headers().forEachHeader(builder::header);
        return builder.build();
    }

    // ------------------------------------------------------------------
    // 错误处理
    // ------------------------------------------------------------------

    /** 是否因 owc-async 有界线程池饱和（或执行器关闭中）导致 async 启动被拒绝。 */
    private static boolean isAsyncRejection(Throwable failure) {
        Throwable t = failure;
        for (int depth = 0; t != null && depth < 8; depth++) {
            if (t instanceof AsyncExecutionRejectedException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
            t = t.getCause();
        }
        return false;
    }

    /**
     * async 启动被拒绝（{@code AsyncContext.start} 饱和）→ 规范化为 503 Service Unavailable
     * （{@code Retry-After: 1}；仍遵循应用自定义 503 错误页）。异步任务未入队、未执行。
     */
    private void handleAsyncRejection(StandardContext context, RequestImpl request, ResponseImpl response) {
        LOG.warn("Async task rejected for [{}] (owc-async pool saturated) -> 503", request.getRequestURI());
        if (request.isAsyncPending()) {
            try {
                // 释放 AsyncContext 超时定时器/异步状态（未完成的任务不会执行）
                request.getAsyncContext().complete();
            } catch (RuntimeException ignored) {
                // 已结束/不可用：忽略
            }
        }
        response.setHeader("Retry-After", "1");
        try {
            response.sendError(503, "503 Service Unavailable\n");
        } catch (IOException ignored) {
            // 内存响应不会抛 IOException
        }
        handleErrorStatus(context, request, response);
    }

    private void handleFailure(StandardContext context, RequestImpl request, ResponseImpl response,
                               Throwable failure) {
        // R9-CROSS-01/R9-D5-01：已被 WAF block 封口的 403 不得被 error-page/异常处理覆盖。
        if (response.isSealedByWafBlock()) {
            return;
        }
        int status = 500;
        // 诊断改进：请求处理异常此前被错误页吞掉、日志无栈（排查困难）；记录请求与完整栈。
        LOG.warn("Request [{}] failed: {}", request.getRequestURI(), failure.toString(), failure);
        // Servlet 6.0 §11：servlet 抛出永久 UnavailableException（init 或 service 期间）→ 404。
        Throwable rootFailure = ThrowableSupport.rootCause(failure);
        if (rootFailure instanceof UnavailableException ue && ue.isPermanent()) {
            response.prepareForErrorDispatch();
            writeFallbackError(response, 404);
            return;
        }
        // R9-CROSS-01：WAF 边界 block 已改写并封口 403 WAF 页（sealedByWafBlock）后应用再抛异常/失败：
        // 不得 prepareForErrorDispatch() 清掉 403 页或派发 error-page（其写入会被封口吞掉 → 500 空体）；
        // 保留已封口的 WAF 403 页面（header 仍为 blocked）。无 error-page 场景仍走 writeFallbackError（同样保留）。
        if (response.isSealedByWafBlock()) {
            LOG.debug("Keeping sealed WAF block response for [{}] despite failure: {}",
                    request.getRequestURI(), failure.toString());
            return;
        }
        String location = context.findErrorPage(status, failure);
        if (location != null && request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI) == null) {
            // 报告「命中错误页的异常」而非无条件 root cause（TCK errorpage1 vs errorpage wrappedException）。
            setErrorAttributes(context, request, status, context.errorPageException(failure), null);
            response.prepareForErrorDispatch();
            response.setStatus(status);
            request.setDispatcherType(DispatcherType.ERROR);
            try {
                context.dispatch(request, response, location, DispatcherType.ERROR, false);
            } catch (Throwable t) {
                LOG.warn("Error page dispatch failed: {}", t.toString());
                writeFallbackError(response, status);
            }
            response.finishErrorDispatch();
        } else {
            LOG.debug("Unhandled request failure: {}", failure.toString());
            writeFallbackError(response, status);
        }
    }

    private void handleErrorStatus(StandardContext context, RequestImpl request, ResponseImpl response) {
        // R9-CROSS-01：WAF block 封口后的 403 页优先于错误页/错误状态派发；保留已封口的 WAF 页。
        if (response.isSealedByWafBlock()) {
            LOG.debug("Keeping sealed WAF block response for [{}] despite error status", request.getRequestURI());
            return;
        }
        int status = response.errorStatus();
        String location = context.findErrorPage(status, null);
        if (location != null && request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI) == null) {
            setErrorAttributes(context, request, status, null, response.errorMessage());
            response.prepareForErrorDispatch();
            response.setStatus(status);
            request.setDispatcherType(DispatcherType.ERROR);
            try {
                context.dispatch(request, response, location, DispatcherType.ERROR, false);
            } catch (Throwable t) {
                LOG.warn("Error page dispatch failed: {}", t.toString());
                writeFallbackError(response, status);
            }
            response.finishErrorDispatch();
        } else if (response.bodyBytes().length == 0) {
            writeFallbackError(response, status);
        }
    }

    private static void writeFallbackError(ResponseImpl response, int status) {
        if (response.isSealedByWafBlock()) {
            return; // WAF block 封口：保持 403 block 页，不让默认错误体/状态覆盖
        }
        if (response.isStreamingActive()) {
            return; // 流式响应已发出 HEADERS / 部分 DATA：保留已发内容，由 commit 以 END_STREAM 收尾
        }
        if (response.isCommitted() && response.bodyBytes().length > 0) {
            return; // 已提交的内容无法替换
        }
        response.clearBodyForContainer();
        response.setStatus(status);
        response.setContentType("text/plain;charset=UTF-8");
        response.writeBodyDirect((status + " " + reasonPhrase(status) + "\n").getBytes(StandardCharsets.UTF_8));
        response.markCommitted();
    }

    /**
     * 设置 error-page 派发所需的 {@code jakarta.servlet.error.*} 请求属性（Servlet 6.0 Table 10-1）。
     * m2（R6）：补 ERROR_METHOD / ERROR_QUERY_STRING（在 ERROR 派发改写 URI 前取原请求值）。
     * R7-CONT-04（M8 残余）：属性写入可能触发 {@code ServletRequestAttributeListener} 应用回调 →
     * 必须在 WebappClassLoader TCCL 下执行（与 requestInitialized/Destroy 一致）。
     */
    private static void setErrorAttributes(StandardContext context, RequestImpl request, int status,
                                           Throwable failure, String statusMessage) {
        StandardContext.withWebappClassLoader(context.servletContext().getClassLoader(), () -> {
            request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, status);
            request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, request.getRequestURI());
            request.setAttribute(RequestDispatcher.ERROR_SERVLET_NAME, request.currentServletName());
            request.setAttribute("jakarta.servlet.error.method", request.getMethod());
            request.setAttribute("jakarta.servlet.error.query_string", request.getQueryString());
            if (failure != null) {
                // 调用方已按 TCK 语义解析出「命中错误页的异常」（{@link StandardContext#errorPageException}：
                // TestServletException 按自身命中时报告 wrapper 而非 root cause；仅按 TestException 命中时报告
                // root cause）。此处不得再次 rootCause 解包。
                Throwable err = failure;
                request.setAttribute(RequestDispatcher.ERROR_EXCEPTION, err);
                request.setAttribute(RequestDispatcher.ERROR_EXCEPTION_TYPE, err.getClass());
                request.setAttribute(RequestDispatcher.ERROR_MESSAGE,
                        err.getMessage() == null ? "" : err.getMessage());
            } else {
                // sendError(sc, msg)：ERROR_MESSAGE 为应用提供的消息（缺失时为空串，避免错误页 NPE）。
                request.setAttribute(RequestDispatcher.ERROR_MESSAGE,
                        statusMessage == null ? "" : statusMessage);
            }
        });
    }

    private static String reasonPhrase(int status) {
        HttpStatus known = HttpStatus.fromCode(status);
        return known == null ? "" : known.reason();
    }

    // ------------------------------------------------------------------
    // 响应写回
    // ------------------------------------------------------------------

    private void commit(ConnectorResponse connectorResponse, RequestImpl request, ResponseImpl response) {
        // R9-D5-01：响应最终定型（async 完成/错误页/异常处理之后，写回连接器之前）统一触发 WAF 响应侧扫描；
        // 同步正常路径同样在此扫描（替代原先 WafValve.next() 返回后的 afterResponse），保证每条路径只扫一次。
        response.fireBeforeCommitHooks();
        if (response.isStreamingActive()) {
            // 流式响应：状态/头已在首次 flush 时发出；这里只送剩余字节并以 END_STREAM 收尾
            response.finishStreaming();
            return;
        }
        copyResponseHeaders(connectorResponse, request, response);
        HttpResponseMessage message = connectorResponse.message();
        // sendfile（2026-12-25；OWC-DESIGN-011 §5）：HTTP/1.x 走文件体（连接器零拷贝）；HTTP/2 同样保留文件体
        // （2026-12-26：Http2Handler 按流控窗口分块读文件发 DATA，不再把整个文件读入内存）。
        if (response.hasFileBody()) {
            message.fileBody(response.fileBodyPath(), response.fileBodyOffset(), response.fileBodyLength());
        } else {
            message.body(response.bodyBytes());
        }
    }

    /** 把 ResponseImpl 的状态/响应头/默认安全头写入 ConnectorResponse.message()（整包 commit 与流式首帧共用）。 */
    private void copyResponseHeaders(ConnectorResponse connectorResponse, RequestImpl request,
                                     ResponseImpl response) {
        HttpResponseMessage message = connectorResponse.message();
        message.status(response.getStatus(), response.reasonPhrase());
        for (String[] pair : response.headerPairs()) {
            message.headers().add(pair[0], pair[1]);
        }
        if (response.getContentType() != null && message.headers().get("content-type") == null) {
            message.headers().set("Content-Type", response.getContentType());
        }
        // 默认安全响应头（H-07）：应用未显式设置时补齐
        for (var entry : SecurityHeaders.defaults().entrySet()) {
            if (!message.headers().contains(entry.getKey())) {
                message.headers().set(entry.getKey(), entry.getValue());
            }
        }
        if (hstsEnabled && request.isSecure()
                && !message.headers().contains(SecurityHeaders.STRICT_TRANSPORT_SECURITY)) {
            message.headers().set(SecurityHeaders.STRICT_TRANSPORT_SECURITY, SecurityHeaders.HSTS_DEFAULT);
        }
        // 2026-12-26 第三轮 E（h2 响应 trailers）：supplier 延迟求值（应用可在首次 flush 前 setTrailerFields）
        java.util.function.Supplier<java.util.Map<String, String>> trailers = response.trailerFieldsSupplier();
        if (trailers != null) {
            connectorResponse.setTrailerFields(trailers);
        }
    }

    /**
     * HTTP/2 流式响应桥（2026-12-26）：把 {@link ResponseImpl} 的 flush 事件转成 {@link ConnectorResponse}
     * 的增量输出（{@code output().write(chunk)} + {@code flush()}）；收尾时发送剩余字节并 END_STREAM。
     *
     * <p>1xx/204/304 不允许响应体 → {@link #tryStart} 返回 false，回退整包缓冲（由 Http2Handler 按
     * bodyForbidden 处理）。Filter 包装器（应用自建缓冲）不经由 ResponseImpl 的流式回调，仍整包写回。</p>
     */
    private final class ConnectorStreamBridge implements ResponseImpl.StreamListener {
        private final ConnectorResponse connectorResponse;
        private final RequestImpl request;

        ConnectorStreamBridge(ConnectorResponse connectorResponse, RequestImpl request) {
            this.connectorResponse = connectorResponse;
            this.request = request;
        }

        @Override
        public boolean autoCommitAtContentLength() {
            return connectorResponse.autoCommitOnContentLength();
        }

        @Override
        public boolean tryStart(ResponseImpl response) {
            int status = response.getStatus();
            if (status < 200 || status == 204 || status == 304) {
                return false; // 无响应体状态：回退整包缓冲（bodyForbidden 语义不变）
            }
            copyResponseHeaders(connectorResponse, request, response);
            return true;
        }

        @Override
        public void onFlush(ResponseImpl response, byte[] chunk) {
            try {
                if (chunk.length > 0) {
                    connectorResponse.output().write(chunk);
                }
                connectorResponse.flush(); // 首次：发 HEADERS；之后：增量 DATA
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public void onComplete(ResponseImpl response, byte[] remaining) {
            try {
                if (remaining.length > 0) {
                    connectorResponse.output().write(remaining);
                }
                connectorResponse.finishStreaming(); // 剩余字节 + END_STREAM
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private static void writeSimpleError(ConnectorResponse connectorResponse, int status, String body) {
        HttpResponseMessage message = connectorResponse.message();
        message.status(status, reasonPhrase(status));
        message.headers().set("Content-Type", "text/plain; charset=utf-8");
        message.body(body.getBytes(StandardCharsets.UTF_8));
    }

    /** R9-SEC-04：TRACE 默认拒绝（405 + Allow，不回显请求；CONNECT 的既有 501/400 行为不变）。 */
    private static void writeTraceMethodNotAllowed(ConnectorResponse connectorResponse) {
        writeSimpleError(connectorResponse, 405, "405 Method Not Allowed\n");
        connectorResponse.message().headers().set("Allow", "GET, HEAD, POST, PUT, DELETE, OPTIONS, PATCH");
    }

    /** R7-CROSS-02：drain 期间新请求 → 503 Service Unavailable + Retry-After: 1（可重试语义）。 */
    private static void writeServiceUnavailable(ConnectorResponse connectorResponse) {
        writeSimpleError(connectorResponse, 503, "503 Service Unavailable\n");
        connectorResponse.message().headers().set("Retry-After", "1");
    }

    // ------------------------------------------------------------------
    // 请求数据构造
    // ------------------------------------------------------------------

    private RequestData buildRequestData(ConnectorRequest connectorRequest, HttpRequestMessage message,
                                         MappingResult mapping, String path, String hostHeader) {
        String contextPath = mapping != null && mapping.contextPath() != null ? mapping.contextPath() : "";
        String servletPath;
        String pathInfo = null;
        String servletName = "";
        String pattern = "";
        String matchValue = "";
        jakarta.servlet.http.MappingMatch match = jakarta.servlet.http.MappingMatch.DEFAULT;
        if (mapping != null && mapping.wrapper() != null) {
            servletPath = mapping.servletPath() == null ? "" : mapping.servletPath();
            pathInfo = mapping.pathInfo();
            servletName = mapping.wrapper().servletName();
            pattern = mapping.pattern() == null ? "" : mapping.pattern();
            matchValue = mapping.matchValue() == null ? "" : mapping.matchValue();
            match = mapping.mappingMatch() == null ? jakarta.servlet.http.MappingMatch.DEFAULT : mapping.mappingMatch();
        } else {
            // 无 Servlet 匹配（如 /* Filter 接管）：按规范 servletPath = context 内路径（剥离 contextPath）
            String cp = contextPath == null ? "" : contextPath;
            String p = path == null ? "/" : path;
            servletPath = (!cp.isEmpty() && p.startsWith(cp)) ? p.substring(cp.length()) : p;
            if (servletPath.isEmpty()) {
                servletPath = "/";
            }
        }

        String serverName = hostHeader != null ? extractHost(hostHeader) : connectorRequest.localAddr();
        if (serverName == null || serverName.isEmpty()) {
            serverName = "localhost";
        }
        int serverPort = portFromHost(hostHeader);
        if (serverPort <= 0) {
            serverPort = connectorRequest.localPort();
        }
        Object connectionId = connectorRequest.attribute("owc.connection.id");

        RequestData.Builder builder = RequestData.builder()
                .method(message.method().name())
                .requestURI(path)
                .rawRequestPath(rawPath(message.requestTarget()))
                .rawRequestTarget(message.requestTarget())
                .contextPath(contextPath)
                .servletPath(servletPath)
                .pathInfo(pathInfo)
                .queryString(message.queryString())
                .protocol(message.version() == null ? HttpVersion.HTTP_1_1.text() : message.version().text())
                .body(message.body())
                .remoteAddr(connectorRequest.remoteAddr())
                .remoteHost(connectorRequest.remoteAddr())
                .remotePort(connectorRequest.remotePort())
                .localAddr(connectorRequest.localAddr())
                .localName(connectorRequest.localAddr())
                .localPort(connectorRequest.localPort())
                .serverName(serverName)
                .serverPort(serverPort > 0 ? serverPort : 80)
                .secure(connectorRequest.secure())
                .mapping(pattern, servletName, matchValue, match)
                .connectionId(connectionId == null ? "" : connectionId.toString())
                // 2026-12-26 第三轮 E（h2 trailers）：请求 trailers supplier/ready 回调（h2 流式 END_STREAM 后才 ready）
                .trailers(connectorRequest::trailerFields, connectorRequest::areTrailerFieldsReady);
        // HTTP/2 服务端推送（Servlet 6.0 PushBuilder）：仅当连接器为当前请求提供 push 回调（HTTP/2）时注入；
        // HTTP/1.1 / 管理面 / 回显适配器 → pushHandler()==null → Servlet 层 newPushBuilder() 返回 null。
        ConnectorRequest.PushHandler pushHandler = connectorRequest.pushHandler();
        if (pushHandler != null) {
            builder.pushHandler(pushHandler::push);
        }
        // 2026-12-26 性能优化（Tier 1）：零分配遍历（原 names()+values(name) 会构造 ArrayList 并对每个名字 toLowerCase）
        message.headers().forEachHeader(builder::header);
        if (connectorRequest.isBodyStreaming()) {
            // 流式请求体（2026-12-26，OWC-DESIGN-012 §8）：不物化整包，交给 RequestData 按需消费
            long declared = -1L;
            String cl = message.header("content-length");
            if (cl != null) {
                try {
                    declared = Long.parseLong(cl.trim());
                } catch (NumberFormatException ignored) {
                    declared = -1L;
                }
            }
            builder.streamingBody(new RequestBodyInputStream(connectorRequest.body()), declared);
        }
        return builder.build();
    }

    /**
     * 从原始 request-target 提取 path 部分（不解码、保留原始编码序列；去 query/fragment、去 absolute-form 的 scheme+authority）。
     * 仅用于 WAF 的「原始视图」；异常/缺省返回 null（调用方回退到规范化 requestURI）。
     */
    static String rawPath(String requestTarget) {
        if (requestTarget == null || requestTarget.isEmpty()) {
            return null;
        }
        String t = requestTarget;
        int scheme = t.indexOf("://");
        if (scheme > 0) {
            int slash = t.indexOf('/', scheme + 3);
            t = slash < 0 ? "/" : t.substring(slash);
        }
        int q = t.indexOf('?');
        if (q >= 0) {
            t = t.substring(0, q);
        }
        int h = t.indexOf('#');
        if (h >= 0) {
            t = t.substring(0, h);
        }
        return t.isEmpty() ? "/" : t;
    }

    private static String extractHost(String hostHeader) {
        if (hostHeader == null) {
            return null;
        }
        String h = hostHeader.trim();
        if (h.isEmpty()) {
            return null;
        }
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            return end > 0 ? h.substring(0, end + 1) : h;
        }
        int colon = h.indexOf(':');
        return colon >= 0 ? h.substring(0, colon) : h;
    }

    private static int portFromHost(String hostHeader) {
        if (hostHeader == null) {
            return -1;
        }
        String h = hostHeader.trim();
        int colon = h.lastIndexOf(':');
        if (colon < 0) {
            return -1;
        }
        if (h.startsWith("[") && colon < h.indexOf(']')) {
            return -1;
        }
        try {
            return Integer.parseInt(h.substring(colon + 1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
