package com.openweb.owc.session;

import java.io.IOException;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpSessionActivationListener;
import jakarta.servlet.http.HttpSessionEvent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.core.exception.OwcException;
import com.openweb.owc.core.lifecycle.LifecycleBase;

/**
 * 默认会话管理器：内存存储（ConcurrentHashMap）+ 超时清理 + 会话事件回调。
 */
public final class DefaultSessionManager extends LifecycleBase implements SessionManager {

    private static final Logger LOG = LoggerFactory.getLogger(DefaultSessionManager.class);

    private final ConcurrentHashMap<String, OwcpSession> sessions = new ConcurrentHashMap<>();
    private volatile SessionIdGenerator idGenerator = new SecureRandomSessionIdGenerator();
    private volatile SessionCookiePolicy cookiePolicy = SessionCookiePolicy.defaults();
    private volatile SessionListenerSupport listenerSupport = SessionListenerSupport.NOOP;
    private volatile ServletContext servletContext;
    private volatile int defaultMaxInactiveInterval = 1800;
    /** 每 Context 活动会话上限（2026-12-26 第四轮：session.maxSessionsPerContext；0/负数 = 不限）。 */
    private volatile int maxSessions = 10000;
    private volatile SessionStore sessionStore;

    @Override
    protected String componentName() {
        return "SessionManager";
    }

    @Override
    protected void initInternal() {
        // ServletContext 由容器在 Context 初始化时注入（单测场景可为 null）
    }

    @Override
    protected void startInternal() {
        restoreSessions();
        LOG.debug("SessionManager started (default timeout {}s)", defaultMaxInactiveInterval);
    }

    @Override
    protected void stopInternal() {
        SessionStore store = sessionStore;
        if (store != null) {
            // 持久化模式：保存全部有效会话后清空内存表（不触发 sessionDestroyed；重启后恢复）
            for (OwcpSession session : new ArrayList<>(sessions.values())) {
                try {
                    persistSession(session);
                } catch (RuntimeException e) {
                    LOG.debug("Session persist on stop failed: {}", e.toString());
                }
            }
            sessions.clear();
            return;
        }
        for (OwcpSession session : new ArrayList<>(sessions.values())) {
            try {
                synchronized (session) {
                    if (session.isValid()) {
                        session.invalidateByContainer();
                    }
                }
            } catch (RuntimeException ignored) {
                // 已失效/回调异常，忽略
            }
        }
        sessions.clear();
    }

    @Override
    protected void destroyInternal() {
        sessions.clear();
    }

    // ------------------------------------------------------------------
    // SessionManager
    // ------------------------------------------------------------------

    @Override
    public Session findSession(String id) {
        if (id == null || !idGenerator.isValid(id)) {
            return null;
        }
        OwcpSession session = sessions.get(id);
        if (session == null) {
            return null;
        }
        // 2026-12-26 R6 审查 M14：expiry 必须原子/幂等——以会话监视器串行化「检查超时 + 失效」，
        // 并发 findSession / backgroundProcess 对同一过期会话只会有一个线程触发失效，其余看到 invalid
        // 后安全返回 null（不抛 IllegalStateException）。
        synchronized (session) {
            if (sessions.get(id) != session || !session.isValid()) {
                sessions.remove(id, session);
                return null;
            }
            long now = System.currentTimeMillis();
            int max = session.getMaxInactiveInterval();
            if (max > 0 && now - session.lastAccessedTime() > max * 1000L) {
                try {
                    session.invalidateByContainer();
                } catch (IllegalStateException ignored) {
                    // 并发失效已由其它线程完成（幂等）
                }
                return null;
            }
            session.access();
            return session;
        }
    }

    /** 设置活动会话上限（{@code session.maxSessionsPerContext}；0/负数 = 不限；2026-12-26 第四轮）。 */
    public void setMaxSessions(int maxSessions) {
        this.maxSessions = maxSessions;
    }

    /** 2026-12-26 R6 审查 L1（Major）：createSession 的 maxSessions check-then-put 必须原子（并发否则可大幅超限）。 */
    private final Object createLock = new Object();

