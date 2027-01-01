package com.openweb.owc.waf;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * WAF 事件日志（{@code logs/waf.log}，JSONL，一行一事件；默认脱敏/不记参数值与 body）。
 *
 * <p>字段：ts、requestId、clientIp、method、path、context、ruleId、ruleFamily、severity、msg、score、
 * action（detected/blocked/error）、mode、phase、matchedVar（仅变量名）、ruleVersion、engine；
 * 可选（显式 opt-in）：query（waf.log.includeQuery）、bodyPreview（waf.log.includeBodyBytes）。</p>
 *
 * <p><b>按大小轮转</b>（{@code waf.log.maxBytes}，默认 10 MiB；{@code waf.log.keepFiles}，默认 5 份）：
 * 写入前若「当前文件大小 + 本行」超过上限且当前文件非空 → 关闭当前文件、把历史依次后移
 * （{@code waf.log.1} 最新 … {@code waf.log.<keepFiles>} 最旧，超出份数删除）、当前文件改名为 {@code waf.log.1}，
 * 然后新建当前文件继续写。启动（首次写入）时若已有文件已达上限也会先轮转。轮转失败不致命（告警后继续追加，
 * 不让日志写入永久停摆）；保留份数为 0 时只丢弃旧文件、不保留备份。单行超过上限时独占一个文件（不丢弃事件）。</p>
 */
public final class WafEventLogger {

    private static final Logger LOG = LoggerFactory.getLogger(WafEventLogger.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter TS = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    /** 默认单文件上限：10 MiB。 */
    public static final long DEFAULT_MAX_BYTES = 10L * 1024 * 1024;
    /** 默认保留的历史份数。 */
    public static final int DEFAULT_KEEP_FILES = 5;
    /** 保留份数硬上限（防止配置成无限保留）。 */
    public static final int MAX_KEEP_FILES = 1000;

    private final Path file;
    private final boolean enabled;
    private final boolean includeQuery;
    private final int includeBodyBytes;
    private final long maxBytes;
    private final int keepFiles;
    private final Object lock = new Object();
    private BufferedWriter writer;
    /** 当前文件已写字节数（首次打开时从磁盘文件大小初始化）。 */
    private long currentSize;
    private long rotations;
    private boolean failed;

    public WafEventLogger(Path file, boolean enabled, boolean includeQuery, int includeBodyBytes) {
        this(file, enabled, includeQuery, includeBodyBytes, DEFAULT_MAX_BYTES, DEFAULT_KEEP_FILES);
    }

    public WafEventLogger(Path file, boolean enabled, boolean includeQuery, int includeBodyBytes,
                          long maxBytes, int keepFiles) {
        this.file = file;
        this.enabled = enabled;
        this.includeQuery = includeQuery;
        this.includeBodyBytes = Math.max(0, includeBodyBytes);
        this.maxBytes = maxBytes <= 0 ? DEFAULT_MAX_BYTES : maxBytes;
        this.keepFiles = keepFiles < 0 ? DEFAULT_KEEP_FILES : Math.min(keepFiles, MAX_KEEP_FILES);
    }

    public boolean enabled() {
        return enabled;
    }

    /** 单文件大小上限（字节）。 */
    public long maxBytes() {
        return maxBytes;
    }

    /** 保留的历史份数。 */
    public int keepFiles() {
        return keepFiles;
    }

    /** 已发生的轮转次数（测试/状态观测用）。 */
    public long rotationCount() {
        synchronized (lock) {
            return rotations;
        }
    }

    /** 写一条事件（失败不抛出；首次失败记 WARN）。 */
    public void log(Map<String, Object> event) {
        if (!enabled || file == null || failed) {
            return;
        }
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("ts", OffsetDateTime.now().format(TS));
        e.putAll(event);
        String line;
        try {
            line = MAPPER.writeValueAsString(e);
        } catch (Exception ex) {
            return;
        }
        // 预计算本行字节数（UTF-8 + 换行），用于写入前判断是否会超限
        long lineBytes = (long) line.getBytes(StandardCharsets.UTF_8).length + 1L;
        synchronized (lock) {
            if (failed) {
                return;
            }
            try {
                if (writer == null) {
                    openWriter();
                }
                if (currentSize > 0 && currentSize + lineBytes > maxBytes) {
                    try {
                        rotate();
                    } catch (IOException | RuntimeException rex) {
                        // 轮转失败不致命：告警后继续追加到当前文件（至少不让日志永久停摆）。
                        LOG.warn("WAF event log rotation failed ({}): {}; continue appending", file, rex.toString());
                        closeWriter();
                    }
                    openWriter();
                }
                writer.write(line);
                writer.newLine();
                writer.flush();
                currentSize += lineBytes;
            } catch (IOException | RuntimeException ex) {
                failed = true;
                LOG.warn("WAF event log write failed ({}): {}", file, ex.toString());
            }
        }
    }

    /** 打开当前文件（追加）；以现有文件大小初始化 currentSize（启动/首次写入时已超限 → 首次写入前轮转）。 */
    private void openWriter() throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        try {
            currentSize = Files.size(file);
        } catch (IOException ex) {
            currentSize = 0;
        }
    }

    /**
     * 按大小轮转：关闭当前文件 → 历史后移（.1→.2 …，删除超出 keepFiles 的最旧份）→ 当前 → .1；
     * keepFiles=0 时直接删除旧文件（只保留当前文件）。失败抛 IOException（由调用方告警并继续追加）。
     */
    private void rotate() throws IOException {
        closeWriter();
        Path target = file.toAbsolutePath();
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
        currentSize = 0;
        rotations++;
        LOG.debug("WAF event log rotated: file={}, keepFiles={}, rotations={}", file, keepFiles, rotations);
    }

    private void closeWriter() {
        if (writer != null) {
            try {
                writer.close();
            } catch (IOException ignored) {
                // ignore
            }
            writer = null;
        }
    }

    /** 第 i 份历史文件：{@code <file>.<i>}（.1 最新）。 */
    private static Path backup(Path target, int i) {
        return target.resolveSibling(target.getFileName().toString() + "." + i);
    }

    public void close() {
        synchronized (lock) {
            closeWriter();
        }
    }
}
