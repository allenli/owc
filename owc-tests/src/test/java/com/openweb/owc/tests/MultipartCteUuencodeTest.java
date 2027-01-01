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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.stream.Stream;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Part;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.servlet.MultipartReader;
import com.openweb.owc.servlet.MultipartSettings;
import com.openweb.owc.servlet.MultipartSpillTracker;

/**
 * {@code Content-Transfer-Encoding: x-uuencode}（别名 {@code x-uue} / {@code uuencode}）测试（OWC-DESIGN-012 §8.6，第三轮收尾）。
 *
 * <p>覆盖：三种别名 + 大小写/空白不敏感；begin/end 头尾（可缺省、可带 epilogue）；CRLF/LF；` ` / `` ` `` 零值；
 * 1/2/3/45/63 行长与二进制内容；空文件与空原始内容；内存（threshold=1024）与落盘（threshold=0）两路径一致；
 * 逐字节 / 3-1-5-2 小 chunk 流式喂入跨块一致；解码后大小参与 maxFileSize；单请求 / 全局落盘配额；
 * 畸形内容 → {@code ServletException} 且不留临时文件；未知 / 7bit / 8bit / binary 透传与 base64 / QP 回归。</p>
 */
class MultipartCteUuencodeTest {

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

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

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

    /** 分块输入流：按 pattern 循环决定每次 read(byte[]) 至多返回的字节数（验证跨块解析）。 */
    private static final class ChunkedSource extends InputStream {
        private final byte[] data;
        private final int[] pattern;
        private int pos;
        private int step;
        int readCalls;
        int maxRequested;

        ChunkedSource(byte[] data, int... pattern) {
            this.data = data;
            this.pattern = pattern;
        }

        @Override
        public int read() {
            readCalls++;
            maxRequested = Math.max(maxRequested, 1);
            return pos < data.length ? data[pos++] & 0xFF : -1;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            readCalls++;
            maxRequested = Math.max(maxRequested, len);
            if (pos >= data.length) {
                return -1;
            }
            int n = Math.min(Math.min(len, pattern[step++ % pattern.length]), data.length - pos);
            System.arraycopy(data, pos, b, off, n);
            pos += n;
            return n;
        }
    }

