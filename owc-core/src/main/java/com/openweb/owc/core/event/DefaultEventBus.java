package com.openweb.owc.core.event;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link EventBus} 默认实现。
 */
public final class DefaultEventBus implements EventBus {

    private static final Logger LOG = LoggerFactory.getLogger(DefaultEventBus.class);

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<HandlerEntry>> subscribers =
            new ConcurrentHashMap<>();

    @Override
    public <E extends Event> Subscription subscribe(String topic, EventHandler<E> handler) {
        HandlerEntry entry = new HandlerEntry(topic, handler);
        subscribers.computeIfAbsent(topic, k -> new CopyOnWriteArrayList<>()).add(entry);
        return entry;
    }

    @Override
    @SuppressWarnings("unchecked")
    public void publish(Event event) {
        CopyOnWriteArrayList<HandlerEntry> list = subscribers.get(event.topic());
        if (list == null || list.isEmpty()) {
            return;
        }
        for (HandlerEntry entry : list) {
            if (!entry.isActive()) {
                continue;
            }
            try {
                ((EventHandler<Event>) entry.handler()).handle(event);
            } catch (Throwable t) {
                LOG.error("Event handler failed for topic [{}]: {}", event.topic(), t.getMessage(), t);
            }
        }
    }

    @Override
    public void unsubscribe(Subscription subscription) {
        if (subscription instanceof HandlerEntry entry) {
            CopyOnWriteArrayList<HandlerEntry> list = subscribers.get(entry.topic());
            if (list != null) {
                list.remove(entry);
                entry.cancel();
                if (list.isEmpty()) {
                    subscribers.remove(entry.topic(), list);
                }
            }
        }
    }

    @Override
    public int subscriberCount(String topic) {
        CopyOnWriteArrayList<HandlerEntry> list = subscribers.get(topic);
        return list == null ? 0 : list.size();
    }

    @Override
    public Set<String> topics() {
        return Set.copyOf(subscribers.keySet());
    }

    @Override
    public void clear() {
        for (CopyOnWriteArrayList<HandlerEntry> list : subscribers.values()) {
            for (HandlerEntry entry : list) {
                entry.cancel();
            }
        }
        subscribers.clear();
    }

    private static final class HandlerEntry implements Subscription {
        private final String topic;
        private final EventHandler<? extends Event> handler;
        private volatile boolean active = true;

        private HandlerEntry(String topic, EventHandler<? extends Event> handler) {
            this.topic = topic;
            this.handler = handler;
        }

        private String topic() {
            return topic;
        }

        private EventHandler<? extends Event> handler() {
            return handler;
        }

        @Override
        public void cancel() {
            active = false;
        }

        @Override
        public boolean isActive() {
            return active;
        }
    }
}
