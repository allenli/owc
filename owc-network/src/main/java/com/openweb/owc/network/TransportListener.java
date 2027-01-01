package com.openweb.owc.network;

/**
 * 传输层回调：由连接器实现。
 *
 * <p>回调均运行在 Poller（事件循环）线程或 Acceptor 线程；实现必须快速返回，
 * 不得阻塞（业务处理必须投递到 Worker 池）。</p>
 */
public interface TransportListener {

    /** 新连接已 accept 并完成 channel 初始化（Acceptor 线程）。 */
    void onAccept(Channel channel);

    /** channel 可读（Poller 线程）。 */
    void onReadable(Channel channel);

    /** channel 可写（Poller 线程）。 */
    void onWritable(Channel channel);

    /** channel 已关闭（连接器发起关闭或传输层错误）。保证每个 channel 至多一次。 */
    void onClose(Channel channel, Throwable cause);
}
