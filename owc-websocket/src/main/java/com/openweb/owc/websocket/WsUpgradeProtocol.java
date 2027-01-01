package com.openweb.owc.websocket;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.websocket.Extension;
import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.server.ServerEndpointConfig;

import com.openweb.owc.connector.ConnectorRequest;
import com.openweb.owc.connector.Http2UpgradeExchange;
import com.openweb.owc.connector.Http2UpgradeProtocol;
import com.openweb.owc.connector.UpgradeConnection;
import com.openweb.owc.connector.UpgradeHandler;
import com.openweb.owc.connector.UpgradeProtocol;
import com.openweb.owc.connector.WsHandshakeAuthorizer;
import com.openweb.owc.http.Headers;
import com.openweb.owc.http.HttpRequestMessage;
import com.openweb.owc.http.HttpStatus;

/**
 * WebSocket 升级协议（owc-connector UpgradeProtocol SPI 实现）：RFC 6455 §4 握手。
 *
 * <p>校验：GET 方法、Upgrade: websocket + Connection: Upgrade（{@link #accepts}）、
 * Sec-WebSocket-Version: 13、Sec-WebSocket-Key（16 字节 base64）；Accept =
 * base64(SHA-1(key + GUID))；子协议协商；{@code Sec-WebSocket-Extensions} 协商
 * （permessage-deflate，按 RFC 7692 协商 no_context_takeover/窗口位，响应值由
 * {@link WsPerMessageDeflate.Negotiation} 决定）；无匹配端点返回 null 回退普通 HTTP（404）。</p>
 *
 * <p>自定义 {@link ServerEndpointConfig.Configurator}（2026-12-25 后续增强）：
 * {@code checkOrigin(Origin)} 返回 false → 403 拒绝握手；{@code modifyHandshake(sec, req, resp)}
 * 在 101 前调用（可读请求头/参数、写 userProperties、加响应头）；{@code getEndpointInstance(Class)}
 * 决定端点实例（失败 → 500）。</p>
 */
public final class WsUpgradeProtocol implements UpgradeProtocol, Http2UpgradeProtocol {

    private static final Logger LOG = LoggerFactory.getLogger(WsUpgradeProtocol.class);

    public static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    public static final String VERSION = "13";

    private static final UpgradeHandler REJECT = new UpgradeHandler() {
        @Override
        public void onUpgrade(ByteBuffer initialData) {
        }

        @Override
        public void onData(ByteBuffer data) {
        }

        @Override
        public void onClose() {
        }
    };

    private final WsServerContainer container;

    public WsUpgradeProtocol(WsServerContainer container) {
        this.container = container;
    }

    @Override
    public String name() {
        return "websocket";
    }

    @Override
    public boolean accepts(Headers headers) {
        // 2026-12-26 性能优化：小写常量查找命中 HttpHeaders 快路径（大小写不敏感语义不变）
        String upgrade = headers.get("upgrade");
        if (upgrade == null || !upgrade.toLowerCase(Locale.ROOT).contains("websocket")) {
            return false;
        }
        String connection = headers.get("connection");
        return connection != null && connection.toLowerCase(Locale.ROOT).contains("upgrade");
    }

