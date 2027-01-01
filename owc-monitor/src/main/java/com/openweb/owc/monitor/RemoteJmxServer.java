package com.openweb.owc.monitor;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Map;

import javax.management.MBeanServer;
import javax.management.remote.JMXConnectorServer;
import javax.management.remote.JMXConnectorServerFactory;
import javax.management.remote.JMXServiceURL;
import javax.management.remote.rmi.RMIConnectorServer;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.TrustManagerFactory;
import javax.rmi.ssl.SslRMIClientSocketFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 可选的远程 JMX（RMI）连接器服务：把平台 {@link MBeanServer}（含 {@code owc:type=Metrics,port=...} MBean）
 * 暴露到 RMI，带 <b>密码/访问文件认证</b> 与可选 <b>TLS</b>。
 *
 * <ul>
 *   <li>认证：{@code jmx.remote.x.password.file} + {@code jmx.remote.x.access.file}（JDK RMI 连接器内建
 *       {@code JMXPluggableAuthenticator}；开启即强制，无匿名访问）；</li>
 *   <li>TLS：{@code jmx.remote.rmi.server.socket.factory} = 基于 keyStore/trustStore 构建的 SSLContext 的
 *       SSLServerSocket 工厂（绑定到 {@code management.jmx.bind}）；客户端桩内嵌 {@link SslRMIClientSocketFactory}，
 *       使用客户端默认 SSLContext（trustStore 需信任服务端证书；JDK 默认启用 HTTPS 主机名校验，
 *       证书 SAN 需匹配连接主机）；RMI 注册表本身为明文（仅用于查找桩；真正连接走 TLS）；</li>
 *   <li>端口：{@code port}=RMI 注册表端口；{@code rmiPort}=RMI 服务对象端口（TLS 套接字绑定的端口）。</li>
 * </ul>
 */
public final class RemoteJmxServer {

    private static final Logger LOG = LoggerFactory.getLogger(RemoteJmxServer.class);

    private final RemoteJmxConfig config;
    private final JMXConnectorServer connectorServer;
    private final java.rmi.registry.Registry registry;

    private RemoteJmxServer(RemoteJmxConfig config, JMXConnectorServer connectorServer,
                            java.rmi.registry.Registry registry) {
        this.config = config;
        this.connectorServer = connectorServer;
        this.registry = registry;
    }

    /**
     * 启动远程 JMX 连接器（RMI 注册表 + JMXConnectorServer）。失败时清理已创建的注册表并抛 IOException。
     *
     * @param config      已校验的 {@code management.jmx.*} 配置（enabled 必须为 true）
     * @param mbeanServer 要导出的 MBeanServer（通常为平台 MBeanServer）
     */
    public static RemoteJmxServer start(RemoteJmxConfig config, MBeanServer mbeanServer) throws IOException {
        if (config == null || !config.enabled()) {
            throw new IllegalStateException("remote JMX is disabled (management.jmx.enabled=false)");
        }
        String bind = config.bind();
        // RMI 导出桩里的主机名：loopback 绑定固定为 bind（避免 InetAddress.getLocalHost() 得到不可达主机名）；
        // 通配地址（0.0.0.0/::）不设置，交给 JVM/操作系统默认（可用 -Djava.rmi.server.hostname 显式指定）。
        if (!"0.0.0.0".equals(bind) && !"::".equals(bind)) {
            System.setProperty("java.rmi.server.hostname", bind);
        }

        Map<String, Object> env = new HashMap<>();
        // 认证（必做）：password/access 文件交给 JDK RMI 连接器的 JMXPluggableAuthenticator + 访问控制
        env.put("jmx.remote.x.password.file", config.passwordFile().toString());
        env.put("jmx.remote.x.access.file", config.accessFile().toString());
        // 凭据只允许 String[]（防反序列化 gadget，与 JDK 自带 JMX agent 一致）
        env.put(RMIConnectorServer.CREDENTIALS_FILTER_PATTERN, String.class.getName() + ";!*");
        // 服务端套接字工厂显式绑定 management.jmx.bind（RMI 默认会监听所有接口，即使 bind=127.0.0.1）。
        java.rmi.server.RMIServerSocketFactory serverSocketFactory;
        if (config.ssl()) {
            SSLContext sslContext = buildSslContext(config);
            env.put(RMIConnectorServer.RMI_CLIENT_SOCKET_FACTORY_ATTRIBUTE, new SslRMIClientSocketFactory());
            serverSocketFactory = sslBindServerSocketFactory(sslContext, config.needClientAuth(), bind);
        } else {
            serverSocketFactory = bindServerSocketFactory(bind);
        }
        env.put(RMIConnectorServer.RMI_SERVER_SOCKET_FACTORY_ATTRIBUTE, serverSocketFactory);

        java.rmi.registry.Registry registry = null;
        JMXConnectorServer connectorServer = null;
        try {
            // RMI 注册表同样绑定到 bind（明文，仅用于查找桩；认证/TLS 由 RMI 服务对象连接承载）
            registry = java.rmi.registry.LocateRegistry.createRegistry(config.port(), null,
                    bindServerSocketFactory(bind));
            JMXServiceURL url = new JMXServiceURL(config.serviceUrl());
            connectorServer = JMXConnectorServerFactory.newJMXConnectorServer(url, env, mbeanServer);
            connectorServer.start();
        } catch (IOException | RuntimeException e) {
            if (connectorServer != null) {
                try {
                    connectorServer.stop();
                } catch (Exception ignored) {
                    // best effort
                }
            }
            if (registry != null) {
                try {
                    java.rmi.server.UnicastRemoteObject.unexportObject(registry, true);
                } catch (Exception ignored) {
                    // best effort
                }
            }
            throw e instanceof IOException io ? io : new IOException("Failed to start remote JMX: " + e, e);
        }
        LOG.info("Remote JMX started: {} (ssl={}, passwordFile={}, accessFile={})",
                config.serviceUrl(), config.ssl(), config.passwordFile(), config.accessFile());
        return new RemoteJmxServer(config, connectorServer, registry);
    }