    /**
     * 测试用 uuencode 编码器（仅用于生成样本）。
     *
     * @param lineLen 每行原始字节数（1..63）；长度字符 = 0x20 + len
     * @param zero    6-bit 零值使用的字符：空格或反引号（两种都合法）
     */
    private static byte[] uuEncode(byte[] data, String name, String eol, char zero, int lineLen,
                                   boolean begin, boolean end) {
        StringBuilder sb = new StringBuilder();
        if (begin) {
            sb.append("begin 644 ").append(name).append(eol);
        }
        for (int off = 0; off < data.length; off += lineLen) {
            int len = Math.min(lineLen, data.length - off);
            sb.append((char) (0x20 + len));
            for (int i = 0; i < len; i += 3) {
                int b0 = data[off + i] & 0xFF;
                int b1 = i + 1 < len ? data[off + i + 1] & 0xFF : 0;
                int b2 = i + 2 < len ? data[off + i + 2] & 0xFF : 0;
                int[] v = {b0 >> 2, ((b0 & 0x03) << 4) | (b1 >> 4),
                        ((b1 & 0x0F) << 2) | (b2 >> 6), b2 & 0x3F};
                for (int x : v) {
                    sb.append(x == 0 ? zero : (char) (0x20 + x));
                }
            }
            sb.append(eol);
        }
        sb.append(zero).append(eol); // 零长度行（真实 uuencode 在 end 前也有）
        if (end) {
            sb.append("end").append(eol);
        }
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] part(String boundary, String name, String filename, String cte, byte[] content)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String disposition = "Content-Disposition: form-data; name=\"" + name + "\""
                + (filename == null ? "" : "; filename=\"" + filename + "\"");
        out.write(("--" + boundary + "\r\n" + disposition + "\r\n"
                + (filename == null ? "" : "Content-Type: application/octet-stream\r\n")
                + (cte == null ? "" : "Content-Transfer-Encoding: " + cte + "\r\n")
                + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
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

    private List<Part> parse(byte[] body, String boundary, Path location, long maxFileSize, int threshold)
            throws Exception {
        MultipartConfigElement cfg = new MultipartConfigElement(location.toString(), maxFileSize, -1, threshold);
        return MultipartReader.parse(new ByteArrayInputStream(body), "multipart/form-data; boundary=" + boundary,
                cfg, location.toString(), body.length, null);
    }

    // ------------------------------------------------------------------
    // 1) 别名 / begin-end / 换行 / 零值 / 空文件（内存 + 落盘）
    // ------------------------------------------------------------------

    @Test
    void uuencodeAliasesAndFormatsDecodeInMemoryAndSpillPaths() throws Exception {
        String boundary = "----owcUuAlias";
        byte[] text = "uuencode-decoded-content-0123456789\r\nline two: spaces & symbols ~!@#$%^&*()_+[]{}"
                .getBytes(StandardCharsets.ISO_8859_1);
        byte[] binary = new byte[256 + 37];
        for (int i = 0; i < binary.length; i++) {
            binary[i] = (byte) ((i * 37 + 11) & 0xFF);
        }
        byte[] aliasRaw = "alias-uuencode-no-begin-end-0123456789".getBytes(StandardCharsets.ISO_8859_1);
        byte[] mixedRaw = "mixed-case-cte-with-epilogue".getBytes(StandardCharsets.ISO_8859_1);
        byte[] noEndRaw = "begin-but-no-end-line-0123456789".getBytes(StandardCharsets.ISO_8859_1);
        byte[] empty = new byte[0];

        byte[] encText = uuEncode(text, "text.txt", "\r\n", ' ', 45, true, true);
        byte[] encBinary = uuEncode(binary, "bin.dat", "\n", '`', 63, true, true);
        byte[] encAlias = uuEncode(aliasRaw, "alias.txt", "\r\n", ' ', 45, false, false);
        byte[] encMixed = concat(uuEncode(mixedRaw, "mixed.txt", "\n", ' ', 45, true, true),
                "epilogue junk after end -- ignored :)\n".getBytes(StandardCharsets.ISO_8859_1));
        byte[] encNoEnd = uuEncode(noEndRaw, "noend.txt", "\r\n", ' ', 45, true, false);
        byte[] encEmpty = uuEncode(empty, "empty.bin", "\r\n", ' ', 45, true, true);

        byte[] body = multipartBody(boundary,
                part(boundary, "text", "text.txt", "x-uuencode", encText),
                part(boundary, "bin", "bin.dat", "x-uue", encBinary),
                part(boundary, "alias", "alias.txt", "UUENCODE", encAlias),
                part(boundary, "mixed", "mixed.txt", "  X-UUEncode  ", encMixed),
                part(boundary, "noEnd", "noend.txt", "x-uuencode", encNoEnd),
                part(boundary, "empty", "empty.bin", "x-uuencode", encEmpty),
                part(boundary, "rawEmpty", "rawempty.bin", "x-uuencode", new byte[0]));

        byte[][] expected = {text, binary, aliasRaw, mixedRaw, noEndRaw, empty, empty};
        for (int threshold : new int[] {0, 1024}) {
            Path location = tempDir.resolve("aliases-" + threshold);
            List<Part> parts = parse(body, boundary, location, -1, threshold);
            assertThat(parts).hasSize(expected.length);
            for (int i = 0; i < expected.length; i++) {
                Part p = parts.get(i);
                assertThat(p.getSize()).as("part %d size", i).isEqualTo(expected[i].length);
                assertThat(bytesOf(p)).as("part %d content", i).isEqualTo(expected[i]);
            }
            if (threshold == 0) {
                assertThat(spillFiles(location)).as("threshold=0：非空解码结果落盘（空 part 不落盘）").hasSize(5);
            } else {
                assertThat(spillFiles(location)).as("threshold=1024：解码结果驻留内存").isEmpty();
            }
            for (Part p : parts) {
                p.delete();
            }
            assertThat(spillFiles(location)).isEmpty();
        }
    }

    private static byte[] concat(byte[] a, byte[] b) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(a);
        out.write(b);
        return out.toByteArray();
    }

    // ------------------------------------------------------------------
    // 2) 行长 1/2/3/45/63 + 空格/反引号零值 + 二进制
    // ------------------------------------------------------------------

    @Test
    void uuencodeLineLengthVariantsAndBacktickZeroDecode() throws Exception {
        byte[] payload = new byte[130];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 7 + 3);
        }
        payload[0] = 0;
        payload[1] = 0;
        payload[2] = (byte) 0xFF;
        payload[127] = 0;

