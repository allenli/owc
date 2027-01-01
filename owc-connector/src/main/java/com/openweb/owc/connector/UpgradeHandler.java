package com.openweb.owc.connector;

import java.nio.ByteBuffer;

/**
 * 协议升级后的连接处理器（由 UpgradeProtocol 实现，连接器在 Poller 线程回调）。
 *
 * <p>回调运行于 Poller 线程：实现必须非阻塞、快速返回（耗时逻辑请自行投递到其他线程）。</p>
 */
public interface UpgradeHandler {

    /** 接管连接（initialData 为握手请求之后剩余字节，可能为空）。 */
    void onUpgrade(ByteBuffer initialData);

    /** 后续原始字节（Poller 线程）。 */
    void onData(ByteBuffer data);

    /** 连接关闭（Poller 线程；幂等回调一次）。 */
    void onClose();
}
