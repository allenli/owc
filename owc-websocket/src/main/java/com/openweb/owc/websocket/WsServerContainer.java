package com.openweb.owc.websocket;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.ContainerProvider;
import jakarta.websocket.Decoder;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Encoder;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Extension;
import jakarta.websocket.Session;
import jakarta.websocket.WebSocketContainer;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpoint;
import jakarta.websocket.server.ServerEndpointConfig;

import com.openweb.owc.connector.RequestUpgrade;
import com.openweb.owc.connector.UpgradeConnection;
import com.openweb.owc.connector.WsHandshakeAuthorizer;

/**
 * WebSocket 服务端容器（jakarta.websocket 2.1 ServerContainer 实现）。
 *
 * <p>端点注册：{@code addEndpoint(Class&lt;?&gt;)}（@ServerEndpoint 注解类，读取
 * value/subprotocols/encoders/decoders）或 {@code addEndpoint(ServerEndpointConfig)}
 * （程序化配置，endpointClass 为 @ServerEndpoint 注解类，读取 subprotocols/encoders/decoders）。
 * 升级入口：连接器预升级（{@link WsUpgradeProtocol}，按路径匹配注册表）与 Servlet 程序化升级
 * （{@link #upgradeHttpToWebSocket}，显式 {@link ServerEndpointConfig} + pathParameters）。
 * 客户端 API（connectToServer）委托统一的 {@link ContainerProvider} 客户端容器
 * （{@code WsClientContainer}；R6-AUDIT-02 修复），不再抛 UnsupportedOperationException。</p>
 *
 * <p>空闲超时：后台 {@link WsHeartbeatScheduler} 周期扫描打开的会话；会话空闲达到
 * {@code maxIdleTimeout} 时主动发 PING，再过同样时长仍无任何入站活动则 1001 关闭。
 * {@code maxIdleTimeout <= 0} 表示禁用。</p>
 */
public final class WsServerContainer implements ServerContainer {

    private static final Logger LOG = LoggerFactory.getLogger(WsServerContainer.class);

    /** Jakarta WebSocket 2.1 规范属性：每个 Context 的 ServletContext 指向该 webapp 的 ServerContainer。 */
    public static final String SERVER_CONTAINER_ATTRIBUTE = "jakarta.websocket.server.ServerContainer";

    private final ConcurrentHashMap<String, WsEndpoint> endpoints = new ConcurrentHashMap<>();
    /**
     * 每个 webapp Context 的独立端点表（contextPath → 子容器）。只有 HostDeployer 创建的
     * 根/宿主容器持有子容器；{@link #match(String)} 先按最长 contextPath 前缀路由到子容器，
     * 否则匹配根容器自己的端点（嵌入式 {@code OwcServerBuilder.websocket(...)}）。
     */
    private final ConcurrentHashMap<String, WsServerContainer> contextContainers = new ConcurrentHashMap<>();
    private final java.util.Set<WsSession> openSessions = ConcurrentHashMap.newKeySet();
    /** 子容器指向宿主容器（{@link #detach()} 用）；根容器为 null。 */
    private volatile WsServerContainer parent;
    /** 子容器的 contextPath（根容器为 ""）。 */
    private volatile String contextPath = "";
    /**
     * WebSocket 握手鉴权门（R6B-WS-01 方案 A）：由 OwcServer 接线到容器适配器；宿主容器设置后
     * 所有 per-context 子容器共享（创建时复制 + 设置时向已存在子容器传播 + 查找时回退父容器）。
     * null = 未接线（保持既有行为：直接放行）。
     */
    private volatile WsHandshakeAuthorizer handshakeAuthorizer;
    private volatile long defaultMaxSessionIdleTimeout = 60_000L;
    private volatile int defaultMaxTextMessageBufferSize = 64 * 1024;
    private volatile int defaultMaxBinaryMessageBufferSize = 64 * 1024;
    private volatile long defaultAsyncSendTimeout = 30_000L;
    private volatile int maxMessageSize = 1024 * 1024;

