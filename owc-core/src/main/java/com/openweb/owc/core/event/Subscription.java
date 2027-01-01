package com.openweb.owc.core.event;

/**
 * 订阅句柄。
 */
public interface Subscription {

    /** 取消订阅（幂等）。 */
    void cancel();

    /** 订阅是否仍然有效。 */
    boolean isActive();
}
