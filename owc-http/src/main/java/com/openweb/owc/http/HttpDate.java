package com.openweb.owc.http;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * HTTP-date 格式化（RFC 9110 IMF-fixdate），按秒缓存格式化结果。
 */
public final class HttpDate {

    /**
     * 2026-12-26 R6 审查 H5：RFC 9110 §5.6.7 的 IMF-fixdate 要求 day 两位补零
     * （{@code Sun, 06 Nov 1994 08:49:37 GMT}）。JDK {@link DateTimeFormatter#RFC_1123_DATE_TIME} 输出
     * {@code Sun, 6 Nov ...}（不补零），不是合法 IMF-fixdate；改用定制格式（Locale.ENGLISH，UTC 由调用方保证）。
     */
    private static final DateTimeFormatter FORMATTER =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.ENGLISH);

    /**
     * 秒缓存（2026-12-26 修复竞态）：旧实现是两个独立 volatile（先写 cachedSecond 再写 cachedValue），
     * 并发读者可能观察到「新 second + 旧 value」；并发跨秒写还会互相覆盖 → 可能返回相邻秒的 Date（±1s）。
     * T2-1 将响应序列化从 1–2 个 Poller 线程扩展到最多 200 个 Worker 线程后该窗口被放大（严格审查实测
     * 61M 次调用中 192 次上一秒 / 23 次下一秒）。改为单一 volatile 不可变 (second, value) 对：读者要么
     * 看到一致的一对，要么按自身 second 重新格式化 → 返回值始终与入参 second 对应（同一 epochMillis 结果确定）。
     */
    private record Cached(long second, String value) {
    }

    private static volatile Cached cache = new Cached(Long.MIN_VALUE, "");

    private HttpDate() {
    }

    public static String format(long epochMillis) {
        long second = Math.floorDiv(epochMillis, 1000L);
        Cached c = cache;
        if (c.second == second) {
            return c.value;
        }
        String value = FORMATTER.format(ZonedDateTime.ofInstant(Instant.ofEpochMilli(second * 1000L), ZoneOffset.UTC));
        cache = new Cached(second, value);
        return value;
    }

    public static String now() {
        return format(System.currentTimeMillis());
    }
}
