package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.openweb.owc.session.JdbcSessionStore;
import com.openweb.owc.session.SessionData;

/**
 * P2-3：JDBC SessionStore 纯存储测试（H2 内存库，仅 test scope；运行时驱动由部署方提供）。
 *
 * <p>覆盖：save/load 往返、覆盖保存、loadAll、delete、clear、未知 id、自动建表、initSchema=false
 * 预建表/缺表、非法 id/表名、损坏行处理、并发写不同/相同会话、DataSource 构造。</p>
 */
class JdbcSessionStoreTest {

    /** 每个测试一个独立 H2 内存库（DB_CLOSE_DELAY=-1：库在 JVM 生命周期内保留，便于多 store 实例共享）。 */
    private static String dbUrl() {
        return "jdbc:h2:mem:owc_jdbc_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    }

    private static JdbcSessionStore store(String url) {
        return new JdbcSessionStore(url, "sa", "", JdbcSessionStore.DEFAULT_TABLE, true);
    }

    private static SessionData data(String id, Map<String, Object> attributes) {
        long now = System.currentTimeMillis();
        return new SessionData(id, now - 1000, now, 600, attributes);
    }

    private static Connection raw(String url) throws Exception {
        return DriverManager.getConnection(url, "sa", "");
    }

    private static int rowCount(String url) throws Exception {
        try (Connection c = raw(url); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM owc_sessions")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static byte[] serialize(Object value) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(value);
        }
        return bytes.toByteArray();
    }

    private static void insertRaw(String url, String id, byte[] payload) throws Exception {
        try (Connection c = raw(url);
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO owc_sessions (session_id, data, updated_at) VALUES (?, ?, ?)")) {
            ps.setString(1, id);
            ps.setBytes(2, payload);
            ps.setLong(3, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    // ------------------------------------------------------------------

    @Test
    void saveAndLoadRoundTripAndUnknownIdReturnsNull() throws Exception {
        String url = dbUrl();
        JdbcSessionStore store = store(url);
        assertThat(store.table()).isEqualTo("owc_sessions");
        assertThat(store.initSchema()).isTrue();

        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("user", "alice");
        attrs.put("count", 42);
        attrs.put("bytes", new byte[] {1, 2, 3, 127, -128});
        attrs.put("roles", new ArrayList<>(List.of("admin", "ops")));
        attrs.put("bean", new SerializableBean("hello", 7));
        SessionData original = new SessionData("sess-roundtrip-1", 1_700_000_000_000L, 1_700_000_123_456L, 600, attrs);

        store.save(original);
        SessionData loaded = store.load(original.id());

        assertThat(loaded).isNotNull();
        assertThat(loaded.id()).isEqualTo(original.id());
        assertThat(loaded.creationTime()).isEqualTo(original.creationTime());
        assertThat(loaded.lastAccessedTime()).isEqualTo(original.lastAccessedTime());
        assertThat(loaded.maxInactiveInterval()).isEqualTo(600);
        assertThat(loaded.attributes()).containsOnlyKeys("user", "count", "bytes", "roles", "bean");
        assertThat(loaded.attributes().get("user")).isEqualTo("alice");
        assertThat(loaded.attributes().get("count")).isEqualTo(42);
        assertThat((byte[]) loaded.attributes().get("bytes")).containsExactly(1, 2, 3, 127, -128);
        assertThat(loaded.attributes().get("roles")).isEqualTo(List.of("admin", "ops"));
        assertThat(loaded.attributes().get("bean")).isEqualTo(new SerializableBean("hello", 7));

        // 未知 id → null（且不创建行）
        assertThat(store.load("sess-unknown-1")).isNull();
        assertThat(store.loadAll()).hasSize(1);
    }

    @Test
    void tableIsCreatedAutomaticallyAndUpdatedAtIsWritten() throws Exception {
        String url = dbUrl();
        JdbcSessionStore store = store(url);
        // 尚未显式 initialize / save：首次 loadAll 即触发自动建表
        assertThat(store.loadAll()).isEmpty();
        assertThat(rowCount(url)).isZero();

        long before = System.currentTimeMillis();
        store.save(data("sess-auto-1", Map.of("k", "v")));
        long after = System.currentTimeMillis();

        try (Connection c = raw(url);
             PreparedStatement ps = c.prepareStatement(
                     "SELECT data, updated_at FROM owc_sessions WHERE session_id = ?")) {
            ps.setString(1, "sess-auto-1");
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBytes(1)).isNotEmpty();
                long updatedAt = rs.getLong(2);
                assertThat(updatedAt).isBetween(before, after);
            }
        }
    }

    @Test
    void explicitInitializeIsIdempotent() throws Exception {
        String url = dbUrl();
        JdbcSessionStore store = store(url);
        store.initialize();
        store.initialize();
        store.save(data("sess-init-1", Map.of("a", 1)));
        store.initialize();
        assertThat(store.load("sess-init-1")).isNotNull();
        assertThat(rowCount(url)).isEqualTo(1);
    }

    @Test
    void overwriteSaveReplacesExistingRowInPlace() throws Exception {
        String url = dbUrl();
        JdbcSessionStore store = store(url);

        store.save(data("sess-overwrite-1", Map.of("version", 1, "keep", "old")));
        SessionData second = data("sess-overwrite-1", Map.of("version", 2));
        store.save(second);

        assertThat(rowCount(url)).isEqualTo(1);
        SessionData loaded = store.load("sess-overwrite-1");
        assertThat(loaded).isNotNull();
        assertThat(loaded.attributes()).containsOnlyKeys("version");
        assertThat(loaded.attributes().get("version")).isEqualTo(2);
        assertThat(store.loadAll()).hasSize(1);
    }

    @Test
    void loadAllReturnsEverySavedSession() throws Exception {
        String url = dbUrl();
        JdbcSessionStore store = store(url);
        store.save(data("sess-a", Map.of("n", "a")));
        store.save(data("sess-b", Map.of("n", "b")));
        store.save(data("sess-c", Map.of("n", "c")));

        List<SessionData> all = store.loadAll();
        assertThat(all).extracting(SessionData::id).containsExactly("sess-a", "sess-b", "sess-c");
        assertThat(all).extracting(d -> d.attributes().get("n")).containsExactly("a", "b", "c");
    }

    @Test
    void loadAllSkipsCorruptRowsAndLoadReportsThemAsIOException() throws Exception {
        String url = dbUrl();
        JdbcSessionStore store = store(url);
        store.save(data("sess-good-1", Map.of("ok", true)));
        store.save(data("sess-good-2", Map.of("ok", true)));

        insertRaw(url, "corrupt_garbage", new byte[] {1, 2, 3, 4, 5});
        insertRaw(url, "corrupt_empty", new byte[0]);
        insertRaw(url, "corrupt_type", serialize("not a SessionData"));
        insertRaw(url, "corrupt_mismatch", serialize(data("other_id", Map.of("x", 1))));

        List<SessionData> all = store.loadAll();
        assertThat(all).extracting(SessionData::id).containsExactly("sess-good-1", "sess-good-2");

        assertThatThrownBy(() -> store.load("corrupt_garbage"))
                .isInstanceOf(IOException.class).hasMessageContaining("corrupt_garbage");
        assertThatThrownBy(() -> store.load("corrupt_empty"))
                .isInstanceOf(IOException.class).hasMessageContaining("corrupt_empty");
        assertThatThrownBy(() -> store.load("corrupt_type"))
                .isInstanceOf(IOException.class).hasMessageContaining("corrupt_type");
        assertThatThrownBy(() -> store.load("corrupt_mismatch"))
                .isInstanceOf(IOException.class).hasMessageContaining("mismatch");
    }

    @Test
    void deleteRemovesOnlyTargetAndIsNoOpForUnknownId() throws Exception {
        String url = dbUrl();
        JdbcSessionStore store = store(url);
        store.save(data("sess-del-1", Map.of("n", 1)));
        store.save(data("sess-del-2", Map.of("n", 2)));

        store.delete("sess-del-1");
        assertThat(store.load("sess-del-1")).isNull();
        assertThat(store.load("sess-del-2")).isNotNull();
        assertThat(rowCount(url)).isEqualTo(1);

        store.delete("sess-del-2");
        store.delete("sess-del-2"); // 不存在无操作
        store.delete("sess-never-existed");
        assertThat(store.loadAll()).isEmpty();
        assertThat(rowCount(url)).isZero();
    }

    @Test
    void clearRemovesAllSessions() throws Exception {
        String url = dbUrl();
        JdbcSessionStore store = store(url);
        store.save(data("sess-clear-1", Map.of("n", 1)));
        store.save(data("sess-clear-2", Map.of("n", 2)));

        store.clear();
        assertThat(store.loadAll()).isEmpty();
        assertThat(store.load("sess-clear-1")).isNull();
        assertThat(rowCount(url)).isZero();

        // clear 后可继续使用
        store.save(data("sess-clear-3", Map.of("n", 3)));
        assertThat(store.load("sess-clear-3")).isNotNull();
    }

    @Test
    void initSchemaFalseUsesPreexistingTable() throws Exception {
        String url = dbUrl();
        try (Connection c = raw(url); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE owc_sessions (session_id VARCHAR(128) PRIMARY KEY, "
                    + "data BLOB NOT NULL, updated_at BIGINT NOT NULL)");
        }
        JdbcSessionStore store = new JdbcSessionStore(url, "sa", "", "owc_sessions", false);
        assertThat(store.initSchema()).isFalse();
        store.initialize(); // 只探测不执行 DDL
        store.save(data("sess-precreated-1", Map.of("n", 1)));
        assertThat(store.load("sess-precreated-1").attributes().get("n")).isEqualTo(1);
        assertThat(store.loadAll()).hasSize(1);
    }

    @Test
    void initSchemaFalseFailsWhenTableIsMissing() throws Exception {
        String url = dbUrl();
        JdbcSessionStore store = new JdbcSessionStore(url, "sa", "", "owc_sessions", false);
        assertThatThrownBy(store::initialize)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("owc_sessions");
        assertThatThrownBy(store::loadAll)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("owc_sessions");
    }

    @Test
    void schemaQualifiedTableNameAndCustomTableWork() throws Exception {
        String url = dbUrl();
        JdbcSessionStore custom = new JdbcSessionStore(url, "sa", "", "public.owc_custom_sessions", true);
        custom.initialize();
        custom.save(data("sess-custom-1", Map.of("n", 1)));
        assertThat(custom.load("sess-custom-1").attributes().get("n")).isEqualTo(1);
        try (Connection c = raw(url); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM owc_custom_sessions")) {
            rs.next();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }
        // 默认表未创建
        assertThatThrownBy(() -> rowCount(url)).isInstanceOf(Exception.class);
    }

    @Test
    void illegalSessionIdsAreRejected() throws Exception {
        String url = dbUrl();
        JdbcSessionStore store = store(url);

        for (String illegal : new String[] {"", "has space", "../escape", "x".repeat(129), "id;DROP TABLE owc_sessions",
                "sess.dot", "中文会话"}) {
            assertThatThrownBy(() -> store.save(data(illegal, Map.of())))
                    .as("save id=%s", illegal)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.load(illegal))
                    .as("load id=%s", illegal)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.delete(illegal))
                    .as("delete id=%s", illegal)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> store.save(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.save(new SessionData(null, 0, 0, 0, Map.of())))
                .isInstanceOf(IllegalArgumentException.class);

        // 合法 id（base64url 字符集，含 128 上界）可正常读写
        String maxId = "a".repeat(128);
        store.save(data(maxId, Map.of("ok", true)));
        assertThat(store.load(maxId)).isNotNull();
    }

    @Test
    void illegalTableNamesAreRejectedAndUrlIsRequired() {
        String url = dbUrl();
        for (String illegal : new String[] {"", " ", "bad-name", "1abc", "owc_sessions; DROP TABLE x",
                "owc_sessions -- comment", "public.owc_sessions.extra", "a".repeat(129)}) {
            assertThatThrownBy(() -> new JdbcSessionStore(url, "sa", "", illegal, true))
                    .as("table=%s", illegal)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new JdbcSessionStore("  ", "sa", "", "owc_sessions", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JdbcSessionStore(null, "sa", "", "owc_sessions", true))
                .isInstanceOf(IllegalArgumentException.class);
        // null 表名回退默认
        assertThat(new JdbcSessionStore(url, "sa", "", null, true).table()).isEqualTo("owc_sessions");
    }

    @Test
    void concurrentSavesOfDifferentSessionsAllPersist() throws Exception {
        String url = dbUrl();
        JdbcSessionStore store = store(url);
        store.initialize();
        int threads = 8;
        int perThread = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                final int thread = t;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    for (int i = 0; i < perThread; i++) {
                        String id = "sess-t" + thread + "-i" + i;
                        store.save(data(id, Map.of("thread", thread, "i", i)));
                        SessionData loaded = store.load(id);
                        if (loaded == null || !Integer.valueOf(thread).equals(loaded.attributes().get("thread"))) {
                            throw new IllegalStateException("round-trip mismatch for " + id);
                        }
                    }
                    return null;
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(store.loadAll()).hasSize(threads * perThread);
        assertThat(rowCount(url)).isEqualTo(threads * perThread);
    }

    @Test
    void concurrentUpsertsOfSameSessionKeepSingleRow() throws Exception {
        String url = dbUrl();
        JdbcSessionStore store = store(url);
        store.initialize();
        int threads = 4;
        int rounds = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger saved = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                final int thread = t;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    for (int i = 0; i < rounds; i++) {
                        store.save(data("sess-contended-1", Map.of("thread", thread, "round", i)));
                        saved.incrementAndGet();
                    }
                    return null;
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(saved.get()).isEqualTo(threads * rounds);
        assertThat(rowCount(url)).isEqualTo(1);
        List<SessionData> all = store.loadAll();
        assertThat(all).hasSize(1);
        assertThat(all.get(0).id()).isEqualTo("sess-contended-1");
        assertThat(all.get(0).attributes()).containsKeys("thread", "round");
    }

    @Test
    void dataSourceConstructorWorks() throws Exception {
        String url = dbUrl();
        org.h2.jdbcx.JdbcDataSource ds = new org.h2.jdbcx.JdbcDataSource();
        ds.setURL(url);
        ds.setUser("sa");
        ds.setPassword("");
        JdbcSessionStore store = new JdbcSessionStore(ds, "ds_sessions", true);
        store.save(data("sess-ds-1", Map.of("via", "datasource")));
        assertThat(store.load("sess-ds-1").attributes().get("via")).isEqualTo("datasource");
        try (Connection c = raw(url); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM ds_sessions")) {
            rs.next();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }
    }

    /** 可序列化属性夹具。 */
    static final class SerializableBean implements Serializable {
        private static final long serialVersionUID = 1L;
        private final String name;
        private final int number;

        SerializableBean(String name, int number) {
            this.name = name;
            this.number = number;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof SerializableBean b && b.name.equals(name) && b.number == number;
        }

        @Override
        public int hashCode() {
            return name.hashCode() * 31 + number;
        }
    }
}