    @Override
    public UpgradeHandler newHandler(UpgradeConnection connection, ConnectorRequest request) throws IOException {
        HttpRequestMessage message = request.message();
        WsServerContainer.Match match = container.match(message.path());
        if (match == null) {
            return null; // 无端点 → 回退普通 HTTP 处理（容器 404）
        }
        String method = message.method() == null ? "" : message.method().name();
        if (!"GET".equals(method)) {
            sendError(connection, 405, "Method Not Allowed", null);
            return REJECT;
        }
        String version = message.header("Sec-WebSocket-Version");
        if (!VERSION.equals(version)) {
            sendError(connection, 426, "Upgrade Required", "Sec-WebSocket-Version: " + VERSION + "\r\n");
            return REJECT;
        }
        String key = message.header("Sec-WebSocket-Key");
        if (!validKey(key)) {
            sendError(connection, 400, "Bad Request", null);
            return REJECT;
        }

        // R6B-WS-01 方案 A（2026-12-27）：容器鉴权门。端点已匹配、方法/版本/Key 已校验；在 Configurator
        // 钩子与 101 之前按目标 Context 的 security-constraint 执行身份建立 + URL 约束（H1/H2 同一门）。
        WsServerContainer matchedContainer = match.container() != null ? match.container() : container;
        WsHandshakeAuthorizer.Decision decision = authorizeHandshake(
                matchedContainer.handshakeAuthorizer(),
                new WsHandshakeAuthorizer.Request(message, request.secure(), request.peerCertificates(),
                        request.cipherSuite(), request.keySize(), request.remoteAddr(), request.remotePort(),
                        request.localAddr(), request.localPort()));
        if (!decision.allowed()) {
            sendRejection(connection, decision);
            return REJECT;
        }

        WsEndpoint endpoint = match.endpoint();
        ServerEndpointConfig.Configurator configurator = endpoint.configurator();
        try {
            if (!configurator.checkOrigin(message.header("Origin"))) {
                sendError(connection, 403, "Forbidden", null);
                return REJECT;
            }
        } catch (RuntimeException e) {
            LOG.warn("WebSocket Configurator.checkOrigin failed: {}", e.toString());
            sendError(connection, 500, "Internal Server Error", null);
            return REJECT;
        }

        // 每连接一个 ServerEndpointConfig 视图；userProperties 与 Session/EndpointConfig 共享同一 Map。
        Map<String, Object> userProperties = endpoint.newUserProperties();
        ServerEndpointConfig perConnectionConfig = endpoint.serverEndpointConfig(userProperties);
        WsHandshake.Request handshakeRequest = new WsHandshake.Request(request, match.pathParams());
        WsHandshake.Response handshakeResponse = new WsHandshake.Response();
        try {
            configurator.modifyHandshake(perConnectionConfig, handshakeRequest, handshakeResponse);
        } catch (RuntimeException e) {
            LOG.warn("WebSocket Configurator.modifyHandshake failed: {}", e.toString());
            sendError(connection, 500, "Internal Server Error", null);
            return REJECT;
        }

        Object endpointInstance;
        try {
            endpointInstance = configurator.getEndpointInstance(endpoint.endpointClass());
        } catch (Throwable t) {
            LOG.warn("WebSocket Configurator.getEndpointInstance failed: {}", t.toString());
            sendError(connection, 500, "Internal Server Error", null);
            return REJECT;
        }
        if (endpointInstance == null) {
            LOG.warn("WebSocket Configurator.getEndpointInstance returned null for {}", endpoint.endpointClass());
            sendError(connection, 500, "Internal Server Error", null);
            return REJECT;
        }

        String selectedSubprotocol = configuratorNegotiatedSubprotocol(configurator,
                endpoint.subprotocols(), message.header("Sec-WebSocket-Protocol"));
        ExtensionNegotiation extensionNegotiation = negotiateExtensions(configurator,
                endpoint.extensions(), message.header("Sec-WebSocket-Extensions"));
        connection.send(ByteBuffer.wrap(switchingProtocols(key, selectedSubprotocol,
                extensionNegotiation.deflate(), extensionNegotiation.headerValue(),
                handshakeResponse.getHeaders())));
        return new WsConnection(matchedContainer, connection, request, match, selectedSubprotocol,
                extensionNegotiation.deflate(), extensionNegotiation.negotiated(),
                perConnectionConfig, endpointInstance);
    }

    // ------------------------------------------------------------------
    // RFC 8441：WebSocket over HTTP/2（扩展 CONNECT）
    // ------------------------------------------------------------------

    @Override
    public String protocol() {
        return "websocket";
    }

