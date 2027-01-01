package com.openweb.owc.authentication;

import java.util.LinkedHashMap;
import java.util.Map;

import javax.security.auth.Subject;
import javax.security.auth.callback.CallbackHandler;

import jakarta.security.auth.message.AuthException;
import jakarta.security.auth.message.AuthStatus;
import jakarta.security.auth.message.MessageInfo;
import jakarta.security.auth.message.MessagePolicy;
import jakarta.security.auth.message.config.ClientAuthContext;
import jakarta.security.auth.message.module.ClientAuthModule;

/**
 * 单模块 {@link ClientAuthContext}：持有已 {@code initialize} 的 {@link ClientAuthModule}，
 * 并把 {@code secureRequest}/{@code validateResponse}/{@code cleanSubject} 原样委派。
 *
 * <p>与 {@link ServerAuthContextImpl} 对称：Servlet Container Profile 不规定客户端消息层，本类供应用
 * 注册的 client message layer 使用（{@code DefaultAuthConfigProvider} 在提供 {@link ClientAuthModule}
 * 时返回 {@link ClientAuthConfigImpl}）；不涉及 HTTP/Servlet 解析，纯 API/SPI 语义。</p>
 */
public final class ClientAuthContextImpl implements ClientAuthContext {

    private final ClientAuthModule module;
    private final String requestPolicyDescription;

    public ClientAuthContextImpl(ClientAuthModule module, MessagePolicy requestPolicy,
                                 MessagePolicy responsePolicy, CallbackHandler handler,
                                 Map<String, Object> options) throws AuthException {
        if (module == null) {
            throw new AuthException("ClientAuthModule is null");
        }
        this.module = module;
        Map<String, Object> opts = options == null ? Map.of() : new LinkedHashMap<>(options);
        CallbackHandler h = handler == null ? new AuthCallbackHandler(null, null) : handler;
        module.initialize(requestPolicy, responsePolicy, h, opts);
        this.requestPolicyDescription = "mandatory=" + (requestPolicy != null && requestPolicy.isMandatory());
    }

    public ClientAuthModule module() {
        return module;
    }

    public String requestPolicyDescription() {
        return requestPolicyDescription;
    }

    @Override
    public AuthStatus secureRequest(MessageInfo messageInfo, Subject clientSubject) throws AuthException {
        return module.secureRequest(messageInfo, clientSubject);
    }

    @Override
    public AuthStatus validateResponse(MessageInfo messageInfo, Subject clientSubject, Subject serviceSubject)
            throws AuthException {
        return module.validateResponse(messageInfo, clientSubject, serviceSubject);
    }

    @Override
    public void cleanSubject(MessageInfo messageInfo, Subject clientSubject) throws AuthException {
        module.cleanSubject(messageInfo, clientSubject);
    }
}
