package com.openweb.owc.servlet;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.zip.GZIPInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletException;

/**
 * {@code multipart/form-data}（RFC 7578）解析器（OWC-DESIGN-012，2026-12-25；2026-12-26 流式化）。
 *
 * <p>输入为任意 {@link InputStream}（全量缓冲路径用 {@link ByteArrayInputStream}，HTTP/1.1 流式路径用
 * 连接器请求体流）：内部 8KB 窗口增量扫描 boundary，不在解析器内保留整包 {@code byte[]}；
 * part 内容边读边写：≤ {@code fileSizeThreshold} 驻留内存，超过则直接落盘
 * （{@code location} 下 {@code owc_mp_*.tmp}，POSIX 600），解析结束时每 part 只有一份存储。</p>
 *
 * <p>2026-12-26 新增（OWC-DESIGN-012 §8）：</p>
 * <ul>
 *   <li>流式解析 {@link #parseStream(InputStream, String, MultipartConfigElement, String,
 *       MultipartProgressListener, long)}（HTTP/1.1 固定 Content-Length 的 multipart 请求走此路径）；</li>
 *   <li>进度回调 {@link MultipartProgressListener}（同线程；监听器异常吞掉）；</li>
 *   <li>嵌套 {@code multipart/mixed}（递归深度 {@code owc.multipart.maxNestingDepth}，默认 4）；</li>
 *   <li>{@code Content-Transfer-Encoding: base64 / quoted-printable / x-uuencode} 解码；</li>
 *   <li>单请求落盘总配额 {@code owc.multipart.maxSpillBytes}（默认 64 MiB；超限 → {@code IllegalStateException}）。</li>
 * </ul>
 *
 * <p>限额语义（与旧版一致）：{@code maxRequestSize} 超限 / 文件 part {@code maxFileSize} 超限 → {@code IllegalStateException}；
 * 语法错误 / 缺 boundary → {@code ServletException}；解析中途失败清理本次已落盘临时文件。</p>
 */
final class MultipartParser {

    private MultipartParser() {
    }

    /** 增量读取缓冲（不包含 boundary 窗口）。 */
    private static final int BUFFER_SIZE = 8192;
    /** 单个 part 头部块上限（防无界内存）；超出 → ServletException。 */
    private static final int MAX_PART_HEADER_BYTES = 64 * 1024;
    /** uuencode 单行上限（标准数据行最多 1+60 字符；超长视为畸形，防止无换行长行耗尽内存）。 */
    private static final int MAX_UU_LINE_BYTES = 4096;

    // ==================================================================
    // 入口
    // ==================================================================

    /** 全量缓冲路径（HTTP/2 / WAF 已物化 body / 非流式回退）。 */
    static List<PartImpl> parse(byte[] body, String contentType, MultipartConfigElement cfg, String location)
            throws ServletException {
        return parse(body, contentType, cfg, location, null);
    }

    static List<PartImpl> parse(byte[] body, String contentType, MultipartConfigElement cfg, String location,
                                MultipartProgressListener listener) throws ServletException {
        byte[] payload = body == null ? new byte[0] : body;
        Progress progress = new Progress(listener);
        progress.requestStarted(payload.length);
        SpillQuota quota = new SpillQuota(MultipartSettings.maxSpillBytes());
        try {
            List<PartImpl> parts = parseBody(new ByteArrayInputStream(payload), contentType, cfg, location,
                    progress, payload.length, 0, quota);
            progress.requestCompleted();
            return parts;
        } catch (IOException e) {
            // ByteArrayInputStream 不抛 IOException；防御性包装
            progress.error(e);
            throw new ServletException("Failed to read multipart body: " + e.getMessage(), e);
        } catch (ServletException | RuntimeException | Error e) {
            progress.error(e);
            throw e;
        }
    }

    /**
     * 流式解析入口（6 参数版本）：{@code declaredLength} 来自 Content-Length（未知传 -1）。
     * 本方法不关闭输入流（调用方拥有）；读到 closing boundary 即停，epilogue 留在流中。
     */
    static List<PartImpl> parseStream(InputStream in, String contentType, MultipartConfigElement cfg,
                                      String location, MultipartProgressListener listener, long declaredLength)
            throws IOException, ServletException {
        Progress progress = new Progress(listener);
        progress.requestStarted(declaredLength);
        SpillQuota quota = new SpillQuota(MultipartSettings.maxSpillBytes());
        try {
            List<PartImpl> parts = parseBody(in, contentType, cfg, location, progress, declaredLength, 0, quota);
            progress.requestCompleted();
            return parts;
        } catch (IOException | ServletException | RuntimeException | Error e) {
            progress.error(e);
            throw e;
        }
    }

    // ==================================================================
    // 核心状态机
    // ==================================================================