    /** 路径匹配结果；{@code container} 为实际拥有该端点的容器（子容器路由时非 null）。 */
    public record Match(WsEndpoint endpoint, Map<String, String> pathParams, WsServerContainer container) {
        public Match(WsEndpoint endpoint, Map<String, String> pathParams) {
            this(endpoint, pathParams, null);
        }
    }

    // ------------------------------------------------------------------
    // 端点注册与匹配
    // ------------------------------------------------------------------

    @Override
    public void addEndpoint(Class<?> endpointClass) throws DeploymentException {
        if (endpointClass == null) {
            throw new DeploymentException("endpointClass must not be null");
        }
        ServerEndpoint annotation = endpointClass.getAnnotation(ServerEndpoint.class);
        if (annotation == null) {
            throw new DeploymentException(endpointClass.getName() + " is not annotated with @ServerEndpoint");
        }
        List<Class<? extends Encoder>> encoders = Arrays.asList(annotation.encoders());
        List<Class<? extends Decoder>> decoders = Arrays.asList(annotation.decoders());
        ServerEndpointConfig.Configurator configurator = instantiateConfigurator(annotation.configurator());
        // 唯一校验入口：与 WAR 部署/程序化注册共用 WsEndpointValidator（含路径/方法签名/Decoder）。
        WsEndpointValidator.validateAnnotated(endpointClass, decoders,
                isCustomConfiguratorClass(annotation.configurator()));
        register(annotation.value(), endpointClass, List.of(annotation.subprotocols()), encoders, decoders,
                configurator, Map.of(), List.of());
    }

    @Override
    public void addEndpoint(ServerEndpointConfig config) throws DeploymentException {
        if (config == null || config.getPath() == null || config.getEndpointClass() == null) {
            throw new DeploymentException("ServerEndpointConfig must define path and endpointClass");
        }
        List<String> subs = config.getSubprotocols() == null ? List.of() : config.getSubprotocols();
        List<Class<? extends Encoder>> encoders = config.getEncoders() == null ? List.of() : config.getEncoders();
        List<Class<? extends Decoder>> decoders = config.getDecoders() == null ? List.of() : config.getDecoders();
        ServerEndpointConfig.Configurator configurator = config.getConfigurator() == null
                ? WsConfigurator.defaultInstance() : config.getConfigurator();
        Map<String, Object> userProperties = config.getUserProperties() == null
                ? Map.of() : config.getUserProperties();
        List<Extension> extensions = config.getExtensions() == null
                ? List.of() : config.getExtensions();
        // 唯一校验入口：路径 + 端点类/注解方法/Decoder（程序化注册与 @ServerEndpoint 同规）。
        WsEndpointValidator.validatePath(config.getPath(), String.valueOf(config.getEndpointClass()));
        WsEndpointValidator.validateProgrammatic(config.getEndpointClass(), decoders,
                isCustomConfigurator(config.getConfigurator()));
        register(config.getPath(), config.getEndpointClass(), subs, encoders, decoders, configurator,
                userProperties, extensions);
    }

    /** 注解/程序化配置是否指定了自定义 Configurator（决定端点类是否需要 public 无参构造器）。 */
    private static boolean isCustomConfigurator(ServerEndpointConfig.Configurator configurator) {
        return configurator != null
                && configurator.getClass() != WsConfigurator.class
                && configurator.getClass() != ServerEndpointConfig.Configurator.class;
    }

    private static boolean isCustomConfiguratorClass(
            Class<? extends ServerEndpointConfig.Configurator> configuratorClass) {
        return configuratorClass != null
                && configuratorClass != ServerEndpointConfig.Configurator.class
                && configuratorClass != WsConfigurator.class;
    }

