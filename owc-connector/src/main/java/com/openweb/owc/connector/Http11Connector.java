package com.openweb.owc.connector;

import com.openweb.owc.core.exception.OwcException;
import com.openweb.owc.core.lifecycle.LifecycleBase;
import com.openweb.owc.core.scheduler.Scheduler;
import com.openweb.owc.monitor.MetricsRegistry;

/**
 * HTTP/1.1 连接器实现（NIO）。
 *
 * <p>生命周期：init → 创建并初始化 NioEndpoint（绑定端口）+ Worker 池；
 * start → 启动 Acceptor/Poller + 超时清扫；stop → 停止接收并关闭连接。</p>
 */
public final class Http11Connector extends LifecycleBase implements Connector {

    private final ConnectorConfig config;
    private final Scheduler scheduler;
    private volatile RequestAdapter adapter;
    private volatile MetricsRegistry metrics;
    private volatile java.util.List<UpgradeProtocol> upgradeProtocols = java.util.List.of();
    private volatile NioEndpoint endpoint;

    public Http11Connector(ConnectorConfig config, Scheduler scheduler) {
        this.config = config;
        this.scheduler = scheduler;
    }

    @Override
    public ConnectorConfig config() {
        return config;
    }

    @Override
    public void setAdapter(RequestAdapter adapter) {
        this.adapter = adapter;
        NioEndpoint current = endpoint;
        if (current != null) {
            current.setAdapter(adapter);
        }
    }

    @Override
    public RequestAdapter adapter() {
        return adapter;
    }

    @Override
    public int port() {
        NioEndpoint current = endpoint;
        return current == null ? config.port() : current.port();
    }

    @Override
    public int activeConnections() {
        NioEndpoint current = endpoint;
        return current == null ? 0 : current.activeConnections();
    }

    public NioEndpoint endpoint() {
        return endpoint;
    }

    /**
     * 优雅关闭 drain 入口（2026-12-26）：停止 accept，已有连接的新请求 → 503。
     * 不关闭连接、不停止 worker 池；随后由 {@code OwcServer} 等待在途请求归零再调用 {@link #stop()}。
     */
    public void beginDrain() {
        NioEndpoint current = endpoint;
        if (current != null) {
            current.beginDrain();
        }
    }

    public boolean isDraining() {
        NioEndpoint current = endpoint;
        return current != null && current.isDraining();
    }

    /** 当前在途请求数（drain 等待其归零）。 */
    public int inFlight() {
        NioEndpoint current = endpoint;
        return current == null ? 0 : current.inFlight();
    }

    /** 注册 HTTP 协议升级处理器（WebSocket 等；init 前调用，endpoint 创建时传入）。 */
    public void setUpgradeProtocols(java.util.List<UpgradeProtocol> protocols) {
        this.upgradeProtocols = protocols == null ? java.util.List.of() : java.util.List.copyOf(protocols);
        NioEndpoint current = endpoint;
        if (current != null) {
            current.setUpgradeProtocols(upgradeProtocols);
        }
    }

    /** 追加一个协议升级处理器。 */
    public void addUpgradeProtocol(UpgradeProtocol protocol) {
        java.util.List<UpgradeProtocol> next = new java.util.ArrayList<>(upgradeProtocols);
        next.add(protocol);
        setUpgradeProtocols(next);
    }

    /** 注入指标注册表（可选）；在 init 前调用，endpoint 创建时传入。 */
    public void setMetrics(MetricsRegistry metrics) {
        this.metrics = metrics;
        NioEndpoint current = endpoint;
        if (current != null) {
            current.setMetrics(metrics);
        }
    }

    @Override
    protected String componentName() {
        return "Http11Connector";
    }

    @Override
    protected void initInternal() throws OwcException {
        NioEndpoint ep = new NioEndpoint(config, scheduler);
        ep.setAdapter(adapter);
        ep.setMetrics(metrics);
        ep.setUpgradeProtocols(upgradeProtocols);
        ep.init();
        this.endpoint = ep;
    }

    @Override
    protected void startInternal() throws OwcException {
        endpoint.start();
    }

    @Override
    protected void stopInternal() throws OwcException {
        NioEndpoint ep = endpoint;
        if (ep != null) {
            ep.stop();
        }
    }

    @Override
    protected void destroyInternal() throws OwcException {
        NioEndpoint ep = endpoint;
        if (ep != null) {
            ep.destroy();
        }
    }
}
