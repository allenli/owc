package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleException;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.session.DefaultSessionManager;
import com.openweb.owc.session.JdbcSessionStore;
import com.openweb.owc.session.Session;
import com.openweb.owc.session.SessionData;
import com.openweb.owc.session.SessionListenerSupport;

/**
 * P2-3：JDBC SessionStore 集成测试。
 *
 * <ul>
 *   <li>DefaultSessionManager + JdbcSessionStore：保存→新 manager/store 恢复（属性/时间/超时）、
 *       invalidate/changeSessionId 维护行、过期不恢复；</li>
 *   <li>OwcServer + {@code session.persistence=jdbc}（server.json 配置）：H2 文件库跨重启恢复、
 *       启动期自动建表、{@code initSchema=false} 预建表、缺 url / 未知 persistence / 不可用驱动 /
 *       缺表 的启动 fail-fast。</li>
 * </ul>
 */
class JdbcSessionPersistenceIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    /** 计数器 Servlet：首次请求 count=1/new=true，恢复后 count=2/new=false。 */
    public static class CounterServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            HttpSession session = req.getSession();
            Integer count = (Integer) session.getAttribute("count");
            count = count == null ? 1 : count + 1;
            session.setAttribute("count", count);
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("count=" + count + ";new=" + session.isNew() + ";id=" + session.getId());
        }
    }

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
    // DefaultSessionManager + JdbcSessionStore（不启动 HTTP）
    // ------------------------------------------------------------------

    private static String memUrl() {
        return "jdbc:h2:mem:owc_jdbc_it_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    }

    private static DefaultSessionManager manager(JdbcSessionStore store) throws Exception {
        DefaultSessionManager m = new DefaultSessionManager();
        m.setSessionStore(store);
        m.setServletContext(null);
        m.setListenerSupport(new SessionListenerSupport() {
        });
        m.init();
        m.start();
        return m;
    }

    private static void close(DefaultSessionManager m) throws Exception {
        if (m.getState() == LifecycleState.STARTED) {
            m.stop();
        }
        m.destroy();
    }

    @Test
    void defaultSessionManagerSavesAndRestoresThroughJdbcStore() throws Exception {
        String url = memUrl();
        JdbcSessionStore store1 = new JdbcSessionStore(url, "sa", "", "owc_sessions", true);
        DefaultSessionManager m1 = manager(store1);

        Session session = m1.createSession();
        session.setAttribute("user", "alice");
        session.setAttribute("counter", 7);
        session.setMaxInactiveInterval(600);
        long creationTime = session.creationTime();
        String id = session.id();

        m1.backgroundProcess();
        assertThat(store1.load(id)).isNotNull();
        close(m1);

        // 新的 store 实例（模拟另一节点/重启）读取同一数据库
        JdbcSessionStore store2 = new JdbcSessionStore(url, "sa", "", "owc_sessions", true);
        DefaultSessionManager m2 = manager(store2);
        assertThat(m2.activeSessions()).isEqualTo(1);
        Session restored = m2.findSession(id);
        assertThat(restored).isNotNull();
        assertThat(restored.getAttribute("user")).isEqualTo("alice");
        assertThat(restored.getAttribute("counter")).isEqualTo(7);
        assertThat(restored.creationTime()).isEqualTo(creationTime);
        assertThat(restored.maxInactiveInterval()).isEqualTo(600);
        close(m2);
    }

    @Test
    void invalidateAndChangeSessionIdMaintainJdbcRows() throws Exception {
        String url = memUrl();
        JdbcSessionStore store = new JdbcSessionStore(url, "sa", "", "owc_sessions", true);
        DefaultSessionManager m = manager(store);

        Session first = m.createSession();
        first.setAttribute("k", "v");
        m.backgroundProcess();
        assertThat(store.load(first.id())).isNotNull();

        m.removeSession(first.id());
        assertThat(m.activeSessions()).isZero();
        assertThat(store.load(first.id())).isNull();

        Session second = m.createSession();
        second.setAttribute("a", "b");
        m.backgroundProcess();
        String oldId = second.id();
        assertThat(store.load(oldId)).isNotNull();

        m.changeSessionId(second);
        String newId = second.id();
        assertThat(newId).isNotEqualTo(oldId);
        assertThat(store.load(oldId)).isNull();
        assertThat(store.load(newId)).isNotNull();
        assertThat(store.loadAll()).extracting(SessionData::id).containsExactly(newId);
        close(m);
    }

    @Test
    void expiredSessionIsNotRestoredAndRowIsRemoved() throws Exception {
        String url = memUrl();
        JdbcSessionStore store = new JdbcSessionStore(url, "sa", "", "owc_sessions", true);
        long now = System.currentTimeMillis();
        String id = "AAAAAAAAAAAAAAAAAAAAAA"; // 22 字符（SecureRandomSessionIdGenerator 合法形状）
        store.save(new SessionData(id, now - 5000, now - 5000, 1, Map.of("k", "v")));

        DefaultSessionManager m = manager(store);
        assertThat(m.activeSessions()).isZero();
        assertThat(m.findSession(id)).isNull();
        assertThat(store.load(id)).isNull();
        close(m);
    }

    // ------------------------------------------------------------------
    // OwcServer + session.persistence=jdbc（真实 HTTP + server.json 配置）
    // ------------------------------------------------------------------

    private static String jdbcConfig(String url, String user, String password, String table, boolean initSchema) {
        String escapedUrl = url.replace("\\", "\\\\").replace("\"", "\\\"");
        return """
                { "session": { "persistence": "jdbc", "jdbc": {
                    "url": "%s",
                    "user": "%s",
                    "password": "%s",
                    "table": "%s",
                    "initSchema": %s
                } } }
                """.formatted(escapedUrl, user, password, table, initSchema);
    }

    private OwcServer startWithConfig(String configJson) throws Exception {
        Path config = tempDir.resolve("server.json");
        Files.writeString(config, configJson, StandardCharsets.UTF_8);
        server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .configFile(config)
                .port(0)
                .webapp(ctx -> ctx.addServlet("sess", CounterServlet.class).addMapping("/sess"))
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
        return server;
    }

    private HttpResponse<String> get(String path, String cookie) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10)).GET();
        if (cookie != null) {
            b.header("Cookie", cookie);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static int queryRowCount(String url, String user, String password, String table) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, password);
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private String fileDbUrl(String name) throws Exception {
        Files.createDirectories(tempDir.resolve("db"));
        return "jdbc:h2:file:" + tempDir.resolve("db").resolve(name).toAbsolutePath();
    }

    @Test
    void sessionSurvivesServerRestartWhenJdbcPersistenceEnabled() throws Exception {
        String dbUrl = fileDbUrl("owc-sessions");
        String config = jdbcConfig(dbUrl, "sa", "owc-test", "owc_sessions", true);

        startWithConfig(config);
        HttpResponse<String> first = get("/sess", null);
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.body()).contains("count=1").contains("new=true");
        String setCookie = first.headers().allValues("set-cookie").stream()
                .filter(v -> v.startsWith("JSESSIONID=")).findFirst().orElseThrow();
        String cookiePair = setCookie.split(";", 2)[0];

        server.stop();
        server.destroy();
        server = null;

        // server.json 装配生效：启动期自动建表，stop 持久化后库中有 1 行
        assertThat(queryRowCount(dbUrl, "sa", "owc-test", "owc_sessions")).isEqualTo(1);

        // 重启（同一 baseDir / 同一 config / 同一 H2 文件库）
        startWithConfig(config);
        HttpResponse<String> second = get("/sess", cookiePair);
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.body()).contains("count=2").contains("new=false");
        assertThat(second.body()).contains("id=" + cookiePair.substring("JSESSIONID=".length()));
    }

    @Test
    void serverUsesPrecreatedTableWhenInitSchemaFalse() throws Exception {
        String dbUrl = fileDbUrl("owc-precreated");
        try (Connection c = DriverManager.getConnection(dbUrl, "sa", "owc-test");
             Statement s = c.createStatement()) {
            s.execute("CREATE TABLE custom_sessions (session_id VARCHAR(128) PRIMARY KEY, "
                    + "data BLOB NOT NULL, updated_at BIGINT NOT NULL)");
        }
        startWithConfig(jdbcConfig(dbUrl, "sa", "owc-test", "custom_sessions", false));
        HttpResponse<String> response = get("/sess", null);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("count=1").contains("new=true");
        // 会话在 stop 时持久化（与 FileSessionStore 集成测试同一时序）
        server.stop();
        server.destroy();
        server = null;
        assertThat(queryRowCount(dbUrl, "sa", "owc-test", "custom_sessions")).isEqualTo(1);
    }

    @Test
    void missingJdbcUrlFailsStartupFast() throws Exception {
        Path config = tempDir.resolve("server.json");
        Files.writeString(config, "{ \"session\": { \"persistence\": \"jdbc\" } }", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> OwcServerBuilder.create()
                .baseDir(tempDir)
                .configFile(config)
                .port(0)
                .webapp(ctx -> ctx.addServlet("sess", CounterServlet.class).addMapping("/sess"))
                .start())
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("session.jdbc.url")
                .hasMessageContaining("session.persistence=jdbc");
    }

    @Test
    void unknownSessionPersistenceFailsStartupFast() throws Exception {
        Path config = tempDir.resolve("server.json");
        Files.writeString(config, "{ \"session\": { \"persistence\": \"redis\" } }", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> OwcServerBuilder.create()
                .baseDir(tempDir)
                .configFile(config)
                .port(0)
                .webapp(ctx -> ctx.addServlet("sess", CounterServlet.class).addMapping("/sess"))
                .start())
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("session.persistence must be one of memory|file|jdbc");
    }

    @Test
    void unavailableJdbcDriverFailsStartupFastInsteadOfFallingBackToMemory() throws Exception {
        Path config = tempDir.resolve("server.json");
        Files.writeString(config, jdbcConfig("jdbc:owc-nonexistent:db", "sa", "", "owc_sessions", true),
                StandardCharsets.UTF_8);
        assertThatThrownBy(() -> OwcServerBuilder.create()
                .baseDir(tempDir)
                .configFile(config)
                .port(0)
                .webapp(ctx -> ctx.addServlet("sess", CounterServlet.class).addMapping("/sess"))
                .start())
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("JDBC session store initialization failed");
    }

    @Test
    void initSchemaFalseWithoutTableFailsStartupFast() throws Exception {
        String dbUrl = fileDbUrl("owc-missing-table");
        Path config = tempDir.resolve("server.json");
        Files.writeString(config, jdbcConfig(dbUrl, "sa", "", "owc_sessions", false), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> OwcServerBuilder.create()
                .baseDir(tempDir)
                .configFile(config)
                .port(0)
                .webapp(ctx -> ctx.addServlet("sess", CounterServlet.class).addMapping("/sess"))
                .start())
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("JDBC session store initialization failed")
                .hasMessageContaining("owc_sessions");
    }
}
