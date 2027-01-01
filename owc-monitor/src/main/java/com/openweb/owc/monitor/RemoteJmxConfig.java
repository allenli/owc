package com.openweb.owc.monitor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import com.openweb.owc.core.config.ConfigException;
import com.openweb.owc.core.config.ConfigNode;

/**
 * 远程 JMX（RMI）配置：{@code server.json} 的 {@code management.jmx.*}。
 *
 * <p>默认关闭（{@code management.jmx.enabled=false}）。开启后要求：</p>
 * <ul>
 *   <li>认证必做：{@code management.jmx.passwordFile} + {@code management.jmx.accessFile} 均必填且文件存在；</li>
 *   <li>端口：{@code management.jmx.port}（RMI 注册表端口，默认 1099）、{@code management.jmx.rmiPort}
 *       （RMI 服务对象端口，默认 port+1；必须不同于 port）；</li>
 *   <li>绑定：{@code management.jmx.bind}（默认 127.0.0.1）；非回环地址必须同时开启 {@code ssl=true}；</li>
 *   <li>TLS：{@code management.jmx.ssl=true} 时 {@code keyStore}（PKCS12）与 {@code keyStorePassword} 必填；
 *       {@code keyPassword} 省略/空串/纯空白回退 {@code keyStorePassword}；
 *       {@code trustStore}/<code>trustStorePassword</code> 可选（{@code clientAuth=need} 时必填）；</li>
 *   <li>相对路径（passwordFile/accessFile/keyStore/trustStore）相对 baseDir 解析。</li>
 * </ul>
 */
public final class RemoteJmxConfig {

    private final boolean enabled;
    private final String bind;
    private final int port;
    private final int rmiPort;
    private final boolean ssl;
    private final Path passwordFile;
    private final Path accessFile;
    private final Path keyStore;
    private final String keyStoreType;
    private final String keyStorePassword;
    private final String keyPassword;
    private final Path trustStore;
    private final String trustStoreType;
    private final String trustStorePassword;
    private final boolean needClientAuth;

    private RemoteJmxConfig(boolean enabled, String bind, int port, int rmiPort, boolean ssl,
                            Path passwordFile, Path accessFile, Path keyStore, String keyStoreType,
                            String keyStorePassword, String keyPassword, Path trustStore, String trustStoreType,
                            String trustStorePassword, boolean needClientAuth) {
        this.enabled = enabled;
        this.bind = bind;
        this.port = port;
        this.rmiPort = rmiPort;
        this.ssl = ssl;
        this.passwordFile = passwordFile;
        this.accessFile = accessFile;
        this.keyStore = keyStore;
        this.keyStoreType = keyStoreType;
        this.keyStorePassword = keyStorePassword;
        this.keyPassword = keyPassword;
        this.trustStore = trustStore;
        this.trustStoreType = trustStoreType;
        this.trustStorePassword = trustStorePassword;
        this.needClientAuth = needClientAuth;
    }