    /**
     * 扩展 CONNECT（RFC 8441 §5）握手：与 HTTP/1.1 共用端点匹配、Configurator 三钩子、子协议与
     * permessage-deflate 协商，但不需要 {@code Upgrade}/{@code Connection} 头（HTTP/2 禁止），也
     * 不要求 {@code Sec-WebSocket-Key}/{@code Sec-WebSocket-Accept}（RFC 8441 以 {@code :protocol}
     * 取代）。为兼容仍发送 key 的客户端：若 Sec-WebSocket-Key 存在则校验其合法性并回
     * Sec-WebSocket-Accept；未带 key 的 RFC 8441 客户端直接 200（无 Accept）。
     *
     * <p>失败路径经 {@link Http2UpgradeExchange#reject} 回普通 HTTP 4xx/5xx（426/400/403/404/500），
     * 不创建会话、不写 200。</p>
     */
    @Override
    public void upgrade(Http2UpgradeExchange exchange) {
        HttpRequestMessage message = exchange.request();
        WsServerContainer.Match match = container.match(message.path());
        if (match == null) {
            exchange.reject(404, "No WebSocket endpoint for path " + message.path());
            return;
        }
        // Sec-WebSocket-Version 仍按 RFC 6455 使用；缺失/非 13 → 426 + Sec-WebSocket-Version: 13。
        String version = message.header("Sec-WebSocket-Version");
        if (!VERSION.equals(version)) {
            exchange.reject(426, "Unsupported Sec-WebSocket-Version (must be 13)",
                    Map.of("Sec-WebSocket-Version", VERSION));
            return;
        }
        String key = message.header("Sec-WebSocket-Key");
        if (key != null && !key.isBlank() && !validKey(key)) {
            exchange.reject(400, "Invalid Sec-WebSocket-Key");
            return;
        }
        // R6B-WS-01 方案 A：H2 RFC 8441 扩展 CONNECT 与 H1 共用同一容器鉴权门（在 checkOrigin/200 之前）。
        WsServerContainer matchedContainer = match.container() != null ? match.container() : container;
        WsHandshakeAuthorizer.Decision decision = authorizeHandshake(
                matchedContainer.handshakeAuthorizer(),
                new WsHandshakeAuthorizer.Request(message, exchange.secure(), exchange.peerCertificates(),
                        exchange.cipherSuite(), exchange.keySize(), exchange.remoteAddr(), exchange.remotePort(),
                        exchange.localAddr(), exchange.localPort()));
        if (!decision.allowed()) {
            exchange.reject(rejectStatus(decision), rejectMessage(decision),
                    flattenRejectHeaders(decision.headers()));
            return;
        }
        WsEndpoint endpoint = match.endpoint();
        ServerEndpointConfig.Configurator configurator = endpoint.configurator();
        try {
            if (!configurator.checkOrigin(message.header("Origin"))) {
                exchange.reject(403, "Origin rejected by Configurator.checkOrigin");
                return;
            }
        } catch (RuntimeException e) {
            LOG.warn("WebSocket Configurator.checkOrigin failed: {}", e.toString());
            exchange.reject(500, "Configurator.checkOrigin failed");
            return;
        }
        Map<String, Object> userProperties = endpoint.newUserProperties();
        ServerEndpointConfig perConnectionConfig = endpoint.serverEndpointConfig(userProperties);
        String query = message.queryString();
        URI requestUri = webSocketUri(exchange, message);
        WsHandshake.Request handshakeRequest = new WsHandshake.Request(
                handshakeHeaders(message), query, requestUri, match.pathParams());
        WsHandshake.Response handshakeResponse = new WsHandshake.Response();
        try {
            configurator.modifyHandshake(perConnectionConfig, handshakeRequest, handshakeResponse);
        } catch (RuntimeException e) {
            LOG.warn("WebSocket Configurator.modifyHandshake failed: {}", e.toString());
            exchange.reject(500, "Configurator.modifyHandshake failed");
            return;
        }
        Object endpointInstance;
        try {
            endpointInstance = configurator.getEndpointInstance(endpoint.endpointClass());
        } catch (Throwable t) {
            LOG.warn("WebSocket Configurator.getEndpointInstance failed: {}", t.toString());
            exchange.reject(500, "Configurator.getEndpointInstance failed");
            return;
        }
        if (endpointInstance == null) {
            LOG.warn("WebSocket Configurator.getEndpointInstance returned null for {}",
                    endpoint.endpointClass());
            exchange.reject(500, "Configurator.getEndpointInstance returned null");
            return;
        }
        String selectedSubprotocol = configuratorNegotiatedSubprotocol(configurator,
                endpoint.subprotocols(), message.header("Sec-WebSocket-Protocol"));
        ExtensionNegotiation extensionNegotiation = negotiateExtensions(configurator,
                endpoint.extensions(), message.header("Sec-WebSocket-Extensions"));
        Map<String, List<String>> responseHeaders = new LinkedHashMap<>();
        if (key != null && !key.isBlank()) {
            // RFC 8441 不要求处理 Accept；客户端仍带 key 时回显标准 Accept（忽略该头的客户端不受影响）。
            responseHeaders.put("Sec-WebSocket-Accept", List.of(acceptKey(key)));
        }
        if (selectedSubprotocol != null) {
            responseHeaders.put("Sec-WebSocket-Protocol", List.of(selectedSubprotocol));
        }
        if (extensionNegotiation.headerValue() != null) {
            responseHeaders.put("Sec-WebSocket-Extensions", List.of(extensionNegotiation.headerValue()));
        }
        appendHandshakeResponseHeaders(responseHeaders, handshakeResponse.getHeaders());
        WsConnection ws = new WsConnection(matchedContainer, exchange.connection(), query, requestUri,
                exchange.secure(), match, selectedSubprotocol, extensionNegotiation.deflate(),
                extensionNegotiation.negotiated(), perConnectionConfig, endpointInstance);
        exchange.accept(responseHeaders, ws);
    }

