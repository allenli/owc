package com.openweb.owc.http;

/**
 * HTTP 协议版本（HTTP/1.0、HTTP/1.1；HTTP/2 仅用于 {@code HttpRequestMessage.version()} 表达协议为 HTTP/2.0，
 * 由 HTTP/2 连接处理器使用，不经过 HTTP/1.1 解析器）。
 */
public enum HttpVersion {

    HTTP_1_0("HTTP/1.0"),
    HTTP_1_1("HTTP/1.1"),
    HTTP_2("HTTP/2.0");

    private final String text;

    HttpVersion(String text) {
        this.text = text;
    }

    public String text() {
        return text;
    }

    /** 解析 HTTP/1.x 请求行版本 token；未知（含 HTTP/2.0）返回 null（由调用方映射为 505 或 400）。 */
    public static HttpVersion fromText(String token) {
        // 2026-12-26 性能优化：常量比较（避免每次 values() 克隆）；语义与旧实现一致（HTTP/2.0 不在此解析）。
        if (token == null) {
            return null;
        }
        return switch (token) {
            case "HTTP/1.0" -> HTTP_1_0;
            case "HTTP/1.1" -> HTTP_1_1;
            default -> null;
        };
    }
}
