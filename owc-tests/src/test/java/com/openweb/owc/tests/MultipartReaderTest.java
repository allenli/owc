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
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Part;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.servlet.MultipartPart;
import com.openweb.owc.servlet.MultipartProgressListener;
import com.openweb.owc.servlet.MultipartReader;
import com.openweb.owc.servlet.MultipartSpillTracker;
import com.openweb.owc.servlet.MultipartSettings;
import com.openweb.owc.servlet.MultipartTempFiles;

/**
 * 流式 multipart 解析器（{@link MultipartReader} / {@code MultipartParser.parseStream}）单元测试（2026-12-26）。
 *
 * <p>不启动服务器：直接用分块 {@link InputStream} 喂入，验证增量读取（不整包缓冲）、boundary 跨块、
 * 进度回调、限额、CTE 解码、嵌套 multipart/mixed、落盘配额与临时文件清扫。</p>
 */
class MultipartReaderTest {

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private static String field(String boundary, String name, String value) {
        return "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n";
    }

    private static String filePart(String boundary, String name, String filename, String contentType, String content) {
        return "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"; filename=\"" + filename
                + "\"\r\nContent-Type: " + contentType + "\r\n\r\n" + content + "\r\n";
    }

    private static String tail(String boundary) {
        return "--" + boundary + "--\r\n";
    }

