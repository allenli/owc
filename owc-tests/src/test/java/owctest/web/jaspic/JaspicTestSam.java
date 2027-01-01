package owctest.web.jaspic;

import java.io.IOException;
import java.security.Principal;
import java.util.Map;

import javax.security.auth.Subject;
import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.callback.UnsupportedCallbackException;

import jakarta.security.auth.message.AuthException;
import jakarta.security.auth.message.AuthStatus;
import jakarta.security.auth.message.MessageInfo;
import jakarta.security.auth.message.MessagePolicy;
import jakarta.security.auth.message.callback.CallerPrincipalCallback;
import jakarta.security.auth.message.callback.GroupPrincipalCallback;
import jakarta.security.auth.message.module.ServerAuthModule;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 对齐 Jakarta Authentication 3.0 Servlet profile TCK 行为的可配置 ServerAuthModule：
 * {@code doLogin}（参数或请求属性，后者供 authenticate 子协议）、{@code customPrincipal}、
 * {@code continueSession}、{@code registerSession}、{@code sendFailure=404}、{@code wrap}、
 * {@code dispatch=forward|include}、{@code echoLifecycle}、{@code authType=X}。
 */
public final class JaspicTestSam implements ServerAuthModule {

    private CallbackHandler handler;
    private MessagePolicy requestPolicy;
    private final Class<?>[] supportedMessageTypes = new Class<?>[] { HttpServletRequest.class, HttpServletResponse.class };

    @Override
    public void initialize(MessagePolicy requestPolicy, MessagePolicy responsePolicy, CallbackHandler handler,
                           Map<String, Object> options) throws AuthException {
        if (handler == null) {
            throw new AuthException("CallbackHandler must be non-null");
        }
        this.handler = handler;
        this.requestPolicy = requestPolicy;
        JaspicRecorder.recordInit(requestPolicy != null && requestPolicy.isMandatory());
    }

    @Override
    public AuthStatus validateRequest(MessageInfo messageInfo, Subject clientSubject, Subject serviceSubject)
            throws AuthException {
        HttpServletRequest request = (HttpServletRequest) messageInfo.getRequestMessage();
        HttpServletResponse response = (HttpServletResponse) messageInfo.getResponseMessage();
        Map<String, Object> map = messageInfo.getMap();
        Object mandatoryRaw = map.get("jakarta.security.auth.message.MessagePolicy.isMandatory");
        boolean mapMandatory = Boolean.parseBoolean(String.valueOf(mandatoryRaw));
        boolean policyMandatory = requestPolicy != null && requestPolicy.isMandatory();
        boolean isAuthRequest = "true".equals(String.valueOf(map.get("jakarta.servlet.http.isAuthenticationRequest")));
        Principal before = request.getUserPrincipal();
        String requestedAuthType = request.getParameter("authType");
        if (requestedAuthType != null) {
            map.put("jakarta.servlet.http.authType", requestedAuthType);
        }
        JaspicRecorder.recordValidation(request.getRequestURI(), request.getQueryString(), mapMandatory,
                policyMandatory, isAuthRequest, map.containsKey("jakarta.servlet.http.authType"),
                map.containsKey("jakarta.security.auth.message.MessagePolicy.isMandatory"),
                before == null ? null : before.getName(), before instanceof MyPrincipal);
        JaspicRecorder.event("validateRequest");

        try {
            if (request.getParameter("validateFailure") != null) {
                JaspicRecorder.event("validateFailure");
                throw new AuthException("intentional validateRequest failure");
            }
            if (request.getParameter("authenticateInValidate") != null) {
                boolean result = request.authenticate(response);
                response.getWriter().write("inValidateAuthenticate: " + result + "\n");
            }
            if (request.getParameter("echoLifecycle") != null) {
                response.getWriter().write("validateRequest invoked\n");
                response.getWriter().write("isMandatory: " + mapMandatory + "\n");
            }

            String sendFailure = request.getParameter("sendFailure");
            if (sendFailure != null) {
                response.sendError(Integer.parseInt(sendFailure));
                JaspicRecorder.event("sendFailure");
                return AuthStatus.SEND_FAILURE;
            }

            String dispatch = request.getParameter("dispatch");
            if ("forward".equals(dispatch)) {
                request.getRequestDispatcher("/forwardedServlet").forward(request, response);
                return AuthStatus.SEND_CONTINUE;
            }
            if ("include".equals(dispatch)) {
                request.getRequestDispatcher("/includedServlet").include(request, response);
                handler.handle(new Callback[] { new CallerPrincipalCallback(clientSubject, (Principal) null) });
                return AuthStatus.SUCCESS;
            }

            Callback[] callbacks;
            if (request.getAttribute("doLogin") != null || request.getParameter("doLogin") != null) {
                Principal principal = request.getParameter("customPrincipal") != null
                        ? new MyPrincipal("test") : null;
                if (principal != null) {
                    callbacks = new Callback[] {
                            new CallerPrincipalCallback(clientSubject, principal),
                            new GroupPrincipalCallback(clientSubject, new String[] { "architect" }) };
                } else {
                    callbacks = new Callback[] {
                            new CallerPrincipalCallback(clientSubject, "test"),
                            new GroupPrincipalCallback(clientSubject, new String[] { "architect" }) };
                }
                if (request.getParameter("registerSession") != null) {
                    map.put("jakarta.servlet.http.registerSession", Boolean.TRUE.toString());
                }
            } else if (request.getParameter("continueSession") != null && request.getUserPrincipal() != null) {
                // 会话已由容器在 validateRequest 前恢复；只回传 principal（不重发 GroupPrincipalCallback）。
                callbacks = new Callback[] { new CallerPrincipalCallback(clientSubject, request.getUserPrincipal()) };
            } else {
                callbacks = new Callback[] { new CallerPrincipalCallback(clientSubject, (Principal) null) };
            }
            handler.handle(callbacks);

            if (request.getParameter("wrap") != null) {
                messageInfo.setRequestMessage(new JaspicWrappingRequest(request));
                messageInfo.setResponseMessage(new JaspicWrappingResponse(response));
            }
            return AuthStatus.SUCCESS;
        } catch (IOException | ServletException | UnsupportedCallbackException e) {
            throw (AuthException) new AuthException("SAM failure: " + e).initCause(e);
        }
    }

