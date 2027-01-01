package com.openweb.owc.deployer;

import com.openweb.owc.core.exception.OwcException;

/**
 * 部署异常（WAR 校验失败、web.xml 解析失败、类加载失败、部署启动失败等）。
 */
public class DeployException extends OwcException {

    private static final long serialVersionUID = 1L;

    public DeployException(String message) {
        super(message);
    }

    public DeployException(String message, Throwable cause) {
        super(message, cause);
    }
}
