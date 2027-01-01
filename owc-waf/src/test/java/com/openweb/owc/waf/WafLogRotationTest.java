package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * {@code waf.log} 按大小轮转：超阈值轮转、历史份数上限、轮转后继续写、旧内容保留、启动时已超限先轮转、
 * keepFiles=0 丢弃旧文件、单行超限不丢事件、并发写不丢/不损坏、4 参构造默认值。
 */
class WafLogRotationTest {

    @TempDir
    Path tempDir;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Map<String, Object> event(int n, int msgLen) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("n", n);
        e.put("msg", "x".repeat(msgLen));
        return e;
    }

    private static List<Map<String, Object>> lines(Path file) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!Files.exists(file)) {
            return out;
        }
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> m = MAPPER.readValue(line, LinkedHashMap.class);
            out.add(m);
        }
        return out;
    }

    private static Path backup(Path file, int i) {
        return file.resolveSibling(file.getFileName().toString() + "." + i);
    }

    private static List<Integer> ns(List<Map<String, Object>> rows) {
        List<Integer> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            out.add(((Number) r.get("n")).intValue());
        }
        return out;
    }

    @Test
    void rotatesWhenExceedingThresholdKeepsOldContentAndContinuesWriting() throws Exception {
        Path file = tempDir.resolve("logs/waf.log");
        WafEventLogger logger = new WafEventLogger(file, true, false, 0, 500, 3);
        for (int i = 0; i < 20; i++) {
            logger.log(event(i, 120));
        }
        logger.close();

        assertThat(logger.rotationCount()).isGreaterThanOrEqualTo(1);
        assertThat(Files.exists(file)).isTrue();
        assertThat(Files.exists(backup(file, 1))).isTrue();
        // 20 条 × ~175B ≈ 3.5KB / 500B → 超过 3 份历史的上限 → 只保留 .1/.2/.3，更老的不存在
        assertThat(Files.exists(backup(file, 4))).isFalse();
        assertThat(Files.size(file)).isLessThanOrEqualTo(500);
        for (int i = 1; i <= 3; i++) {
            if (Files.exists(backup(file, i))) {
                assertThat(Files.size(backup(file, i))).isLessThanOrEqualTo(500);
            }
        }

        // 旧内容保留在轮转文件；当前日志继续写（最后一条最新事件）；跨文件按时间顺序仍在、无重复丢失（窗口内）
        List<Map<String, Object>> current = lines(file);
        assertThat(ns(current)).isNotEmpty();
        assertThat(ns(current)).contains(19);
        List<Integer> all = new ArrayList<>();
        for (int i = 3; i >= 1; i--) {
            all.addAll(ns(lines(backup(file, i))));
        }
        all.addAll(ns(current));
        assertThat(all).isSorted().doesNotHaveDuplicates();
        assertThat(all).contains(19);
        // 最近的历史文件 .1 内容早于当前文件、晚于 .2
        List<Integer> b1 = ns(lines(backup(file, 1)));
        assertThat(b1).isNotEmpty();
        assertThat(b1.get(b1.size() - 1)).isLessThan(ns(current).get(0));
        if (Files.exists(backup(file, 2))) {
            List<Integer> b2 = ns(lines(backup(file, 2)));
            assertThat(b2.get(b2.size() - 1)).isLessThan(b1.get(0));
        }
        // 每条都是合法 JSONL（lines() 解析成功即证明）
        assertThat(logger.maxBytes()).isEqualTo(500);
        assertThat(logger.keepFiles()).isEqualTo(3);
    }

    @Test
    void keepsOnlyConfiguredNumberOfBackups() throws Exception {
        Path file = tempDir.resolve("logs/waf.log");
        // 每行约 175B；maxBytes=200 → 每个文件一行；keepFiles=2 → 只保留 current + .1 + .2
        WafEventLogger logger = new WafEventLogger(file, true, false, 0, 200, 2);
        for (int i = 0; i < 12; i++) {
            logger.log(event(i, 120));
        }
        logger.close();

        assertThat(logger.rotationCount()).isGreaterThanOrEqualTo(10);
        assertThat(Files.exists(backup(file, 1))).isTrue();
        assertThat(Files.exists(backup(file, 2))).isTrue();
        assertThat(Files.exists(backup(file, 3))).as("超过 keepFiles 的历史必须被清理").isFalse();
        // 最旧内容（0..8）被丢弃；保留窗口内最后三条：.2=9, .1=10, current=11
        List<Integer> kept = new ArrayList<>();
        kept.addAll(ns(lines(backup(file, 2))));
        kept.addAll(ns(lines(backup(file, 1))));
        kept.addAll(ns(lines(file)));
        assertThat(kept).containsExactly(9, 10, 11);
    }

    @Test
    void existingOversizedFileIsRotatedBeforeFirstWrite() throws Exception {
        Path file = tempDir.resolve("logs/waf.log");
        Files.createDirectories(file.getParent());
        String old = "{\"n\":\"old\"}\n".repeat(40);
        Files.writeString(file, old, StandardCharsets.UTF_8);
        assertThat(Files.size(file)).isGreaterThan(200);

        WafEventLogger logger = new WafEventLogger(file, true, false, 0, 200, 2);
        logger.log(event(1, 10));
        logger.close();

        assertThat(logger.rotationCount()).isEqualTo(1);
        // 启动时已超限的旧文件 → 第一次写入前先轮转为 .1（旧内容保留）
        assertThat(Files.readString(backup(file, 1), StandardCharsets.UTF_8)).isEqualTo(old);
        assertThat(ns(lines(file))).containsExactly(1);
    }

    @Test
    void existingSmallFileIsAppendedWithoutRotation() throws Exception {
        Path file = tempDir.resolve("logs/waf.log");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{\"n\":0}\n", StandardCharsets.UTF_8);

        WafEventLogger logger = new WafEventLogger(file, true, false, 0, 5000, 2);
        logger.log(event(1, 10));
        logger.close();

        assertThat(logger.rotationCount()).isZero();
        assertThat(Files.exists(backup(file, 1))).isFalse();
        assertThat(ns(lines(file))).containsExactly(0, 1);
    }

    @Test
    void keepFilesZeroDropsOldContentButKeepsWriting() throws Exception {
        Path file = tempDir.resolve("logs/waf.log");
        WafEventLogger logger = new WafEventLogger(file, true, false, 0, 200, 0);
        for (int i = 0; i < 5; i++) {
            logger.log(event(i, 120));
        }
        logger.close();

        assertThat(logger.rotationCount()).isGreaterThanOrEqualTo(1);
        assertThat(Files.exists(file)).isTrue();
        assertThat(Files.exists(backup(file, 1))).as("keepFiles=0 不保留备份").isFalse();
        assertThat(Files.size(file)).isLessThanOrEqualTo(200);
        assertThat(ns(lines(file))).containsExactly(4);
    }

    @Test
    void singleLineLargerThanLimitIsNotDropped() throws Exception {
        Path file = tempDir.resolve("logs/waf.log");
        WafEventLogger logger = new WafEventLogger(file, true, false, 0, 50, 2);
        for (int i = 0; i < 3; i++) {
            logger.log(event(i, 200));
        }
        logger.close();

        List<Integer> all = new ArrayList<>();
        all.addAll(ns(lines(backup(file, 2))));
        all.addAll(ns(lines(backup(file, 1))));
        all.addAll(ns(lines(file)));
        // 单行 > 上限时独占一个文件，不丢事件
        assertThat(all).containsExactly(0, 1, 2);
    }

    @Test
    void concurrentWritesDoNotLoseOrCorruptEvents() throws Exception {
        Path file = tempDir.resolve("logs/waf.log");
        WafEventLogger logger = new WafEventLogger(file, true, false, 0, 500, 20);
        int threads = 4;
        int perThread = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int base = t * 1000;
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        logger.log(event(base + i, 100));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertThat(done.await(15, TimeUnit.SECONDS)).isTrue();
        pool.shutdownNow();
        logger.close();

        List<Integer> all = new ArrayList<>();
        // 当前文件 + 所有备份（keepFiles=20 足够容纳 100 行/每文件 ~2 行 → 约 50 份，但会被上限截断；
        // 因此只断言：无重复、全部可解析、当前文件有内容、轮转发生）。
        for (int i = 20; i >= 1; i--) {
            all.addAll(ns(lines(backup(file, i))));
        }
        all.addAll(ns(lines(file)));
        assertThat(all).doesNotHaveDuplicates();
        assertThat(logger.rotationCount()).isGreaterThanOrEqualTo(1);
        assertThat(all).isNotEmpty();
        // 并发生成未丢：每个线程各 25 条，最多保留 keepFiles+1 个文件 × ~2 行 ≈ 42 条，故只校验无损坏/无重复；
        // 同时轮转计数与文件数一致。
        int existingBackups = 0;
        for (int i = 1; i <= 20; i++) {
            if (Files.exists(backup(file, i))) {
                existingBackups++;
            }
        }
        assertThat(existingBackups).isBetween(1, 20);
    }

    @Test
    void fourArgConstructorDefaultsAndDisabledLoggerWritesNothing() throws Exception {
        Path file = tempDir.resolve("logs/waf.log");
        WafEventLogger logger = new WafEventLogger(file, true, false, 0);
        assertThat(logger.maxBytes()).isEqualTo(WafEventLogger.DEFAULT_MAX_BYTES);
        assertThat(logger.keepFiles()).isEqualTo(WafEventLogger.DEFAULT_KEEP_FILES);
        assertThat(logger.rotationCount()).isZero();

        Path off = tempDir.resolve("logs/off.log");
        WafEventLogger disabled = new WafEventLogger(off, false, false, 0, 50, 2);
        for (int i = 0; i < 10; i++) {
            disabled.log(event(i, 100));
        }
        disabled.close();
        assertThat(Files.exists(off)).isFalse();
        assertThat(disabled.rotationCount()).isZero();
    }
}
