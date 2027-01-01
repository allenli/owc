package com.openweb.owc.container;

import java.io.IOException;
import java.security.Principal;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import javax.security.auth.Subject;
import javax.security.auth.callback.CallbackHandler;

import jakarta.security.auth.message.AuthException;
import jakarta.security.auth.message.AuthStatus;
import jakarta.security.auth.message.MessageInfo;
import jakarta.security.auth.message.config.AuthConfigFactory;
import jakarta.security.auth.message.config.AuthConfigProvider;
import jakarta.security.auth.message.config.RegistrationListener;
import jakarta.security.auth.message.config.ServerAuthConfig;
import jakarta.security.auth.message.config.ServerAuthContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.authentication.AuthCallbackHandler;
import com.openweb.owc.authentication.AuthCallbackRouter;
import com.openweb.owc.authentication.AuthSessionState;
import com.openweb.owc.authentication.JaspicConstants;
import com.openweb.owc.authentication.MessageInfoRouter;
import com.openweb.owc.authentication.MessageInfoImpl;
import com.openweb.owc.servlet.RequestImpl;
import com.openweb.owc.servlet.ResponseImpl;
import com.openweb.owc.servlet.security.JaspicHandler;
import com.openweb.owc.servlet.security.JaspicSessionStore;
import com.openweb.owc.servlet.security.SecurityContext;

/**
 * Jakarta Authentication 3.0 Servlet Container Profile 的 OWC 运行时（P1/P2）。
 *
 * <p>由 {@link StandardContext} 的 {@code SecurityValve} 在每个请求上、URL/JSR-250 授权之前调用。
 * 仅当 {@code AuthConfigFactory.getConfigProvider("HttpServlet", appContextID, listener)} 返回非 null
 * provider 时启用；否则返回 null → 走既有容器管理认证（BASIC/DIGEST/FORM/CLIENT-CERT，行为不变）。</p>
 *
 * <p>本类实现规范 §3.3/§3.9/§3.10 的核心：</p>
 * <ul>
 *   <li>appContextID = {@code getVirtualServerName() + " " + getContextPath()}；layer = {@code HttpServlet}；</li>
 *   <li>MessageInfo：request/response 为非空 HttpServletRequest/HttpServletResponse（静态资源同样调用）；
 *       map 在需要认证时含 {@code MessagePolicy.isMandatory=true}；</li>
 *   <li>每个请求（受保护与公开资源）都调用 {@code validateRequest}；</li>
 *   <li>{@code SUCCESS} → 应用 CallbackHandler 结果（原样 Principal / 角色 / authType）→
 *       {@link SecurityEnforcer} 授权（JASPIC 模式下只做 URL 约束 + JSR-250，不发容器挑战）→ 下游派发；</li>
 *   <li>下游正常返回后，在同一 ServerAuthContext + 同一 MessageInfo 上调 {@code secureResponse}；异常路径不调；</li>
 *   <li>{@code SEND_CONTINUE}/{@code SEND_FAILURE}/{@code FAILURE}/null → 不派发，保留 SAM 已写响应（如 404）；</li>
 *   <li>{@code AuthException} → 未提交时 500；</li>
 *   <li>request/response wrapping：validateRequest 后 {@code MessageInfo.getRequestMessage()/getResponseMessage()}
 *       的 wrapper 被下传给 Filter/Servlet（ThreadLocal override，经 {@link #dispatchRequest(ServletRequest)}）；</li>
 *   <li>registerSession：会话保存原始 Principal/角色/authType；后续请求在 validateRequest 之前恢复，最终身份由本次
 *       回调决定（CallerPrincipalCallback(null) → 本请求匿名）；</li>
 *   <li>authenticate/logout 子协议（{@link Handler}）。</li>
 * </ul>
 */
final class JaspicSupport {

    private static final Logger LOG = LoggerFactory.getLogger(JaspicSupport.class);

    /** 运行时挂接的 RegistrationListener；注册被移除/替换时使下一次请求重新查询（OWC 不缓存 provider，仅记录）。 */
    private static final RegistrationListener LISTENER = (layer, appContext) ->
            LOG.debug("JASPIC provider registration changed: layer={}, appContext={}", layer, appContext);

