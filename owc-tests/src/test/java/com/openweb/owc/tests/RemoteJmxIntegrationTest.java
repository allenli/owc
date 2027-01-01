package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.KeyStore;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;

import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.openmbean.TabularData;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleException;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * 远程 JMX（RMI + password/access 文件认证 + 可选 TLS）端到端测试。
 *
 * <p>覆盖：开启后用凭据连接并读取 {@code owc:type=Metrics,port=...} MBean（ServerInfo/Metrics）、
 * 错凭据拒绝、viewer 只读、TLS 模式（自签证书 + trustStore 客户端）连接成功、stop 后端口释放、
 * 配置错误启动 fail-fast、默认关闭。</p>
 */
class RemoteJmxIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private Path baseDir;
    private int port;
    private int rmiPort;
    private String serviceUrl;

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                server.destroy();
            }
        }
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private void writeAuthFiles() throws Exception {
        Path conf = baseDir.resolve("conf");
        Files.createDirectories(conf);
        Path pw = conf.resolve("jmx.password");
        Path ac = conf.resolve("jmx.access");
        Files.writeString(pw, "admin admin-secret\nviewer viewer-secret\n", StandardCharsets.UTF_8);
        Files.writeString(ac, "admin readwrite\nviewer readonly\n", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(pw, EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE));
        Files.setPosixFilePermissions(ac, EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE));
    }

    private OwcServer startJmx(String extraJmxFields) throws Exception {
        baseDir = tempDir.resolve("base");
        writeAuthFiles();
        port = freePort();
        do {
            rmiPort = freePort();
        } while (rmiPort == port);
        String jmx = "\"enabled\": true, \"bind\": \"127.0.0.1\", \"port\": " + port
                + ", \"rmiPort\": " + rmiPort
                + ", \"passwordFile\": \"conf/jmx.password\", \"accessFile\": \"conf/jmx.access\""
                + (extraJmxFields == null ? "" : ", " + extraJmxFields);
        Files.writeString(baseDir.resolve("conf").resolve("server.json"),
                "{\"management\": {\"jmx\": {" + jmx + "}}}", StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(baseDir).port(0).start();
        serviceUrl = server.remoteJmx().serviceUrl();
        assertThat(serviceUrl).isEqualTo("service:jmx:rmi://127.0.0.1:" + rmiPort
                + "/jndi/rmi://127.0.0.1:" + port + "/jmxrmi");
        return server;
    }

    private JMXConnector connect(String url, String user, String password) throws Exception {
        Map<String, Object> env = new HashMap<>();
        env.put(JMXConnector.CREDENTIALS, new String[] {user, password});
        return JMXConnectorFactory.connect(new JMXServiceURL(url), env);
    }

    private ObjectName metricsName() throws Exception {
        return new ObjectName("owc:type=Metrics,port=" + server.port());
    }

    private static void assertBindable(int port) throws Exception {
        // RMI 卸载/关闭是异步的：CI 上 server.stop() 返回后端口可能仍在关闭中，短暂轮询等待释放；
        // 5s 内始终不可绑定才判定未释放（不降低「stop 必须释放端口」的语义）。
        long deadline = System.currentTimeMillis() + 5_000L;
        IOException last = null;
        while (System.currentTimeMillis() < deadline) {
            try (ServerSocket s = new ServerSocket()) {
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress("127.0.0.1", port));
                return;
            } catch (IOException e) {
                last = e;
            }
            Thread.sleep(25L);
        }
        throw last != null ? last : new IOException("port " + port + " not bindable");
    }

    private void keytool(String... args) throws Exception {
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        String[] cmd = new String[args.length + 1];
        cmd[0] = keytool;
        System.arraycopy(args, 0, cmd, 1, args.length);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = process.waitFor();
        assertThat(rc).as("keytool " + String.join(" ", args) + ": " + output).isZero();
    }

    private static SSLContext trustContext(Path trustStore, String password) throws Exception {
        KeyStore ts = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(trustStore)) {
            ts.load(in, password.toCharArray());
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ts);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    // ------------------------------------------------------------------
    // 1. 认证 + MBean 读取 + 错凭据 + stop 释放端口
    // ------------------------------------------------------------------

    @Test
    void remoteJmxAuthenticatesAndExposesMetricsMBean() throws Exception {
        startJmx(null);
        assertThat(server.remoteJmx()).isNotNull();
        assertThat(server.remoteJmx().isActive()).isTrue();

        // 正确凭据（admin readwrite）：连接并读取 OWC MBean
        try (JMXConnector connector = connect(serviceUrl, "admin", "admin-secret")) {
            MBeanServerConnection mbsc = connector.getMBeanServerConnection();
            assertThat(String.valueOf(mbsc.getAttribute(metricsName(), "ServerInfo")))
                    .contains("OpenWeb Container");
            TabularData table = (TabularData) mbsc.getAttribute(metricsName(), "Metrics");
            assertThat(table.size()).isGreaterThan(3);
            // MBean 的 Metrics 属性应包含 OWC 指标（如 JVM 线程数）
            boolean hasJvmThreads = false;
            for (Object rowValue : table.values()) {
                javax.management.openmbean.CompositeData row =
                        (javax.management.openmbean.CompositeData) rowValue;
                if ("owc.jvm.threads.live".equals(String.valueOf(row.get("key")))) {
                    hasJvmThreads = true;
                }
            }
            assertThat(hasJvmThreads).isTrue();
        }

        // viewer（read）：只读可连、可读 ServerInfo
        try (JMXConnector viewer = connect(serviceUrl, "viewer", "viewer-secret")) {
            assertThat(String.valueOf(viewer.getMBeanServerConnection()
                    .getAttribute(metricsName(), "ServerInfo"))).contains("OpenWeb Container");
        }

        // 错凭据 → 拒绝（不泄漏 MBean）
        assertThatThrownBy(() -> {
            try (JMXConnector bad = connect(serviceUrl, "admin", "wrong-secret")) {
                bad.getMBeanServerConnection().getDefaultDomain();
            }
        }).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> {
            try (JMXConnector bad = connect(serviceUrl, "nobody", "admin-secret")) {
                bad.getMBeanServerConnection().getDefaultDomain();
            }
        }).isInstanceOf(Exception.class);

        // stop → JMX 关闭、端口释放、再连接失败
        server.stop();
        assertThat(server.remoteJmx()).isNull();
        assertBindable(port);
        assertBindable(rmiPort);
        assertThatThrownBy(() -> {
            try (JMXConnector after = connect(serviceUrl, "admin", "admin-secret")) {
                after.getMBeanServerConnection().getDefaultDomain();
            }
        }).isInstanceOf(Exception.class);
    }

    // ------------------------------------------------------------------
    // 2. TLS：keyStore/trustStore 握手成功
    // ------------------------------------------------------------------

    @Test
    void remoteJmxWithTlsConnectsUsingTrustStore() throws Exception {
        baseDir = tempDir.resolve("base");
        writeAuthFiles();
        Path conf = baseDir.resolve("conf");
        Path keyStore = conf.resolve("jmx-server.p12");
        Path cert = conf.resolve("jmx-server.cer");
        Path trustStore = conf.resolve("jmx-trust.p12");
        String keyPass = "s3cret-jmx";
        String trustPass = "trustpass";
        keytool("-genkeypair", "-alias", "jmx", "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "365", "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost,ip:127.0.0.1",
                "-keystore", keyStore.toString(), "-storetype", "PKCS12",
                "-storepass", keyPass, "-keypass", keyPass, "-noprompt");
        keytool("-exportcert", "-alias", "jmx", "-keystore", keyStore.toString(),
                "-storepass", keyPass, "-file", cert.toString());
        keytool("-importcert", "-alias", "jmx", "-file", cert.toString(),
                "-keystore", trustStore.toString(), "-storetype", "PKCS12",
                "-storepass", trustPass, "-noprompt");

        port = freePort();
        do {
            rmiPort = freePort();
        } while (rmiPort == port);
        Files.writeString(conf.resolve("server.json"),
                "{\"management\": {\"jmx\": {\"enabled\": true, \"bind\": \"127.0.0.1\","
                        + " \"port\": " + port + ", \"rmiPort\": " + rmiPort + ", \"ssl\": true,"
                        + " \"keyStore\": \"conf/jmx-server.p12\", \"keyStorePassword\": \"" + keyPass + "\","
                        + " \"passwordFile\": \"conf/jmx.password\", \"accessFile\": \"conf/jmx.access\"}}}",
                StandardCharsets.UTF_8);
        // SslRMIClientSocketFactory 使用客户端默认 SSLContext（此处设为信任服务端证书的 trustStore）；
        // 需在首次使用 SslRMIClientSocketFactory/默认 SSLSocketFactory 之前设置（JDK 会缓存默认工厂）。
        SSLContext original = SSLContext.getDefault();
        SSLContext.setDefault(trustContext(trustStore, trustPass));
        try {
            server = OwcServerBuilder.create().baseDir(baseDir).port(0).start();
            assertThat(server.remoteJmx()).isNotNull();
            assertThat(server.remoteJmx().config().ssl()).isTrue();
            try (JMXConnector connector = connect(server.remoteJmx().serviceUrl(), "admin", "admin-secret")) {
                MBeanServerConnection mbsc = connector.getMBeanServerConnection();
                assertThat(String.valueOf(mbsc.getAttribute(metricsName(), "ServerInfo")))
                        .contains("OpenWeb Container");
                assertThat((TabularData) mbsc.getAttribute(metricsName(), "Metrics")).isNotNull();
            }
        } finally {
            SSLContext.setDefault(original);
        }
    }

    // ------------------------------------------------------------------
    // 3. 校验 fail-fast / 默认关闭
    // ------------------------------------------------------------------

    @Test
    void invalidRemoteJmxConfigFailsStartupFast() throws Exception {
        baseDir = tempDir.resolve("bad");
        Path conf = baseDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("server.json"),
                "{\"management\": {\"jmx\": {\"enabled\": true, \"port\": 19099}}}",
                StandardCharsets.UTF_8);
        assertThatThrownBy(() -> OwcServerBuilder.create().baseDir(baseDir).port(0).start())
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("management.jmx.passwordFile");

        // 非回环 bind 无 TLS → fail-fast
        Path base2 = tempDir.resolve("bad2");
        Path conf2 = base2.resolve("conf");
        Files.createDirectories(conf2);
        Files.writeString(conf2.resolve("jmx.password"), "admin admin-secret\n", StandardCharsets.UTF_8);
        Files.writeString(conf2.resolve("jmx.access"), "admin readwrite\n", StandardCharsets.UTF_8);
        Files.writeString(conf2.resolve("server.json"),
                "{\"management\": {\"jmx\": {\"enabled\": true, \"bind\": \"0.0.0.0\", \"port\": 19099, "
                        + "\"passwordFile\": \"conf/jmx.password\", \"accessFile\": \"conf/jmx.access\"}}}",
                StandardCharsets.UTF_8);
        assertThatThrownBy(() -> OwcServerBuilder.create().baseDir(base2).port(0).start())
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("non-loopback");
    }

    @Test
    void remoteJmxIsDisabledByDefault() throws Exception {
        baseDir = tempDir.resolve("plain");
        Files.createDirectories(baseDir.resolve("conf"));
        server = OwcServerBuilder.create().baseDir(baseDir).port(0).start();
        assertThat(server.remoteJmx()).isNull();
    }
}
