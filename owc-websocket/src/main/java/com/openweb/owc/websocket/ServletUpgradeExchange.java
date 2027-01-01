package com.openweb.owc.websocket;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.openweb.owc.connector.RequestUpgrade;

/**
 * {@code WsServerContainer.upgradeHttpToWebSocket} 的 Servlet 请求/响应反射视图。
 *
 * <p>owc-websocket 不直接依赖 jakarta.servlet-api（模块边界）：该方法按 Jakarta WebSocket 2.1
 * 的签名接收 {@code Object} 形式的 Servlet 请求/响应，通过反射读取 method/headers/URI/query/secure、
 * committed 状态、写普通 HTTP 错误响应，并取回 owc-container 在派发前放入请求属性的
 * {@link RequestUpgrade} 连接接管入口（Servlet 升级 / 连接器延迟接管）。</p>
 */
final class ServletUpgradeExchange {

    private final Object request;
    private final Object response;

    ServletUpgradeExchange(Object request, Object response) {
        if (request == null || response == null) {
            throw new IllegalArgumentException("httpServletRequest/httpServletResponse must not be null");
        }
        this.request = request;
        this.response = response;
    }

    // ------------------------------------------------------------------
    // 请求元数据
    // ------------------------------------------------------------------

    String method() {
        Object value = noArg(request, "getMethod");
        return value == null ? null : value.toString();
    }

    String header(String name) {
        Object value = oneArg(request, "getHeader", String.class, name);
        return value == null ? null : value.toString();
    }

    /** 全部请求头（大小写不敏感键；保持插入顺序）。 */
    Map<String, List<String>> headers() {
        Map<String, List<String>> result = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Object names = noArg(request, "getHeaderNames");
        if (!(names instanceof Enumeration<?> enumeration)) {
            return Collections.emptyMap();
        }
        while (enumeration.hasMoreElements()) {
            Object nameObj = enumeration.nextElement();
            if (nameObj == null) {
                continue;
            }
            String name = nameObj.toString();
            List<String> values = new ArrayList<>();
            Object headerValues = oneArg(request, "getHeaders", String.class, name);
            if (headerValues instanceof Enumeration<?> valueEnum) {
                while (valueEnum.hasMoreElements()) {
                    Object value = valueEnum.nextElement();
                    if (value != null) {
                        values.add(value.toString());
                    }
                }
            } else if (headerValues != null) {
                values.add(headerValues.toString());
            }
            result.put(name, Collections.unmodifiableList(values));
        }
        return Collections.unmodifiableMap(result);
    }

    String requestUri() {
        Object value = noArg(request, "getRequestURI");
        return value == null ? null : value.toString();
    }

    String queryString() {
        Object value = noArg(request, "getQueryString");
        return value == null ? null : value.toString();
    }

    boolean secure() {
        Object value = noArg(request, "isSecure");
        return value instanceof Boolean b && b;
    }

    /** 由 Servlet 请求构造 ws/wss 请求 URI（Host 头 + requestURI + query）。 */
    URI webSocketUri() {
        String host = header("Host");
        if (host == null || host.isEmpty()) {
            host = "localhost";
        }
        String path = requestUri();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        String query = queryString();
        String rawQuery = query == null ? "" : query;
        String scheme = secure() ? "wss" : "ws";
        try {
            return URI.create(scheme + "://" + host + path + (rawQuery.isEmpty() ? "" : "?" + rawQuery));
        } catch (IllegalArgumentException e) {
            return URI.create(scheme + "://localhost" + path);
        }
    }

    // ------------------------------------------------------------------
    // 响应状态 / 错误写回
    // ------------------------------------------------------------------

    boolean isCommitted() {
        Object value = noArg(response, "isCommitted");
        return value instanceof Boolean b && b;
    }

    /** 普通 HTTP 错误响应（不升级、不写 101）：状态 + 可选响应头 + text/plain 简短正文。 */
    void writeError(int status, String detail, String extraHeaderName, String extraHeaderValue) {
        invoke(response, "setStatus", new Class<?>[] {int.class}, status);
        if (extraHeaderName != null && extraHeaderValue != null) {
            invoke(response, "setHeader", new Class<?>[] {String.class, String.class},
                    extraHeaderName, extraHeaderValue);
        }
        invoke(response, "setContentType", new Class<?>[] {String.class}, "text/plain; charset=utf-8");
        String text = "Invalid WebSocket handshake: " + (detail == null ? "rejected" : detail) + "\n";
        try {
            Object writer = invoke(response, "getWriter", new Class<?>[0]);
            invoke(writer, "write", new Class<?>[] {String.class}, text);
            invoke(writer, "flush", new Class<?>[0]);
        } catch (RuntimeException writerUnavailable) {
            // 应用此前已取得 OutputStream（getWriter 会抛 IllegalStateException）→ 回退字节流
            Object output = invoke(response, "getOutputStream", new Class<?>[0]);
            invoke(output, "write", new Class<?>[] {byte[].class}, text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            invoke(output, "flush", new Class<?>[0]);
        }
    }

    // ------------------------------------------------------------------
    // 连接接管入口（owc-container 放入的请求属性）
    // ------------------------------------------------------------------

    RequestUpgrade upgradeSupport() {
        Object attribute = oneArg(request, "getAttribute", String.class, RequestUpgrade.REQUEST_ATTRIBUTE);
        return attribute instanceof RequestUpgrade upgrade ? upgrade : null;
    }

    // ------------------------------------------------------------------
    // 反射辅助
    // ------------------------------------------------------------------

    private static Object noArg(Object target, String name) {
        return invoke(target, name, new Class<?>[0]);
    }

    private static Object oneArg(Object target, String name, Class<?> type, Object arg) {
        return invoke(target, name, new Class<?>[] {type}, arg);
    }

    private static Object invoke(Object target, String name, Class<?>[] types, Object... args) {
        Method method = resolveMethod(target, name, types);
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Servlet method " + name + " failed: " + cause, cause);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Cannot access Servlet method " + name + ": " + e, e);
        }
    }

    private static Method resolveMethod(Object target, String name, Class<?>... types) {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Method method = c.getDeclaredMethod(name, types);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                // 继续向父类/接口查找
            }
        }
        for (Class<?> iface : target.getClass().getInterfaces()) {
            try {
                Method method = iface.getMethod(name, types);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                // 继续
            }
        }
        throw new IllegalArgumentException("Expected a Jakarta Servlet request/response object (missing method "
                + name + " on " + target.getClass().getName() + ")");
    }
}