    /** h2 请求头 → HandshakeRequest 的 headers 视图（大小写不敏感；仅普通请求头，不含伪头）。 */
    private static Map<String, List<String>> handshakeHeaders(HttpRequestMessage message) {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (String name : message.headers().names()) {
            List<String> values = message.headers().values(name);
            if (values != null) {
                headers.put(name, List.copyOf(values));
            }
        }
        return headers;
    }

    /** 由扩展 CONNECT 的 :scheme/:authority/:path 构造 ws/wss 请求 URI（Session.getRequestURI）。 */
    private static URI webSocketUri(Http2UpgradeExchange exchange, HttpRequestMessage message) {
        String host = exchange.authority();
        if (host == null || host.isEmpty()) {
            host = message.header("Host");
        }
        if (host == null || host.isEmpty()) {
            host = "localhost";
        }
        String path = message.path() == null ? "/" : message.path();
        String q = message.queryString();
        String scheme = exchange.secure() ? "wss" : "ws";
        try {
            return URI.create(scheme + "://" + host + path
                    + (q == null || q.isEmpty() ? "" : "?" + q));
        } catch (IllegalArgumentException e) {
            return URI.create(scheme + "://localhost" + path);
        }
    }

    /**
     * 追加 Configurator.modifyHandshake 写入的响应头：与 101 响应相同的保留头规则（不可覆盖握手关键头）
     * 与 CRLF 注入校验；h2 200 响应与 HTTP/1.1 101 共用。
     */
    static void appendHandshakeResponseHeaders(Map<String, List<String>> target,
                                               Map<String, List<String>> extraHeaders) {
        if (extraHeaders == null) {
            return;
        }
        for (Map.Entry<String, List<String>> entry : extraHeaders.entrySet()) {
            String name = entry.getKey();
            if (WsHandshake.reservedResponseHeader(name) || entry.getValue() == null) {
                continue;
            }
            for (String value : entry.getValue()) {
                if (WsHandshake.validHeader(name, value)) {
                    target.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 握手辅助（公开静态：便于测试与复用）
    // ------------------------------------------------------------------

    /**
     * 构造 101 Switching Protocols 原始响应字节（预升级路径与 Servlet 程序化升级
     * {@code upgradeHttpToWebSocket} 共用）：握手基础头 + 可选子协议 + permessage-deflate +
     * Configurator.modifyHandshake 追加响应头（禁止覆盖握手关键头 / CRLF 注入）。
     */
    static byte[] switchingProtocols(String key, String selectedSubprotocol,
                                     WsPerMessageDeflate.Negotiation negotiation,
                                     Map<String, List<String>> extraHeaders) {
        String extensionHeader = negotiation == null ? null : negotiation.responseValue();
        return switchingProtocols(key, selectedSubprotocol, negotiation, extensionHeader, extraHeaders);
    }

    static byte[] switchingProtocols(String key, String selectedSubprotocol,
                                     WsPerMessageDeflate.Negotiation negotiation,
                                     String negotiatedExtensionsHeader,
                                     Map<String, List<String>> extraHeaders) {
        StringBuilder response = new StringBuilder();
        response.append("HTTP/1.1 101 Switching Protocols\r\n");
        response.append("Upgrade: websocket\r\n");
        response.append("Connection: Upgrade\r\n");
        response.append("Sec-WebSocket-Accept: ").append(acceptKey(key)).append("\r\n");
        if (selectedSubprotocol != null) {
            response.append("Sec-WebSocket-Protocol: ").append(selectedSubprotocol).append("\r\n");
        }
        if (negotiatedExtensionsHeader != null && !negotiatedExtensionsHeader.isBlank()) {
            response.append("Sec-WebSocket-Extensions: ")
                    .append(negotiatedExtensionsHeader).append("\r\n");
        }
        if (extraHeaders != null) {
            for (Map.Entry<String, List<String>> entry : extraHeaders.entrySet()) {
                String name = entry.getKey();
                if (WsHandshake.reservedResponseHeader(name) || entry.getValue() == null) {
                    continue;
                }
                for (String value : entry.getValue()) {
                    if (WsHandshake.validHeader(name, value)) {
                        response.append(name).append(": ").append(value).append("\r\n");
                    }
                }
            }
        }
        response.append("\r\n");
        return response.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    public static String acceptKey(String key) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest((key.trim() + GUID).getBytes(StandardCharsets.ISO_8859_1));
            return Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 unavailable", e);
        }
    }

    public static boolean validKey(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(key.trim());
            return decoded.length == 16;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** 子协议协商：取客户端列表中的第一个服务端支持项；无匹配返回 null。 */
    static String negotiate(java.util.List<String> serverSupported, String clientHeader) {
        if (clientHeader == null || clientHeader.isBlank() || serverSupported == null
                || serverSupported.isEmpty()) {
            return null;
        }
        for (String client : clientHeader.split(",")) {
            String candidate = client.trim();
            if (!candidate.isEmpty() && serverSupported.contains(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 子协议协商（WSC-4.4 / Configurator.getNegotiatedSubprotocol）：把端点声明的支持列表与
     * 客户端请求列表交给端点的 Configurator（默认 {@link WsConfigurator} 按客户端偏好选第一个
     * 服务端支持项）；Configurator 抛异常时回退到默认协商规则。
     *
     * @return 协商出的子协议；无匹配返回 null（不写 Sec-WebSocket-Protocol 响应头）
     */
    static String configuratorNegotiatedSubprotocol(ServerEndpointConfig.Configurator configurator,
                                                    List<String> serverSupported, String clientHeader) {
        List<String> requested = new ArrayList<>();
        if (clientHeader != null) {
            for (String part : clientHeader.split(",")) {
                String candidate = part.trim();
                if (!candidate.isEmpty()) {
                    requested.add(candidate);
                }
            }
        }
        String selected;
        try {
            selected = configurator.getNegotiatedSubprotocol(
                    serverSupported == null ? List.of() : serverSupported, requested);
        } catch (RuntimeException e) {
            LOG.warn("WebSocket Configurator.getNegotiatedSubprotocol failed: {}", e.toString());
            selected = negotiate(serverSupported, clientHeader);
        }
        return selected == null || selected.isEmpty() ? null : selected;
    }

    /**
     * 扩展协商结果：{@code negotiated} 为 Configurator 返回并最终生效的扩展（写入
     * {@code Session.getNegotiatedExtensions()}），{@code deflate} 为 permessage-deflate 的
     * 压缩参数协商（未协商时为 null），{@code headerValue} 为 {@code Sec-WebSocket-Extensions}
     * 响应头值（无协商扩展时为 null）。
     */
    record ExtensionNegotiation(List<Extension> negotiated, WsPerMessageDeflate.Negotiation deflate,
                                String headerValue) {
    }

    /**
     * 按 Configurator.getNegotiatedExtensions(installed, requested) 协商扩展（WSC-3.1.3-1 /
     * WSC-3.2.2-1）：installed = 端点声明扩展 + 容器支持扩展（permessage-deflate），requested =
     * 客户端 {@code Sec-WebSocket-Extensions} 头（保持顺序与参数）。permessage-deflate 若被选中，
     * 其响应参数仍由 RFC 7692 协商器决定；其它扩展按协商结果原样回显。
     */
    static ExtensionNegotiation negotiateExtensions(ServerEndpointConfig.Configurator configurator,
                                                    List<Extension> endpointExtensions,
                                                    String clientHeader) {
        List<Extension> requested = WsExtension.parseHeader(clientHeader);
        List<Extension> installed = new ArrayList<>();
        if (endpointExtensions != null) {
            installed.addAll(endpointExtensions);
        }
        installed.add(WsExtension.PER_MESSAGE_DEFLATE);
        List<Extension> negotiated;
        try {
            negotiated = configurator.getNegotiatedExtensions(installed, requested);
        } catch (RuntimeException e) {
            LOG.warn("WebSocket Configurator.getNegotiatedExtensions failed: {}", e.toString());
            negotiated = WsConfigurator.defaultInstance().getNegotiatedExtensions(installed, requested);
        }
        if (negotiated == null) {
            negotiated = List.of();
        }
        boolean wantsDeflate = false;
        for (Extension extension : negotiated) {
            if (WsExtension.sameName(extension, WsPerMessageDeflate.NAME)) {
                wantsDeflate = true;
                break;
            }
        }
        WsPerMessageDeflate.Negotiation deflate = wantsDeflate
                ? WsPerMessageDeflate.negotiateDetailed(clientHeader) : null;
        List<Extension> actual = new ArrayList<>();
        List<String> headerParts = new ArrayList<>();
        for (Extension extension : negotiated) {
            if (extension == null || extension.getName() == null) {
                continue;
            }
            if (WsExtension.sameName(extension, WsPerMessageDeflate.NAME)) {
                if (deflate != null) {
                    actual.add(deflate.extension());
                    headerParts.add(deflate.responseValue());
                }
            } else {
                actual.add(extension);
                headerParts.add(WsExtension.serialize(extension));
            }
        }
        return new ExtensionNegotiation(List.copyOf(actual), deflate,
                headerParts.isEmpty() ? null : String.join(", ", headerParts));
    }

    private static void sendError(UpgradeConnection connection, int status, String reason, String extraHeaders) {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
        sb.append("Connection: close\r\n");
        sb.append("Content-Length: 0\r\n");
        if (extraHeaders != null) {
            sb.append(extraHeaders);
        }
        sb.append("\r\n");
        connection.send(ByteBuffer.wrap(sb.toString().getBytes(StandardCharsets.ISO_8859_1)));
        connection.close();
    }

    // ------------------------------------------------------------------
    // R6B-WS-01 方案 A：握手鉴权门（H1/H2 共用）
    // ------------------------------------------------------------------

    /** 调用鉴权门；未接线 → allow；authorizer 返回 null / 抛运行时异常 → fail-closed（403/500）。 */
    private static WsHandshakeAuthorizer.Decision authorizeHandshake(WsHandshakeAuthorizer authorizer,
                                                                     WsHandshakeAuthorizer.Request request) {
        if (authorizer == null) {
            return WsHandshakeAuthorizer.Decision.allow();
        }
        try {
            WsHandshakeAuthorizer.Decision decision = authorizer.authorize(request);
            if (decision == null) {
                LOG.warn("WebSocket handshake authorizer returned null; rejecting handshake (fail-closed)");
                return WsHandshakeAuthorizer.Decision.reject(403, "Forbidden");
            }
            return decision;
        } catch (RuntimeException e) {
            LOG.warn("WebSocket handshake authorization failed: {}", e.toString(), e);
            return WsHandshakeAuthorizer.Decision.reject(500, "Internal Server Error");
        }
    }

    static int rejectStatus(WsHandshakeAuthorizer.Decision decision) {
        int status = decision.status();
        // allowed=false 的判定绝不能被当作 2xx 成功响应转发（H2 reject(200) 会被客户端当成升级
        // 成功；H1 200 也是畸形拒绝）。3xx（FORM 登录重定向）保留，其余 <300 / >599 兜底 403。
        return status >= 300 && status <= 599 ? status : 403;
    }

    private static String rejectMessage(WsHandshakeAuthorizer.Decision decision) {
        return decision.message() == null ? "Forbidden" : decision.message();
    }

    /** 拒绝响应可安全透传的头：保留 WWW-Authenticate / Location / Set-Cookie / Retry-After 等；跳过连接级/长度/握手头。 */
    private static boolean safeRejectHeader(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        return switch (name.trim().toLowerCase(Locale.ROOT)) {
            case "connection", "upgrade", "keep-alive", "proxy-connection", "transfer-encoding",
                 "content-length", "sec-websocket-accept", "sec-websocket-protocol",
                 "sec-websocket-extensions" -> false;
            default -> true;
        };
    }

    /** H2 reject 仅接受单值头：多值以 ", " 连接（容器鉴权门只产生单个 Set-Cookie / Location / WWW-Authenticate）。 */
    private static Map<String, String> flattenRejectHeaders(Map<String, List<String>> headers) {
        if (headers == null || headers.isEmpty()) {
            return Map.of();
        }
        Map<String, String> flat = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            String name = entry.getKey();
            List<String> values = entry.getValue();
            if (!safeRejectHeader(name) || values == null || values.isEmpty()) {
                continue;
            }
            List<String> valid = new ArrayList<>();
            for (String value : values) {
                if (WsHandshake.validHeader(name, value)) {
                    valid.add(value);
                }
            }
            if (!valid.isEmpty()) {
                flat.put(name.trim(), valid.size() == 1 ? valid.get(0) : String.join(", ", valid));
            }
        }
        return flat;
    }

    /**
     * H1 拒绝响应：把容器的 401/403/302/503 等临时 Response 输出（status/headers/body）写成普通 HTTP 响应并
     * 关闭连接（不写 101、不创建 WsConnection）。响应头按 {@link WsHandshake#validHeader} 防 CRLF 注入。
     */
    private static void sendRejection(UpgradeConnection connection, WsHandshakeAuthorizer.Decision decision) {
        int status = rejectStatus(decision);
        HttpStatus known = HttpStatus.fromCode(status);
        String reason = known == null || known.reason() == null || known.reason().isEmpty()
                ? "Error" : known.reason();
        byte[] body = decision.body() == null ? new byte[0] : decision.body();
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
        sb.append("Connection: close\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        if (decision.headers() != null) {
            for (Map.Entry<String, List<String>> entry : decision.headers().entrySet()) {
                String name = entry.getKey();
                if (!safeRejectHeader(name) || entry.getValue() == null) {
                    continue;
                }
                for (String value : entry.getValue()) {
                    if (WsHandshake.validHeader(name, value)) {
                        sb.append(name.trim()).append(": ").append(value).append("\r\n");
                    }
                }
            }
        }
        sb.append("\r\n");
        byte[] head = sb.toString().getBytes(StandardCharsets.ISO_8859_1);
        ByteBuffer out = ByteBuffer.allocate(head.length + body.length);
        out.put(head);
        out.put(body);
        out.flip();
        connection.send(out);
        connection.close();
    }
}
