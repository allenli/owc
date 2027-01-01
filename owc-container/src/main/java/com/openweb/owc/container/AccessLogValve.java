package com.openweb.owc.container;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.servlet.RequestImpl;
import com.openweb.owc.servlet.ResponseImpl;
import com.openweb.owc.security.SensitiveDataMasker;

/**
 * 访问日志 Valve（CLF / combined / pattern）。
 *
 * <p>放在 Engine Pipeline 最前：调用下游（Host→Context→Servlet）后记录
 * {@code remoteAddr ident user [time] "METHOD uri PROTOCOL" status bytes ... duration}。
 * 写失败绝不阻断业务请求（仅 debug 日志）。</p>
 *
 * <p><b>按大小轮转</b>（opt-in，默认关闭）：仅当构造时 {@code rotateSizeMb > 0} 才启用。
 * 写一行前若「当前文件字节数 + 本行字节数」超过阈值且当前文件非空 → 关闭当前文件，历史文件依次后移
 * （{@code access.log.1} 最新 … {@code access.log.<keepFiles>} 最旧，超出份数的删除），
 * 当前文件改名为 {@code access.log.1}，然后重新打开当前文件写入。启动（首次写入）时若已有文件已超限
 * 也会先轮转。大小按 UTF-8 字节统计（含换行符）。轮转失败仅告警并继续追加到当前文件（不阻断请求，
 * 不让日志停摆）；单行超过阈值时仍完整写入而不丢弃（该行独占一个文件，下一次写入再轮转）。
 * 关闭轮转（{@code rotateSizeMb <= 0}）时行为与旧版一致。</p>
 */
public final class AccessLogValve implements Valve {

    private static final Logger LOG = LoggerFactory.getLogger(AccessLogValve.class);

    /** 1 MiB 字节数（{@code rotateSizeMb} 的单位）。 */
    private static final long MIB = 1024L * 1024L;
    /** 默认保留的历史文件份数（旧 2 参构造与负数 {@code keepFiles} 的回落值）。 */
    public static final int DEFAULT_KEEP_FILES = 5;
    /** {@code keepFiles} 硬上限（防止配置成无限保留）。 */
    public static final int MAX_KEEP_FILES = 1000;
    /** 平台换行符（{@code BufferedWriter.newLine()}）的 UTF-8 字节数，用于精确统计本行大小。 */
    private static final int NEWLINE_BYTES =
            System.lineSeparator().getBytes(StandardCharsets.UTF_8).length;

    /** Common Log Format。 */
    public static final String CLF = "%h %l %u %t \"%r\" %>s %b";
    /** Combined Log Format（CLF + Referer + User-Agent）。 */
    public static final String COMBINED = CLF + " \"%{Referer}i\" \"%{User-Agent}i\"";

    private static final DateTimeFormatter CLF_TIME =
            DateTimeFormatter.ofPattern("dd/MMM/yyyy:HH:mm:ss Z", Locale.US);

    private final Path logFile;
    private final String template;
    /** 单文件轮转阈值（字节）；<=0 表示关闭轮转。 */
    private final long rotateBytes;
    /** 最多保留的历史文件份数（.1 … .N）；0 表示轮转时丢弃旧文件、只留当前文件。 */
    private final int keepFiles;
    private volatile Valve next;
    private BufferedWriter writer;
    /** 当前文件已写字节数（首次打开时从磁盘文件大小初始化）。 */
    private long currentSize;
    private long rotations;

    /**
     * @param logFile 访问日志文件（不存在自动创建）
     * @param pattern "clf" / "combined" / 自定义 pattern（%h %l %u %t %r %>s %s %b %D %T %m %U %q %H %{Header}i）
     */
    public AccessLogValve(Path logFile, String pattern) {
        this(logFile, pattern, 0L, DEFAULT_KEEP_FILES);
    }

