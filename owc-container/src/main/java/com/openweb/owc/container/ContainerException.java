package com.openweb.owc.container;

import com.openweb.owc.core.exception.OwcException;

/**
 * 容器层异常（容器树结构/生命周期/配置错误）。
 */
public class ContainerException extends OwcException {

    private static final long serialVersionUID = 1L;

    public ContainerException(String message) {
        super(message);
    }

    public ContainerException(String message, Throwable cause) {
        super(message, cause);
    }
}
