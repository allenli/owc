package com.openweb.owc.core.event;

/**
 * 事件处理器。
 */
@FunctionalInterface
public interface EventHandler<E extends Event> {

    void handle(E event);
}