    /** 当前线程正在执行 validateRequest 的 SecurityContext（防 authenticate() 重入 SAM）。 */
    private static final ThreadLocal<SecurityContext> IN_VALIDATE = new ThreadLocal<>();

    /** validateRequest 之后、下游派发期间生效的 MessageInfo wrapper override（同一请求线程）。 */
    private static final ThreadLocal<HttpServletRequest> DISPATCH_REQUEST = new ThreadLocal<>();
    private static final ThreadLocal<HttpServletResponse> DISPATCH_RESPONSE = new ThreadLocal<>();

    private JaspicSupport() {
    }

    // ------------------------------------------------------------------
    // 下游 wrapper override（StandardContext.invokeWrapper / invokeNoMatch 使用）
    // ------------------------------------------------------------------

    static ServletRequest dispatchRequest(ServletRequest fallback) {
        HttpServletRequest override = DISPATCH_REQUEST.get();
        return override != null ? override : fallback;
    }

    static ServletResponse dispatchResponse(ServletResponse fallback) {
        HttpServletResponse override = DISPATCH_RESPONSE.get();
        return override != null ? override : fallback;
    }

    static void enterDispatch(Prepared prepared) {
        if (prepared.effectiveRequest != null) {
            DISPATCH_REQUEST.set(prepared.effectiveRequest);
        }
        if (prepared.effectiveResponse != null) {
            DISPATCH_RESPONSE.set(prepared.effectiveResponse);
        }
    }

    static void exitDispatch() {
        DISPATCH_REQUEST.remove();
        DISPATCH_RESPONSE.remove();
        IN_VALIDATE.remove();
    }

    // ------------------------------------------------------------------
    // 请求入口：prepare（restore → validateRequest → identity → authorization）
    // ------------------------------------------------------------------

