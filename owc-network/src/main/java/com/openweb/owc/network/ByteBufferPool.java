package com.openweb.owc.network;

import java.nio.ByteBuffer;

/**
 * 字节缓冲池（分桶复用，降低 GC 压力）。
 */
public interface ByteBufferPool {

    /**
     * 获取容量不小于 minCapacity 的缓冲区（position=0, limit=capacity）。
     *
     * @param direct 是否 direct 缓冲区（direct 池化；heap 直接分配）
     */
    ByteBuffer acquire(int minCapacity, boolean direct);

    /** 归还缓冲区（清空后入池；非池化容量直接丢弃）。 */
    void release(ByteBuffer buf);

    long pooledBytes();
}
