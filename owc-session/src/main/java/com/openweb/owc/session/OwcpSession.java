package com.openweb.owc.session;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;

/**
 * {@link HttpSession} 的 OWC 实现（内存属性表 + 绑定监听 + 会话事件回调）。
 */
public final class OwcpSession implements HttpSession, Session {

    private final DefaultSessionManager manager;
    private volatile String id;
    private final long creationTime;
    /**
     * {@link HttpSession#getLastAccessedTime()}：上一次请求的访问时刻（本次请求访问开始时为 {@code thisAccessedTime}，
     * 见 {@link #access()}）；{@link #thisAccessedTime} 为当前请求的访问时刻（容器内部过期判断/持久化用）。
     */
    private volatile long lastAccessedTime;
    /** 当前请求的访问时刻（容器内部：超时判断 / 持久化用；不暴露给 getLastAccessedTime()）。 */
    private volatile long thisAccessedTime;
    private volatile int maxInactiveInterval;
    private volatile boolean isNew = true;
    private final AtomicBoolean valid = new AtomicBoolean(true);
    /** 应用显式 invalidate() 标记（后台过期不置位；供 RequestImpl 清同请求缓存会话）。 */
    private final AtomicBoolean invalidatedByApplication = new AtomicBoolean(false);
    /** 失效进行中标记（窗口内 valid 仍为 true，供 sessionDestroyed 读取属性；防重入/双通知）。 */
    private final AtomicBoolean expiring = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, Object> attributes = new ConcurrentHashMap<>();
    private final ServletContext servletContext;
    /** 持久化串行化锁（仅 persist 使用；失效/轮换不等待慢 store.save，由写后复核清理旧快照）。 */
    final Object persistMonitor = new Object();

    OwcpSession(DefaultSessionManager manager, String id, long now, int maxInactiveInterval,
                ServletContext servletContext) {
        this.manager = manager;
        this.id = id;
        this.creationTime = now;
        this.lastAccessedTime = now;
        this.thisAccessedTime = now;
        this.maxInactiveInterval = maxInactiveInterval;
        this.servletContext = servletContext;
    }

    /** 从 SessionStore 恢复（不触发 created 事件；isNew=false）。 */
    OwcpSession(DefaultSessionManager manager, SessionData data, ServletContext servletContext) {
        this.manager = manager;
        this.id = data.id();
        this.creationTime = data.creationTime();
        this.lastAccessedTime = data.lastAccessedTime();
        this.thisAccessedTime = data.lastAccessedTime();
        this.maxInactiveInterval = data.maxInactiveInterval();
        this.servletContext = servletContext;
        this.isNew = false;
        this.attributes.putAll(data.attributes());
    }

    private void ensureValid() {
        if (!valid.get()) {
            throw new IllegalStateException("Session [" + id + "] has been invalidated");
        }
    }

    // ------------------------------------------------------------------
    // Session（内部视图）
    // ------------------------------------------------------------------

    @Override
    public String id() {
        return id;
    }

    @Override
    public long creationTime() {
        return creationTime;
    }

    @Override
    public long lastAccessedTime() {
        // 内部视图 = 最近一次访问（当前请求）时刻：用于过期判断与持久化。
        return thisAccessedTime;
    }

    @Override
    public int maxInactiveInterval() {
        return maxInactiveInterval;
    }

    @Override
    public boolean isValid() {
        return valid.get();
    }

    @Override
    public List<String> attributeNames() {
        return new ArrayList<>(attributes.keySet());
    }

    /** 访问会话：更新最近访问时间并把 isNew 置 false。 */
    @Override
    public void access() {
        // Servlet 6.0 / Tomcat 语义：getLastAccessedTime() 返回「上一次请求」的访问时刻，
        // 当前请求开始时才把上一次的 thisAccessedTime 提升为 lastAccessedTime。
        this.lastAccessedTime = this.thisAccessedTime;
        this.thisAccessedTime = System.currentTimeMillis();
        this.isNew = false;
    }

    void changeId(String newId) {
        this.id = newId;
    }

    // ------------------------------------------------------------------
    // HttpSession
    // ------------------------------------------------------------------

    @Override
    public long getCreationTime() {
        ensureValid();
        return creationTime;
    }

    @Override
    public String getId() {
        return id;
    }

    @Override
    public long getLastAccessedTime() {
        ensureValid();
        return lastAccessedTime;
    }

    @Override
    public ServletContext getServletContext() {
        return servletContext;
    }

    @Override
    public void setMaxInactiveInterval(int interval) {
        // m4（R6）：HttpSession 规范——会话已失效时调用必须抛 IllegalStateException。
        ensureValid();
        this.maxInactiveInterval = interval;
    }

    @Override
    public int getMaxInactiveInterval() {
        return maxInactiveInterval;
    }

