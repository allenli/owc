package com.openweb.owc.servlet;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link StaticResourceCache} 单元测试（OWC-DESIGN-011）：可注入时钟 → 确定性验证 TTL / 命中统计 / 容量淘汰 / 关闭。
 */
class StaticResourceCacheTest {

    @TempDir
    Path tmp;

    private static StaticResourceCache.Entry entry(Path file, long length, long mtime, byte[] content) {
        return new StaticResourceCache.Entry(file, length, mtime, null, content);
    }

    @Test
    void ttlHitExpiryAndCounts() throws Exception {
        long[] now = {1_000_000L};
        StaticResourceCache cache = new StaticResourceCache(true, 10 * 1024 * 1024, 512 * 1024, 5000, () -> now[0]);
        Path f = tmp.resolve("a.txt");
        Files.writeString(f, "0123456789");
        cache.put("/a.txt", entry(f, 10, 123L, "0123456789".getBytes(StandardCharsets.UTF_8)));

        assertThat(cache.get("/a.txt")).isNotNull();
        assertThat(cache.hitCount()).isEqualTo(1);
        assertThat(cache.lookupCount()).isEqualTo(1);
        assertThat(cache.sizeBytes()).isGreaterThan(0);
        assertThat(cache.entryCount()).isEqualTo(1);

        now[0] += 4999; // 仍在 TTL 内
        assertThat(cache.get("/a.txt")).isNotNull();
        assertThat(cache.hitCount()).isEqualTo(2);

        now[0] += 2; // 超过 TTL → 移除
        assertThat(cache.get("/a.txt")).isNull();
        assertThat(cache.entryCount()).isZero();
        assertThat(cache.sizeBytes()).isZero();
        assertThat(cache.lookupCount()).isEqualTo(3);
        assertThat(cache.hitCount()).isEqualTo(2);
    }

    @Test
    void evictsExpiredThenOldestWhenOverCapacity() throws Exception {
        long[] now = {1000L};
        // 每条约 500 + path.length*2 + 600 ≈ 1112 B；3 条 = 3336 > 2000 → 淘汰至 1900（95%）→ 淘汰 a、b，留 c
        StaticResourceCache cache = new StaticResourceCache(true, 2000, 1000, 60_000, () -> now[0]);
        Path f = tmp.resolve("x.bin");
        Files.writeString(f, "x");
        byte[] content = new byte[600];
        cache.put("/a.txt", entry(f, 600, 1L, content));
        now[0] = 1100;
        cache.put("/b.txt", entry(f, 600, 1L, content));
        now[0] = 1200;
        cache.put("/c.txt", entry(f, 600, 1L, content));

        assertThat(cache.evictionCount()).isGreaterThanOrEqualTo(2);
        assertThat(cache.sizeBytes()).isLessThanOrEqualTo(2000);
        assertThat(cache.get("/a.txt")).isNull();
        assertThat(cache.get("/b.txt")).isNull();
        assertThat(cache.get("/c.txt")).isNotNull();
        assertThat(cache.sizeBytes()).isLessThanOrEqualTo(2000);
    }

    @Test
    void disabledCacheIgnoresOperations() throws Exception {
        StaticResourceCache cache = new StaticResourceCache(false, 1024 * 1024, 1024, 5000);
        Path f = tmp.resolve("b.txt");
        Files.writeString(f, "hi");
        cache.put("/b.txt", entry(f, 2, 1L, "hi".getBytes(StandardCharsets.UTF_8)));
        assertThat(cache.entryCount()).isZero();
        assertThat(cache.get("/b.txt")).isNull();
        assertThat(cache.lookupCount()).isZero();
        assertThat(cache.sizeBytes()).isZero();
    }

    @Test
    void contentSizeAccountedAndClearResets() throws Exception {
        long[] now = {1L};
        StaticResourceCache cache = new StaticResourceCache(true, 10_000_000, 512 * 1024, 5000, () -> now[0]);
        Path f = tmp.resolve("c.bin");
        byte[] content = new byte[1000];
        Files.write(f, content);
        cache.put("/p/c.bin", entry(f, 1000, 7L, content));

        assertThat(cache.sizeBytes()).isGreaterThanOrEqualTo(1000);
        assertThat(cache.objectMaxSizeBytes()).isEqualTo(512 * 1024);
        assertThat(cache.maxSizeBytes()).isEqualTo(10_000_000);
        assertThat(cache.ttlMs()).isEqualTo(5000);

        cache.clear();
        assertThat(cache.entryCount()).isZero();
        assertThat(cache.sizeBytes()).isZero();
        assertThat(cache.get("/p/c.bin")).isNull();
    }
}