    /** 实例化 @ServerEndpoint(configurator=...) 指定的 Configurator；默认标记值 → 容器默认 WsConfigurator。 */
    private static ServerEndpointConfig.Configurator instantiateConfigurator(
            Class<? extends ServerEndpointConfig.Configurator> configuratorClass) throws DeploymentException {
        if (configuratorClass == null || configuratorClass == ServerEndpointConfig.Configurator.class) {
            return WsConfigurator.defaultInstance();
        }
        try {
            var ctor = configuratorClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        } catch (ReflectiveOperationException e) {
            throw new DeploymentException("Cannot instantiate Configurator " + configuratorClass.getName() + ": " + e);
        }
    }

    private void register(String path, Class<?> endpointClass, List<String> subprotocols,
                          List<Class<? extends Encoder>> encoders, List<Class<? extends Decoder>> decoders,
                          ServerEndpointConfig.Configurator configurator, Map<String, Object> userProperties,
                          List<Extension> extensions)
            throws DeploymentException {
        // 路径/端点合法性已由 WsEndpointValidator 在调用前校验；这里只负责注册表去重。
        WsEndpoint endpoint = new WsEndpoint(path, endpointClass, subprotocols, encoders, decoders,
                configurator, userProperties, extensions);
        if (endpoints.putIfAbsent(path, endpoint) != null) {
            throw new DeploymentException("Duplicate WebSocket endpoint path: " + path);
        }
    }

    // ------------------------------------------------------------------
    // 每个 webapp Context 的独立容器（WAR 部署集成）
    // ------------------------------------------------------------------

    /**
     * 为一个部署的 webapp 创建独立的端点表容器，并登记到本（宿主）容器的路由表。
     * ServletContext 属性 {@link #SERVER_CONTAINER_ATTRIBUTE} 随后指向返回的子容器
     * （{@code ServerContainer.addEndpoint} 在 ServletContextListener/SCI 中调用时进入该 webapp）。
     */
    public WsServerContainer createContextContainer(String contextPath) {
        String cp = normalizeContextPath(contextPath);
        WsServerContainer child = new WsServerContainer();
        child.handshakeAuthorizer = this.handshakeAuthorizer;
        child.setMaxMessageSize(this.maxMessageSize);
        child.setDefaultMaxSessionIdleTimeout(this.defaultMaxSessionIdleTimeout);
        child.setDefaultMaxTextMessageBufferSize(this.defaultMaxTextMessageBufferSize);
        child.setDefaultMaxBinaryMessageBufferSize(this.defaultMaxBinaryMessageBufferSize);
        child.setAsyncSendTimeout(this.defaultAsyncSendTimeout);
        child.parent = this;
        child.contextPath = cp;
        WsServerContainer previous = contextContainers.put(cp, child);
        if (previous != null) {
            previous.closeAllSessions();
        }
        return child;
    }

    /**
     * 设置 WebSocket 握手鉴权门（R6B-WS-01 方案 A）：在端点匹配后、写 101/200 前调用。
     * 主机（根）容器设置后对全部 per-context 子容器生效（已存在的立即传播，之后创建的继承）。
     * 传 null 可移除门（恢复既有直接放行行为）。
     */
    public void setHandshakeAuthorizer(WsHandshakeAuthorizer authorizer) {
        this.handshakeAuthorizer = authorizer;
        for (WsServerContainer child : contextContainers.values()) {
            child.handshakeAuthorizer = authorizer;
        }
    }

    /** 取本容器生效的握手鉴权门：自身未设置时回退父（宿主）容器；均未设置 → null。 */
    WsHandshakeAuthorizer handshakeAuthorizer() {
        WsHandshakeAuthorizer own = this.handshakeAuthorizer;
        if (own != null) {
            return own;
        }
        WsServerContainer p = parent;
        return p == null ? null : p.handshakeAuthorizer();
    }

    /** 取指定 contextPath 的 webapp 专属容器（不存在返回 null）。 */
    public WsServerContainer contextContainer(String contextPath) {
        return contextContainers.get(normalizeContextPath(contextPath));
    }

