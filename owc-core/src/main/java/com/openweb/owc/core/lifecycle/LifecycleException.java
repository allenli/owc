package com.openweb.owc.core.lifecycle;

import com.openweb.owc.core.exception.OwcException;

/**
 * 生命周期异常：携带失败组件与失败阶段上下文。
 */
public class LifecycleException extends OwcException {

    private static final long serialVersionUID = 1L;

    public LifecycleException(String message) {
        super(message);
    }

    public LifecycleException(String message, Throwable cause) {
        super(message, cause);
    }
}
