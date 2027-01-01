package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * R7-R1-04 / R6 F-m4 回归：{@link WafCollections} 的边界与并发语义。
 *
 * <p>覆盖：key 长度 &gt; 256 拒绝（256 允许）、value &gt; 1024 截断为 1024、每集合 4096 键上限
 * （满后新键 init/set 均拒绝，已有键仍可 init/更新）、16 线程 × 600 次并发 init/set 不超过 4096、
 * 集合间配额独立、clear() 清空后可复用。</p>
 */
class R7WafCollectionsBoundsTest {

    private static String repeat(char c, int n) {
        return String.valueOf(c).repeat(n);
    }

    @Test
    void documentedBoundsAreUnchanged() {
        assertThat(WafCollections.MAX_KEY_LENGTH).isEqualTo(256);
        assertThat(WafCollections.MAX_VALUE_LENGTH).isEqualTo(1024);
        assertThat(WafCollections.MAX_KEYS_PER_COLLECTION).isEqualTo(4096);
    }

    // ------------------------------------------------------------------ key 长度上限

    @Test
    void keyLongerThan256IsRejectedAnd256IsAccepted() {
        WafCollections c = new WafCollections();
        String key256 = repeat('k', 256);
        String key257 = repeat('k', 257);

        assertThat(c.init("coll", key257)).as("init(key length 257)").isFalse();
        assertThat(c.set("coll", key257, "v")).as("set(key length 257)").isFalse();
        assertThat(c.get("coll", key257)).isNull();
        assertThat(c.size("coll")).isZero();
        assertThat(c.totalKeys()).isZero();

        // 边界值 256 允许
        assertThat(c.init("coll", key256)).isTrue();
        assertThat(c.get("coll", key256)).isEqualTo("");
        assertThat(c.set("coll", key256, "ok")).isTrue();
        assertThat(c.get("coll", key256)).isEqualTo("ok");
        assertThat(c.size("coll")).isEqualTo(1);
    }

    @Test
    void nullAndEmptyKeyOrCollectionAreRejected() {
        WafCollections c = new WafCollections();

        assertThat(c.init("coll", null)).isFalse();
        assertThat(c.init("coll", "")).isFalse();
        assertThat(c.set("coll", null, "v")).isFalse();
        assertThat(c.set("coll", "", "v")).isFalse();
        assertThat(c.init(null, "k")).isFalse();
        assertThat(c.set(null, "k", "v")).isFalse();

        assertThat(c.size("coll")).isZero();
        assertThat(c.get("coll", null)).isNull();
        assertThat(c.get(null, "k")).isNull();
        assertThat(c.totalKeys()).isZero();
    }

    // ------------------------------------------------------------------ value 长度上限

    @Test
    void valueLongerThan1024IsTruncatedTo1024() {
        WafCollections c = new WafCollections();
        String v1024 = repeat('v', 1024);

        assertThat(c.set("coll", "exact", v1024)).isTrue();
        assertThat(c.get("coll", "exact")).hasSize(1024).isEqualTo(v1024);

        // 1025 字符 → 截断为前 1024 字符
        assertThat(c.set("coll", "over", v1024 + "x")).isTrue();
        assertThat(c.get("coll", "over")).hasSize(1024).isEqualTo(v1024);

        // 更长的值同样截断到 1024，且截断不会累积
        assertThat(c.set("coll", "over", repeat('w', 4096))).isTrue();
        assertThat(c.get("coll", "over")).hasSize(1024).isEqualTo(repeat('w', 1024));

        // 截断后的值仍可被正常短值覆盖
        assertThat(c.set("coll", "over", "short")).isTrue();
        assertThat(c.get("coll", "over")).isEqualTo("short");

        // null 值按现行语义归一为空串
        assertThat(c.set("coll", "nullval", null)).isTrue();
        assertThat(c.get("coll", "nullval")).isEmpty();

        assertThat(c.size("coll")).isEqualTo(3);
    }