    private static List<Path> spillFiles(Path dir) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().startsWith("owc_mp_")).sorted().toList();
        }
    }

    /** 分块输入流：每次 read 至多返回 maxChunk 字节，并记录被请求的最大长度 / 调用次数（验证增量读取）。 */
    private static final class ChunkedSource extends InputStream {
        private final byte[] data;
        private final int maxChunk;
        private int pos;
        int maxRequested;
        int readCalls;

        ChunkedSource(byte[] data, int maxChunk) {
            this.data = data;
            this.maxChunk = maxChunk;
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
            int n = Math.min(Math.min(len, maxChunk), data.length - pos);
            System.arraycopy(data, pos, b, off, n);
            pos += n;
            return n;
        }
    }

    /** 记录型进度监听器。 */
    static final class RecordingListener implements MultipartProgressListener {
        final List<String> startedNames = new CopyOnWriteArrayList<>();
        final Map<String, List<Long>> progress = new ConcurrentHashMap<>();
        final Map<String, Long> completed = new ConcurrentHashMap<>();
        final List<String> completedOrder = new CopyOnWriteArrayList<>();
        volatile long requestStarted = Long.MIN_VALUE;
        volatile long requestTotal = Long.MIN_VALUE;
        volatile int requestParts = -1;
        volatile Throwable error;
        /** 集成测试用：收到 file part 的首个进度时 countDown（证明流式派发先于完整 body）。 */
        volatile CountDownLatch fileProgressLatch;

        @Override
        public void onRequestStarted(long contentLength) {
            requestStarted = contentLength;
        }

        @Override
        public void onPartStarted(String partName, String fileName, long declaredSize) {
            startedNames.add(partName);
        }

        @Override
        public void onProgress(String partName, long bytesRead, long total) {
            progress.computeIfAbsent(partName, k -> Collections.synchronizedList(new ArrayList<>())).add(bytesRead);
            CountDownLatch latch = fileProgressLatch;
            if (latch != null && "file".equals(partName) && bytesRead > 0) {
                latch.countDown();
            }
        }

        @Override
        public void onPartCompleted(String partName, long bytesRead) {
            completed.put(partName, bytesRead);
            completedOrder.add(partName);
        }

        @Override
        public void onRequestCompleted(long totalBytes, int partCount) {
            requestTotal = totalBytes;
            requestParts = partCount;
        }

        @Override
        public void onError(String partName, Throwable error) {
            this.error = error;
        }
    }

    // ------------------------------------------------------------------
    // 1) 增量读取 / 落盘 / 进度
    // ------------------------------------------------------------------

    @Test
    void parseStreamReadsIncrementallyAndSpillsPartsAboveThreshold() throws Exception {
        Path location = tempDir.resolve("uploads");
        String boundary = "----owcReaderB1";
        String title = "big-upload";
        String content = "A".repeat(400_000);
        byte[] body = (field(boundary, "title", title)
                + filePart(boundary, "file", "big.bin", "application/octet-stream", content)
                + tail(boundary)).getBytes(StandardCharsets.UTF_8);
        ChunkedSource source = new ChunkedSource(body, 777);
        RecordingListener listener = new RecordingListener();
        MultipartConfigElement cfg = new MultipartConfigElement(location.toString(), -1, -1, 64 * 1024);

        List<Part> parts = MultipartReader.parse(source, "multipart/form-data; boundary=" + boundary, cfg,
                location.toString(), body.length, listener);

        assertThat(parts).hasSize(2);
        Part file = parts.get(1);
        assertThat(file.getName()).isEqualTo("file");
        assertThat(file.getSubmittedFileName()).isEqualTo("big.bin");
        assertThat(file.getContentType()).isEqualTo("application/octet-stream");
        assertThat(file.getSize()).isEqualTo(content.length());
        // 大 part 直接落盘（阈值 64KB），磁盘上只有一份 400KB 内容
        List<Path> spills = spillFiles(location);
        assertThat(spills).hasSize(1);
        assertThat(Files.size(spills.get(0))).isEqualTo(content.length());
        try (InputStream in = file.getInputStream()) {
            assertThat(in.readAllBytes()).isEqualTo(content.getBytes(StandardCharsets.UTF_8));
        }
        // 增量读取：底层流每次最多被请求约一个 8KB 窗口；多次小读（非 readAllBytes 整包）
        assertThat(source.maxRequested).isLessThanOrEqualTo(16 * 1024);
        assertThat(source.readCalls).isGreaterThan(100);
        // 进度：递增、最终 == part 原始大小
        assertThat(listener.requestStarted).isEqualTo(body.length);
        assertThat(listener.startedNames).containsExactly("title", "file");
        List<Long> fileProgress = listener.progress.get("file");
        assertThat(fileProgress).isNotEmpty();
        for (int i = 1; i < fileProgress.size(); i++) {
            assertThat(fileProgress.get(i)).isGreaterThan(fileProgress.get(i - 1));
        }
        assertThat(fileProgress.get(fileProgress.size() - 1)).isEqualTo(content.length());
        assertThat(listener.completedOrder).containsExactly("title", "file");
        assertThat(listener.completed).containsEntry("title", (long) title.length());
        assertThat(listener.completed).containsEntry("file", (long) content.length());
        assertThat(listener.requestTotal).isEqualTo(title.length() + content.length());
        assertThat(listener.requestParts).isEqualTo(2);
        assertThat(listener.error).isNull();
        // 顶层 part 均为 MultipartPart（OWC 扩展视图）；非嵌套
        assertThat(parts.get(0)).isInstanceOf(MultipartPart.class);
        assertThat(((MultipartPart) parts.get(0)).isNestedMultipart()).isFalse();
        assertThat(((MultipartPart) parts.get(0)).getNestedParts()).isEmpty();

        for (Part p : parts) {
            p.delete();
        }
        assertThat(spillFiles(location)).as("Part.delete() 清理落盘临时文件").isEmpty();
    }

    // ------------------------------------------------------------------
    // 2) boundary 跨块 / 边界前 CR / 伪 boundary 文本
    // ------------------------------------------------------------------

    @Test
    void parseStreamHandlesBoundarySplitAcrossTinyChunksAndTrickyContent() throws Exception {
        Path location = tempDir.resolve("tiny");
        String boundary = "----owcReaderB2";
        String tricky = "line1\r\n--not-a-boundary\r\nline2\r";
        byte[] body = (field(boundary, "a", "hello world")
                + filePart(boundary, "f", "x.txt", "text/plain", tricky)
                + tail(boundary)).getBytes(StandardCharsets.UTF_8);
        ChunkedSource source = new ChunkedSource(body, 1); // 逐字节喂入：boundary / CRLF / 头部全部跨块
        RecordingListener listener = new RecordingListener();
        MultipartConfigElement cfg = new MultipartConfigElement(location.toString(), -1, -1, 4);

        List<Part> parts = MultipartReader.parse(source, "multipart/form-data; boundary=" + boundary, cfg,
                location.toString(), body.length, listener);

        assertThat(parts).hasSize(2);
        assertThat(parts.get(0).getName()).isEqualTo("a");
        assertThat(parts.get(1).getName()).isEqualTo("f");
        assertThat(parts.get(1).getSize()).isEqualTo(tricky.length());
        try (InputStream in = parts.get(1).getInputStream()) {
            assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(tricky);
        }
        assertThat(listener.completed.get("a")).isEqualTo(11L);
        assertThat(listener.completed.get("f")).isEqualTo((long) tricky.length());
        assertThat(listener.error).isNull();
        for (Part p : parts) {
            p.delete();
        }
        assertThat(spillFiles(location)).isEmpty();
    }

    // ------------------------------------------------------------------
    // 3) 限额：maxRequestSize（声明长度 / 未知长度）与 maxFileSize + 失败清理
    // ------------------------------------------------------------------

    @Test
    void maxRequestSizeIsEnforcedForDeclaredAndUnknownLengths() throws Exception {
        Path location = tempDir.resolve("limits");
        String boundary = "----owcReaderB3";
        byte[] body = (filePart(boundary, "f", "x.txt", "text/plain", "X".repeat(200))
                + tail(boundary)).getBytes(StandardCharsets.UTF_8);
        MultipartConfigElement cfg = new MultipartConfigElement(location.toString(), -1, 100, 0);

        // 声明长度超限：按声明长度精确报错
        assertThatThrownBy(() -> MultipartReader.parse(new ByteArrayInputStream(body),
                "multipart/form-data; boundary=" + boundary, cfg, location.toString(), body.length, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Request body size " + body.length + " exceeds maxRequestSize 100");

        // 未知长度（无 Content-Length）：按实际读取字节计数
        assertThatThrownBy(() -> MultipartReader.parse(new ByteArrayInputStream(body),
                "multipart/form-data; boundary=" + boundary, cfg, location.toString(), -1L, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exceeds maxRequestSize 100");

        // maxFileSize：流式读取过程中一旦超过即拒绝；不残留落盘临时文件
        MultipartConfigElement cfgFile = new MultipartConfigElement(location.toString(), 20, -1, 0);
        assertThatThrownBy(() -> MultipartReader.parse(new ByteArrayInputStream(body),
                "multipart/form-data; boundary=" + boundary, cfgFile, location.toString(), body.length, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exceeds maxFileSize 20");
        assertThat(spillFiles(location)).as("maxFileSize 失败后不残留临时文件").isEmpty();
    }

    // ------------------------------------------------------------------
    // 4) Content-Transfer-Encoding：base64 / quoted-printable（内存 + 落盘两路径）
    // ------------------------------------------------------------------

    @Test
    void contentTransferEncodingBase64AndQuotedPrintableAreDecoded() throws Exception {
        Path location = tempDir.resolve("cte");
        String boundary = "----owcReaderB5";
        String b64Raw = "base64-decoded-content-0123456789";
        byte[] b64Encoded = Base64.getMimeEncoder(12, "\r\n".getBytes(StandardCharsets.UTF_8))
                .encode(b64Raw.getBytes(StandardCharsets.UTF_8));
        String qpRaw = "hello QP\nline2=done";
        String qpEncoded = "hello=20QP=0Aline2=3Ddone";
        String softRaw = "abcdef end";
        String softEncoded = "abc=\r\ndef=20end";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"b64\"; filename=\"b64.txt\"\r\n"
                + "Content-Type: text/plain\r\nContent-Transfer-Encoding: base64\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1));
        out.write(b64Encoded);
        out.write(("\r\n--" + boundary + "\r\nContent-Disposition: form-data; name=\"qp\"\r\n"
                + "Content-Transfer-Encoding: quoted-printable\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.write(qpEncoded.getBytes(StandardCharsets.ISO_8859_1));
        out.write(("\r\n--" + boundary + "\r\nContent-Disposition: form-data; name=\"soft\"\r\n"
                + "Content-Transfer-Encoding: quoted-printable\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.write(softEncoded.getBytes(StandardCharsets.ISO_8859_1));
        out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.ISO_8859_1));
        byte[] body = out.toByteArray();

        for (int threshold : new int[] {0, 1024}) {
            MultipartConfigElement cfg = new MultipartConfigElement(location.toString(), -1, -1, threshold);
            List<Part> parts = MultipartReader.parse(new ByteArrayInputStream(body),
                    "multipart/form-data; boundary=" + boundary, cfg, location.toString(), body.length, null);
            assertThat(parts).hasSize(3);
            assertThat(parts.get(0).getSize()).isEqualTo(b64Raw.length());
            try (InputStream in = parts.get(0).getInputStream()) {
                assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(b64Raw);
            }
            assertThat(parts.get(1).getSize()).isEqualTo(qpRaw.length());
            try (InputStream in = parts.get(1).getInputStream()) {
                assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(qpRaw);
            }
            assertThat(parts.get(2).getSize()).isEqualTo(softRaw.length());
            try (InputStream in = parts.get(2).getInputStream()) {
                assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(softRaw);
            }
            if (threshold == 0) {
                assertThat(spillFiles(location)).as("threshold=0：解码后内容同样落盘").isNotEmpty();
            } else {
                assertThat(spillFiles(location)).as("threshold=1024：解码后内容驻留内存").isEmpty();
            }
            for (Part p : parts) {
                p.delete();
            }
            assertThat(spillFiles(location)).isEmpty();
        }
    }

    // ------------------------------------------------------------------
    // 5) 嵌套 multipart/mixed
    // ------------------------------------------------------------------

    @Test
    void nestedMultipartMixedChildrenAreExposedAndCleanedUp() throws Exception {
        Path location = tempDir.resolve("nested");
        String boundary = "----owcReaderB6";
        String mix = "----owcMixB6";
        String note = "nested-note";
        String alpha = "alpha-content";
        String bravo = "bravo-bravo-bravo-bravo";
        String inner = "--" + mix + "\r\nContent-Disposition: form-data; name=\"note\"\r\n\r\n" + note + "\r\n"
                + "--" + mix + "\r\nContent-Disposition: form-data; name=\"a\"; filename=\"a.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\n" + alpha + "\r\n"
                + "--" + mix + "\r\nContent-Disposition: form-data; name=\"b\"; filename=\"b.bin\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n" + bravo + "\r\n"
                + "--" + mix + "--\r\n";
        String body = field(boundary, "title", "top")
                + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"files\"\r\n"
                + "Content-Type: multipart/mixed; boundary=" + mix + "\r\n\r\n"
                + inner + "\r\n"
                + "--" + boundary + "--\r\n";
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        MultipartConfigElement cfg = new MultipartConfigElement(location.toString(), -1, -1, 8);

        List<Part> parts = MultipartReader.parse(new ByteArrayInputStream(bodyBytes),
                "multipart/form-data; boundary=" + boundary, cfg, location.toString(), bodyBytes.length, null);

        assertThat(parts).hasSize(2);
        Part parent = parts.get(1);
        assertThat(parent.getName()).isEqualTo("files");
        assertThat(parent).isInstanceOf(MultipartPart.class);
        MultipartPart mp = (MultipartPart) parent;
        assertThat(mp.isNestedMultipart()).isTrue();
        assertThat(parent.getSize()).isEqualTo(inner.length());
        assertThat(mp.getNestedParts()).hasSize(3);
        List<Part> children = new ArrayList<>(mp.getNestedParts());
        assertThat(children.get(0).getName()).isEqualTo("note");
        assertThat(children.get(0).getSubmittedFileName()).isNull();
        assertThat(children.get(0).getSize()).isEqualTo(note.length());
        assertThat(children.get(0).getContentType()).isNull();
        assertThat(children.get(1).getName()).isEqualTo("a");
        assertThat(children.get(1).getSubmittedFileName()).isEqualTo("a.txt");
        assertThat(children.get(1).getContentType()).isEqualTo("text/plain");
        assertThat(children.get(1).getSize()).isEqualTo(alpha.length());
        assertThat(children.get(2).getSubmittedFileName()).isEqualTo("b.bin");
        assertThat(children.get(2).getContentType()).isEqualTo("application/octet-stream");
        assertThat(children.get(2).getSize()).isEqualTo(bravo.length());
        try (InputStream in = children.get(1).getInputStream()) {
            assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(alpha);
        }
        try (InputStream in = children.get(2).getInputStream()) {
            assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(bravo);
        }
        // 父 part 原始内容仍可读（嵌套 body 原文）
        try (InputStream in = parent.getInputStream()) {
            assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(inner);
        }
        // 清理：delete() 递归删除嵌套落盘文件
        for (Part p : parts) {
            p.delete();
        }
        assertThat(spillFiles(location)).as("delete() 递归清理嵌套 part 的临时文件").isEmpty();
    }

    @Test
    void nestingDepthLimitRejectsNestedMultipartAndCleansSpillFiles() throws Exception {
        String old = System.getProperty(MultipartSettings.MAX_NESTING_DEPTH_PROPERTY);
        System.setProperty(MultipartSettings.MAX_NESTING_DEPTH_PROPERTY, "1");
        try {
            Path location = tempDir.resolve("depth");
            String boundary = "----owcReaderB7";
            String mix = "----owcMixB7";
            String inner2 = "----owcMixInnerB7";
            String deep = "--" + inner2 + "\r\nContent-Disposition: form-data; name=\"deep\"\r\n\r\n"
                    + "deep-content\r\n--" + inner2 + "--\r\n";
            String level1 = "--" + mix + "\r\nContent-Disposition: form-data; name=\"inner\"\r\n"
                    + "Content-Type: multipart/mixed; boundary=" + inner2 + "\r\n\r\n" + deep
                    + "--" + mix + "--\r\n";
            String body = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"files\"\r\n"
                    + "Content-Type: multipart/mixed; boundary=" + mix + "\r\n\r\n" + level1
                    + "--" + boundary + "--\r\n";
            byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
            MultipartConfigElement cfg = new MultipartConfigElement(location.toString(), -1, -1, 0);
            assertThatThrownBy(() -> MultipartReader.parse(new ByteArrayInputStream(bodyBytes),
                    "multipart/form-data; boundary=" + boundary, cfg, location.toString(), bodyBytes.length, null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("maxNestingDepth 1");
            assertThat(spillFiles(location)).as("深度超限失败后清理已落盘临时文件").isEmpty();
        } finally {
            restoreProperty(MultipartSettings.MAX_NESTING_DEPTH_PROPERTY, old);
        }
    }

    // ------------------------------------------------------------------
    // 5b) 2026-12-26 P2 审查 F1 回归：嵌套解析失败不得泄漏全局落盘配额 / 临时文件
    // ------------------------------------------------------------------

    @Test
    void nestedFailureReleasesGlobalSpillQuotaAndCleansTempFiles() throws Exception {
        MultipartSpillTracker.resetForTests();
        try {
            // A) 普通嵌套失败（内层缺 closing boundary）→ finish() 已把 raw reservation 转交 part
            Path locationA = tempDir.resolve("nested-fail-a");
            String bA = "----owcNestFailA";
            String mA = "----owcNestFailMixA";
            String inner = "--" + mA + "\r\nContent-Disposition: form-data; name=\"x\"\r\n\r\n"
                    + "X".repeat(300) + "\r\n";
            String body = "--" + bA + "\r\nContent-Disposition: form-data; name=\"files\"\r\n"
                    + "Content-Type: multipart/mixed; boundary=" + mA + "\r\n\r\n" + inner
                    + "\r\n--" + bA + "--\r\n";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            MultipartConfigElement cfg = new MultipartConfigElement(locationA.toString(), -1, -1, 0);
            assertThatThrownBy(() -> MultipartReader.parse(new ByteArrayInputStream(bytes),
                    "multipart/form-data; boundary=" + bA, cfg, locationA.toString(), bytes.length, null))
                    .isInstanceOf(ServletException.class)
                    .hasMessageContaining("closing boundary not found");
            assertThat(MultipartSpillTracker.inUseBytes()).as("嵌套解析失败后全局落盘配额归还（F1）").isZero();
            assertThat(spillFiles(locationA)).as("嵌套解析失败后无临时文件残留（F1）").isEmpty();

            // B) CTE(base64) 嵌套失败：finish 已解码落盘 → 失败也必须删 decoded 临时文件 + 归还配额
            Path locationB = tempDir.resolve("nested-fail-b");
            String bB = "----owcNestFailB";
            String mB = "----owcNestFailMixB";
            String inner2 = "--" + mB + "\r\nContent-Disposition: form-data; name=\"x\"\r\n\r\n"
                    + "Y".repeat(300) + "\r\n";
            String encoded = Base64.getMimeEncoder(60, "\r\n".getBytes(StandardCharsets.ISO_8859_1))
                    .encodeToString(inner2.getBytes(StandardCharsets.ISO_8859_1));
            String body2 = "--" + bB + "\r\nContent-Disposition: form-data; name=\"files\"\r\n"
                    + "Content-Type: multipart/mixed; boundary=" + mB + "\r\n"
                    + "Content-Transfer-Encoding: base64\r\n\r\n" + encoded + "\r\n--" + bB + "--\r\n";
            byte[] bytes2 = body2.getBytes(StandardCharsets.ISO_8859_1);
            MultipartConfigElement cfg2 = new MultipartConfigElement(locationB.toString(), -1, -1, 0);
            assertThatThrownBy(() -> MultipartReader.parse(new ByteArrayInputStream(bytes2),
                    "multipart/form-data; boundary=" + bB, cfg2, locationB.toString(), bytes2.length, null))
                    .isInstanceOf(ServletException.class)
                    .hasMessageContaining("closing boundary not found");
            assertThat(MultipartSpillTracker.inUseBytes()).as("CTE 嵌套失败后全局落盘配额归还（F1）").isZero();
            assertThat(spillFiles(locationB)).as("CTE 嵌套失败后 decoded 临时文件清理（F1）").isEmpty();
        } finally {
            MultipartSpillTracker.resetForTests();
        }
    }

    // ------------------------------------------------------------------
    // 6) 落盘总配额
    // ------------------------------------------------------------------

    @Test
    void spillQuotaRejectsRequestAndCleansTempFiles() throws Exception {
        String old = System.getProperty(MultipartSettings.MAX_SPILL_BYTES_PROPERTY);
        System.setProperty(MultipartSettings.MAX_SPILL_BYTES_PROPERTY, "64");
        try {
            Path location = tempDir.resolve("quota");
            String boundary = "----owcReaderB8";
            byte[] body = (filePart(boundary, "f", "q.bin", "application/octet-stream", "Q".repeat(200))
                    + tail(boundary)).getBytes(StandardCharsets.UTF_8);
            MultipartConfigElement cfg = new MultipartConfigElement(location.toString(), -1, -1, 0);
            assertThatThrownBy(() -> MultipartReader.parse(new ByteArrayInputStream(body),
                    "multipart/form-data; boundary=" + boundary, cfg, location.toString(), body.length, null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("maxSpillBytes 64");
            assertThat(spillFiles(location)).as("配额超限后清理临时文件").isEmpty();
        } finally {
            restoreProperty(MultipartSettings.MAX_SPILL_BYTES_PROPERTY, old);
        }
    }

    // ------------------------------------------------------------------
    // 7) 过期临时文件清扫（MultipartTempFiles）
    // ------------------------------------------------------------------

    @Test
    void sweepStaleDeletesOnlyOldOwmpTempFiles() throws Exception {
        Path dir = tempDir.resolve("sweep");
        Files.createDirectories(dir);
        long now = System.currentTimeMillis();
        Path old = Files.writeString(dir.resolve("owc_mp_old.tmp"), "old");
        Path fresh = Files.writeString(dir.resolve("owc_mp_fresh.tmp"), "fresh");
        Path other = Files.writeString(dir.resolve("other.tmp"), "other");
        Files.setLastModifiedTime(old, FileTime.fromMillis(now - 2 * 3600_000L));
        Files.setLastModifiedTime(other, FileTime.fromMillis(now - 2 * 3600_000L));

        assertThat(MultipartTempFiles.sweepStale(dir, 0)).as("maxAge<=0 禁用清扫").isZero();
        assertThat(old).exists();
        assertThat(MultipartTempFiles.sweepStale(dir, 3600_000L)).isEqualTo(1);
        assertThat(old).doesNotExist();
        assertThat(fresh).exists();
        assertThat(other).as("非 owc_mp_* 文件不删").exists();

        // sweepStaleOnce：同一目录每 JVM 只清扫一次（首次清旧文件；之后不再重复清扫）
        Path old2 = Files.writeString(dir.resolve("owc_mp_old2.tmp"), "old2");
        Files.setLastModifiedTime(old2, FileTime.fromMillis(now - 2 * 3600_000L));
        assertThat(MultipartTempFiles.sweepStaleOnce(dir)).isEqualTo(1);
        assertThat(old2).doesNotExist();
        Path old3 = Files.writeString(dir.resolve("owc_mp_old3.tmp"), "old3");
        Files.setLastModifiedTime(old3, FileTime.fromMillis(now - 2 * 3600_000L));
        assertThat(MultipartTempFiles.sweepStaleOnce(dir)).isZero();
        assertThat(old3).exists();
    }

    private static void restoreProperty(String name, String old) {
        if (old == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, old);
        }
    }
}
