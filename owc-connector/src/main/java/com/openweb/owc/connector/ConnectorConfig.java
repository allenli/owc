package com.openweb.owc.connector;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.openweb.owc.core.config.ConfigException;
import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.security.TlsConfig;
import com.openweb.owc.security.TlsSniConfig;

/**
 * HTTP 连接器配置（含 HTTP 层限制与超时；安全默认值见 http11-compliance.md 第 5 节）。
 */
public final class ConnectorConfig {

    /** 默认 Poller 线程数：min(2, CPU)（docs/architecture/technical-architecture.md §5）。 */
    public static final int DEFAULT_POLLER_THREADS =
            Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors()));

    /** HTTP/2 服务端 SETTINGS_MAX_CONCURRENT_STREAMS 默认值（2026-12-26 起可配）。 */
    public static final int DEFAULT_HTTP2_MAX_CONCURRENT_STREAMS = 128;
    /** HTTP/2 服务端 SETTINGS_MAX_HEADER_LIST_SIZE 默认值（字节；name+value+32/项，含伪头）。 */
    public static final int DEFAULT_HTTP2_MAX_HEADER_LIST_SIZE = 16384;
    /** HTTP/2 流级读超时默认值（毫秒；仅半开请求流；<=0 禁用）。 */
    public static final int DEFAULT_HTTP2_STREAM_READ_TIMEOUT_MS = 30000;

    /**
     * Worker 池上限（= 最大并行处理请求数）默认值：2026-12-26 Tier 3 由 200 调整为 <b>128</b>。
     *
     * <p>小响应/高吞吐 keep-alive 场景实测：默认 200 个空闲 worker 在 {@code ArrayBlockingQueue.take()}
     * 上等待 → 每请求 unpark/调度开销大；128 档较 200 吞吐 +13.8%/+13.7%/+18.8%（dynamic c=16/32/64）、
     * c128 +20.1%，且 CPU/请求、p99 更低（见 benchmark-report §13–§14）。<b>并发/可用性</b>：配合
     * {@link #DEFAULT_MAX_QUEUE_SIZE}=200，在途受理容量 128+200=<b>328</b> ≥ 旧默认 200+100=300（不降）；
     * 阻塞型高并发（≥128 并行）仍会低于旧默认，如应用以阻塞型为主可设 {@code limits.maxThreads=200}
     * （见 benchmark-report §14 的并发/阻塞/过载对照）。</p>
     */
    public static final int DEFAULT_MAX_THREADS = 128;

    /**
     * Worker 池有界队列默认长度：2026-12-26 Tier 3 由 100 调整为 <b>200</b>（与 {@link #DEFAULT_MAX_THREADS}=128
     * 配合，使在途受理容量 328 不低于旧默认 300；过载时减少 503，见 benchmark-report §14）。
     */
    public static final int DEFAULT_MAX_QUEUE_SIZE = 200;

    /** 连接器名称（connectors[0].name；默认 "http"；2026-12-26 第四轮接线；用于启动日志/诊断）。 */
    private final String name;
    /** 连接器协议（connectors[0].protocol；仅支持 "HTTP/1.1"；其它值启动 fail-fast）。 */
    private final String protocol;
    private final String bindHost;
    private final int port;
    private final int maxConnections;
    private final int backlog;
    private final int pollerThreads;
    private final int maxThreads;
    private final int maxQueueSize;
    private final int connectionTimeoutMs;
    private final int keepAliveTimeoutMs;
    /** HTTP/2 连接空闲超时（2026-12-26；0/负数 = 禁用；未配置时继承 keepAliveTimeoutMs）。 */
    private final int http2IdleTimeoutMs;
    /** HTTP/2 请求 header list 上限（字节；2026-12-26；SETTINGS_MAX_HEADER_LIST_SIZE + 431 强制）。 */
    private final int http2MaxHeaderListSize;
    /** HTTP/2 并发流上限（2026-12-26；SETTINGS_MAX_CONCURRENT_STREAMS + 超限 REFUSED_STREAM）。 */
    private final int http2MaxConcurrentStreams;
    /** HTTP/2 半开请求流读超时（毫秒；2026-12-26；<=0 禁用）。 */
    private final int http2StreamReadTimeoutMs;
    private final int headerTimeoutMs;
    private final int writeTimeoutMs;
    private final int sweepIntervalMs;
    private final int maxKeepAliveRequests;
    private final int maxRequestLineSize;
    private final int maxHeaderSize;
    private final int maxHeaderCount;
    private final long maxRequestBodySize;
    private final String serverHeader;
    private final TlsConfig tls;

    private ConnectorConfig(Builder b) {
        this.name = b.name;
        this.protocol = b.protocol;
        this.bindHost = b.bindHost;
        this.port = b.port;
        this.maxConnections = b.maxConnections;
        this.backlog = b.backlog;
        this.pollerThreads = b.pollerThreads;
        this.maxThreads = b.maxThreads;
        this.maxQueueSize = b.maxQueueSize;
        this.connectionTimeoutMs = b.connectionTimeoutMs;
        this.keepAliveTimeoutMs = b.keepAliveTimeoutMs;
        this.http2IdleTimeoutMs = b.http2IdleTimeoutMs != null ? b.http2IdleTimeoutMs : b.keepAliveTimeoutMs;
        this.http2MaxHeaderListSize = b.http2MaxHeaderListSize;
        this.http2MaxConcurrentStreams = b.http2MaxConcurrentStreams;
        this.http2StreamReadTimeoutMs = b.http2StreamReadTimeoutMs;
        this.headerTimeoutMs = b.headerTimeoutMs;
        this.writeTimeoutMs = b.writeTimeoutMs;
        this.sweepIntervalMs = b.sweepIntervalMs;
        this.maxKeepAliveRequests = b.maxKeepAliveRequests;
        this.maxRequestLineSize = b.maxRequestLineSize;
        this.maxHeaderSize = b.maxHeaderSize;
        this.maxHeaderCount = b.maxHeaderCount;
        this.maxRequestBodySize = b.maxRequestBodySize;
        this.serverHeader = b.serverHeader;
        this.tls = b.tls;
    }

    public String bindHost() {
        return bindHost;
    }

    /** 连接器名称（{@code connectors[0].name}，默认 {@code "http"}；2026-12-26 第四轮接入）。 */
    public String name() {
        return name;
    }

    /** 连接器协议（{@code connectors[0].protocol}；当前仅支持 {@code HTTP/1.1}）。 */
    public String protocol() {
        return protocol;
    }

    public int port() {
        return port;
    }

    public int maxConnections() {
        return maxConnections;
    }

    public int backlog() {
        return backlog;
    }

    public int pollerThreads() {
        return pollerThreads;
    }

    public int maxThreads() {
        return maxThreads;
    }

    public int maxQueueSize() {
        return maxQueueSize;
    }

    public int connectionTimeoutMs() {
        return connectionTimeoutMs;
    }

    public int keepAliveTimeoutMs() {
        return keepAliveTimeoutMs;
    }

    /**
     * HTTP/2 连接空闲超时（毫秒；0 = 禁用）。
     *
     * <p>来源：{@code connectors[0].http2.idleTimeoutMs}；未配置时继承 {@code limits.keepAliveTimeoutMs}
     * （默认 30000）。只有「没有任何活动流且无待写字节」的空闲连接才会被回收（GOAWAY(NO_ERROR) + 关闭）。</p>
     */
    public int http2IdleTimeoutMs() {
        return http2IdleTimeoutMs;
    }

    /**
     * HTTP/2 header list 上限（字节；{@code name.length() + value.length() + 32} 逐项累加，含伪头）。
     *
     * <p>来源：{@code connectors[0].http2.maxHeaderListSize}；默认 16384（{@code <=0} 也回落到默认值，
     * 不允许关闭安全上限）。同时作为服务端 {@code SETTINGS_MAX_HEADER_LIST_SIZE} 发出；超限请求 → 431。</p>
     */
    public int http2MaxHeaderListSize() {
        return http2MaxHeaderListSize;
    }

    /**
     * HTTP/2 并发流上限。来源：{@code connectors[0].http2.maxConcurrentStreams}；默认 128（{@code <=0} 夹到 1）。
     * 作为服务端 {@code SETTINGS_MAX_CONCURRENT_STREAMS} 发出；超过上限的新流 → {@code RST_STREAM(REFUSED_STREAM)}。
     */
    public int http2MaxConcurrentStreams() {
        return http2MaxConcurrentStreams;
    }

    /**
     * HTTP/2 流级读超时（毫秒；{@code <=0} = 禁用）。来源：{@code connectors[0].http2.streamReadTimeoutMs}；
     * 默认 30000。仅作用于「客户端已开流但尚未 END_STREAM」的半开请求流：该流上超过阈值没有收到 DATA
     * → {@code RST_STREAM(CANCEL)}；已收到 END_STREAM 的请求（处理中/慢响应/流式响应）与 WebSocket 隧道不受影响。
     */
    public int http2StreamReadTimeoutMs() {
        return http2StreamReadTimeoutMs;
    }

    public int headerTimeoutMs() {
        return headerTimeoutMs;
    }

    public int writeTimeoutMs() {
        return writeTimeoutMs;
    }

    /** 超时清扫周期（默认 5000ms；设计见 technical-architecture §5 / lifecycle §7）。 */
    public int sweepIntervalMs() {
        return sweepIntervalMs;
    }

    public int maxKeepAliveRequests() {
        return maxKeepAliveRequests;
    }

    public int maxRequestLineSize() {
        return maxRequestLineSize;
    }

    public int maxHeaderSize() {
        return maxHeaderSize;
    }

    public int maxHeaderCount() {
        return maxHeaderCount;
    }

    public long maxRequestBodySize() {
        return maxRequestBodySize;
    }

    public String serverHeader() {
        return serverHeader;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * 从配置树构建：读取 connectors[0]（port/bind）与 limits.*；portOverride >= 0 时优先。
     */
    public TlsConfig tls() {
        return tls;
    }

    public boolean tlsEnabled() {
        return tls != null && tls.enabled();
    }

    public static ConnectorConfig fromConfig(ConfigNode root, int portOverride) throws ConfigException {
        return fromConfig(root, portOverride, null);
    }

    public static ConnectorConfig fromConfig(ConfigNode root, int portOverride, Path baseDir) throws ConfigException {
        Builder b = builder();
        java.util.List<ConfigNode> connectors = root.children("connectors");
        if (!connectors.isEmpty()) {
            ConfigNode first = connectors.get(0);
            b.port(first.number("port", 8080));
            b.bindHost(first.text("bind", "0.0.0.0"));
            // 2026-12-26 第四轮：connectors[0].name / protocol 接线（此前运行时未读取，管理台列为保留键）
            String connectorName = first.text("name", "http").trim();
            if (connectorName.isEmpty() || connectorName.length() > 64) {
                throw new ConfigException("connectors[0].name must be 1..64 characters");
            }
            for (int i = 0; i < connectorName.length(); i++) {
                char c = connectorName.charAt(i);
                if (c < 0x20 || c >= 0x7f) {
                    throw new ConfigException("connectors[0].name contains control/non-ASCII character");
                }
            }
            b.name(connectorName);
            String protocol = first.text("protocol", "HTTP/1.1").trim();
            if (!"HTTP/1.1".equalsIgnoreCase(protocol)) {
                throw new ConfigException("connectors[0].protocol: only HTTP/1.1 is supported, got \"" + protocol + "\"");
            }
            b.protocol("HTTP/1.1");
            applyTls(first, baseDir, b);
        }
        if (portOverride >= 0) {
            b.port(portOverride);
        }
        ConfigNode limits = root.child("limits");
        b.maxConnections(limits.number("maxConnections", 8192));
        b.backlog(limits.number("acceptCount", 100));
        b.maxThreads(limits.number("maxThreads", DEFAULT_MAX_THREADS));
        b.maxQueueSize(limits.number("maxQueueSize", DEFAULT_MAX_QUEUE_SIZE));
        b.pollerThreads(limits.number("pollerThreads", DEFAULT_POLLER_THREADS));
        b.connectionTimeoutMs(limits.number("connectionTimeoutMs", 60000));
        int keepAliveTimeoutMs = limits.number("keepAliveTimeoutMs", 30000);
        b.keepAliveTimeoutMs(keepAliveTimeoutMs);
        // HTTP/2 连接空闲超时（2026-12-26）：connectors[0].http2.idleTimeoutMs；未设置时继承 keepAliveTimeoutMs
        int http2IdleTimeoutMs = keepAliveTimeoutMs;
        ConfigNode http2 = null;
        if (!connectors.isEmpty()) {
            http2 = connectors.get(0).child("http2");
            http2IdleTimeoutMs = http2.number("idleTimeoutMs", keepAliveTimeoutMs);
        }
        b.http2IdleTimeoutMs(Math.max(0, http2IdleTimeoutMs));
        // HTTP/2 流级限制（2026-12-26）：header list / 并发流 / 流级读超时（均可通过 connectors[0].http2.* 配置）
        b.http2MaxHeaderListSize(http2 == null ? DEFAULT_HTTP2_MAX_HEADER_LIST_SIZE
                : http2.number("maxHeaderListSize", DEFAULT_HTTP2_MAX_HEADER_LIST_SIZE));
        b.http2MaxConcurrentStreams(http2 == null ? DEFAULT_HTTP2_MAX_CONCURRENT_STREAMS
                : http2.number("maxConcurrentStreams", DEFAULT_HTTP2_MAX_CONCURRENT_STREAMS));
        b.http2StreamReadTimeoutMs(http2 == null ? DEFAULT_HTTP2_STREAM_READ_TIMEOUT_MS
                : http2.number("streamReadTimeoutMs", DEFAULT_HTTP2_STREAM_READ_TIMEOUT_MS));
        b.headerTimeoutMs(limits.number("headerTimeoutMs", 20000));
        b.writeTimeoutMs(limits.number("writeTimeoutMs", 60000));
        b.sweepIntervalMs(limits.number("sweepIntervalMs", 5000));
        b.maxKeepAliveRequests(limits.number("maxKeepAliveRequests", 100));
        b.maxRequestLineSize(limits.number("maxRequestLineSize", 8192));
        b.maxHeaderSize(limits.number("maxHeaderSize", 16384));
        b.maxHeaderCount(limits.number("maxHeaderCount", 100));
        b.maxRequestBodySize(limits.longNumber("maxRequestBodySize", 10L * 1024 * 1024));
        ConfigNode server = root.child("server");
        if (server.flag("showServerInfo", false)) {
            b.serverHeader("OWC/" + com.openweb.owc.core.Version.VERSION);
        } else {
            b.serverHeader("OWC");
        }
        return b.build();
    }

    /** 解析 connectors[0].tls（存在 keyStore 时启用 TLS）。 */
    private static void applyTls(ConfigNode connector, Path baseDir, Builder b) throws ConfigException {
        ConfigNode tlsNode = connector.child("tls");
        String keyStore = tlsNode.text("keyStore", null);
        if (keyStore == null || keyStore.isBlank()) {
            return;
        }
        Path path = Path.of(keyStore);
        if (!path.isAbsolute() && baseDir != null) {
            path = baseDir.resolve(path);
        }
        List<String> protocols = new ArrayList<>();
        for (ConfigNode p : tlsNode.children("protocols")) {
            String t = p.text("", null);
            if (t != null && !t.isBlank()) {
                protocols.add(t);
            }
        }
        List<String> ciphers = new ArrayList<>();
        for (ConfigNode c : tlsNode.children("cipherSuites")) {
            String t = c.text("", null);
            if (t != null && !t.isBlank()) {
                ciphers.add(t);
            }
        }
        TlsConfig.Builder tb = TlsConfig.builder()
                .keyStorePath(path.toString())
                .keyStoreType(tlsNode.text("keyStoreType", "PKCS12"))
                .keyStorePassword(tlsNode.text("keyStorePassword", null))
                .keyPassword(blankToNull(tlsNode.text("keyPassword", null)))
                .hsts(tlsNode.flag("hsts", false))
                .trustStorePath(tlsNode.text("trustStore", null))
                .trustStoreType(tlsNode.text("trustStoreType", "PKCS12"))
                .trustStorePassword(tlsNode.text("trustStorePassword", null))
                .clientAuth(tlsNode.text("clientAuth", "none"));
        if (!protocols.isEmpty()) {
            tb.protocols(protocols);
        }
        if (!ciphers.isEmpty()) {
            tb.cipherSuites(ciphers);
        }
        // SNI 多证书（2026-12-26）：tls.sni 为数组，每项 {host, keyStore, keyStoreType?, keyStorePassword, keyPassword?}
        List<TlsSniConfig> snis = new ArrayList<>();
        for (ConfigNode node : tlsNode.children("sni")) {
            String host = node.text("host", null);
            String sniKeyStore = node.text("keyStore", null);
            if (host == null || host.isBlank()) {
                throw new ConfigException("connectors[].tls.sni[] 缺少 host");
            }
            if (sniKeyStore == null || sniKeyStore.isBlank()) {
                throw new ConfigException("connectors[].tls.sni[" + host + "] 缺少 keyStore");
            }
            Path sniPath = Path.of(sniKeyStore);
            if (!sniPath.isAbsolute() && baseDir != null) {
                sniPath = baseDir.resolve(sniPath);
            }
            try {
                snis.add(TlsSniConfig.builder()
                        .host(host)
                        .keyStorePath(sniPath.toString())
                        .keyStoreType(node.text("keyStoreType", "PKCS12"))
                        .keyStorePassword(node.text("keyStorePassword", null))
                        .keyPassword(blankToNull(node.text("keyPassword", null)))
                        .build());
            } catch (IllegalArgumentException e) {
                throw new ConfigException("connectors[].tls.sni 非法: " + e.getMessage(), e);
            }
        }
        if (!snis.isEmpty()) {
            tb.sni(snis);
        }
        b.tls(tb.build());
    }

    /** keyPassword 为 null/空串/纯空白时归一为 null（回退 keyStorePassword）；非空口令不 trim。 */
    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    public static final class Builder {
        private String name = "http";
        private String protocol = "HTTP/1.1";
        private String bindHost = "0.0.0.0";
        private int port = 8080;
        private int maxConnections = 8192;
        private int backlog = 100;
        private int pollerThreads = DEFAULT_POLLER_THREADS;
        private int maxThreads = DEFAULT_MAX_THREADS;
        private int maxQueueSize = DEFAULT_MAX_QUEUE_SIZE;
        private int connectionTimeoutMs = 60000;
        private int keepAliveTimeoutMs = 30000;
        /** null → 继承 keepAliveTimeoutMs（与 server.json 未配置 `connectors[0].http2.idleTimeoutMs` 一致）。 */
        private Integer http2IdleTimeoutMs;
        private int http2MaxHeaderListSize = DEFAULT_HTTP2_MAX_HEADER_LIST_SIZE;
        private int http2MaxConcurrentStreams = DEFAULT_HTTP2_MAX_CONCURRENT_STREAMS;
        private int http2StreamReadTimeoutMs = DEFAULT_HTTP2_STREAM_READ_TIMEOUT_MS;
        private int headerTimeoutMs = 20000;
        private int writeTimeoutMs = 60000;
        private int sweepIntervalMs = 5000;
        private int maxKeepAliveRequests = 100;
        private int maxRequestLineSize = 8192;
        private int maxHeaderSize = 16384;
        private int maxHeaderCount = 100;
        private long maxRequestBodySize = 10L * 1024 * 1024;
        private String serverHeader = "OWC";
        private TlsConfig tls;

        public Builder name(String name) {
            this.name = name;
            return this;
        }

        public Builder protocol(String protocol) {
            this.protocol = protocol;
            return this;
        }

        public Builder bindHost(String bindHost) {
            this.bindHost = bindHost;
            return this;
        }

        public Builder port(int port) {
            if (port < 0 || port > 65535) {
                throw new IllegalArgumentException("port out of range: " + port);
            }
            this.port = port;
            return this;
        }

        public Builder maxConnections(int maxConnections) {
            this.maxConnections = maxConnections;
            return this;
        }

        public Builder backlog(int backlog) {
            this.backlog = backlog;
            return this;
        }

        public Builder pollerThreads(int pollerThreads) {
            this.pollerThreads = pollerThreads;
            return this;
        }

        public Builder maxThreads(int maxThreads) {
            this.maxThreads = maxThreads;
            return this;
        }

        public Builder maxQueueSize(int maxQueueSize) {
            this.maxQueueSize = maxQueueSize;
            return this;
        }

        public Builder connectionTimeoutMs(int ms) {
            this.connectionTimeoutMs = ms;
            return this;
        }

        public Builder keepAliveTimeoutMs(int ms) {
            this.keepAliveTimeoutMs = ms;
            return this;
        }

        /** HTTP/2 连接空闲超时（毫秒；0 = 禁用）；未调用 → 继承 keepAliveTimeoutMs。 */
        public Builder http2IdleTimeoutMs(int ms) {
            this.http2IdleTimeoutMs = Math.max(0, ms);
            return this;
        }

        /** HTTP/2 header list 上限（字节；<=0 → 回落默认 16384，不可关闭）。 */
        public Builder http2MaxHeaderListSize(int bytes) {
            this.http2MaxHeaderListSize = bytes <= 0 ? DEFAULT_HTTP2_MAX_HEADER_LIST_SIZE : bytes;
            return this;
        }

        /** HTTP/2 并发流上限（<=0 → 夹到 1）。 */
        public Builder http2MaxConcurrentStreams(int n) {
            this.http2MaxConcurrentStreams = Math.max(1, n);
            return this;
        }

        /** HTTP/2 流级读超时（毫秒；<=0 禁用）。 */
        public Builder http2StreamReadTimeoutMs(int ms) {
            this.http2StreamReadTimeoutMs = Math.max(0, ms);
            return this;
        }

        public Builder headerTimeoutMs(int ms) {
            this.headerTimeoutMs = ms;
            return this;
        }

        public Builder writeTimeoutMs(int ms) {
            this.writeTimeoutMs = ms;
            return this;
        }

        public Builder sweepIntervalMs(int ms) {
            this.sweepIntervalMs = ms;
            return this;
        }

        public Builder maxKeepAliveRequests(int n) {
            this.maxKeepAliveRequests = n;
            return this;
        }

        public Builder maxRequestLineSize(int n) {
            this.maxRequestLineSize = n;
            return this;
        }

        public Builder maxHeaderSize(int n) {
            this.maxHeaderSize = n;
            return this;
        }

        public Builder maxHeaderCount(int n) {
            this.maxHeaderCount = n;
            return this;
        }

        public Builder tls(TlsConfig tls) {
            this.tls = tls;
            return this;
        }

        public Builder maxRequestBodySize(long n) {
            this.maxRequestBodySize = n;
            return this;
        }

        public Builder serverHeader(String serverHeader) {
            this.serverHeader = serverHeader;
            return this;
        }

        public ConnectorConfig build() {
            return new ConnectorConfig(this);
        }
    }
}
