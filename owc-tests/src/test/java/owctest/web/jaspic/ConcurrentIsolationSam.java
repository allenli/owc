package owctest.web.jaspic;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.security.auth.Subject;
import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;

import jakarta.security.auth.message.AuthException;
import jakarta.security.auth.message.AuthStatus;
import jakarta.security.auth.message.MessageInfo;
import jakarta.security.auth.message.MessagePolicy;
import jakarta.security.auth.message.callback.CallerPrincipalCallback;
import jakarta.security.auth.message.callback.GroupPrincipalCallback;
import jakarta.security.auth.message.module.ServerAuthModule;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * R7-SR3-01 并发回归用 SAM：采用 TCK/常见写法——{@code initialize} 把 handler / requestPolicy 保存到
 * 实例字段，{@code validateRequest} 只用这些字段回调。旧实现每请求对同一共享实例重新 initialize →
 * 并发请求的 handler/requestPolicy 字段互相覆盖（跨用户 Principal 混淆）。缓存 + 稳定 router 后：
 * 每个 ServerAuthContext 只 initialize 一次、每请求回调路由到自己的 handler。
 *
 * <p>两个请求都带 {@code user} 参数时在 {@link #BARRIER} 会合（加宽并发窗口，不修改产品代码）；
 * {@code ping}（无 user）不等待，供部署探活。</p>
 */
public final class ConcurrentIsolationSam implements ServerAuthModule {

    private static final CyclicBarrier BARRIER = new CyclicBarrier(2);

    public static final AtomicInteger INIT_COUNT = new AtomicInteger();
    public static final AtomicInteger VALIDATE_COUNT = new AtomicInteger();
    public static final List<Boolean> INIT_POLICIES = new CopyOnWriteArrayList<>();
    public static final Map<String, Boolean> POLICY_BY_USER = new ConcurrentHashMap<>();
    public static final Map<String, Boolean> MAP_BY_USER = new ConcurrentHashMap<>();

    private CallbackHandler handler;
    private MessagePolicy requestPolicy;

    public static void reset() {
        INIT_COUNT.set(0);
        VALIDATE_COUNT.set(0);
        INIT_POLICIES.clear();
        POLICY_BY_USER.clear();
        MAP_BY_USER.clear();
    }

    @Override
    public void initialize(MessagePolicy requestPolicy, MessagePolicy responsePolicy, CallbackHandler handler,
                           Map<String, Object> options) {
        this.handler = handler;
        this.requestPolicy = requestPolicy;
        INIT_COUNT.incrementAndGet();
        INIT_POLICIES.add(requestPolicy != null && requestPolicy.isMandatory());
    }

    @Override
    public AuthStatus validateRequest(MessageInfo messageInfo, Subject clientSubject, Subject serviceSubject)
            throws AuthException {
        HttpServletRequest request = (HttpServletRequest) messageInfo.getRequestMessage();
        String user = request.getParameter("user");
        // 在 barrier 之前读取 initialize 保存的字段（旧实现下可能已被并发请求的 initialize 覆盖）。
        boolean policyMandatory = requestPolicy != null && requestPolicy.isMandatory();
        boolean mapMandatory = Boolean.parseBoolean(String.valueOf(
                messageInfo.getMap().get("jakarta.security.auth.message.MessagePolicy.isMandatory")));
        if (user != null) {
            try {
                BARRIER.await(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AuthException("concurrent barrier: " + e);
            }
        }
        String recordedUser = user == null ? "ping" : user;
        POLICY_BY_USER.put(recordedUser, policyMandatory);
        MAP_BY_USER.put(recordedUser, mapMandatory);
        VALIDATE_COUNT.incrementAndGet();
        try {
            String role = request.getParameter("role");
            if (role != null) {
                handler.handle(new Callback[] {
                        new CallerPrincipalCallback(clientSubject, recordedUser),
                        new GroupPrincipalCallback(clientSubject, new String[] { role }) });
            } else {
                handler.handle(new Callback[] {
                        new CallerPrincipalCallback(clientSubject, user == null ? null : recordedUser) });
            }
        } catch (Exception e) {
            throw new AuthException("callback failed: " + e);
        }
        return AuthStatus.SUCCESS;
    }

    @Override
    public AuthStatus secureResponse(MessageInfo messageInfo, Subject serviceSubject) {
        return AuthStatus.SEND_SUCCESS;
    }

    @Override
    public void cleanSubject(MessageInfo messageInfo, Subject subject) {
    }

    @Override
    public Class<?>[] getSupportedMessageTypes() {
        return new Class<?>[] { HttpServletRequest.class, HttpServletResponse.class };
    }
}