    /**
     * @param depth 当前 body 所在嵌套层（顶层 body 为 0）；嵌套子 body 为 1、2、...
     */
    private static List<PartImpl> parseBody(InputStream in, String contentType, MultipartConfigElement cfg,
                                            String location, Progress progress, long declaredLength, int depth,
                                            SpillQuota quota) throws IOException, ServletException {
        String boundary = boundaryOf(contentType);
        if (boundary == null) {
            throw new ServletException(depth == 0
                    ? "Invalid multipart/form-data Content-Type: boundary missing"
                    : "Invalid nested multipart Content-Type: boundary missing");
        }
        long maxRequestSize = cfg.getMaxRequestSize();
        if (depth == 0 && maxRequestSize >= 0 && declaredLength >= 0 && declaredLength > maxRequestSize) {
            throw new IllegalStateException("Request body size " + declaredLength
                    + " exceeds maxRequestSize " + maxRequestSize);
        }
        long threshold = Math.max(0L, cfg.getFileSizeThreshold());
        InputStream raw = in == null ? InputStream.nullInputStream() : in;
        if (depth == 0 && maxRequestSize >= 0) {
            raw = new LimitedInputStream(raw, maxRequestSize);
        }
        ByteSource src = new ByteSource(raw);
        byte[] firstDelim = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        byte[] bodyDelim = ("\n--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        // 首个 boundary 同样要求**行首**（2026-12-26 第三轮审查 B-1 残变体：容器旧实现把 `x--BBB` 当首 boundary，
        // 而 WAF 要求行首 → FILES 为空但容器照常解析 → 绕过）。先压回一个 '\n' 再按 `"\n--"+boundary` 扫：
        // preamble 必须以换行结束（或为空）；否则「boundary not found」——与 WAF 的 `i==0 || b[i-1]=='\n'` 一致。
        src.pushback(new byte[] {'\n'}, 0, 1);
        if (!scanTo(src, bodyDelim, null, false)) {
            throw new ServletException("Multipart boundary not found in request body");
        }
        ParseContext ctx = new ParseContext(cfg, location, threshold, quota, progress);
        int maxNesting = MultipartSettings.maxNestingDepth();
        List<PartImpl> parts = new ArrayList<>();
        try {
            while (true) {
                // boundary 之后："--" 结束；否则跳过可选 CR/LF，进入 part 头
                int b = src.read();
                if (b < 0) {
                    throw new ServletException("Malformed multipart: closing boundary not found");
                }
                if (b == '-') {
                    int b2 = src.read();
                    if (b2 == '-') {
                        break; // closing boundary --boundary--
                    }
                    throw new ServletException("Malformed multipart boundary suffix");
                }
                if (b == '\r') {
                    int b2 = src.read();
                    if (b2 != '\n') {
                        if (b2 < 0) {
                            throw new ServletException("Malformed multipart: closing boundary not found");
                        }
                        src.pushbackByte(b2);
                    }
                } else if (b != '\n') {
                    src.pushbackByte(b);
                }
                String headerBlock = readHeaderBlock(src);
                Map<String, List<String>> headers = parseHeaders(headerBlock);
                String disposition = firstHeader(headers, "Content-Disposition");
                String name = dispositionParam(disposition, "name");
                String filename = dispositionParam(disposition, "filename");
                if (filename == null) {
                    String ext = dispositionParam(disposition, "filename*");
                    if (ext != null) {
                        filename = decode5987(ext);
                    }
                }
                String partName = name == null ? "" : name;
                String partContentType = firstHeader(headers, "Content-Type");
                String cte = firstHeader(headers, "Content-Transfer-Encoding");
                if (progress != null) {
                    progress.partStarted(partName, filename, -1L);
                }
                PartDraft draft = new PartDraft(partName, filename, partContentType, headers, ctx, cte);
                PartImpl finishedPart = null;
                try {
                    if (!scanTo(src, bodyDelim, draft, true)) {
                        throw new ServletException("Malformed multipart: closing boundary not found");
                    }
                    long rawPartSize = draft.rawSize;
                    PartImpl part = draft.finish();
                    // 2026-12-26（P2 审查 F1）：finish 后所有权/落盘配额已转交 part，draft 不再持有；
                    // 先解耦 draft 再用 finishedPart 跟踪——嵌套解析失败/深度超限等异常必须 cleanupSpill(part)，
                    // 否则 PartImpl 的 reservation 与 CTE 临时文件会泄漏（全局配额被占满 → 后续上传全失败）。
                    draft = null;
                    finishedPart = part;
                    // 嵌套 multipart/mixed（RFC 2046）：part 的 Content-Type 为 multipart/* 且带 boundary
                    if (partContentType != null && partContentType.trim().toLowerCase(Locale.ROOT).startsWith("multipart/")
                            && boundaryOf(partContentType) != null && maxNesting > 0) {
                        if (depth >= maxNesting) {
                            throw new IllegalStateException(
                                    "Multipart nesting depth exceeds maxNestingDepth " + maxNesting);
                        }
                        try (InputStream childIn = part.getInputStream()) {
                            List<PartImpl> children = parseBody(childIn, partContentType, cfg, location,
                                    null, -1L, depth + 1, quota);
                            part.setNestedParts(children);
                        }
                    }
                    parts.add(part);
                    finishedPart = null;
                    if (progress != null) {
                        progress.partCompleted(partName, rawPartSize);
                    }
                } catch (IOException | ServletException | RuntimeException | Error e) {
                    if (draft != null) {
                        draft.abort();
                    }
                    if (finishedPart != null) {
                        finishedPart.cleanupSpill();
                    }
                    throw e;
                }
            }
        } catch (IOException | ServletException | RuntimeException | Error e) {
            // 解析中途失败：清理本次已落盘临时文件（含嵌套子 part），避免泄漏
            for (PartImpl p : parts) {
                p.cleanupSpill();
            }
            throw e;
        }
        return parts;
    }

    /** 读取一个 part 的头部块（不含结尾的 {@code CRLFCRLF} / {@code LFLF}）；超长 / 提前 EOF → ServletException。 */
    private static String readHeaderBlock(ByteSource src) throws IOException, ServletException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        int prev1 = -1;
        int prev2 = -1;
        int prev3 = -1;
        while (true) {
            int b = src.read();
            if (b < 0) {
                throw new ServletException("Malformed multipart part: header terminator not found");
            }
            out.write(b);
            int terminator = 0;
            if (b == '\n') {
                if (prev1 == '\r' && prev2 == '\n' && prev3 == '\r') {
                    terminator = 4;
                } else if (prev1 == '\n') {
                    terminator = 2;
                }
            }
            if (terminator > 0) {
                byte[] all = out.toByteArray();
                return new String(all, 0, all.length - terminator, StandardCharsets.UTF_8);
            }
            if (out.size() > MAX_PART_HEADER_BYTES) {
                throw new ServletException("Malformed multipart part: header block exceeds "
                        + MAX_PART_HEADER_BYTES + " bytes");
            }
            prev3 = prev2;
            prev2 = prev1;
            prev1 = b;
        }
    }

