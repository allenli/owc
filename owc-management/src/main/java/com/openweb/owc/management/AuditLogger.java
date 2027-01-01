package com.openweb.owc.management;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 审计日志：追加写 JSON 行（logs/audit.jsonl），文件权限 600，仅 admin 可经 API 读取。
 */
public final class AuditLogger {

    private final Path file;
    private final boolean enabled;
    private final ObjectMapper mapper = new ObjectMapper();

    public AuditLogger(Path file, boolean enabled) {
        this.file = file;
        this.enabled = enabled;
    }

    public Path file() {
        return file;
    }

    public boolean enabled() {
        return enabled;
    }

    /** 追加一条审计记录（线程安全；失败静默记 stderr，不中断请求）。 */
    public synchronized void append(AuditEntry entry) {
        if (!enabled) {
            return;
        }
        try {
            Files.createDirectories(file.getParent());
            String line = mapper.writeValueAsString(entry.toMap()) + "\n";
            Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
            try {
                Files.setPosixFilePermissions(file, EnumSet.of(
                        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException | IOException ignored) {
                // 非 POSIX 文件系统：跳过权限收紧
            }
        } catch (IOException e) {
            System.err.println("[owc-management] audit write failed: " + e);
        }
    }

    /** 读取最近 limit 条审计记录（按时间先后返回）。 */
    @SuppressWarnings("unchecked")
    public synchronized List<AuditEntry> recent(int limit) {
        List<AuditEntry> result = new ArrayList<>();
        if (!enabled || !Files.isRegularFile(file)) {
            return result;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            int from = Math.max(0, lines.size() - Math.max(0, limit));
            for (int i = from; i < lines.size(); i++) {
                String line = lines.get(i).trim();
                if (line.isEmpty()) {
                    continue;
                }
                try {
                    Map<String, Object> map = mapper.readValue(line, Map.class);
                    result.add(AuditEntry.fromMap(map));
                } catch (Exception ignored) {
                    // 跳过损坏行
                }
            }
        } catch (IOException ignored) {
            // 读取失败返回已读部分
        }
        return result;
    }

    public static AuditEntry entry(String actor, String roles, String remote, String method, String path,
                                   String action, int status, long durationMs, String detail) {
        return new AuditEntry(Instant.now().toString(), actor, roles, remote, method, path,
                action, status, durationMs, detail);
    }
}
