package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.http.Part;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.servlet.MultipartReader;
import com.openweb.owc.servlet.MultipartSpillTracker;

/**
 * R6 严格审查修复回归（r6-fix-servlet）——S-18：multipart {@code Content-Transfer-Encoding} 对非文件字段
 * 也按解码后大小校验 {@code maxFileSize}（此前仅 {@code filename != null} 才校验，无 filename 的 gzip/base64
 * 表单字段可绕过 maxFileSize/maxRequestSize 放大到全局落盘配额）。
 */
class R6FixServletMultipartTest {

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

    private static byte[] part(String boundary, String name, String cte, byte[] content) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n"
                + "Content-Transfer-Encoding: " + cte + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.write(content);
        out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    private static byte[] body(String boundary, byte[]... parts) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.write(p);
        }
        out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    private List<Part> parse(byte[] body, String boundary, Path location, long maxFileSize) throws Exception {
        MultipartConfigElement cfg = new MultipartConfigElement(location.toString(), maxFileSize, -1, 1024);
        return MultipartReader.parse(new ByteArrayInputStream(body), "multipart/form-data; boundary=" + boundary,
                cfg, location.toString(), body.length, null);
    }

    private static List<Path> spillFiles(Path dir) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().startsWith("owc_mp_")).toList();
        }
    }

    @Test
    void nonFileGzipFieldOverMaxFileSizeIsRejected() throws Exception {
        String boundary = "----owcR6GzipField";
        Path location = tempDir.resolve("gzip-field");
        byte[] decoded = new byte[200_000]; // 约 200KB 的零字节 → gzip 后仅数百字节
        byte[] gz = gzip(decoded);
        byte[] raw = body(boundary, part(boundary, "field", "gzip", gz));
        assertThat(raw.length).as("compressed wire size is tiny").isLessThan(2048);

        assertThatThrownBy(() -> parse(raw, boundary, location, 1024))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exceeds maxFileSize 1024");
        assertThat(spillFiles(location)).as("S-18: failed gzip field leaves no spill temp files").isEmpty();
        assertThat(MultipartSpillTracker.inUseBytes()).as("S-18: global spill quota released").isZero();

        // 控制：未超 maxFileSize 的非文件 gzip 字段仍正常解析
        byte[] small = "field-value".getBytes(StandardCharsets.UTF_8);
        byte[] okBody = body(boundary, part(boundary, "field", "gzip", gzip(small)));
        List<Part> parts = parse(okBody, boundary, tempDir.resolve("gzip-ok"), 1024);
        assertThat(parts).hasSize(1);
        assertThat(parts.get(0).getSize()).isEqualTo(small.length);
        assertThat(parts.get(0).getInputStream().readAllBytes()).isEqualTo(small);
        parts.get(0).delete();
    }

    @Test
    void nonFileBase64FieldOverMaxFileSizeIsRejected() throws Exception {
        String boundary = "----owcR6Base64Field";
        Path location = tempDir.resolve("b64-field");
        byte[] decoded = new byte[4096];
        for (int i = 0; i < decoded.length; i++) {
            decoded[i] = (byte) ('a' + (i % 26));
        }
        byte[] encoded = Base64.getEncoder().encode(decoded);
        byte[] raw = body(boundary, part(boundary, "field", "base64", encoded));
        assertThatThrownBy(() -> parse(raw, boundary, location, 1024))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exceeds maxFileSize 1024");
        assertThat(spillFiles(location)).isEmpty();
        assertThat(MultipartSpillTracker.inUseBytes()).isZero();
    }
}
