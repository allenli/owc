package owctest.web.jaspic;

import java.util.Map;

import javax.security.auth.Subject;
import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;

import jakarta.security.auth.message.AuthException;
import jakarta.security.auth.message.AuthStatus;
import jakarta.security.auth.message.MessageInfo;
import jakarta.security.auth.message.MessagePolicy;
import jakarta.security.auth.message.callback.CallerPrincipalCallback;
import jakarta.security.auth.message.module.ServerAuthModule;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 记录 SAM 生命周期各阶段线程的 TCCL（与 Servlet 处理期间的 WebappClassLoader 对照）。
 * 审查回归：SecurityValve 在 invokeWrapper 之前调 JaspicSupport.prepare，若未显式切 TCCL，
 * initialize/validateRequest/secureResponse/cleanSubject 会在 connector 线程的 AppClassLoader 下执行。
 */
public final class TcclRecordingSam implements ServerAuthModule {

    public static volatile String initializeTccl;
    public static volatile String validateTccl;
    public static volatile String secureTccl;
    public static volatile String cleanTccl;
    public static volatile String webappTccl;

    private CallbackHandler handler;

    public static void reset() {
        initializeTccl = null;
        validateTccl = null;
        secureTccl = null;
        cleanTccl = null;
        webappTccl = null;
    }

    @Override
    public void initialize(MessagePolicy requestPolicy, MessagePolicy responsePolicy, CallbackHandler handler,
                           Map<String, Object> options) {
        this.handler = handler;
        initializeTccl = String.valueOf(Thread.currentThread().getContextClassLoader());
    }

    @Override
    public AuthStatus validateRequest(MessageInfo messageInfo, Subject clientSubject, Subject serviceSubject)
            throws AuthException {
        HttpServletRequest request = (HttpServletRequest) messageInfo.getRequestMessage();
        webappTccl = String.valueOf(request.getServletContext().getClassLoader());
        validateTccl = String.valueOf(Thread.currentThread().getContextClassLoader());
        try {
            handler.handle(new Callback[] { new CallerPrincipalCallback(clientSubject, (String) null) });
        } catch (Exception e) {
            throw new AuthException("callback failed: " + e);
        }
        return AuthStatus.SUCCESS;
    }

    @Override
    public AuthStatus secureResponse(MessageInfo messageInfo, Subject serviceSubject) {
        secureTccl = String.valueOf(Thread.currentThread().getContextClassLoader());
        return AuthStatus.SEND_SUCCESS;
    }

    @Override
    public void cleanSubject(MessageInfo messageInfo, Subject subject) {
        cleanTccl = String.valueOf(Thread.currentThread().getContextClassLoader());
    }

    @Override
    public Class<?>[] getSupportedMessageTypes() {
        return new Class<?>[] { HttpServletRequest.class, HttpServletResponse.class };
    }
}
