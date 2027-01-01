package com.openweb.owc.authentication;

import java.io.IOException;

import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.callback.UnsupportedCallbackException;

/**
 * 稳定 {@link CallbackHandler} 代理（R7-SR3-01 生命周期修复）。
 *
 * <p>JASPIC 生命周期要求模块的 {@code initialize} 对每个模块/上下文实例只调用一次；因此
 * {@code ServerAuthContextImpl} 不能再把每请求新建的 {@link AuthCallbackHandler} 直接交给模块
 * （SAM 常把 {@code initialize} 的 handler 参数保存到实例字段，见 TCK 的 TestServerAuthModule）。
 * 本类作为稳定代理被传给 {@code initialize}；OWC 在每次 {@code validateRequest} /
 * {@code secureResponse} / {@code cleanSubject}（以及首次 {@code getAuthContext} 触发 initialize）期间
 * 通过 {@link #bind(CallbackHandler)} 把当前线程绑定到该请求的 {@link AuthCallbackHandler}，
 * 由代理转发。回调不能在无绑定的线程（例如 SAM 自行另起的线程）调用：抛 {@link IOException}
 * 让失败显式化，绝不回退到其它请求的 handler（避免跨请求身份串扰）。</p>
 *
 * <p>使用方式：{@code CallbackHandler prev = AuthCallbackRouter.bind(h); try { ... } finally {
 * AuthCallbackRouter.restore(prev); }}。绑定可嵌套（保存/恢复前一值；同线程重入安全）。</p>
 */
public final class AuthCallbackRouter implements CallbackHandler {

    /** 传给 {@code getServerAuthConfig}/{@code initialize} 的唯一稳定 handler 实例。 */
    public static final AuthCallbackRouter INSTANCE = new AuthCallbackRouter();

    private static final ThreadLocal<CallbackHandler> CURRENT = new ThreadLocal<>();

    private AuthCallbackRouter() {
        // singleton
    }

    /** 当前线程绑定的每请求 handler（无绑定为 null）。 */
    public static CallbackHandler current() {
        return CURRENT.get();
    }

    /**
     * 把当前线程绑定到 {@code handler}，返回此前绑定（供 {@link #restore(CallbackHandler)}）。
     */
    public static CallbackHandler bind(CallbackHandler handler) {
        CallbackHandler previous = CURRENT.get();
        if (handler == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(handler);
        }
        return previous;
    }

    /** 恢复此前绑定；null 表示移除（无绑定）。 */
    public static void restore(CallbackHandler previous) {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }

    @Override
    public void handle(Callback[] callbacks) throws IOException, UnsupportedCallbackException {
        CallbackHandler handler = CURRENT.get();
        if (handler == null) {
            // 跨请求回退会串身份；无当前请求上下文时显式失败（SAM 应在 validate/secure/clean 调用线程内调 handler）。
            throw new IOException("No active JASPIC callback context on this thread (callback handler invoked "
                    + "outside validateRequest/secureResponse/cleanSubject)");
        }
        handler.handle(callbacks);
    }
}
