package com.openweb.owc.session;

import java.io.Serializable;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 可持久化的会话快照（SessionStore 的存储单元）。
 *
 * <p>属性仅包含 {@link Serializable} 值（不可序列化的属性在快照时跳过并告警）。</p>
 */
public final class SessionData implements Serializable {

    private static final long serialVersionUID = 1L;

    private final String id;
    private final long creationTime;
    private final long lastAccessedTime;
    private final int maxInactiveInterval;
    private final Map<String, Object> attributes;

    public SessionData(String id, long creationTime, long lastAccessedTime, int maxInactiveInterval,
                       Map<String, Object> attributes) {
        this.id = id;
        this.creationTime = creationTime;
        this.lastAccessedTime = lastAccessedTime;
        this.maxInactiveInterval = maxInactiveInterval;
        this.attributes = attributes == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
    }

    public String id() {
        return id;
    }

    public long creationTime() {
        return creationTime;
    }

    public long lastAccessedTime() {
        return lastAccessedTime;
    }

    public int maxInactiveInterval() {
        return maxInactiveInterval;
    }

    public Map<String, Object> attributes() {
        return attributes;
    }

    @Override
    public String toString() {
        return "SessionData[id=" + id + ", attributes=" + attributes.keySet() + ']';
    }
}
