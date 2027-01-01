package com.openweb.owc.authentication;

import java.util.LinkedHashMap;
import java.util.Map;

import javax.security.auth.Subject;
import javax.security.auth.callback.CallbackHandler;

import jakarta.security.auth.message.AuthException;
import jakarta.security.auth.message.MessageInfo;
import jakarta.security.auth.message.config.ClientAuthConfig;
import jakarta.security.auth.message.config.ClientAuthContext;
import jakarta.security.auth.message.module.ClientAuthModule;

/**
 * {@link ClientAuthConfig} 实现：由 {@link DefaultAuthConfigProvider} 为已注册的
 * {@link ClientAuthModule} 创建。
 *
 * <p>与 {@link ServerAuthConfigImpl} 对称：authContextID 编码 mandatory 标志
 * （{@code "owc:mandatory=true|false"}），{@code getAuthContext(id,...)} 以准确的 request
 * {@code MessagePolicy} 初始化模块。客户端消息层不在 Servlet Container Profile 范围内，因此
 * 不解析 HTTP；本类只承载 Jakarta Authentication 的 API/SPI 运行时语义。</p>
 */
public final class ClientAuthConfigImpl implements ClientAuthConfig {

    private static final String ID_PREFIX = "owc:mandatory=";

    private final String messageLayer;
    private final String appContext;
    private final ClientAuthModule module;
    private final Map<String, Object> options;
    private final CallbackHandler handler;
    private final boolean protectedScope;

    public ClientAuthConfigImpl(String messageLayer, String appContext, ClientAuthModule module,
                                Map<String, Object> options, CallbackHandler handler) {
        this(messageLayer, appContext, module, options, handler, true);
    }

    public ClientAuthConfigImpl(String messageLayer, String appContext, ClientAuthModule module,
                                Map<String, Object> options, CallbackHandler handler, boolean protectedScope) {
        this.messageLayer = messageLayer;
        this.appContext = appContext;
        this.module = module;
        this.options = options == null ? Map.of() : new LinkedHashMap<>(options);
        this.handler = handler;
        this.protectedScope = protectedScope;
    }

    @Override
    public String getMessageLayer() {
        return messageLayer;
    }

    @Override
    public String getAppContext() {
        return appContext;
    }

    @Override
    public String getAuthContextID(MessageInfo messageInfo) {
        if (messageInfo == null) {
            throw new IllegalArgumentException("messageInfo is null");
        }
        return ID_PREFIX + ServerAuthConfigImpl.isMandatory(messageInfo);
    }

    @Override
    public ClientAuthContext getAuthContext(String authContextID, Subject clientSubject,
                                            Map<String, Object> properties) throws AuthException {
        if (module == null) {
            return null;
        }
        boolean mandatory;
        if (authContextID == null) {
            mandatory = protectedScope;
        } else if (authContextID.startsWith(ID_PREFIX)) {
            mandatory = Boolean.parseBoolean(authContextID.substring(ID_PREFIX.length()));
        } else {
            // 任意 authContextID 仍返回非空上下文（与 ServerAuthConfigImpl 同一安全侧默认）。
            mandatory = true;
        }
        return new ClientAuthContextImpl(module, MessagePolicyFactory.requestPolicy(mandatory),
                MessagePolicyFactory.responsePolicy(), handler, options);
    }

    @Override
    public void refresh() {
        // 每次 getAuthContext 都重新 initialize 模块，无需缓存失效。
    }

    @Override
    public boolean isProtected() {
        return protectedScope;
    }

    public ClientAuthModule module() {
        return module;
    }
}
