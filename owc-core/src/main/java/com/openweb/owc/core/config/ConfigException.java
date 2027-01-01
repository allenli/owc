package com.openweb.owc.core.config;

import com.openweb.owc.core.exception.OwcException;

/**
 * 配置异常：解析失败、类型不匹配、环境变量插值缺失等。
 */
public class ConfigException extends OwcException {

    private static final long serialVersionUID = 1L;

    public ConfigException(String message) {
        super(message);
    }

    public ConfigException(String message, Throwable cause) {
        super(message, cause);
    }
}