    @Override
    public Object getAttribute(String name) {
        ensureValid();
        return name == null ? null : attributes.get(name);
    }

    @Override
    public Enumeration<String> getAttributeNames() {
        ensureValid();
        return Collections.enumeration(attributes.keySet());
    }

    @Override
    public synchronized void setAttribute(String name, Object value) {
        ensureValid();
        if (name == null) {
            throw new IllegalArgumentException("Attribute name must not be null");
        }
        if (value == null) {
            removeAttribute(name);
            return;
        }
        Object old = attributes.get(name);
        // m4（R6）：valueBound 必须在属性对新值可见之前触发（回调中 getAttribute 仍读到旧值/null）；
        // 随后写入新值，再触发旧值的 valueUnbound（此时 getAttribute 已指向新值）。
        if (value instanceof HttpSessionBindingListener listener) {
            if (old != value) {
                listener.valueBound(new HttpSessionBindingEvent(this, name, value));
            }
        }
        attributes.put(name, value);
        if (old != null && old != value && old instanceof HttpSessionBindingListener listener) {
            listener.valueUnbound(new HttpSessionBindingEvent(this, name, old));
        }
        if (old == null) {
            manager.fireAttributeAdded(this, name, value);
        } else {
            manager.fireAttributeReplaced(this, name, old);
        }
    }

    @Override
    public synchronized void removeAttribute(String name) {
        ensureValid();
        if (name == null) {
            return;
        }
        Object old = attributes.remove(name);
        if (old != null) {
            if (old instanceof HttpSessionBindingListener listener) {
                listener.valueUnbound(new HttpSessionBindingEvent(this, name, old));
            }
            manager.fireAttributeRemoved(this, name, old);
        }
    }

    /**
     * 失效会话（2026-12-26 R6 审查 M7）。
     *
     * <p>顺序对齐 Tomcat {@code StandardSession.expire}：先在会话仍有效、属性仍可读时通知
     * {@link jakarta.servlet.http.HttpSessionListener#sessionDestroyed}；随后把会话标记为失效，
     * 再逐个清空属性（触发 {@link HttpSessionBindingListener#valueUnbound} 与
     * {@link jakarta.servlet.http.HttpSessionAttributeListener#attributeRemoved}）；最后从管理器
     * 移除并删除持久化快照。并发 invalidate 只有一个胜者，其余抛 {@link IllegalStateException}
     * （不重复通知）；过期清理路径会捕获该异常（幂等）。</p>
     */
    @Override
    public synchronized void invalidate() {
        invalidateInternal(true);
    }

    /** 容器后台过期/淘汰/关闭路径：不标记为“应用显式失效”，保留当前请求缓存会话语义。 */
    @Override
    public synchronized void invalidateByContainer() {
        invalidateInternal(false);
    }

    @Override
    public boolean invalidatedByApplication() {
        return invalidatedByApplication.get();
    }

    private synchronized void invalidateInternal(boolean byApplication) {
        if (!valid.get()) {
            throw new IllegalStateException("Session [" + id + "] has already been invalidated");
        }
        if (!expiring.compareAndSet(false, true)) {
            throw new IllegalStateException("Session [" + id + "] is already being invalidated");
        }
        if (byApplication) {
            invalidatedByApplication.set(true);
        }
        try {
            // 1) sessionDestroyed：此时会话仍有效、属性可读（Tomcat 语义）
            try {
                manager.fireSessionDestroyed(this);
            } catch (RuntimeException e) {
                manager.logSessionCallbackFailure("sessionDestroyed", e);
            }
            // 2) 标记失效（sessionDestroyed 之后）
            valid.set(false);
            // 3) 清空属性：valueUnbound + attributeRemoved（不再保留无通知的静默清空）
            for (String name : new ArrayList<>(attributes.keySet())) {
                Object value = attributes.remove(name);
                if (value == null) {
                    continue;
                }
                if (value instanceof HttpSessionBindingListener listener) {
                    try {
                        listener.valueUnbound(new HttpSessionBindingEvent(this, name, value));
                    } catch (RuntimeException e) {
                        manager.logSessionCallbackFailure("valueUnbound", e);
                    }
                }
                try {
                    manager.fireAttributeRemoved(this, name, value);
                } catch (RuntimeException e) {
                    manager.logSessionCallbackFailure("attributeRemoved", e);
                }
            }
            attributes.clear();
            // 4) 从管理器移除 + 删除持久化快照
            manager.sessionInvalidated(this);
        } finally {
            expiring.set(false);
        }
    }

    @Override
    public boolean isNew() {
        ensureValid();
        return isNew;
    }

    @Override
    public String toString() {
        return "OwcpSession[id=" + id + ", valid=" + valid.get() + ']';
    }
}
