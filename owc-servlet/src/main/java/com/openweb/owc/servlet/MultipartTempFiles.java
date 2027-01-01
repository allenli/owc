package com.openweb.owc.servlet;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Multipart 自动落盘临时文件（{@code owc_mp_*.tmp}）的启动清扫工具（2026-12-26，OWC-DESIGN-012 §8）。
 *
 * <p>请求正常结束 / 解析失败 / 异步完成时临时文件由容器清理（{@code PartImpl.cleanupSpill()}）；
 * 进程被强制 kill 时可能残留。本工具提供按 mtime 的过期清扫：</p>
 * <ul>
 *   <li>{@link #sweepStale(Path, long)}：显式清扫一个目录（删除 {@code owc_mp_*.tmp} 中
 *       {@code lastModified < now - maxAgeMillis} 的普通文件；符号链接/目录不删）；</li>
 *   <li>{@link #sweepStaleOnce(Path)}：同一目录每个 JVM 只清扫一次（用于启动/首次使用的兜底清扫；
 *       阈值取 {@link MultipartSettings#tempSweepMaxAgeMillis()}，{@code <= 0} 时禁用）；</li>
 *   <li>容器启动时（{@code ContainerAdapter} 构造）对 {@code java.io.tmpdir} 调用一次；每个
 *       multipart 请求首次使用其 {@code location} 时再对 location 调用一次（覆盖自定义落盘目录）。</li>
 * </ul>
 *
 * <p>安全性：只删「修改时间早于阈值」的文件。正在写入的落盘 part 会随写入持续更新 mtime，
 * 且阈值默认 1 小时；启动时没有在途请求，因此不会误删正在使用的文件。不跟随符号链接。</p>
 */
public final class MultipartTempFiles {

    private MultipartTempFiles() {
    }

    /** 自动落盘临时文件前缀（与 {@link PartImpl#SPILL_PREFIX} 一致）。 */
    public static final String PREFIX = "owc_mp_";
    /** 自动落盘临时文件后缀。 */
    public static final String SUFFIX = ".tmp";

    /** 已清扫过的目录（绝对规范化路径）；同一 JVM 每个目录只做一次兜底清扫。 */
    private static final Map<String, Boolean> SWEPT = new ConcurrentHashMap<>();

    /**
     * 清扫目录下过期的 {@code owc_mp_*.tmp} 临时文件。
     *
     * @param directory    目标目录（不存在/非目录 → 返回 0）
     * @param maxAgeMillis 过期阈值（毫秒）；{@code <= 0} → 禁用清扫，返回 0
     * @return 删除的文件数
     */
    public static int sweepStale(Path directory, long maxAgeMillis) {
        if (directory == null || maxAgeMillis <= 0 || !Files.isDirectory(directory)) {
            return 0;
        }
        long cutoff = System.currentTimeMillis() - maxAgeMillis;
        int deleted = 0;
        try (Stream<Path> files = Files.list(directory)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                String name = p.getFileName() == null ? "" : p.getFileName().toString();
                if (!name.startsWith(PREFIX) || !name.endsWith(SUFFIX)) {
                    continue;
                }
                try {
                    if (Files.isSymbolicLink(p) || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                        continue;
                    }
                    FileTime modified = Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS);
                    if (modified.toMillis() < cutoff && Files.deleteIfExists(p)) {
                        deleted++;
                    }
                } catch (IOException | RuntimeException ignored) {
                    // 单文件失败不影响其它文件；下一轮再清理
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // 目录不可读：忽略（不打断启动 / 请求）
        }
        return deleted;
    }

    /**
     * 同一目录每个 JVM 只清扫一次（阈值取 {@link MultipartSettings#tempSweepMaxAgeMillis()}）。
     * 目录不存在时不标记（待目录首次创建后再清扫）。返回删除数。
     */
    public static int sweepStaleOnce(Path directory) {
        long maxAge = MultipartSettings.tempSweepMaxAgeMillis();
        if (directory == null || maxAge <= 0 || !Files.isDirectory(directory)) {
            return 0;
        }
        Path normalized = directory.toAbsolutePath().normalize();
        if (SWEPT.putIfAbsent(normalized.toString(), Boolean.TRUE) != null) {
            return 0;
        }
        return sweepStale(normalized, maxAge);
    }

    /** {@link #sweepStaleOnce(Path)} 的字符串路径版本；非法路径 / 空串 → 0（不抛异常，不打断请求）。 */
    public static int sweepStaleOnce(String location) {
        if (location == null || location.isBlank()) {
            return 0;
        }
        try {
            return sweepStaleOnce(Path.of(location));
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    /**
     * 清空「已清扫目录」记录（仅供测试/嵌入式重新初始化使用；正常请求流程无需调用）。
     */
    static void resetSweepStateForTests() {
        SWEPT.clear();
    }
}
