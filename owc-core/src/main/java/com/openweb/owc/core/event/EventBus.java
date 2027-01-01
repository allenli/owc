package com.openweb.owc.core.event;

import java.util.Set;

/**
 * 进程内事件总线：按 topic 发布/订阅，用于解耦通知（部署事件、指标、审计）。
 *
 * <p>语义：publish 同步派发、按订阅注册顺序调用；处理器异常仅记录日志，
 * 不影响其他订阅者与发布方；订阅按 topic 隔离。</p>
 */
public interface EventBus {

    <E extends Event> Subscription subscribe(String topic, EventHandler<E> handler);

    void publish(Event event);

    void unsubscribe(Subscription subscription);

    int subscriberCount(String topic);

    Set<String> topics();

    void clear();
}
