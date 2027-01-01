package com.openweb.owc.network;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.SSLEngine;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.core.exception.OwcException;
import com.openweb.owc.core.lifecycle.LifecycleBase;
import com.openweb.owc.core.lifecycle.LifecycleException;

/**
 * NIO 传输层实现：阻塞 accept 线程 + N 个 Selector Poller 线程。
 *
 * <p>线程模型：Acceptor 线程只负责 accept 与注册；读写事件由 Poller 线程回调
 * {@link TransportListener}；回调必须非阻塞（业务计算投递给连接器的 Worker 池）。</p>
 */
public final class NioTransport extends LifecycleBase implements Transport {

    private static final Logger LOG = LoggerFactory.getLogger(NioTransport.class);

    private final TransportConfig config;
    private final ConnectionCounter connectionCounter;
    private final DefaultByteBufferPool bufferPool = new DefaultByteBufferPool();
    private final ConcurrentHashMap<Long, NioChannel> channels = new ConcurrentHashMap<>();
    private final AtomicLong idSequence = new AtomicLong();
    private final AtomicInteger roundRobin = new AtomicInteger();
    private final AtomicBoolean accepting = new AtomicBoolean(false);

    private volatile TransportListener listener;
    private volatile ServerSocketChannel serverChannel;
    private volatile Poller[] pollers = new Poller[0];
    private volatile Thread acceptorThread;
    private volatile int localPort = -1;

    public NioTransport(TransportConfig config) {
        this.config = config;
        this.connectionCounter = new ConnectionCounter(config.maxConnections());
    }

    @Override
    public TransportConfig config() {
        return config;
    }

    @Override
    public void setListener(TransportListener listener) {
        this.listener = listener;
    }

    TransportListener listener() {
        return listener;
    }

    @Override
    protected String componentName() {
        return "NioTransport";
    }

    @Override
    protected void initInternal() throws OwcException {
        if (listener == null) {
            throw new LifecycleException("TransportListener must be set before init()");
        }
        try {
            ServerSocketChannel server = ServerSocketChannel.open();
            server.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            server.bind(new InetSocketAddress(config.bindHost(), config.port()), config.backlog());
            this.serverChannel = server;
            this.localPort = server.socket().getLocalPort();
            this.pollers = new Poller[config.pollerThreads()];
            for (int i = 0; i < pollers.length; i++) {
                pollers[i] = new Poller(this);
            }
        } catch (IOException e) {
            throw new LifecycleException("Failed to bind transport on " + config.bindHost() + ":"
                    + config.port() + ": " + e.getMessage(), e);
        }
    }

    @Override
    protected void startInternal() throws OwcException {
        for (Poller poller : pollers) {
            poller.start();
        }
        accepting.set(true);
        Thread t = new Thread(this::acceptLoop, "owc-acceptor");
        t.setDaemon(true);
        t.start();
        acceptorThread = t;
        LOG.info("NIO transport listening on {}:{} (pollerThreads={}, maxConnections={}, tls={})",
                config.bindHost(), localPort, pollers.length, config.maxConnections(), config.tls());
    }

