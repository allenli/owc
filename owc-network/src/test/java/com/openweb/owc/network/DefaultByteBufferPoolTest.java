package com.openweb.owc.network;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;

import org.junit.jupiter.api.Test;

class DefaultByteBufferPoolTest {

    @Test
    void acquireAndReleaseReusesBuffer() {
        DefaultByteBufferPool pool = new DefaultByteBufferPool(4);
        ByteBuffer first = pool.acquire(1024, true);
        assertThat(first.isDirect()).isTrue();
        assertThat(first.capacity()).isGreaterThanOrEqualTo(1024);
        assertThat(first.position()).isZero();
        pool.release(first);
        assertThat(pool.pooledBytes()).isEqualTo(first.capacity());
        ByteBuffer second = pool.acquire(1024, true);
        assertThat(second).isSameAs(first);
        assertThat(pool.pooledBytes()).isZero();
    }

    @Test
    void roundsUpToPowerOfTwoBuckets() {
        DefaultByteBufferPool pool = new DefaultByteBufferPool(4);
        ByteBuffer buf = pool.acquire(1000, true);
        assertThat(buf.capacity()).isEqualTo(1024);
        ByteBuffer buf2 = pool.acquire(2000, true);
        assertThat(buf2.capacity()).isEqualTo(2048);
        ByteBuffer big = pool.acquire(200_000, true);
        assertThat(big.capacity()).isGreaterThanOrEqualTo(200_000);
    }

    @Test
    void heapBuffersAreNotPooled() {
        DefaultByteBufferPool pool = new DefaultByteBufferPool(4);
        ByteBuffer heap = pool.acquire(4096, false);
        assertThat(heap.isDirect()).isFalse();
        pool.release(heap);
        assertThat(pool.pooledBytes()).isZero();
    }

    @Test
    void bucketCapacityLimitIsRespected() {
        DefaultByteBufferPool pool = new DefaultByteBufferPool(2);
        ByteBuffer a = pool.acquire(1024, true);
        ByteBuffer b = pool.acquire(1024, true);
        ByteBuffer c = pool.acquire(1024, true);
        pool.release(a);
        pool.release(b);
        pool.release(c); // 超过每桶上限，应被丢弃
        assertThat(pool.pooledBytes()).isEqualTo(2048);
    }
}
