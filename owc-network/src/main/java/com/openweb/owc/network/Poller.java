package com.openweb.owc.network;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.Iterator;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Selector 事件循环（每个 Poller 一线程）。
 *
 * <p>线程模型：所有注册/interestOps/关闭事件统一进入队列，由 Poller 线程串行执行，
 * 规避 Selector 并发注册竞态（注册前 wakeup）。</p>
 */
public final class Poller implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(Poller.class);
    private static final AtomicInteger SEQ = new AtomicInteger(1);

    private final int index;
    private final NioTransport transport;
    private final Selector selector;
    private final ConcurrentLinkedQueue<Runnable> events = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Thread thread;

    Poller(NioTransport transport) throws IOException {
        this.transport = transport;
        this.selector = Selector.open();
        this.index = SEQ.getAndIncrement();
    }

    public void start() {
        if (running.compareAndSet(false, true)) {
            thread = new Thread(this, "owc-poller-" + index);
            thread.setDaemon(true);
            thread.start();
        }
    }

    public void stop() {
        running.set(false);
        selector.wakeup();
        Thread t = thread;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        try {
            selector.close();
        } catch (IOException ignored) {
            // selector 已关闭
        }
    }

    public void register(NioChannel channel, int ops) {
        events.add(() -> {
            try {
                SelectionKey key = channel.socket().register(selector, ops, channel);
                channel.selectionKey(key);
            } catch (ClosedChannelException e) {
                transport.closeChannel(channel, e);
            } catch (Throwable t) {
                LOG.debug("register failed for {}: {}", channel, t.toString());
                transport.closeChannel(channel, t);
            }
        });
        wakeIfNotPoller();
    }

    public void interestOps(NioChannel channel, int ops) {
        events.add(() -> {
            SelectionKey key = channel.selectionKey();
            if (key != null && key.isValid()) {
                key.interestOps(ops);
            }
        });
        wakeIfNotPoller();
    }

    /** 投递一个在 Poller 线程执行的事件（如 worker 线程的响应就绪通知）。 */
    public void addEvent(Runnable event) {
        events.add(event);
        wakeIfNotPoller();
    }

    /** 当前线程是否为本 Poller 的事件循环线程（用于 Poller 线程内直接冲刷已入队输出）。 */
    public boolean isPollerThread() {
        return Thread.currentThread() == thread;
    }

    /**
     * 2026-12-26 性能优化（T2-2）：Poller 线程内投递的事件不再额外 {@code selector.wakeup()}——
     * {@link #run()} 在每次 select 之前先排空事件队列（含 Poller 线程在处理就绪事件期间新入队的事件），
     * 故无需唤醒；跨线程仍照常 wakeup。事件仍全部入队、由 Poller 线程串行执行（不变量不变）。
     */
    private void wakeIfNotPoller() {
        if (Thread.currentThread() != thread) {
            wakeup();
        }
    }

    public void wakeup() {
        selector.wakeup();
    }

    /** 请求关闭 channel（线程安全、幂等）：关闭 + 取消 key + 通知 TransportListener.onClose。 */
    public void close(NioChannel channel, Throwable cause) {
        if (channel.markClosing()) {
            events.add(() -> doClose(channel, cause));
            wakeIfNotPoller();
        }
    }

    private void doClose(NioChannel channel, Throwable cause) {
        // R8 F-07：即使直接来自 run() 的异常兜底路径（未经 close()），也先置 closing 旗标；
        // 是否真正通知 onClose 由 transport.onChannelClosed 的 channels.remove 守卫决定（至多一次）。
        channel.markClosing();
        SelectionKey key = channel.selectionKey();
        if (key != null) {
            key.cancel();
        }
        channel.closeSocketOnly();
        transport.onChannelClosed(channel, cause);
    }

    @Override
    public void run() {
        while (running.get()) {
            try {
                // 2026-12-26 性能优化（T2-2）：先排空事件再 select（Poller 线程内入队的事件不 wakeup）。
                drainEvents();
                if (!running.get()) {
                    break;
                }
                if (!events.isEmpty()) {
                    // 单次 drainEvents 的 10k 上限后仍有事件（Poller 线程内入队的事件没有 wakeup）→ 不能阻塞 select：
                    // selectNow() 立即返回（有就绪 I/O 仍处理，避免事件洪泛饿死 I/O；无就绪则下一轮继续排空）。
                    selector.selectNow();
                } else {
                    selector.select(500);
                }
                drainEvents();
                if (!running.get()) {
                    break;
                }
                Iterator<SelectionKey> it = selector.selectedKeys().iterator();
                while (it.hasNext()) {
                    SelectionKey key = it.next();
                    it.remove();
                    if (!key.isValid()) {
                        continue;
                    }
                    NioChannel channel = (NioChannel) key.attachment();
                    if (channel == null || !channel.isOpen()) {
                        continue;
                    }
                    try {
                        if (key.isReadable()) {
                            channel.touch();
                            transport.listener().onReadable(channel);
                        }
                        if (key.isValid() && key.isWritable()) {
                            channel.touch();
                            transport.listener().onWritable(channel);
                        }
                    } catch (Throwable t) {
                        LOG.debug("I/O handler failed for {}: {}", channel, t.toString());
                        doClose(channel, t);
                    }
                }
            } catch (ClosedSelectorException e) {
                break;
            } catch (Throwable t) {
                if (running.get()) {
                    LOG.error("Poller loop error: {}", t.getMessage(), t);
                }
            }
        }
    }

    private void drainEvents() {
        Runnable event;
        int processed = 0;
        while ((event = events.poll()) != null) {
            try {
                event.run();
            } catch (Throwable t) {
                LOG.error("Poller event failed: {}", t.getMessage(), t);
            }
            if (++processed >= 10_000) {
                break;
            }
        }
    }
}
