package com.openweb.owc.servlet;

import java.io.IOException;
import java.io.InputStream;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;

/**
 * 请求体输入流（Phase 4：基于有界缓冲 body 的阻塞式读取）；2026-12-25 追加 {@link ReadListener} 非阻塞语义。
 *
 * <p><b>非阻塞 IO 语义（2026-12-25）</b>：OWC 在 HTTP 解析阶段已把请求体完整缓冲（≤ {@code limits.maxRequestBodySize}，
 * 默认 10 MiB），因此 {@link #setReadListener(ReadListener)} 以「数据已就绪」事件方式实现：</p>
 * <ul>
 *   <li>调用前必须已 {@code startAsync()}（否则 {@code IllegalStateException}）；listener 为 null →
 *       {@code IllegalArgumentException}；重复设置 → {@code IllegalStateException}；</li>
 *   <li>{@code isReady()} 恒为 true；容器在异步线程（{@code AsyncContext.start}）回调 {@code onDataAvailable()}，
 *       应用通过 {@code isReady()} / {@code read(...)} 消费；若一次回调未读完会在有进展时再次回调；</li>
 *   <li>读完（{@code isFinished()}）→ 回调 {@code onAllDataRead()}；回调抛错 → {@code onError(Throwable)}；</li>
 *   <li>不是 socket 级背压的流式非阻塞 IO（请求体已全量入内存，受 maxRequestBodySize 限制）。</li>
 * </ul>
 *
 * <p><b>流式请求体（2026-12-26，OWC-DESIGN-012 §8）</b>：HTTP/1.1 固定 Content-Length 的
 * {@code multipart/form-data} 请求可走连接器流式请求体；此时用 {@link InputStream} 构造，本类直接
 * 从流读取（阻塞式，数据由连接器边到边喂入）。{@link #isReady()} 仍为 true；{@code ReadListener}
 * 语义在流式模式下退化为「在异步线程阻塞读取」（不作为 socket 级非阻塞 IO 承诺）。</p>
 */
final class ServletInputStreamImpl extends ServletInputStream {

    private final RequestImpl request;
    /** 全量缓冲模式：请求体字节（流式模式为 null）。 */
    private final byte[] body;
    /** 流式模式：请求体流（全量缓冲模式为 null）。 */
    private final InputStream source;
    /** R4：流式模式且 source 可感知就绪 → 事件驱动 ReadListener（isReady 不阻塞、按批 onDataAvailable）。 */
    private final ReadinessAwareInputStream readiness;
    private int position;
    private boolean sourceFinished;

    private ReadListener readListener;
    private boolean allDataReadNotified;

    ServletInputStreamImpl(RequestImpl request, byte[] body) {
        this.request = request;
        this.body = body == null ? new byte[0] : body;
        this.source = null;
        this.readiness = null;
    }

    /** 流式模式：直接消费连接器请求体流（2026-12-26）。 */
    ServletInputStreamImpl(RequestImpl request, InputStream source) {
        this.request = request;
        this.body = null;
        this.source = source;
        this.readiness = source instanceof ReadinessAwareInputStream r ? r : null;
    }

    @Override
    public int read() throws IOException {
        if (source != null) {
            int b = source.read();
            if (b < 0) {
                sourceFinished = true;
            } else {
                position++;
            }
            return b;
        }
        if (position >= body.length) {
            return -1;
        }
        return body[position++] & 0xFF;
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
        if (source != null) {
            int n = source.read(b, off, len);
            if (n < 0) {
                sourceFinished = true;
            } else {
                position += n;
            }
            return n;
        }
        if (position >= body.length) {
            return -1;
        }
        int n = Math.min(len, body.length - position);
        System.arraycopy(body, position, b, off, n);
        position += n;
        return n;
    }

    @Override
    public int available() throws IOException {
        if (source != null) {
            // R4：流式请求体可感知就绪时报告当前可无阻塞读取的字节数（ReadListener 的 isReady 依赖它）。
            return readiness != null ? readiness.availableBytes() : 0;
        }
        return body.length - position;
    }

    @Override
    public boolean isFinished() {
        if (source != null) {
            return sourceFinished;
        }
        return position >= body.length;
    }