    @Override
    public Session createSession() {
        OwcpSession session;
        List<OwcpSession> expiredToDestroy = new ArrayList<>();
        synchronized (createLock) {
            int max = maxSessions;
            long now = System.currentTimeMillis();
            if (max > 0 && sessions.size() >= max) {
                // 先清理已失效会话（被 invalidate 但尚未移除的条目）以及「已过期但后台清理尚未跑到」的会话
                // （2026-12-26 R6 审查 F-M2：过期会话此前仍占 maxSessions 名额 → 满额时误报）；仍满 → 抛
                // IllegalStateException（Tomcat maxActiveSessions 同语义）。
                for (OwcpSession candidate : new ArrayList<>(sessions.values())) {
                    if (!candidate.isValid()) {
                        sessions.remove(candidate.getId(), candidate);
                        continue;
                    }
                    int maxInactive = candidate.getMaxInactiveInterval();
                    if (maxInactive > 0 && now - candidate.lastAccessedTime() > maxInactive * 1000L
                            && sessions.remove(candidate.getId(), candidate)) {
                        expiredToDestroy.add(candidate);
                    }
                }
                if (sessions.size() >= max) {
                    throw new IllegalStateException("max sessions per context exceeded: " + max);
                }
            }
            String id;
            do {
                id = idGenerator.generateId();
            } while (sessions.containsKey(id));
            session = new OwcpSession(this, id, now, defaultMaxInactiveInterval, servletContext);
            sessions.put(id, session);
        }
        // 销毁回调（sessionDestroyed/持久化清理）在 createLock 外执行，避免应用监听器在锁内重入/阻塞。
        for (OwcpSession expired : expiredToDestroy) {
            try {
                expired.invalidateByContainer();
            } catch (RuntimeException e) {
                LOG.debug("Expired session invalidation failed: {}", e.toString());
            }
        }
        listenerSupport.sessionCreated(session);
        return session;
    }

    @Override
    public void removeSession(String id) {
        if (id == null) {
            return;
        }
        OwcpSession session = sessions.get(id);
        if (session != null) {
            synchronized (session) {
                if (!session.isValid()) {
                    sessions.remove(id, session);
                    return;
                }
                try {
                    session.invalidateByContainer();
                } catch (IllegalStateException ignored) {
                    // 已失效：幂等
                }
            }
        }
    }

    @Override
    public void changeSessionId(Session session) {
        if (!(session instanceof OwcpSession owcp)) {
            throw new IllegalArgumentException("Unsupported session implementation");
        }
        String oldId;
        String newId;
        // 2026-12-26 R6 审查 M1：轮换与后台持久化、失效按会话串行化（会话监视器保护 id/内存表切换）。
        synchronized (owcp) {
            if (!owcp.isValid()) {
                throw new IllegalStateException("Session [" + owcp.getId() + "] has been invalidated");
            }
            oldId = owcp.getId();
            do {
                newId = idGenerator.generateId();
            } while (sessions.containsKey(newId) || oldId.equals(newId));
            sessions.remove(oldId, owcp);
            owcp.changeId(newId);
            sessions.put(newId, owcp);
            try {
                listenerSupport.sessionIdChanged(owcp, oldId);
            } catch (RuntimeException e) {
                logSessionCallbackFailure("sessionIdChanged", e);
            }
        }
        SessionStore store = sessionStore;
        if (store != null) {
            try {
                store.delete(oldId);
            } catch (IOException e) {
                LOG.warn("Failed to delete old session file [{}]: {}", oldId, e.toString());
            }
            // persistSession 内会重新校验会话仍有效且 id 未再次变化；并发在途的旧 id 快照由写后复核清理。
            persistSession(owcp);
        }
    }