    /**
     * @return null = 该 Context 未配置 JASPIC provider（调用方走既有容器管理认证）；
     *         非 null = 已配置 provider，{@code prepared.dispatch()} 指示是否应派发下游资源。
     */
    static Prepared prepare(StandardContext context, RequestImpl request, ResponseImpl response,
                            SecurityContext security, Wrapper target) throws Exception {
        Bootstrap boot;
        try {
            boot = bootstrap(context, request, response, security, false, null);
        } catch (ProviderLookupException e) {
            LOG.warn("JASPIC getConfigProvider failed: {}", e.getCause().toString());
            return null;
        } catch (AuthException | RuntimeException e) {
            LOG.warn("JASPIC getServerAuthConfig/getAuthContext failed: {}", e.toString());
            sendErrorIfPossible(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            return Prepared.ABORTED;
        }
        if (boot == null) {
            // 无 provider / 无 ServerAuthConfig / 无认证上下文 → 不认证；按既有流程（容器认证/授权）继续。
            return null;
        }

        // registerSession：在 validateRequest 之前恢复已注册的认证会话身份（SAM 可经 request.getUserPrincipal 读取）。
        restoreRegisteredSession(request, security);

        HttpServletRequest facadeRequest = request.facade();
        HttpServletResponse facadeResponse = response.facade();
        MessageInfoImpl mi = boot.messageInfo;
        JaspicState state = new JaspicState(context, request, response, security, mi, boot.callbacks,
                boot.authContext, new Subject(), boot.config);
        security.setJaspicState(state);
        security.setJaspicHandler(new Handler(state));

        AuthStatus status;
        try {
            status = invokeValidate(state, boot.authContext, state.clientSubject);
        } catch (AuthException e) {
            LOG.debug("JASPIC validateRequest threw AuthException: {}", e.toString());
            sendErrorIfPossible(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            return Prepared.ABORTED;
        } catch (RuntimeException e) {
            LOG.warn("JASPIC validateRequest threw {}", e.toString(), e);
            sendErrorIfPossible(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            return Prepared.ABORTED;
        }
        if (status == AuthStatus.SUCCESS) {
            applyCallbacks(state, false);
            if (!SecurityEnforcer.enforce(context, request, response, security, target)) {
                return Prepared.ABORTED;
            }
            applyRegisterSession(state);
            HttpServletRequest effectiveRequest = asRequest(mi.getRequestMessage(), facadeRequest);
            HttpServletResponse effectiveResponse = asResponse(mi.getResponseMessage(), facadeResponse);
            return new Prepared(state, true, effectiveRequest, effectiveResponse);
        }
        // SEND_CONTINUE / SEND_FAILURE / FAILURE / null：不得派发资源，保留 SAM 已写入的响应（如 404）。
        if (status == null) {
            LOG.debug("JASPIC validateRequest returned null; treating as SEND_FAILURE (no dispatch)");
        }
        return Prepared.ABORTED;
    }

    /**
     * <b>唯一</b>的 JASPIC 引导路径：{@code AuthConfigFactory → ConfigProvider → ServerAuthConfig →
     * ServerAuthContext → MessageInfo/CallbackHandler}。{@link #prepare}（初始请求）与
     * {@link Handler#authenticate}（{@code HttpServletRequest.authenticate} 子协议）都只调用本方法，
     * 区别仅由参数表达：
     * <ul>
     *   <li>{@code authenticationRequest=false}：初始请求；{@code isMandatory} 由
     *       {@link SecurityEnforcer#requiresAuthentication} 同源判定，仅在需要认证时写入 map；</li>
     *   <li>{@code authenticationRequest=true}：authenticate 子协议；无条件写入
     *       {@code MessagePolicy.isMandatory=true} + {@code isAuthenticationRequest=true}，
     *       并保留初始请求期间容器建立的 {@code registerSession} 键。</li>
     * </ul>
     *
     * @return null = 无 factory / provider / config / authContext（调用方按各自语义回退：
     *         prepare → 旧容器认证路径；authenticate → false）
     * @throws ProviderLookupException 仅当 {@code getConfigProvider} 抛 RuntimeException
     *         （prepare 降级为“无 provider”；authenticate 包装为 ServletException，保持既有行为）
     */
    private static Bootstrap bootstrap(StandardContext context, RequestImpl request, ResponseImpl response,
                                       SecurityContext security, boolean authenticationRequest,
                                       Object registerSession) throws AuthException {
        // R7：SAM 生命周期（initialize/validateRequest/secureResponse/cleanSubject）与 provider/config 回调
        // 必须以 WebappClassLoader 为 TCCL 执行（与 Servlet/Filter 处理一致；Sam 常经 TCCL 加载类、资源、
        // ServiceLoader）。SecurityValve 在 invokeWrapper 之前调用 prepare，因此此处显式切换并在 finally 恢复。
        return withWebappClassLoader(context, () -> bootstrapInternal(context, request, response, security,
                authenticationRequest, registerSession));
    }

    private static Bootstrap bootstrapInternal(StandardContext context, RequestImpl request, ResponseImpl response,
                                               SecurityContext security, boolean authenticationRequest,
                                               Object registerSession) throws AuthException {
        AuthConfigFactory factory = AuthConfigFactory.getFactory();
        if (factory == null) {
            return null;
        }
        String appContext = JaspicConstants.appContextID(context.servletContext());
        String layer = JaspicConstants.LAYER_HTTP_SERVLET;
        AuthConfigProvider provider;
        try {
            provider = factory.getConfigProvider(layer, appContext, LISTENER);
        } catch (RuntimeException e) {
            throw new ProviderLookupException(e);
        }
        if (provider == null) {
            return null;
        }

        AuthCallbackHandler callbacks = new AuthCallbackHandler(
                (username, password) -> security.checkPassword(username, new String(password)),
                clientCertificates(request));
        MessageInfoImpl mi = new MessageInfoImpl(request.facade(), response.facade());
        if (authenticationRequest) {
            // 规范 §3.10：authenticate 的 MessageInfo 无条件含 isMandatory=true 与 isAuthenticationRequest=true。
            mi.getMap().put(JaspicConstants.KEY_IS_MANDATORY, Boolean.TRUE.toString());
            mi.getMap().put(JaspicConstants.KEY_IS_AUTHENTICATION_REQUEST, Boolean.TRUE.toString());
            // 保留容器在初始 validateRequest 期间建立的 registerSession 请求（若有）。
            if (registerSession != null) {
                mi.getMap().put(JaspicConstants.KEY_REGISTER_SESSION, registerSession);
            }
        } else {
            boolean mandatory = SecurityEnforcer.requiresAuthentication(context, request);
            if (mandatory) {
                mi.getMap().put(JaspicConstants.KEY_IS_MANDATORY, Boolean.TRUE.toString());
            }
        }

        // R7-SR3-01：把每请求 callbacks 绑定到稳定 router 代理；传给 getServerAuthConfig 的是稳定
        // AuthCallbackRouter.INSTANCE，使 DefaultAuthConfigProvider 可复用缓存的 ServerAuthConfig /
        // 已初始化 ServerAuthContext（initialize 只一次）；SAM 在 initialize 保存的 handler 字段因此
        // 是稳定代理，validate/secure/clean 期间按当前线程路由到本请求 callbacks，不再跨请求串 handler。
        CallbackHandler previousCallbacks = AuthCallbackRouter.bind(callbacks);
        try {
            ServerAuthConfig config = provider.getServerAuthConfig(layer, appContext, AuthCallbackRouter.INSTANCE);
            if (config == null) {
                return null;
            }
            String authContextId = config.getAuthContextID(mi);
            // 首次 getAuthContext 会创建并 initialize 模块（initialize 可能调用 handler → 已绑定到本请求）。
            ServerAuthContext authContext = config.getAuthContext(authContextId, new Subject(), new HashMap<>());
            if (authContext == null) {
                return null;
            }
            return new Bootstrap(callbacks, mi, config, authContext);
        } finally {
            AuthCallbackRouter.restore(previousCallbacks);
        }
    }

    /**
     * 调 validateRequest 并维护防重入 ThreadLocal；AuthException/RuntimeException 由调用方处理
     * （初始请求 → 500；authenticate 子协议 → 包成 ServletException，规范 §3.10）。
     */
    private static AuthStatus invokeValidate(JaspicState state, ServerAuthContext authContext,
                                             Subject clientSubject) throws AuthException {
        SecurityContext previous = IN_VALIDATE.get();
        IN_VALIDATE.set(state.security);
        CallbackHandler previousCallbacks = AuthCallbackRouter.bind(state.callbacks);
        MessageInfo previousMessageInfo = MessageInfoRouter.bind(state.messageInfo);
        try {
            // 传给 SAM 的是稳定 MessageInfo 代理（当前线程绑定到本请求 MessageInfoImpl）；SAM 即使保存该引用，
            // 同一请求后续 secureResponse/cleanSubject 仍路由到自己的 MessageInfo，不会串到并发请求。
            return withWebappClassLoader(state.context,
                    () -> authContext.validateRequest(MessageInfoRouter.INSTANCE, clientSubject, null));
        } finally {
            MessageInfoRouter.restore(previousMessageInfo);
            AuthCallbackRouter.restore(previousCallbacks);
            if (previous == null) {
                IN_VALIDATE.remove();
            } else {
                IN_VALIDATE.set(previous);
            }
        }
    }

    /** 依据 CallbackHandler 结果更新请求身份（原样 Principal；角色缺失时保留已恢复角色；匿名回调清除身份）。 */
    private static void applyCallbacks(JaspicState state, boolean authenticationRequest) {
        SecurityContext sec = state.security;
        AuthCallbackHandler cb = state.callbacks;
        Principal caller = cb.callerPrincipal();
        boolean callerSeen = cb.callerPrincipalCallbackSeen();
        boolean anonymous = cb.anonymous();
        boolean groupsSeen = cb.groupsCallbackSeen();

        if (callerSeen && anonymous) {
            // CallerPrincipalCallback(null)：协议 "do nothing"/登出 → 本请求匿名（清除会话恢复的身份）。
            sec.clearJaspicIdentity();
            return;
        }
        Principal effective = caller != null ? caller : sec.getUserPrincipal();
        if (!callerSeen && effective == null) {
            return;
        }
        if (effective == null) {
            sec.clearJaspicIdentity();
            return;
        }
        Set<String> roles;
        if (groupsSeen) {
            roles = new LinkedHashSet<>();
            String[] groups = cb.groups();
            if (groups != null) {
                for (String g : groups) {
                    if (g != null && !g.isEmpty()) {
                        roles.add(g);
                    }
                }
            }
        } else {
            // 未给 GroupPrincipalCallback：保留已恢复/既有的角色（continueSession 只回传 principal）。
            roles = new LinkedHashSet<>(sec.roles());
        }
        String authType = null;
        Object mapAuthType = state.messageInfo.getMap().get(JaspicConstants.KEY_AUTH_TYPE);
        if (mapAuthType != null && !String.valueOf(mapAuthType).isEmpty()) {
            authType = String.valueOf(mapAuthType);
        } else if (sec.getAuthType() != null && !sec.getAuthType().isEmpty()) {
            authType = sec.getAuthType();
        } else {
            authType = "JASPIC";
        }
        sec.setJaspicIdentity(effective, roles, authType);
    }

    private static void restoreRegisteredSession(RequestImpl request, SecurityContext security) {
        try {
            JaspicSessionStore.Snapshot saved = JaspicSessionStore.read(request.getSession(false));
            if (saved != null) {
                security.restoreJaspicIdentity(saved);
            }
        } catch (RuntimeException e) {
            LOG.debug("Unable to restore registered JASPIC session: {}", e.toString());
        }
    }

    private static void applyRegisterSession(JaspicState state) {
        Object raw = state.messageInfo.getMap().get(JaspicConstants.KEY_REGISTER_SESSION);
        if (raw == null || !Boolean.parseBoolean(String.valueOf(raw))) {
            return;
        }
        SecurityContext sec = state.security;
        Principal principal = sec.getUserPrincipal();
        try {
            if (principal == null) {
                // P2-7：registerSession=true 但匿名 → 通过 store 清除已注册状态（单一清除实现）。
                JaspicSessionStore.clear(state.request.getSession(false));
                return;
            }
            HttpSession existing = state.request.getSession(false);
            JaspicSessionStore.Snapshot previous = existing == null ? null : JaspicSessionStore.read(existing);
            HttpSession session = existing != null ? existing : state.request.getSession(true);
            if (session != null) {
                JaspicSessionStore.write(session,
                        new AuthSessionState(principal, sec.roles(), sec.getAuthType()));
                // 会话固定防护（R6-B P2-3）：认证前已存在的会话（可能由未认证请求/攻击者预置）在
                // 建立新的已注册身份时轮换会话 ID；已是同一已注册身份（continueSession / 重复
                // registerSession）则不轮换，避免每次请求换 ID。新建会话本身的 ID 即随机，无需再换。
                if (existing != null && !sameRegisteredIdentity(previous, principal, sec)) {
                    state.request.changeSessionId();
                }
            }
        } catch (RuntimeException e) {
            LOG.warn("Unable to register JASPIC authentication session: {}", e.toString());
        }
    }

    /** 已注册的会话快照是否与本次身份一致（principal/roles/authType 全等）。 */
    private static boolean sameRegisteredIdentity(JaspicSessionStore.Snapshot previous, Principal principal,
                                                  SecurityContext sec) {
        if (previous == null || previous.principal() == null) {
            return false;
        }
        return Objects.equals(previous.principal(), principal)
                && Objects.equals(previous.roles(), sec.roles())
                && Objects.equals(previous.authType(), sec.getAuthType());
    }

    private static X509Certificate[] clientCertificates(RequestImpl request) {
        Object certs = request.getAttribute(SecurityContext.X509_CERTIFICATE_ATTR);
        return certs instanceof X509Certificate[] chain ? chain : null;
    }

    // ------------------------------------------------------------------
    // secureResponse
    // ------------------------------------------------------------------

    /**
     * 在资源正常执行完毕后调用（同一 ServerAuthContext + 同一 MessageInfo）；异常路径不调用。
     */
    static void secureResponse(Prepared prepared) {
        if (prepared == null || prepared.state == null) {
            return;
        }
        JaspicState state = prepared.state;
        CallbackHandler previousCallbacks = AuthCallbackRouter.bind(state.callbacks);
        MessageInfo previousMessageInfo = MessageInfoRouter.bind(state.messageInfo);
        try {
            AuthStatus status = withWebappClassLoader(state.context,
                    () -> state.authContext.secureResponse(MessageInfoRouter.INSTANCE, null));
            if (status == AuthStatus.SEND_FAILURE) {
                sendErrorIfPossible(state.response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            } else if (status == AuthStatus.SEND_CONTINUE) {
                // 模块接管响应（已写入/提交）→ 保持原响应；不额外写入。
                LOG.debug("JASPIC secureResponse returned SEND_CONTINUE; response left as written by module");
            } else if (status == null) {
                LOG.debug("JASPIC secureResponse returned null; treating as SEND_SUCCESS");
            }
        } catch (AuthException e) {
            LOG.warn("JASPIC secureResponse threw AuthException: {}", e.toString());
            sendErrorIfPossible(state.response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        } catch (RuntimeException e) {
            LOG.warn("JASPIC secureResponse threw {}", e.toString(), e);
            sendErrorIfPossible(state.response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        } finally {
            MessageInfoRouter.restore(previousMessageInfo);
            AuthCallbackRouter.restore(previousCallbacks);
        }
    }

    // ------------------------------------------------------------------
    // cleanSubject（logout）
    // ------------------------------------------------------------------

    static void cleanSubject(JaspicState state) throws ServletException {
        if (state == null) {
            return;
        }
        CallbackHandler previousCallbacks = AuthCallbackRouter.bind(state.callbacks);
        MessageInfo previousMessageInfo = MessageInfoRouter.bind(state.messageInfo);
        try {
            withWebappClassLoader(state.context, () -> {
                state.authContext.cleanSubject(MessageInfoRouter.INSTANCE, state.clientSubject);
                return null;
            });
        } catch (AuthException e) {
            throw new ServletException("JASPIC cleanSubject failed", e);
        } catch (RuntimeException e) {
            throw new ServletException("JASPIC cleanSubject failed: " + e.getMessage(), e);
        } finally {
            MessageInfoRouter.restore(previousMessageInfo);
            AuthCallbackRouter.restore(previousCallbacks);
        }
    }

    // ------------------------------------------------------------------
    // 状态/回调桥
    // ------------------------------------------------------------------

    private static void sendErrorIfPossible(ResponseImpl response, int status) {
        try {
            if (!response.isCommitted() && !response.isStreamingActive()) {
                response.sendError(status);
            }
        } catch (IOException | RuntimeException e) {
            LOG.debug("Unable to send JASPIC error status {}: {}", status, e.toString());
        }
    }

    /** 以 webapp ClassLoader 作为 TCCL 执行 SAM/工厂回调（恢复调用前 TCCL；webapp CL 缺失时原样执行）。 */
    private static <T> T withWebappClassLoader(StandardContext context, AuthAction<T> action) throws AuthException {
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        ClassLoader webapp = context == null ? null : context.servletContext().getClassLoader();
        if (webapp == null || webapp == previous) {
            return action.run();
        }
        Thread.currentThread().setContextClassLoader(webapp);
        try {
            return action.run();
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @FunctionalInterface
    private interface AuthAction<T> {
        T run() throws AuthException;
    }

    private static HttpServletRequest asRequest(Object candidate, HttpServletRequest fallback) {
        return candidate instanceof HttpServletRequest r ? r : fallback;
    }

    private static HttpServletResponse asResponse(Object candidate, HttpServletResponse fallback) {
        return candidate instanceof HttpServletResponse r ? r : fallback;
    }

    /** 一次请求的 JASPIC 运行时状态（MessageInfo / ServerAuthContext / Subject / 回调结果）。 */
    private static final class JaspicState {
        final StandardContext context;
        final RequestImpl request;
        final ResponseImpl response;
        final SecurityContext security;
        final MessageInfoImpl messageInfo;
        final AuthCallbackHandler callbacks;
        final ServerAuthContext authContext;
        final Subject clientSubject;
        final ServerAuthConfig config;

        JaspicState(StandardContext context, RequestImpl request, ResponseImpl response,
                    SecurityContext security, MessageInfoImpl messageInfo, AuthCallbackHandler callbacks,
                    ServerAuthContext authContext, Subject clientSubject, ServerAuthConfig config) {
            this.context = context;
            this.request = request;
            this.response = response;
            this.security = security;
            this.messageInfo = messageInfo;
            this.callbacks = callbacks;
            this.authContext = authContext;
            this.clientSubject = clientSubject;
            this.config = config;
        }
    }

    /** {@link #bootstrap} 的结果：已构造的 MessageInfo/CallbackHandler 与取得的 ServerAuthConfig/Context。 */
    private static final class Bootstrap {
        final AuthCallbackHandler callbacks;
        final MessageInfoImpl messageInfo;
        final ServerAuthConfig config;
        final ServerAuthContext authContext;

        Bootstrap(AuthCallbackHandler callbacks, MessageInfoImpl messageInfo, ServerAuthConfig config,
                  ServerAuthContext authContext) {
            this.callbacks = callbacks;
            this.messageInfo = messageInfo;
            this.config = config;
            this.authContext = authContext;
        }
    }

    /** {@code getConfigProvider} 的 RuntimeException 包装：让 prepare 与 authenticate 保持各自既有降级/异常语义。 */
    private static final class ProviderLookupException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ProviderLookupException(RuntimeException cause) {
            super(cause);
        }
    }

    /** {@link JaspicHandler} 实现：authenticate / logout 子协议（规范 §3.10）。 */
    private static final class Handler implements JaspicHandler {
        private final JaspicState state;

        Handler(JaspicState state) {
            this.state = state;
        }

        @Override
        public boolean authenticate(HttpServletResponse httpResponse) throws IOException, ServletException {
            SecurityContext sec = state.security;
            // 从 SAM validateRequest 内调用 → 不得重入 validateRequest。
            if (IN_VALIDATE.get() == sec) {
                return sec.isAuthenticated();
            }
            StandardContext context = state.context;
            RequestImpl request = state.request;
            ResponseImpl response = state.response;
            // 保留容器在初始 validateRequest 期间建立的 registerSession 请求（若有）。
            Object register = state.messageInfo.getMap().get(JaspicConstants.KEY_REGISTER_SESSION);
            try {
                Bootstrap boot = bootstrap(context, request, response, sec, true, register);
                if (boot == null) {
                    return false;
                }
                JaspicState authState = new JaspicState(context, request, response, sec, boot.messageInfo,
                        boot.callbacks, boot.authContext, new Subject(), boot.config);
                AuthStatus status = invokeValidate(authState, boot.authContext, authState.clientSubject);
                if (status != AuthStatus.SUCCESS) {
                    return false;
                }
                applyCallbacks(authState, true);
                applyRegisterSession(authState);
                return sec.isAuthenticated();
            } catch (AuthException | RuntimeException e) {
                throw new ServletException("JASPIC authenticate failed: " + e.getMessage(), e);
            }
        }

        @Override
        public void logout() throws ServletException {
            JaspicState current = state.security.jaspicState() instanceof JaspicState s ? s : null;
            cleanSubject(current);
            // P2-7：会话属性清理统一由 RequestImpl.logout → JaspicSessionStore.clear 完成（唯一调用点，
            // 无 provider 旧路径同样清理）；此处只负责 cleanSubject，不再重复 removeAttribute。
        }
    }

    /** prepare 的结果：null 表示未配置 provider；ABORTED 表示已处理响应/拒绝访问、不得派发。 */
    static final class Prepared {
        static final Prepared ABORTED = new Prepared(null, false, null, null);

        final JaspicState state;
        final boolean dispatch;
        final HttpServletRequest effectiveRequest;
        final HttpServletResponse effectiveResponse;

        Prepared(JaspicState state, boolean dispatch, HttpServletRequest effectiveRequest,
                 HttpServletResponse effectiveResponse) {
            this.state = state;
            this.dispatch = dispatch;
            this.effectiveRequest = effectiveRequest;
            this.effectiveResponse = effectiveResponse;
        }

        boolean dispatch() {
            return dispatch;
        }
    }
}
