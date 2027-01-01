package com.openweb.owc.websocket;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.server.HandshakeRequest;

import com.openweb.owc.connector.ConnectorRequest;
import com.openweb.owc.http.HttpRequestMessage;

/**
 * WebSocket 握手辅助：为 {@code Configurator.modifyHandshake(ServerEndpointConfig, HandshakeRequest,
 * HandshakeResponse)} 提供请求/响应视图，并统一查询串/请求 URI 解析（会话与握手共用）。
 */
public final class WsHandshake {

    private WsHandshake() {
    }

    // ------------------------------------------------------------------
    // 解析
    // ------------------------------------------------------------------

    /** 解析查询串为参数 Map（保留多值；URL 解码失败保留原始值）——服务端/客户端 Session 共用。 */
    public static Map<String, List<String>> parseQuery(String query) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        if (query == null || query.isEmpty()) {
            return map;
        }
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String value = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                key = URLDecoder.decode(key, StandardCharsets.UTF_8);
                value = URLDecoder.decode(value, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ignored) {
                // 保留原始值
            }
            map.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
        }
        return map;
    }

    /** 查询参数 + 路径参数（路径参数覆盖同名查询参数）。 */
    static Map<String, List<String>> parameterMap(String query, Map<String, String> pathParams) {
        Map<String, List<String>> map = new LinkedHashMap<>(parseQuery(query));
        if (pathParams != null) {
            for (Map.Entry<String, String> entry : pathParams.entrySet()) {
                map.put(entry.getKey(), List.of(entry.getValue()));
            }
        }
        return map;
    }

    /** 由连接器请求构造 ws/wss 请求 URI。 */
    static URI requestUri(ConnectorRequest request) {
        HttpRequestMessage message = request.message();
        String host = message.header("Host");
        String scheme = request.secure() ? "wss" : "ws";
        String path = message.path() == null ? "/" : message.path();
        String query = message.queryString();
        String rawQuery = query == null ? "" : query;
        try {
            return URI.create(scheme + "://" + (host == null || host.isEmpty() ? "localhost" : host)
                    + path + (rawQuery.isEmpty() ? "" : "?" + rawQuery));
        } catch (IllegalArgumentException e) {
            return URI.create(scheme + "://localhost" + path);
        }
    }

    // ------------------------------------------------------------------
    // HandshakeRequest / HandshakeResponse 视图
    // ------------------------------------------------------------------

    /** 只读的 {@link HandshakeRequest} 实现（握手阶段由 {@code modifyHandshake} 使用）。 */
    static final class Request implements HandshakeRequest {

        private final Map<String, List<String>> headers;
        private final Map<String, List<String>> parameterMap;
        private final URI requestUri;
        private final String queryString;

        Request(ConnectorRequest request, Map<String, String> pathParams) {
            this(headersOf(request), request.message().queryString(), requestUri(request), pathParams);
        }

        /** Servlet 程序化升级（upgradeHttpToWebSocket）：由 Servlet 请求的 headers/query/URI 构造。 */
        Request(Map<String, List<String>> headers, String queryString, URI requestUri,
                Map<String, String> pathParams) {
            Map<String, List<String>> hs = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            if (headers != null) {
                for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        hs.put(entry.getKey(), List.copyOf(entry.getValue()));
                    }
                }
            }
            this.headers = Collections.unmodifiableMap(hs);
            this.queryString = queryString;
            // WSC-4.2 / HandshakeRequest.getParameterMap(): "Returns the unmodifiable map of the
            // request parameters." A Configurator.modifyHandshake mutating this map must not be
            // able to inject extra entries into the handshake response.
            Map<String, List<String>> params = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> entry : parameterMap(queryString, pathParams).entrySet()) {
                params.put(entry.getKey(), List.copyOf(entry.getValue()));
            }
            this.parameterMap = Collections.unmodifiableMap(params);
            this.requestUri = requestUri;
        }

        private static Map<String, List<String>> headersOf(ConnectorRequest request) {
            HttpRequestMessage message = request.message();
            Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (String name : message.headers().names()) {
                List<String> values = message.headers().values(name);
                if (values != null) {
                    headers.put(name, List.copyOf(values));
                }
            }
            return headers;
        }

        @Override
        public Map<String, List<String>> getHeaders() {
            return headers;
        }

        @Override
        public Principal getUserPrincipal() {
            return null;
        }

        @Override
        public URI getRequestURI() {
            return requestUri;
        }

        @Override
        public boolean isUserInRole(String role) {
            return false;
        }

        @Override
        public Object getHttpSession() {
            return null;
        }

        @Override
        public Map<String, List<String>> getParameterMap() {
            return parameterMap;
        }

        @Override
        public String getQueryString() {
            return queryString;
        }
    }

    /** 可修改响应头的 {@link HandshakeResponse} 实现。 */
    static final class Response implements HandshakeResponse {

        private final Map<String, List<String>> headers = new LinkedHashMap<>();

        @Override
        public Map<String, List<String>> getHeaders() {
            return headers;
        }
    }

    /** 响应头名是否为握手关键头（由容器控制，不允许 Configurator 覆盖）。 */
    static boolean reservedResponseHeader(String name) {
        if (name == null) {
            return true;
        }
        String lower = name.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "upgrade", "connection", "sec-websocket-accept", "sec-websocket-protocol",
                 "sec-websocket-extensions", "content-length", "transfer-encoding" -> true;
            default -> false;
        };
    }

    /** 校验响应头名/值是否可安全写入 101 响应（防 CRLF 注入）。 */
    static boolean validHeader(String name, String value) {
        if (name == null || name.isEmpty() || value == null) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c <= 0x20 || c >= 0x7F || c == ':') {
                return false;
            }
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == 0) {
                return false;
            }
        }
        return true;
    }
}