    @Override
    public AuthStatus secureResponse(MessageInfo messageInfo, Subject serviceSubject) throws AuthException {
        JaspicRecorder.event("secureResponse");
        try {
            HttpServletRequest request = (HttpServletRequest) messageInfo.getRequestMessage();
            if (request.getParameter("secureFailure") != null) {
                JaspicRecorder.event("secureFailure");
                throw new AuthException("intentional secureResponse failure");
            }
            if (request.getParameter("secureRuntimeFailure") != null) {
                JaspicRecorder.event("secureRuntimeFailure");
                throw new IllegalStateException("intentional secureResponse runtime failure");
            }
            if (request.getParameter("secureSendFailure") != null) {
                JaspicRecorder.event("secureSendFailure");
                return AuthStatus.SEND_FAILURE;
            }
            HttpServletResponse response = (HttpServletResponse) messageInfo.getResponseMessage();
            if (request.getParameter("echoLifecycle") != null) {
                response.getWriter().write("secureResponse invoked\n");
            }
            if (request instanceof JaspicWrappingRequest wrappedRequest) {
                messageInfo.setRequestMessage(wrappedRequest.getRequest());
            }
            if (response instanceof JaspicWrappingResponse wrappedResponse) {
                messageInfo.setResponseMessage(wrappedResponse.getResponse());
            }
        } catch (IOException e) {
            throw (AuthException) new AuthException("secureResponse failure: " + e).initCause(e);
        }
        return AuthStatus.SEND_SUCCESS;
    }

    @Override
    public void cleanSubject(MessageInfo messageInfo, Subject subject) throws AuthException {
        JaspicRecorder.event("cleanSubject");
        try {
            HttpServletRequest request = (HttpServletRequest) messageInfo.getRequestMessage();
            HttpServletResponse response = (HttpServletResponse) messageInfo.getResponseMessage();
            if (request.getParameter("cleanFailure") != null) {
                JaspicRecorder.event("cleanFailure");
                throw new AuthException("intentional cleanSubject failure");
            }
            if (request.getParameter("echoLifecycle") != null) {
                response.getWriter().write("cleanSubject invoked\n");
            }
        } catch (IOException e) {
            throw (AuthException) new AuthException("cleanSubject failure: " + e).initCause(e);
        }
    }

    @Override
    public Class<?>[] getSupportedMessageTypes() {
        return supportedMessageTypes;
    }
}
