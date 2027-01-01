package com.openweb.owc.session;

/**
 * 会话 ID 生成策略（SPI）。
 */
public interface SessionIdGenerator {

    String generateId();

    /** 校验客户端提交的会话 ID 是否格式合法（防伪造注入的第一道检查）。 */
    boolean isValid(String id);
}
