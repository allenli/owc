package com.openweb.owc.websocket;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import jakarta.websocket.Extension;

/**
 * 轻量 {@link Extension} 值类型 + {@code Sec-WebSocket-Extensions} 头解析/序列化。
 *
 * <p>用于向 {@link jakarta.websocket.server.ServerEndpointConfig.Configurator#getNegotiatedExtensions}
 * 传递客户端请求的扩展（名称 + 参数，保持请求顺序），并把协商结果写回握手响应、通过
 * {@code Session.getNegotiatedExtensions()} 暴露。permessage-deflate 的实际参数协商仍由
 * {@link WsPerMessageDeflate#negotiateDetailed(String)} 负责，本类只负责通用扩展的语法层。</p>
 */
public final class WsExtension implements Extension {

    private final String name;
    private final List<Parameter> parameters;

    WsExtension(String name, List<Parameter> parameters) {
        this.name = name;
        this.parameters = parameters == null ? List.of() : List.copyOf(parameters);
    }

    public static final Extension PER_MESSAGE_DEFLATE = new WsExtension(WsPerMessageDeflate.NAME, List.of());

    @Override
    public String getName() {
        return name;
    }

    @Override
    public List<Parameter> getParameters() {
        return parameters;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Extension other)) {
            return false;
        }
        return Objects.equals(name, other.getName())
                && Objects.equals(parameters, other.getParameters());
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, parameters);
    }

    @Override
    public String toString() {
        return serialize(this);
    }

    /** 一个扩展参数：{@code name} 或 {@code name=value}（value 可为 null）。 */
    static final class Param implements Parameter {
        private final String name;
        private final String value;

        Param(String name, String value) {
            this.name = name;
            this.value = value;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public String getValue() {
            return value;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Parameter other)) {
                return false;
            }
            return Objects.equals(name, other.getName()) && Objects.equals(value, other.getValue());
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, value);
        }

        @Override
        public String toString() {
            return value == null ? name : name + "=" + value;
        }
    }

    /** 解析 {@code Sec-WebSocket-Extensions} 头为扩展列表（保持请求顺序）；空/非法片段被忽略。 */
    public static List<Extension> parseHeader(String header) {
        if (header == null || header.isBlank()) {
            return List.of();
        }
        List<Extension> result = new ArrayList<>();
        for (String entry : splitTopLevel(header, ',')) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            List<String> parts = splitTopLevel(trimmed, ';');
            String extName = parts.get(0).trim();
            if (extName.isEmpty()) {
                continue;
            }
            Map<String, String> params = new LinkedHashMap<>();
            for (int i = 1; i < parts.size(); i++) {
                String p = parts.get(i).trim();
                if (p.isEmpty()) {
                    continue;
                }
                int eq = p.indexOf('=');
                String pname;
                String pvalue = null;
                if (eq < 0) {
                    pname = p;
                } else {
                    pname = p.substring(0, eq).trim();
                    pvalue = unquote(p.substring(eq + 1).trim());
                }
                if (!pname.isEmpty()) {
                    params.putIfAbsent(pname, pvalue);
                }
            }
            List<Parameter> paramsList = new ArrayList<>();
            params.forEach((k, v) -> paramsList.add(new Param(k, v)));
            result.add(new WsExtension(extName, paramsList));
        }
        return result;
    }

    /** 序列化一个扩展为头字段值片段：{@code name; p1=v1; p2=v2}。 */
    public static String serialize(Extension extension) {
        StringBuilder sb = new StringBuilder(extension.getName() == null ? "" : extension.getName());
        List<Parameter> params = extension.getParameters();
        if (params != null) {
            for (Parameter parameter : params) {
                if (parameter == null || parameter.getName() == null) {
                    continue;
                }
                sb.append("; ").append(parameter.getName());
                if (parameter.getValue() != null) {
                    sb.append('=').append(parameter.getValue());
                }
            }
        }
        return sb.toString();
    }

    public static boolean sameName(Extension extension, String name) {
        return extension != null && extension.getName() != null
                && extension.getName().toLowerCase(Locale.ROOT).equals(name.toLowerCase(Locale.ROOT));
    }

    private static String unquote(String value) {
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    /** 逗号/分号分割，但忽略引号内的分隔符。 */
    private static List<String> splitTopLevel(String value, char separator) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"') {
                quoted = !quoted;
                current.append(c);
            } else if (c == separator && !quoted) {
                out.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        out.add(current.toString());
        return out;
    }
}
