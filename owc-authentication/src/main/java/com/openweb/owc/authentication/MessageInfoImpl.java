package com.openweb.owc.authentication;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.security.auth.message.MessageInfo;

/**
 * {@link MessageInfo} 的 OWC 实现：封装 HttpServletRequest/HttpServletResponse（可为 wrapper）与可变 map。
 */
public final class MessageInfoImpl implements MessageInfo {

    private volatile Object requestMessage;
    private volatile Object responseMessage;
    private final Map<String, Object> map = new ConcurrentHashMap<>();

    public MessageInfoImpl(Object requestMessage, Object responseMessage) {
        this.requestMessage = requestMessage;
        this.responseMessage = responseMessage;
    }

    @Override
    public Object getRequestMessage() {
        return requestMessage;
    }

    @Override
    public Object getResponseMessage() {
        return responseMessage;
    }

    @Override
    public void setRequestMessage(Object requestMessage) {
        if (requestMessage != null && !(requestMessage instanceof jakarta.servlet.ServletRequest)) {
            throw new IllegalArgumentException("Request message must be a ServletRequest: "
                    + requestMessage.getClass().getName());
        }
        this.requestMessage = requestMessage;
    }

    @Override
    public void setResponseMessage(Object responseMessage) {
        if (responseMessage != null && !(responseMessage instanceof jakarta.servlet.ServletResponse)) {
            throw new IllegalArgumentException("Response message must be a ServletResponse: "
                    + responseMessage.getClass().getName());
        }
        this.responseMessage = responseMessage;
    }

    @Override
    public Map<String, Object> getMap() {
        return map;
    }

    /** 只读视图（测试/诊断用）。 */
    public Map<String, Object> mapView() {
        return Collections.unmodifiableMap(map);
    }

    @Override
    public String toString() {
        return "MessageInfoImpl[request=" + requestMessage + ", response=" + responseMessage + ", map=" + map + "]";
    }
}
