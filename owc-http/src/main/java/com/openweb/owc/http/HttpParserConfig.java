package com.openweb.owc.http;

/**
 * HTTP 解析限制（安全默认值，见 http11-compliance.md 第 5 节）。
 *
 * @param maxRequestLineSize 请求行最大字节数（超限 414）
 * @param maxHeaderSize      头部区总字节数上限（超限 431）
 * @param maxHeaderCount     头部数量上限（超限 431）
 * @param maxRequestBodySize 请求体最大字节数（超限 413）
 */
public record HttpParserConfig(
        int maxRequestLineSize,
        int maxHeaderSize,
        int maxHeaderCount,
        long maxRequestBodySize) {

    public HttpParserConfig {
        if (maxRequestLineSize < 64) {
            throw new IllegalArgumentException("maxRequestLineSize too small: " + maxRequestLineSize);
        }
        if (maxHeaderSize < 64) {
            throw new IllegalArgumentException("maxHeaderSize too small: " + maxHeaderSize);
        }
        if (maxHeaderCount < 1) {
            throw new IllegalArgumentException("maxHeaderCount must be >= 1: " + maxHeaderCount);
        }
        if (maxRequestBodySize < 0) {
            throw new IllegalArgumentException("maxRequestBodySize must be >= 0: " + maxRequestBodySize);
        }
    }

    public static HttpParserConfig defaults() {
        return new HttpParserConfig(8192, 16384, 100, 10L * 1024 * 1024);
    }
}
