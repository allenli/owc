package com.openweb.owc.container;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * D8 {@code accessLog.rotateSizeMb} / {@code keepFiles}：AccessLogValve opt-in 按大小轮转。
 * 覆盖：默认关闭（旧 2 参构造 / rotateSizeMb<=0）不产生历史文件、小阈值触发轮转与历史份数上限、
 * 公开 4 参构造以 MiB 为单位、写入前精确边界、单行超限不丢、keepFiles=0 只留当前、已有超限文件
 * 首次写入前轮转、轮转失败/写失败不阻断、并发写入不丢不损坏、旧构造/访问器回归。
 */
class AccessLogRotationTest {

    @TempDir
    Path tempDir;

    private static final int NL_BYTES = System.lineSeparator().getBytes(StandardCharsets.UTF_8).length;

    private static Path backup(Path file, int i) {
        return file.resolveSibling(file.getFileName().toString() + "." + i);
    }

    private static List<String> lines(Path file) throws IOException {
        if (!Files.exists(file)) {
            return List.of();
        }
        return Files.readAllLines(file, StandardCharsets.UTF_8);
    }

    /** 按时间顺序拼接历史（最旧 .keepFiles → .1）与当前文件。 */
    private static List<String> allLines(Path file, int keepFiles) throws IOException {
        List<String> out = new ArrayList<>();
        for (int i = keepFiles; i >= 1; i--) {
            out.addAll(lines(backup(file, i)));
        }
        out.addAll(lines(file));
        return out;
    }

    private static int lineBytes(String line) {
        return line.getBytes(StandardCharsets.UTF_8).length + NL_BYTES;
    }

    @Test
    void defaultAndDisabledRotationNeverCreatesBackupAndKeepsAppending() throws Exception {
        Path file = tempDir.resolve("logs/access.log");
        AccessLogValve legacy = new AccessLogValve(file, "combined");
        assertThat(legacy.logFile()).isEqualTo(file);
        assertThat(legacy.template()).isEqualTo(AccessLogValve.COMBINED);
        assertThat(legacy.isEnabled()).isTrue();
        assertThat(legacy.rotateBytes()).as("旧 2 参构造等价 rotateSizeMb=0").isZero();
        assertThat(legacy.keepFiles()).isEqualTo(AccessLogValve.DEFAULT_KEEP_FILES);
        for (int i = 0; i < 40; i++) {
            legacy.append("legacy-" + i + "-" + "x".repeat(64));
        }
        legacy.close();

        assertThat(Files.exists(backup(file, 1))).as("默认关闭轮转不得产生 .1").isFalse();
        assertThat(lines(file)).hasSize(40);

        // rotateSizeMb<=0 显式关闭：继续追加到同一文件，不产生 .1
        AccessLogValve off = new AccessLogValve(file, "clf", 0, 2);
        assertThat(off.template()).isEqualTo(AccessLogValve.CLF);
        assertThat(off.rotateBytes()).isZero();
        assertThat(off.keepFiles()).isEqualTo(2);
        for (int i = 0; i < 10; i++) {
            off.append("off-" + i + "-" + "x".repeat(64));
        }
        off.close();
        AccessLogValve negative = new AccessLogValve(file, "combined", -3, 2);
        assertThat(negative.rotateBytes()).as("负阈值视为关闭").isZero();
        negative.append("negative");
        negative.close();

        assertThat(Files.exists(backup(file, 1))).isFalse();
        List<String> all = lines(file);
        assertThat(all).hasSize(51);
        assertThat(all.get(0)).startsWith("legacy-0-");
        assertThat(all.get(49)).startsWith("off-9-");
        assertThat(all.get(50)).isEqualTo("negative");
    }

    @Test
    void rotatesAtSmallByteThresholdAndRetainsAtMostKeepFiles() throws Exception {
        Path file = tempDir.resolve("logs/access.log");
        AccessLogValve valve = AccessLogValve.withRotateBytes(file, "combined", 1048L, 2);
        assertThat(valve.rotateBytes()).isEqualTo(1048L);
        assertThat(valve.keepFiles()).isEqualTo(2);

        List<String> sent = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            String line = String.format("line-%03d-%s", i, "x".repeat(48));
            sent.add(line);
            valve.append(line);
        }
        valve.close();

