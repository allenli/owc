package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Part;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.servlet.MultipartReader;
import com.openweb.owc.servlet.MultipartSpillTracker;

/**
 * {@code Content-Transfer-Encoding: x-gzip} / {@code gzip} 测试（2026-12-26 第四轮，OWC-DESIGN-012）。
 *
 * <p>覆盖：x-gzip/gzip/大小写别名；内存（threshold=1024）与落盘（threshold=0）两路径一致；二进制内容；
 * 畸形 gzip → {@code ServletException} 且不留临时文件；解码后大小参与 {@code maxFileSize} 校验（防压缩炸弹）；
 * 全局落盘配额归还。</p>
 */
class MultipartCteGzipTest {

    @TempDir
    Path tempDir;

    @BeforeEach
    void resetTracker() {
        MultipartSpillTracker.resetForTests();
    }

    @AfterEach
    void cleanTracker() {
        MultipartSpillTracker.resetForTests();
    }

    private static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(data);
        }
        return out.toByteArray();
    }

    private static byte[] part(String boundary, String name, String filename, String cte, byte[] content)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\""
                + (filename == null ? "" : "; filename=\"" + filename + "\"") + "\r\n"
                + (filename == null ? "" : "Content-Type: application/octet-stream\r\n")
                + "Content-Transfer-Encoding: " + cte + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.write(content);
        out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    private static byte[] multipartBody(String boundary, byte[]... parts) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.write(p);
        }
        out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    private static List<Path> spillFiles(Path dir) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().startsWith("owc_mp_")).sorted().toList();
        }
    }

    private static byte[] bytesOf(Part p) throws IOException {
        try (InputStream in = p.getInputStream()) {
            return in.readAllBytes();
        }
    }

    private List<Part> parse(byte[] body, String boundary, Path location, long maxFileSize, int threshold)
            throws Exception {
        MultipartConfigElement cfg = new MultipartConfigElement(location.toString(), maxFileSize, -1, threshold);
        return MultipartReader.parse(new ByteArrayInputStream(body), "multipart/form-data; boundary=" + boundary,
                cfg, location.toString(), body.length, null);
    }

    @Test
    void xGzipAndGzipDecodeInMemoryAndSpillPaths() throws Exception {
        String boundary = "----owcGzip";
        byte[] text = "gzip-decoded-content-0123456789\r\nline two: spaces & symbols ~!@#$%^&*()_+[]{}"
                .getBytes(StandardCharsets.ISO_8859_1);
        byte[] binary = new byte[512 + 37];
        for (int i = 0; i < binary.length; i++) {
            binary[i] = (byte) ((i * 53 + 7) & 0xFF);
        }
        byte[] body = multipartBody(boundary,
                part(boundary, "text", "text.txt", "x-gzip", gzip(text)),
                part(boundary, "bin", "bin.dat", "GZIP", gzip(binary)),
                part(boundary, "alias", "alias.txt", "  X-Gzip  ", gzip(text)),
                part(boundary, "field", null, "gzip", gzip("field-value".getBytes(StandardCharsets.UTF_8))));

        byte[][] expected = {text, binary, text, "field-value".getBytes(StandardCharsets.UTF_8)};
        for (int threshold : new int[] {0, 1024}) {
            Path location = tempDir.resolve("gzip-" + threshold);
            List<Part> parts = parse(body, boundary, location, -1, threshold);
            assertThat(parts).hasSize(expected.length);
            for (int i = 0; i < expected.length; i++) {
                Part p = parts.get(i);
                assertThat(p.getSize()).as("part %d size", i).isEqualTo(expected[i].length);
                assertThat(bytesOf(p)).as("part %d content", i).isEqualTo(expected[i]);
            }
            for (Part p : parts) {
                p.delete();
            }
            assertThat(spillFiles(location)).isEmpty();
        }
        assertThat(MultipartSpillTracker.inUseBytes()).isZero();
    }

    @Test
    void malformedGzipRejectedAndLeavesNoTempFiles() throws Exception {
        String boundary = "----owcGzipBad";
        Path location = tempDir.resolve("bad");
        byte[] body = multipartBody(boundary,
                part(boundary, "f", "bad.bin", "x-gzip", "this-is-not-gzip".getBytes(StandardCharsets.ISO_8859_1)));
        assertThatThrownBy(() -> parse(body, boundary, location, -1, 1024))
                .isInstanceOf(ServletException.class)
                .hasMessageContaining("Content-Transfer-Encoding");
        assertThat(spillFiles(location)).isEmpty();
        assertThat(MultipartSpillTracker.inUseBytes()).isZero();
    }

    @Test
    void decodedSizeIsCheckedAgainstMaxFileSizeAndQuotaReleased() throws Exception {
        String boundary = "----owcGzipBomb";
        Path location = tempDir.resolve("bomb");
        byte[] content = new byte[4096];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) ('a' + (i % 26));
        }
        byte[] gz = gzip(content);
        assertThat(gz.length).isLessThan(content.length);
        byte[] body = multipartBody(boundary, part(boundary, "f", "big.bin", "x-gzip", gz));
        assertThatThrownBy(() -> parse(body, boundary, location, content.length - 1, 1024))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exceeds maxFileSize " + (content.length - 1));
        assertThat(spillFiles(location)).as("maxFileSize 失败后清理临时文件").isEmpty();
        assertThat(MultipartSpillTracker.inUseBytes()).as("失败后归还全局配额").isZero();
        // 恰好等于上限 → 放行
        List<Part> ok = parse(body, boundary, tempDir.resolve("ok"), content.length, 2048);
        assertThat(bytesOf(ok.get(0))).isEqualTo(content);
        ok.get(0).delete();
    }
}
