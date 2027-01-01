package com.openweb.owc.servlet;

/**
 * Multipart 流式上传的 OWC 扩展配置（Servlet 规范无对应项；全部通过 JVM 系统属性可选覆盖）。
 *
 * <p>2026-12-26 新增（OWC-DESIGN-012 §8）。所有 getter 在调用时读取系统属性，便于测试/运维动态覆盖；
 * 未设置或非法值 → 使用默认值（非法值不抛异常，回退默认，避免配置笔误导致请求失败）。</p>
 */
public final class MultipartSettings {

    private MultipartSettings() {
    }

    /**
     * HTTP/1.1 固定 {@code Content-Length} 的 {@code multipart/form-data} 请求是否启用「连接器流式请求体」：
     * 请求头到达后即派发 Servlet，Part 内容边读边写内存/临时文件（不把整个请求体缓冲成 {@code byte[]}）。
     * 默认 {@code true}；设为 {@code false} → 回退到全量缓冲路径（与 2026-12-25 行为一致）。
     */
    public static final String STREAMING_PROPERTY = "owc.multipart.streaming";

    /**
     * 单次请求最多可写入临时落盘文件的字节数（所有 part 合计，含嵌套 part 与解码重写）。
     * 超过 → {@code IllegalStateException}（与 maxFileSize / maxRequestSize 同语义），已落盘文件清理。
     * 默认 64 MiB；{@code <= 0} → 不限制。
     */
    public static final String MAX_SPILL_BYTES_PROPERTY = "owc.multipart.maxSpillBytes";

    /**
     * 整个 JVM（跨并发请求 / 跨 Context）所有在途 multipart 临时落盘文件的总字节上限
     * （2026-12-26，OWC-DESIGN-012 §8.13）。超过 → 该次落盘请求 {@code IllegalStateException}
     * （与 maxSpillBytes / maxFileSize 同语义：如实报错、已落盘文件清理，不静默丢数据）。
     * 默认 256 MiB；{@code <= 0} → 不限制。计数由 {@link MultipartSpillTracker} 维护，
     * 临时文件清理（请求结束 / 解析失败 / {@code Part.delete()}）时归还。
     */
    public static final String MAX_TOTAL_SPILL_BYTES_PROPERTY = "owc.multipart.maxTotalSpillBytes";

    /**
     * 过期临时文件（{@code owc_mp_*.tmp}）清扫阈值（分钟，按 lastModified）：启动/首次使用某目录时，
     * 删除修改时间早于「现在 - 阈值」的文件。默认 60 分钟；{@code <= 0} → 禁用清扫。
     */
    public static final String TEMP_SWEEP_MAX_AGE_MINUTES_PROPERTY = "owc.multipart.tempSweepMaxAgeMinutes";

    /**
     * 嵌套 {@code multipart/mixed} 最大递归深度（顶层 part 为第 1 层）。默认 4；{@code <= 0} → 不解析嵌套
     * （multipart/mixed 的 part 作为普通叶子 part 返回）。超过深度 → {@code IllegalStateException}。
     */
    public static final String MAX_NESTING_DEPTH_PROPERTY = "owc.multipart.maxNestingDepth";

    public static final long DEFAULT_MAX_SPILL_BYTES = 64L * 1024 * 1024;
    public static final long DEFAULT_MAX_TOTAL_SPILL_BYTES = 256L * 1024 * 1024;
    public static final long DEFAULT_TEMP_SWEEP_MAX_AGE_MINUTES = 60L;
    public static final int DEFAULT_MAX_NESTING_DEPTH = 4;

    /** 是否启用 HTTP/1.1 multipart 流式请求体（默认 true）。 */
    public static boolean streamingEnabled() {
        String v = System.getProperty(STREAMING_PROPERTY);
        if (v == null || v.isBlank()) {
            return true;
        }
        return !"false".equalsIgnoreCase(v.trim()) && !"0".equals(v.trim()) && !"off".equalsIgnoreCase(v.trim());
    }

    /** 单次请求落盘总配额（字节）；{@code <= 0} 表示不限制。 */
    public static long maxSpillBytes() {
        long v = longProperty(MAX_SPILL_BYTES_PROPERTY, DEFAULT_MAX_SPILL_BYTES);
        return v <= 0 ? -1L : v;
    }

    /** JVM 级（跨请求 / 跨 Context）落盘临时文件总配额（字节）；{@code <= 0} 表示不限制。 */
    public static long maxTotalSpillBytes() {
        long v = longProperty(MAX_TOTAL_SPILL_BYTES_PROPERTY, DEFAULT_MAX_TOTAL_SPILL_BYTES);
        return v <= 0 ? -1L : v;
    }

    /** 过期临时文件清扫阈值（毫秒）；{@code <= 0} 表示禁用清扫。 */
    public static long tempSweepMaxAgeMillis() {
        long minutes = longProperty(TEMP_SWEEP_MAX_AGE_MINUTES_PROPERTY, DEFAULT_TEMP_SWEEP_MAX_AGE_MINUTES);
        return minutes <= 0 ? -1L : minutes * 60_000L;
    }

    /** 嵌套 multipart 最大深度（顶层 part 深度 1）；{@code <= 0} 表示禁用嵌套解析。 */
    public static int maxNestingDepth() {
        String v = System.getProperty(MAX_NESTING_DEPTH_PROPERTY);
        if (v == null || v.isBlank()) {
            return DEFAULT_MAX_NESTING_DEPTH;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return DEFAULT_MAX_NESTING_DEPTH;
        }
    }

    private static long longProperty(String name, long defaultValue) {
        String v = System.getProperty(name);
        if (v == null || v.isBlank()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
