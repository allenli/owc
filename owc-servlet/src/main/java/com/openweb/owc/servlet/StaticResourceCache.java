package com.openweb.owc.servlet;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 静态资源内存缓存（OWC-DESIGN-011，2026-12-25）。
 *
 * <p>由 {@link DefaultServlet} 持有（每 Context 一个实例）：缓存「请求路径 → 解析后的真实文件 + 元数据
 * （length / lastModified / 预压缩 .gz 探测结果）+ 可选的内容字节（≤ objectMaxSize）」。命中时
 * {@code DefaultServlet} 不再做 {@code toRealPath}/stat/读盘。</p>
 *
 * <ul>
 *   <li><b>TTL</b>：条目写入后 {@code ttlMs} 内直接命中；到期由 {@link #get(String)} 移除（随后走原解析路径重建）。</li>
 *   <li><b>容量</b>：{@code sizeBytes} 累计估算值（{@code 500 + path.length()*2 + content.length}）；超
 *       {@code maxSizeBytes} 时按「过期 → 最久未用（lastAccess）」淘汰至 95%（{@code tryLock} 单淘汰者）。</li>
 *   <li><b>并发</b>：读路径无锁（{@code ConcurrentHashMap}）；内容 {@code byte[]} 构建后只读共享。</li>
 *   <li><b>可测试</b>：包内构造可注入 {@link LongSupplier} 时钟。</li>
 * </ul>
 */
final class StaticResourceCache {

    /** 预压缩 {@code .gz} 变体探测结果（随条目缓存，避免每请求 stat {@code <file>.gz}）。 */
    record Precompressed(Path file, long length, long lastModified) {
    }

    /** 一个缓存条目：解析后的真实文件 + 元数据 + 可选内容字节 + 预压缩探测结果 + TTL/LRU 时间戳。 */
    static final class Entry {
        final Path realFile;
        final long length;
        final long lastModified;
        final Precompressed precompressed;
        final byte[] content; // null → 未缓存内容（> objectMaxSize 或读取失败）

        volatile long nextCheck;
        volatile long lastAccess;

        Entry(Path realFile, long length, long lastModified, Precompressed precompressed, byte[] content) {
            this.realFile = realFile;
            this.length = length;
            this.lastModified = lastModified;
            this.precompressed = precompressed;
            this.content = content;
        }
    }

    /** 每条目的固定开销 + 路径字符（与 Tomcat CachedResource 同思路的估算）。 */
    private static final long ENTRY_OVERHEAD = 500L;

    /** 超限时一次淘汰到 maxSize 的 95%，留 5% 余量。 */
    private static final int TARGET_FREE_PERCENT = 5;

    private final boolean enabled;
    private final long maxSizeBytes;
    private final int objectMaxSizeBytes;
    private final long ttlMs;
    private final LongSupplier clockMs;

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final AtomicLong sizeBytes = new AtomicLong();
    private final AtomicLong lookupCount = new AtomicLong();
    private final AtomicLong hitCount = new AtomicLong();
    private final AtomicLong evictionCount = new AtomicLong();
    private final ReentrantLock evictLock = new ReentrantLock();

    StaticResourceCache(boolean enabled, long maxSizeBytes, int objectMaxSizeBytes, long ttlMs) {
        this(enabled, maxSizeBytes, objectMaxSizeBytes, ttlMs, System::currentTimeMillis);
    }

    StaticResourceCache(boolean enabled, long maxSizeBytes, int objectMaxSizeBytes, long ttlMs,
            LongSupplier clockMs) {
        this.enabled = enabled;
        this.maxSizeBytes = Math.max(0L, maxSizeBytes);
        this.objectMaxSizeBytes = Math.max(0, objectMaxSizeBytes);
        this.ttlMs = Math.max(0L, ttlMs);
        this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
    }

    boolean enabled() {
        return enabled;
    }

    long ttlMs() {
        return ttlMs;
    }

    long maxSizeBytes() {
        return maxSizeBytes;
    }

    int objectMaxSizeBytes() {
        return objectMaxSizeBytes;
    }

    long lookupCount() {
        return lookupCount.get();
    }

    long hitCount() {
        return hitCount.get();
    }

    long evictionCount() {
        return evictionCount.get();
    }

    long sizeBytes() {
        return sizeBytes.get();
    }

    int entryCount() {
        return entries.size();
    }

    /**
     * 取合法条目（未过期）；过期则移除并返回 null（调用方走原解析路径重建）。未启用 → null。
     * {@code lookupCount} 每次调用递增；{@code hitCount} 仅有效命中递增。
     */
    Entry get(String path) {
        if (!enabled) {
            return null;
        }
        lookupCount.incrementAndGet();
        Entry e = entries.get(path);
        if (e == null) {
            return null;
        }
        long now = clockMs.getAsLong();
        if (now >= e.nextCheck) {
            // 2026-12-26 R6 审查 F4（Major）：并发过期同一 Entry 时只有一个 remove 成功；旧实现无条件扣减 →
            // sizeBytes 被多次扣成负数，容量/淘汰记账失真。仅成功移除才扣减。
            if (entries.remove(path, e)) {
                sizeBytes.addAndGet(-estimate(path, e));
            }
            return null;
        }
        e.lastAccess = now;
        hitCount.incrementAndGet();
        return e;
    }

    /** 写入条目（覆盖旧值）；未启用 → no-op。 */
    void put(String path, Entry entry) {
        if (!enabled) {
            return;
        }
        long now = clockMs.getAsLong();
        entry.nextCheck = now + ttlMs;
        entry.lastAccess = now;
        Entry prev = entries.put(path, entry);
        if (prev != null) {
            sizeBytes.addAndGet(-estimate(path, prev));
        }
        sizeBytes.addAndGet(estimate(path, entry));
        if (sizeBytes.get() > maxSizeBytes) {
            evict(now);
        }
    }

    void clear() {
        entries.clear();
        sizeBytes.set(0);
    }

    private static long estimate(String path, Entry e) {
        return ENTRY_OVERHEAD + path.length() * 2L + (e.content != null ? e.content.length : 0L);
    }

    /** 超限淘汰：过期条目 → 最久未用（lastAccess）→ 到 maxSize*95%；只让一个线程执行。 */
    private void evict(long now) {
        if (!evictLock.tryLock()) {
            return; // 已有淘汰者在干活；本次不阻塞请求
        }
        try {
            long target = maxSizeBytes * (100 - TARGET_FREE_PERCENT) / 100;
            if (sizeBytes.get() <= target) {
                return;
            }
            List<Map.Entry<String, Entry>> snapshot = new ArrayList<>(entries.entrySet());
            for (Map.Entry<String, Entry> me : snapshot) {
                if (me.getValue().nextCheck <= now && entries.remove(me.getKey(), me.getValue())) {
                    sizeBytes.addAndGet(-estimate(me.getKey(), me.getValue()));
                    evictionCount.incrementAndGet();
                }
            }
            if (sizeBytes.get() > target) {
                snapshot.sort(Comparator.comparingLong(me -> me.getValue().lastAccess));
                for (Map.Entry<String, Entry> me : snapshot) {
                    if (sizeBytes.get() <= target) {
                        break;
                    }
                    if (entries.remove(me.getKey(), me.getValue())) {
                        sizeBytes.addAndGet(-estimate(me.getKey(), me.getValue()));
                        evictionCount.incrementAndGet();
                    }
                }
            }
        } finally {
            evictLock.unlock();
        }
    }
}
