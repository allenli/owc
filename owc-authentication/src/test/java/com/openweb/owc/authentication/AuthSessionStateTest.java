package com.openweb.owc.authentication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.NotSerializableException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.security.Principal;
import java.util.LinkedHashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.openweb.owc.servlet.security.JaspicSessionStore;
import com.openweb.owc.servlet.security.RealmPrincipal;
import com.openweb.owc.servlet.security.SecurityContext;

/**
 * P2 补全：{@code registerSession} 会话状态的可序列化性（FileSessionStore / JdbcSessionStore 以 Java
 * 序列化保存 {@code SessionData} 属性）。纯单元测试 —— 非官方 TCK。
 *
 * <p>锁定：{@code AuthSessionState} 携带原始 Principal 类型、角色集合与 authType 往返序列化后保持不变；
 * 角色集合为不可变拷贝。注意边界：SAM 自定义 Principal 必须自身实现 {@code Serializable}，否则持久化
 * 会话存储无法保存该属性（容器内存 HttpSession 不受影响）。</p>
 */
class AuthSessionStateTest {

    /** 可序列化的自定义 Principal（模拟 TCK custom-principal 类型）。 */
    static final class SerializablePrincipal implements Principal, Serializable {
        private static final long serialVersionUID = 1L;
        private final String name;

        SerializablePrincipal(String name) {
            this.name = name;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof SerializablePrincipal other && name.equals(other.name);
        }

        @Override
        public int hashCode() {
            return name.hashCode();
        }
    }

    private static <T> T roundTrip(T value) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(value);
        }
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            @SuppressWarnings("unchecked")
            T result = (T) in.readObject();
            return result;
        }
    }

    @Test
    void namePrincipalStateRoundTripsThroughJavaSerialization() throws Exception {
        Set<String> roles = new LinkedHashSet<>();
        roles.add("architect");
        roles.add("admin");
        AuthSessionState state = new AuthSessionState(new RealmPrincipal("alice"), roles, "JASPIC");

        AuthSessionState copy = roundTrip(state);

        assertThat(copy.principal()).isInstanceOf(RealmPrincipal.class);
        assertThat(copy.principal()).isEqualTo(new RealmPrincipal("alice"));
        assertThat(copy.principal().getName()).isEqualTo("alice");
        assertThat(copy.roles()).containsExactly("architect", "admin");
        assertThat(copy.authType()).isEqualTo("JASPIC");
        assertThat(copy.toString()).contains("alice", "architect", "JASPIC");
    }

    @Test
    void customSerializablePrincipalTypeIsPreserved() throws Exception {
        SerializablePrincipal custom = new SerializablePrincipal("bob");
        AuthSessionState state = new AuthSessionState(custom, Set.of("architect"), "CUSTOM");

        AuthSessionState copy = roundTrip(state);

        assertThat(copy.principal()).isInstanceOf(SerializablePrincipal.class);
        assertThat(copy.principal()).isEqualTo(custom);
        assertThat(((SerializablePrincipal) copy.principal()).getName()).isEqualTo("bob");
        assertThat(copy.roles()).containsExactly("architect");
        assertThat(copy.authType()).isEqualTo("CUSTOM");
    }

    @Test
    void rolesAreDefensivelyCopiedAndImmutable() {
        Set<String> roles = new LinkedHashSet<>(Set.of("architect"));
        AuthSessionState state = new AuthSessionState(new RealmPrincipal("alice"), roles, "JASPIC");
        roles.add("mutated");

        assertThat(state.roles()).containsExactly("architect");
        assertThatThrownBy(() -> state.roles().add("x")).isInstanceOf(UnsupportedOperationException.class);
        AuthSessionState empty = new AuthSessionState(new RealmPrincipal("alice"), null, "JASPIC");
        assertThat(empty.roles()).isEmpty();
    }

    @Test
    void authSessionStateIsTheSingleJaspicSessionStoreSnapshot() {
        // P2-7：AuthSessionState 是 JaspicSessionStore 的唯一会话身份快照实现；三处常量统一引用 store。
        AuthSessionState state = new AuthSessionState(new RealmPrincipal("alice"), Set.of("admin"), "JASPIC");
        assertThat(state).isInstanceOf(JaspicSessionStore.Snapshot.class);
        assertThat(JaspicSessionStore.ATTRIBUTE).isEqualTo("com.openweb.owc.auth.jaspic.session");
        assertThat(JaspicConstants.SESSION_AUTH_STATE).isEqualTo(JaspicSessionStore.ATTRIBUTE);
        assertThat(SecurityContext.JASPIC_SESSION_ATTR).isEqualTo(JaspicSessionStore.ATTRIBUTE);
    }

    @Test
    void nonSerializableCustomPrincipalIsRejectedByJavaSerialization() {
        Principal nonSerializable = new Principal() {
            @Override
            public String getName() {
                return "carol";
            }
        };
        AuthSessionState state = new AuthSessionState(nonSerializable, Set.of("architect"), "CUSTOM");

        assertThatThrownBy(() -> roundTrip(state)).isInstanceOf(NotSerializableException.class);
    }
}
