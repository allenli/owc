package com.openweb.owc.http;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 已解析的 HTTP 请求消息（由 {@link Http11RequestParser} 填充）。
 */
public final class HttpRequestMessage {

    private static final byte[] EMPTY = new byte[0];

    private HttpMethod method;
    private String requestTarget;
    private String path;
    private String queryString;
    private HttpVersion version;
    private final Headers headers = new HttpHeaders();
    private byte[] body = EMPTY;
    private boolean expectContinue;
    /**
     * 请求 trailer 字段（HTTP/1.1 chunked trailers；2026-12-26 第四轮）：字段名小写、同名多值按到达顺序
     * 以 {@code ", "} 连接、不可变；无 trailers → 空 map。HTTP/2 尾随 HEADERS 走 handler 的独立通路。
     */
    private Map<String, String> trailerFields = Map.of();

    public HttpMethod method() {
        return method;
    }

    public void method(HttpMethod method) {
        this.method = method;
    }

    /** 原始 request-target（例如 "/a/b?x=1" 或 "http://host/a"）。 */
    public String requestTarget() {
        return requestTarget;
    }

    public void requestTarget(String requestTarget) {
        this.requestTarget = requestTarget;
    }

    /** 规范化后的路径（已解码、已消解 dot-segment；以 "/" 开头）。 */
    public String path() {
        return path;
    }

    public void path(String path) {
        this.path = path;
    }

    /** 查询串（不含 '?'）；无查询串为 null。 */
    public String queryString() {
        return queryString;
    }

    public void queryString(String queryString) {
        this.queryString = queryString;
    }

    public HttpVersion version() {
        return version;
    }

    public void version(HttpVersion version) {
        this.version = version;
    }

    public Headers headers() {
        return headers;
    }

    public String header(String name) {
        return headers.get(name);
    }

    /** 请求体字节（已完整缓冲，受 maxRequestBodySize 约束；无体为空数组）。 */
    public byte[] body() {
        return body;
    }

    public void body(byte[] body) {
        this.body = body == null ? EMPTY : body;
    }

    /** 请求 trailer 字段（不可变；无 → 空 map）。 */
    public Map<String, String> trailerFields() {
        return trailerFields;
    }

    /** 解析器内部：追加一个已校验的 trailer 字段（名已小写；同名合并为 {@code ", "} 连接）。 */
    public void addTrailerField(String name, String value) {
        Map<String, String> copy = new LinkedHashMap<>(trailerFields);
        copy.merge(name, value == null ? "" : value, (a, b) -> a + ", " + b);
        this.trailerFields = Collections.unmodifiableMap(copy);
    }

    /** 直接设置 trailer map（测试/内部；null → 空 map；调用方保证已规范化）。 */
    public void trailerFields(Map<String, String> fields) {
        this.trailerFields = fields == null || fields.isEmpty() ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(fields));
    }

    public boolean expectContinue() {
        return expectContinue;
    }

    public void expectContinue(boolean expectContinue) {
        this.expectContinue = expectContinue;
    }

    /** 解析前重置（连接复用时调用）。 */
    public void reset() {
        method = null;
        requestTarget = null;
        path = null;
        queryString = null;
        version = null;
        headers.clear();
        body = EMPTY;
        expectContinue = false;
        // 2026-12-26 R6 审查 H4（Major）：连接复用 reset 旧实现不清 trailerFields → 第二个 keep-alive 请求
        // （无 trailers）getTrailerFields() 仍读到上一请求的 trailers（跨请求信息泄露/错误语义）。
        trailerFields = Map.of();
    }

    @Override
    public String toString() {
        return (method == null ? "?" : method.name()) + " " + requestTarget + " " + version;
    }
}
