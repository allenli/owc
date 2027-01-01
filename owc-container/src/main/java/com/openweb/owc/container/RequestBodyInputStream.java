package com.openweb.owc.container;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;

import com.openweb.owc.http.RequestBodySource;
import com.openweb.owc.servlet.ReadinessAwareInputStream;

/**
 * 流式请求体 {@link InputStream} 适配（2026-12-26，OWC-DESIGN-012 §8）。
 *
 * <p>把连接器 {@link RequestBodySource}（HTTP/1.1 流式 multipart 的带背压增量源）包成
 * Servlet 侧可用的阻塞 {@link InputStream}：不预读、不整包缓冲；{@code read(...)} 阻塞直到有数据 /
 * EOF / 连接错误。由 {@code ContainerAdapter} 注入 {@code RequestData.streamingBody(...)}。</p>
 */
final class RequestBodyInputStream extends InputStream implements ReadinessAwareInputStream {

    private final RequestBodySource source;
    private final ByteBuffer single = ByteBuffer.allocate(1);

    RequestBodyInputStream(RequestBodySource source) {
        this.source = source;
    }

    @Override
    public int read() throws IOException {
        single.clear();
        int n = source.read(single);
        if (n < 0) {
            return -1;
        }
        single.flip();
        return single.get() & 0xFF;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (b == null) {
            throw new NullPointerException("buffer is null");
        }
        if (off < 0 || len < 0 || off + len > b.length) {
            throw new IndexOutOfBoundsException();
        }
        if (len == 0) {
            return 0;
        }
        int n = source.read(ByteBuffer.wrap(b, off, len));
        if (n < 0) {
            return -1;
        }
        return n == 0 ? -1 : n;
    }

    @Override
    public int available() {
        return source.availableBytes();
    }

    @Override
    public int availableBytes() {
        return source.availableBytes();
    }

    @Override
    public boolean awaitReadable(long timeoutMs) throws IOException {
        return source.awaitReadable(timeoutMs);
    }

    @Override
    public boolean endOfStream() {
        return source.isFinished();
    }

    @Override
    public void close() throws IOException {
        source.close();
    }
}