        assertThat(Files.exists(file)).isTrue();
        assertThat(Files.exists(backup(file, 1))).isTrue();
        assertThat(Files.exists(backup(file, 2))).isTrue();
        assertThat(Files.exists(backup(file, 3))).as("超过 keepFiles 的历史必须被清理").isFalse();
        assertThat(valve.rotationCount()).isGreaterThanOrEqualTo(3);
        for (Path f : List.of(file, backup(file, 1), backup(file, 2))) {
            assertThat(Files.size(f)).as(f.getFileName().toString()).isLessThanOrEqualTo(1048L);
        }

        // 保留窗口内内容按时间顺序连续且不丢、不重复，最新一条在当前文件末尾。
        List<String> kept = allLines(file, 2);
        assertThat(kept).hasSizeLessThan(sent.size());
        assertThat(kept).doesNotHaveDuplicates();
        assertThat(kept).containsExactlyElementsOf(sent.subList(sent.size() - kept.size(), sent.size()));
        assertThat(lines(file)).isNotEmpty();
        assertThat(lines(file).get(lines(file).size() - 1)).isEqualTo(sent.get(sent.size() - 1));
        // .1 早于当前文件
        assertThat(lines(backup(file, 1)).get(lines(backup(file, 1)).size() - 1))
                .isEqualTo(sent.get(sent.size() - lines(file).size() - 1));
    }

    @Test
    void publicFourArgConstructorUsesMiBThreshold() throws Exception {
        Path file = tempDir.resolve("logs/access.log");
        AccessLogValve valve = new AccessLogValve(file, "clf", 1, 2);
        assertThat(valve.rotateBytes()).as("1 MiB = 1024*1024 字节").isEqualTo(1024L * 1024L);
        assertThat(valve.keepFiles()).isEqualTo(2);

        String a = "A".repeat(700_000);
        String b = "B".repeat(700_000);
        String c = "C".repeat(700_000);
        valve.append(a);
        assertThat(Files.exists(backup(file, 1))).as("未超过 1 MiB 不轮转").isFalse();
        valve.append(b);
        valve.append(c);
        valve.close();

        assertThat(valve.rotationCount()).isEqualTo(2);
        assertThat(Files.exists(backup(file, 3))).isFalse();
        assertThat(lines(backup(file, 2))).containsExactly(a);
        assertThat(lines(backup(file, 1))).containsExactly(b);
        assertThat(lines(file)).containsExactly(c);
    }

    @Test
    void rotatesOnlyWhenCurrentPlusLineExceedsThreshold() throws Exception {
        Path file = tempDir.resolve("boundary/access.log");
        String l1 = "a".repeat(99);
        String l2 = "b".repeat(99);
        String l3 = "c".repeat(99);
        long threshold = lineBytes(l1);
        AccessLogValve valve = AccessLogValve.withRotateBytes(file, "combined", threshold, 3);

        valve.append(l1);
        assertThat(Files.exists(backup(file, 1))).as("恰好等于阈值不轮转").isFalse();
        assertThat(Files.size(file)).isEqualTo(threshold);

        valve.append(l2);
        assertThat(valve.rotationCount()).isEqualTo(1);
        assertThat(lines(backup(file, 1))).containsExactly(l1);
        assertThat(lines(file)).containsExactly(l2);
        assertThat(Files.size(backup(file, 1))).isEqualTo(threshold);
        assertThat(Files.size(file)).isEqualTo(threshold);

        valve.append(l3);
        valve.close();
        assertThat(valve.rotationCount()).isEqualTo(2);
        assertThat(lines(backup(file, 2))).containsExactly(l1);
        assertThat(lines(backup(file, 1))).containsExactly(l2);
        assertThat(lines(file)).containsExactly(l3);
        assertThat(Files.exists(backup(file, 3))).isFalse();
    }

    @Test
    void oversizedSingleLineIsWrittenAndNotLost() throws Exception {
        Path file = tempDir.resolve("oversized/access.log");
        AccessLogValve valve = AccessLogValve.withRotateBytes(file, "combined", 100L, 5);
        String first = "first";
        String big = "B".repeat(500);
        String last = "last";

        valve.append(first);
        valve.append(big);
        valve.append(last);
        valve.close();

        // first → 写入；big 超阈值先轮转（first → .1）后完整写入；last 再轮转（big → .1，first → .2）。
        assertThat(valve.rotationCount()).isEqualTo(2);
        assertThat(lines(backup(file, 2))).containsExactly(first);
        assertThat(lines(backup(file, 1))).containsExactly(big);
        assertThat(Files.size(backup(file, 1))).isGreaterThan(100L);
        assertThat(lines(file)).containsExactly(last);
        assertThat(allLines(file, 5)).as("超长单行不丢").containsExactly(first, big, last);
    }

    @Test
    void oversizedFirstLineStaysInCurrentThenRotatesOnNextWrite() throws Exception {
        Path file = tempDir.resolve("oversized-first/access.log");
        AccessLogValve valve = AccessLogValve.withRotateBytes(file, "combined", 100L, 5);
        String big = "B".repeat(500);
        valve.append(big);
        assertThat(valve.rotationCount()).as("空文件不轮转，避免死循环").isZero();
        assertThat(Files.exists(backup(file, 1))).isFalse();
        assertThat(lines(file)).containsExactly(big);

        valve.append("next");
        valve.close();
        assertThat(valve.rotationCount()).isEqualTo(1);
        assertThat(lines(backup(file, 1))).containsExactly(big);
        assertThat(lines(file)).containsExactly("next");

        // 连续写入超长行：每行独占一个文件，轮转有界、不丢日志。
        Path file2 = tempDir.resolve("oversized-loop/access.log");
        AccessLogValve loop = AccessLogValve.withRotateBytes(file2, "combined", 100L, 3);
        for (int i = 0; i < 10; i++) {
            loop.append("L" + i + "-" + "Q".repeat(300));
        }
        loop.close();
        assertThat(loop.rotationCount()).isEqualTo(9);
        assertThat(Files.exists(backup(file2, 4))).isFalse();
        List<String> kept = allLines(file2, 3);
        assertThat(kept).hasSize(4);
        assertThat(kept.get(kept.size() - 1)).startsWith("L9-");
    }

    @Test
    void keepFilesZeroDropsOldContentButKeepsWriting() throws Exception {
        Path file = tempDir.resolve("keep-zero/access.log");
        AccessLogValve valve = AccessLogValve.withRotateBytes(file, "combined", 80L, 0);
        assertThat(valve.keepFiles()).isZero();
        List<String> sent = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String line = String.format("k%d-%s", i, "y".repeat(44));
            sent.add(line);
            valve.append(line);
        }
        valve.close();

        assertThat(valve.rotationCount()).isGreaterThanOrEqualTo(1);
        assertThat(Files.exists(backup(file, 1))).as("keepFiles=0 不保留备份").isFalse();
        assertThat(lines(file)).isNotEmpty();
        assertThat(lines(file).get(lines(file).size() - 1)).isEqualTo(sent.get(sent.size() - 1));
        assertThat(allLines(file, 0)).containsExactlyElementsOf(lines(file));
    }

    @Test
    void existingOversizedFileIsRotatedBeforeFirstWrite() throws Exception {
        Path file = tempDir.resolve("existing/access.log");
        Files.createDirectories(file.getParent());
        String old = "OLD-".repeat(40);
        Files.writeString(file, old + System.lineSeparator(), StandardCharsets.UTF_8);
        assertThat(Files.size(file)).isGreaterThan(100L);

        AccessLogValve valve = AccessLogValve.withRotateBytes(file, "combined", 100L, 3);
        valve.append("new");
        valve.close();

        assertThat(valve.rotationCount()).isEqualTo(1);
        assertThat(lines(backup(file, 1))).containsExactly(old);
        assertThat(lines(file)).containsExactly("new");
    }

    @Test
    void rotationFailureWarnsAndKeepsAppendingCurrentFile() throws Exception {
        Path file = tempDir.resolve("rot-fail/access.log");
        AccessLogValve valve = AccessLogValve.withRotateBytes(file, "combined", 20L, 1);
        // 让 .1 成为非空目录 → 轮转删除/移动 .1 时抛 IOException。
        Path blocked = backup(file, 1);
        Files.createDirectories(blocked);
        Files.writeString(blocked.resolve("keep.txt"), "x", StandardCharsets.UTF_8);

        String l1 = "a".repeat(15);
        String l2 = "b".repeat(15);
        String l3 = "c".repeat(15);
        valve.append(l1);
        assertThatCode(() -> valve.append(l2)).doesNotThrowAnyException();
        assertThatCode(() -> valve.append(l3)).doesNotThrowAnyException();
        valve.close();

        assertThat(valve.rotationCount()).isZero();
        assertThat(Files.isDirectory(blocked)).isTrue();
        assertThat(lines(file)).as("轮转失败后继续追加当前文件，日志不丢").containsExactly(l1, l2, l3);
    }

    @Test
    void writeFailureNeverThrows() throws Exception {
        Path file = tempDir.resolve("write-fail/access.log");
        Files.createDirectories(file); // 目标为目录 → 打开写入器失败
        AccessLogValve valve = AccessLogValve.withRotateBytes(file, "combined", 10L, 2);
        assertThatCode(() -> valve.append("never-block-request")).doesNotThrowAnyException();
        assertThatCode(valve::close).doesNotThrowAnyException();
        assertThat(Files.exists(backup(file, 1))).isFalse();
    }

    @Test
    void concurrentAppendsRotateWithoutLosingOrCorruptingLines() throws Exception {
        Path file = tempDir.resolve("concurrent/access.log");
        int threads = 8;
        int perThread = 100;
        int keepFiles = 500;
        AccessLogValve valve = AccessLogValve.withRotateBytes(file, "combined", 1048L, keepFiles);
        int before = lines(file).size();
        assertThat(before).isZero();

        Set<String> expected = new HashSet<>();
        for (int t = 0; t < threads; t++) {
            for (int i = 0; i < perThread; i++) {
                expected.add("t" + t + "-" + i + "-" + "z".repeat(30));
            }
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                    for (int i = 0; i < perThread; i++) {
                        valve.append("t" + tid + "-" + i + "-" + "z".repeat(30));
                    }
                    return null;
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
            valve.close();
        }

        long rotations = valve.rotationCount();
        assertThat(rotations).as("并发写入应触发轮转").isBetween(1L, (long) keepFiles);
        for (int i = 1; i <= rotations; i++) {
            assertThat(Files.exists(backup(file, i))).as("连续历史 ." + i).isTrue();
        }
        assertThat(Files.exists(backup(file, (int) rotations + 1))).isFalse();
        assertThat(Files.exists(backup(file, keepFiles + 1))).isFalse();

        List<String> all = allLines(file, keepFiles);
        assertThat(all).as("并发写入不丢行").hasSize(threads * perThread);
        assertThat(new HashSet<>(all)).as("并发写入不丢不重复").isEqualTo(expected);
        assertThat(all).allSatisfy(line -> assertThat(line).matches("t\\d+-\\d+-z{30}"));
    }

    @Test
    void legacyConstructorAndAccessorsRemainCompatible() throws Exception {
        Path file = tempDir.resolve("legacy/access.log");
        AccessLogValve legacy = new AccessLogValve(file, "clf");
        assertThat(legacy.template()).isEqualTo(AccessLogValve.CLF);
        assertThat(legacy.logFile()).isEqualTo(file);
        assertThat(legacy.isEnabled()).isTrue();
        assertThat(legacy.rotateBytes()).isZero();
        assertThat(legacy.keepFiles()).isEqualTo(5);
        assertThat(legacy.rotationCount()).isZero();

        assertThat(new AccessLogValve(file, null).template()).isEqualTo(AccessLogValve.COMBINED);
        assertThat(new AccessLogValve(file, "  ").template()).isEqualTo(AccessLogValve.COMBINED);
        assertThat(new AccessLogValve(file, " common ").template()).isEqualTo(AccessLogValve.CLF);
        assertThat(new AccessLogValve(file, "%h %U").template()).isEqualTo("%h %U");
        assertThat(new AccessLogValve(null, "clf").isEnabled()).isFalse();

        // keepFiles 规范化：负数回落默认 5、0 允许（只留当前）、超过上限截断到 1000。
        assertThat(new AccessLogValve(file, "clf", 1, -1).keepFiles()).isEqualTo(5);
        assertThat(new AccessLogValve(file, "clf", 1, 0).keepFiles()).isZero();
        assertThat(new AccessLogValve(file, "clf", 1, 5000).keepFiles())
                .isEqualTo(AccessLogValve.MAX_KEEP_FILES);

        // 关闭后重新打开仍追加到原文件（不产生 .1）。
        legacy.append("one");
        legacy.close();
        legacy.append("two");
        legacy.close();
        assertThat(lines(file)).containsExactly("one", "two");
        assertThat(Files.exists(backup(file, 1))).isFalse();
    }
}
