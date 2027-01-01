package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.deployer.DeploymentState;
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.WFrame;
import com.openweb.owc.tests.WebSocketEnhancementIntegrationTest.WsClient;

/**
 * WebSocket 2.1 WAR 部署集成（服务端）：{@code @ServerEndpoint} / {@code ServerApplicationConfig}
 * 扫描与注册、每 Context 独立 {@code WsServerContainer}、非法 WAR 部署 FAILED（negdep）、
 * {@code @PathParam}、编码器/解码器、程序化 {@code ServerEndpointConfig} 端点、卸载清理。
 *
 * <p>客户端使用测试内 raw socket（{@link WsClient}），不依赖 WebSocket 客户端容器实现。</p>
 */
class WebSocketWarDeploymentIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private Path baseDir;
    private Path appBase;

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

    private void start() throws Exception {
        baseDir = tempDir.resolve("base");
        appBase = baseDir.resolve("apps");
        Files.createDirectories(appBase);
        server = OwcServerBuilder.create().baseDir(baseDir).port(0).deploy(appBase)
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
    }

    private static void awaitStatus(OwcServer server, String contextPath, DeploymentState expected)
            throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        DeploymentState state = null;
        while (System.currentTimeMillis() < deadline) {
            state = server.deployer().status(contextPath).state();
            if (state == expected) {
                return;
            }
            Thread.sleep(50);
        }
        assertThat(state).as("deployment state for " + contextPath).isEqualTo(expected);
    }

    private Path compile(String key, Map<String, String> sources) throws Exception {
        Path srcDir = tempDir.resolve("src").resolve(key);
        Path outDir = tempDir.resolve("classes").resolve(key);
        Files.createDirectories(outDir);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("JDK compiler not available");
        }
        List<String> args = new ArrayList<>();
        args.add("-d");
        args.add(outDir.toString());
        args.add("-classpath");
        args.add(System.getProperty("java.class.path"));
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            Path file = srcDir.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
            args.add(file.toString());
        }
        int rc = compiler.run(null, null, null, args.toArray(new String[0]));
        assertThat(rc).as("javac exit code for " + key).isZero();
        return outDir;
    }

    private static void put(ZipOutputStream out, String name, byte[] bytes) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        out.write(bytes);
        out.closeEntry();
    }

    private Path buildWar(String name, Path classesDir) throws IOException {
        if (appBase == null) {
            baseDir = tempDir.resolve("base");
            appBase = baseDir.resolve("apps");
            Files.createDirectories(appBase);
        }
        Path war = appBase.resolve(name + ".war");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(war))) {
            try (var stream = Files.walk(classesDir)) {
                for (Path file : stream.filter(Files::isRegularFile).sorted().toList()) {
                    String entry = "WEB-INF/classes/"
                            + classesDir.relativize(file).toString().replace('\\', '/');
                    put(out, entry, Files.readAllBytes(file));
                }
            }
        }
        return war;
    }

    // ------------------------------------------------------------------
    // 1) 注解端点 + @PathParam + Encoder/Decoder
    // ------------------------------------------------------------------

    private static final String VALID_SOURCES_ECHO = """
            package warapp;
            import jakarta.websocket.OnMessage;
            import jakarta.websocket.server.ServerEndpoint;
            @ServerEndpoint("/echo")
            public class EchoEndpoint {
                @OnMessage
                public String echo(String message) { return "echo:" + message; }
            }
            """;

    private static final String VALID_SOURCES_PATH = """
            package warapp;
            import jakarta.websocket.OnMessage;
            import jakarta.websocket.Session;
            import jakarta.websocket.server.PathParam;
            import jakarta.websocket.server.ServerEndpoint;
            @ServerEndpoint("/hello/{name}")
            public class PathEndpoint {
                @OnMessage
                public String echo(@PathParam("name") String name, String message, Session session) {
                    return name + ":" + message + ":" + session.getPathParameters().get("name");
                }
            }
            """;

    private static final String VALID_SOURCES_CODEC = """
            package warapp;
            import jakarta.websocket.DecodeException;
            import jakarta.websocket.Decoder;
            import jakarta.websocket.EncodeException;
            import jakarta.websocket.Encoder;
            import jakarta.websocket.OnMessage;
            import jakarta.websocket.server.ServerEndpoint;
            @ServerEndpoint(value = "/codec", encoders = BeanEncoder.class, decoders = BeanDecoder.class)
            public class CodecEndpoint {
                @OnMessage
                public Bean echo(Bean bean) { return bean; }
            }
            """;

    private static final String VALID_SOURCES_BEAN = """
            package warapp;
            public class Bean {
                public final String value;
                public Bean(String value) { this.value = value; }
            }
            """;

    @Test
    void validWarDeploysAnnotatedPathParamAndCodecEndpoints() throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("warapp/EchoEndpoint.java", VALID_SOURCES_ECHO);
        sources.put("warapp/PathEndpoint.java", VALID_SOURCES_PATH);
        sources.put("warapp/CodecEndpoint.java", VALID_SOURCES_CODEC);
        sources.put("warapp/Bean.java", VALID_SOURCES_BEAN);
        // BeanEncoder / BeanDecoder 拆成两个文件（Java 只允许一个 public 顶层类/文件）
        sources.put("warapp/BeanEncoder.java", """
                package warapp;
                import jakarta.websocket.EncodeException;
                import jakarta.websocket.Encoder;
                public class BeanEncoder implements Encoder.Text<Bean> {
                    @Override public String encode(Bean bean) throws EncodeException {
                        return "encoded:" + bean.value;
                    }
                }
                """);
        sources.put("warapp/BeanDecoder.java", """
                package warapp;
                import jakarta.websocket.DecodeException;
                import jakarta.websocket.Decoder;
                public class BeanDecoder implements Decoder.Text<Bean> {
                    @Override public Bean decode(String s) throws DecodeException { return new Bean(s); }
                    @Override public boolean willDecode(String s) { return s != null; }
                }
                """);
        Path classes = compile("valid", sources);
        buildWar("ws-valid-a", classes);
        start();

        assertThat(server.deployer().status("/ws-valid-a").state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(server.websocket().contextContainer("/ws-valid-a")).isNotNull();

        try (WsClient ws = new WsClient(server.port(), "/ws-valid-a/echo", null)) {
            assertThat(ws.status).startsWith("HTTP/1.1 101");
            ws.sendText("hello");
            WFrame reply = ws.readFrame();
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(reply.text()).isEqualTo("echo:hello");
        }
        try (WsClient ws = new WsClient(server.port(), "/ws-valid-a/hello/world", null)) {
            assertThat(ws.status).startsWith("HTTP/1.1 101");
            ws.sendText("hi");
            assertThat(ws.readFrame().text()).isEqualTo("world:hi:world");
        }
        try (WsClient ws = new WsClient(server.port(), "/ws-valid-a/codec", null)) {
            assertThat(ws.status).startsWith("HTTP/1.1 101");
            ws.sendText("abc");
            assertThat(ws.readFrame().text()).isEqualTo("encoded:abc");
        }
        try (WsClient ws = new WsClient(server.port(), "/ws-valid-a/no-such-endpoint", null)) {
            assertThat(ws.status).startsWith("HTTP/1.1 404");
        }
    }

    // ------------------------------------------------------------------
    // 2) ServerApplicationConfig + 程序化 ServerEndpointConfig 端点
    // ------------------------------------------------------------------

    @Test
    void serverApplicationConfigSelectsAnnotatedAndProgrammaticEndpoints() throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("appcfg/UsedEndpoint.java", """
                package appcfg;
                import jakarta.websocket.OnMessage;
                import jakarta.websocket.server.ServerEndpoint;
                @ServerEndpoint("/used")
                public class UsedEndpoint {
                    @OnMessage public String echo(String m) { return "used:" + m; }
                }
                """);
        sources.put("appcfg/UnusedEndpoint.java", """
                package appcfg;
                import jakarta.websocket.OnMessage;
                import jakarta.websocket.server.ServerEndpoint;
                @ServerEndpoint("/unused")
                public class UnusedEndpoint {
                    @OnMessage public String echo(String m) { return "unused:" + m; }
                }
                """);
        sources.put("appcfg/OtherEndpoint.java", """
                package appcfg;
                import jakarta.websocket.OnMessage;
                import jakarta.websocket.server.ServerEndpoint;
                @ServerEndpoint("/other")
                public class OtherEndpoint {
                    @OnMessage public String echo(String m) { return "other:" + m; }
                }
                """);
        sources.put("appcfg/ConfigEndpoint.java", """
                package appcfg;
                import java.io.IOException;
                import jakarta.websocket.Endpoint;
                import jakarta.websocket.EndpointConfig;
                import jakarta.websocket.MessageHandler;
                import jakarta.websocket.Session;
                public class ConfigEndpoint extends Endpoint implements MessageHandler.Whole<String> {
                    private Session session;
                    @Override public void onOpen(Session session, EndpointConfig config) {
                        this.session = session;
                        session.addMessageHandler(String.class, this);
                    }
                    @Override public void onMessage(String message) {
                        try {
                            session.getBasicRemote().sendText("configured:" + message);
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    }
                }
                """);
        sources.put("appcfg/AppConfig.java", """
                package appcfg;
                import java.util.Set;
                import jakarta.websocket.Endpoint;
                import jakarta.websocket.server.ServerApplicationConfig;
                import jakarta.websocket.server.ServerEndpointConfig;
                public class AppConfig implements ServerApplicationConfig {
                    @Override public Set<ServerEndpointConfig> getEndpointConfigs(
                            Set<Class<? extends Endpoint>> endpointClasses) {
                        return Set.of(ServerEndpointConfig.Builder
                                .create(ConfigEndpoint.class, "/configured").build());
                    }
                    @Override public Set<Class<?>> getAnnotatedEndpointClasses(Set<Class<?>> scanned) {
                        return Set.of(UsedEndpoint.class, OtherEndpoint.class);
                    }
                }
                """);
        Path classes = compile("appcfg", sources);
        buildWar("ws-config", classes);
        start();

        assertThat(server.deployer().status("/ws-config").state()).isEqualTo(DeploymentState.RUNNING);
        try (WsClient ws = new WsClient(server.port(), "/ws-config/used", null)) {
            assertThat(ws.status).startsWith("HTTP/1.1 101");
            ws.sendText("hi");
            assertThat(ws.readFrame().text()).isEqualTo("used:hi");
        }
        try (WsClient ws = new WsClient(server.port(), "/ws-config/other", null)) {
            assertThat(ws.status).startsWith("HTTP/1.1 101");
            ws.sendText("hi");
            assertThat(ws.readFrame().text()).isEqualTo("other:hi");
        }
        try (WsClient ws = new WsClient(server.port(), "/ws-config/configured", null)) {
            assertThat(ws.status).startsWith("HTTP/1.1 101");
            ws.sendText("hi");
            assertThat(ws.readFrame().text()).isEqualTo("configured:hi");
        }
        // getAnnotatedEndpointClasses 未返回的 @ServerEndpoint 不得部署。
        try (WsClient ws = new WsClient(server.port(), "/ws-config/unused", null)) {
            assertThat(ws.status).startsWith("HTTP/1.1 404");
        }
    }

    // ------------------------------------------------------------------
    // 3) negdep：非法 WAR 必须部署 FAILED（negdep 期望行为），合法 WAR 仍 RUNNING
    // ------------------------------------------------------------------

    @Test
    void invalidEndpointWarFailsDeploymentWithClearReason() throws Exception {
        Map<String, String> badPathParam = new LinkedHashMap<>();
        badPathParam.put("bad/BadPathParamEndpoint.java", """
                package bad;
                import java.math.BigDecimal;
                import jakarta.websocket.OnMessage;
                import jakarta.websocket.server.PathParam;
                import jakarta.websocket.server.ServerEndpoint;
                @ServerEndpoint("/bad/{value}")
                public class BadPathParamEndpoint {
                    @OnMessage public String echo(@PathParam("value") BigDecimal value, String m) {
                        return m;
                    }
                }
                """);
        Path badClasses = compile("badpathparam", badPathParam);
        buildWar("ws-bad-pathparam", badClasses);

        Map<String, String> dup = new LinkedHashMap<>();
        dup.put("dup/DupOne.java", """
                package dup;
                import jakarta.websocket.OnMessage;
                import jakarta.websocket.server.ServerEndpoint;
                @ServerEndpoint("/dup")
                public class DupOne {
                    @OnMessage public String echo(String m) { return "one:" + m; }
                }
                """);
        dup.put("dup/DupTwo.java", """
                package dup;
                import jakarta.websocket.OnMessage;
                import jakarta.websocket.server.ServerEndpoint;
                @ServerEndpoint("/dup")
                public class DupTwo {
                    @OnMessage public String echo(String m) { return "two:" + m; }
                }
                """);
        Path dupClasses = compile("dup", dup);
        buildWar("ws-bad-dup", dupClasses);

        start();

        awaitStatus(server, "/ws-bad-pathparam", DeploymentState.FAILED);
        awaitStatus(server, "/ws-bad-dup", DeploymentState.FAILED);
        assertThat(server.deployer().status("/ws-bad-pathparam").message())
                .contains("@PathParam parameter type must be String");
        assertThat(server.deployer().status("/ws-bad-dup").message())
                .contains("Duplicate WebSocket endpoint path: /dup");

        // 部署失败的应用上下文不可用（端点未注册、不可达）。
        assertThat(server.servletContainer().context("/ws-bad-pathparam")).isNull();
        assertThat(server.servletContainer().context("/ws-bad-dup")).isNull();
        try (WsClient ws = new WsClient(server.port(), "/ws-bad-pathparam/bad/x", null)) {
            assertThat(ws.status).startsWith("HTTP/1.1 404");
        }
        try (WsClient ws = new WsClient(server.port(), "/ws-bad-dup/dup", null)) {
            assertThat(ws.status).startsWith("HTTP/1.1 404");
        }
    }

    // ------------------------------------------------------------------
    // 4) 每 webapp 独立容器（同 path 不冲突）+ 卸载清理 + 热部署重载
    // ------------------------------------------------------------------

    @Test
    void contextsAreIsolatedAndUndeployRemovesEndpoints() throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("iso/EchoEndpoint.java", """
                package iso;
                import jakarta.websocket.OnMessage;
                import jakarta.websocket.server.ServerEndpoint;
                @ServerEndpoint("/echo")
                public class EchoEndpoint {
                    @OnMessage public String echo(String m) { return "iso:" + m; }
                }
                """);
        Path classes = compile("iso", sources);
        Path warA = buildWar("ws-iso-a", classes);
        Path warB = appBase.resolve("ws-iso-b.war");
        Files.copy(warA, warB, StandardCopyOption.REPLACE_EXISTING);
        start();

        // 两个 WAR 都注册 "/echo"：若是全局端点表会重复路径失败；独立容器下都应 RUNNING。
        assertThat(server.deployer().status("/ws-iso-a").state()).isEqualTo(DeploymentState.RUNNING);
        assertThat(server.deployer().status("/ws-iso-b").state()).isEqualTo(DeploymentState.RUNNING);
        try (WsClient ws = new WsClient(server.port(), "/ws-iso-a/echo", null)) {
            ws.sendText("a");
            assertThat(ws.readFrame().text()).isEqualTo("iso:a");
        }
        try (WsClient ws = new WsClient(server.port(), "/ws-iso-b/echo", null)) {
            ws.sendText("b");
            assertThat(ws.readFrame().text()).isEqualTo("iso:b");
        }

        // 卸载 A：A 的端点/子容器移除；B 不受影响。
        server.deployer().undeploy("/ws-iso-a");
        assertThat(server.deployer().status("/ws-iso-a").state()).isEqualTo(DeploymentState.UNDEPLOYED);
        assertThat(server.websocket().contextContainer("/ws-iso-a")).isNull();
        try (WsClient ws = new WsClient(server.port(), "/ws-iso-a/echo", null)) {
            assertThat(ws.status).startsWith("HTTP/1.1 404");
        }
        try (WsClient ws = new WsClient(server.port(), "/ws-iso-b/echo", null)) {
            assertThat(ws.status).startsWith("HTTP/1.1 101");
            ws.sendText("after");
            assertThat(ws.readFrame().text()).isEqualTo("iso:after");
        }

        // 重新部署（热部署）：同一 contextPath 重新绑定新容器并恢复端点。
        server.deployer().deploy(warA);
        assertThat(server.deployer().status("/ws-iso-a").state()).isEqualTo(DeploymentState.RUNNING);
        try (WsClient ws = new WsClient(server.port(), "/ws-iso-a/echo", null)) {
            assertThat(ws.status).startsWith("HTTP/1.1 101");
            ws.sendText("again");
            assertThat(ws.readFrame().text()).isEqualTo("iso:again");
        }
    }
}
