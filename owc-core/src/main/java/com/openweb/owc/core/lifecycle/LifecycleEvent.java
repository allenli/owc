package com.openweb.owc.core.lifecycle;

import java.util.EventObject;

/**
 * 生命周期事件。
 *
 * <p>type 取 {@link Lifecycle} 中的事件常量；source 为发出事件的组件。</p>
 */
public final class LifecycleEvent extends EventObject {

    private static final long serialVersionUID = 1L;

    private final String type;

    public LifecycleEvent(Lifecycle source, String type) {
        super(source);
        this.type = type;
    }

    public String type() {
        return type;
    }

    public Lifecycle lifecycle() {
        return (Lifecycle) getSource();
    }

    @Override
    public String toString() {
        return "LifecycleEvent[type=" + type + ", source="
                + (getSource() == null ? "null" : getSource().getClass().getSimpleName()) + ']';
    }
}
