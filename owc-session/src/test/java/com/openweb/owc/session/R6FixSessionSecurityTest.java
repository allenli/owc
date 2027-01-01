package com.openweb.owc.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * R6 审查回归：M1（会话持久化并发）、M7（sessionDestroyed 可读 + attributeRemoved）、
 * M14（过期会话并发 findSession 不抛 ISE）。2026-12-26。
 */
class R6FixSessionSecurityTest {

    @TempDir
    Path tempDir;

    /** save() 可被闩锁阻塞的存储（模拟慢 DB / 持久化在途）。 */
    static final class SlowStore implements SessionStore {
        final Map<String, SessionData> data = new ConcurrentHashMap<>();
        final CountDownLatch saveEntered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean block = new AtomicBoolean(true);

        @Override
        public void save(SessionData d) throws IOException {
            if (block.get()) {
                saveEntered.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            data.put(d.id(), d);
        }

        @Override
        public SessionData load(String id) {
            return data.get(id);
        }

        @Override
        public List<SessionData> loadAll() {
            return new ArrayList<>(data.values());
        }

        @Override
        public void delete(String id) {
            data.remove(id);
        }

        @Override
        public void clear() {
            data.clear();
        }
    }

    private static DefaultSessionManager manager(SessionStore store, SessionListenerSupport support) throws Exception {
        DefaultSessionManager m = new DefaultSessionManager();
        if (store != null) {
            m.setSessionStore(store);
        }
        m.setServletContext(null);
        if (support != null) {
            m.setListenerSupport(support);
        }
        m.init();
        m.start();
        return m;
    }

    private static void close(DefaultSessionManager m) throws Exception {
        m.stop();
        m.destroy();
    }

    // ------------------------------------------------------------------
    // M1: invalidate vs background persist
    // ------------------------------------------------------------------

    @Test
    void invalidateRacingBackgroundPersistDoesNotResurrectSession() throws Exception {
        SlowStore store = new SlowStore();
        AtomicInteger destroyed = new AtomicInteger();
        DefaultSessionManager m = manager(store, new SessionListenerSupport() {
            @Override
            public void sessionDestroyed(HttpSession session) {
                destroyed.incrementAndGet();
            }
        });
        Session s = m.createSession();
        s.setAttribute("user", "alice");
        String id = s.id();

        Thread bg = new Thread(() -> m.backgroundProcess(), "r6-bg-persist");
        bg.start();
        assertThat(store.saveEntered.await(5, TimeUnit.SECONDS)).as("background save entered store.save").isTrue();

        // 会话失效不得被慢 store.save 阻塞；删除后 store 中立即没有旧 id
        long start = System.currentTimeMillis();
        s.invalidate();
        assertThat(System.currentTimeMillis() - start).as("invalidate must not block on in-flight save")
                .isLessThan(3000);
        assertThat(m.findSession(id)).isNull();
        assertThat(store.data).doesNotContainKey(id);

        // 放行在途 save：写后复核必须清理失效快照（不复活）
        store.release.countDown();
        bg.join(5000);
        assertThat(bg.isAlive()).isFalse();
        assertThat(store.data).as("in-flight save must not leave invalidated snapshot").doesNotContainKey(id);
        assertThat(destroyed.get()).isEqualTo(1);

        // 模拟重启：新 manager 从同一 store 恢复 → 旧 id 不再有效
        DefaultSessionManager m2 = manager(store, null);
        assertThat(m2.findSession(id)).isNull();
        assertThat(m2.activeSessions()).isZero();
        close(m2);
        close(m);
    }

