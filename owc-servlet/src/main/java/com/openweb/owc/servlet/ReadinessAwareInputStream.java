package com.openweb.owc.servlet;

import java.io.IOException;

/**
 * 可感知「数据就绪」的请求体输入流（R4，2026-12-27）：供 Servlet 非阻塞 IO
 * （{@code ReadListener}/{@code ServletInputStream.isReady()}）做真正的事件驱动读取。
 *
 * <p>由容器层 {@code RequestBodyInputStream} 实现（委托连接器流式请求体 {@code RequestBodySource}）：
 * 数据边到边喂入时，{@link #availableBytes()} 反映当前可无阻塞读取的字节数，{@link #awaitReadable(long)}
 * 在不消费字节的前提下等待下一批数据 / EOF / 失败，使容器能按批回调 {@code onDataAvailable()}，
 * 而不是一次回调里阻塞等待整个请求体。</p>
 */
public interface ReadinessAwareInputStream {

    /** 当前可无阻塞读取的字节数（0 = 暂无数据或已到 EOF）。 */
    int availableBytes();

    /**
     * 等待数据可读 / EOF / 超时（不消费字节）；返回 true 表示可读或已 EOF，false 表示超时。
     * 请求体失败/连接关闭 → 抛 {@link IOException}（由容器转 {@code ReadListener.onError}）。
     */
    boolean awaitReadable(long timeoutMs) throws IOException;

    /** 是否已到流末尾（请求体全部到达且无剩余可读字节）。 */
    boolean endOfStream();
}
