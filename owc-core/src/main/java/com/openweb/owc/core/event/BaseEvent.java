package com.openweb.owc.core.event;

/**
 * 事件基类。
 */
public abstract class BaseEvent implements Event {

    private final String topic;
    private final long timestamp;
    private final Object source;

    protected BaseEvent(String topic) {
        this(topic, null);
    }

    protected BaseEvent(String topic, Object source) {
        this.topic = topic;
        this.timestamp = System.currentTimeMillis();
        this.source = source;
    }

    @Override
    public String topic() {
        return topic;
    }

    @Override
    public long timestamp() {
        return timestamp;
    }

    @Override
    public Object source() {
        return source;
    }
}