    @Test
    void changeSessionIdRacingBackgroundPersistDoesNotResurrectOldId() throws Exception {
        SlowStore store = new SlowStore();
        DefaultSessionManager m = manager(store, null);
        Session s = m.createSession();
        s.setAttribute("user", "alice");
        String oldId = s.id();

        Thread bg = new Thread(() -> m.backgroundProcess(), "r6-bg-persist");
        bg.start();
        assertThat(store.saveEntered.await(5, TimeUnit.SECONDS)).isTrue();
        store.block.set(false);

        AtomicReference<Throwable> rotateError = new AtomicReference<>();
        Thread rotate = new Thread(() -> {
            try {
                m.changeSessionId(s);
            } catch (Throwable t) {
                rotateError.set(t);
            }
        }, "r6-rotate");
        rotate.start();

        long deadline = System.currentTimeMillis() + 5000;
        while (s.id().equals(oldId) && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertThat(s.id()).isNotEqualTo(oldId);
        String newId = s.id();

        store.release.countDown();
        rotate.join(5000);
        bg.join(5000);
        assertThat(rotateError.get()).isNull();
        assertThat(rotate.isAlive()).isFalse();
        assertThat(bg.isAlive()).isFalse();

        assertThat(store.data).as("old id snapshot must be cleaned").doesNotContainKey(oldId);
        assertThat(store.data).as("new id snapshot must exist").containsKey(newId);
        assertThat(store.data.get(newId).attributes()).containsEntry("user", "alice");

        DefaultSessionManager m2 = manager(store, null);
        assertThat(m2.findSession(oldId)).isNull();
        Session restored = m2.findSession(newId);
        assertThat(restored).isNotNull();
        assertThat(restored.getAttribute("user")).isEqualTo("alice");
        close(m2);
        close(m);
    }

    // ------------------------------------------------------------------
    // M7: sessionDestroyed 可读 + attributeRemoved / valueUnbound
    // ------------------------------------------------------------------

    static final class BoundBean implements HttpSessionBindingListener, Serializable {
        private static final long serialVersionUID = 1L;
        final AtomicInteger unbound = new AtomicInteger();

        @Override
        public void valueBound(HttpSessionBindingEvent event) {
        }

        @Override
        public void valueUnbound(HttpSessionBindingEvent event) {
            unbound.incrementAndGet();
        }
    }

    @Test
    void sessionDestroyedSeesReadableAttributesAndAttributeRemovedFires() throws Exception {
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<Object> seenUser = new AtomicReference<>();
        AtomicReference<Boolean> seenValid = new AtomicReference<>();
        AtomicReference<String> seenId = new AtomicReference<>();
        AtomicReference<String> seenError = new AtomicReference<>();
        DefaultSessionManager m = manager(null, new SessionListenerSupport() {
            @Override
            public void sessionDestroyed(HttpSession session) {
                events.add("destroyed");
                try {
                    seenUser.set(session.getAttribute("user"));
                    seenValid.set(session instanceof Session internal && internal.isValid());
                    seenId.set(session.getId());
                    session.getCreationTime();
                    session.getLastAccessedTime();
                    session.getAttributeNames();
                } catch (RuntimeException e) {
                    seenError.set(e.toString());
                }
            }

            @Override
            public void attributeRemoved(HttpSession session, String name, Object value) {
                events.add("removed:" + name);
            }
        });
        OwcpSession session = (OwcpSession) m.createSession();
        session.setAttribute("user", "alice");
        BoundBean bean = new BoundBean();
        session.setAttribute("bean", bean);

        session.invalidate();

        assertThat(seenError.get()).isNull();
        assertThat(seenUser.get()).as("sessionDestroyed must see readable attributes").isEqualTo("alice");
        assertThat(seenValid.get()).as("session still valid during sessionDestroyed").isTrue();
        assertThat(seenId.get()).isEqualTo(session.id());
        assertThat(events).contains("destroyed", "removed:user", "removed:bean");
        assertThat(events.indexOf("destroyed")).as("sessionDestroyed before attributeRemoved")
                .isLessThan(events.indexOf("removed:user"));
        assertThat(events).filteredOn(e -> e.equals("destroyed")).hasSize(1);
        assertThat(events).filteredOn(e -> e.equals("removed:user")).hasSize(1);
        assertThat(events).filteredOn(e -> e.equals("removed:bean")).hasSize(1);
        assertThat(bean.unbound.get()).as("valueUnbound on invalidate").isEqualTo(1);

        // invalidate 后普通访问仍 ISE
        assertThat(session.isValid()).isFalse();
        assertThatThrownBy(() -> session.getAttribute("user")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(session::invalidate).isInstanceOf(IllegalStateException.class);
        assertThat(m.findSession(session.id())).isNull();
        assertThat(m.activeSessions()).isZero();
        close(m);
    }

    // ------------------------------------------------------------------
    // M14: 过期会话并发 findSession / backgroundProcess → 全 null、无异常、单次通知
    // ------------------------------------------------------------------

    @Test
    void concurrentFindSessionOnExpiredSessionReturnsNullWithoutException() throws Exception {
        AtomicInteger destroyed = new AtomicInteger();
        AtomicInteger removed = new AtomicInteger();
        DefaultSessionManager m = manager(null, new SessionListenerSupport() {
            @Override
            public void sessionDestroyed(HttpSession session) {
                destroyed.incrementAndGet();
            }

            @Override
            public void attributeRemoved(HttpSession session, String name, Object value) {
                removed.incrementAndGet();
            }
        });
        Session s = m.createSession();
        s.setAttribute("user", "alice");
        s.setMaxInactiveInterval(1);
        Thread.sleep(1_150L);

        int n = 8;
        CyclicBarrier barrier = new CyclicBarrier(n);
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
        List<Session> results = Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Thread t = new Thread(() -> {
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                    results.add(m.findSession(s.id()));
                } catch (Throwable t1) {
                    errors.add(t1);
                }
            });
            threads.add(t);
            t.start();
        }
        for (Thread t : threads) {
            t.join(5000);
        }
        assertThat(errors).as("concurrent expiry must not leak IllegalStateException").isEmpty();
        assertThat(results).hasSize(n).allMatch(r -> r == null);
        assertThat(destroyed.get()).as("exactly one sessionDestroyed").isEqualTo(1);
        assertThat(removed.get()).as("attributeRemoved for remaining attribute").isEqualTo(1);
        assertThat(m.activeSessions()).isZero();
        assertThat(m.findSession(s.id())).isNull();
        close(m);
    }

