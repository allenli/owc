package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * R9-PERF-01 淘汰策略回归：用反射以「小预算」直接驱动 {@code DefaultServlet$CaseIndexCache}
 * （与 E3 的 B1Bench 同口径），验证新策略：
 * <ul>
 *   <li>pinned 祖先：旧 65536 边界（预算刚好容不下 祖先+大目录）不再互逐；大目录跳过缓存，
 *       祖先保留（旧实现两边每请求重列、0 命中）；</li>
 *   <li>大目录保护：小目录请求不会逐出已缓存的大目录（大目录保持命中，只淘汰小目录 LRU）；</li>
 *   <li>大目录之间可以互相替换（工作集 &gt; 预算的正常 LRU），且不逐出 pinned 祖先。</li>
 * </ul>
 */
class R9FixCaseIndexPolicyTest {

    private static final String CACHE_CLASS = "com.openweb.owc.servlet.DefaultServlet$CaseIndexCache";

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // reflection helpers (CaseIndexCache 是 DefaultServlet 的私有静态内嵌类)
    // ------------------------------------------------------------------

    private static Object newCache(long ttlMs, int maxDirs, long maxNames) throws Exception {
        Class<?> c = Class.forName(CACHE_CLASS);
        Constructor<?> ctor = c.getDeclaredConstructor(long.class, int.class, long.class);
        ctor.setAccessible(true);
        return ctor.newInstance(ttlMs, maxDirs, maxNames);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> names(Object cache, Path dir, Map<Path, Map<String, String>> memo)
            throws Exception {
        Method m = cache.getClass().getDeclaredMethod("names", Path.class, Map.class);
        m.setAccessible(true);
        return (Map<String, String>) m.invoke(cache, dir, memo);
    }

    /** 模拟一次请求：按顺序解析 祖先(root) → 目标目录(dir)，共享同一 memo（root 因此进入 pinned 集合）。 */
    private static Map<String, String> request(Object cache, Path root, Path dir) throws Exception {
        Map<Path, Map<String, String>> memo = new HashMap<>();
        names(cache, root, memo);
        return names(cache, dir, memo);
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> directories(Object cache) throws Exception {
        Field f = cache.getClass().getDeclaredField("directories");
        f.setAccessible(true);
        return (Map<Object, Object>) f.get(cache);
    }

    private static long atomic(Object cache, String field) throws Exception {
        Field f = cache.getClass().getDeclaredField(field);
        f.setAccessible(true);
        return ((AtomicLong) f.get(cache)).get();
    }

    private static int dirs(Object cache) throws Exception {
        return directories(cache).size();
    }

    private static long nameCount(Object cache) throws Exception {
        return atomic(cache, "nameCount");
    }

    private static long listings(Object cache) throws Exception {
        return atomic(cache, "directoryListings");
    }

    private static long hits(Object cache) throws Exception {
        return atomic(cache, "hits");
    }

    private static Path dirWith(Path parent, String name, int files) throws Exception {
        Path d = parent.resolve(name);
        Files.createDirectories(d);
        for (int i = 0; i < files; i++) {
            Files.createFile(d.resolve("e" + i + ".txt"));
        }
        return d;
    }

    // ==================================================================
    // 1) 旧 65536 边界（缩小版）：祖先 pinned → 大目录跳过缓存（而不是逐出祖先/互逐）
    // ==================================================================

    @Test
    void pinnedAncestorIsNotEvictedAndOversizedDirIsSkippedInsteadOfThrashing() throws Exception {
        // 预算 2500：root(1 条：big) + big(2500 条) = 2501 > 2500 —— 旧默认 65536 边界的缩小版。
        // 旧策略：root 与 big 互相 LRU 逐出 → 每请求 2 次列目录、0 命中。
        // 新策略：root 是当前请求祖先(pinned) → 不逐出；可回收量不足以放下 big → 跳过缓存 big（保留 root）。
        Object cache = newCache(60000L, 256, 2500L);
        Path root = tempDir.resolve("root");
        Files.createDirectories(root);
        Path big = dirWith(root, "big", 2500);

        Map<String, String> bigNames = request(cache, root, big);
        assertThat(bigNames).hasSize(2500).containsKey("e0.txt");
        assertThat(dirs(cache)).as("only pinned root cached; oversized big skipped").isEqualTo(1);
        assertThat(nameCount(cache)).as("root's 1 name remains counted").isEqualTo(1L);
        assertThat(listings(cache)).as("cold: root + big listed once each").isEqualTo(2L);

        // 第二次请求：root 仍命中（未被逐出），big 重列 1 次后再次跳过 → 不再互逐（旧：+2 次/请求）。
        long hitsAfterCold = hits(cache);
        request(cache, root, big);
        assertThat(listings(cache)).as("second request: only big re-listed once (old thrash: +2)").isEqualTo(3L);
        assertThat(hits(cache) - hitsAfterCold).as("root stays cached and is hit").isEqualTo(1L);
        assertThat(dirs(cache)).isEqualTo(1);
        assertThat(nameCount(cache)).isEqualTo(1L);

        // 第三次请求同样稳定：root 继续命中，big 只列 1 次，不会把 root 挤掉。
        request(cache, root, big);
        assertThat(listings(cache)).isEqualTo(4L);
        assertThat(dirs(cache)).isEqualTo(1);
        assertThat(nameCount(cache)).isEqualTo(1L);
    }

    // ==================================================================
    // 2) 大目录保护：小目录请求不逐出已缓存的大目录（同时覆盖 maxDirs 与 maxNames 预算）
    // ==================================================================

    @Test
    void smallDirectoryRequestsDoNotEvictCachedLargeDirectory() throws Exception {
        // maxNames=3000（大目录阈值 1500）；maxDirs=4。
        // root 有 4 个条目：big(2000, 大目录), s1(450), s2(450), s3(200)。
        Object cache = newCache(60000L, 4, 3000L);
        Path root = tempDir.resolve("root");
        Files.createDirectories(root);
        Path big = dirWith(root, "big", 2000);
        Path s1 = dirWith(root, "s1", 450);
        Path s2 = dirWith(root, "s2", 450);
        Path s3 = dirWith(root, "s3", 200);

        request(cache, root, big); // root(4) + big(2000) = 2004，dirs=2
        Thread.sleep(20);
        request(cache, root, s1);  // +450 = 2454，dirs=3
        Thread.sleep(20);
        request(cache, root, s2);  // +450 = 2904，dirs=4（满）
        Thread.sleep(20);
        // s3(200)：needNames=104, needDirs=1。候选只允许小目录 s1/s2（big 是大目录，被保护；root pinned）。
        // LRU s1 → 逐出 450 → root(4)+big(2000)+s2(450)+s3(200)=2654，dirs=4。
        request(cache, root, s3);
        assertThat(dirs(cache)).isEqualTo(4);
        assertThat(nameCount(cache)).as("evicted LRU small s1, kept big+s2, added s3").isEqualTo(2654L);

        // big 必须仍被缓存：root+big 请求 0 列目录、2 次命中。
        long l0 = listings(cache);
        long h0 = hits(cache);
        request(cache, root, big);
        assertThat(listings(cache) - l0).as("cached large dir survives small-dir churn").isZero();
        assertThat(hits(cache) - h0).isEqualTo(2L);

        // 被淘汰的是 LRU 小目录 s1：再次请求需重列 1 次。
        long l1 = listings(cache);
        request(cache, root, s1);
        assertThat(listings(cache) - l1).as("LRU small dir s1 was the victim").isEqualTo(1L);
    }

    // ==================================================================
    // 3) 大目录之间按 LRU 互替；pinned 祖先不受影响
    // ==================================================================

    @Test
    void incomingLargeDirectoryReplacesLargeSiblingButNeverPinnedAncestor() throws Exception {
        // maxNames=3000；root 有 2 个条目 bigA/bigB，各 2000（>1500，均为大目录）。
        // root(2)+bigA(2000)+bigB(2000)=4002 > 3000 → 大目录之间 LRU 替换（root 始终 pinned 保留）。
        Object cache = newCache(60000L, 256, 3000L);
        Path root = tempDir.resolve("root");
        Files.createDirectories(root);
        Path bigA = dirWith(root, "bigA", 2000);
        Path bigB = dirWith(root, "bigB", 2000);

        request(cache, root, bigA);
        assertThat(dirs(cache)).isEqualTo(2);
        assertThat(nameCount(cache)).isEqualTo(2L + 2000L);

        Thread.sleep(20);
        request(cache, root, bigB); // incoming large：可逐出 bigA(2000)；root pinned 不被逐出
        assertThat(dirs(cache)).isEqualTo(2);
        assertThat(nameCount(cache)).isEqualTo(2L + 2000L);
        assertThat(directories(cache)).containsKey(root).containsKey(bigB).doesNotContainKey(bigA);

        // root + bigB 均命中：0 列目录、2 hits。
        long l0 = listings(cache);
        long h0 = hits(cache);
        request(cache, root, bigB);
        assertThat(listings(cache) - l0).isZero();
        assertThat(hits(cache) - h0).isEqualTo(2L);

        // bigA 已被大目录 bigB 替换 → 再次请求重列 1 次。
        long l1 = listings(cache);
        request(cache, root, bigA);
        assertThat(listings(cache) - l1).isEqualTo(1L);
    }
}