    @Override
    public boolean isReady() {
        if (source == null || readiness == null) {
            return true; // 全量缓冲 / 不可感知就绪的流式源：沿用既有语义（数据已就绪）
        }
        // R4：流式请求体 —— 仅当有可读字节或已到 EOF 时 isReady 为 true（无数据时不阻塞等待）。
        return sourceFinished || readiness.availableBytes() > 0 || readiness.endOfStream();
    }

    @Override
    public void setReadListener(ReadListener readListener) {
        if (readListener == null) {
            // Servlet 6.0 ServletInputStream#setReadListener：readListener 为 null → NullPointerException。
            throw new NullPointerException("readListener is null");
        }
        if (this.readListener != null) {
            throw new IllegalStateException("ReadListener already set");
        }
        if (request == null || !request.isAsyncStarted()) {
            throw new IllegalStateException("Non-blocking IO requires async mode: call startAsync() first");
        }
        this.readListener = readListener;
        final AsyncContext ctx = request.getAsyncContext();
        ctx.start(this::dispatchRead);
    }

    /** 异步线程：在数据已就绪时回调 onDataAvailable →（读完）onAllDataRead；异常 → onError。 */
    private void dispatchRead() {
        ReadListener listener = readListener;
        if (listener == null) {
            return;
        }
        if (readiness != null && source != null) {
            dispatchStreamingRead(listener);
            return;
        }
        try {
            for (int guard = 0; guard < 100_000; guard++) {
                int before = position;
                listener.onDataAvailable();
                if (isFinished()) {
                    if (!allDataReadNotified) {
                        allDataReadNotified = true;
                        listener.onAllDataRead();
                    }
                    return;
                }
                if (position == before) {
                    // 应用本次回调未消费数据 → 不再重复回调（等待应用自行 isReady()/read()）
                    return;
                }
            }
        } catch (Throwable t) {
            try {
                listener.onError(t);
            } catch (Throwable ignored) {
                // onError 再抛错：忽略（async 超时/完成仍由容器兜底）
            }
        }
    }

    /**
     * R4（2026-12-27）：流式请求体的就绪事件驱动回调。
     *
     * <p>与全量缓冲路径不同：不把「一次 onDataAvailable 读完整个 body」作为前提，而是等连接器喂入下一批
     * 数据（{@link ReadinessAwareInputStream#awaitReadable}）后才再次回调；应用在回调内用
     * {@code isReady()/read(...)} 消费当前就绪的字节。当 {@code isReady()} 因无数据变为 false 时回调返回，
     * 容器等待下一批；全部到达且消费完 → {@code onAllDataRead()}；失败/连接关闭 → {@code onError}。</p>
     */
    private void dispatchStreamingRead(ReadListener listener) {
        try {
            while (true) {
                if (sourceFinished) {
                    if (!allDataReadNotified) {
                        allDataReadNotified = true;
                        listener.onAllDataRead();
                    }
                    return;
                }
                boolean ready = readiness.availableBytes() > 0 || readiness.endOfStream();
                if (!ready) {
                    ready = readiness.awaitReadable(200L);
                }
                if (!ready) {
                    continue; // 超时：继续等待（连接关闭/失败由 awaitReadable 抛 IOException）
                }
                if (readiness.availableBytes() <= 0 && readiness.endOfStream()) {
                    sourceFinished = true;
                    if (!allDataReadNotified) {
                        allDataReadNotified = true;
                        listener.onAllDataRead();
                    }
                    return;
                }
                int before = position;
                listener.onDataAvailable();
                if (sourceFinished) {
                    if (!allDataReadNotified) {
                        allDataReadNotified = true;
                        listener.onAllDataRead();
                    }
                    return;
                }
                if (readiness.availableBytes() <= 0 && readiness.endOfStream()) {
                    sourceFinished = true;
                    if (!allDataReadNotified) {
                        allDataReadNotified = true;
                        listener.onAllDataRead();
                    }
                    return;
                }
                if (position == before) {
                    // 应用本次回调未消费任何字节：不再重复回调（等待应用自行 isReady()/read()）
                    return;
                }
            }
        } catch (Throwable t) {
            try {
                listener.onError(t);
            } catch (Throwable ignored) {
                // onError 再抛错：忽略（async 超时/完成仍由容器兜底）
            }
        }
    }
}
