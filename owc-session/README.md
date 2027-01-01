# owc-session

> **作者 / 维护者**：OpenWeb Container Project

会话管理模块。

- 职责：Session 创建、Session 销毁、Session 超时、Cookie 会话标识、Session 持久化扩展（SessionStore SPI：FileSessionStore / JdbcSessionStore）、会话清理、会话安全控制
- 依赖：owc-core, jakarta.servlet-api
- 状态：✅ Phase 4 内存会话已交付；✅ Phase 6 已交付 SessionStore SPI + FileSessionStore + 恢复/激活监听；✅ JDBC SessionStore（`JdbcSessionStore`，`session.persistence=jdbc` + `session.jdbc.*`；仅 `java.sql`，JDBC 驱动由部署方提供；`owc-tests` 的 `JdbcSessionStoreTest` / `JdbcSessionPersistenceIntegrationTest` 用 H2 test-scope 验证）

## JDBC 会话持久化（`session.persistence=jdbc`）

`JdbcSessionStore` 只依赖 `java.sql` / `javax.sql`（JDK 自带）；**JDBC 驱动由部署方提供**（放到服务端 classpath / `lib/`），`owc-session` 运行时不依赖任何驱动。H2 仅作为 `owc-tests` 的 test-scope 测试夹具。

### 配置键（`conf/server.json` 的 `session` 对象）

| 键 | 默认 | 说明 |
|---|---|---|
| `session.persistence` | `memory` | `memory` / `file` / `jdbc`；其它值 → 启动 `ConfigException`（fail-fast） |
| `session.jdbc.url` | —（`jdbc` 时必填） | JDBC URL（如 `jdbc:postgresql://host:5432/owc`）；缺失 → 启动 `ConfigException`，消息含 `session.jdbc.url` |
| `session.jdbc.user` | 不传用户名 | 连接用户名；缺省则 `DriverManager.getConnection(url)` |
| `session.jdbc.password` | 空串 | 连接口令 |
| `session.jdbc.table` | `owc_sessions` | 表名（允许 `schema.table`）；仅 `[A-Za-z_][A-Za-z0-9_]*` 标识符、≤128，非法 → 启动失败 |
| `session.jdbc.initSchema` | `true` | `true`：启动/首次使用执行 `CREATE TABLE IF NOT EXISTS`；`false`：不执行 DDL，仅只读探测预建表（表缺失/不可读 → 启动失败） |

启动期 `OwcServer.configureSessionStore` 会构造 store 原型并 `initialize()`：缺 url、驱动不可用、建表/探测失败均**启动失败（不回退内存）**。`persistence=jdbc` 但配置缺失/失败不会静默降级。

### 默认 DDL

```sql
CREATE TABLE IF NOT EXISTS owc_sessions (
  session_id VARCHAR(128) PRIMARY KEY,
  data       BLOB NOT NULL,      -- PostgreSQL: BYTEA；MySQL/MariaDB: LONGBLOB；SQL Server: VARBINARY(MAX)
  updated_at BIGINT NOT NULL     -- 写入时刻 epoch millis
);
```

二进制列类型按 JDBC `DatabaseMetaData.getDatabaseProductName()` 选择：PostgreSQL → `BYTEA`；MySQL/MariaDB → `LONGBLOB`；SQL Server → `VARBINARY(MAX)`；其它（H2/HSQLDB/Derby/SQLite/Oracle…）→ `BLOB`。自动建表不受支持的数据库（如无 `CREATE TABLE IF NOT EXISTS` 的旧版 DB）可预建表并设 `session.jdbc.initSchema=false`。

### 行为与边界

- 每次操作获取短连接（自动提交）后立即关闭；实例无共享可变连接，可被多线程/多实例复用。
- `save` upsert：先 `UPDATE` → 0 行再 `INSERT` → 主键冲突（SQLState `23xxx`）重试 `UPDATE`（最多 3 轮）→ 同一会话并发写最终保留单行（最后一次提交胜出）。
- `loadAll` 按 `session_id` 排序；空/非 `SessionData`/id 不匹配/反序列化失败的损坏行跳过并 WARN；`load(id)` 对损坏行抛 `IOException`；`load(未知 id)` 返回 `null`。
- id 校验与 `FileSessionStore` 一致：`[A-Za-z0-9_-]{1,128}`，非法抛 `IllegalArgumentException`。
- 会话属性沿用 Java 序列化（与 File 相同，需 `Serializable`）；**数据库内容视为可信存储**（不要允许不可信方写入 `data` 列）。
- 边界：不提供跨节点锁 / 会话失效广播 / 粘性路由 / 会话复制；落库时机沿用 `DefaultSessionManager`（`backgroundProcess()` 与 `stop()`），即多节点共享同一库时未命中本节点内存的会话不会自动从库加载；`PostgreSQL` / `MySQL` 的 DDL 按产品名适配但未在真实实例验证（H2 实测）。
- 测试：`owc-tests` 的 `JdbcSessionStoreTest`（16 项，纯 store）与 `JdbcSessionPersistenceIntegrationTest`（9 项：`DefaultSessionManager` + store 恢复/失效/改 id/过期；`OwcServer` `session.persistence=jdbc` 跨重启 + 启动 fail-fast）。
