package com.openweb.owc.network;

import java.util.function.Supplier;

import javax.net.ssl.SSLEngine;

/**
 * 传输层配置（只涉及 Socket/Selector 层面，不含 HTTP 语义）。
 */
public final class TransportConfig {

    private final String bindHost;
    private final int port;
    private final int backlog;
    private final int maxConnections;
    private final int pollerThreads;
    /** TLS：每条连接创建一个服务端 SSLEngine；null = 明文。 */
    private final Supplier<SSLEngine> sslEngineFactory;

    private TransportConfig(Builder b) {
        this.bindHost = b.bindHost;
        this.port = b.port;
        this.backlog = b.backlog;
        this.maxConnections = b.maxConnections;
        this.pollerThreads = b.pollerThreads;
        this.sslEngineFactory = b.sslEngineFactory;
    }

    public String bindHost() {
        return bindHost;
    }

    public int port() {
        return port;
    }

    public int backlog() {
        return backlog;
    }

    public int maxConnections() {
        return maxConnections;
    }

    public int pollerThreads() {
        return pollerThreads;
    }

    public Supplier<SSLEngine> sslEngineFactory() {
        return sslEngineFactory;
    }

    public boolean tls() {
        return sslEngineFactory != null;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String bindHost = "0.0.0.0";
        private int port = 8080;
        private int backlog = 100;
        private int maxConnections = 8192;
        private int pollerThreads = Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors()));
        private Supplier<SSLEngine> sslEngineFactory;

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

        public Builder backlog(int backlog) {
            if (backlog < 1) {
                throw new IllegalArgumentException("backlog must be >= 1: " + backlog);
            }
            this.backlog = backlog;
            return this;
        }

        public Builder maxConnections(int maxConnections) {
            if (maxConnections < 1) {
                throw new IllegalArgumentException("maxConnections must be >= 1: " + maxConnections);
            }
            this.maxConnections = maxConnections;
            return this;
        }

        public Builder pollerThreads(int pollerThreads) {
            if (pollerThreads < 1) {
                throw new IllegalArgumentException("pollerThreads must be >= 1: " + pollerThreads);
            }
            this.pollerThreads = pollerThreads;
            return this;
        }

        public Builder sslEngineFactory(Supplier<SSLEngine> sslEngineFactory) {
            this.sslEngineFactory = sslEngineFactory;
            return this;
        }

        public Builder copyOf(TransportConfig c) {
            this.bindHost = c.bindHost;
            this.port = c.port;
            this.backlog = c.backlog;
            this.maxConnections = c.maxConnections;
            this.pollerThreads = c.pollerThreads;
            this.sslEngineFactory = c.sslEngineFactory;
            return this;
        }

        public TransportConfig build() {
            return new TransportConfig(this);
        }
    }
}