    /**
     * 卸载/部署失败回滚：解除 contextPath 路由、向该 webapp 的所有打开会话发 1001 并清空端点表。
     */
    public WsServerContainer removeContextContainer(String contextPath) {
        WsServerContainer removed = contextContainers.remove(normalizeContextPath(contextPath));
        if (removed != null) {
            removed.closeAllSessions();
            removed.endpoints.clear();
        }
        return removed;
    }

    /**
     * 子容器自宿主路由表移除，向本 webapp 的所有打开会话发 1001，并清空端点表。
     * 幂等；根容器调用无效果。卸载/部署失败回滚/热部署时由部署器调用。
     */
    public void detach() {
        WsServerContainer p = parent;
        if (p != null) {
            p.contextContainers.remove(contextPath, this);
        }
        closeAllSessions();
        endpoints.clear();
        parent = null;
    }

    /** 该容器已注册的端点路径（含子容器？不：仅本容器）；诊断/测试用。 */
    public Set<String> contextPaths() {
        return Set.copyOf(contextContainers.keySet());
    }

    private static String normalizeContextPath(String contextPath) {
        if (contextPath == null || contextPath.isEmpty() || "/".equals(contextPath)) {
            return "";
        }
        String cp = contextPath.startsWith("/") ? contextPath : "/" + contextPath;
        while (cp.length() > 1 && cp.endsWith("/")) {
            cp = cp.substring(0, cp.length() - 1);
        }
        return cp;
    }

    /** 按请求路径匹配端点（含路径模板参数）。 */
    public Match match(String requestPath) {
        if (requestPath == null) {
            return null;
        }
        if (!contextContainers.isEmpty()) {
            // 最长 contextPath 前缀优先（"/foo" 先于 "/"）；子容器内再按端点特异性匹配。
            String bestContext = null;
            for (String cp : contextContainers.keySet()) {
                boolean matches = cp.isEmpty() || requestPath.equals(cp) || requestPath.startsWith(cp + "/");
                if (matches && (bestContext == null || cp.length() > bestContext.length())) {
                    bestContext = cp;
                }
            }
            if (bestContext != null) {
                String rest = requestPath.substring(bestContext.length());
                if (rest.isEmpty()) {
                    rest = "/";
                }
                WsServerContainer child = contextContainers.get(bestContext);
                Match matched = child == null ? null : child.matchOwn(rest);
                if (matched != null) {
                    return new Match(matched.endpoint(), matched.pathParams(), child);
                }
                // 非根 Context 命中 webapp 前缀但该 webapp 无此端点：不回退到根容器端点（应用隔离）。
                // 根 Context（ROOT.war，contextPath=""）未命中的路径继续回退到宿主根容器端点，
                // 否则部署 ROOT.war 后 OwcServerBuilder.websocket(...) 的内嵌端点会全部不可达。
                if (!bestContext.isEmpty()) {
                    return null;
                }
            }
        }
        return matchOwn(requestPath);
    }

    /** 本容器端点表内匹配：精确/模板优先，模板按字面量字符数最多者优先。 */
    private Match matchOwn(String requestPath) {
        WsEndpoint best = null;
        Map<String, String> bestParams = null;
        int bestScore = -1;
        String bestPath = null;
        for (WsEndpoint endpoint : endpoints.values()) {
            Map<String, String> params = endpoint.match(requestPath);
            if (params != null) {
                int score = endpoint.specificity();
                if (score > bestScore || (score == bestScore
                        && (bestPath == null || endpoint.path().compareTo(bestPath) < 0))) {
                    best = endpoint;
                    bestParams = params;
                    bestScore = score;
                    bestPath = endpoint.path();
                }
            }
        }
        return best == null ? null : new Match(best, bestParams);
    }

    public Set<String> registeredPaths() {
        return Set.copyOf(endpoints.keySet());
    }

    /** 按路径取端点定义（诊断/测试用）。 */
    public WsEndpoint endpoint(String path) {
        return endpoints.get(path);
    }

