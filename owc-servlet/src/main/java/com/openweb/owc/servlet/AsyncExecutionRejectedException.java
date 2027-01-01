package com.openweb.owc.servlet;

/**
 * {@code AsyncContext.start(Runnable)} 被拒绝（owc-async 有界线程池饱和 / 正在关闭）时抛出。
 *
 * <p>容器（{@code ContainerAdapter}）捕获该异常后规范化为 HTTP <b>503 Service Unavailable</b>
 * （带 {@code Retry-After: 1}），不会按普通 500 处理；异步任务不会无界排队，也不会创建无界线程。</p>
 */
public class AsyncExecutionRejectedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public AsyncExecutionRejectedException(String message, Throwable cause) {
        super(message, cause);
    }

    public AsyncExecutionRejectedException(String message) {
        super(message);
    }
}