    /**
     * 扫描字节流直到**合法** delimiter（{@code needle} 命中且后缀为 {@code --} / 可选 LWS+CRLF/LF / EOF；否则当内容继续）出现；把 needle 之前的字节写入 {@code sink}（null → 丢弃）。
     * {@code stripCr=true} 时，若 needle（以 '\n' 开头）之前的最后一个字节是 '\r'，该 '\r' 不写入（CRLF 前缀）。
     * 找到 → needle 已被消费、多余字节回退到 src；EOF 未找到 → 返回 false。
     */
    private static boolean scanTo(ByteSource src, byte[] needle, PartSink sink, boolean stripCr)
            throws IOException, ServletException {
        int keep = needle.length + 1;
        byte[] window = new byte[BUFFER_SIZE + keep];
        int filled = 0;
        while (true) {
            int n = src.readUpTo(window, filled, window.length - filled);
            if (n < 0) {
                return false;
            }
            filled += n;
            int from = 0;
            while (true) {
                int idx = indexOf(window, filled, needle, from);
                if (idx < 0) {
                    break;
                }
                // 2026-12-26 第三轮审查 B-1（容器侧）：boundary 必须是**完整 delimiter**——后面只能是 "--"（结束）
                // 或可选 LWS + CRLF/LF（或 body 恰好在 boundary 行结束）。`--boundaryX` 属于内容：若当分隔符，
                // 后缀可被拼进下一 part 头（伪 header/file part），既产生伪 part 又让 WAF 严格扫描看不到该文件。
                int after = idx + needle.length;
                byte[] extraLook = null;
                int suffix = delimiterSuffix(window, filled, after); // 1=valid, -1=invalid, 0=需更多字节
                if (suffix == 0) {
                    byte[] look = new byte[64];
                    int ln = 0;
                    while (ln < look.length) {
                        int r = src.readUpTo(look, ln, look.length - ln);
                        if (r < 0) {
                            byte[] combined = new byte[filled + ln];
                            System.arraycopy(window, 0, combined, 0, filled);
                            System.arraycopy(look, 0, combined, filled, ln);
                            suffix = delimiterSuffixEof(combined, combined.length, after);
                            break;
                        }
                        ln += r;
                        byte[] combined = new byte[filled + ln];
                        System.arraycopy(window, 0, combined, 0, filled);
                        System.arraycopy(look, 0, combined, filled, ln);
                        suffix = delimiterSuffix(combined, combined.length, after);
                        if (suffix != 0) {
                            break;
                        }
                    }
                    if (ln > 0) {
                        // 只回退实际读到/用到的字节（不能回退整个缓冲，否则会注入 0 字节）
                        extraLook = java.util.Arrays.copyOf(look, ln);
                    }
                }
                if (suffix < 0) {
                    // 不是分隔符 → 当内容。
                    if (extraLook != null) {
                        // 2026-12-26 第三轮审查 R-2：lookahead 已从 src 读走字节但判无效 → 必须压回，否则丢字节
                        // （内容含行首 `--<boundary>X` 且后缀跨读取块边界时，分块/流式路径 part 内容被截断）。
                        // 压回后 break 回外层：候选位于 keep 区不会被 emit，重新读入窗口后再判定/继续。
                        src.pushback(extraLook, 0, extraLook.length);
                        break;
                    }
                    from = idx + 1;
                    continue;
                }
                int dataEnd = idx;
                if (stripCr && dataEnd > 0 && window[dataEnd - 1] == '\r') {
                    dataEnd--;
                }
                if (sink != null && dataEnd > 0) {
                    sink.write(window, 0, dataEnd);
                }
                int boundaryEnd = idx + needle.length;
                int leftover = filled - boundaryEnd;
                if (leftover > 0) {
                    src.pushback(window, boundaryEnd, leftover);
                }
                if (extraLook != null) {
                    // 顺序：先 leftover（窗口内、较早）→ 后 extraLook（较晚）；ByteSource.pushback 会把新数据接在 pending 之后
                    src.pushback(extraLook, 0, extraLook.length);
                }
                return true;
            }
            int emit = filled - keep;
            if (emit > 0) {
                if (sink != null) {
                    sink.write(window, 0, emit);
                }
                System.arraycopy(window, emit, window, 0, keep);
                filled = keep;
            }
            if (filled >= window.length) {
                throw new ServletException("Malformed multipart: boundary scan stalled");
            }
        }
    }

    /** 候选 delimiter 后缀（窗口内可判定时）：1=合法、-1=非法、0=数据不足需再读。 */
    private static int delimiterSuffix(byte[] b, int filled, int after) {
        if (after >= filled) {
            return 0;
        }
        int i = after;
        if (b[i] == '-') {
            if (i + 1 >= filled) {
                return 0;
            }
            return b[i + 1] == '-' ? 1 : -1;
        }
        while (i < filled && (b[i] == ' ' || b[i] == '\t')) {
            i++;
        }
        if (i >= filled) {
            return 0;
        }
        if (b[i] == '\r') {
            if (i + 1 >= filled) {
                return 0;
            }
            return b[i + 1] == '\n' ? 1 : -1;
        }
        return b[i] == '\n' ? 1 : -1;
    }

    /** EOF 时的 delimiter 后缀判定：仅 LWS / 末尾 CR 的容忍；否则非法。 */
    private static int delimiterSuffixEof(byte[] b, int filled, int after) {
        int i = after;
        while (i < filled && (b[i] == ' ' || b[i] == '\t')) {
            i++;
        }
        if (i >= filled) {
            return 1;
        }
        return (b[i] == '\r' && i + 1 == filled) ? 1 : -1;
    }

    private static int indexOf(byte[] haystack, int haystackLen, byte[] needle, int from) {
        if (needle.length == 0 || from < 0 || from > haystackLen - needle.length) {
            return -1;
        }
        int last = haystackLen - needle.length;
        byte first = needle[0];
        for (int i = from; i <= last; i++) {
            if (haystack[i] != first) {
                continue;
            }
            boolean ok = true;
            for (int j = 1; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                return i;
            }
        }
        return -1;
    }

    // ==================================================================
    // 解析上下文 / 限额 / 进度
    // ==================================================================

    private static final class ParseContext {
        final MultipartConfigElement cfg;
        final String location;
        final long threshold;
        final SpillQuota quota;
        final Progress progress;

