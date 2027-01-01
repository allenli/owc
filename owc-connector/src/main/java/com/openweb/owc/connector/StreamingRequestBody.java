package com.openweb.owc.connector;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;

import com.openweb.owc.http.RequestBodySource;

/**
 * 流式请求体（2026-12-26，OWC-DESIGN-012 §8）：HTTP/1.1 的 multipart 上传（固定 Content-Length，或
 * 2026-12-26 第三轮起 {@code Transfer-Encoding: chunked}——后者由连接器解码 chunked 帧后把解码出的
 * body 字节喂入同一队列，见 §8.12）。
 *
 * <p>生产者为 Poller 线程：把已从 socket 读到的 body 字节按块（≤ 16KB）<b>非阻塞</b>入队（{@link #offer}），
 * 队列有界（{@link #MAX_QUEUED_BYTES}）；队列满时连接器暂停 OP_READ（背压），消费者取走块后经
 * {@code onConsumed} 回调（Poller 事件）恢复读取。chunked 时入队的是<b>解码后</b>的 body 字节，
 * {@link #finish()} 在终止 chunk + trailers 之后由连接器调用。消费者为 Servlet 工作线程：经
 * {@link #read(ByteBuffer)} 阻塞读取，队列空且 body 未结束时 {@code wait}；{@link #finish()} 表示 EOF，
 * {@link #fail(Throwable)} 向读者抛 {@link IOException}（连接关闭 / 读取失败 / 请求提前结束）。</p>
 *
 * <p>线程安全：单生产者（Poller）+ 单消费者（工作线程），所有状态由本对象监视器保护。</p>
 */
final class StreamingRequestBody implements RequestBodySource {

    /** 队列中最多暂存的原始 body 字节（背压阈值；不含消费者当前正在读的块）。 */
    static final int MAX_QUEUED_BYTES = 256 * 1024;

    private final ArrayDeque<byte[]> queue = new ArrayDeque<>();
    private int queuedBytes;
    /** 消费者当前正在读取的块。 */
    private byte[] current;
    private int currentPos;
    private boolean finished;
    private IOException failure;
    private boolean closed;
    private long bytesRead;
    private Runnable onConsumed;

    /**
     * 生产者（Poller 线程）：尝试入队一块 body 字节；已结束/失败/关闭时不接收。
     * 永不阻塞。
     */
    synchronized boolean offer(byte[] chunk) {
        if (chunk == null || chunk.length == 0) {
            return true;
        }
        if (closed || finished || failure != null) {
            return false;
        }
        queue.addLast(chunk);
        queuedBytes += chunk.length;
        notifyAll();
        return true;
    }

    /** 生产者：body 已全部到达（消费者读完队列后得到 EOF）。 */
    synchronized void finish() {
        finished = true;
        notifyAll();
    }

    /** 任意线程：请求体异常（提前关闭 / 读取失败）；等待中的读者收到 {@link IOException}。幂等（保留首个异常）。 */
    synchronized void fail(Throwable error) {
        if (failure == null) {
            failure = error instanceof IOException io ? io
                    : new IOException(error == null ? "Streaming request body failed" : error.getMessage(), error);
        }
        notifyAll();
    }

    /**
     * 当前尚未被消费者取走的 body 字节数（队列 + 消费者正在读取的块；2026-12-26 HTTP/2 流式请求体
     * 用于按「已消费字节」归还流级窗口，实现背压）。已结束/失败后消费者排空时归零。
     */
    synchronized long bufferedBytes() {
        long n = queuedBytes;
        if (current != null) {
            n += current.length - currentPos;
        }
        return n;
    }

    /** 当前队列剩余可接收字节数（Poller 据此决定读多少 / 何时暂停 OP_READ）；不可接收时返回 0。 */
    synchronized int availableCapacity() {
        if (closed || finished || failure != null) {
            return 0;
        }
        return Math.max(0, MAX_QUEUED_BYTES - queuedBytes);
    }

    /** 消费者取走块后回调（由连接器设置为「投递 Poller 恢复读取事件」）；可在持锁时调用（回调必须轻量）。 */
    synchronized void setConsumerWakeup(Runnable wakeup) {
        this.onConsumed = wakeup;
    }

    private void notifyConsumed() {
        Runnable wakeup = onConsumed;
        if (wakeup != null) {
            try {
                wakeup.run();
            } catch (RuntimeException ignored) {
                // 唤醒失败不影响消费；消费者下次取块仍会触发
            }
        }
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
        if (dst == null || !dst.hasRemaining()) {
            return 0;
        }
        synchronized (this) {
            while (true) {
                if (current != null) {
                    int n = Math.min(dst.remaining(), current.length - currentPos);
                    dst.put(current, currentPos, n);
                    currentPos += n;
                    bytesRead += n;
                    if (currentPos >= current.length) {
                        current = null;
                        currentPos = 0;
                    }
                    return n;
                }
                byte[] next = queue.pollFirst();
                if (next != null) {
                    queuedBytes -= next.length;
                    current = next;
                    currentPos = 0;
                    notifyConsumed(); // 队列腾出空间 → 恢复 Poller 读取（若有背压）
                    continue;
                }
                if (failure != null) {
                    throw failure;
                }
                if (finished || closed) {
                    return -1;
                }
                try {
                    wait(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while reading streaming request body", e);
                }
            }
        }
    }

    @Override
    public boolean isFinished() {
        synchronized (this) {
            return (finished || closed) && queue.isEmpty() && current == null;
        }
    }

    @Override
    public synchronized int availableBytes() {
        return queuedBytes + (current != null ? current.length - currentPos : 0);
    }

    /**
     * R4（2026-12-27）：等待数据可读 / EOF / 失败（带超时）；不消费数据。
     * 供 Servlet {@code ReadListener} 事件驱动：数据一到即回调 {@code onDataAvailable}，
     * 读完一批后等下一批，避免「一次回调阻塞等完整 body」。
     */
    @Override
    public synchronized boolean awaitReadable(long timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        while (true) {
            if (failure != null) {
                throw failure;
            }
            if (availableBytes() > 0 || finished || closed) {
                return true;
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                return false;
            }
            try {
                wait(Math.min(remaining, 200L));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for streaming request body data", e);
            }
        }
    }

    @Override
    public long bytesRead() {
        synchronized (this) {
            return bytesRead;
        }
    }

    /** 消费者/适配器关闭：读者立即得到 EOF（幂等）。 */
    @Override
    public void close() {
        synchronized (this) {
            closed = true;
            notifyAll();
        }
    }
}
