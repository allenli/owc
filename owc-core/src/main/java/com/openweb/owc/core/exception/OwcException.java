package com.openweb.owc.core.exception;

/**
 * OWC 统一异常基类（受检异常）。
 *
 * <p>模块化子类：LifecycleException（生命周期）、ConfigException（配置）、
 * HttpProtocolException（HTTP 协议，owc-http）等，均继承本类。
 * 规范要求：禁止空 catch；异常链保留 cause。</p>
 */
public class OwcException extends Exception {

    public OwcException(String message) {
        super(message);
    }

    public OwcException(String message, Throwable cause) {
        super(message, cause);
    }
}