    @Test
    void concurrentBackgroundExpiryAndFindSessionAreIdempotent() throws Exception {
        AtomicInteger destroyed = new AtomicInteger();
        DefaultSessionManager m = manager(null, new SessionListenerSupport() {
            @Override
            public void sessionDestroyed(HttpSession session) {
                destroyed.incrementAndGet();
            }
        });
        Session s = m.createSession();
        s.setAttribute("user", "alice");
        s.setMaxInactiveInterval(1);
        Thread.sleep(1_150L);

        int n = 8;
        CyclicBarrier barrier = new CyclicBarrier(n);
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            final boolean expire = i % 2 == 0;
            Thread t = new Thread(() -> {
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                    if (expire) {
                        m.backgroundProcess();
                    } else {
                        m.findSession(s.id());
                    }
                } catch (Throwable t1) {
                    errors.add(t1);
                }
            });
            threads.add(t);
            t.start();
        }
        for (Thread t : threads) {
            t.join(5000);
        }
        assertThat(errors).isEmpty();
        assertThat(destroyed.get()).isEqualTo(1);
        assertThat(m.activeSessions()).isZero();
        assertThat(m.findSession(s.id())).isNull();
        close(m);
    }

    // ------------------------------------------------------------------
    // M1: FileSessionStore 同 id 并发 save 不损坏/不丢失
    // ------------------------------------------------------------------

    @Test
    void concurrentFileStoreSaveSameIdNeverCorruptsOrLosesSnapshot() throws Exception {
        for (int round = 0; round < 20; round++) {
            Path dir = tempDir.resolve("store-" + round);
            FileSessionStore store = new FileSessionStore(dir);
            byte[] b1 = new byte[64 * 1024];
            byte[] b2 = new byte[192 * 1024];
            Arrays.fill(b1, (byte) 1);
            Arrays.fill(b2, (byte) 2);
            String id = "abcdefghijklmnopqrstuv";
            SessionData d1 = new SessionData(id, 1L, 2L, 1800, Map.of("p", b1));
            SessionData d2 = new SessionData(id, 3L, 4L, 1800, Map.of("p", b2));
            CountDownLatch go = new CountDownLatch(1);
            List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
            Thread t1 = new Thread(() -> {
                try {
                    go.await();
                    store.save(d1);
                } catch (Throwable t) {
                    errors.add(t);
                }
            });
            Thread t2 = new Thread(() -> {
                try {
                    go.await();
                    store.save(d2);
                } catch (Throwable t) {
                    errors.add(t);
                }
            });
            t1.start();
            t2.start();
            go.countDown();
            t1.join(10000);
            t2.join(10000);
            assertThat(errors).as("round " + round + " concurrent save errors").isEmpty();
            SessionData loaded = store.load(id);
            assertThat(loaded).as("round " + round + " load after concurrent save").isNotNull();
            byte[] payload = (byte[]) loaded.attributes().get("p");
            assertThat(payload).isNotNull();
            assertThat(payload.length).isIn(b1.length, b2.length);
            byte expected = payload.length == b1.length ? (byte) 1 : (byte) 2;
            for (byte value : payload) {
                assertThat(value).as("round " + round + " payload must be intact (no interleaved writes)")
                        .isEqualTo(expected);
            }
            List<String> files = Files.list(dir).map(p -> p.getFileName().toString()).toList();
            assertThat(files).as("no leaked temp files").noneMatch(n -> n.endsWith(".tmp"));
            assertThat(files).containsExactly(id + ".session");
        }
    }

    @Test
    void defaultMaxInactiveIntervalTreatsZeroOrNegativeAsNeverExpire() throws Exception {
        DefaultSessionManager m = manager(null, null);
        m.setDefaultMaxInactiveInterval(0);
        Session s = m.createSession();
        assertThat(s.maxInactiveInterval()).isZero();
        m.setDefaultMaxInactiveInterval(-60);
        Session s2 = m.createSession();
        assertThat(s2.maxInactiveInterval()).isZero();
        assertThat(m.findSession(s.id())).isNotNull();
        close(m);
    }

    @Test
    void churnInvalidateAndBackgroundProcessNeverResurrectsAnySession() throws Exception {
        SlowStore store = new SlowStore();
        store.block.set(false);
        DefaultSessionManager m = manager(store, null);
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            Session s = m.createSession();
            s.setAttribute("i", i);
            ids.add(s.id());
        }
        // 并发：后台持久化 + 逐个失效 + 轮换
        Thread bg = new Thread(() -> {
            for (int i = 0; i < 8; i++) {
                m.backgroundProcess();
            }
        });
        bg.start();
        for (int i = 0; i < ids.size(); i++) {
            Session s = m.findSession(ids.get(i));
            if (s == null) {
                continue;
            }
            if (i % 2 == 0) {
                s.invalidate();
            } else {
                m.changeSessionId(s);
            }
        }
        bg.join(10000);
        assertThat(bg.isAlive()).isFalse();

        DefaultSessionManager m2 = manager(store, null);
        for (int i = 0; i < ids.size(); i++) {
            if (i % 2 == 0) {
                assertThat(store.data).as("invalidated session " + i + " must not be persisted")
                        .doesNotContainKey(ids.get(i));
                assertThat(m2.findSession(ids.get(i))).isNull();
            } else {
                assertThat(store.data).as("rotated old id " + i + " must not be persisted")
                        .doesNotContainKey(ids.get(i));
                assertThat(m2.findSession(ids.get(i))).isNull();
            }
        }
        close(m2);
        close(m);
    }
}