    // ------------------------------------------------------------------
    // 会话跟踪与心跳扫描
    // ------------------------------------------------------------------

    void sessionOpened(WsSession session) {
        openSessions.add(session);
        WsHeartbeatScheduler.register(this);
    }

    void sessionClosed(WsSession session) {
        openSessions.remove(session);
        if (openSessions.isEmpty()) {
            WsHeartbeatScheduler.unregister(this);
        }
    }

    /** 当前打开的全部 WebSocket 会话（Approximation：非按端点过滤）。 */
    public Set<Session> openSessions() {
        return Set.copyOf(openSessions);
    }

    /** 心跳扫描（调度线程）：对每个打开的会话检查空闲状态。 */
    void sweepIdleConnections() {
        long now = System.currentTimeMillis();
        for (WsSession session : openSessions) {
            try {
                if (!session.isOpen()) {
                    openSessions.remove(session);
                    continue;
                }
                session.connection().checkIdle(now);
            } catch (Throwable t) {
                // 单个会话失败不影响其它会话
            }
        }
        if (openSessions.isEmpty()) {
            WsHeartbeatScheduler.unregister(this);
        }
    }

    public int maxMessageSize() {
        return maxMessageSize;
    }

    public void setMaxMessageSize(int maxMessageSize) {
        this.maxMessageSize = maxMessageSize;
    }

    /** 供连接器注册的升级协议处理器（owc-connector UpgradeProtocol SPI）。 */
    public WsUpgradeProtocol upgradeProtocol() {
        return new WsUpgradeProtocol(this);
    }

    /**
     * 容器停止时清理：向所有打开会话发送 1001 关闭帧并关闭底层连接（幂等；之后 {@link #openSessions()} 为空）。
     */
    public void closeAllSessions() {
        for (WsServerContainer child : contextContainers.values()) {
            child.closeAllSessions();
        }
        for (WsSession session : List.copyOf(openSessions)) {
            try {
                session.connection().closeFromSession(1001, "server shutting down");
            } catch (Throwable t) {
                // 单个会话失败不影响其它会话清理
            }
        }
    }

    // ------------------------------------------------------------------
    // ServerContainer / WebSocketContainer
    // ------------------------------------------------------------------

