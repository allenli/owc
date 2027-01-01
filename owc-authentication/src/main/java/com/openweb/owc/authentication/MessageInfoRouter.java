package com.openweb.owc.authentication;

import java.util.Map;

import jakarta.security.auth.message.MessageInfo;

/**
 * 稳定 {@link MessageInfo} 代理（R7-SR3-01 生命周期修复）。
 *
 * <p>缓存 {@code ServerAuthContext} 后，SAM 的 {@code validateRequest}/{@code secureResponse}/
 * {@code cleanSubject} 可能保存传入的 {@code MessageInfo}（常见于 SAM 在 validate 中记录后在
 * secureResponse 中使用）。若直接传每请求的 {@code MessageInfoImpl}，并把该引用保存在共享 SAM 的字段里，
 * 并发请求会互相覆盖。本代理是传给 SAM 的稳定对象；OWC 在每次生命周期调用期间用
 * {@link #bind(MessageInfo)} 把当前线程绑定到当前请求的 {@code MessageInfoImpl}，所有
 * get/set/map 操作都转发到当前请求的消息，不携带任何跨请求状态。无绑定时显式抛
 * {@link IllegalStateException}，绝不回退到其它请求的 MessageInfo。</p>
 *
 * <p>使用方式：{@code MessageInfo prev = MessageInfoRouter.bind(mi); try { ... } finally {
 * MessageInfoRouter.restore(prev); }}。</p>
 */
public final class MessageInfoRouter implements MessageInfo {

    /** 传给 SAM 的唯一稳定 MessageInfo 代理实例。 */
    public static final MessageInfoRouter INSTANCE = new MessageInfoRouter();

    private static final ThreadLocal<MessageInfo> CURRENT = new ThreadLocal<>();

    private MessageInfoRouter() {
        // singleton
    }

    /** 当前线程绑定的每请求 MessageInfo（无绑定为 null）。 */
    public static MessageInfo current() {
        return CURRENT.get();
    }

    /** 绑定当前线程到 {@code messageInfo}，返回此前绑定（供 restore）。 */
    public static MessageInfo bind(MessageInfo messageInfo) {
        MessageInfo previous = CURRENT.get();
        if (messageInfo == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(messageInfo);
        }
        return previous;
    }

    /** 恢复此前绑定；null 表示移除。 */
    public static void restore(MessageInfo previous) {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }

    private static MessageInfo delegate() {
        MessageInfo current = CURRENT.get();
        if (current == null) {
            throw new IllegalStateException("No active JASPIC MessageInfo context on this thread (MessageInfo used "
                    + "outside validateRequest/secureResponse/cleanSubject)");
        }
        return current;
    }

    @Override
    public Object getRequestMessage() {
        return delegate().getRequestMessage();
    }

    @Override
    public Object getResponseMessage() {
        return delegate().getResponseMessage();
    }

    @Override
    public void setRequestMessage(Object requestMessage) {
        delegate().setRequestMessage(requestMessage);
    }

    @Override
    public void setResponseMessage(Object responseMessage) {
        delegate().setResponseMessage(responseMessage);
    }

    @Override
    public Map<String, Object> getMap() {
        return delegate().getMap();
    }

    @Override
    public String toString() {
        MessageInfo current = CURRENT.get();
        return current == null ? "MessageInfoRouter[unbound]" : current.toString();
    }
}
