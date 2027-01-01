package com.openweb.owc.connector;

import java.nio.ByteBuffer;

/**
 * 升级后的连接写侧视图（由连接器实现，线程安全）：协议实现经此发送原始字节。
 */
public interface UpgradeConnection {

    /** 底层连接视图。 */
    Connection connection();

    /**
     * 发送原始字节到对端。线程安全：内部复制数据并投递到 Poller 线程串行写出；
     * 写不完时由连接器以 OP_WRITE 续写（TLS 通道同样适用）。
     */
    void send(ByteBuffer data);

    /** 关闭底层连接（幂等；触发 {@link UpgradeHandler#onClose()} 一次）。 */
    void close();
}
