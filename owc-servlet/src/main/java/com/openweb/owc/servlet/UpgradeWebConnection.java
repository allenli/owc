package com.openweb.owc.servlet;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.WebConnection;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link WebConnection} 实现：把连接器回调的原始字节暴露为
 * {@link ServletInputStream} / {@link ServletOutputStream}，供 {@code HttpUpgradeHandler}
 * 在 {@code init(WebConnection)} 之后读写升级后的连接。
 *
 * <p>读：连接器线程（Poller）经 {@link #onData} 投递字节块；应用线程阻塞在 {@code read()}
 * 直到有数据或连接关闭（EOF）。写：直接经 {@link ServletUpgradeSupport.Connection}
 * 排队到连接器 Poller 线程串行写出。</p>
 *
 * <p><b>非阻塞 IO（P2-9，Servlet 6.0）</b>：{@link #getInputStream()} 的
 * {@link ServletInputStream#setReadListener(ReadListener)} 与 {@link #getOutputStream()} 的
 * {@link ServletOutputStream#setWriteListener(WriteListener)} 支持就绪事件回调：</p>
 * <ul>
 *   <li>校验语义与 {@link ServletInputStreamImpl}/{@link ServletOutputStreamImpl} 一致：listener 为
 *       null → {@link IllegalArgumentException}；重复设置 → {@link IllegalStateException}；调用前必须
 *       已 {@code startAsync()}（否则 {@link IllegalStateException}）；</li>
 *   <li><b>读</b>：Poller 线程只把字节入队并投递一个调度标记（不回调、不阻塞、不执行应用代码）；
 *       实际回调在 {@code AsyncContext.start(...)} 的 {@code owc-async-N} 线程执行：有缓冲数据时回调
 *       {@link ReadListener#onDataAvailable()}（本次回调有读取进展且仍有数据时可再次回调），数据读尽且
 *       连接 EOF 后回调 {@link ReadListener#onAllDataRead()}，回调抛错 → {@link ReadListener#onError(Throwable)}；
 *       同一时刻最多一个读回调在途（串行化），无数据时不空转；</li>
 *   <li><b>写</b>：写入经连接器写侧队列（不等待 socket 刷新），{@code isReady()} 恒为 true；设置后经
 *       {@code AsyncContext.start(...)} 回调 {@link WriteListener#onWritePossible()}（应用在
 *       {@code while (isReady())} 内写完并 {@code AsyncContext.complete()}），抛错 → {@link WriteListener#onError(Throwable)}；</li>
 *   <li>非阻塞读写仍需请求已 {@code startAsync()}，异步完成由应用调用 {@code AsyncContext.complete()}
 *       结束（升级请求的容器 Worker 线程按既有 async 语义等待完成；升级连接仍由 handler/连接器管理）；
 *       未设置 listener 时保持原有阻塞读写语义不变。</li>
 * </ul>
 *
 * <p>边界：不是 socket 级背压流式非阻塞 IO——读侧是「连接器投递 + 容器队列 + 就绪事件」模型，写侧是
 * 连接器内部排队（{@code Connection.write} 不等待发送缓冲可写）；连接关闭后不再回调（应用显式
 * {@code close()} 后亦然）。</p>
 */
final class UpgradeWebConnection implements WebConnection, ServletUpgradeSupport.Listener {

    private static final Logger LOG = LoggerFactory.getLogger(UpgradeWebConnection.class);
    /** R6 S-06：升级连接入站缓冲上限（系统属性；默认 4 MiB；<= 0 = 不限）。超限 → 丢弃缓冲、报错并关闭连接。 */
    static final String MAX_INBOUND_PROPERTY = "owc.upgrade.maxInboundBytes";
    static final long DEFAULT_MAX_INBOUND_BYTES = 4L * 1024 * 1024;

    private final Object lock = new Object();
    /** 所属请求（异步校验 + AsyncContext.start 回调线程）；由 RequestImpl.upgrade 注入。 */
    private final RequestImpl request;
    private final long maxInboundBytes;

    private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
    private int headOffset;
    private long queuedBytes;
    /** R6 S-06：入站超限后的读错误（非 null → 阻塞读抛 IOException / ReadListener.onError）。 */
    private volatile IOException readFailure;
    /** R7-CONN-02：入站溢出独立失败标记（不置 eof：溢出不是干净 EOF，绝不能触发 onAllDataRead）。 */
    private volatile boolean failed;
    /** 已交给应用读取的累计字节数（判断一次 onDataAvailable 是否有进展）。 */
    private long consumedBytes;
    private boolean eof;
    private boolean closed;
    private volatile ServletUpgradeSupport.Connection connection;

    private volatile ReadListener readListener;
    private volatile WriteListener writeListener;
    private volatile AsyncContext readAsyncContext;
    private volatile AsyncContext writeAsyncContext;
    /** 自上次调度以来发生了读事件（数据到达 / EOF / 设置 listener）→ 需要一次（或多次）读回调。 */
    private final AtomicBoolean pendingReadEvent = new AtomicBoolean();
    /** 是否已有一个读回调任务提交到 async 执行器（保证同一时刻最多一个读回调在途）。 */
    private final AtomicBoolean readDispatchScheduled = new AtomicBoolean();
    private final AtomicBoolean allDataReadNotified = new AtomicBoolean();
    /** 读回调已抛错并通知 onError → 不再触发后续读回调（规范：onError 之后不再回调）。 */
    private final AtomicBoolean readFailed = new AtomicBoolean();
    /** 是否已有一个写回调任务提交到 async 执行器。 */
    private final AtomicBoolean writeDispatchScheduled = new AtomicBoolean();

    UpgradeWebConnection(RequestImpl request) {
        this.request = request;
        this.maxInboundBytes = longProperty(MAX_INBOUND_PROPERTY, DEFAULT_MAX_INBOUND_BYTES);
    }

    /** 读取系统属性（long）；未设置/非法 → 默认值；<= 0 原样保留（= 禁用上限）。 */
    private static long longProperty(String name, long defaultValue) {
        try {
            String raw = System.getProperty(name);
            if (raw == null || raw.isBlank()) {
                return defaultValue;
            }
            return Long.parseLong(raw.trim());
        } catch (RuntimeException e) {
            return defaultValue;
        }
    }

    private final ServletInputStream input = new ServletInputStream() {
        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (b == null) {
                throw new NullPointerException();
            }
            if (off < 0 || len < 0 || len > b.length - off) {
                throw new IndexOutOfBoundsException();
            }
            if (len == 0) {
                return 0;
            }
            synchronized (lock) {
                while (chunks.isEmpty()) {
                    if (readFailure != null) {
                        throw readFailure;
                    }
                    if (eof || closed) {
                        return -1;
                    }
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted while reading upgraded connection", e);
                    }
                }
                byte[] head = chunks.peekFirst();
                int available = head.length - headOffset;
                int n = Math.min(len, available);
                System.arraycopy(head, headOffset, b, off, n);
                headOffset += n;
                queuedBytes -= n;
                consumedBytes += n;
                if (headOffset >= head.length) {
                    chunks.pollFirst();
                    headOffset = 0;
                }
                return n;
            }
        }

        @Override
        public int available() {
            synchronized (lock) {
                return (int) Math.min(Integer.MAX_VALUE, queuedBytes);
            }
        }

        @Override
        public boolean isFinished() {
            synchronized (lock) {
                return (eof || closed || failed || readFailure != null) && chunks.isEmpty();
            }
        }

        @Override
        public boolean isReady() {
            synchronized (lock) {
                return !chunks.isEmpty() || eof || closed || failed || readFailure != null;
            }
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            if (readListener == null) {
                // Servlet 6.0 ServletInputStream#setReadListener(null) → NullPointerException（TCK readlistener1）。
                throw new NullPointerException("readListener is null");
            }
            if (UpgradeWebConnection.this.readListener != null) {
                throw new IllegalStateException("ReadListener already set");
            }
            // Servlet 6.0 HTTP upgrade：升级连接天然处于异步 I/O 模式，ReadListener 无需显式 startAsync()
            // （TCK httpupgradehandler upgradeTest 在 HttpUpgradeHandler.init 里直接 setReadListener）。
            // 已 startAsync() 的升级仍用其 AsyncContext.start 调度；未 startAsync 的用 AsyncExecutor 调度。
            AsyncContext ctx = null;
            if (request != null && request.isAsyncStarted()) {
                ctx = request.getAsyncContext();
            } else if (request == null || !request.isUpgraded()) {
                throw new IllegalStateException("Non-blocking IO requires async mode: call startAsync() first");
            }
            UpgradeWebConnection.this.readAsyncContext = ctx;
            UpgradeWebConnection.this.readListener = readListener;
            // 已缓冲的数据 / 已 EOF 也要触发回调（设置 listener 之前到达的数据不能丢）
            pendingReadEvent.set(true);
            scheduleReadDispatch();
        }
    };

    private final ServletOutputStream output = new ServletOutputStream() {
        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (b == null) {
                throw new NullPointerException();
            }
            if (off < 0 || len < 0 || len > b.length - off) {
                throw new IndexOutOfBoundsException();
            }
            if (len == 0) {
                return;
            }
            ServletUpgradeSupport.Connection target = connection;
            if (target == null) {
                throw new IOException("Upgraded connection is not bound");
            }
            synchronized (lock) {
                if (closed) {
                    throw new IOException("Upgraded connection is closed");
                }
            }
            target.write(b, off, len);
        }

        @Override
        public void flush() {
            // 字节已交给连接器队列（由 Poller 线程串行写出），无需额外刷新
        }

        @Override
        public void close() throws IOException {
            UpgradeWebConnection.this.close();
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
            if (UpgradeWebConnection.this.writeListener != null) {
                throw new IllegalStateException("WriteListener already set");
            }
            AsyncContext ctx = null;
            if (request != null && request.isAsyncStarted()) {
                ctx = request.getAsyncContext();
            } else if (request == null || !request.isUpgraded()) {
                throw new IllegalStateException("Non-blocking IO requires async mode: call startAsync() first");
            }
            UpgradeWebConnection.this.writeAsyncContext = ctx;
            UpgradeWebConnection.this.writeListener = writeListener;
            scheduleWriteDispatch();
        }
    };

    /** 绑定接管后的连接写侧句柄（{@link RequestImpl#upgrade} 在 Handler.init 之前调用）。 */
    void bind(ServletUpgradeSupport.Connection connection) {
        this.connection = connection;
    }

    boolean isClosed() {
        synchronized (lock) {
            return closed;
        }
    }

    // ------------------------------------------------------------------
    // 非阻塞读调度（Poller 线程只入队 + 调度，不执行应用回调）
    // ------------------------------------------------------------------

    private void scheduleReadDispatch() {
        if (readListener == null || readFailed.get() || allDataReadNotified.get()) {
            return;
        }
        if (!readDispatchScheduled.compareAndSet(false, true)) {
            return; // 已有读回调在途；pendingReadEvent 会让它在结束时重新调度
        }
        AsyncContext ctx = readAsyncContext;
        try {
            if (ctx != null) {
                ctx.start(this::runReadDispatch);
            } else {
                // 升级连接未显式 startAsync：回调在全局有界 async 线程池执行（TCK upgradeTest）。
                AsyncExecutor.execute(this::runReadDispatch);
            }
        } catch (RuntimeException e) {
            // async 执行器饱和/关闭：不得把异常抛给 Poller 线程；保留 pending 事件，下次事件到达时重试
            readDispatchScheduled.set(false);
            LOG.warn("Upgrade ReadListener dispatch rejected: {}", e.toString());
            // R7-CONN-02：入站溢出后的 onError 调度被拒 → 补一次 onError（不得静默丢失错误），随后关闭连接。
            IOException failure = readFailure;
            ReadListener listener = readListener;
            if (failure != null && listener != null && !readFailed.get()) {
                readFailed.set(true);
                pendingReadEvent.set(false);
                try {
                    listener.onError(failure);
                } catch (Throwable ignored) {
                    // onError 再抛错：忽略
                }
                closeAfterReadFailure();
            }
        }
    }

    private void runReadDispatch() {
        // SR-7：未显式 startAsync 的升级连接直接在全局 owc-async 池执行；ReadListener 回调必须拿到
        // 本请求 webapp 的 ClassLoader（pool 线程 TCCL 为中性；startAsync 路径由 AsyncContextImpl.start 包装）。
        ClassLoader webappCl = request.servletContextImpl().getClassLoader();
        if (webappCl == null) {
            runReadDispatch0();
            return;
        }
        AsyncContextImpl.withWebappClassLoader(webappCl, this::runReadDispatch0);
    }

    private void runReadDispatch0() {
        pendingReadEvent.set(false);
        try {
            dispatchRead();
        } finally {
            readDispatchScheduled.set(false);
        }
        // 回调期间又有新数据/EOF 到达（当时 CAS 失败）：再调度一次
        if (pendingReadEvent.getAndSet(false)) {
            scheduleReadDispatch();
        }
    }

    /**
     * 在 async 线程串行执行读回调：有数据 → onDataAvailable（有进展且仍有数据可再次回调）；
     * 数据读尽且 EOF → onAllDataRead；异常 → onError。无数据且未 EOF → 直接返回（等待下一次事件）。
     */
    private void dispatchRead() {
        ReadListener listener = readListener;
        if (listener == null || readFailed.get()) {
            return;
        }
        try {
            IOException failure = readFailure;
            if (failure != null) {
                // R7-CONN-02：入站溢出 → 只回调 onError（绝不 onAllDataRead），回调返回后再关闭底层连接（destroy 不提前）。
                failReadAndClose(listener, failure);
                return;
            }
            for (int guard = 0; guard < 100_000; guard++) {
                boolean data = hasBufferedData();
                if (!data) {
                    if (readFailure != null) {
                        failReadAndClose(listener, readFailure);
                        return;
                    }
                    if (isInputFinished()) {
                        notifyAllDataRead(listener);
                    }
                    return;
                }
                long before = consumedBytesSnapshot();
                listener.onDataAvailable();
                // R7-CONN-02：回调期间入站积压溢出（failed/readFailure，不置 eof）→ 先 onError，不得当成干净 EOF。
                if (readFailure != null) {
                    failReadAndClose(listener, readFailure);
                    return;
                }
                if (isInputFinished()) {
                    notifyAllDataRead(listener);
                    return;
                }
                if (consumedBytesSnapshot() == before) {
                    // 应用本次回调未消费数据：不重复空转，等待下一次数据/EOF 事件
                    return;
                }
            }
        } catch (Throwable t) {
            readFailed.set(true);
            pendingReadEvent.set(false);
            try {
                listener.onError(t);
            } catch (Throwable ignored) {
                // onError 再抛错：忽略
            }
            if (readFailure != null) {
                closeAfterReadFailure();
            }
        }
    }

    /** R7-CONN-02：读失败终态——onError 至多一次，回调返回后再关闭底层连接（避免 destroy 早于回调返回）。 */
    private void failReadAndClose(ReadListener listener, IOException failure) {
        if (readFailed.compareAndSet(false, true)) {
            pendingReadEvent.set(false);
            try {
                listener.onError(failure);
            } catch (Throwable ignored) {
                // onError 再抛错：忽略
            }
        }
        closeAfterReadFailure();
    }

    /** 入站溢出/读失败后关闭底层连接（在回调结束后调用；幂等，由连接器保证）。 */
    private void closeAfterReadFailure() {
        ServletUpgradeSupport.Connection target = connection;
        if (target != null) {
            target.close();
        }
    }

    private void notifyAllDataRead(ReadListener listener) {
        if (readFailure != null || failed) {
            return; // R7-CONN-02：失败态不得触发 onAllDataRead
        }
        if (!allDataReadNotified.compareAndSet(false, true)) {
            return;
        }
        try {
            listener.onAllDataRead();
        } catch (Throwable t) {
            readFailed.set(true);
            try {
                listener.onError(t);
            } catch (Throwable ignored) {
                // onError 再抛错：忽略
            }
        }
    }

    private boolean hasBufferedData() {
        synchronized (lock) {
            return !chunks.isEmpty();
        }
    }

    private boolean isInputFinished() {
        synchronized (lock) {
            // R7-CONN-02：溢出（failed/readFailure）不是 EOF；不得据此判定「全部读完」→ notifyAllDataRead。
            return !failed && readFailure == null && (eof || closed) && chunks.isEmpty();
        }
    }

    private long consumedBytesSnapshot() {
        synchronized (lock) {
            return consumedBytes;
        }
    }

    // ------------------------------------------------------------------
    // 非阻塞写调度（写已交给连接器队列，isReady() 恒 true → 一次 onWritePossible）
    // ------------------------------------------------------------------

    private void scheduleWriteDispatch() {
        if (writeListener == null || !writeDispatchScheduled.compareAndSet(false, true)) {
            return;
        }
        AsyncContext ctx = writeAsyncContext;
        try {
            if (ctx != null) {
                ctx.start(this::runWriteDispatch);
            } else {
                AsyncExecutor.execute(this::runWriteDispatch);
            }
        } catch (RuntimeException e) {
            writeDispatchScheduled.set(false);
            LOG.warn("Upgrade WriteListener dispatch rejected: {}", e.toString());
        }
    }

    private void runWriteDispatch() {
        ClassLoader webappCl = request.servletContextImpl().getClassLoader();
        if (webappCl == null) {
            runWriteDispatch0();
            return;
        }
        AsyncContextImpl.withWebappClassLoader(webappCl, this::runWriteDispatch0);
    }

    private void runWriteDispatch0() {
        try {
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
                    // onError 再抛错：忽略
                }
            }
        } finally {
            writeDispatchScheduled.set(false);
        }
    }

    // ------------------------------------------------------------------
    // ServletUpgradeSupport.Listener（连接器线程回调）
    // ------------------------------------------------------------------

    @Override
    public void onData(byte[] data, int offset, int length) {
        if (data == null || length <= 0) {
            return;
        }
        byte[] copy = Arrays.copyOfRange(data, offset, offset + length);
        boolean listenerMode;
        boolean overflow = false;
        synchronized (lock) {
            if (closed || failed || readFailure != null) {
                return;
            }
            if (maxInboundBytes > 0 && queuedBytes + length > maxInboundBytes) {
                // R6 S-06（Major）：入站队列原先无界 → 不读/慢读的 handler + 客户端持续发送即可把整个 JVM 拖入 OOM。
                // 超限：丢弃已缓冲字节（立即释放）、记录读错误、关闭底层连接（不再继续缓冲/读）。
                chunks.clear();
                headOffset = 0;
                queuedBytes = 0;
                copy = null;
                readFailure = new IOException("Upgraded connection inbound buffer limit exceeded ("
                        + maxInboundBytes + " bytes)");
                // R7-CONN-02：溢出是失败态，不是干净 EOF（不置 eof/closed；由 failed/readFailure 表达）。
                failed = true;
                listenerMode = readListener != null;
                overflow = true;
                lock.notifyAll();
            } else {
                chunks.addLast(copy);
                queuedBytes += length;
                listenerMode = readListener != null;
                lock.notifyAll();
            }
        }
        if (overflow) {
            if (listenerMode) {
                pendingReadEvent.set(true);
                // R7-CONN-02：延后关闭到 async onError 回调返回后（dispatchRead → failReadAndClose），
                // 保证 ReadListener.onError 在 handler.destroy 之前被调用。
                scheduleReadDispatch();
            } else {
                ServletUpgradeSupport.Connection target = connection;
                if (target != null) {
                    target.close();
                }
            }
            return;
        }
        if (listenerMode) {
            pendingReadEvent.set(true);
            scheduleReadDispatch();
        }
    }

    @Override
    public void onClosed() {
        boolean listenerMode;
        synchronized (lock) {
            if (closed) {
                return;
            }
            eof = true;
            listenerMode = readListener != null;
            lock.notifyAll();
        }
        if (listenerMode) {
            pendingReadEvent.set(true);
            scheduleReadDispatch();
        }
    }

    // ------------------------------------------------------------------
    // WebConnection
    // ------------------------------------------------------------------

    @Override
    public ServletInputStream getInputStream() throws IOException {
        return input;
    }

    @Override
    public ServletOutputStream getOutputStream() throws IOException {
        return output;
    }

    @Override
    public void close() throws IOException {
        ServletUpgradeSupport.Connection target;
        synchronized (lock) {
            closed = true;
            eof = true;
            lock.notifyAll();
            target = connection;
        }
        // 应用显式关闭后不再回调 listener（避免 complete() 之后再触发 onAllDataRead/onError）
        readListener = null;
        writeListener = null;
        if (target != null) {
            target.close();
        }
    }
}
