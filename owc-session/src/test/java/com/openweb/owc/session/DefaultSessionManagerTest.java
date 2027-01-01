package com.openweb.owc.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DefaultSessionManagerTest {

    private DefaultSessionManager manager;

    @BeforeEach
    void setUp() throws Exception {
        manager = new DefaultSessionManager();
        manager.setServletContext(null);
        manager.setListenerSupport(new SessionListenerSupport() {
        });
        manager.init();
        manager.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (manager.getState() == com.openweb.owc.core.lifecycle.LifecycleState.STARTED) {
            manager.stop();
        }
        manager.destroy();
    }

    @Test
    void createAndFindSession() {
        Session created = manager.createSession();
        assertThat(created.id()).hasSize(22);
        assertThat(manager.idGenerator().isValid(created.id())).isTrue();
        assertThat(manager.activeSessions()).isEqualTo(1);

        Session found = manager.findSession(created.id());
        assertThat(found).isSameAs(created);
    }

    @Test
    void findSessionRejectsMalformedId() {
        manager.createSession();
        assertThat(manager.findSession("not-an-id")).isNull();
        assertThat(manager.findSession("../../etc/passwd")).isNull();
        assertThat(manager.findSession(null)).isNull();
        assertThat(manager.findSession("aaaaaaaaaaaaaaaaaaaaaa")).isNull(); // 合法格式但不存在
    }

    @Test
    void maxSessionsLimitIsAtomicUnderConcurrentCreation() throws Exception {
        // 2026-12-26 R6 审查 L1：旧实现 check-then-put 竞态 → 并发下 maxSessions 可被大幅突破（max=1 实际数十）。
        manager.setMaxSessions(2);
        int n = 32;
        java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(n);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger created = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger rejected = new java.util.concurrent.atomic.AtomicInteger();
        java.util.List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Thread t = new Thread(() -> {
                ready.countDown();
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                try {
                    manager.createSession();
                    created.incrementAndGet();
                } catch (IllegalStateException e) {
                    rejected.incrementAndGet();
                }
            });
            threads.add(t);
            t.start();
        }
        ready.await();
        go.countDown();
        for (Thread t : threads) {
            t.join();
        }
        assertThat(created.get()).as("max=2 时并发创建成功数必须 ≤2（原子 check+put）").isLessThanOrEqualTo(2);
        assertThat(rejected.get()).isEqualTo(n - created.get());
        assertThat(manager.activeSessions()).isLessThanOrEqualTo(2);
    }

    @Test
    void maxSessionsLimitEvictsExpiredSessionsBeforeRejecting() throws Exception {
        // 2026-12-26 R6 审查 F-M2：过期但尚未被 backgroundProcess 清理的会话不应继续占 maxSessions 名额。
        manager.setMaxSessions(1);
        var first = manager.createSession();
        first.setMaxInactiveInterval(1);
        Thread.sleep(1_150L);
        var second = manager.createSession();
        assertThat(second).isNotNull();
        assertThat(first.isValid()).as("过期旧会话应被清理/失效").isFalse();
        assertThat(manager.activeSessions()).isEqualTo(1);
    }

    @Test
    void maxSessionsLimitRejectsCreationAndCleansInvalidEntries() {
        manager.setMaxSessions(2);
        Session first = manager.createSession();
        manager.createSession();
        assertThatThrownBy(manager::createSession)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("max sessions per context exceeded: 2");
        // 失效会话可被清理 → 空出名额
        first.invalidate();
        Session third = manager.createSession();
        assertThat(third).isNotNull();
        assertThat(manager.activeSessions()).isEqualTo(2);
        // 不限（<=0）恢复：可继续创建
        manager.setMaxSessions(0);
        manager.createSession();
        manager.createSession();
        assertThat(manager.activeSessions()).isEqualTo(4);
    }

    @Test
    void sessionIsNewOnlyUntilAccessed() {
        OwcpSession session = (OwcpSession) manager.createSession();
        assertThat(session.isNew()).isTrue();
        session.access();
        assertThat(session.isNew()).isFalse();
    }

    @Test
    void attributesAreStoredAndRemoved() {
        OwcpSession session = (OwcpSession) manager.createSession();
        session.setAttribute("user", "alice");
        assertThat(session.getAttribute("user")).isEqualTo("alice");
        assertThat(java.util.Collections.list(session.getAttributeNames())).contains("user");
        session.removeAttribute("user");
        assertThat(session.getAttribute("user")).isNull();
        session.setAttribute("nulled", "x");
        session.setAttribute("nulled", null); // 按规范等价 remove
        assertThat(session.getAttribute("nulled")).isNull();
    }

    @Test
    void invalidateRemovesSessionAndRejectsFurtherAccess() {
        Session session = manager.createSession();
        String id = session.id();
        session.invalidate();
        assertThat(manager.findSession(id)).isNull();
        assertThat(manager.activeSessions()).isZero();
        assertThatThrownBy(() -> session.getAttribute("k")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(session::invalidate).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void changeSessionIdRotatesAndOldIdBecomesInvalid() {
        Session session = manager.createSession();
        String oldId = session.id();
        List<String> oldIds = new ArrayList<>();
        manager.setListenerSupport(new SessionListenerSupport() {
            @Override
            public void sessionIdChanged(HttpSession s, String previous) {
                oldIds.add(previous);
            }
        });
        manager.changeSessionId(session);
        String newId = session.id();
        assertThat(newId).isNotEqualTo(oldId);
        assertThat(oldIds).containsExactly(oldId);
        assertThat(manager.findSession(oldId)).isNull();
        assertThat(manager.findSession(newId)).isSameAs(session);
    }

    @Test
    void sessionTimeoutExpiresViaBackgroundProcess() throws Exception {
        OwcpSession session = (OwcpSession) manager.createSession();
        session.setMaxInactiveInterval(1);
        Thread.sleep(1100);
        manager.backgroundProcess();
        assertThat(manager.findSession(session.id())).isNull();
        assertThat(manager.activeSessions()).isZero();
    }

    @Test
    void listenerSupportReceivesLifecycleAndAttributeEvents() {
        List<String> events = new ArrayList<>();
        manager.setListenerSupport(new SessionListenerSupport() {
            @Override
            public void sessionCreated(HttpSession session) {
                events.add("created");
            }

            @Override
            public void sessionDestroyed(HttpSession session) {
                events.add("destroyed");
            }

            @Override
            public void attributeAdded(HttpSession session, String name, Object value) {
                events.add("added:" + name);
            }

            @Override
            public void attributeReplaced(HttpSession session, String name, Object value) {
                events.add("replaced:" + name);
            }

            @Override
            public void attributeRemoved(HttpSession session, String name, Object value) {
                events.add("removed:" + name);
            }
        });
        OwcpSession session = (OwcpSession) manager.createSession();
        session.setAttribute("a", "1");
        session.setAttribute("a", "2");
        session.removeAttribute("a");
        session.invalidate();
        assertThat(events).containsExactly("created", "added:a", "replaced:a", "removed:a", "destroyed");
    }

    @Test
    void bindingListenerIsNotified() {
        AtomicInteger bound = new AtomicInteger();
        AtomicInteger unbound = new AtomicInteger();
        Object value = new HttpSessionBindingListener() {
            @Override
            public void valueBound(HttpSessionBindingEvent event) {
                bound.incrementAndGet();
            }

            @Override
            public void valueUnbound(HttpSessionBindingEvent event) {
                unbound.incrementAndGet();
            }
        };
        OwcpSession session = (OwcpSession) manager.createSession();
        session.setAttribute("binding", value);
        session.removeAttribute("binding");
        assertThat(bound.get()).isEqualTo(1);
        assertThat(unbound.get()).isEqualTo(1);
    }

    @Test
    void stopInvalidatesAllSessions() throws Exception {
        manager.createSession();
        manager.createSession();
        assertThat(manager.activeSessions()).isEqualTo(2);
        manager.stop();
        assertThat(manager.activeSessions()).isZero();
    }
}
