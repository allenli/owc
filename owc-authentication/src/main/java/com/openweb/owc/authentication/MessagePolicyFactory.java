package com.openweb.owc.authentication;

import jakarta.security.auth.message.MessageInfo;
import jakarta.security.auth.message.MessagePolicy;

/**
 * 构造传给 {@code ServerAuthModule.initialize} 的 request/response {@link MessagePolicy}。
 *
 * <p>Jakarta Authentication 3.0 的 {@code MessagePolicy} 没有静态工厂；{@code Target} 是接口。
 * 这里实现最小且真实的 Target：request target 读写 {@code MessageInfo.get/setRequestMessage}，
 * response target 读写 {@code MessageInfo.get/setResponseMessage}；protection policy 为
 * {@code AUTHENTICATE_SENDER}（Servlet profile 下容器自身不加密消息，SAM 负责认证）。</p>
 */
public final class MessagePolicyFactory {

    private MessagePolicyFactory() {
    }

    private static final MessagePolicy.ProtectionPolicy AUTHENTICATE_SENDER = () ->
            MessagePolicy.ProtectionPolicy.AUTHENTICATE_SENDER;

    private static final MessagePolicy.Target REQUEST_TARGET = new MessagePolicy.Target() {
        @Override
        public Object get(MessageInfo messageInfo) {
            return messageInfo.getRequestMessage();
        }

        @Override
        public void remove(MessageInfo messageInfo) {
            messageInfo.setRequestMessage(null);
        }

        @Override
        public void put(MessageInfo messageInfo, Object object) {
            messageInfo.setRequestMessage(object);
        }
    };

    private static final MessagePolicy.Target RESPONSE_TARGET = new MessagePolicy.Target() {
        @Override
        public Object get(MessageInfo messageInfo) {
            return messageInfo.getResponseMessage();
        }

        @Override
        public void remove(MessageInfo messageInfo) {
            messageInfo.setResponseMessage(null);
        }

        @Override
        public void put(MessageInfo messageInfo, Object object) {
            messageInfo.setResponseMessage(object);
        }
    };

    /** 请求侧 MessagePolicy：mandatory 精确反映资源是否被需要认证的 security-constraint 覆盖。 */
    public static MessagePolicy requestPolicy(boolean mandatory) {
        return new MessagePolicy(
                new MessagePolicy.TargetPolicy[] {
                        new MessagePolicy.TargetPolicy(new MessagePolicy.Target[] { REQUEST_TARGET }, AUTHENTICATE_SENDER)
                },
                mandatory);
    }

    /** 响应侧 MessagePolicy（不强制认证；容器在资源返回后调用 secureResponse）。 */
    public static MessagePolicy responsePolicy() {
        return new MessagePolicy(
                new MessagePolicy.TargetPolicy[] {
                        new MessagePolicy.TargetPolicy(new MessagePolicy.Target[] { RESPONSE_TARGET }, AUTHENTICATE_SENDER)
                },
                false);
    }
}