        ParseContext(MultipartConfigElement cfg, String location, long threshold, SpillQuota quota,
                     Progress progress) {
            this.cfg = cfg;
            this.location = location;
            this.threshold = threshold;
            this.quota = quota;
            this.progress = progress;
        }
    }

    /** 单请求落盘总配额：跨 part / 嵌套 / CTE 解码重写累计；超过 → IllegalStateException。 */
    static final class SpillQuota {
        private final long limit;
        private long used;

        SpillQuota(long limit) {
            this.limit = limit;
        }

        void reserve(long bytes) {
            if (bytes <= 0) {
                return;
            }
            if (limit > 0 && used + bytes > limit) {
                throw new IllegalStateException("Multipart spill size " + (used + bytes)
                        + " exceeds maxSpillBytes " + limit);
            }
            used += bytes;
        }

        long used() {
            return used;
        }
    }

    /** 进度回调包装：所有监听器异常吞掉（旁路观测）；记录当前 part 名用于 onError。 */
    private static final class Progress {
        private final MultipartProgressListener listener;
        private String currentPart;
        private long totalBytes;
        private int partCount;

        Progress(MultipartProgressListener listener) {
            this.listener = listener;
        }

        void requestStarted(long contentLength) {
            if (listener == null) {
                return;
            }
            try {
                listener.onRequestStarted(contentLength);
            } catch (Throwable ignored) {
                // 进度是旁路观测：回调异常不影响上传
            }
        }

        void partStarted(String name, String fileName, long declaredSize) {
            currentPart = name;
            if (listener == null) {
                return;
            }
            try {
                listener.onPartStarted(name, fileName, declaredSize);
            } catch (Throwable ignored) {
                // ignore
            }
        }

        void progress(String partName, long bytesRead, long total) {
            if (listener == null) {
                return;
            }
            try {
                listener.onProgress(partName, bytesRead, total);
            } catch (Throwable ignored) {
                // ignore
            }
        }

        void partCompleted(String name, long bytesRead) {
            totalBytes += bytesRead;
            partCount++;
            if (listener == null) {
                return;
            }
            try {
                listener.onPartCompleted(name, bytesRead);
            } catch (Throwable ignored) {
                // ignore
            }
        }

        void requestCompleted() {
            if (listener == null) {
                return;
            }
            try {
                listener.onRequestCompleted(totalBytes, partCount);
            } catch (Throwable ignored) {
                // ignore
            }
        }

        void error(Throwable error) {
            if (listener == null) {
                return;
            }
            try {
                listener.onError(currentPart, error);
            } catch (Throwable ignored) {
                // ignore
            }
        }
    }

    /** 限制顶层请求体读取字节数（声明长度未知时按实际读取计数；超限 → IllegalStateException）。 */
    private static final class LimitedInputStream extends InputStream {
        private final InputStream in;
        private final long max;
        private long count;

        LimitedInputStream(InputStream in, long max) {
            this.in = in;
            this.max = max;
        }

        private void check(long added) {
            count += added;
            if (count > max) {
                throw new IllegalStateException("Request body size " + count
                        + " exceeds maxRequestSize " + max);
            }
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b >= 0) {
                check(1);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n > 0) {
                check(n);
            }
            return n;
        }

