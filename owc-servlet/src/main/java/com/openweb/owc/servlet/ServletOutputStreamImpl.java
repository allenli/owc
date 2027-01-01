package com.openweb.owc.servlet;

import java.io.IOException;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;

/**
 * 响应输出流：写入 ResponseImpl 的缓冲；（2026-12-25 追加）{@link WriteListener} 非阻塞语义。
 *
 * <p>OWC 的响应体在容器内缓冲（{@code ResponseImpl} 的 ByteArrayOutputStream，最终由适配器整体写出）。
 * 因此 {@link #setWriteListener(WriteListener)} 以「可写」事件实现：</p>
 * <ul>
 *   <li>调用前必须已 {@code startAsync()}（否则 {@code IllegalStateException}）；listener 为 null →
 *       {@code IllegalArgumentException}；重复设置 → {@code IllegalStateException}；</li>
 *   <li>{@code isReady()} 恒为 true；容器在异步线程回调 {@code onWritePossible()}，应用可在
 *       {@code while (isReady()) ...} 内写完并 {@code AsyncContext.complete()}；回调抛错 → {@code onError(Throwable)}；</li>
 *   <li>不是按 socket 发送缓冲的背压式非阻塞写（写满内存缓冲即成功；超大数据集流式输出未支持）。</li>
 * </ul>
 */
final class ServletOutputStreamImpl extends ServletOutputStream {

    private final ResponseImpl response;
    private final int generation;
    private WriteListener writeListener;

    ServletOutputStreamImpl(ResponseImpl response) {
        this.response = response;
        this.generation = response.bodyGeneration();
    }

    @Override
    public void write(int b) throws IOException {
        if (generation != response.bodyGeneration()) {
            return; // reset/sendError/sendRedirect 后旧 OutputStream 的写入丢弃
        }
        response.writeBodyByte(b);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        if (generation != response.bodyGeneration()) {
            return;
        }
        response.writeBody(b, off, len);
    }

    /**
     * 2026-12-26：{@code flush()} 提交响应并增量发送已写字节（HTTP/2 应用层流式响应；
     * HTTP/1.1 仍为内存缓冲，仅置 committed，不改变既有语义）。
     */
    @Override
    public void flush() {
        if (generation != response.bodyGeneration()) {
            return;
        }
        response.flushBuffer();
    }

    @Override
    public boolean isReady() {
        return true;
    }

    @Override
    public void setWriteListener(WriteListener writeListener) {
        if (writeListener == null) {
            throw new NullPointerException("writeListener is null");
        }
        if (this.writeListener != null) {
            throw new IllegalStateException("WriteListener already set");
        }
        RequestImpl request = response.request();
        if (request == null || !request.isAsyncStarted()) {
            throw new IllegalStateException("Non-blocking IO requires async mode: call startAsync() first");
        }
        this.writeListener = writeListener;
        final AsyncContext ctx = request.getAsyncContext();
        ctx.start(this::dispatchWrite);
    }

    /** 异步线程：可写时回调 onWritePossible；异常 → onError。 */
    private void dispatchWrite() {
        WriteListener listener = writeListener;
        if (listener == null) {
            return;
        }
        try {
            listener.onWritePossible();
        } catch (Throwable t) {
            try {
                listener.onError(t);
            } catch (Throwable ignored) {
                // onError 再抛错：忽略（async 超时/完成仍由容器兜底）
            }
        }
    }
}
