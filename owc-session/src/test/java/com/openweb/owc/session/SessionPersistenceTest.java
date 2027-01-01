package com.openweb.owc.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpSessionActivationListener;
import jakarta.servlet.http.HttpSessionEvent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Phase 6：Session 持久化（SessionStore SPI + FileSessionStore + 恢复/激活监听）。
 */
class SessionPersistenceTest {

    @TempDir
    Path tempDir;

    private DefaultSessionManager manager(FileSessionStore store) throws Exception {
        DefaultSessionManager m = new DefaultSessionManager();
        m.setSessionStore(store);
        m.setServletContext(null);
        m.setListenerSupport(new SessionListenerSupport() {
        });
        m.init();
        m.start();
        return m;
    }

    private static void close(DefaultSessionManager m) throws Exception {
        if (m.getState() == com.openweb.owc.core.lifecycle.LifecycleState.STARTED) {
            m.stop();
        }
        m.destroy();
    }

    // ------------------------------------------------------------------

    @Test
    void sessionsSurviveRestartThroughFileStore() throws Exception {
        FileSessionStore store = new FileSessionStore(tempDir.resolve("sessions"));
        DefaultSessionManager m1 = manager(store);
        Session session = m1.createSession();
        session.setAttribute("user", "alice");
        session.setAttribute("counter", 7);
        session.setMaxInactiveInterval(600);
        long creationTime = session.creationTime();
        String id = session.id();

        m1.backgroundProcess();
        assertThat(store.load(id)).isNotNull();
        close(m1);

        DefaultSessionManager m2 = manager(store);
        assertThat(m2.activeSessions()).isEqualTo(1);
        Session restored = m2.findSession(id);
        assertThat(restored).isNotNull();
        assertThat(restored.getAttribute("user")).isEqualTo("alice");
        assertThat(restored.getAttribute("counter")).isEqualTo(7);
        assertThat(restored.creationTime()).isEqualTo(creationTime);
        assertThat(restored.maxInactiveInterval()).isEqualTo(600);
        close(m2);
    }

    @Test
    void invalidateAndChangeSessionIdManagePersistedFiles() throws Exception {
        FileSessionStore store = new FileSessionStore(tempDir.resolve("sessions"));
        DefaultSessionManager m = manager(store);

        Session first = m.createSession();
        first.setAttribute("k", "v");
        m.backgroundProcess();
        assertThat(store.load(first.id())).isNotNull();

        m.removeSession(first.id());
        assertThat(m.activeSessions()).isZero();
        assertThat(store.load(first.id())).isNull();

        Session second = m.createSession();
        second.setAttribute("a", "b");
        m.backgroundProcess();
        String oldId = second.id();
        assertThat(store.load(oldId)).isNotNull();

        m.changeSessionId(second);
        String newId = second.id();
        assertThat(newId).isNotEqualTo(oldId);
        assertThat(store.load(oldId)).isNull();
        assertThat(store.load(newId)).isNotNull();
        close(m);
    }

    @Test
    void expiredSessionsAreNotRestoredAndFilesRemoved() throws Exception {
        FileSessionStore store = new FileSessionStore(tempDir.resolve("sessions"));
        DefaultSessionManager m1 = manager(store);
        Session session = m1.createSession();
        session.setMaxInactiveInterval(1);
        m1.backgroundProcess();
        String id = session.id();
        assertThat(store.load(id)).isNotNull();
        close(m1);

        Thread.sleep(1500);

        DefaultSessionManager m2 = manager(store);
        assertThat(m2.activeSessions()).isZero();
        assertThat(m2.findSession(id)).isNull();
        assertThat(store.load(id)).isNull();
        close(m2);
    }

    static class ActivationBean implements HttpSessionActivationListener, Serializable {
        private static final long serialVersionUID = 1L;
        String name = "bean";
        transient int willPassivate;
        transient int didActivate;

        @Override
        public void sessionWillPassivate(HttpSessionEvent se) {
            willPassivate++;
        }

        @Override
        public void sessionDidActivate(HttpSessionEvent se) {
            didActivate++;
        }
    }

    @Test
    void activationListenerIsNotifiedOnPassivationAndActivation() throws Exception {
        FileSessionStore store = new FileSessionStore(tempDir.resolve("sessions"));
        DefaultSessionManager m1 = manager(store);
        Session session = m1.createSession();
        ActivationBean bean = new ActivationBean();
        session.setAttribute("bean", bean);

        m1.backgroundProcess();
        assertThat(bean.willPassivate).isGreaterThanOrEqualTo(1);
        close(m1);

        DefaultSessionManager m2 = manager(store);
        Session restored = m2.findSession(session.id());
        assertThat(restored).isNotNull();
        Object value = restored.getAttribute("bean");
        assertThat(value).isInstanceOf(ActivationBean.class);
        assertThat(((ActivationBean) value).didActivate).isEqualTo(1);
        assertThat(((ActivationBean) value).name).isEqualTo("bean");
        close(m2);
    }

    @Test
    void nonSerializableAttributesAreSkippedWithoutFailingPersistence() throws Exception {
        FileSessionStore store = new FileSessionStore(tempDir.resolve("sessions"));
        DefaultSessionManager m1 = manager(store);
        Session session = m1.createSession();
        session.setAttribute("good", "ok");
        session.setAttribute("bad", new Object());
        m1.backgroundProcess();

        SessionData data = store.load(session.id());
        assertThat(data).isNotNull();
        assertThat(data.attributes()).containsEntry("good", "ok").doesNotContainKey("bad");
        close(m1);

        DefaultSessionManager m2 = manager(store);
        Session restored = m2.findSession(session.id());
        assertThat(restored).isNotNull();
        assertThat(restored.getAttribute("good")).isEqualTo("ok");
        assertThat(restored.getAttribute("bad")).isNull();
        close(m2);
    }

    @Test
    void fileStoreRoundTripAndCorruptionHandling() throws Exception {
        Path dir = tempDir.resolve("store");
        FileSessionStore store = new FileSessionStore(dir);
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("n", 42);
        SessionData data = new SessionData("abc_DEF-123", 1000L, 2000L, 1800, attrs);
        store.save(data);
        SessionData loaded = store.load("abc_DEF-123");
        assertThat(loaded).isNotNull();
        assertThat(loaded.creationTime()).isEqualTo(1000L);
        assertThat(loaded.lastAccessedTime()).isEqualTo(2000L);
        assertThat(loaded.maxInactiveInterval()).isEqualTo(1800);
        assertThat(loaded.attributes()).containsEntry("n", 42);

        // 覆盖保存
        store.save(new SessionData("abc_DEF-123", 1000L, 3000L, 1800, Map.of("n", 43)));
        assertThat(store.load("abc_DEF-123").lastAccessedTime()).isEqualTo(3000L);

        // 损坏文件被跳过
        Files.writeString(dir.resolve("corrupt.session"), "not-serialized-data", StandardCharsets.UTF_8);
        List<SessionData> all = store.loadAll();
        assertThat(all).extracting(SessionData::id).containsExactly("abc_DEF-123");

        // 删除 / 清空
        store.delete("abc_DEF-123");
        assertThat(store.load("abc_DEF-123")).isNull();
        store.delete("abc_DEF-123"); // 幂等
        store.clear();
        assertThat(store.loadAll()).isEmpty();

        // 路径穿越 id 被拒绝
        assertThatThrownBy(() -> store.save(new SessionData("../evil", 0, 0, 0, Map.of())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.load("../../etc/passwd"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
