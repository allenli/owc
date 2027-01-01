package com.openweb.owc.jsp.taglib;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * TLD 解析结果缓存（JSP P3）：跨 JSP / 跨 {@link TaglibRegistry} 复用已解析的 {@link TagLibrary}，
 * 避免每次部署/重建注册表都重复解析 webapp 与 jar 内的 {@code *.tld}。
 *
 * <p>键 = 绝对路径（文件）或 {@code jar:<绝对路径>!<entry>}（jar 内 TLD）；指纹 = 文件 mtime + size
 * （jar 内条目再混入条目大小）。指纹变化 → 未命中并重新解析；因此 development 模式下的 TLD 变更仍会生效
 * （{@link TaglibRegistry#isStale()} 检测变更 → 重建注册表 → 缓存按新指纹重解析）。</p>
 *
 * <p>缓存是全局有界 LRU（上限 512 项，访问序）；{@link TagLibrary} 为不可变模型，可安全跨注册表共享。
 * 缓存内容只来自本地 webapp / jar 文件，绝不联网。提供 {@link #stats()} / {@link #clear()} 供诊断与测试。</p>
 */
public final class TldCache {

    /** 缓存统计（命中/未命中/当前条目数）。 */
    public record Stats(long hits, long misses, int size) {
    }

    private static final int MAX_ENTRIES = 512;
    private static final AtomicLong HITS = new AtomicLong();
    private static final AtomicLong MISSES = new AtomicLong();
    private static final Map<String, Entry> CACHE = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                private static final long serialVersionUID = 1L;

                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
                    return size() > MAX_ENTRIES;
                }
            });

    private record Entry(long stamp1, long stamp2, TagLibrary library) {
    }

    private TldCache() {
    }

    /** 解析一个本地 TLD 文件（带缓存）。 */
    public static TagLibrary parseFile(TldParser parser, Path file) throws IOException {
        Path abs = file.toAbsolutePath().normalize();
        long mtime = Files.getLastModifiedTime(abs).toMillis();
        long size = Files.size(abs);
        String key = "file:" + abs;
        Entry hit = lookup(key, mtime, size);
        if (hit != null) {
            return hit.library();
        }
        TagLibrary lib = parser.parse(abs);
        put(key, mtime, size, lib);
        return lib;
    }

    /** 读取 jar 内一个 TLD 条目（带缓存）；{@code reader} 仅在缓存未命中时调用。 */
    public static TagLibrary parseJarEntry(TldParser parser, Path jar, String entryName, long entrySize,
                                           EntryReader reader) throws IOException {
        Path abs = jar.toAbsolutePath().normalize();
        long jarMtime = Files.getLastModifiedTime(abs).toMillis();
        long jarSize = Files.size(abs);
        long stamp2 = jarSize * 31L + entrySize;
        String key = "jar:" + abs + "!" + entryName;
        Entry hit = lookup(key, jarMtime, stamp2);
        if (hit != null) {
            return hit.library();
        }
        byte[] bytes = reader.read();
        TagLibrary lib = parser.parseBytes(bytes, jar.getFileName() + "!" + entryName);
        put(key, jarMtime, stamp2, lib);
        return lib;
    }

    /** jar 条目内容读取器（仅缓存未命中时调用）。 */
    @FunctionalInterface
    public interface EntryReader {
        byte[] read() throws IOException;
    }

    private static Entry lookup(String key, long stamp1, long stamp2) {
        Entry entry = CACHE.get(key);
        if (entry != null && entry.stamp1() == stamp1 && entry.stamp2() == stamp2) {
            HITS.incrementAndGet();
            return entry;
        }
        MISSES.incrementAndGet();
        return null;
    }

    private static void put(String key, long stamp1, long stamp2, TagLibrary library) {
        CACHE.put(key, new Entry(stamp1, stamp2, library));
    }

    /** 缓存统计快照。 */
    public static Stats stats() {
        synchronized (CACHE) {
            return new Stats(HITS.get(), MISSES.get(), CACHE.size());
        }
    }

    /** 清空缓存与统计（测试/热重载诊断用）。 */
    public static void clear() {
        CACHE.clear();
        HITS.set(0);
        MISSES.set(0);
    }

    /** 当前配置下缓存上限（诊断）。 */
    public static int maxEntries() {
        return MAX_ENTRIES;
    }
}