    @Override
    public void backgroundProcess() {
        long now = System.currentTimeMillis();
        for (OwcpSession session : new ArrayList<>(sessions.values())) {
            try {
                synchronized (session) {
                    if (!session.isValid()) {
                        sessions.remove(session.getId(), session);
                        continue;
                    }
                    int max = session.getMaxInactiveInterval();
                    if (max > 0 && now - session.lastAccessedTime() > max * 1000L) {
                        try {
                            session.invalidateByContainer();
                        } catch (IllegalStateException ignored) {
                            // 与请求线程/其它清理并发：幂等
                        }
                    }
                }
            } catch (RuntimeException e) {
                LOG.debug("Session expiry error: {}", e.toString());
            }
        }
        if (sessionStore != null) {
            for (OwcpSession session : new ArrayList<>(sessions.values())) {
                persistSession(session);
            }
        }
    }

    @Override
    public SessionCookiePolicy cookiePolicy() {
        return cookiePolicy;
    }

    @Override
    public SessionIdGenerator idGenerator() {
        return idGenerator;
    }

    @Override
    public int activeSessions() {
        return sessions.size();
    }

    @Override
    public void setListenerSupport(SessionListenerSupport support) {
        this.listenerSupport = support == null ? SessionListenerSupport.NOOP : support;
    }

    @Override
    public void setServletContext(ServletContext servletContext) {
        this.servletContext = servletContext;
    }

    @Override
    public void setDefaultMaxInactiveInterval(int seconds) {
        // 2026-12-26 R6 审查 M13：Servlet 规范 "0 or less" = 永不过期；StandardContext 传
        // getSessionTimeout()*60（可能为负）→ 统一规范化为 0（never）。
        this.defaultMaxInactiveInterval = Math.max(0, seconds);
    }

    @Override
    public int defaultMaxInactiveInterval() {
        return defaultMaxInactiveInterval;
    }

    public void setCookiePolicy(SessionCookiePolicy cookiePolicy) {
        this.cookiePolicy = cookiePolicy;
    }

    public void setIdGenerator(SessionIdGenerator idGenerator) {
        this.idGenerator = idGenerator;
    }

    // ------------------------------------------------------------------
    // 事件回调（供 OwcpSession 调用）
    // ------------------------------------------------------------------

    void sessionInvalidated(OwcpSession session) {
        sessions.remove(session.getId(), session);
        deletePersisted(session.getId());
    }

    /** 2026-12-26 R6 审查 M7：sessionDestroyed 在会话仍然有效、属性可读时通知（由 OwcpSession 在失效前调用）。 */
    void fireSessionDestroyed(OwcpSession session) {
        listenerSupport.sessionDestroyed(session);
    }

    void logSessionCallbackFailure(String callback, RuntimeException e) {
        LOG.warn("Session listener {} callback failed: {}", callback, e.toString());
    }

    void fireAttributeAdded(OwcpSession session, String name, Object value) {
        listenerSupport.attributeAdded(session, name, value);
    }

    void fireAttributeReplaced(OwcpSession session, String name, Object oldValue) {
        listenerSupport.attributeReplaced(session, name, oldValue);
    }

    void fireAttributeRemoved(OwcpSession session, String name, Object value) {
        listenerSupport.attributeRemoved(session, name, value);
    }

    // ------------------------------------------------------------------
    // 会话持久化（SessionStore，Phase 6）
    // ------------------------------------------------------------------

    public void setSessionStore(SessionStore sessionStore) {
        this.sessionStore = sessionStore;
    }

    public SessionStore sessionStore() {
        return sessionStore;
    }

