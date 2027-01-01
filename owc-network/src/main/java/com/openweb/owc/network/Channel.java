package com.openweb.owc.network;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;

/**
 * 传输层连接通道封装。
 */
public interface Channel {

    long id();

    SocketChannel socket();

    boolean isOpen();

    int read(ByteBuffer dst) throws IOException;

    int write(ByteBuffer src) throws IOException;

    /** 请求关闭（经 Poller 串行化；幂等）。 */
    void close();

    long lastIoTime();

    void touch();

    Object attachment();

    void attachment(Object attachment);

    Poller poller();

    /** 是否存在待写出的加密/编码数据（TLS 等；默认无）。 */
    default boolean hasPendingWrites() {
        return false;
    }

    /** 冲刷待写出的加密/编码数据（TLS 等）；返回是否已清空。 */
    default boolean flushPendingWrites() throws IOException {
        return true;
    }
}