    /**
     * 带按大小轮转的构造（opt-in）。
     *
     * @param logFile      访问日志文件（不存在自动创建）
     * @param pattern      "clf" / "combined" / 自定义 pattern
     * @param rotateSizeMb 单文件轮转阈值（MiB，1 MiB = 1024*1024 字节）；{@code <= 0} 关闭轮转（默认行为）
     * @param keepFiles    最多保留的历史文件份数（{@code access.log.1} … {@code access.log.<keepFiles>}）；
     *                     {@code >= 1}；0 表示轮转时丢弃旧文件、只保留当前文件；负数回落默认 5，
     *                     超过 {@value #MAX_KEEP_FILES} 按上限处理
     */
    public AccessLogValve(Path logFile, String pattern, long rotateSizeMb, int keepFiles) {
        this(logFile, pattern, rotateSizeMb, keepFiles, true);
    }

    /**
     * 包级可见：以字节指定轮转阈值（便于测试精确边界；公开 4 参构造以 MiB 为单位）。
     */
    static AccessLogValve withRotateBytes(Path logFile, String pattern, long rotateBytes, int keepFiles) {
        return new AccessLogValve(logFile, pattern, Math.max(0L, rotateBytes), keepFiles, false);
    }

    private AccessLogValve(Path logFile, String pattern, long rotateSize, int keepFiles, boolean sizeInMiB) {
        this.logFile = logFile;
        String p = pattern == null || pattern.isBlank() ? "combined" : pattern.trim();
        if ("clf".equalsIgnoreCase(p) || "common".equalsIgnoreCase(p)) {
            this.template = CLF;
        } else if ("combined".equalsIgnoreCase(p)) {
            this.template = COMBINED;
        } else {
            this.template = p;
        }
        this.rotateBytes = sizeInMiB ? mbToBytes(rotateSize) : Math.max(0L, rotateSize);
        this.keepFiles = keepFiles < 0 ? DEFAULT_KEEP_FILES : Math.min(keepFiles, MAX_KEEP_FILES);
    }

    private static long mbToBytes(long rotateSizeMb) {
        if (rotateSizeMb <= 0L) {
            return 0L;
        }
        return rotateSizeMb > Long.MAX_VALUE / MIB ? Long.MAX_VALUE : rotateSizeMb * MIB;
    }

    public Path logFile() {
        return logFile;
    }

    public String template() {
        return template;
    }

    public boolean isEnabled() {
        return logFile != null;
    }

    /** 单文件轮转阈值（字节）；0 表示未启用轮转。 */
    public long rotateBytes() {
        return rotateBytes;
    }

    /** 最多保留的历史文件份数。 */
    public int keepFiles() {
        return keepFiles;
    }

    /** 已发生的轮转次数（测试/状态观测用）。 */
    public synchronized long rotationCount() {
        return rotations;
    }

    @Override
    public Valve next() {
        return next;
    }

    @Override
    public void setNext(Valve valve) {
        this.next = valve;
    }

    @Override
    public void invoke(RequestImpl request, ResponseImpl response) throws Exception {
        long startNanos = System.nanoTime();
        // R7-CONT-01（2026-12-26）：完成回调触发时，请求可能已被 ERROR / ASYNC 派发改写
        // requestURI/queryString（指向错误页或 async 目标）。访问日志记录的是「原始请求」，
        // 因此在进入下游前捕获原始 URI + query，供完成回调渲染 %r/%U/%q 使用。
        final String originalRequestUri = request.getRequestURI();
        final String originalQueryString = request.getQueryString();
        // 访问日志不能在 pipeline 返回时立即记录：异步请求（startAsync）此时可能尚未写状态/响应体/完成，
        // 错误页/异常映射也在 pipeline 之后发生。注册请求结束回调，由 ContainerAdapter 在异步完成
        // （awaitAsyncCompletion）、错误页派发与最终响应提交之后调用 → 记录最终 status/bytes/耗时。
        request.addCompletionHook(() -> {
            try {
                log(request, response, startNanos, originalRequestUri, originalQueryString);
            } catch (Throwable t) {
                LOG.debug("access log failed: {}", t.toString());
            }
        });
        Valve downstream = next;
        if (downstream != null) {
            downstream.invoke(request, response);
        }
    }