    /**
     * Servlet 程序化升级（Jakarta WebSocket 2.1 {@code ServerContainer.upgradeHttpToWebSocket}）：
     * 在 Servlet 请求处理中经连接器延迟接管当前连接。
     *
     * <p>流程：校验握手头（GET、Upgrade: websocket、Connection: upgrade、Sec-WebSocket-Version: 13、
     * Sec-WebSocket-Key）→ 不合法写普通 HTTP 400/426/405 并返回（不写 101、不接管）→
     * 以显式 {@link ServerEndpointConfig} + {@code pathParameters} 构造本连接的 {@link WsEndpoint}
     * （不按路径查注册表）→ 复用 {@code checkOrigin}/{@code modifyHandshake}/{@code getEndpointInstance}
     * 三钩子、子协议与 permessage-deflate 协商、101 响应构造 → 经请求属性中的
     * {@link RequestUpgrade} 接管连接：连接器先写 101，后续字节交给既有
     * {@link WsConnection}/{@link WsSession} 实现（帧、分片、ping/pong、关闭、压缩）。</p>
     *
     * <p>已提交响应 / 请求已升级 / 非 OWC 容器派发的请求 → 抛 {@link IllegalStateException}（不写 101）。</p>
     *
     * <p>边界：Servlet 必须由 OWC 容器派发（owc-container 在请求属性
     * {@link RequestUpgrade#REQUEST_ATTRIBUTE} 放入连接接管入口）；预升级路径
     * （{@link WsUpgradeProtocol}）优先于 Servlet 处理，因此当请求路径命中已注册端点时不会到达 Servlet。</p>
     */
    @Override
    public void upgradeHttpToWebSocket(Object httpServletRequest, Object httpServletResponse,
                                       ServerEndpointConfig sec, Map<String, String> pathParameters)
            throws java.io.IOException, DeploymentException {
        if (sec == null || sec.getEndpointClass() == null) {
            throw new DeploymentException("ServerEndpointConfig must define an endpoint class");
        }
        ServletUpgradeExchange exchange = new ServletUpgradeExchange(httpServletRequest, httpServletResponse);

        // 状态校验：已升级 / 响应已提交 / 非 OWC 容器派发 → 明确错误（不写 101）
        RequestUpgrade upgrade = exchange.upgradeSupport();
        if (upgrade == null) {
            throw new IllegalStateException(
                    "HTTP upgrade is not available for this request (request was not dispatched by the OWC container)");
        }
        if (upgrade.isUpgraded()) {
            throw new IllegalStateException("Request has already been upgraded");
        }
        if (exchange.isCommitted()) {
            throw new IllegalStateException("Cannot upgrade WebSocket: the HTTP response is already committed");
        }

        // 握手头校验（RFC 6455 §4.2.1）：不合法 → 普通 HTTP 400/426（不写 101、不接管，回退正常 HTTP）
        String method = exchange.method();
        if (!"GET".equalsIgnoreCase(method)) {
            exchange.writeError(405, "WebSocket handshake requires GET", "Allow", "GET");
            return;
        }
        if (!headerContainsToken(exchange.header("Upgrade"), "websocket")
                || !headerContainsToken(exchange.header("Connection"), "upgrade")) {
            exchange.writeError(400, "missing 'Upgrade: websocket' / 'Connection: Upgrade'", null, null);
            return;
        }
        String version = exchange.header("Sec-WebSocket-Version");
        if (!WsUpgradeProtocol.VERSION.equals(version)) {
            exchange.writeError(426, "unsupported Sec-WebSocket-Version (must be 13)",
                    "Sec-WebSocket-Version", WsUpgradeProtocol.VERSION);
            return;
        }
        String key = exchange.header("Sec-WebSocket-Key");
        if (!WsUpgradeProtocol.validKey(key)) {
            exchange.writeError(400, "missing or invalid Sec-WebSocket-Key", null, null);
            return;
        }

        // 端点元数据：显式 ServerEndpointConfig + pathParameters（不查注册表、不按路径匹配）
        Map<String, String> pathParams = new LinkedHashMap<>();
        if (pathParameters != null) {
            pathParameters.forEach((name, value) -> {
                if (name != null && value != null) {
                    pathParams.put(name, value);
                }
            });
        }
        // 统一校验：显式 ServerEndpointConfig 同样走 WsEndpointValidator（与 addEndpoint/WAR 一致）。
        List<Class<? extends Decoder>> upgradeDecoders = sec.getDecoders() == null
                ? List.of() : sec.getDecoders();
        String upgradePath = sec.getPath() == null ? exchange.requestUri() : sec.getPath();
        WsEndpointValidator.validatePath(upgradePath, String.valueOf(sec.getEndpointClass()));
        WsEndpointValidator.validateProgrammatic(sec.getEndpointClass(), upgradeDecoders,
                isCustomConfigurator(sec.getConfigurator()));
        WsEndpoint endpoint;
        try {
            endpoint = new WsEndpoint(
                    upgradePath,
                    sec.getEndpointClass(),
                    sec.getSubprotocols() == null ? List.of() : sec.getSubprotocols(),
                    sec.getEncoders() == null ? List.of() : sec.getEncoders(),
                    upgradeDecoders,
                    sec.getConfigurator() == null
                            ? WsConfigurator.defaultInstance() : sec.getConfigurator(),
                    safeUserProperties(sec.getUserProperties()),
                    sec.getExtensions() == null ? List.of() : sec.getExtensions());
        } catch (RuntimeException e) {
            throw new DeploymentException("Invalid ServerEndpointConfig: " + e.getMessage(), e);
        }
        Match match = new Match(endpoint, pathParams);
        Map<String, List<String>> headers = exchange.headers();
        URI requestUri = exchange.webSocketUri();
        String queryString = exchange.queryString();

        // Configurator.checkOrigin → 拒绝 403（不创建端点、不写 101）
        ServerEndpointConfig.Configurator configurator = endpoint.configurator();
        try {
            if (!configurator.checkOrigin(exchange.header("Origin"))) {
                exchange.writeError(403, "origin rejected by Configurator.checkOrigin", null, null);
                return;
            }
        } catch (RuntimeException e) {
            LOG.warn("WebSocket Configurator.checkOrigin failed: {}", e.toString());
            exchange.writeError(500, "Configurator.checkOrigin failed", null, null);
            return;
        }

        // modifyHandshake：读 Servlet 请求头/参数/URI、写 userProperties 与追加响应头
        Map<String, Object> userProperties = endpoint.newUserProperties();
        ServerEndpointConfig perConnectionConfig = endpoint.serverEndpointConfig(userProperties);
        WsHandshake.Request handshakeRequest = new WsHandshake.Request(headers, queryString, requestUri, pathParams);
        WsHandshake.Response handshakeResponse = new WsHandshake.Response();
        try {
            configurator.modifyHandshake(perConnectionConfig, handshakeRequest, handshakeResponse);
        } catch (RuntimeException e) {
            LOG.warn("WebSocket Configurator.modifyHandshake failed: {}", e.toString());
            exchange.writeError(500, "Configurator.modifyHandshake failed", null, null);
            return;
        }

        // getEndpointInstance：失败 / null → 500（不写 101）
        Object endpointInstance;
        try {
            endpointInstance = configurator.getEndpointInstance(endpoint.endpointClass());
        } catch (Throwable t) {
            LOG.warn("WebSocket Configurator.getEndpointInstance failed: {}", t.toString());
            exchange.writeError(500, "Configurator.getEndpointInstance failed", null, null);
            return;
        }
        if (endpointInstance == null) {
            LOG.warn("WebSocket Configurator.getEndpointInstance returned null for {}", endpoint.endpointClass());
            exchange.writeError(500, "Configurator.getEndpointInstance returned null", null, null);
            return;
        }

        // 与预升级路径一致：子协议 + 扩展（Configurator.getNegotiatedExtensions → permessage-deflate
        // 参数由 RFC 7692 协商器决定）；101 响应由共享构造器生成
        String selectedSubprotocol = WsUpgradeProtocol.configuratorNegotiatedSubprotocol(configurator,
                endpoint.subprotocols(), exchange.header("Sec-WebSocket-Protocol"));
        WsUpgradeProtocol.ExtensionNegotiation extensionNegotiation = WsUpgradeProtocol.negotiateExtensions(
                configurator, endpoint.extensions(), exchange.header("Sec-WebSocket-Extensions"));
        byte[] switchingProtocols = WsUpgradeProtocol.switchingProtocols(key, selectedSubprotocol,
                extensionNegotiation.deflate(), extensionNegotiation.headerValue(),
                handshakeResponse.getHeaders());

        // 延迟接管：连接器先写 101，再在 Poller 线程回调 WsConnection.onUpgrade（含请求后剩余字节）
        UpgradeConnection upgraded = upgrade.upgrade(connection -> new WsConnection(
                        WsServerContainer.this, connection, queryString, requestUri, exchange.secure(), match,
                        selectedSubprotocol, extensionNegotiation.deflate(),
                        extensionNegotiation.negotiated(), perConnectionConfig, endpointInstance),
                ByteBuffer.wrap(switchingProtocols));
        if (upgraded == null) {
            throw new IllegalStateException("WebSocket upgrade failed: the connection is no longer upgradable");
        }
    }

