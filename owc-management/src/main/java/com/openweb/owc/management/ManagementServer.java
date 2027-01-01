package com.openweb.owc.management;

import java.nio.file.Path;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.connector.ConnectorConfig;
import com.openweb.owc.connector.Http11Connector;
import com.openweb.owc.core.exception.OwcException;
import com.openweb.owc.core.lifecycle.LifecycleBase;
import com.openweb.owc.core.lifecycle.LifecycleException;
import com.openweb.owc.core.scheduler.Scheduler;

/**
 * 管理面服务器：独立管理连接器（默认 127.0.0.1:9080）+ 管理 REST 适配器 + 审计日志。
 *
 * <p>与业务面连接器网络隔离（威胁模型 §4：业务面永不暴露管理端点）。</p>
 */
public final class ManagementServer extends LifecycleBase {

    private static final Logger LOG = LoggerFactory.getLogger(ManagementServer.class);

    private final ManagementConfig config;
    private final ManagementContext context;
    private final Path baseDir;
    private final Scheduler scheduler;

    private volatile Http11Connector connector;
    private volatile ManagementAdapter adapter;
    private volatile AuditLogger audit;

    public ManagementServer(ManagementConfig config, ManagementContext context, Path baseDir, Scheduler scheduler) {
        this.config = config;
        this.context = context;
        this.baseDir = baseDir;
        this.scheduler = scheduler;
    }

    public ManagementConfig config() {
        return config;
    }

    public int port() {
        Http11Connector c = connector;
        return c == null ? config.port() : c.port();
    }

    public AuditLogger auditLogger() {
        return audit;
    }

    public ManagementAdapter adapter() {
        return adapter;
    }

    @Override
    protected String componentName() {
        return "ManagementServer";
    }

    @Override
    protected void initInternal() throws OwcException {
        // 远程管理面约束（威胁模型 §4.1；2026-12-25 运行时强制）：非回环 bind 必须显式 allowRemote + TLS，否则拒绝启动。
        if (!isLoopbackBind(config.bind())) {
            if (!config.allowRemote()) {
                throw new OwcException("management.bind=" + config.bind()
                        + " 为非回环地址且 management.allowRemote 未开启 → 拒绝启动（管理面默认仅回环；"
                        + "远程管理请用 SSH 隧道，或显式 management.allowRemote=true + management.tls 配置 HTTPS）");
            }
            if (!config.tlsEnabled()) {
                throw new OwcException("management.bind=" + config.bind()
                        + " 为非回环地址但未配置 management.tls（keyStore）→ 拒绝启动（非回环管理面必须 TLS）");
            }
        }
        // mTLS（2026-12-25）：clientAuth=want|need 需要 trustStore（校验客户端证书）；缺配置 → 拒绝启动
        if (config.tls() != null && config.tls().clientAuthEnabled()
                && (config.tls().trustStorePath() == null || config.tls().trustStorePath().isBlank())) {
            throw new OwcException("management.tls.clientAuth=" + config.tls().clientAuth()
                    + " 需要 management.tls.trustStore（校验客户端证书）");
        }
        audit = new AuditLogger(baseDir.resolve("logs").resolve("audit.jsonl"), config.auditEnabled());
        adapter = new ManagementAdapter(config, context, baseDir, audit);
        ConnectorConfig.Builder cb = ConnectorConfig.builder()
                .bindHost(config.bind())
                .port(config.port())
                .maxConnections(64)
                .backlog(50)
                // multipart WAR 上传（POST /api/v1/applications）：管理连接器允许最大 64 MiB 请求体
                .maxRequestBodySize(64L * 1024 * 1024)
                .maxThreads(16)
                .maxQueueSize(64)
                .keepAliveTimeoutMs(5000)
                .connectionTimeoutMs(10000)
                .headerTimeoutMs(5000)
                .writeTimeoutMs(10000);
        if (config.tls() != null) {
            cb.tls(config.tls());
        }
        ConnectorConfig connectorConfig = cb.build();
        Http11Connector c = new Http11Connector(connectorConfig, scheduler);
        c.setAdapter(adapter);
        c.init();
        this.connector = c;
        LOG.info("Management API initialized on {}:{}", config.bind(), c.port());
    }

    @Override
    protected void startInternal() throws OwcException {
        connector.start();
        LOG.info("Management API listening on {}:{} (auth=Bearer token, tls={}, rateLimit={}/s, audit={})",
                config.bind(), connector.port(), config.tlsEnabled(), config.rateLimitPerSec(), config.auditEnabled());
    }

    @Override
    protected void stopInternal() throws OwcException {
        Http11Connector c = connector;
        if (c != null && c.getState() == com.openweb.owc.core.lifecycle.LifecycleState.STARTED) {
            c.stop();
        }
    }

    @Override
    protected void destroyInternal() throws OwcException {
        Http11Connector c = connector;
        if (c != null) {
            c.destroy();
        }
    }

    private static boolean isLoopbackBind(String bind) {
        if (bind == null) {
            return false;
        }
        String b = bind.trim();
        if (b.startsWith("[")) {
            int e = b.indexOf(']');
            if (e > 0) {
                b = b.substring(1, e);
            }
        }
        return "::1".equals(b) || "0:0:0:0:0:0:0:1".equals(b)
                || "localhost".equalsIgnoreCase(b) || b.startsWith("127.");
    }
}
