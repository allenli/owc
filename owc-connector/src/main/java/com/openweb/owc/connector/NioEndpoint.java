package com.openweb.owc.connector;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.core.exception.OwcException;
import com.openweb.owc.core.lifecycle.LifecycleBase;
import com.openweb.owc.core.lifecycle.LifecycleException;
import com.openweb.owc.core.scheduler.Scheduler;
import com.openweb.owc.monitor.MetricNames;
import com.openweb.owc.monitor.MetricsRegistry;
import com.openweb.owc.network.Channel;
import com.openweb.owc.network.NioChannel;
import com.openweb.owc.network.NioTransport;
import com.openweb.owc.network.TransportConfig;
import com.openweb.owc.network.TransportListener;
import com.openweb.owc.security.TlsConfig;
import com.openweb.owc.security.TlsContextFactory;

/**
 * NIO HTTP 端点：组装 NIO 传输层 + 连接表 + Worker 池 + 超时清扫。
 *
 * <p>线程模型：Acceptor/Poller 线程处理 IO 与解析；请求处理投递到有界 Worker 池
 * （满载 → 503 且关闭连接）；超时清扫由 owc-core Scheduler 驱动。</p>
 */
public final class NioEndpoint extends LifecycleBase implements TransportListener {

    private static final Logger LOG = LoggerFactory.getLogger(NioEndpoint.class);
    private static final AtomicInteger WORKER_SEQ = new AtomicInteger(1);

    private final ConnectorConfig config;
    private final Scheduler scheduler;
    private volatile RequestAdapter adapter;
    private volatile MetricsRegistry metrics;
    private volatile java.util.List<UpgradeProtocol> upgradeProtocols = java.util.List.of();
    private volatile NioTransport transport;
    private volatile ThreadPoolExecutor workerPool;
    private volatile ScheduledFuture<?> sweeper;
    private final ConcurrentHashMap<Long, NioConnection> connections = new ConcurrentHashMap<>();
    /** 优雅关闭 drain：停止接受新连接，并拒绝已有连接上的新请求（503）。 */
    private volatile boolean draining;
    /** 在途请求数（已进入请求处理、含 async 等待与响应写回）；drain 等待其归零。 */
    private final AtomicInteger inFlight = new AtomicInteger();

    public NioEndpoint(ConnectorConfig config, Scheduler scheduler) {
        this.config = config;
        this.scheduler = scheduler;
    }

    public void setAdapter(RequestAdapter adapter) {
        this.adapter = adapter;
    }

    public RequestAdapter adapter() {
        return adapter;
    }

    /** 注入指标注册表（可选；null 表示不采集）。 */
    public void setMetrics(MetricsRegistry metrics) {
        this.metrics = metrics;
    }

    MetricsRegistry metrics() {
        return metrics;
    }

    /** 注册的 HTTP 协议升级处理器（WebSocket 等）；按顺序询问。 */
    public void setUpgradeProtocols(java.util.List<UpgradeProtocol> upgradeProtocols) {
        this.upgradeProtocols = upgradeProtocols == null ? java.util.List.of() : java.util.List.copyOf(upgradeProtocols);
    }

    java.util.List<UpgradeProtocol> upgradeProtocols() {
        return upgradeProtocols;
    }

    public ConnectorConfig config() {
        return config;
    }

    public NioTransport transport() {
        return transport;
    }

    public ThreadPoolExecutor workerPool() {
        return workerPool;
    }

    // ------------------------------------------------------------------
    // 优雅关闭 drain（2026-12-26）
    // ------------------------------------------------------------------

    /**
     * 进入 drain：停止 accept 新连接（关闭监听 socket；已建立连接保留），
     * 已有连接上的新请求由 {@link NioConnection} 返回 503 + {@code Connection: close}。
     * 幂等；由 OwcServer.stop() 在等待在途请求之前调用。
     */
    public void beginDrain() {
        if (draining) {
            return;
        }
        draining = true;
        NioTransport t = transport;
        if (t != null) {
            try {
                t.stopAccepting();
            } catch (Throwable e) {
                LOG.debug("stopAccepting during drain failed: {}", e.toString());
            }
        }
        LOG.info("endpoint draining: stopped accepting new connections (inFlight={})", inFlight.get());
    }

    public boolean isDraining() {
        return draining;
    }

