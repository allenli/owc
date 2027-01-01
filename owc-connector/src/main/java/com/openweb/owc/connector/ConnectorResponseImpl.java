package com.openweb.owc.connector;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Map;
import java.util.function.Supplier;

import com.openweb.owc.http.HttpResponseMessage;

/**
 * {@link ConnectorResponse} 默认实现：响应体写入内存缓冲，由连接器统一序列化。
 *
 * <p>2026-12-26：HTTP/2 可绑定 {@link StreamSink}（{@link #enableStreaming}），此后 {@link #flush()} 把新增
 * 字节增量交给连接器（首次 flush 发 HEADERS），{@link #finishStreaming()} 发送剩余字节并 END_STREAM；
 * 未绑定 sink（HTTP/1.1 / 内部错误响应）时保持原有整包缓冲语义。</p>
 */
final class ConnectorResponseImpl implements ConnectorResponse {

    /**
     * 流式响应回调（由 {@code Http2Handler} 实现）。调用线程为请求 worker / 异步线程；
     * 实现不得阻塞等待流控窗口（窗口不足的字节由连接器暂存，WINDOW_UPDATE 到达后由 Poller 继续发送）。
     */
    interface StreamSink {
        /** 首次 flush：发送响应 HEADERS（状态/头已由容器写入 {@link ConnectorResponseImpl#message()}）。 */
        void start(ConnectorResponseImpl response);

        /** 追加并尝试发送一段已写字节（可为空数组：首次 flush 仅发送 HEADERS）。 */
        void flush(byte[] chunk);

        /** 追加剩余字节并标记响应结束（待发队列排空后以 END_STREAM 收尾）。 */
        void finish(byte[] remaining);
    }

    private static final byte[] EMPTY = new byte[0];

    private final HttpResponseMessage message = new HttpResponseMessage();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream(128);
    private StreamSink sink;
    private boolean streamingStarted;
    private boolean streamingFinished;
    private boolean autoCommitOnContentLength;

    /** 绑定流式 sink（Http2Handler 在派发前调用；绑定后 {@link #supportsStreaming()} = true）。 */
    void enableStreaming(StreamSink sink) {
        this.sink = sink;
    }

    /**
     * R4：HTTP/1.1 应用层流式响应——绑定 h1 sink 并保留「应用声明 Content-Length 且写入达限 → 自动提交」语义
     * （与整包 h1 路径一致；h2 不走该自动提交）。
     */
    void enableHttp11Streaming(StreamSink sink) {
        this.sink = sink;
        this.autoCommitOnContentLength = true;
    }

    @Override
    public boolean supportsStreaming() {
        return sink != null;
    }

    @Override
    public boolean autoCommitOnContentLength() {
        return sink != null && autoCommitOnContentLength;
    }

    /** 是否已通过首次 flush 发出响应头（进入流式响应）。 */
    boolean isStreamingStarted() {
        return streamingStarted;
    }

    @Override
    public HttpResponseMessage message() {
        return message;
    }

    /** 响应 trailer 字段来源（Servlet 4.0；2026-12-26 第三轮 E）：存到 {@link HttpResponseMessage} 供写回器读取。 */
    @Override
    public void setTrailerFields(Supplier<Map<String, String>> supplier) {
        message.trailerFieldsSupplier(supplier);
    }

    @Override
    public OutputStream output() {
        return out;
    }

    @Override
    public void flush() {
        if (sink == null || streamingFinished) {
            return; // HTTP/1.1：内存缓冲，无需动作（完整响应由连接器一次序列化写出）
        }
        if (!streamingStarted) {
            streamingStarted = true;
            sink.start(this); // 首次 flush：先发 HEADERS
        }
        sink.flush(takeOutput());
    }

    @Override
    public void finishStreaming() {
        if (sink == null || !streamingStarted || streamingFinished) {
            return;
        }
        streamingFinished = true;
        sink.finish(takeOutput());
    }

    private byte[] takeOutput() {
        if (out.size() == 0) {
            return EMPTY;
        }
        byte[] bytes = out.toByteArray();
        out.reset();
        return bytes;
    }

    /** 清空已写入的状态/头/体（错误回退用）。 */
    void reset() {
        message.reset();
        out.reset();
    }

    /** 有效响应体：优先 output() 写入的字节，否则取 message.body()。 */
    byte[] effectiveBody() {
        return out.size() > 0 ? out.toByteArray() : message.body();
    }

    byte[] outputBytes() {
        return out.toByteArray();
    }
}