        @Override
        public void close() {
            // 调用方拥有底层流：不在此关闭
        }
    }

    /**
     * 增量字节源：内部 8KB 读缓冲 + 回退（boundary 扫描窗口的残余字节）；底层 {字节} 读取顺序严格递增。
     */
    private static final class ByteSource {
        private final InputStream in;
        private final byte[] buf = new byte[BUFFER_SIZE];
        private int pos;
        private int lim;
        private boolean eof;
        private byte[] pushback;
        private int pbPos;
        private int pbLim;

        ByteSource(InputStream in) {
            this.in = in == null ? InputStream.nullInputStream() : in;
        }

        private boolean fill() throws IOException {
            if (eof) {
                return false;
            }
            int n;
            do {
                n = in.read(buf, 0, buf.length);
            } while (n == 0); // 防御：异常流返回 0（len>0 时规范要求阻塞到 ≥1 字节或 EOF）
            if (n < 0) {
                eof = true;
                pos = lim = 0;
                return false;
            }
            pos = 0;
            lim = n;
            return true;
        }

        int read() throws IOException {
            if (pbPos < pbLim) {
                return pushback[pbPos++] & 0xFF;
            }
            if (pos >= lim && !fill()) {
                return -1;
            }
            return buf[pos++] & 0xFF;
        }

        /** 读取当前可用字节（不等待填满窗口）；返回读取字节数，EOF 时返回 -1。 */
        int readUpTo(byte[] dst, int off, int len) throws IOException {
            if (len <= 0) {
                return 0;
            }
            int n = 0;
            if (pbPos < pbLim) {
                int c = Math.min(len, pbLim - pbPos);
                System.arraycopy(pushback, pbPos, dst, off, c);
                pbPos += c;
                n += c;
                if (n == len) {
                    return n;
                }
            }
            if (pos < lim) {
                int c = Math.min(len - n, lim - pos);
                System.arraycopy(buf, pos, dst, off + n, c);
                pos += c;
                n += c;
                if (n == len) {
                    return n;
                }
            }
            if (n > 0) {
                // 已有字节立即返回：流式路径下不等待窗口填满（进度回调 / 边读边写更及时，不阻塞在慢客户端上）
                return n;
            }
            if (eof) {
                return n > 0 ? n : -1;
            }
            int r = in.read(dst, off + n, len - n);
            if (r < 0) {
                eof = true;
                return n > 0 ? n : -1;
            }
            if (r == 0) {
                // 防御：非阻塞/异常流返回 0 时再试一次
                r = in.read(dst, off + n, len - n);
                if (r <= 0) {
                    return -1;
                }
            }
            return r;
        }

        void pushback(byte[] data, int off, int len) {
            if (len <= 0) {
                return;
            }
            if (pbPos < pbLim) {
                int remain = pbLim - pbPos;
                byte[] merged = new byte[remain + len];
                System.arraycopy(pushback, pbPos, merged, 0, remain);
                System.arraycopy(data, off, merged, remain, len);
                pushback = merged;
                pbPos = 0;
                pbLim = merged.length;
            } else {
                byte[] copy = new byte[len];
                System.arraycopy(data, off, copy, 0, len);
                pushback = copy;
                pbPos = 0;
                pbLim = len;
            }
        }

        void pushbackByte(int b) {
            byte[] one = new byte[] {(byte) b};
            pushback(one, 0, 1);
        }
    }

    // ==================================================================
    // Part 落盘草稿（边读边写内存/临时文件；阈值 / 配额 / CTE / 嵌套）
    // ==================================================================

    private interface PartSink {
        void write(byte[] data, int off, int len) throws IOException, ServletException;
    }

    private static final class PartDraft implements PartSink {
        private final String name;
        private final String filename;
        private final String contentType;
        private final Map<String, List<String>> headers;
        private final ParseContext ctx;
        private final String cte;
        /** 是否带 Content-Transfer-Encoding（此时 maxFileSize 在解码后按内容大小校验）。 */
        private final boolean cteEncoded;
        private ByteArrayOutputStream memory = new ByteArrayOutputStream(256);
        private Path file;
        private OutputStream fileOut;
        /** 从请求体读取的原始 part 内容字节数（CTE 解码前）。 */
        private long rawSize;
        /** 当前 raw 临时文件占用的 JVM 级全局配额（2026-12-26，§8.13；释放幂等）。 */
        private MultipartSpillTracker.Reservation rawReservation = MultipartSpillTracker.newReservation();
        /** CTE 解码重写临时文件占用的 JVM 级全局配额（§8.13；无 CTE / 未落盘时为空预留）。 */
        private MultipartSpillTracker.Reservation decodedReservation = MultipartSpillTracker.newReservation();

        PartDraft(String name, String filename, String contentType, Map<String, List<String>> headers,
                  ParseContext ctx, String cte) {
            this.name = name;
            this.filename = filename;
            this.contentType = contentType;
            this.headers = headers;
            this.ctx = ctx;
            this.cte = cte;
            this.cteEncoded = normalizeCte(cte) != null;
        }

        @Override
        public void write(byte[] data, int off, int len) throws IOException, ServletException {
            if (len <= 0) {
                return;
            }
            long next = rawSize + len;
            long maxFileSize = ctx.cfg.getMaxFileSize();
            // 无 CTE 时 part 内容大小 == 读取字节数，可边读边校验；有 CTE 时在解码后按最终内容大小校验
            if (filename != null && !cteEncoded && maxFileSize >= 0 && next > maxFileSize) {
                throw new IllegalStateException("Part [" + name + "] size " + next
                        + " exceeds maxFileSize " + maxFileSize);
            }
            if (file == null) {
                if ((long) memory.size() + len <= ctx.threshold) {
                    memory.write(data, off, len);
                    rawSize = next;
                    reportProgress();
                    return;
                }
                ensureFile();
            }
            ctx.quota.reserve(len);
            rawReservation.add(len);
            fileOut.write(data, off, len);
            rawSize = next;
            reportProgress();
        }

        private void reportProgress() {
            if (ctx.progress != null) {
                ctx.progress.progress(name, rawSize, -1L);
            }
        }

        /** 超过阈值：创建临时文件并把已缓冲的内存内容搬过去（此后不再持有内存副本）。 */
        private void ensureFile() throws IOException, ServletException {
            if (file != null) {
                return;
            }
            Path f;
            try {
                f = Files.createTempFile(spillDirectory(ctx.location), PartImpl.SPILL_PREFIX, PartImpl.SPILL_SUFFIX);
                restrictPermissions(f);
            } catch (IOException e) {
                throw new ServletException("Failed to store multipart part to disk: " + e.getMessage(), e);
            }
            this.file = f;
            try {
                this.fileOut = Files.newOutputStream(f, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING);
                byte[] pending = memory == null ? new byte[0] : memory.toByteArray();
                if (pending.length > 0) {
                    ctx.quota.reserve(pending.length);
                    rawReservation.add(pending.length);
                    fileOut.write(pending);
                }
                memory = null;
            } catch (IOException | RuntimeException e) {
                closeFileOut();
                throw e;
            }
        }

        private void closeFileOut() {
            OutputStream out = fileOut;
            fileOut = null;
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                    // best effort
                }
            }
        }

        /** 解析中途失败：关闭并删除当前临时文件（幂等）。 */
        void abort() {
            closeFileOut();
            Path f = file;
            file = null;
            if (f != null) {
                try {
                    Files.deleteIfExists(f);
                } catch (IOException | RuntimeException ignored) {
                    // best effort
                }
            }
            rawReservation.release();
            rawReservation = MultipartSpillTracker.newReservation();
            decodedReservation.release();
            decodedReservation = MultipartSpillTracker.newReservation();
            memory = null;
        }

        /** 结束该 part：按 Content-Transfer-Encoding（若有）解码后构建 {@link PartImpl}。 */
        PartImpl finish() throws IOException, ServletException {
            String enc = normalizeCte(cte);
            if (enc == null) {
                return buildFromStorage();
            }
            if (file == null) {
                byte[] raw = memory == null ? new byte[0] : memory.toByteArray();
                if ("gzip".equals(enc)) {
                    // 2026-12-26 第四轮：gzip 解压统一走有界流式路径（全局落盘配额 + maxFileSize 按解码后大小；
                    // 防压缩炸弹：不把解压结果一次性堆进内存再校验）
                    return decodeToPart(new ByteArrayInputStream(raw), enc);
                }
                byte[] decoded = decodeCteBytes(raw, enc);
                return partFromBytes(decoded);
            }
            closeFileOut();
            Path rawFile = file;
            try (InputStream fin = new BufferedInputStream(Files.newInputStream(rawFile))) {
                PartImpl part = decodeToPart(fin, enc);
                Files.deleteIfExists(rawFile);
                file = null;
                // raw 临时文件已删除：归还其占用的全局落盘配额（§8.13）
                rawReservation.release();
                rawReservation = MultipartSpillTracker.newReservation();
                return part;
            }
        }

        /**
         * CTE 流式解码到新临时文件（2026-12-26 第四轮抽出，供内存 gzip 复用）：受全局落盘配额约束 →
         * 校验解码后 maxFileSize → ≤threshold 读回内存 / 否则保留落盘 part。失败清理临时文件并释放预留。
         */
        private PartImpl decodeToPart(InputStream in, String enc) throws IOException, ServletException {
            Path decodedFile = null;
            boolean ok = false;
            long decodedSize;
            try {
                Path dir = spillDirectory(ctx.location);
                decodedFile = Files.createTempFile(dir, PartImpl.SPILL_PREFIX, PartImpl.SPILL_SUFFIX);
                restrictPermissions(decodedFile);
                try (InputStream fin = in;
                     OutputStream fout = Files.newOutputStream(decodedFile, StandardOpenOption.WRITE,
                             StandardOpenOption.TRUNCATE_EXISTING)) {
                    decodedSize = decodeCteStream(fin, enc, fout, ctx.quota, decodedReservation);
                }
                // 2026-12-26 R6 S-18：CTE 解码后大小对「所有」part 生效（不再仅限 filename != null）——
                // 否则一个无 filename 的 gzip 表单字段即可绕过 maxFileSize/maxRequestSize 放大到全局落盘配额。
                if (ctx.cfg.getMaxFileSize() >= 0 && decodedSize > ctx.cfg.getMaxFileSize()) {
                    throw new IllegalStateException("Part [" + name + "] size " + decodedSize
                            + " exceeds maxFileSize " + ctx.cfg.getMaxFileSize());
                }
                if (decodedSize <= ctx.threshold) {
                    byte[] bytes = Files.readAllBytes(decodedFile);
                    ok = true;
                    Files.deleteIfExists(decodedFile);
                    decodedFile = null;
                    // 解码文件读回内存后删除：归还其全局配额
                    decodedReservation.release();
                    decodedReservation = MultipartSpillTracker.newReservation();
                    return new PartImpl(name, filename, contentType, headers, bytes, ctx.location);
                }
                PartImpl part = PartImpl.spilled(name, filename, contentType, headers, decodedFile,
                        decodedSize, ctx.location, decodedReservation);
                ok = true;
                decodedReservation = MultipartSpillTracker.newReservation();
                decodedFile = null;
                return part;
            } catch (IOException | RuntimeException | ServletException e) {
                decodedReservation.release();
                decodedReservation = MultipartSpillTracker.newReservation();
                throw e;
            } finally {
                if (!ok && decodedFile != null) {
                    try {
                        Files.deleteIfExists(decodedFile);
                    } catch (IOException ignored) {
                        // best effort
                    }
                }
            }
        }

        private PartImpl buildFromStorage() throws IOException, ServletException {
            if (file == null) {
                byte[] bytes = memory == null ? new byte[0] : memory.toByteArray();
                return new PartImpl(name, filename, contentType, headers, bytes, ctx.location);
            }
            closeFileOut();
            PartImpl part = PartImpl.spilled(name, filename, contentType, headers, file, rawSize,
                    ctx.location, rawReservation);
            rawReservation = MultipartSpillTracker.newReservation();
            return part;
        }

        /** CTE 解码后均为内存字节：按阈值决定内存 / 落盘。 */
        private PartImpl partFromBytes(byte[] content) throws IOException, ServletException {
            // 2026-12-26 R6 S-18：解码后内容大小（base64/QP 等）同样对所有 part 校验 maxFileSize。
            if (ctx.cfg.getMaxFileSize() >= 0 && content.length > ctx.cfg.getMaxFileSize()) {
                throw new IllegalStateException("Part [" + name + "] size " + content.length
                        + " exceeds maxFileSize " + ctx.cfg.getMaxFileSize());
            }
            if (content.length == 0 || content.length <= ctx.threshold) {
                return new PartImpl(name, filename, contentType, headers, content, ctx.location);
            }
            Path f;
            try {
                f = Files.createTempFile(spillDirectory(ctx.location), PartImpl.SPILL_PREFIX, PartImpl.SPILL_SUFFIX);
                restrictPermissions(f);
            } catch (IOException e) {
                throw new ServletException("Failed to store multipart part to disk: " + e.getMessage(), e);
            }
            MultipartSpillTracker.Reservation res = MultipartSpillTracker.newReservation();
            try {
                ctx.quota.reserve(content.length);
                res.add(content.length);
                try (OutputStream out = Files.newOutputStream(f, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING)) {
                    out.write(content);
                }
                return PartImpl.spilled(name, filename, contentType, headers, f, content.length,
                        ctx.location, res);
            } catch (IOException | RuntimeException e) {
                res.release();
                try {
                    Files.deleteIfExists(f);
                } catch (IOException ignored) {
                    // best effort
                }
                throw e;
            }
        }
    }

    // ==================================================================
    // Content-Transfer-Encoding（base64 / quoted-printable / x-uuencode / x-gzip）
    // ==================================================================

    /**
     * 归一化 CTE：base64 / quoted-printable / x-uuencode（x-uue、uuencode 别名）/ x-gzip（gzip 别名）→ 编码名；
     * 7bit/8bit/binary/未知 → null（原样透传）。2026-12-26 第四轮：新增 x-gzip/gzip 解压。
     */
    private static String normalizeCte(String cte) {
        if (cte == null) {
            return null;
        }
        String v = cte.trim().toLowerCase(Locale.ROOT);
        if (v.equals("base64") || v.equals("quoted-printable")) {
            return v;
        }
        if (v.equals("x-uuencode") || v.equals("x-uue") || v.equals("uuencode")) {
            return "uuencode";
        }
        if (v.equals("x-gzip") || v.equals("gzip")) {
            return "gzip";
        }
        return null;
    }

    private static byte[] decodeCteBytes(byte[] raw, String enc) throws ServletException {
        try {
            if ("base64".equals(enc)) {
                return Base64.getMimeDecoder().decode(raw);
            }
            if ("uuencode".equals(enc)) {
                ByteArrayOutputStream uuOut = new ByteArrayOutputStream(raw.length);
                copyUuencode(new ByteArrayInputStream(raw), uuOut, null, null);
                return uuOut.toByteArray();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
            copyQuotedPrintable(new ByteArrayInputStream(raw), out);
            return out.toByteArray();
        } catch (IllegalArgumentException e) {
            throw new ServletException("Invalid Content-Transfer-Encoding (" + enc + "): " + e.getMessage(), e);
        } catch (IOException e) {
            throw new ServletException("Failed to decode Content-Transfer-Encoding (" + enc + "): "
                    + e.getMessage(), e);
        }
    }

    /** 流式解码到 out；返回解码后字节数。 */
    private static long decodeCteStream(InputStream in, String enc, OutputStream out, SpillQuota quota,
                                        MultipartSpillTracker.Reservation reservation)
            throws IOException, ServletException {
        try {
            if ("base64".equals(enc)) {
                InputStream decoded = Base64.getMimeDecoder().wrap(in);
                return copyCounting(decoded, out, quota, reservation);
            }
            if ("uuencode".equals(enc)) {
                return copyUuencode(in, out, quota, reservation);
            }
            if ("gzip".equals(enc)) {
                // 2026-12-26 第四轮：gzip/x-gzip（有界：copyCounting 逐块 quota.reserve；解压后大小另由 maxFileSize 校验）
                try (GZIPInputStream gz = new GZIPInputStream(new BufferedInputStream(in))) {
                    return copyCounting(gz, out, quota, reservation);
                } catch (java.util.zip.ZipException e) {
                    throw new ServletException("Invalid Content-Transfer-Encoding (gzip): " + e.getMessage(), e);
                }
            }
            ByteArrayOutputStream sink = new ByteArrayOutputStream(BUFFER_SIZE);
            copyQuotedPrintable(in, sink);
            byte[] bytes = sink.toByteArray();
            quota.reserve(bytes.length);
            reservation.add(bytes.length);
            out.write(bytes);
            return bytes.length;
        } catch (IllegalArgumentException e) {
            throw new ServletException("Invalid Content-Transfer-Encoding (" + enc + "): " + e.getMessage(), e);
        }
    }

    private static long copyCounting(InputStream in, OutputStream out, SpillQuota quota,
                                     MultipartSpillTracker.Reservation reservation)
            throws IOException, ServletException {
        byte[] buf = new byte[BUFFER_SIZE];
        long total = 0;
        int n;
        try {
            while ((n = in.read(buf)) > 0) {
                quota.reserve(n);
                reservation.add(n);
                out.write(buf, 0, n);
                total += n;
            }
        } catch (IllegalArgumentException e) {
            throw new ServletException("Invalid Content-Transfer-Encoding (base64): " + e.getMessage(), e);
        }
        return total;
    }

    /** quoted-printable 流式解码（宽松：非法转义按字面保留；`=\\r\\n` / `=\\n` 为软换行）。 */
    private static void copyQuotedPrintable(InputStream in, OutputStream out) throws IOException {
        int b;
        while ((b = in.read()) >= 0) {
            if (b != '=') {
                out.write(b);
                continue;
            }
            int c1 = in.read();
            if (c1 < 0) {
                out.write('=');
                break;
            }
            if (c1 == '\n') {
                continue; // 软换行
            }
            if (c1 == '\r') {
                int c2 = in.read();
                if (c2 == '\n') {
                    continue; // 软换行
                }
                out.write('=');
                out.write(c1);
                if (c2 >= 0) {
                    out.write(c2);
                } else {
                    break;
                }
                continue;
            }
            int hi = Character.digit((char) c1, 16);
            if (hi < 0) {
                out.write('=');
                out.write(c1);
                continue;
            }
            int c2 = in.read();
            if (c2 < 0) {
                out.write('=');
                out.write(c1);
                break;
            }
            int lo = Character.digit((char) c2, 16);
            if (lo < 0) {
                out.write('=');
                out.write(c1);
                out.write(c2);
                continue;
            }
            out.write((hi << 4) | lo);
        }
    }

    /**
     * uuencode（RFC 1521 §5.2 / {@code x-uuencode}）流式解码：逐行把 6-bit 字符还原为字节写到 out；返回解码后字节数。
     *
     * <p>格式：可选 {@code begin <mode> <name>} 头行；数据行首字符为长度 {@code (c - 0x20) & 0x3F}（0..63，` ` 与
     * `` ` `` 均为 0），后接 {@code ceil(len/3)} 组、每组 4 个 6-bit 字符（0x20..0x60）；可选 {@code end} 尾行。
     * 缺 begin / end 时按纯数据行 / 文件结束处理；行尾 CRLF 或 LF。数据行过短、长度字符或编码字符越界、
     * 单行超长 → {@code ServletException("Invalid Content-Transfer-Encoding (uuencode): ...")}；
     * {@code end} 之后的内容忽略（epilogue）。quota / reservation 非 null 时按写出字节预留落盘配额。</p>
     */
    private static long copyUuencode(InputStream in, OutputStream out, SpillQuota quota,
                                     MultipartSpillTracker.Reservation reservation)
            throws IOException, ServletException {
        long total = 0;
        boolean sawBegin = false;
        boolean ended = false;
        while (!ended) {
            byte[] line = readUuLine(in);
            if (line == null) {
                break;
            }
            String probe = new String(line, StandardCharsets.ISO_8859_1).strip();
            if (probe.equalsIgnoreCase("end")) {
                ended = true;
                continue;
            }
            if (!sawBegin && probe.regionMatches(true, 0, "begin ", 0, 6)) {
                sawBegin = true;
                continue;
            }
            if (probe.isEmpty()) {
                continue; // 空行（空文件 / 行间空白）：不产出字节
            }
            int first = line[0] & 0xFF;
            if (first < 0x20 || first > 0x60) {
                throw invalidUu("invalid length character 0x" + Integer.toHexString(first));
            }
            int count = (first - 0x20) & 0x3F;
            if (count == 0) {
                continue; // 零长度行（空文件或以「 ` 」结尾）：不产出字节
            }
            int groups = (count + 2) / 3;
            int need = groups * 4;
            if (line.length - 1 < need) {
                throw invalidUu("truncated data line (length " + count + ", expected " + need
                        + " encoded chars, got " + Math.max(0, line.length - 1) + ")");
            }
            byte[] decoded = new byte[groups * 3];
            int produced = 0;
            int pos = 1;
            for (int g = 0; g < groups; g++) {
                int v0 = uuValue(line, pos++);
                int v1 = uuValue(line, pos++);
                int v2 = uuValue(line, pos++);
                int v3 = uuValue(line, pos++);
                decoded[produced++] = (byte) ((v0 << 2) | (v1 >> 4));
                decoded[produced++] = (byte) (((v1 & 0x0F) << 4) | (v2 >> 2));
                decoded[produced++] = (byte) (((v2 & 0x03) << 6) | v3);
            }
            int n = Math.min(count, produced);
            if (n > 0) {
                if (quota != null) {
                    quota.reserve(n);
                    reservation.add(n);
                }
                out.write(decoded, 0, n);
                total += n;
            }
        }
        return total;
    }

    /** uuencode 单个 6-bit 字符 → 0..63；仅接受 0x20..0x60（` `..`` ` ``），越界 → ServletException。 */
    private static int uuValue(byte[] line, int index) throws ServletException {
        int c = line[index] & 0xFF;
        if (c < 0x20 || c > 0x60) {
            throw invalidUu("invalid encoded character 0x" + Integer.toHexString(c) + " at column " + index);
        }
        return (c - 0x20) & 0x3F;
    }

    /** 读一行 uuencode 文本（到 `\\n` 为止；去掉行尾 `\\r`；EOF 无换行也返回该行；无数据 → null）。 */
    private static byte[] readUuLine(InputStream in) throws IOException, ServletException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        int b;
        boolean any = false;
        while ((b = in.read()) >= 0) {
            any = true;
            if (b == '\n') {
                break;
            }
            if (buf.size() >= MAX_UU_LINE_BYTES) {
                throw invalidUu("data line exceeds " + MAX_UU_LINE_BYTES + " bytes");
            }
            buf.write(b);
        }
        if (!any) {
            return null;
        }
        byte[] line = buf.toByteArray();
        if (line.length > 0 && line[line.length - 1] == '\r') {
            return Arrays.copyOf(line, line.length - 1);
        }
        return line;
    }

    private static ServletException invalidUu(String detail) {
        return new ServletException("Invalid Content-Transfer-Encoding (uuencode): " + detail);
    }

    // ==================================================================
    // 落盘目录 / 权限
    // ==================================================================

    /** 落盘目录：location（已由 RequestImpl 回退到 tempdir）→ 规范化/绝对化；不存在则创建。 */
    private static Path spillDirectory(String location) throws IOException {
        Path dir = (location == null || location.isBlank())
                ? Path.of(System.getProperty("java.io.tmpdir", "."))
                : Path.of(location);
        dir = dir.toAbsolutePath().normalize();
        Files.createDirectories(dir);
        return dir;
    }

    /** 临时文件权限收敛为仅属主可读写（POSIX 600；非 POSIX 文件系统忽略）。 */
    private static void restrictPermissions(Path file) throws IOException {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // 非 POSIX 平台：沿用平台默认权限
        }
    }

    // ==================================================================
    // Content-Type / 头部 / 参数
    // ==================================================================

    /** 从 Content-Type 中提取 boundary（任意 {@code multipart/*}；支持引号）。 */
    static String boundaryOf(String contentType) {
        if (contentType == null) {
            return null;
        }
        String ct = contentType.trim();
        if (!ct.toLowerCase(Locale.ROOT).startsWith("multipart/")) {
            return null;
        }
        for (String param : splitOutsideQuotes(ct, ';')) {
            String p = param.trim();
            if (p.toLowerCase(Locale.ROOT).startsWith("boundary=")) {
                String v = p.substring("boundary=".length()).trim();
                return unquote(v);
            }
        }
        return null;
    }

    private static Map<String, List<String>> parseHeaders(String block) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        for (String line : block.split("\r?\n")) {
            if (line.isEmpty()) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            map.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
        }
        return map;
    }

    private static String firstHeader(Map<String, List<String>> headers, String name) {
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey().equalsIgnoreCase(name)) {
                List<String> v = e.getValue();
                return v == null || v.isEmpty() ? null : v.get(0);
            }
        }
        return null;
    }

    /** 解析 Content-Disposition 的参数（如 name / filename / filename*）。 */
    private static String dispositionParam(String disposition, String param) {
        if (disposition == null) {
            return null;
        }
        for (String p : splitOutsideQuotes(disposition, ';')) {
            int eq = p.indexOf('=');
            if (eq < 0) {
                continue;
            }
            String k = p.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            if (!k.equals(param)) {
                continue;
            }
            return unquote(p.substring(eq + 1).trim());
        }
        return null;
    }

    private static List<String> splitOutsideQuotes(String s, char sep) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' && (i == 0 || s.charAt(i - 1) != '\\')) {
                inQuote = !inQuote;
            }
            if (c == sep && !inQuote) {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString());
        return out;
    }

    private static String unquote(String v) {
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            String inner = v.substring(1, v.length() - 1);
            return inner.replace("\\\"", "\"").replace("\\\\", "\\");
        }
        return v;
    }

    /** RFC 5987：{@code UTF-8''%E4%B8%AD...} → 解码字符串。 */
    private static String decode5987(String value) {
        String v = value;
        int idx = v.indexOf("''");
        String charset = "UTF-8";
        if (idx >= 0) {
            String cs = v.substring(0, idx).trim();
            if (!cs.isEmpty()) {
                charset = cs;
            }
            v = v.substring(idx + 2);
        }
        try {
            return java.net.URLDecoder.decode(v.replace("+", "%2B"), Charset.forName(charset));
        } catch (RuntimeException e) {
            return v;
        }
    }
}
