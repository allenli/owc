package com.openweb.owc.network;

import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link ByteBufferPool} 默认实现：按 2 的幂分桶（1KB..64KB），仅池化 direct 缓冲区。
 *
 * <p>每桶容量上限 maxPerBucket（默认 16），超出即不入池（交给 GC）。</p>
 */
public final class DefaultByteBufferPool implements ByteBufferPool {

    private static final int MIN_BUCKET = 1024;
    private static final int MAX_BUCKET = 64 * 1024;
    private static final int BUCKETS = 7; // 1K,2K,4K,8K,16K,32K,64K

    private final ConcurrentLinkedQueue<ByteBuffer>[] buckets;
    private final AtomicLong pooledBytes = new AtomicLong();
    private final int maxPerBucket;

    public DefaultByteBufferPool() {
        this(16);
    }

    public DefaultByteBufferPool(int maxPerBucket) {
        if (maxPerBucket < 1) {
            throw new IllegalArgumentException("maxPerBucket must be >= 1");
        }
        this.maxPerBucket = maxPerBucket;
        @SuppressWarnings("unchecked")
        ConcurrentLinkedQueue<ByteBuffer>[] arr = new ConcurrentLinkedQueue[BUCKETS];
        for (int i = 0; i < BUCKETS; i++) {
            arr[i] = new ConcurrentLinkedQueue<>();
        }
        this.buckets = arr;
    }

    @Override
    @SuppressWarnings("unchecked")
    public ByteBuffer acquire(int minCapacity, boolean direct) {
        if (minCapacity < 1) {
            minCapacity = MIN_BUCKET;
        }
        if (minCapacity > MAX_BUCKET) {
            return direct ? ByteBuffer.allocateDirect(minCapacity) : ByteBuffer.allocate(minCapacity);
        }
        int size = bucketSize(minCapacity);
        int index = indexFor(size);
        if (direct) {
            ByteBuffer pooled = buckets[index].poll();
            if (pooled != null) {
                pooledBytes.addAndGet(-pooled.capacity());
                pooled.clear();
                return pooled;
            }
            return ByteBuffer.allocateDirect(size);
        }
        return ByteBuffer.allocate(size);
    }

    @Override
    public void release(ByteBuffer buf) {
        if (buf == null || !buf.isDirect()) {
            return;
        }
        int cap = buf.capacity();
        if (cap < MIN_BUCKET || cap > MAX_BUCKET || Integer.bitCount(cap) != 1) {
            return;
        }
        int index = indexFor(cap);
        if (buckets[index].size() >= maxPerBucket) {
            return;
        }
        buf.clear();
        buckets[index].offer(buf);
        pooledBytes.addAndGet(cap);
    }

    @Override
    public long pooledBytes() {
        return pooledBytes.get();
    }

    private static int bucketSize(int minCapacity) {
        int size = MIN_BUCKET;
        while (size < minCapacity && size < MAX_BUCKET) {
            size <<= 1;
        }
        return size;
    }

    private static int indexFor(int size) {
        return Integer.numberOfTrailingZeros(size) - 10; // 1024 = 2^10
    }
}