    // ------------------------------------------------------------------

    private void log(RequestImpl request, ResponseImpl response, long startNanos,
                     String originalRequestUri, String originalQueryString) {
        long durationMicros = Math.max(0L, (System.nanoTime() - startNanos) / 1000L);
        String line = format(template, request, response, durationMicros, originalRequestUri, originalQueryString);
        append(line);
    }

    static String format(String pattern, RequestImpl request, ResponseImpl response, long durationMicros) {
        return format(pattern, request, response, durationMicros, request.getRequestURI(), request.getQueryString());
    }

    static String format(String pattern, RequestImpl request, ResponseImpl response, long durationMicros,
                         String requestUri, String queryString) {
        StringBuilder sb = new StringBuilder(pattern.length() + 64);
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c != '%') {
                sb.append(c);
                continue;
            }
            if (++i >= pattern.length()) {
                break;
            }
            char token = pattern.charAt(i);
            if (token == '{') {
                int close = pattern.indexOf('}', i);
                if (close < 0) {
                    sb.append('%').append(token);
                    continue;
                }
                String name = pattern.substring(i + 1, close);
                char kind = close + 1 < pattern.length() ? pattern.charAt(close + 1) : 'i';
                if (kind == 'i' || kind == 'o') {
                    // R7-CONT-01 附带（m5）：%{Header}o 读响应头（此前误读请求头）；%{Header}i 读请求头。
                    String value = kind == 'o' ? response.getHeader(name) : request.getHeader(name);
                    sb.append(value == null || value.isEmpty() ? "-" : SensitiveDataMasker.maskHeader(name, value));
                } else {
                    sb.append('-');
                }
                i = close + 1;
                continue;
            }
            if (token == '>') {
                if (i + 1 < pattern.length() && pattern.charAt(i + 1) == 's') {
                    sb.append(response.getStatus());
                    i++;
                } else {
                    sb.append('-');
                }
                continue;
            }
            switch (token) {
                case 'h' -> sb.append(nonEmpty(request.getRemoteAddr()));
                case 'l' -> sb.append('-');
                case 'u' -> sb.append(nonEmpty(request.getRemoteUser()));
                case 't' -> sb.append('[').append(CLF_TIME.format(ZonedDateTime.now())).append(']');
                case 'r' -> sb.append(request.getMethod()).append(' ')
                        .append(nonEmpty(requestUri))
                        .append(querySuffix(SensitiveDataMasker.maskQuery(queryString))).append(' ')
                        .append(request.getProtocol());
                case 's' -> sb.append(response.getStatus());
                case 'b' -> {
                    // sendfile（2026-12-25）：文件体不占内存，字节数取 fileBodyLength
                    // 流式响应（2026-12-26）：body 中已发字节会被取走 → 先刷 Writer 再取累计写入总字节数
                    // （非流式路径保持原有 bodyBytes() 语义不变）
                    long bytes;
                    if (response.hasFileBody()) {
                        bytes = response.fileBodyLength();
                    } else if (response.isStreamingActive()) {
                        response.flushWriter();
                        bytes = response.totalBodyBytes();
                    } else {
                        byte[] body = response.bodyBytes();
                        bytes = body == null ? 0 : body.length;
                    }
                    sb.append(bytes == 0 ? "-" : String.valueOf(bytes));
                }
                case 'D' -> sb.append(durationMicros);
                case 'T' -> sb.append(durationMicros / 1_000_000L);
                case 'm' -> sb.append(request.getMethod());
                case 'U' -> sb.append(nonEmpty(requestUri));
                case 'q' -> sb.append(queryString == null || queryString.isEmpty()
                        ? "" : "?" + SensitiveDataMasker.maskQuery(queryString));
                case 'H' -> sb.append(request.getProtocol());
                default -> sb.append('%').append(token);
            }
        }
        return sb.toString();
    }

    private static String querySuffix(String query) {
        return query == null || query.isEmpty() ? "" : "?" + query;
    }

    private static String nonEmpty(String value) {
        return value == null || value.isEmpty() ? "-" : value;
    }

    /**
     * 写一行访问日志（包级可见便于测试；同步保证单写者，轮转与关闭互斥）。
     * 写失败仅 debug 日志，绝不抛出/阻断业务请求；轮转失败告警后继续追加当前文件。
     */
    synchronized void append(String line) {
        try {
            // 默认关闭轮转时不额外编码/统计字节，保持旧路径开销不变。
            long lineSize = rotateBytes > 0L
                    ? (long) line.getBytes(StandardCharsets.UTF_8).length + NEWLINE_BYTES
                    : 0L;
            if (writer == null) {
                openWriter();
            }
            if (exceedsThreshold(lineSize)) {
                try {
                    rotate();
                } catch (IOException | RuntimeException rex) {
                    // 轮转失败不致命：告警后继续追加到当前文件（至少不让日志永久停摆）。
                    LOG.warn("access log rotation failed [{}]: {}; continue appending", logFile, rex.toString());
                    closeWriter();
                }
                openWriter();
            }
            writer.write(line);
            writer.newLine();
            writer.flush();
            if (rotateBytes > 0L) {
                currentSize += lineSize;
            }
        } catch (IOException e) {
            LOG.debug("access log write failed [{}]: {}", logFile, e.toString());
        }
    }

    /** 写前判断：当前文件非空且加上本行会超过阈值（避免溢出，也避免空文件反复轮转）。 */
    private boolean exceedsThreshold(long lineSize) {
        return rotateBytes > 0L && currentSize > 0L
                && (currentSize >= rotateBytes || lineSize > rotateBytes - currentSize);
    }

    /** 打开当前文件（追加）；以现有文件大小初始化 currentSize（启动时已超限则首次写入前轮转）。 */
    private void openWriter() throws IOException {
        if (logFile.getParent() != null) {
            Files.createDirectories(logFile.getParent());
        }
        writer = Files.newBufferedWriter(logFile, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
        if (rotateBytes > 0L) {
            try {
                currentSize = Files.size(logFile);
            } catch (IOException ex) {
                currentSize = 0L;
            }
        } else {
            currentSize = 0L;
        }
    }

    /**
     * 按大小轮转：关闭当前文件 → 历史后移（.1→.2 …，删除超出 keepFiles 的最旧份）→ 当前 → .1；
     * keepFiles=0 时删除旧当前文件（只保留轮转后的当前文件，不保留备份）。失败抛 IOException
     * （由调用方告警并继续追加）。
     */
    private void rotate() throws IOException {
        closeWriter();
        Path target = logFile.toAbsolutePath();
        if (keepFiles <= 0) {
            Files.deleteIfExists(target);
        } else {
            Files.deleteIfExists(backup(target, keepFiles));
            for (int i = keepFiles - 1; i >= 1; i--) {
                Path src = backup(target, i);
                if (Files.exists(src)) {
                    Files.move(src, backup(target, i + 1), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            if (Files.exists(target)) {
                Files.move(target, backup(target, 1), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        currentSize = 0L;
        rotations++;
        LOG.debug("access log rotated: file={}, keepFiles={}, rotations={}", logFile, keepFiles, rotations);
    }

    /** 第 i 份历史文件：{@code <file>.<i>}（.1 最新）。 */
    private static Path backup(Path target, int i) {
        return target.resolveSibling(target.getFileName().toString() + "." + i);
    }

    private void closeWriter() {
        if (writer != null) {
            try {
                writer.close();
            } catch (IOException ignored) {
                // best effort
            }
            writer = null;
        }
    }

    /** 关闭日志写入器（服务器停止时调用；幂等）。 */
    public synchronized void close() {
        closeWriter();
        currentSize = 0L;
    }
}
