package com.openweb.owc.session;

import java.io.IOException;
import java.util.List;

/**
 * 会话持久化 SPI（文件实现 {@link FileSessionStore}；JDBC 实现 {@link JdbcSessionStore}）。
 *
 * <p>实现边界：{@link FileSessionStore} 面向单机文件系统；{@link JdbcSessionStore} 把快照存入关系数据库
 * 单表（多实例共享同一库可实现会话外置，但本 SPI 不提供跨节点锁/会话复制/粘性路由）。</p>
 */
public interface SessionStore {

    /** 保存（覆盖）会话快照。 */
    void save(SessionData data) throws IOException;

    /** 加载单个会话；不存在返回 null。 */
    SessionData load(String id) throws IOException;

    /** 加载全部会话（损坏条目跳过）。 */
    List<SessionData> loadAll() throws IOException;

    /** 删除会话；不存在无操作。 */
    void delete(String id) throws IOException;

    /** 清空全部持久化会话。 */
    void clear() throws IOException;
}