    private void persistSession(OwcpSession session) {
        SessionStore store = sessionStore;
        if (store == null) {
            return;
        }
        // 2026-12-26 R6 审查 M1：同一会话的持久化串行（persistMonitor）；快照读取在会话监视器内完成；
        // store.save 不持有会话监视器 → invalidate 不被慢存储阻塞。save 返回后复核「仍有效且 id 未轮换」，
        // 否则删除刚写出的旧快照 → 失效/轮换后的旧会话绝不会被并发写回复活。
        synchronized (session.persistMonitor) {
            SessionData data;
            synchronized (session) {
                if (!session.isValid()) {
                    deletePersisted(session.getId());
                    return;
                }
                try {
                    // 钝化通知（HttpSessionActivationListener.sessionWillPassivate）
                    for (String name : session.attributeNames()) {
                        Object value = session.getAttribute(name);
                        if (value instanceof HttpSessionActivationListener listener) {
                            try {
                                listener.sessionWillPassivate(new HttpSessionEvent(session));
                            } catch (RuntimeException e) {
                                LOG.debug("sessionWillPassivate failed: {}", e.toString());
                            }
                        }
                    }
                    Map<String, Object> serializable = new LinkedHashMap<>();
                    for (String name : session.attributeNames()) {
                        Object value = session.getAttribute(name);
                        if (value == null) {
                            continue;
                        }
                        if (value instanceof Serializable) {
                            serializable.put(name, value);
                        } else {
                            LOG.warn("Session [{}] attribute [{}] is not Serializable; skipped by SessionStore",
                                    session.getId(), name);
                        }
                    }
                    data = new SessionData(session.getId(), session.creationTime(),
                            session.lastAccessedTime(), session.maxInactiveInterval(), serializable);
                } catch (RuntimeException e) {
                    LOG.warn("Failed to snapshot session [{}]: {}", session.getId(), e.toString());
                    return;
                }
            }
            try {
                store.save(data);
            } catch (Exception e) {
                LOG.warn("Failed to persist session [{}]: {}", session.getId(), e.toString());
                return;
            }
            boolean stale;
            synchronized (session) {
                stale = !session.isValid() || !data.id().equals(session.getId());
            }
            if (stale) {
                // 写回窗口内会话已失效/轮换 → 立即清理，避免旧快照复活
                try {
                    store.delete(data.id());
                } catch (Exception e) {
                    LOG.warn("Failed to delete stale session snapshot [{}]: {}", data.id(), e.toString());
                }
            }
        }
    }

    private void deletePersisted(String id) {
        SessionStore store = sessionStore;
        if (store == null) {
            return;
        }
        try {
            store.delete(id);
        } catch (Exception e) {
            LOG.warn("Failed to delete persisted session [{}]: {}", id, e.toString());
        }
    }

    private void restoreSessions() {
        SessionStore store = sessionStore;
        if (store == null) {
            return;
        }
        List<SessionData> dataList;
        try {
            dataList = store.loadAll();
        } catch (Exception e) {
            LOG.warn("Failed to load persisted sessions: {}", e.toString());
            return;
        }
        long now = System.currentTimeMillis();
        int restored = 0;
        int maxSessionsLimit = maxSessions;
        for (SessionData data : dataList) {
            try {
                // m6（R6）：拒绝非生成器格式的 id（损坏/伪造会话文件不进入活动表）。
                if (data.id() == null || !idGenerator.isValid(data.id())) {
                    LOG.warn("Skipping persisted session with invalid id [{}]", data.id());
                    continue;
                }
                int max = data.maxInactiveInterval();
                if (max > 0 && now - data.lastAccessedTime() > max * 1000L) {
                    deletePersisted(data.id());
                    continue;
                }
                // m4（R6）：恢复也遵守 maxSessions 上限（与 createSession 同语义；超出者不恢复，保留快照）
                if (maxSessionsLimit > 0 && sessions.size() >= maxSessionsLimit) {
                    LOG.warn("Session restore skipped [{}]: max sessions per context ({}) reached",
                            data.id(), maxSessionsLimit);
                    continue;
                }
                OwcpSession session = new OwcpSession(this, data, servletContext);
                sessions.put(session.getId(), session);
                for (String name : session.attributeNames()) {
                    Object value = session.getAttribute(name);
                    if (value instanceof HttpSessionActivationListener listener) {
                        try {
                            listener.sessionDidActivate(new HttpSessionEvent(session));
                        } catch (RuntimeException e) {
                            LOG.debug("sessionDidActivate failed: {}", e.toString());
                        }
                    }
                }
                restored++;
            } catch (Exception e) {
                LOG.warn("Failed to restore session [{}]: {}", data.id(), e.toString());
            }
        }
        if (restored > 0) {
            LOG.info("Restored {} session(s) from SessionStore", restored);
        }
    }
}