    /** 当前在途请求数（含 async 等待与响应写回）；drain 等待其归零。 */
    public int inFlight() {
        return inFlight.get();
    }

    /**
     * 请求进入处理：in-flight +1；返回 true=可继续处理，false=服务器正在 draining
     * （调用方应回 503 + {@code Connection: close}）。无论返回值如何，调用方都必须且仅调用一次
     * {@link #exitRequest()} 配对（被拒绝的 503 也计入，使 drain 等待 503 写回完成）。
     */
    public boolean enterRequest() {
        inFlight.incrementAndGet();
        return !draining;
    }

    /** 请求处理结束（响应写完 / 连接关闭 / 升级接管 / 拒绝 503 写回）→ in-flight -1。 */
    public void exitRequest() {
        int n = inFlight.decrementAndGet();
        if (n < 0) {
            // 防御：理论上不应出现；修正为 0，避免 drain 永久误判
            inFlight.compareAndSet(n, 0);
            LOG.warn("inFlight underflow (exit without enter); reset to 0");
        }
    }

    @Override
    protected String componentName() {
        return "NioEndpoint";
    }

    @Override
    protected void initInternal() throws OwcException {
        if (adapter == null) {
            throw new LifecycleException("RequestAdapter must be set before NioEndpoint.init()");
        }
        TransportConfig.Builder transportBuilder = TransportConfig.builder()
                .bindHost(config.bindHost())
                .port(config.port())
                .backlog(config.backlog())
                .maxConnections(config.maxConnections())
                .pollerThreads(config.pollerThreads());
        if (config.tlsEnabled()) {
            try {
                TlsConfig tls = config.tls();
                SSLContext sslContext = new TlsContextFactory().create(tls, null);
                String[] protocols = tls.protocols().toArray(new String[0]);
                String[] ciphers = tls.cipherSuites().toArray(new String[0]);
                transportBuilder.sslEngineFactory(() -> {
                    SSLEngine engine = sslContext.createSSLEngine();
                    engine.setUseClientMode(false);
                    if (protocols.length > 0) {
                        engine.setEnabledProtocols(protocols);
                    }
                    if (ciphers.length > 0) {
                        engine.setEnabledCipherSuites(ciphers);
                    }
                    // ALPN：优先 HTTP/2（h2），回退 HTTP/1.1（OWC-DESIGN-013）
                    SSLParameters sslParameters = engine.getSSLParameters();
                    sslParameters.setApplicationProtocols(new String[] {"h2", "http/1.1"});
                    engine.setSSLParameters(sslParameters);
                    // mTLS（2026-12-25）：clientAuth=want|need → SSLEngine 请求/要求客户端证书
                    TlsContextFactory.applyClientAuth(engine, tls);
                    return engine;
                });
                LOG.info("TLS enabled for HTTP connector (protocols={})", tls.protocols());
            } catch (Exception e) {
                throw new LifecycleException("TLS initialization failed: " + e.getMessage(), e);
            }
        }
        TransportConfig transportConfig = transportBuilder.build();
        NioTransport t = new NioTransport(transportConfig);
        t.setListener(this);
        t.init();
        this.transport = t;

        int threads = Math.max(1, config.maxThreads());
        int queue = Math.max(1, config.maxQueueSize());
        this.workerPool = new ThreadPoolExecutor(threads, threads, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queue),
                runnable -> {
                    Thread thread = new Thread(runnable, "owc-http-worker-" + WORKER_SEQ.getAndIncrement());
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
        MetricsRegistry m = metrics;
        if (m != null) {
            m.gauge(MetricNames.CONNECTIONS_ACTIVE, () -> connections.size());
            m.gauge(MetricNames.HTTP_WORKERS_ACTIVE, () -> workerPool == null ? 0 : workerPool.getActiveCount());
            m.gauge(MetricNames.HTTP_WORKERS_QUEUED, () -> workerPool == null ? 0 : workerPool.getQueue().size());
            m.gauge(MetricNames.HTTP_WORKERS_MAX, () -> workerPool == null ? 0 : workerPool.getMaximumPoolSize());
        }
    }

    @Override
    protected void startInternal() throws OwcException {
        transport.start();
        long sweepInterval = Math.max(50L, config.sweepIntervalMs());
        sweeper = scheduler.scheduleAtFixedRate(this::sweep, sweepInterval, sweepInterval, TimeUnit.MILLISECONDS);
        LOG.info("{} endpoint [{}] started on port {} (maxThreads={}, queue={}, maxConnections={})",
                config.protocol(), config.name(), transport.localPort(),
                config.maxThreads(), config.maxQueueSize(), config.maxConnections());
    }

    @Override
    protected void stopInternal() throws OwcException {
        ScheduledFuture<?> future = sweeper;
        if (future != null) {
            future.cancel(false);
        }
        transport.stop(); // 停止 accept，关闭所有连接（触发 onClose → 连接清理）
        ThreadPoolExecutor pool = workerPool;
        if (pool != null) {
            if (draining) {
                // drain 已结束（或 grace=0 / 超时强制）：立即中断仍阻塞的 worker，避免 stop 被慢请求拖住
                pool.shutdownNow();
                try {
                    pool.awaitTermination(500, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else {
                pool.shutdown();
                try {
                    if (!pool.awaitTermination(2, TimeUnit.SECONDS)) {
                        pool.shutdownNow();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    pool.shutdownNow();
                }
            }
        }
        connections.clear();
    }

    @Override
    protected void destroyInternal() throws OwcException {
        if (transport != null) {
            transport.destroy();
        }
    }

    // ------------------------------------------------------------------
    // TransportListener
    // ------------------------------------------------------------------

    @Override
    public void onAccept(Channel channel) {
        NioChannel nioChannel = (NioChannel) channel;
        NioConnection connection = new NioConnection(nioChannel.id(), nioChannel, this, config);
        nioChannel.attachment(connection);
        connections.put(nioChannel.id(), connection);
    }

    @Override
    public void onReadable(Channel channel) {
        Object attachment = channel.attachment();
        if (attachment instanceof NioConnection connection) {
            connection.onReadable();
        }
    }

    @Override
    public void onWritable(Channel channel) {
        Object attachment = channel.attachment();
        if (attachment instanceof NioConnection connection) {
            connection.onWritable();
        }
    }

    @Override
    public void onClose(Channel channel, Throwable cause) {
        Object attachment = channel.attachment();
        if (attachment instanceof NioConnection connection) {
            connection.onClosedCleanup();
        }
        connections.remove(channel.id());
    }

    // ------------------------------------------------------------------
    // 超时清扫
    // ------------------------------------------------------------------

    private void sweep() {
        long now = System.currentTimeMillis();
        for (NioConnection connection : connections.values()) {
            try {
                connection.checkTimeout(now);
            } catch (Throwable t) {
                LOG.debug("timeout sweep error: {}", t.toString());
            }
        }
    }

    public int port() {
        NioTransport t = transport;
        return t == null ? config.port() : t.localPort();
    }

    public int activeConnections() {
        NioTransport t = transport;
        return t == null ? 0 : t.activeConnections();
    }

    /** 诊断：当前连接数。 */
    public int connectionCount() {
        return connections.size();
    }

    /** 一条活跃连接的管理面只读快照（`/api/v1/connections`；2026-12-25）。 */
    public record ConnectionSnapshot(long id, String remoteAddr, int remotePort, String state, boolean tls,
                                     boolean keepAlive, boolean upgraded, long lastActivityMs,
                                     int requestCount) {
    }

    /** 活跃连接快照列表（按 id 升序；只读、线程安全地遍历连接表）。 */
    public List<ConnectionSnapshot> connectionSnapshots() {
        List<ConnectionSnapshot> out = new ArrayList<>();
        for (NioConnection c : connections.values()) {
            String remoteAddr = "?";
            int remotePort = 0;
            try {
                NioChannel ch = c.channel();
                if (ch != null && ch.socket() != null
                        && ch.socket().getRemoteAddress() instanceof InetSocketAddress isa) {
                    remoteAddr = isa.getAddress() == null ? isa.getHostString() : isa.getAddress().getHostAddress();
                    remotePort = isa.getPort();
                }
            } catch (IOException | RuntimeException ignored) {
                // 连接关闭竞态：保留占位，不打断快照
            }
            NioChannel ch = c.channel();
            out.add(new ConnectionSnapshot(c.id(), remoteAddr, remotePort, c.state().name(),
                    ch != null && ch.isTls(), c.isKeepAlive(), c.state() == ConnectionState.UPGRADED,
                    c.lastActivityMs(), c.requestCount()));
        }
        out.sort(Comparator.comparingLong(ConnectionSnapshot::id));
        return out;
    }
}