    /**
     * 从 {@code server.json} 读取并校验 {@code management.jmx.*}（disabled 时只读 enabled，不校验其余键）。
     * 校验失败 → {@link ConfigException}（启动 fail-fast）。
     */
    public static RemoteJmxConfig from(ConfigNode root, Path baseDir) throws ConfigException {
        ConfigNode jmx = root.child("management").child("jmx");
        boolean enabled = jmx.flag("enabled", false);
        if (!enabled) {
            return new RemoteJmxConfig(false, "127.0.0.1", 1099, 1100, false,
                    null, null, null, "PKCS12", null, null, null, "PKCS12", null, false);
        }

        String bind = jmx.text("bind", "127.0.0.1").trim();
        if (bind.isEmpty()) {
            throw new ConfigException("management.jmx.bind must not be empty");
        }
        int port = jmx.number("port", 1099);
        if (port < 1 || port > 65535) {
            throw new ConfigException("management.jmx.port must be in 1..65535, got " + port);
        }
        int rmiPort;
        if (jmx.exists("rmiPort")) {
            rmiPort = jmx.number("rmiPort", 0);
        } else {
            rmiPort = port == 65535 ? 65534 : port + 1;
        }
        if (rmiPort < 1 || rmiPort > 65535) {
            throw new ConfigException("management.jmx.rmiPort must be in 1..65535, got " + rmiPort);
        }
        if (rmiPort == port) {
            throw new ConfigException("management.jmx.rmiPort must differ from management.jmx.port (both "
                    + port + "); use two distinct ports for RMI registry and RMI server object");
        }

        boolean ssl = jmx.flag("ssl", false);

        Path passwordFile = requiredFile(jmx, baseDir, "passwordFile",
                "management.jmx.passwordFile is required when management.jmx.enabled=true (JMX password file, "
                        + "\"user password\" per line)");
        Path accessFile = requiredFile(jmx, baseDir, "accessFile",
                "management.jmx.accessFile is required when management.jmx.enabled=true (JMX access file, "
                        + "\"user readonly|readwrite\" per line)");

        boolean loopback = isLoopback(bind);
        if (!loopback && !ssl) {
            throw new ConfigException("management.jmx.bind=" + bind + " is non-loopback; remote JMX on a "
                    + "non-loopback address requires management.jmx.ssl=true (TLS) and authentication files");
        }

        Path keyStore = null;
        String keyStoreType = "PKCS12";
        String keyStorePassword = null;
        String keyPassword = null;
        Path trustStore = null;
        String trustStoreType = "PKCS12";
        String trustStorePassword = null;
        boolean needClientAuth = false;
        if (ssl) {
            keyStore = requiredFile(jmx, baseDir, "keyStore",
                    "management.jmx.keyStore is required when management.jmx.ssl=true (PKCS12 keystore for the "
                            + "RMI server certificate)");
            keyStoreType = jmx.text("keyStoreType", "PKCS12").trim();
            keyStorePassword = jmx.text("keyStorePassword", null);
            if (keyStorePassword == null || keyStorePassword.isEmpty()) {
                throw new ConfigException("management.jmx.keyStorePassword is required when management.jmx.ssl=true");
            }
            keyPassword = blankToNull(jmx.text("keyPassword", null));
            String clientAuth = jmx.text("clientAuth", "none").trim().toLowerCase(Locale.ROOT);
            if (!"none".equals(clientAuth) && !"need".equals(clientAuth)) {
                throw new ConfigException("management.jmx.clientAuth must be none|need, got \"" + clientAuth + "\"");
            }
            needClientAuth = "need".equals(clientAuth);
            String trustStoreRaw = jmx.text("trustStore", null);
            if (trustStoreRaw != null && !trustStoreRaw.isBlank()) {
                trustStore = resolveFile(baseDir, trustStoreRaw, "management.jmx.trustStore");
                if (!Files.isRegularFile(trustStore) || !Files.isReadable(trustStore)) {
                    throw new ConfigException("management.jmx.trustStore file not found or not readable: "
                            + trustStore);
                }
                trustStoreType = jmx.text("trustStoreType", "PKCS12").trim();
                trustStorePassword = jmx.text("trustStorePassword", null);
            }
            if (needClientAuth && trustStore == null) {
                throw new ConfigException("management.jmx.clientAuth=need requires management.jmx.trustStore");
            }
        }
        return new RemoteJmxConfig(true, bind, port, rmiPort, ssl, passwordFile, accessFile, keyStore, keyStoreType,
                keyStorePassword, keyPassword, trustStore, trustStoreType, trustStorePassword, needClientAuth);
    }

    /** keyPassword 为 null/空串/纯空白时归一为 null（回退 keyStorePassword）；非空口令不 trim。 */
    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static Path requiredFile(ConfigNode jmx, Path baseDir, String key, String error)
            throws ConfigException {
        String raw = jmx.text(key, null);
        if (raw == null || raw.isBlank()) {
            throw new ConfigException(error);
        }
        Path path = resolveFile(baseDir, raw, "management.jmx." + key);
        if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new ConfigException("management.jmx." + key + " file not found or not readable: " + path);
        }
        return path;
    }

    private static Path resolveFile(Path baseDir, String raw, String key) {
        Path path = Path.of(raw.trim());
        if (!path.isAbsolute() && baseDir != null) {
            path = baseDir.resolve(path);
        }
        return path.toAbsolutePath().normalize();
    }

    /** 与 ManagementServer.isLoopbackBind 同语义：localhost / 127.* / ::1。 */
    public static boolean isLoopback(String bind) {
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

    public boolean enabled() {
        return enabled;
    }

    public String bind() {
        return bind;
    }

    /** RMI 注册表端口（JMXServiceURL 的 jndi/rmi://host:port/jmxrmi）。 */
    public int port() {
        return port;
    }

    /** RMI 服务对象端口（JMXServiceURL 的 rmi://host:rmiPort 部分）。 */
    public int rmiPort() {
        return rmiPort;
    }

    public boolean ssl() {
        return ssl;
    }

    public Path passwordFile() {
        return passwordFile;
    }

    public Path accessFile() {
        return accessFile;
    }

    public Path keyStore() {
        return keyStore;
    }

    public String keyStoreType() {
        return keyStoreType;
    }

    public String keyStorePassword() {
        return keyStorePassword;
    }

    public String keyPassword() {
        return keyPassword == null || keyPassword.isBlank() ? keyStorePassword : keyPassword;
    }

    public Path trustStore() {
        return trustStore;
    }

    public String trustStoreType() {
        return trustStoreType;
    }

    public String trustStorePassword() {
        return trustStorePassword;
    }

    public boolean needClientAuth() {
        return needClientAuth;
    }

    /**
     * 客户端可用的 JMXServiceURL（host = bind；通配地址 0.0.0.0/:: 时返回本机 127.0.0.1 便于本地测试）。
     */
    public String serviceUrl() {
        String host = bind;
        if ("0.0.0.0".equals(host) || "::".equals(host) || "[::]".equals(host)) {
            host = "127.0.0.1";
        }
        String h = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return "service:jmx:rmi://" + h + ":" + rmiPort + "/jndi/rmi://" + h + ":" + port + "/jmxrmi";
    }
}