    // ------------------------------------------------------------------ 每集合 4096 键上限

    @Test
    void initStopsAt4096NewKeysButExistingKeysStillWork() {
        WafCollections c = new WafCollections();
        for (int i = 0; i < 4096; i++) {
            assertThat(c.init("full", "k" + i)).as("init #%d", i).isTrue();
        }
        assertThat(c.size("full")).isEqualTo(4096);
        assertThat(c.totalKeys()).isEqualTo(4096);

        // 第 4097 个新键：init 与 set 均拒绝，且不落库
        assertThat(c.init("full", "overflow")).isFalse();
        assertThat(c.set("full", "overflow", "v")).isFalse();
        assertThat(c.size("full")).isEqualTo(4096);
        assertThat(c.get("full", "overflow")).isNull();

        // 已有键：init 仍返回 true，set 仍可更新（含 value 截断）
        assertThat(c.init("full", "k0")).isTrue();
        assertThat(c.set("full", "k0", "updated")).isTrue();
        assertThat(c.get("full", "k0")).isEqualTo("updated");
        assertThat(c.set("full", "k4095", repeat('x', 2000))).isTrue();
        assertThat(c.get("full", "k4095")).hasSize(1024);
        assertThat(c.size("full")).isEqualTo(4096);

        // 其他集合配额独立，不受 "full" 已满影响
        assertThat(c.init("other", "k0")).isTrue();
        assertThat(c.set("other", "k1", "v1")).isTrue();
        assertThat(c.size("other")).isEqualTo(2);
        assertThat(c.totalKeys()).isEqualTo(4098);
    }

    @Test
    void setStopsAt4096NewKeysButExistingKeysStillUpdatable() {
        WafCollections c = new WafCollections();
        for (int i = 0; i < 4096; i++) {
            assertThat(c.set("coll", "k" + i, "v" + i)).as("set #%d", i).isTrue();
        }
        assertThat(c.size("coll")).isEqualTo(4096);

        // 满后新键：set 与 init 均拒绝
        assertThat(c.set("coll", "overflow", "x")).isFalse();
        assertThat(c.init("coll", "overflow")).isFalse();
        assertThat(c.size("coll")).isEqualTo(4096);
        assertThat(c.get("coll", "overflow")).isNull();

        // 已有键更新仍成功，且不改变键数
        assertThat(c.set("coll", "k2048", "updated")).isTrue();
        assertThat(c.get("coll", "k2048")).isEqualTo("updated");
        assertThat(c.set("coll", "k2048", repeat('z', 1500))).isTrue();
        assertThat(c.get("coll", "k2048")).hasSize(1024);
        assertThat(c.size("coll")).isEqualTo(4096);
    }

    // ------------------------------------------------------------------ 并发上限

