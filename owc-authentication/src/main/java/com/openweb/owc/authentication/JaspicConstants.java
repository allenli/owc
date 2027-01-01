package com.openweb.owc.authentication;

import jakarta.servlet.ServletContext;

import com.openweb.owc.servlet.security.JaspicSessionStore;

/**
 * Jakarta Authentication 3.0 Servlet Container Profile 常量（OWC 实现内部使用）。
 *
 * <p>规范 §3.3：message layer 固定为 {@code "HttpServlet"}；appContextID =
 * {@code hostname + " " + context-path}，hostname 取自 {@link ServletContext#getVirtualServerName()}。</p>
 */
public final class JaspicConstants {

    private JaspicConstants() {
    }

    /** Servlet profile 的 message layer 名（规范 §3.3）。 */
    public static final String LAYER_HTTP_SERVLET = "HttpServlet";

    /** MessageInfo map 键：资源是否必须认证（规范 §3.3 / §3.9.4）。仅当为 true 时放入 map。 */
    public static final String KEY_IS_MANDATORY = "jakarta.security.auth.message.MessagePolicy.isMandatory";

    /** MessageInfo map 键：容器对外暴露的 authType（规范 §3.3）。 */
    public static final String KEY_AUTH_TYPE = "jakarta.servlet.http.authType";

    /** MessageInfo map 键：SAM 请求容器把认证身份注册到 HTTP 会话（规范 §3.3 / §3.9.4）。 */
    public static final String KEY_REGISTER_SESSION = "jakarta.servlet.http.registerSession";

    /** MessageInfo map 键：当前 validateRequest 是由 {@code HttpServletRequest.authenticate} 触发的（规范 §3.10）。 */
    public static final String KEY_IS_AUTHENTICATION_REQUEST = "jakarta.servlet.http.isAuthenticationRequest";

    /**
     * HttpSession 属性：已注册的 JASPIC 认证会话状态（{@link AuthSessionState}，OWC 私有）。
     * P2-7：仅为 {@link JaspicSessionStore#ATTRIBUTE} 的兼容别名，值单一来源。
     */
    public static final String SESSION_AUTH_STATE = JaspicSessionStore.ATTRIBUTE;

    /** ServletContext 属性：{@code registerServerAuthModule} 生成的注册 ID（属性名非规范标准化，OWC 私有）。 */
    public static final String SERVLET_CONTEXT_REGISTRATION_ID = "com.openweb.owc.auth.jaspic.registrationId";

    /**
     * 计算 Servlet Container Profile 的 appContextID：{@code hostname + " " + context-path}。
     */
    public static String appContextID(ServletContext servletContext) {
        String host = servletContext.getVirtualServerName();
        if (host == null || host.isEmpty()) {
            host = "localhost";
        }
        String path = servletContext.getContextPath();
        if (path == null) {
            path = "";
        }
        return host + " " + path;
    }

    /** 把 {@code "HttpServlet"} 与 appContextID 组合成便于日志/测试的 key。 */
    public static String registrationKey(String layer, String appContext) {
        return String.valueOf(layer) + "|" + String.valueOf(appContext);
    }
}
