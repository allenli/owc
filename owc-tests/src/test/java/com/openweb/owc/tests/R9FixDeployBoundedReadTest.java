package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.classloader.JarScanner;
import com.openweb.owc.jsp.taglib.TldCache;
import com.openweb.owc.jsp.taglib.TldParser;
import com.openweb.owc.jsp.taglib.TldScanner;

/**
 * R9-DEPLOY-02 回归：JarScanner 单条/累计读取预算 + TldScanner 不信任可伪造的 ZipEntry.getSize()，
 * 而是实际流式读取并受上限约束。
 */
class R9FixDeployBoundedReadTest {

    @TempDir
    Path tempDir;

    private static void writeZip(Path file, Map<String, byte[]> entries) throws IOException {
        Files.createDirectories(file.getParent());
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(file))) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
    }

    /** 把 zip 中央目录里某条目的 uncompressed size 字段改成伪造小值（模拟 R9-DEPLOY-02 攻击）。 */
    private static void forgeCentralUncompressedSize(Path jar, String entryName, int forgedSize)
            throws IOException {
        byte[] b = Files.readAllBytes(jar);
        byte[] name = entryName.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i + 46 < b.length; i++) {
            if (b[i] == 0x50 && b[i + 1] == 0x4b && b[i + 2] == 1 && b[i + 3] == 2) {
                int nameLen = (b[i + 28] & 0xFF) | ((b[i + 29] & 0xFF) << 8);
                int extraLen = (b[i + 30] & 0xFF) | ((b[i + 31] & 0xFF) << 8);
                int commentLen = (b[i + 32] & 0xFF) | ((b[i + 33] & 0xFF) << 8);
                if (i + 46 + nameLen <= b.length
                        && Arrays.equals(b, i + 46, i + 46 + nameLen, name, 0, name.length)) {
                    b[i + 24] = (byte) (forgedSize & 0xFF);
                    b[i + 25] = (byte) ((forgedSize >>> 8) & 0xFF);
                    b[i + 26] = (byte) ((forgedSize >>> 16) & 0xFF);
                    b[i + 27] = (byte) ((forgedSize >>> 24) & 0xFF);
                    Files.write(jar, b);
                    return;
                }
                i += 46 + nameLen + extraLen + commentLen - 1;
            }
        }
        throw new IllegalStateException("central directory entry not found: " + entryName);
    }

    @Test
    void tldScannerBoundsActualReadEvenWhenZipEntrySizeIsForgedSmall() throws Exception {
        Path webapp = tempDir.resolve("webapp");
        Path jar = webapp.resolve("WEB-INF").resolve("lib").resolve("forged-tld.jar");
        byte[] hugeTld = new byte[12 * 1024 * 1024];
        Arrays.fill(hugeTld, (byte) 'T');
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("META-INF/r9-forged.tld", hugeTld);
        writeZip(jar, entries);
        forgeCentralUncompressedSize(jar, "META-INF/r9-forged.tld", 128);

        // sanity：ZipFile.getSize() 已是伪造的小值，但实际内容仍是 12MiB
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar.toFile())) {
            assertThat(zf.getEntry("META-INF/r9-forged.tld").getSize()).isEqualTo(128);
        }

        TldCache.clear();
        TldScanner scanner = new TldScanner(new TldParser(2 * 1024 * 1024, 100));
        TldScanner.Result result = scanner.scan(webapp, List.of());
        System.out.println("R9FIX-TLD warnings=" + result.warnings());
        assertThat(result.byUri()).isEmpty();
        assertThat(result.warnings()).anyMatch(w -> w.contains("TLD too large in jar, skipped")
                && w.contains("r9-forged.tld"));
    }

    @Test
    void jarScannerBudgetLimitsSingleEntryCumulativeBytesAndEntryCount() throws Exception {
        Path jar = tempDir.resolve("budget.jar");
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("a.bin", new byte[600_000]);
        entries.put("b.bin", new byte[600_000]);
        writeZip(jar, entries);

        // 单条上限（1024）比实际条目小 → 拒绝
        assertThatThrownBy(() -> JarScanner.readEntry(jar, "a.bin",
                new JarScanner.ReadBudget(10_000_000L, 100, 1024L)))
                .isInstanceOf(JarScanner.LimitExceededException.class)
                .hasMessageContaining("exceeds read limit");

        // 默认单条上限 16MiB 下 600KB 正常；但共享预算累计 1MB 时第二条被拒绝
        JarScanner.ReadBudget cumulative = new JarScanner.ReadBudget(1_000_000L, 100);
        byte[] first = JarScanner.readEntry(jar, "a.bin", cumulative);
        assertThat(first).hasSize(600_000);
        assertThat(cumulative.bytesRead()).isEqualTo(600_000L);
        assertThatThrownBy(() -> JarScanner.readEntry(jar, "b.bin", cumulative))
                .isInstanceOf(JarScanner.LimitExceededException.class)
                .hasMessageContaining("exceeds read limit");
        assertThat(cumulative.bytesRead()).isEqualTo(600_000L);

        // 条目数上限：预算仅允许读 1 个条目 → 第二个条目被拒绝
        JarScanner.ReadBudget entriesBudget = new JarScanner.ReadBudget(10_000_000L, 1);
        assertThat(JarScanner.readEntry(jar, "a.bin", entriesBudget)).hasSize(600_000);
        assertThatThrownBy(() -> JarScanner.readEntry(jar, "b.bin", entriesBudget))
                .isInstanceOf(JarScanner.LimitExceededException.class)
                .hasMessageContaining("entry count exceeds limit");
    }

    @Test
    void jarScannerReadFileUsesSameBudget() throws Exception {
        Path file = tempDir.resolve("big.class");
        Files.write(file, new byte[600_000]);
        assertThat(JarScanner.readFile(file, new JarScanner.ReadBudget(1_000_000L, 100))).hasSize(600_000);
        assertThatThrownBy(() -> JarScanner.readFile(file, new JarScanner.ReadBudget(10_000_000L, 100, 1024L)))
                .isInstanceOf(JarScanner.LimitExceededException.class)
                .hasMessageContaining("exceeds read limit");

        // 多条累计：同一预算读两次 600KB，第二次超 1MB
        JarScanner.ReadBudget budget = new JarScanner.ReadBudget(1_000_000L, 100);
        assertThat(JarScanner.readFile(file, budget)).hasSize(600_000);
        assertThatThrownBy(() -> JarScanner.readFile(file, budget))
                .isInstanceOf(JarScanner.LimitExceededException.class)
                .hasMessageContaining("exceeds read limit");
    }
}
