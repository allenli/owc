package com.openweb.owc.servlet.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.security.Principal;
import java.util.Set;

import jakarta.servlet.http.HttpSession;

import org.junit.jupiter.api.Test;

import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.session.DefaultSessionManager;

/**
 * P2-7：JASPIC 会话身份单一存储 {@link JaspicSessionStore} 的读写/清除/序列化快照回归。
 * 使用真实 {@code DefaultSessionManager} 会话（而非 mock HttpSession）验证属性键与幂等清理。
 */
class JaspicSessionStoreTest {

    /** 模拟 AuthSessionState：可序列化快照 + 自定义 Principal 类型保留。 */
    static final class TestSnapshot implements JaspicSessionStore.Snapshot {
        private static final long serialVersionUID = 1L;
        private final Principal principal;
        private final Set<String> roles;
        private final String authType;

        TestSnapshot(Principal principal, Set<String> roles, String authType) {
            this.principal = principal;
            this.roles = roles == null ? Set.of() : Set.copyOf(roles);
            this.authType = authType;
        }

        @Override
        public Principal principal() {
            return principal;
        }

        @Override
        public Set<String> roles() {
            return roles;
        }

        @Override
        public String authType() {
            return authType;
        }
    }

    private static DefaultSessionManager manager;

    private static HttpSession newSession() throws Exception {
        if (manager == null) {
            manager = new DefaultSessionManager();
            manager.init();
            manager.start();
        }
        return (HttpSession) manager.createSession();
    }

    @Test
    void attributeKeyIsTheLegacySingleSource() {
        assertThat(JaspicSessionStore.ATTRIBUTE).isEqualTo("com.openweb.owc.auth.jaspic.session");
        assertThat(SecurityContext.JASPIC_SESSION_ATTR).isSameAs(JaspicSessionStore.ATTRIBUTE);
    }

    @Test
    void writeReadClearRoundTripOnRealSession() throws Exception {
        HttpSession session = newSession();
        TestSnapshot snapshot = new TestSnapshot(new RealmPrincipal("alice"), Set.of("architect", "admin"), "JASPIC");

        assertThat(JaspicSessionStore.read(session)).isNull();
        JaspicSessionStore.write(session, snapshot);
        // 属性名就是单一来源常量（HttpSession 可见）。
        assertThat(session.getAttribute(JaspicSessionStore.ATTRIBUTE)).isSameAs(snapshot);

        JaspicSessionStore.Snapshot read = JaspicSessionStore.read(session);
        assertThat(read).isNotNull();
        assertThat(read.principal()).isEqualTo(new RealmPrincipal("alice"));
        assertThat(read.roles()).containsExactlyInAnyOrder("architect", "admin");
        assertThat(read.authType()).isEqualTo("JASPIC");

        JaspicSessionStore.clear(session);
        assertThat(JaspicSessionStore.read(session)).isNull();
        assertThat(session.getAttribute(JaspicSessionStore.ATTRIBUTE)).isNull();
        // 幂等：重复清除不抛异常。
        JaspicSessionStore.clear(session);
    }

    @Test
    void nullSessionAndNullSnapshotAreSafeNoOps() {
        JaspicSessionStore.write(null, new TestSnapshot(new RealmPrincipal("a"), Set.of(), "JASPIC"));
        JaspicSessionStore.write(null, null);
        JaspicSessionStore.clear(null);
        assertThat(JaspicSessionStore.read(null)).isNull();
    }

    @Test
    void invalidOrAnonymousStoredValueIsNotRestored() throws Exception {
        HttpSession session = newSession();
        // 非 Snapshot 类型（旧版/外部写入的脏数据）→ 视为无会话身份。
        session.setAttribute(JaspicSessionStore.ATTRIBUTE, "not-a-snapshot");
        assertThat(JaspicSessionStore.read(session)).isNull();

        // principal 为 null 的快照（未认证注册）→ 不恢复（保持匿名）。
        JaspicSessionStore.write(session, new TestSnapshot(null, Set.of("admin"), "JASPIC"));
        assertThat(JaspicSessionStore.read(session)).isNull();

        JaspicSessionStore.clear(session);
        assertThat(session.getAttribute(JaspicSessionStore.ATTRIBUTE)).isNull();
    }

    @Test
    void snapshotRoundTripsThroughJavaSerialization() throws Exception {
        TestSnapshot original = new TestSnapshot(new RealmPrincipal("bob"), Set.of("user"), "CUSTOM");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(original);
        }
        TestSnapshot copy;
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            copy = (TestSnapshot) in.readObject();
        }
        assertThat(copy.principal()).isInstanceOf(RealmPrincipal.class);
        assertThat(copy.principal()).isEqualTo(original.principal());
        assertThat(copy.roles()).containsExactly("user");
        assertThat(copy.authType()).isEqualTo("CUSTOM");
    }

    @org.junit.jupiter.api.AfterAll
    static void tearDownManager() throws Exception {
        if (manager != null) {
            if (manager.getState() == LifecycleState.STARTED) {
                manager.stop();
            }
            manager.destroy();
            manager = null;
        }
    }
}
