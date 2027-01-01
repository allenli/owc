package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import jakarta.servlet.ServletRegistration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.DefaultServlet;

/**
 * 安全回归（CodeQL java/tainted-numeric-cast #23）：{@code DefaultServlet} 写缓存字节时
 * 不得把受请求 {@code Range} 影响的 {@code long start/contentLength} 直接 {@code (int)} 窄化。
 *
 * <p>覆盖两条写缓存字节的路径：
 * <ul>
 *   <li>单段 Range / 完整响应：{@code content != null}（40 KiB 文件 ≤ cacheObjectMaxSize=64 KiB，已缓存）；</li>
 *   <li>多段 Range：{@code multipart/byteranges} 每段 {@code writeCachedRange}（同样受 Range 影响）；</li>
 *   <li>未缓存文件（600 KiB &gt; 64 KiB，{@code content == null}）：走文件流式路径，行为不变。</li>
 * </ul>
 * 另外验证越界 / 反向 / 巨大 long / 非法 Range 头不会造成截断偏移或异常响应，Range 语义（206/416/200/多段）不变。
 * {@code useSendfile=false} 强制所有文件走字节体/流式路径，避免 sendfile 绕过被测代码。</p>
 */
class CoreSecDefaultServletRangeNumericCastTest {

    private static final int SMALL_LEN = 40 * 1024; // 40 KiB：≤ cacheObjectMaxSize(64 KiB) → 缓存 byte[]
    private static final int BIG_LEN = 600 * 1024; // 600 KiB：> cacheObjectMaxSize → content == null

    private static final byte[] SMALL = new byte[SMALL_LEN];
    private static final byte[] BIG = new byte[BIG_LEN];

