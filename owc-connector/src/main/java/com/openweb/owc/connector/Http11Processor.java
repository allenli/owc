package com.openweb.owc.connector;

import java.nio.ByteBuffer;

import com.openweb.owc.http.Http11RequestParser;
import com.openweb.owc.http.HttpParserConfig;
import com.openweb.owc.http.HttpProtocolException;
import com.openweb.owc.http.HttpRequestMessage;

/**
 * HTTP/1.1 连接级处理器：持有增量解析器与请求消息模型。
 */
public final class Http11Processor {

    private final Http11RequestParser parser;
    private final HttpRequestMessage message = new HttpRequestMessage();

    public Http11Processor(HttpParserConfig config) {
        this.parser = new Http11RequestParser(config);
    }

    public Http11RequestParser.ParseResult parse(ByteBuffer input) throws HttpProtocolException {
        return parser.parse(input, message);
    }

    /** 安装流式请求体策略（2026-12-26，OWC-DESIGN-012 §8）。 */
    public void setBodyStreamPolicy(Http11RequestParser.BodyStreamPolicy policy) {
        parser.setBodyStreamPolicy(policy);
    }

    /** 当前请求的固定 Content-Length（固定长度流式 body 模式下的 body 长度；chunked/无 body 为 -1）。 */
    public long contentLength() {
        return parser.contentLength();
    }

    /**
     * 当前流式请求体是否为 {@code Transfer-Encoding: chunked}（2026-12-26，chunked 流式）：
     * 为 true 时 {@link #contentLength()} 为 -1，body 由连接器用
     * {@link Http11RequestParser.ChunkedStreamDecoder} 增量解码。
     */
    public boolean chunkedStreaming() {
        return parser.chunkedStreaming();
    }

    public HttpRequestMessage message() {
        return message;
    }

    public boolean consumeExpectContinue() {
        return parser.consumeExpectContinue();
    }

    public boolean isInProgress() {
        return parser.isInProgress();
    }

    public void reset() {
        parser.reset();
        message.reset();
    }
}
