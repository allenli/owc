package com.openweb.owc.waf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 运行期开关/模式持久态（{@code conf/waf/state.json}，权限 600）。
 *
 * <p>由 {@code owc-cli waf enable|disable|mode}（管理 API）写入；覆盖 server.json 的启动默认
 * {@code waf.enabled}/{@code waf.mode}；{@code owc-cli waf reset} 删除 → 回 server.json 默认。</p>
 */
public final class WafStateStore {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private WafStateStore() {
    }

    /** 持久态：字段可空（null = 未覆盖，沿用 server.json）；ruleset 为更新后的生效规则集名（目录名）。 */
    public record State(Boolean enabled, WafMode mode, String ruleset) {
        public static final State EMPTY = new State(null, null, null);

        public boolean isEmpty() {
            return enabled == null && mode == null && (ruleset == null || ruleset.isBlank());
        }
    }

    public static State load(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return State.EMPTY;
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            @SuppressWarnings("unchecked")
            Map<String, Object> map = MAPPER.readValue(text, LinkedHashMap.class);
            Boolean enabled = map.get("enabled") instanceof Boolean b ? b : null;
            WafMode mode = null;
            if (map.get("mode") instanceof String s) {
                mode = WafMode.parse(s, null);
            }
            String ruleset = map.get("ruleset") instanceof String rs && !rs.isBlank() ? rs : null;
            return new State(enabled, mode, ruleset);
        } catch (Exception e) {
            return State.EMPTY;
        }
    }

    /** 原子写（临时文件 + move），POSIX 600。 */
    public static void save(Path file, State state) throws IOException {
        if (file == null) {
            return;
        }
        Path dir = file.toAbsolutePath().getParent();
        if (dir != null) {
            boolean created = !Files.exists(dir);
            Files.createDirectories(dir);
            if (created) {
                // 2026-12-28 裸机跨平台实测（Ubuntu 默认 umask 0002）：运行期首次启用 WAF 时
                // Files.createDirectories 会建出 0775（组可写）→ owc check W-06 自检失败（应 700/750）。
                // OWC 自己创建的 WAF 目录显式收紧到 0750（组/其他不可写）；已存在的目录不改动用户权限。
                try {
                    Files.setPosixFilePermissions(dir, EnumSet.of(
                            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_READ,
                            PosixFilePermission.GROUP_EXECUTE));
                } catch (UnsupportedOperationException | IOException ignored) {
                    // 非 POSIX 文件系统（Windows）忽略
                }
            }
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", state.enabled());
        map.put("mode", state.mode() == null ? null : state.mode().id());
        map.put("ruleset", state.ruleset() == null || state.ruleset().isBlank() ? null : state.ruleset());
        byte[] bytes = MAPPER.writeValueAsString(map).getBytes(StandardCharsets.UTF_8);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, bytes);
        try {
            Files.setPosixFilePermissions(tmp, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 POSIX 文件系统（Windows）忽略
        }
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    public static void clear(Path file) throws IOException {
        if (file != null) {
            Files.deleteIfExists(file);
        }
    }

    public static Set<PosixFilePermission> readPerms(Path file) {
        try {
            return Files.getPosixFilePermissions(file);
        } catch (Exception e) {
            return null;
        }
    }
}
