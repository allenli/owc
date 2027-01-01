package com.openweb.owc.core.lifecycle;

/**
 * 生命周期事件监听器。
 */
@FunctionalInterface
public interface LifecycleListener {

    void lifecycleEvent(LifecycleEvent event);
}