    @Test
    @Timeout(60)
    void concurrentInitAndSetNeverExceed4096Keys() throws Exception {
        WafCollections c = new WafCollections();
        int threads = 16;
        int perThread = 600;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        Set<String> acceptedInit = ConcurrentHashMap.newKeySet();
        Set<String> acceptedSet = ConcurrentHashMap.newKeySet();
        AtomicInteger initTrue = new AtomicInteger();
        AtomicInteger setTrue = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        if (i % 2 == 0) {
                            // 每个线程 300 个唯一键 → via-init 共 4800 次尝试
                            String key = "i-t" + tid + "-" + i;
                            if (c.init("via-init", key)) {
                                acceptedInit.add(key);
                                initTrue.incrementAndGet();
                            }
                        } else {
                            // 每个线程 300 个唯一键 → via-set 共 4800 次尝试
                            String key = "s-t" + tid + "-" + i;
                            if (c.set("via-set", key, "v-" + tid + "-" + i)) {
                                acceptedSet.add(key);
                                setTrue.incrementAndGet();
                            }
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(120, TimeUnit.SECONDS);
            }

            // 4800 次唯一键尝试 > 4096 上限：必须恰好接受 4096 个（旧 check-then-put 并发可超上限）
            assertThat(initTrue.get()).isEqualTo(4096);
            assertThat(setTrue.get()).isEqualTo(4096);
            assertThat(c.size("via-init")).isEqualTo(4096).isLessThanOrEqualTo(4096);
            assertThat(c.size("via-set")).isEqualTo(4096).isLessThanOrEqualTo(4096);
            assertThat(c.totalKeys()).isEqualTo(8192);
            assertThat(acceptedInit).hasSize(4096);
            assertThat(acceptedSet).hasSize(4096);
            for (String key : acceptedInit) {
                assertThat(c.get("via-init", key)).as("accepted init key %s should exist", key).isNotNull();
            }
            for (String key : acceptedSet) {
                assertThat(c.get("via-set", key)).as("accepted set key %s should exist", key).isNotNull();
            }

            // 已满状态下并发更新已有键：所有 set/init 均成功且键数不变
            List<String> existingInitKeys = new ArrayList<>(acceptedInit);
            List<String> existingSetKeys = new ArrayList<>(acceptedSet);
            CountDownLatch updateStart = new CountDownLatch(1);
            List<Future<?>> updates = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                updates.add(pool.submit(() -> {
                    updateStart.await();
                    for (int i = 0; i < perThread; i++) {
                        String ik = existingInitKeys.get((tid * perThread + i) % existingInitKeys.size());
                        String sk = existingSetKeys.get((tid * perThread + i) % existingSetKeys.size());
                        assertThat(c.set("via-init", ik, "u-" + tid + "-" + i))
                                .as("update existing init key %s", ik).isTrue();
                        assertThat(c.init("via-init", ik))
                                .as("re-init existing key %s", ik).isTrue();
                        assertThat(c.set("via-set", sk, "u-" + tid + "-" + i))
                                .as("update existing set key %s", sk).isTrue();
                    }
                    return null;
                }));
            }
            updateStart.countDown();
            for (Future<?> f : updates) {
                f.get(120, TimeUnit.SECONDS);
            }

            assertThat(c.size("via-init")).isEqualTo(4096);
            assertThat(c.size("via-set")).isEqualTo(4096);
            assertThat(c.totalKeys()).isEqualTo(8192);
            assertThat(c.init("via-init", "brand-new-after-full")).isFalse();
            assertThat(c.set("via-set", "brand-new-after-full", "v")).isFalse();
            assertThat(c.size("via-init")).isEqualTo(4096);
            assertThat(c.size("via-set")).isEqualTo(4096);
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    // ------------------------------------------------------------------ clear

    @Test
    void clearEmptiesAllCollectionsAndRestoresQuota() {
        WafCollections c = new WafCollections();
        for (int i = 0; i < 100; i++) {
            assertThat(c.set("a", "k" + i, "v" + i)).isTrue();
            assertThat(c.init("b", "k" + i)).isTrue();
        }
        assertThat(c.size("a")).isEqualTo(100);
        assertThat(c.size("b")).isEqualTo(100);
        assertThat(c.totalKeys()).isEqualTo(200);
        assertThat(c.get("a", "k0")).isEqualTo("v0");

        c.clear();

        assertThat(c.size("a")).isZero();
        assertThat(c.size("b")).isZero();
        assertThat(c.totalKeys()).isZero();
        assertThat(c.get("a", "k0")).isNull();
        assertThat(c.get("b", "k0")).isNull();

        // 清空后可重新写入（配额恢复）
        assertThat(c.set("a", "k0", "again")).isTrue();
        assertThat(c.init("b", "k0")).isTrue();
        assertThat(c.size("a")).isEqualTo(1);
        assertThat(c.size("b")).isEqualTo(1);

        // 空集合上重复 clear 为 no-op
        c.clear();
        c.clear();
        assertThat(c.totalKeys()).isZero();
        assertThat(c.size("a")).isZero();
    }
}
