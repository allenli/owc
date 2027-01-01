package com.openweb.owc.authentication;

import java.util.Map;

import javax.security.auth.Subject;
import javax.security.auth.callback.CallbackHandler;

import jakarta.security.auth.message.AuthException;
import jakarta.security.auth.message.AuthStatus;
import jakarta.security.auth.message.MessageInfo;
import jakarta.security.auth.message.MessagePolicy;
import jakarta.security.auth.message.config.ServerAuthContext;
import jakarta.security.auth.message.module.ServerAuthModule;

/**
 * 单模块 {@link ServerAuthContext}：持有已 {@code initialize} 的 {@link ServerAuthModule}，
 * 并把 {@code validateRequest}/{@code secureResponse}/{@code cleanSubject} 原样委派。
 */
public final class ServerAuthContextImpl implements ServerAuthContext {

    private final ServerAuthModule module;
    private final String requestPolicyDescription;

    public ServerAuthContextImpl(ServerAuthModule module, MessagePolicy requestPolicy,
                                 MessagePolicy responsePolicy, CallbackHandler handler,
                                 Map<String, Object> options) throws AuthException {
        if (module == null) {
            throw new AuthException("ServerAuthModule is null");
        }
        this.module = module;
        Map<String, Object> opts = options == null ? Map.of() : new java.util.LinkedHashMap<>(options);
        CallbackHandler h = handler == null ? new AuthCallbackHandler(null, null) : handler;
        module.initialize(requestPolicy, responsePolicy, h, opts);
        this.requestPolicyDescription = "mandatory=" + (requestPolicy != null && requestPolicy.isMandatory());
    }

    public ServerAuthModule module() {
        return module;
    }

    public String requestPolicyDescription() {
        return requestPolicyDescription;
    }

    @Override
    public AuthStatus validateRequest(MessageInfo messageInfo, Subject clientSubject, Subject serviceSubject)
            throws AuthException {
        return module.validateRequest(messageInfo, clientSubject, serviceSubject);
    }

    @Override
    public AuthStatus secureResponse(MessageInfo messageInfo, Subject serviceSubject) throws AuthException {
        return module.secureResponse(messageInfo, serviceSubject);
    }

    @Override
    public void cleanSubject(MessageInfo messageInfo, Subject subject) throws AuthException {
        module.cleanSubject(messageInfo, subject);
    }
}