    @Override
    protected void stopInternal() throws OwcException {
        stopAccepting();
        Thread t = acceptorThread;
        if (t != null) {
            try {
                t.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        // 关闭所有剩余连接（直接清理，避免依赖 Poller 事件队列）
        List<NioChannel> snapshot = new ArrayList<>(channels.values());
        for (NioChannel channel : snapshot) {
            channel.markClosing();
            channel.closeSocketOnly();
            onChannelClosed(channel, null);
        }
        channels.clear();
        for (Poller poller : pollers) {
            poller.stop();
        }
        LOG.info("NIO transport stopped");
    }

    @Override
    protected void destroyInternal() throws OwcException {
        try {
            if (serverChannel != null && serverChannel.isOpen()) {
                serverChannel.close();
            }
        } catch (IOException ignored) {
            // 已关闭
        }
    }

    private void acceptLoop() {
        while (accepting.get()) {
            SocketChannel socket;
            try {
                socket = serverChannel.accept();
            } catch (ClosedChannelException e) {
                break;
            } catch (IOException e) {
                if (accepting.get()) {
                    LOG.warn("accept() failed: {}", e.getMessage());
                }
                continue;
            }
            if (socket == null) {
                continue;
            }
            boolean acquired = false;
            try {
                socket.configureBlocking(false);
                socket.setOption(StandardSocketOptions.TCP_NODELAY, true);
                socket.setOption(StandardSocketOptions.SO_KEEPALIVE, true);

                if (!connectionCounter.tryAcquire()) {
                    connectionCounter.recordRejected();
                    socket.close();
                    continue;
                }
                acquired = true;

                SSLEngine tlsEngine = config.sslEngineFactory() == null
                        ? null : config.sslEngineFactory().get();
                NioChannel channel = new NioChannel(idSequence.incrementAndGet(), socket, tlsEngine);
                Poller poller = pollers[Math.floorMod(roundRobin.getAndIncrement(), pollers.length)];
                channel.poller(poller);
                channels.put(channel.id(), channel);
                try {
                    listener.onAccept(channel);
                } catch (Throwable t) {
                    LOG.error("onAccept failed: {}", t.getMessage(), t);
                    channels.remove(channel.id());
                    connectionCounter.release();
                    acquired = false;
                    channel.markClosing();
                    channel.closeSocketOnly();
                    continue;
                }
                poller.register(channel, java.nio.channels.SelectionKey.OP_READ);
            } catch (Throwable t) {
                LOG.warn("Failed to initialize accepted connection: {}", t.getMessage());
                if (acquired) {
                    connectionCounter.release();
                }
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // 忽略关闭失败
                }
            }
        }
    }

    @Override
    public void stopAccepting() {
        if (accepting.compareAndSet(true, false)) {
            ServerSocketChannel server = serverChannel;
            if (server != null) {
                try {
                    server.close();
                } catch (IOException ignored) {
                    // 已关闭
                }
            }
        }
    }

    @Override
    public int activeConnections() {
        return connectionCounter.active();
    }

    @Override
    public int localPort() {
        return localPort;
    }

    @Override
    public ByteBufferPool bufferPool() {
        return bufferPool;
    }

    @Override
    public ConnectionCounter connectionCounter() {
        return connectionCounter;
    }

    @Override
    public void closeChannel(Channel channel, Throwable cause) {
        if (channel instanceof NioChannel nioChannel) {
            Poller poller = nioChannel.poller();
            if (poller != null) {
                poller.close(nioChannel, cause);
            } else {
                nioChannel.markClosing();
                nioChannel.closeSocketOnly();
                onChannelClosed(nioChannel, cause);
            }
        } else {
            channel.close();
        }
    }

    /**
     * 由 Poller 调用（或 stop 路径直接调用）：计数释放 + 通知监听器。
     *
     * <p>2026-12-26 R8 F-07：{@code stopInternal} 的快照直关路径与 Poller 已入队的 {@code doClose} 事件可能
     * 并发/先后到达。{@code channels.remove} 只能成功一次，因此把计数释放与 {@code listener.onClose}
     * 都放进同一守卫：只有「从 channels 移除成功」的那一次调用才通知监听器，保证
     * {@link TransportListener#onClose} 每 channel 至多一次（不再出现 stop 直关 + queued doClose 各通知一次）。
     * 后到者直接返回（socket 已关 / key 取消由各自路径幂等处理）。</p>
     */
    void onChannelClosed(NioChannel channel, Throwable cause) {
        if (channels.remove(channel.id()) == null) {
            return; // 已被 stop 快照路径或另一次 doClose 通知过：不重复释放计数、不重复 onClose
        }
        connectionCounter.release();
        try {
            listener.onClose(channel, cause);
        } catch (Throwable t) {
            LOG.error("onClose handler failed: {}", t.getMessage(), t);
        }
    }
}
