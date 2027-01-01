package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.Test;

/**
 * 响应体解压（WAF 响应侧 gzip/deflate 扫描边界）：identity / gzip / x-gzip / deflate（zlib + raw）/
 * 超限截断 / 非法压缩体 / 未支持编码 / 解压炸弹（有界）。
 */
class WafResponseBodyDecoderTest {

    private static byte[] gzip(byte[] content) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
            gz.write(content);
        }
        return bos.toByteArray();
    }

    private static byte[] gzipOfRepeated(char c, int count) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        java.util.Arrays.fill(chunk, (byte) c);
        try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
            int left = count;
            while (left > 0) {
                int n = Math.min(chunk.length, left);
                gz.write(chunk, 0, n);
                left -= n;
            }
        }
        return bos.toByteArray();
    }

    /** deflate 压缩：raw=false → zlib 包裹（RFC 1950，HTTP 规范形态）；raw=true → raw deflate（RFC 1951）。 */
    private static byte[] deflate(byte[] content, boolean raw) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (DeflaterOutputStream out = new DeflaterOutputStream(bos,
                new Deflater(Deflater.DEFAULT_COMPRESSION, raw))) {
            out.write(content);
        }
        return bos.toByteArray();
    }

    private static byte[] deflateOfRepeated(char c, int count, boolean raw) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        java.util.Arrays.fill(chunk, (byte) c);
        try (DeflaterOutputStream out = new DeflaterOutputStream(bos,
                new Deflater(Deflater.DEFAULT_COMPRESSION, raw))) {
            int left = count;
            while (left > 0) {
                int n = Math.min(chunk.length, left);
                out.write(chunk, 0, n);
                left -= n;
            }
        }
        return bos.toByteArray();
    }

    @Test
    void identityAndMissingEncodingPassThroughUnchanged() {
        byte[] raw = "<html>hello</html>".getBytes(StandardCharsets.UTF_8);
        for (String enc : new String[] {null, "", "   ", "identity", "Identity, identity"}) {
            WafResponseBodyDecoder.Result r = WafResponseBodyDecoder.decode(enc, raw, 1024);
            assertThat(r.error()).as("enc=%s", enc).isNull();
            assertThat(r.body()).isEqualTo(raw);
            assertThat(r.encoding()).isNull();
            assertThat(r.decoded()).isFalse();
            assertThat(r.truncated()).isFalse();
            assertThat(r.unsupported()).isFalse();
        }
    }

    @Test
    void gzipAndXGzipAreDecompressedCaseInsensitively() throws Exception {
        String html = "<html><title>Index of /secret</title><body>Index of /secret</body></html>";
        byte[] gz = gzip(html.getBytes(StandardCharsets.UTF_8));
        for (String enc : new String[] {"gzip", "GZIP", " gzip ", "x-gzip", "X-Gzip", "identity, gzip"}) {
            WafResponseBodyDecoder.Result r = WafResponseBodyDecoder.decode(enc, gz, 4096);
            assertThat(r.error()).as("enc=%s", enc).isNull();
            assertThat(r.encoding()).as("enc=%s", enc).isEqualTo("gzip");
            assertThat(r.decoded()).as("enc=%s", enc).isTrue();
            assertThat(r.truncated()).isFalse();
            assertThat(new String(r.body(), StandardCharsets.UTF_8)).isEqualTo(html);
        }
    }

    @Test
    void decompressionIsBoundedAndReportsTruncation() throws Exception {
        byte[] gz = gzipOfRepeated('A', 100_000);
        WafResponseBodyDecoder.Result r = WafResponseBodyDecoder.decode("gzip", gz, 4096);
        assertThat(r.error()).isNull();
        assertThat(r.body()).hasSize(4096);
        assertThat(r.truncated()).isTrue();
        assertThat(new String(r.body(), StandardCharsets.US_ASCII)).isEqualTo("A".repeat(4096));
    }

    @Test
    void exactCapIsNotReportedAsTruncated() throws Exception {
        byte[] gz = gzip("0123456789".getBytes(StandardCharsets.UTF_8));
        WafResponseBodyDecoder.Result r = WafResponseBodyDecoder.decode("gzip", gz, 10);
        assertThat(r.error()).isNull();
        assertThat(r.truncated()).isFalse();
        assertThat(new String(r.body(), StandardCharsets.UTF_8)).isEqualTo("0123456789");
    }

    @Test
    void gzipBombIsBoundedInMemoryAndTime() throws Exception {
        // 20 MiB 全 0 的可压缩输入：压缩后仅数十 KB；解压必须只产出 maxBytes 字节后停止（不 OOM）。
        byte[] gz = gzipOfRepeated('\0', 20 * 1024 * 1024);
        assertThat(gz.length).isLessThan(200_000);
        long t0 = System.nanoTime();
        WafResponseBodyDecoder.Result r = WafResponseBodyDecoder.decode("gzip", gz, 65_536);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        assertThat(r.error()).isNull();
        assertThat(r.body()).hasSize(65_536);
        assertThat(r.truncated()).isTrue();
        assertThat(ms).as("bounded gunzip should not expand 20MiB (%d ms)", ms).isLessThan(2000);
    }

    @Test
    void invalidGzipReportsErrorWithoutThrowing() {
        byte[] plain = "this is not gzip at all".getBytes(StandardCharsets.UTF_8);
        WafResponseBodyDecoder.Result r = WafResponseBodyDecoder.decode("gzip", plain, 4096);
        assertThat(r.error()).isNotNull().contains("invalid gzip");
        assertThat(r.encoding()).isEqualTo("gzip");
        assertThat(r.unsupported()).isFalse();
        assertThat(r.decoded()).isFalse();
        assertThat(r.body()).isEmpty();

        // 截断的 gzip 流（合法头 + 不完整数据）同样按非法处理
        byte[] gz;
        try {
            gz = gzip("hello world hello world".getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        byte[] half = java.util.Arrays.copyOf(gz, gz.length / 2);
        WafResponseBodyDecoder.Result cut = WafResponseBodyDecoder.decode("gzip", half, 4096);
        assertThat(cut.error()).isNotNull().contains("invalid gzip");
        assertThat(cut.body()).isEmpty();
    }

    // ================================================================== deflate（§18.10）

    @Test
    void deflateZlibAndRawAreDecompressedCaseInsensitively() throws Exception {
        String html = "<html><title>Index of /secret</title><body>Index of /secret</body></html>";
        byte[] content = html.getBytes(StandardCharsets.UTF_8);
        byte[] zlib = deflate(content, false);
        byte[] raw = deflate(content, true);
        // 两种形态的字节不同（raw 无 zlib 头）；分别验证 zlib 包裹与 raw deflate 兜底
        assertThat(zlib).isNotEqualTo(raw);
        for (String enc : new String[] {"deflate", "DEFLATE", " deflate ", "identity, deflate"}) {
            WafResponseBodyDecoder.Result z = WafResponseBodyDecoder.decode(enc, zlib, 4096);
            assertThat(z.error()).as("zlib enc=%s", enc).isNull();
            assertThat(z.encoding()).as("zlib enc=%s", enc).isEqualTo("deflate");
            assertThat(z.decoded()).as("zlib enc=%s", enc).isTrue();
            assertThat(z.truncated()).isFalse();
            assertThat(new String(z.body(), StandardCharsets.UTF_8)).as("zlib enc=%s", enc).isEqualTo(html);

            WafResponseBodyDecoder.Result r = WafResponseBodyDecoder.decode(enc, raw, 4096);
            assertThat(r.error()).as("raw enc=%s", enc).isNull();
            assertThat(r.encoding()).as("raw enc=%s", enc).isEqualTo("deflate");
            assertThat(r.decoded()).as("raw enc=%s", enc).isTrue();
            assertThat(r.truncated()).isFalse();
            assertThat(new String(r.body(), StandardCharsets.UTF_8)).as("raw enc=%s", enc).isEqualTo(html);
        }
    }

    @Test
    void deflateDecompressionIsBoundedAndReportsTruncation() throws Exception {
        for (boolean raw : new boolean[] {false, true}) {
            byte[] def = deflateOfRepeated('A', 100_000, raw);
            WafResponseBodyDecoder.Result r = WafResponseBodyDecoder.decode("deflate", def, 4096);
            assertThat(r.error()).as("raw=%s", raw).isNull();
            assertThat(r.encoding()).isEqualTo("deflate");
            assertThat(r.decoded()).isTrue();
            assertThat(r.body()).hasSize(4096);
            assertThat(r.truncated()).as("raw=%s", raw).isTrue();
            assertThat(new String(r.body(), StandardCharsets.US_ASCII)).isEqualTo("A".repeat(4096));
        }
    }

    @Test
    void deflateExactCapIsNotReportedAsTruncated() throws Exception {
        for (boolean raw : new boolean[] {false, true}) {
            byte[] def = deflate("0123456789".getBytes(StandardCharsets.UTF_8), raw);
            WafResponseBodyDecoder.Result r = WafResponseBodyDecoder.decode("deflate", def, 10);
            assertThat(r.error()).as("raw=%s", raw).isNull();
            assertThat(r.truncated()).as("raw=%s", raw).isFalse();
            assertThat(new String(r.body(), StandardCharsets.UTF_8)).isEqualTo("0123456789");
        }
    }

    @Test
    void deflateBombIsBoundedInMemoryAndTime() throws Exception {
        for (boolean raw : new boolean[] {false, true}) {
            byte[] def = deflateOfRepeated('\0', 20 * 1024 * 1024, raw);
            assertThat(def.length).isLessThan(200_000);
            long t0 = System.nanoTime();
            WafResponseBodyDecoder.Result r = WafResponseBodyDecoder.decode("deflate", def, 65_536);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            assertThat(r.error()).as("raw=%s", raw).isNull();
            assertThat(r.body()).hasSize(65_536);
            assertThat(r.truncated()).as("raw=%s", raw).isTrue();
            assertThat(ms).as("bounded inflate raw=%s should not expand 20MiB (%d ms)", raw, ms).isLessThan(2000);
        }
    }

    @Test
    void invalidDeflateReportsErrorWithoutThrowing() {
        byte[] plain = "this is not deflate at all".getBytes(StandardCharsets.UTF_8);
        WafResponseBodyDecoder.Result r = WafResponseBodyDecoder.decode("deflate", plain, 4096);
        assertThat(r.error()).isNotNull().contains("invalid deflate");
        assertThat(r.encoding()).isEqualTo("deflate");
        assertThat(r.unsupported()).isFalse();
        assertThat(r.decoded()).isFalse();
        assertThat(r.body()).isEmpty();

        // 截断的 zlib 流（合法头 + 不完整数据）：zlib 与 raw 兜底均失败 → 非法
        try {
            byte[] def = deflate("hello world hello world".getBytes(StandardCharsets.UTF_8), false);
            byte[] half = java.util.Arrays.copyOf(def, def.length / 2);
            WafResponseBodyDecoder.Result cut = WafResponseBodyDecoder.decode("deflate", half, 4096);
            assertThat(cut.error()).isNotNull().contains("invalid deflate");
            assertThat(cut.body()).isEmpty();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void unsupportedEncodingsAreReportedExplicitly() {
        byte[] raw = new byte[] {0x1f, (byte) 0x8b, 0x08, 0x00};
        for (String enc : new String[] {"br", "zstd", "compress", "gzip, br", "br, gzip", "deflate, gzip"}) {
            WafResponseBodyDecoder.Result r = WafResponseBodyDecoder.decode(enc, raw, 4096);
            assertThat(r.error()).as("enc=%s", enc).isNotNull().contains("unsupported");
            assertThat(r.unsupported()).as("enc=%s", enc).isTrue();
            assertThat(r.encoding()).as("enc=%s", enc).isNull();
            assertThat(r.decoded()).as("enc=%s", enc).isFalse();
            assertThat(r.body()).isEmpty();
        }
    }

    @Test
    void emptyBodyWithCompressionHeaderIsNotAnError() {
        // HEAD / 304 等：声明了 Content-Encoding 但无 body → 无可扫描内容，按空明文处理（不记错误）。
        for (String enc : new String[] {"gzip", "deflate"}) {
            WafResponseBodyDecoder.Result r = WafResponseBodyDecoder.decode(enc, new byte[0], 4096);
            assertThat(r.error()).as("enc=%s", enc).isNull();
            assertThat(r.body()).isEmpty();
            assertThat(r.truncated()).isFalse();
            assertThat(r.encoding()).as("enc=%s", enc).isNull();
            assertThat(r.decoded()).isFalse();
        }
    }
}
