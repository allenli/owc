package com.openweb.owc.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * R7-A4（r6-container Minor 组）：m4 session 语义小项 + m6 FileSessionStore loadAll 校验。2026-12-26。
 */
class R7FixSessionMinorTest {

    @TempDir
    Path tempDir;

    private static DefaultSessionManager manager(SessionStore store, int maxSessions) throws Exception {
        DefaultSessionManager m = new DefaultSessionManager();
        if (store != null) {
            m.setSessionStore(store);
        }
        m.setServletContext(null);
        m.setMaxSessions(maxSessions);
        m.init();
        m.start();
        return m;
    }

    private static void close(DefaultSessionManager m) throws Exception {
        m.stop();
        m.destroy();
    }

    // ------------------------------------------------------------------
    // m4：失效会话 setMaxInactiveInterval → ISE
    // ------------------------------------------------------------------
    @Test
    void setMaxInactiveIntervalOnInvalidatedSessionThrowsIse() throws Exception {
        DefaultSessionManager m = manager(null, 100);
        OwcpSession s = (OwcpSession) m.createSession();
        s.setMaxInactiveInterval(60);
        assertThat(s.getMaxInactiveInterval()).isEqualTo(60);
        s.invalidate();
        assertThatThrownBy(() -> s.setMaxInactiveInterval(99))
                .as("setting maxInactiveInterval on invalidated session must throw ISE")
                .isInstanceOf(IllegalStateException.class);
        close(m);
    }

    // ------------------------------------------------------------------
    // m4：valueBound 在属性可用之前；valueUnbound 时新值已可见
    // ------------------------------------------------------------------
    static final class ProbeBean implements HttpSessionBindingListener, Serializable {
        private static final long serialVersionUID = 1L;
        final String name;
        final List<String> events;
        final List<Object> seen;

        ProbeBean(String name, List<String> events, List<Object> seen) {
            this.name = name;
            this.events = events;
            this.seen = seen;
        }

        @Override
        public void valueBound(HttpSessionBindingEvent event) {
            events.add("bound:" + name);
            seen.add(event.getSession().getAttribute("bean"));
        }

        @Override
        public void valueUnbound(HttpSessionBindingEvent event) {
            events.add("unbound:" + name);
            seen.add(event.getSession().getAttribute("bean"));
        }
    }

    @Test
    void valueBoundFiresBeforeAttributeBecomesVisible() throws Exception {
        DefaultSessionManager m = manager(null, 100);
        OwcpSession s = (OwcpSession) m.createSession();
        List<String> events = new ArrayList<>();
        List<Object> seen = new ArrayList<>();
        ProbeBean first = new ProbeBean("first", events, seen);
        s.setAttribute("bean", first);
        assertThat(events).containsExactly("bound:first");
        assertThat(seen).as("during valueBound the new value must not be visible yet").containsExactly((Object) null);
        assertThat(s.getAttribute("bean")).isSameAs(first);

        ProbeBean second = new ProbeBean("second", events, seen);
        s.setAttribute("bean", second);
        // valueBound(second) 先于写入 → 看到旧 first；valueUnbound(first) 在新值写入后 → 看到 second
        assertThat(events).containsExactly("bound:first", "bound:second", "unbound:first");
        assertThat(seen.get(0)).isNull();
        assertThat(seen.get(1)).isSameAs(first);
        assertThat(seen.get(2)).isSameAs(second);
        assertThat(s.getAttribute("bean")).isSameAs(second);
        close(m);
    }

    // ------------------------------------------------------------------
    // m4：restore 遵守 maxSessions
    // ------------------------------------------------------------------
    @Test
    void restoreRespectsMaxSessionsLimit() throws Exception {
        Path dir = tempDir.resolve("restore-max");
        FileSessionStore store = new FileSessionStore(dir);
        DefaultSessionManager m1 = manager(store, 10);
        m1.createSession().setAttribute("user", "a");
        m1.createSession().setAttribute("user", "b");
        m1.createSession().setAttribute("user", "c");
        m1.backgroundProcess();
        close(m1);

        DefaultSessionManager m2 = manager(store, 2);
        assertThat(m2.activeSessions()).as("restore must respect maxSessions=2 (not 3)").isEqualTo(2);
        close(m2);
        assertThat(store.loadAll()).hasSize(3); // 超出者快照保留（不删除）
    }

    // ------------------------------------------------------------------
    // m4/m6：restore 跳过非生成器格式 id；loadAll 校验文件名与 data.id 一致
    // ------------------------------------------------------------------
    @Test
    void restoreSkipsInvalidIdAndLoadAllValidatesFileNames() throws Exception {
        Path dir = tempDir.resolve("id-validation");
        FileSessionStore store = new FileSessionStore(dir);
        long now = System.currentTimeMillis();
        store.save(new SessionData("shortid", now, now, 1800, Map.of("k", "v")));
        store.save(new SessionData("aaaaaaaaaaaaaaaaaaaaaa", now, now, 1800, Map.of("k", "v")));
        // 文件名与 data.id 不一致（把合法快照复制成另一个名字）
        Files.copy(dir.resolve("aaaaaaaaaaaaaaaaaaaaaa.session"),
                dir.resolve("bbbbbbbbbbbbbbbbbbbbbb.session"));
        // 非法文件名（空格）
        Files.copy(dir.resolve("aaaaaaaaaaaaaaaaaaaaaa.session"), dir.resolve("bad name.session"));

        List<SessionData> all = store.loadAll();
        assertThat(all).as("loadAll must skip mismatched/illegal file names")
                .extracting(SessionData::id).containsExactlyInAnyOrder(
                        "shortid", "aaaaaaaaaaaaaaaaaaaaaa");

        DefaultSessionManager m = manager(store, 100);
        assertThat(m.activeSessions()).as("restore must skip non-idGenerator ids (shortid)").isEqualTo(1);
        close(m);
    }
}
