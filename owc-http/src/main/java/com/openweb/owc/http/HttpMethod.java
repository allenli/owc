package com.openweb.owc.http;

/**
 * HTTP 方法。未识别的方法按 501 Not Implemented 处理（见 http11-compliance.md 第 4 节）。
 */
public enum HttpMethod {

    GET,
    POST,
    PUT,
    DELETE,
    HEAD,
    OPTIONS,
    PATCH,
    TRACE,
    CONNECT;

    /** 按名字解析（区分大小写，方法名大小写敏感）；未识别返回 null。 */
    public static HttpMethod fromName(String name) {
        // 2026-12-26 性能优化：switch 查表（避免每次 values() 克隆数组）；null 仍返回 null（与旧实现一致）。
        if (name == null) {
            return null;
        }
        return switch (name) {
            case "GET" -> GET;
            case "POST" -> POST;
            case "PUT" -> PUT;
            case "DELETE" -> DELETE;
            case "HEAD" -> HEAD;
            case "OPTIONS" -> OPTIONS;
            case "PATCH" -> PATCH;
            case "TRACE" -> TRACE;
            case "CONNECT" -> CONNECT;
            default -> null;
        };
    }
}