    @Override
    public Session connectToServer(Object endpoint, java.net.URI path) throws DeploymentException, IOException {
        return clientContainer().connectToServer(endpoint, path);
    }

    @Override
    public Session connectToServer(Class<?> annotatedEndpointClass, java.net.URI path)
            throws DeploymentException, IOException {
        return clientContainer().connectToServer(annotatedEndpointClass, path);
    }

    @Override
    public Session connectToServer(Endpoint endpoint, ClientEndpointConfig cec, java.net.URI path)
            throws DeploymentException, IOException {
        return clientContainer().connectToServer(endpoint, cec, path);
    }

    @Override
    public Session connectToServer(Class<? extends Endpoint> endpointClass, ClientEndpointConfig cec,
                                   java.net.URI path) throws DeploymentException, IOException {
        return clientContainer().connectToServer(endpointClass, cec, path);
    }

    /** R6：ServerContainer（WebSocketContainer 子接口）的客户端连接统一委托 ContainerProvider 单例。 */
    private static WebSocketContainer clientContainer() {
        return ContainerProvider.getWebSocketContainer();
    }

    @Override
    public long getDefaultAsyncSendTimeout() {
        return defaultAsyncSendTimeout;
    }

    @Override
    public void setAsyncSendTimeout(long timeoutMillis) {
        this.defaultAsyncSendTimeout = timeoutMillis;
    }