    static {
        for (int i = 0; i < SMALL.length; i++) {
            SMALL[i] = (byte) ('A' + (i % 26));
        }
        for (int i = 0; i < BIG.length; i++) {
            BIG[i] = (byte) "BIGDATA-0123456789".charAt(i % 18);
        }
    }

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                server.destroy();
            }
            server = null;
        }
    }

    private void start(Path docroot) throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir.resolve("base")).port(0)
                .webapp(ctx -> {
                    DefaultServlet staticServlet = new DefaultServlet(docroot);
                    ServletRegistration.Dynamic reg = ctx.addServlet("static", staticServlet);
                    reg.addMapping("/*");
                    // 关闭 sendfile，让所有响应都经过 content 缓存路径或文件流式路径（被测 writeCachedRange/copyFileRange）。
                    reg.setInitParameter("useSendfile", "false");
                    // 单对象缓存上限 64 KiB（≤ maxSize/20）：40 KiB 文件入缓存（content != null），600 KiB 文件不入缓存。
                    reg.setInitParameter("cacheObjectMaxSize", "64");
                })
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<byte[]> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(30)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static byte[] slice(byte[] data, long start, long len) {
        byte[] out = new byte[(int) len];
        System.arraycopy(data, (int) start, out, 0, (int) len);
        return out;
    }

    private static String contentRange(HttpResponse<byte[]> r) {
        return r.headers().firstValue("Content-Range").orElse("");
    }

    private void assertPartial(HttpResponse<byte[]> r, byte[] source, long start, long end, String what) {
        long len = end - start + 1;
        assertThat(r.statusCode()).as(what + ": 206").isEqualTo(206);
        assertThat(contentRange(r)).as(what + ": Content-Range").isEqualTo("bytes " + start + "-" + end + "/" + source.length);
        assertThat(r.headers().firstValue("Content-Length").orElse("")).as(what + ": Content-Length")
                .isEqualTo(Long.toString(len));
        assertThat(r.body()).as(what + ": body slice").isEqualTo(slice(source, start, len));
    }

    /** 小文件（缓存 content 路径）：正常/大/尾部/开区间/越界/巨大 long/非法 Range 全部保持既有语义。 */
    @Test
    void cachedContentSingleRangeBoundariesStayCorrect() throws Exception {
        Path docroot = tempDir.resolve("docroot");
        Files.createDirectories(docroot);
        Files.write(docroot.resolve("data.bin"), SMALL);
        start(docroot);

        // 预热缓存（miss → readAllBytes 入缓存），并确认整文件响应。
        HttpResponse<byte[]> full = get("/data.bin");
        assertThat(full.statusCode()).isEqualTo(200);
        assertThat(full.headers().firstValue("Content-Length").orElse("")).isEqualTo(Integer.toString(SMALL_LEN));
        assertThat(full.body()).isEqualTo(SMALL);

        // 正常单段：首字节 / 大段 / 尾部。
        assertPartial(get("/data.bin", "Range", "bytes=0-0"), SMALL, 0, 0, "first byte");
        assertPartial(get("/data.bin", "Range", "bytes=1000-39999"), SMALL, 1000, 39999, "large range");
        assertPartial(get("/data.bin", "Range", "bytes=-100"), SMALL, SMALL_LEN - 100, SMALL_LEN - 1, "suffix -100");
        assertPartial(get("/data.bin", "Range", "bytes=40000-"), SMALL, 40000, SMALL_LEN - 1, "open-ended tail");

        // end 超过文件长度（含 > Integer.MAX_VALUE / > Long 精度的大值）→ 截断到 length-1。
        assertPartial(get("/data.bin", "Range", "bytes=40900-9999999999"), SMALL, 40900, SMALL_LEN - 1,
                "end beyond file (long)");
        assertPartial(get("/data.bin", "Range", "bytes=0-9223372036854775807"), SMALL, 0, SMALL_LEN - 1,
                "end Long.MAX_VALUE");
        assertPartial(get("/data.bin", "Range", "bytes=0-2147483648"), SMALL, 0, SMALL_LEN - 1,
                "end 2^31");
        assertPartial(get("/data.bin", "Range", "bytes=0-4294967296"), SMALL, 0, SMALL_LEN - 1,
                "end 2^32");

        // start >= length（含 > Integer.MAX_VALUE / 2^32 / Long.MAX_VALUE）→ 不可满足 416，不得截断成 0 后误发 206。
        for (String range : new String[] {
                "bytes=40960-", "bytes=2147483648-", "bytes=4294967296-4294967300",
                "bytes=9223372036854775807-", "bytes=100-50"}) {
            HttpResponse<byte[]> r = get("/data.bin", "Range", range);
            assertThat(r.statusCode()).as("Range " + range + " → 416").isEqualTo(416);
            assertThat(contentRange(r)).as("Range " + range + " → Content-Range */length")
                    .isEqualTo("bytes */" + SMALL_LEN);
        }

        // 语法非法（非数字）→ 忽略 Range 返回 200 整文件。
        HttpResponse<byte[]> invalid = get("/data.bin", "Range", "bytes=abc-def");
        assertThat(invalid.statusCode()).isEqualTo(200);
        assertThat(invalid.body()).isEqualTo(SMALL);
    }

    /** 小文件（缓存 content 路径）：多段 Range 每段同样由 writeCachedRange 写出，边界与总长正确。 */
    @Test
    void cachedContentMultipartRangeBoundariesStayCorrect() throws Exception {
        Path docroot = tempDir.resolve("docroot");
        Files.createDirectories(docroot);
        Files.write(docroot.resolve("data.bin"), SMALL);
        start(docroot);

        get("/data.bin"); // 预热缓存

        long[][] parts = {{0, 9}, {20000, 20009}, {40950, 40959}};
        HttpResponse<byte[]> r = get("/data.bin", "Range", "bytes=0-9,20000-20009,40950-40959");
        assertThat(r.statusCode()).as("multi-range → 206").isEqualTo(206);
        assertThat(r.headers().firstValue("Content-Type").orElse("")).startsWith("multipart/byteranges; boundary=");
        assertThat(contentRange(r)).as("multipart 响应无顶层 Content-Range").isEmpty();
        assertThat(r.headers().firstValue("Content-Length").orElse(""))
                .as("Content-Length 必须等于实际 multipart 体长度").isEqualTo(Integer.toString(r.body().length));

        String body = new String(r.body(), StandardCharsets.ISO_8859_1);
        for (long[] p : parts) {
            assertThat(body).as("part Content-Range " + p[0] + "-" + p[1])
                    .contains("Content-Range: bytes " + p[0] + "-" + p[1] + "/" + SMALL_LEN);
            assertThat(body).as("part body " + p[0] + "-" + p[1])
                    .contains(new String(slice(SMALL, p[0], p[1] - p[0] + 1), StandardCharsets.ISO_8859_1));
        }
        assertThat(body).as("closing boundary").endsWith("--\r\n");
    }

    /** 未缓存的大文件（content == null → 文件流式路径）：Range/多段/416 行为保持不变。 */
    @Test
    void uncachedLargeFileRangeStillWorks() throws Exception {
        Path docroot = tempDir.resolve("docroot");
        Files.createDirectories(docroot);
        Files.write(docroot.resolve("big.bin"), BIG);
        start(docroot);

        HttpResponse<byte[]> full = get("/big.bin");
        assertThat(full.statusCode()).isEqualTo(200);
        assertThat(full.body()).isEqualTo(BIG);

        // 跨越大偏移的 Range：copyFileRange 直接从文件读，避免把 Range 偏移误用于缓存数组。
        assertPartial(get("/big.bin", "Range", "bytes=100000-499999"), BIG, 100000, 499999, "big file large range");
        assertPartial(get("/big.bin", "Range", "bytes=500000-"), BIG, 500000, BIG_LEN - 1, "big file tail");
        assertPartial(get("/big.bin", "Range", "bytes=-4096"), BIG, BIG_LEN - 4096, BIG_LEN - 1, "big file suffix");

        HttpResponse<byte[]> unsat = get("/big.bin", "Range", "bytes=614400-");
        assertThat(unsat.statusCode()).as("big file start >= length → 416").isEqualTo(416);
        assertThat(contentRange(unsat)).isEqualTo("bytes */" + BIG_LEN);

        HttpResponse<byte[]> multi = get("/big.bin", "Range", "bytes=0-9,300000-300009");
        assertThat(multi.statusCode()).as("big file multi-range → 206").isEqualTo(206);
        assertThat(multi.headers().firstValue("Content-Type").orElse("")).startsWith("multipart/byteranges; boundary=");
        String body = new String(multi.body(), StandardCharsets.ISO_8859_1);
        assertThat(body).contains("Content-Range: bytes 0-9/" + BIG_LEN)
                .contains("Content-Range: bytes 300000-300009/" + BIG_LEN)
                .contains(new String(slice(BIG, 0, 10), StandardCharsets.ISO_8859_1))
                .contains(new String(slice(BIG, 300000, 10), StandardCharsets.ISO_8859_1));
    }
}
