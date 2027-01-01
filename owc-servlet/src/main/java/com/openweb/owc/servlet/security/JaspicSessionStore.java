package com.openweb.owc.servlet.security;

import java.io.Serializable;
import java.security.Principal;
import java.util.Set;

import jakarta.servlet.http.HttpSession;

/**
 * JASPIC {@code registerSession} 会话身份的唯一存储入口（P2-7，2026-12-27）。
 *
 * <p>此前同一份会话身份有三处各自维护的快照/副本：持久化在 {@code HttpSession} 属性中的
 * {@code AuthSessionState}、{@code SecurityContext} 上的请求期字段，以及 {@code JaspicConstants} /
 * {@code SecurityContext} 各写一遍的属性名字符串；{@code JaspicSupport} 与 {@code RequestImpl.logout}
 * 也各写了一遍 {@code removeAttribute}。现统一为：</p>
 * <ul>
 *   <li><b>唯一属性键</b>：{@link #ATTRIBUTE}（{@code JaspicConstants.SESSION_AUTH_STATE} 与
 *       {@code SecurityContext.JASPIC_SESSION_ATTR} 仅为兼容别名，值引用本常量）；</li>
 *   <li><b>唯一快照契约</b>：{@link Snapshot}（可序列化；{@code AuthSessionState} 实现它，携带原始
 *       Principal 类型、角色集合与 authType；持久化会话存储按 Java 序列化保存该属性）；</li>
 *   <li><b>唯一读写/清除实现</b>：{@link #read(HttpSession)} / {@link #write(HttpSession, Snapshot)} /
 *       {@link #clear(HttpSession)}；{@code JaspicSupport.restoreRegisteredSession} 只读、{@code
 *       applyRegisterSession} 只写/清，{@code RequestImpl.logout} 是唯一的 logout 会话清理调用点
 *       （无 provider 的旧路径同样清理）；{@code JaspicSupport.Handler.logout} 只负责
 *       {@code cleanSubject}，不再重复删属性。</li>
 * </ul>
 *
 * <p>{@code SecurityContext} 仅是<b>请求期视图</b>（保存本次请求的身份/角色/authType，不持久化）；恢复时
 * 由本类读出快照再交给 {@code SecurityContext.restoreJaspicIdentity(Snapshot)}。模块方向：
 * 本类在 {@code owc-servlet}（{@code owc-servlet} 不能依赖 {@code owc-container}/{@code
 * owc-authentication}）；{@code owc-authentication} 与 {@code owc-container} 均依赖
 * {@code owc-servlet}，因此 {@code AuthSessionState} 可安全实现本接口。</p>
 */
public final class JaspicSessionStore {

    /**
     * {@code HttpSession} 属性：已注册的 JASPIC 认证会话状态（{@link Snapshot}，OWC 私有；值必须与旧版
     * 兼容，保持原字符串 {@code com.openweb.owc.auth.jaspic.session}）。
     */
    public static final String ATTRIBUTE = "com.openweb.owc.auth.jaspic.session";

    private JaspicSessionStore() {
    }

    /**
     * JASPIC 会话身份快照：可序列化进持久化会话存储（FileSessionStore / JdbcSessionStore）。
     * 实现者必须保留 SAM 给出的原始 Principal 类型（含自定义类型），角色集合不可变。
     */
    public interface Snapshot extends Serializable {

        Principal principal();

        Set<String> roles();

        String authType();
    }

    /**
     * 读取有效快照：无会话 / 属性缺失 / 类型不符 / principal 为 null → null（匿名或无效注册状态）。
     * 不创建会话。
     */
    public static Snapshot read(HttpSession session) {
        if (session == null) {
            return null;
        }
        Object saved = session.getAttribute(ATTRIBUTE);
        if (saved instanceof Snapshot snapshot && snapshot.principal() != null) {
            return snapshot;
        }
        return null;
    }

    /** 写入会话身份快照（调用方负责创建会话；null session/snapshot 无操作）。 */
    public static void write(HttpSession session, Snapshot snapshot) {
        if (session == null || snapshot == null) {
            return;
        }
        session.setAttribute(ATTRIBUTE, snapshot);
    }

    /** 清除已注册的会话身份；无会话时无操作（幂等，logout 的唯一清理实现）。 */
    public static void clear(HttpSession session) {
        if (session == null) {
            return;
        }
        session.removeAttribute(ATTRIBUTE);
    }
}
