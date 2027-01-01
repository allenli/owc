package com.openweb.owc.session;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * JDBC 会话存储：会话快照（{@link SessionData}，Java 序列化字节）存入关系数据库单表。
 *
 * <p>默认表结构（表名可由 {@code session.jdbc.table} 配置，默认 {@code owc_sessions}）：</p>
 * <pre>
 * CREATE TABLE IF NOT EXISTS owc_sessions (
 *   session_id VARCHAR(128) PRIMARY KEY,
 *   data       BLOB NOT NULL,          -- PostgreSQL: BYTEA；MySQL/MariaDB: LONGBLOB
 *   updated_at BIGINT NOT NULL         -- 写入时刻（epoch millis）
 * )
 * </pre>
 *
 * <p>实现约束：</p>
 * <ul>
 *   <li>只依赖 {@code java.sql}/{@code javax.sql}（JDK 自带）；JDBC 驱动由部署方提供（运行时无内置驱动依赖）。</li>
 *   <li>每次操作获取一个短连接（自动提交）后立即关闭：实例本身无共享可变连接，可被多线程/多节点并发使用；
 *       {@code save} 采用「先 UPDATE，0 行再 INSERT，主键冲突再重试 UPDATE」的可移植 upsert。</li>
 *   <li>首次使用前（或显式调用 {@link #initialize()}）按 {@code initSchema} 建表：
 *       {@code true}（默认）执行 {@code CREATE TABLE IF NOT EXISTS}；{@code false} 不执行 DDL，
 *       仅探测表可读（用于预建表/自动建表不受支持的数据库）。初始化失败 fail-fast。</li>
 *   <li>会话属性：与 {@link FileSessionStore} 相同，走 Java 序列化；不可序列化属性由
 *       {@code DefaultSessionManager} 在快照前跳过并告警。{@code loadAll} 跳过损坏行并告警；
 *       {@code load} 遇损坏行抛 {@link IOException}。</li>
 *   <li>id 校验与 {@link FileSessionStore} 一致：{@code [A-Za-z0-9_-]{1,128}}（防非法值/超长值）；表名严格校验，
 *       仅允许标识符（可带 schema 前缀），拒绝 SQL 注入。</li>
 *   <li>并发边界：单条语句自动提交，不提供跨会话事务/多节点锁；同一会话的并发写以最后一次提交为准。</li>
 * </ul>
 */
public final class JdbcSessionStore implements SessionStore {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcSessionStore.class);

    /** 默认表名（session.jdbc.table 缺省值）。 */
    public static final String DEFAULT_TABLE = "owc_sessions";

    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern SAFE_TABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?");
    private static final int MAX_TABLE_LENGTH = 128;
    private static final int SAVE_ATTEMPTS = 3;

    @FunctionalInterface
    private interface ConnectionFactory {
        Connection open() throws SQLException;
    }

    private final ConnectionFactory connectionFactory;
    private final String table;
    private final boolean initSchema;
    private final Object initLock = new Object();
    private volatile boolean schemaReady;

    /**
     * 使用 JDBC URL 构造（驱动由部署方提供，经 {@link DriverManager} 获取连接）。
     *
     * @param url      JDBC URL（必填）
     * @param user     用户名；null 表示不传用户名
     * @param password 口令；null 按空串处理
     */
    public JdbcSessionStore(String url, String user, String password) {
        this(url, user, password, DEFAULT_TABLE, true);
    }

    /**
     * 使用 JDBC URL 构造并指定表名/建表策略。
     *
     * @param url        JDBC URL（必填）
     * @param user       用户名；null 表示不传用户名
     * @param password   口令；null 按空串处理
     * @param table      表名（默认 {@link #DEFAULT_TABLE}；允许 {@code schema.table}）
     * @param initSchema 是否在初始化时执行 {@code CREATE TABLE IF NOT EXISTS}
     */
    public JdbcSessionStore(String url, String user, String password, String table, boolean initSchema) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("JDBC url must not be null or blank");
        }
        final String jdbcUrl = url.trim();
        this.table = validateTable(table);
        this.initSchema = initSchema;
        if (user == null) {
            this.connectionFactory = () -> DriverManager.getConnection(jdbcUrl);
        } else {
            final String jdbcPassword = password == null ? "" : password;
            this.connectionFactory = () -> DriverManager.getConnection(jdbcUrl, user, jdbcPassword);
        }
    }

    /**
     * 使用 {@link DataSource} 构造（便于接入连接池；连接由调用方通过 DataSource 管理）。
     *
     * @param dataSource 数据源（必填）
     */
    public JdbcSessionStore(DataSource dataSource) {
        this(dataSource, DEFAULT_TABLE, true);
    }

    /**
     * 使用 {@link DataSource} 构造并指定表名/建表策略。
     *
     * @param dataSource 数据源（必填）
     * @param table      表名（默认 {@link #DEFAULT_TABLE}；允许 {@code schema.table}）
     * @param initSchema 是否在初始化时执行 {@code CREATE TABLE IF NOT EXISTS}
     */
    public JdbcSessionStore(DataSource dataSource, String table, boolean initSchema) {
        Objects.requireNonNull(dataSource, "dataSource must not be null");
        this.table = validateTable(table);
        this.initSchema = initSchema;
        this.connectionFactory = dataSource::getConnection;
    }

    /** 实际使用的表名（校验后）。 */
    public String table() {
        return table;
    }

    /** 是否由本实例自动建表。 */
    public boolean initSchema() {
        return initSchema;
    }

    /**
     * 初始化存储：{@code initSchema=true} 时建表（幂等）；{@code false} 时仅探测预建表可读。
     *
     * <p>幂等且线程安全；可显式调用以在启动期 fail-fast。各操作方法在首次使用时会自动调用一次。</p>
     *
     * @throws IOException 连接失败、建表失败或（initSchema=false 时）表不可读
     */
    public void initialize() throws IOException {
        if (schemaReady) {
            return;
        }
        synchronized (initLock) {
            if (schemaReady) {
                return;
            }
            try (Connection connection = openConnection()) {
                if (initSchema) {
                    try (Statement statement = connection.createStatement()) {
                        statement.execute(createTableSql(connection.getMetaData()));
                    }
                } else {
                    // 预建表模式：只读探测（表不存在/不可读 → 立即失败，避免在首个请求时才暴露）
                    try (Statement statement = connection.createStatement();
                         ResultSet ignored = statement.executeQuery("SELECT session_id FROM " + table + " WHERE 1 = 0")) {
                        // 仅探测
                    }
                }
                schemaReady = true;
            } catch (SQLException e) {
                String hint = initSchema
                        ? " (provide the DDL manually and set session.jdbc.initSchema=false if automatic creation is unsupported)"
                        : " (create the table first or set session.jdbc.initSchema=true)";
                throw new IOException("Failed to initialize JDBC session store table [" + table + "]: "
                        + e.getMessage() + hint, e);
            }
        }
    }

    // ------------------------------------------------------------------
    // SessionStore
    // ------------------------------------------------------------------

    @Override
    public void save(SessionData data) throws IOException {
        if (data == null || data.id() == null) {
            throw new IllegalArgumentException("SessionData and id must not be null");
        }
        validateId(data.id());
        byte[] payload = serialize(data);
        long now = System.currentTimeMillis();
        ensureReady();
        String updateSql = "UPDATE " + table + " SET data = ?, updated_at = ? WHERE session_id = ?";
        String insertSql = "INSERT INTO " + table + " (session_id, data, updated_at) VALUES (?, ?, ?)";
        try (Connection connection = openConnection()) {
            for (int attempt = 1; attempt <= SAVE_ATTEMPTS; attempt++) {
                try (PreparedStatement update = connection.prepareStatement(updateSql)) {
                    update.setBytes(1, payload);
                    update.setLong(2, now);
                    update.setString(3, data.id());
                    if (update.executeUpdate() > 0) {
                        return;
                    }
                }
                // m7（R6）：MySQL 默认 useAffectedRows=false 时 UPDATE 返回 matched rows；若驱动配置为
                // useAffectedRows=true（返回 changed rows），「行已存在且数据/时间戳相同」的幂等 UPDATE
                // 会返回 0 → 旧实现落到 INSERT 触发主键冲突后重试失败。这里先确认行是否已存在：
                // 存在即视为已保存成功（幂等），不存在才 INSERT。
                try (PreparedStatement exists = connection.prepareStatement(
                        "SELECT 1 FROM " + table + " WHERE session_id = ?")) {
                    exists.setString(1, data.id());
                    try (ResultSet rs = exists.executeQuery()) {
                        if (rs.next()) {
                            return;
                        }
                    }
                }
                try (PreparedStatement insert = connection.prepareStatement(insertSql)) {
                    insert.setString(1, data.id());
                    insert.setBytes(2, payload);
                    insert.setLong(3, now);
                    insert.executeUpdate();
                    return;
                } catch (SQLException insertFailure) {
                    // 并发插入冲突（其他线程/节点已插入同一 session_id）→ 回到 UPDATE 重试
                    if (!isIntegrityViolation(insertFailure) || attempt == SAVE_ATTEMPTS) {
                        throw insertFailure;
                    }
                }
            }
        } catch (SQLException e) {
            throw new IOException("Failed to save session [" + data.id() + "] to JDBC store [" + table + "]: "
                    + e.getMessage(), e);
        }
    }

    @Override
    public SessionData load(String id) throws IOException {
        validateId(id);
        ensureReady();
        String sql = "SELECT data FROM " + table + " WHERE session_id = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, id);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return deserialize(id, rs.getBytes(1));
            }
        } catch (SQLException e) {
            throw new IOException("Failed to load session [" + id + "] from JDBC store [" + table + "]: "
                    + e.getMessage(), e);
        }
    }

    @Override
    public List<SessionData> loadAll() throws IOException {
        ensureReady();
        List<SessionData> result = new ArrayList<>();
        String sql = "SELECT session_id, data FROM " + table + " ORDER BY session_id";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                String rowId = rs.getString(1);
                if (rowId == null) {
                    LOG.warn("Skipping JDBC session row with NULL session_id in store [{}]", table);
                    continue;
                }
                try {
                    result.add(deserialize(rowId, rs.getBytes(2)));
                } catch (IOException e) {
                    LOG.warn("Skipping corrupt session row [{}] in JDBC store [{}]: {}", rowId, table, e.getMessage());
                }
            }
        } catch (SQLException e) {
            throw new IOException("Failed to load sessions from JDBC store [" + table + "]: " + e.getMessage(), e);
        }
        return result;
    }

    @Override
    public void delete(String id) throws IOException {
        validateId(id);
        ensureReady();
        String sql = "DELETE FROM " + table + " WHERE session_id = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, id);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("Failed to delete session [" + id + "] from JDBC store [" + table + "]: "
                    + e.getMessage(), e);
        }
    }

    @Override
    public void clear() throws IOException {
        ensureReady();
        String sql = "DELETE FROM " + table;
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("Failed to clear JDBC store [" + table + "]: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    private void ensureReady() throws IOException {
        if (!schemaReady) {
            initialize();
        }
    }

    private Connection openConnection() throws IOException {
        try {
            return connectionFactory.open();
        } catch (SQLException e) {
            throw new IOException("Failed to open JDBC connection for session store [" + table + "]: "
                    + e.getMessage(), e);
        }
    }

    /**
     * 按数据库产品选择二进制列类型，生成建表 DDL。
     * H2 / HSQLDB / Derby / SQLite / Oracle 等用 BLOB；PostgreSQL 用 BYTEA；MySQL/MariaDB 用 LONGBLOB；
     * SQL Server 用 VARBINARY(MAX)。
     */
    private String createTableSql(DatabaseMetaData metaData) throws SQLException {
        String product = metaData.getDatabaseProductName();
        String normalized = product == null ? "" : product.toLowerCase(Locale.ROOT);
        String binaryType;
        if (normalized.contains("postgres")) {
            binaryType = "BYTEA";
        } else if (normalized.contains("mysql") || normalized.contains("mariadb")) {
            binaryType = "LONGBLOB";
        } else if (normalized.contains("microsoft") || normalized.contains("sql server")) {
            binaryType = "VARBINARY(MAX)";
        } else {
            binaryType = "BLOB";
        }
        return "CREATE TABLE IF NOT EXISTS " + table + " ("
                + "session_id VARCHAR(128) PRIMARY KEY, "
                + "data " + binaryType + " NOT NULL, "
                + "updated_at BIGINT NOT NULL)";
    }

    private static byte[] serialize(SessionData data) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(512);
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(data);
        }
        return bytes.toByteArray();
    }

    private static SessionData deserialize(String rowId, byte[] payload) throws IOException {
        if (payload == null || payload.length == 0) {
            throw new IOException("Empty session payload for row [" + rowId + "]");
        }
        Object value;
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(payload))) {
            value = in.readObject();
        } catch (IOException e) {
            // 含反序列化流本身造成的 StreamCorruptedException / InvalidClassException 等
            throw new IOException("Corrupt session payload for row [" + rowId + "]: " + e.getMessage(), e);
        } catch (ClassNotFoundException | ClassCastException e) {
            throw new IOException("Corrupt session payload for row [" + rowId + "]: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            // 恶意/损坏的序列化流可能触发非受检异常 → 统一视为损坏条目
            throw new IOException("Corrupt session payload for row [" + rowId + "]: " + e, e);
        }
        if (!(value instanceof SessionData data)) {
            throw new IOException("Unexpected session payload type for row [" + rowId + "]: "
                    + (value == null ? "null" : value.getClass().getName()));
        }
        if (!rowId.equals(data.id())) {
            throw new IOException("Session row id mismatch: row [" + rowId + "] payload id [" + data.id() + "]");
        }
        if (data.attributes() == null) {
            throw new IOException("Invalid session payload for row [" + rowId + "]: attributes are missing");
        }
        return data;
    }

    private static boolean isIntegrityViolation(SQLException e) {
        if (e instanceof SQLIntegrityConstraintViolationException) {
            return true;
        }
        String sqlState = e.getSQLState();
        return sqlState != null && sqlState.startsWith("23");
    }

    /** 与 {@link FileSessionStore} 相同的 id 约束：{@code [A-Za-z0-9_-]{1,128}}。 */
    private static void validateId(String id) {
        if (id == null || !SAFE_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Illegal session id for JDBC store: " + id);
        }
    }

    private static String validateTable(String table) {
        String value = table == null ? DEFAULT_TABLE : table.trim();
        if (value.length() > MAX_TABLE_LENGTH || !SAFE_TABLE.matcher(value).matches()) {
            throw new IllegalArgumentException("Illegal JDBC session table name: " + table
                    + " (expected identifier like owc_sessions, optionally schema-qualified)");
        }
        return value;
    }
}
