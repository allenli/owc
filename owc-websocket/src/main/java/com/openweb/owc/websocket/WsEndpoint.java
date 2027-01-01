package com.openweb.owc.websocket;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.websocket.Decoder;
import jakarta.websocket.Encoder;
import jakarta.websocket.Extension;
import jakarta.websocket.server.ServerEndpointConfig;

/**
 * 一个已注册的 WebSocket 端点（路径模板，如 {@code /chat/{room}}）及其元数据：
 * 子协议列表、Encoder/Decoder 类、Configurator（来自 {@code @ServerEndpoint} 或
 * 程序化 {@code ServerEndpointConfig}）。
 */
public final class WsEndpoint {

    private final String path;
    private final Class<?> endpointClass;
    private final List<String> subprotocols;
    private final List<Class<? extends Encoder>> encoders;
    private final List<Class<? extends Decoder>> decoders;
    private final ServerEndpointConfig.Configurator configurator;
    private final Map<String, Object> configuredUserProperties;
    private final List<Extension> extensions;
    private final String[] templateSegments;

    public WsEndpoint(String path, Class<?> endpointClass, List<String> subprotocols) {
        this(path, endpointClass, subprotocols, List.of(), List.of());
    }

    public WsEndpoint(String path, Class<?> endpointClass, List<String> subprotocols,
                      List<Class<? extends Encoder>> encoders, List<Class<? extends Decoder>> decoders) {
        this(path, endpointClass, subprotocols, encoders, decoders, null);
    }

    public WsEndpoint(String path, Class<?> endpointClass, List<String> subprotocols,
                      List<Class<? extends Encoder>> encoders, List<Class<? extends Decoder>> decoders,
                      ServerEndpointConfig.Configurator configurator) {
        this(path, endpointClass, subprotocols, encoders, decoders, configurator, Map.of());
    }

    public WsEndpoint(String path, Class<?> endpointClass, List<String> subprotocols,
                      List<Class<? extends Encoder>> encoders, List<Class<? extends Decoder>> decoders,
                      ServerEndpointConfig.Configurator configurator,
                      Map<String, Object> configuredUserProperties) {
        this(path, endpointClass, subprotocols, encoders, decoders, configurator,
                configuredUserProperties, List.of());
    }

    public WsEndpoint(String path, Class<?> endpointClass, List<String> subprotocols,
                      List<Class<? extends Encoder>> encoders, List<Class<? extends Decoder>> decoders,
                      ServerEndpointConfig.Configurator configurator,
                      Map<String, Object> configuredUserProperties,
                      List<Extension> extensions) {
        this.path = path;
        this.endpointClass = endpointClass;
        this.subprotocols = subprotocols == null ? List.of() : List.copyOf(subprotocols);
        this.encoders = encoders == null ? List.of() : List.copyOf(encoders);
        this.decoders = decoders == null ? List.of() : List.copyOf(decoders);
        this.configurator = configurator == null ? WsConfigurator.defaultInstance() : configurator;
        this.configuredUserProperties = configuredUserProperties == null
                ? Map.of() : Map.copyOf(configuredUserProperties);
        this.extensions = extensions == null ? List.of() : List.copyOf(extensions);
        this.templateSegments = path.split("/", -1);
    }

    public String path() {
        return path;
    }

    public Class<?> endpointClass() {
        return endpointClass;
    }

    public List<String> subprotocols() {
        return subprotocols;
    }

    /** 端点声明的 {@link Encoder} 类（不可变）。 */
    public List<Class<? extends Encoder>> encoders() {
        return encoders;
    }

    /** 端点声明的 {@link Decoder} 类（不可变）。 */
    public List<Class<? extends Decoder>> decoders() {
        return decoders;
    }

    /** 端点的 Configurator（@ServerEndpoint(configurator=...) 或 ServerEndpointConfig 提供；默认 {@link WsConfigurator}）。 */
    public ServerEndpointConfig.Configurator configurator() {
        return configurator;
    }

    /**
     * 端点声明的扩展（{@code ServerEndpointConfig.getExtensions()}，保持声明顺序；注解端点为空列表）。
     * 握手时作为 {@code installed} 传给 Configurator.getNegotiatedExtensions，并由
     * {@code EndpointConfig.getExtensions()} 原样暴露给应用。
     */
    public List<Extension> extensions() {
        return extensions;
    }

    /** 新建一条连接专属的可变 userProperties（以注册时配置的 userProperties 为初始值）。 */
    public Map<String, Object> newUserProperties() {
        return new ConcurrentHashMap<>(configuredUserProperties);
    }

    /**
     * 为一条连接创建 {@link ServerEndpointConfig} 视图：userProperties 为本连接专属的可变 Map
     * （与 Session.getUserProperties() 及 EndpointConfig.getUserProperties() 共享同一实例）。
     */
    public ServerEndpointConfig serverEndpointConfig(Map<String, Object> userProperties) {
        return new ServerEndpointConfig() {
            @Override
            public Class<?> getEndpointClass() {
                return endpointClass;
            }

            @Override
            public String getPath() {
                return path;
            }

            @Override
            public List<String> getSubprotocols() {
                return subprotocols;
            }

            @Override
            public List<Extension> getExtensions() {
                return extensions;
            }

            @Override
            public Configurator getConfigurator() {
                return configurator;
            }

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

    /**
     * 匹配请求路径。
     *
     * @return 路径参数（无参数为空 Map）；不匹配返回 null
     */
    public Map<String, String> match(String requestPath) {
        if (requestPath == null) {
            return null;
        }
        String[] segments = requestPath.split("/", -1);
        if (segments.length != templateSegments.length) {
            return null;
        }
        Map<String, String> params = new LinkedHashMap<>();
        for (int i = 0; i < templateSegments.length; i++) {
            String t = templateSegments[i];
            if (t.startsWith("{") && t.endsWith("}") && t.length() > 2) {
                params.put(t.substring(1, t.length() - 1), decodePathSegment(segments[i]));
            } else if (!t.equals(segments[i])) {
                return null;
            }
        }
        return params.isEmpty() ? Collections.emptyMap() : params;
    }

    /** 路径参数值百分号解码（UTF-8；不把 '+' 当作空格，路径段语义）。非法转义保留原值。 */
    private static String decodePathSegment(String raw) {
        if (raw == null || raw.indexOf('%') < 0) {
            return raw;
        }
        try {
            return java.net.URLDecoder.decode(raw.replace("+", "%2B"),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return raw;
        }
    }

    /** 路径模板中的参数名。 */
    public List<String> pathParamNames() {
        List<String> names = new ArrayList<>();
        for (String t : templateSegments) {
            if (t.startsWith("{") && t.endsWith("}") && t.length() > 2) {
                names.add(t.substring(1, t.length() - 1));
            }
        }
        return names;
    }

    /**
     * 匹配特异性（WSC-3.1.1）：字面量字符总数；模板参数段不计。精确路径因此自然优先于
     * 同长度的模板（{@code /a} 优先于 {@code /{a}}），字面量更多的模板优先于更泛化的模板
     * （{@code /a/{c}/d} 优先于 {@code /{a}/{c}/d}）。
     */
    public int specificity() {
        int literal = 0;
        for (String segment : templateSegments) {
            if (segment.startsWith("{") && segment.endsWith("}") && segment.length() > 2) {
                continue;
            }
            literal += segment.length();
        }
        return literal;
    }

    @Override
    public String toString() {
        return "WsEndpoint[" + path + " -> " + endpointClass.getName() + ']';
    }
}
