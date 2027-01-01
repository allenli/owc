package com.openweb.owc.core.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

class DefaultEventBusTest {

    private static final class TestEvent extends BaseEvent {
        private final String payload;

        TestEvent(String topic, String payload) {
            super(topic, "test-source");
            this.payload = payload;
        }
    }

    @Test
    void publishDispatchesInSubscriptionOrder() {
        EventBus bus = new DefaultEventBus();
        List<String> received = new CopyOnWriteArrayList<>();
        bus.subscribe("t", (TestEvent e) -> received.add("a:" + e.payload));
        bus.subscribe("t", (TestEvent e) -> received.add("b:" + e.payload));
        bus.publish(new TestEvent("t", "x"));
        assertThat(received).containsExactly("a:x", "b:x");
    }

    @Test
    void topicsAreIsolated() {
        EventBus bus = new DefaultEventBus();
        List<String> received = new CopyOnWriteArrayList<>();
        bus.subscribe("a", (TestEvent e) -> received.add(e.payload));
        bus.publish(new TestEvent("b", "should-not-arrive"));
        assertThat(received).isEmpty();
        assertThat(bus.topics()).containsExactly("a");
        assertThat(bus.subscriberCount("a")).isEqualTo(1);
    }

    @Test
    void handlerExceptionDoesNotAffectOtherSubscribers() {
        EventBus bus = new DefaultEventBus();
        List<String> received = new CopyOnWriteArrayList<>();
        bus.subscribe("t", (TestEvent e) -> {
            throw new IllegalStateException("boom");
        });
        bus.subscribe("t", (TestEvent e) -> received.add(e.payload));
        bus.publish(new TestEvent("t", "x"));
        assertThat(received).containsExactly("x");
    }

    @Test
    void unsubscribeStopsDelivery() {
        EventBus bus = new DefaultEventBus();
        List<String> received = new CopyOnWriteArrayList<>();
        Subscription subscription = bus.subscribe("t", (TestEvent e) -> received.add(e.payload));
        bus.publish(new TestEvent("t", "1"));
        bus.unsubscribe(subscription);
        assertThat(subscription.isActive()).isFalse();
        bus.publish(new TestEvent("t", "2"));
        assertThat(received).containsExactly("1");
        assertThat(bus.topics()).isEmpty();
    }

    @Test
    void clearRemovesAllSubscribers() {
        EventBus bus = new DefaultEventBus();
        List<String> received = new CopyOnWriteArrayList<>();
        bus.subscribe("t", (TestEvent e) -> received.add(e.payload));
        bus.clear();
        bus.publish(new TestEvent("t", "x"));
        assertThat(received).isEmpty();
    }
}