    @Override
    public long getDefaultMaxSessionIdleTimeout() {
        return defaultMaxSessionIdleTimeout;
    }

    @Override
    public void setDefaultMaxSessionIdleTimeout(long timeoutMillis) {
        this.defaultMaxSessionIdleTimeout = timeoutMillis;
    }

    @Override
    public int getDefaultMaxBinaryMessageBufferSize() {
        return defaultMaxBinaryMessageBufferSize;
    }

    @Override
    public void setDefaultMaxBinaryMessageBufferSize(int max) {
        this.defaultMaxBinaryMessageBufferSize = max;
    }

    @Override
    public int getDefaultMaxTextMessageBufferSize() {
        return defaultMaxTextMessageBufferSize;
    }

    @Override
    public void setDefaultMaxTextMessageBufferSize(int max) {
        this.defaultMaxTextMessageBufferSize = max;
    }

    /** 已安装扩展：支持且可协商的 permessage-deflate。 */
    @Override
    public Set<Extension> getInstalledExtensions() {
        return Set.of(WsPerMessageDeflate.NEGOTIATED_EXTENSION);
    }

    /** 头值是否包含指定 token（逗号分隔、大小写不敏感；如 Connection: keep-alive, Upgrade）。 */
    private static boolean headerContainsToken(String value, String token) {
        if (value == null) {
            return false;
        }
        for (String part : value.split(",")) {
            if (part.trim().toLowerCase(Locale.ROOT).equals(token)) {
                return true;
            }
        }
        return false;
    }

    /** ServerEndpointConfig.getUserProperties() → 去掉 null 键值（WsEndpoint 使用 Map.copyOf）。 */
    private static Map<String, Object> safeUserProperties(Map<String, Object> userProperties) {
        if (userProperties == null || userProperties.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> safe = new LinkedHashMap<>();
        userProperties.forEach((name, value) -> {
            if (name != null && value != null) {
                safe.put(name, value);
            }
        });
        return safe;
    }

    /**
     * 测试/诊断：便捷创建 EndpointConfig 视图（encoders/decoders 反映端点声明的类）。
     */
    static EndpointConfig configView(WsEndpoint endpoint, Map<String, Object> userProperties) {
        List<Class<? extends Encoder>> encoders = endpoint == null ? List.of() : endpoint.encoders();
        List<Class<? extends Decoder>> decoders = endpoint == null ? List.of() : endpoint.decoders();
        return new EndpointConfig() {
            @Override
            public List<Class<? extends Encoder>> getEncoders() {
                return encoders;
            }

            @Override
            public List<Class<? extends Decoder>> getDecoders() {
                return decoders;
            }

            @Override
            public Map<String, Object> getUserProperties() {
                return userProperties;
            }
        };
    }
}
