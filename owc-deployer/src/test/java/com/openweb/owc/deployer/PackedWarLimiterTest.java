package com.openweb.owc.deployer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 第三轮 C：packed WAR 上限校验单元测试（{@link PackedWarLimiter}）。
 *
 * <p>外层口径对齐 {@link WarExtractor}（每个条目计数、普通文件按解压后大小）；嵌套 jar
 * （{@code WEB-INF/lib/*.jar}）额外把内层条目数与实际解压字节计入同一预算（比 unpack 更严格）。</p>
 */
class PackedWarLimiterTest {

    @TempDir
    Path tempDir;

    private static Path writeZip(Path file, Map<String, byte[]> entries) throws IOException {
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(file))) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return file;
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static Path nestedJar(String name, Map<String, byte[]> entries) throws IOException {
        return writeZip(Path.of(name), entries);
    }

    /** 外层 2 条目（web.xml + 嵌套 jar）；嵌套 jar 内 1 条目 → 共 3 条目。 */
    private Path warWithOneEntryNestedJar(String name) throws IOException {
        Map<String, byte[]> inner = new LinkedHashMap<>();
        inner.put("inner/a.txt", utf8("hello"));
        Path jar = nestedJar(tempDir.resolve("inner-" + name + ".jar").toString(), inner);
        Map<String, byte[]> outer = new LinkedHashMap<>();
        outer.put("WEB-INF/web.xml", utf8("<web-app/>"));
        outer.put("WEB-INF/lib/lib.jar", Files.readAllBytes(jar));
        return writeZip(tempDir.resolve(name), outer);
    }

    @Test
    void acceptsWarWithinOuterAndNestedBudgets() throws Exception {
        Path war = warWithOneEntryNestedJar("ok.war");
        // 2 外层 + 1 内层 = 3 条目；总字节 = web.xml + 嵌套 jar 文件大小 + 内层 5 字节 < 1000。
        assertThatCode(() -> PackedWarLimiter.validate(war, 1000, 3)).doesNotThrowAnyException();
    }

    @Test
    void rejectsTooManyOuterEntriesWithLimitInMessage() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("WEB-INF/web.xml", utf8("<web-app/>"));
        for (int i = 0; i < 5; i++) {
            entries.put("f" + i + ".txt", utf8("v" + i));
        }
        Path war = writeZip(tempDir.resolve("many.war"), entries); // 6 条目

        assertThatThrownBy(() -> PackedWarLimiter.validate(war, 1_000_000, 5))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("WAR rejected: too many entries (> 5")
                .hasMessageContaining("packed WAR");
    }

    @Test
    void rejectsOuterUncompressedSizeOverLimitWithLimitInMessage() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("WEB-INF/web.xml", utf8("<web-app/>"));
        entries.put("big.bin", new byte[100_000]); // 高度可压缩，但 ZipEntry.getSize()=100_000
        Path war = writeZip(tempDir.resolve("big.war"), entries);

        assertThatThrownBy(() -> PackedWarLimiter.validate(war, 8192, 1000))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("WAR rejected: extracted size exceeds limit (8192 bytes")
                .hasMessageContaining("packed WAR");
    }

    @Test
    void nestedJarEntriesCountTowardMaxEntries() throws Exception {
        // 外层仅 2 条目；内层 4 条目 → 共 6；maxEntries=5 时只有把嵌套 jar 内层计入才会失败。
        Map<String, byte[]> inner = new LinkedHashMap<>();
        for (int i = 0; i < 4; i++) {
            inner.put("inner/f" + i + ".txt", utf8("x" + i));
        }
        Path jar = nestedJar(tempDir.resolve("four.jar").toString(), inner);
        Map<String, byte[]> outer = new LinkedHashMap<>();
        outer.put("WEB-INF/web.xml", utf8("<web-app/>"));
        outer.put("WEB-INF/lib/four.jar", Files.readAllBytes(jar));
        Path war = writeZip(tempDir.resolve("nested-many.war"), outer);

        assertThatThrownBy(() -> PackedWarLimiter.validate(war, 1_000_000, 5))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("too many entries (> 5")
                .hasMessageContaining("nested jar WEB-INF/lib/four.jar");

        // 同样的 WAR：maxEntries=6（2+4）恰好通过。
        assertThatCode(() -> PackedWarLimiter.validate(war, 1_000_000, 6)).doesNotThrowAnyException();
    }

    @Test
    void nestedJarActualInflatedBytesCountTowardMaxExtractedBytes() throws Exception {
        // 外层条目（web.xml + 嵌套 jar 自身解压后大小）远小于 8192；内层实际解压 100_000 字节。
        Map<String, byte[]> inner = new LinkedHashMap<>();
        inner.put("inner/zeros.bin", new byte[100_000]);
        Path jar = nestedJar(tempDir.resolve("zeros.jar").toString(), inner);
        Map<String, byte[]> outer = new LinkedHashMap<>();
        outer.put("WEB-INF/web.xml", utf8("<web-app/>"));
        outer.put("WEB-INF/lib/zeros.jar", Files.readAllBytes(jar));
        Path war = writeZip(tempDir.resolve("nested-big.war"), outer);

        assertThatThrownBy(() -> PackedWarLimiter.validate(war, 8192, 1000))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("extracted size exceeds limit (8192 bytes")
                .hasMessageContaining("nested jar WEB-INF/lib/zeros.jar");
    }

    /** 2026-12-26 第三轮审查 B-2 回归：伪造外层条目 ZipEntry.getSize() 为小值不得绕过 maxExtractedBytes。 */
    @Test
    void forgedZipEntrySizeCannotBypassOuterExtractedBytesLimit() throws Exception {
        byte[] payload = new byte[50_000]; // 全 0 → 压缩后很小；实际解压 50_000 字节
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("WEB-INF/web.xml", utf8("<web-app/>"));
        entries.put("WEB-INF/classes/Big.class", payload);
        Path war = writeZip(tempDir.resolve("forged-size.war"), entries);
        forgeUncompressedSize(war, 10L);

        // 前提：ZipEntry.getSize() 已被伪造为 10（旧实现只信该值 → 放行 50_000 字节）
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(war.toFile())) {
            assertThat(zf.getEntry("WEB-INF/classes/Big.class").getSize()).isEqualTo(10L);
            try (java.io.InputStream in = zf.getInputStream(zf.getEntry("WEB-INF/classes/Big.class"))) {
                assertThat(in.readAllBytes().length).isEqualTo(50_000);
            }
        }
        // 新实现实际流式读取计数 → 必须拒绝
        assertThatThrownBy(() -> PackedWarLimiter.validate(war, 1000, 100))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("extracted size exceeds limit (1000 bytes")
                .hasMessageContaining("packed WAR");
        // 上限足够时通过
        assertThatCode(() -> PackedWarLimiter.validate(war, 1_000_000, 100)).doesNotThrowAnyException();
    }

    /** 把 ZIP 本地头（偏移 22）与中央目录头（偏移 24）的 uncompressed size 改成 declared（两者均 4 字节 LE）。 */
    private static void forgeUncompressedSize(Path zip, long declared) throws IOException {
        byte[] b = Files.readAllBytes(zip);
        for (int i = 0; i + 30 < b.length; i++) {
            if (b[i] == 0x50 && b[i + 1] == 0x4b && b[i + 2] == 0x03 && b[i + 3] == 0x04) {
                writeLe32(b, i + 22, declared);
            } else if (b[i] == 0x50 && b[i + 1] == 0x4b && b[i + 2] == 0x01 && b[i + 3] == 0x02) {
                writeLe32(b, i + 24, declared);
            }
        }
        Files.write(zip, b);
    }

    private static void writeLe32(byte[] b, int off, long value) {
        b[off] = (byte) (value & 0xff);
        b[off + 1] = (byte) ((value >>> 8) & 0xff);
        b[off + 2] = (byte) ((value >>> 16) & 0xff);
        b[off + 3] = (byte) ((value >>> 24) & 0xff);
    }

    @Test
    void nonZipFileReportsValidateFailure() throws Exception {
        Path notZip = tempDir.resolve("broken.war");
        Files.writeString(notZip, "not a zip file", StandardCharsets.UTF_8);

        assertThatThrownBy(() -> PackedWarLimiter.validate(notZip, 8192, 1000))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("Failed to validate packed WAR");
    }
}