    private static SSLContext buildSslContext(RemoteJmxConfig config) throws IOException {
        try {
            KeyStore keyStore = KeyStore.getInstance(
                    config.keyStoreType() == null || config.keyStoreType().isBlank()
                            ? "PKCS12" : config.keyStoreType());
            try (InputStream in = Files.newInputStream(config.keyStore())) {
                keyStore.load(in, config.keyStorePassword().toCharArray());
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(keyStore, config.keyPassword().toCharArray());

            TrustManagerFactory tmf = null;
            if (config.trustStore() != null) {
                KeyStore trustStore = KeyStore.getInstance(
                        config.trustStoreType() == null || config.trustStoreType().isBlank()
                                ? "PKCS12" : config.trustStoreType());
                char[] pass = config.trustStorePassword() == null
                        ? new char[0] : config.trustStorePassword().toCharArray();
                try (InputStream in = Files.newInputStream(config.trustStore())) {
                    trustStore.load(in, pass);
                }
                tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                tmf.init(trustStore);
            }
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(kmf.getKeyManagers(), tmf == null ? null : tmf.getTrustManagers(), null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new IOException("Failed to build JMX TLS SSLContext: " + e.getMessage(), e);
        }
    }

    /** 绑定到指定地址的明文 RMIServerSocketFactory（避免 RMI 默认 0.0.0.0 监听）。 */
    private static java.rmi.server.RMIServerSocketFactory bindServerSocketFactory(String bind) {
        return port -> {
            ServerSocket socket = new ServerSocket();
            try {
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(bind, port));
                return socket;
            } catch (IOException | RuntimeException e) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // best effort
                }
                throw e;
            }
        };
    }

    /** 绑定到指定地址 + 指定 SSLContext（含可选客户端证书要求）的 TLS RMIServerSocketFactory。 */
    private static java.rmi.server.RMIServerSocketFactory sslBindServerSocketFactory(
            SSLContext sslContext, boolean needClientAuth, String bind) {
        return port -> {
            SSLServerSocket socket = (SSLServerSocket) sslContext.getServerSocketFactory().createServerSocket();
            try {
                socket.setNeedClientAuth(needClientAuth);
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(bind, port));
                return socket;
            } catch (IOException | RuntimeException e) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // best effort
                }
                throw e;
            }
        };
    }

    /** 客户端连接用的完整 JMXServiceURL（{@code service:jmx:rmi://host:rmiPort/jndi/rmi://host:port/jmxrmi}）。 */
    public String serviceUrl() {
        return config.serviceUrl();
    }

    public RemoteJmxConfig config() {
        return config;
    }

    /** 连接器是否仍处于活动状态。 */
    public boolean isActive() {
        return connectorServer.isActive();
    }

    /** 停止连接器并释放 RMI 端口（幂等）。 */
    public void stop() {
        try {
            if (connectorServer != null && connectorServer.isActive()) {
                connectorServer.stop();
            }
        } catch (IOException e) {
            LOG.warn("Failed to stop remote JMX connector server: {}", e.toString());
        }
        try {
            if (registry != null) {
                java.rmi.server.UnicastRemoteObject.unexportObject(registry, true);
            }
        } catch (Exception e) {
            LOG.debug("Failed to unexport JMX RMI registry: {}", e.toString());
        }
    }
}