        for (int lineLen : new int[] {1, 2, 3, 45, 63}) {
            for (char zero : new char[] {' ', '`'}) {
                String boundary = "----owcUuLen" + lineLen + (zero == ' ' ? 's' : 'b');
                byte[] enc = uuEncode(payload, "p.bin", lineLen % 2 == 0 ? "\r\n" : "\n", zero, lineLen,
                        true, true);
                byte[] body = multipartBody(boundary, part(boundary, "f", "p.bin", "x-uuencode", enc));
                for (int threshold : new int[] {0, 1024}) {
                    Path location = tempDir.resolve("len-" + lineLen + "-" + (int) zero + "-" + threshold);
                    List<Part> parts = parse(body, boundary, location, -1, threshold);
                    assertThat(parts).as("lineLen=%d zero='%c' threshold=%d", lineLen, zero, threshold).hasSize(1);
                    assertThat(parts.get(0).getSize()).isEqualTo(payload.length);
                    assertThat(bytesOf(parts.get(0))).isEqualTo(payload);
                    parts.get(0).delete();
                    assertThat(spillFiles(location)).isEmpty();
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 3) 小 chunk 逐字节 / 3-1-5-2 跨块流式喂入（内存 + 落盘）
    // ------------------------------------------------------------------

    @Test
    void uuencodeDecodesAcrossTinyChunkedInput() throws Exception {
        String boundary = "----owcUuChunk";
        String title = "uu-title";
        byte[] text = "tiny-chunk-uuencode-decoded-content-0123456789".getBytes(StandardCharsets.ISO_8859_1);
        byte[] binary = new byte[300];
        for (int i = 0; i < binary.length; i++) {
            binary[i] = (byte) ((i * 29 + 5) & 0xFF);
        }
        byte[] body = multipartBody(boundary,
                part(boundary, "title", null, null, title.getBytes(StandardCharsets.ISO_8859_1)),
                part(boundary, "text", "t.txt", "x-uuencode",
                        uuEncode(text, "t.txt", "\r\n", ' ', 45, true, true)),
                part(boundary, "bin", "b.bin", "X-UUE",
                        uuEncode(binary, "b.bin", "\n", '`', 63, true, true)));

        int[][] patterns = {{1}, {3, 1, 5, 2}, {7, 2}};
        for (int p = 0; p < patterns.length; p++) {
            for (int threshold : new int[] {0, 1024}) {
                Path location = tempDir.resolve("chunk-" + p + "-" + threshold);
                ChunkedSource source = new ChunkedSource(body, patterns[p]);
                MultipartConfigElement cfg = new MultipartConfigElement(location.toString(), -1, -1, threshold);
                List<Part> parts = MultipartReader.parse(source, "multipart/form-data; boundary=" + boundary,
                        cfg, location.toString(), body.length, null);
                assertThat(parts).hasSize(3);
                assertThat(parts.get(0).getName()).isEqualTo("title");
                assertThat(parts.get(0).getSize()).isEqualTo(title.length());
                assertThat(bytesOf(parts.get(0))).isEqualTo(title.getBytes(StandardCharsets.ISO_8859_1));
                assertThat(parts.get(1).getSize()).isEqualTo(text.length);
                assertThat(bytesOf(parts.get(1))).isEqualTo(text);
                assertThat(parts.get(2).getSize()).isEqualTo(binary.length);
                assertThat(bytesOf(parts.get(2))).isEqualTo(binary);
                assertThat(source.readCalls).isGreaterThan(10);
                assertThat(source.maxRequested).isLessThanOrEqualTo(16 * 1024);
                if (threshold == 0) {
                    assertThat(spillFiles(location)).as("threshold=0：非空 part 落盘").hasSize(3);
                } else {
                    assertThat(spillFiles(location)).isEmpty();
                }
                for (Part part : parts) {
                    part.delete();
                }
                assertThat(spillFiles(location)).isEmpty();
            }
        }
    }

    // ------------------------------------------------------------------
    // 4) CTE + maxFileSize：按解码后大小校验
    // ------------------------------------------------------------------

    @Test
    void uuencodeMaxFileSizeIsCheckedOnDecodedSize() throws Exception {
        String boundary = "----owcUuMax";
        byte[] raw = new byte[300];
        Arrays.fill(raw, (byte) 'U');
        byte[] enc = uuEncode(raw, "big.bin", "\r\n", ' ', 45, true, true);
        assertThat(enc.length).as("编码后原始内容比解码后更大：若按原始大小校验会误拒").isGreaterThan(raw.length);
        byte[] body = multipartBody(boundary, part(boundary, "f", "big.bin", "x-uuencode", enc));

        for (int threshold : new int[] {0, 1024}) {
            Path okLoc = tempDir.resolve("max-ok-" + threshold);
            List<Part> parts = parse(body, boundary, okLoc, raw.length, threshold);
            assertThat(parts).hasSize(1);
            assertThat(parts.get(0).getSize()).isEqualTo(raw.length);
            assertThat(bytesOf(parts.get(0))).isEqualTo(raw);
            parts.get(0).delete();
            assertThat(spillFiles(okLoc)).isEmpty();

            Path badLoc = tempDir.resolve("max-bad-" + threshold);
            assertThatThrownBy(() -> parse(body, boundary, badLoc, raw.length - 1, threshold))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("exceeds maxFileSize " + (raw.length - 1));
            assertThat(spillFiles(badLoc)).as("maxFileSize 失败后清理临时文件").isEmpty();
            assertThat(MultipartSpillTracker.inUseBytes()).as("maxFileSize 失败后归还全局配额").isZero();
        }
    }

    // ------------------------------------------------------------------
    // 5) CTE + 落盘配额：单请求 maxSpillBytes / 全局 maxTotalSpillBytes
    // ------------------------------------------------------------------

    @Test
    void uuencodeSpillAndQuotaAccounting() throws Exception {
        String boundary = "----owcUuQuota";
        byte[] raw = new byte[300];
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (byte) ('a' + (i % 26));
        }
        byte[] enc = uuEncode(raw, "f.bin", "\r\n", ' ', 45, true, true);
        byte[] body = multipartBody(boundary, part(boundary, "f", "f.bin", "x-uuencode", enc));

        // 1) 正常：threshold=0 → raw 落盘 + decoded 落盘；完成后 raw 已删，仅 decoded 在途
        Path okLoc = tempDir.resolve("quota-ok");
        List<Part> parts = parse(body, boundary, okLoc, -1, 0);
        assertThat(parts.get(0).getSize()).isEqualTo(raw.length);
        assertThat(bytesOf(parts.get(0))).isEqualTo(raw);
        assertThat(MultipartSpillTracker.inUseBytes())
                .as("uuencode 解码后的落盘内容计入全局配额")
                .isEqualTo(raw.length);
        parts.get(0).delete();
        assertThat(MultipartSpillTracker.inUseBytes()).isZero();
        assertThat(spillFiles(okLoc)).isEmpty();

        // 2) 超全局配额：峰值 = raw 编码内容 + decoded 内容；上限设在两者之间
        MultipartSpillTracker.resetForTests();
        long peak = enc.length + raw.length;
        withProperty(MultipartSettings.MAX_TOTAL_SPILL_BYTES_PROPERTY, String.valueOf(peak - 1), () -> {
            Path badLoc = tempDir.resolve("quota-bad-global");
            assertThatThrownBy(() -> parse(body, boundary, badLoc, -1, 0))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("maxTotalSpillBytes " + (peak - 1));
            assertThat(spillFiles(badLoc)).as("uuencode 解码超全局配额后清理临时文件").isEmpty();
            assertThat(MultipartSpillTracker.inUseBytes()).as("uuencode 解码失败后归还全局配额").isZero();
        });

        // 3) 超单请求配额：同样覆盖 raw + decoded，失败后清理且不残留全局计数
        MultipartSpillTracker.resetForTests();
        withProperty(MultipartSettings.MAX_SPILL_BYTES_PROPERTY, String.valueOf(peak - 1), () -> {
            Path badLoc = tempDir.resolve("quota-bad-single");
            assertThatThrownBy(() -> parse(body, boundary, badLoc, -1, 0))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("maxSpillBytes " + (peak - 1));
            assertThat(spillFiles(badLoc)).as("uuencode 解码超单请求配额后清理临时文件").isEmpty();
            assertThat(MultipartSpillTracker.inUseBytes()).as("uuencode 解码失败后归还全局配额").isZero();
        });
    }

    private static void withProperty(String name, String value, ThrowingRunnable action) throws Exception {
        String old = System.getProperty(name);
        System.setProperty(name, value);
        try {
            action.run();
        } finally {
            if (old == null) {
                System.clearProperty(name);
            } else {
                System.setProperty(name, old);
            }
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    // ------------------------------------------------------------------
    // 6) 未知 / 7bit / 8bit / binary 透传 + base64 / QP 回归
    // ------------------------------------------------------------------

    @Test
    void unknownAndStandardEncodingsAreUnchanged() throws Exception {
        String boundary = "----owcUuPass";
        String b64Raw = "base64-still-decoded-0123456789";
        byte[] b64 = Base64.getMimeEncoder().encodeToString(b64Raw.getBytes(StandardCharsets.ISO_8859_1))
                .getBytes(StandardCharsets.ISO_8859_1);
        String qpRaw = "qp still decoded: =ok";
        byte[] qp = "qp still decoded: =3Dok".getBytes(StandardCharsets.ISO_8859_1);
        byte[] unknown = "x-unknown-cte-raw-bytes".getBytes(StandardCharsets.ISO_8859_1);
        byte[] gzip = "x-bzip2-unknown-passthrough".getBytes(StandardCharsets.ISO_8859_1); // 2026-12-26 第四轮：x-gzip 已改为解码，未知透传改用 x-bzip2
        byte[] seven = "7bit-raw".getBytes(StandardCharsets.ISO_8859_1);
        byte[] eight = "8bit-raw-\u00e9".getBytes(StandardCharsets.ISO_8859_1);
        byte[] binary = "binary-raw-\u0000\u00ff".getBytes(StandardCharsets.ISO_8859_1);

        byte[] body = multipartBody(boundary,
                part(boundary, "b64", "b64.txt", "base64", b64),
                part(boundary, "qp", "qp.txt", "quoted-printable", qp),
                part(boundary, "unknown", "u.bin", "x-unknown", unknown),
                part(boundary, "gzip", "g.bin", "x-bzip2", gzip),
                part(boundary, "seven", "s.txt", "7bit", seven),
                part(boundary, "eight", "e.txt", "8bit", eight),
                part(boundary, "binary", "b.txt", "binary", binary));

        byte[][] expected = {
                b64Raw.getBytes(StandardCharsets.ISO_8859_1), qpRaw.getBytes(StandardCharsets.ISO_8859_1),
                unknown, gzip, seven, eight, binary};
        for (int threshold : new int[] {0, 1024}) {
            Path location = tempDir.resolve("pass-" + threshold);
            List<Part> parts = parse(body, boundary, location, -1, threshold);
            assertThat(parts).hasSize(expected.length);
            for (int i = 0; i < expected.length; i++) {
                assertThat(parts.get(i).getSize()).as("part %d size", i).isEqualTo(expected[i].length);
                assertThat(bytesOf(parts.get(i))).as("part %d content", i).isEqualTo(expected[i]);
            }
            for (Part p : parts) {
                p.delete();
            }
            assertThat(spillFiles(location)).isEmpty();
        }
    }

    // ------------------------------------------------------------------
    // 7) 畸形 uuencode → ServletException + 清理 + 归还配额
    // ------------------------------------------------------------------

    @Test
    void malformedUuencodeIsRejectedAndCleansSpillFiles() throws Exception {
        String boundary = "----owcUuBad";
        List<byte[]> badContents = new ArrayList<>();
        badContents.add("hello uuencode\n".getBytes(StandardCharsets.ISO_8859_1)); // 'h' 不是合法长度字符
        badContents.add(("M" + "!").getBytes(StandardCharsets.ISO_8859_1)); // 长度 45 但只有 1 个编码字符（截断）
        badContents.add(("!" + "aaaa").getBytes(StandardCharsets.ISO_8859_1)); // 编码字符 'a' 越界
        badContents.add(("A" + "A".repeat(4096)).getBytes(StandardCharsets.ISO_8859_1)); // 单行 > 4096（无换行）

        for (int c = 0; c < badContents.size(); c++) {
            byte[] body = multipartBody(boundary, part(boundary, "bad", "bad.bin", "x-uuencode", badContents.get(c)));
            for (int threshold : new int[] {0, 1024}) {
                Path location = tempDir.resolve("bad-" + c + "-" + threshold);
                assertThatThrownBy(() -> parse(body, boundary, location, -1, threshold))
                        .as("malformed uuencode case %d threshold %d", c, threshold)
                        .isInstanceOf(ServletException.class)
                        .hasMessageContaining("Invalid Content-Transfer-Encoding")
                        .hasMessageContaining("uuencode");
                assertThat(spillFiles(location)).as("uuencode 畸形内容失败后清理临时文件").isEmpty();
                assertThat(MultipartSpillTracker.inUseBytes()).as("uuencode 畸形内容失败后归还全局配额").isZero();
            }
        }
    }
}
