package com.openweb.owc.network;

import com.openweb.owc.core.lifecycle.Lifecycle;

/**
 * NIO 传输层（Acceptor + Poller + Channel 管理）。
 */
public interface Transport extends Lifecycle {

    TransportConfig config();

    void setListener(TransportListener listener);

    /** 停止接收新连接（优雅关闭第一步）。 */
    void stopAccepting();

    int activeConnections();

    /** 实际绑定的本地端口（port=0 时为系统分配端口）。 */
    int localPort();

    ByteBufferPool bufferPool();

    ConnectionCounter connectionCounter();

    /** 关闭指定 channel 并触发 onClose（幂等）。 */
    void closeChannel(Channel channel, Throwable cause);
}
