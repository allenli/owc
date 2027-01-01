package com.openweb.owc.monitor;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Prometheus text exposition format 0.0.4 formatter（{@code GET /api/v1/metrics/prometheus} 使用）。
 *
 * <p>输入是注册表的扁平快照（{@code owc.http.requests → 12}）。输出规则：</p>
 * <ul>
 *   <li>指标名：按 {@code .}/{@code _} 分段并转 snake_case；已带 {@code owc.} 前缀的保持单前缀 →
 *       {@code owc.http.requests} → {@code owc_http_requests}；无 {@code owc} 前缀的补 {@code owc_}；</li>
 *   <li>计数器（{@link #format} 的 {@code counterNames}；来自 {@link MetricsRegistry#counterNames()}）
 *       追加 {@code _total} 后缀、{@code # TYPE ... counter}；其余为 {@code gauge}；</li>
 *   <li>每个指标输出 {@code # HELP}、{@code # TYPE}、{@code <name> <value>} 三行（无标签；当前快照为扁平
 *       name→value，不携带 per-connector 等标签）；</li>
 *   <li>值：整数型 double 打印为十进制整数，其余用最短 double 表示；NaN / +Inf / -Inf 按 Prometheus 记号输出；</li>
 *   <li>顺序按原始指标名排序（快照本身为 TreeMap），输出确定；末尾带换行。</li>
 * </ul>
 */
public final class PrometheusTextFormatter {

    /** Prometheus text exposition 0.0.4 的标准 Content-Type。 */
    public static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    /** 已知指标的 HELP 文案（未知指标回退为 "OWC metric <原始名>"）。 */
    private static final Map<String, String> HELP = new LinkedHashMap<>();

    static {
        HELP.put(MetricNames.HTTP_REQUESTS, "Total HTTP requests handled by the OWC HTTP connector.");
        HELP.put(MetricNames.HTTP_ERRORS, "Total HTTP responses with status >= 400 (or connector-level errors).");
        HELP.put(MetricNames.HTTP_BYTES_RECEIVED, "Total request body bytes received by the HTTP connector.");
        HELP.put(MetricNames.HTTP_BYTES_SENT, "Total response body bytes sent by the HTTP connector.");
        HELP.put(MetricNames.HTTP_SENDFILE_REQUESTS, "Total responses served via sendfile zero-copy.");
        HELP.put(MetricNames.HTTP_SENDFILE_BYTES, "Total bytes written via sendfile zero-copy.");
        HELP.put(MetricNames.HTTP_REJECTED, "Total HTTP requests rejected by overload/limits.");
        HELP.put(MetricNames.CONNECTIONS_ACTIVE, "Current active HTTP connections.");
        HELP.put(MetricNames.HTTP_WORKERS_ACTIVE, "Current active HTTP worker threads.");
        HELP.put(MetricNames.HTTP_WORKERS_QUEUED, "Current queued HTTP tasks.");
        HELP.put(MetricNames.HTTP_WORKERS_MAX, "Configured maximum HTTP worker threads.");
        HELP.put(MetricNames.HTTP_DRAIN_INFLIGHT, "Current in-flight HTTP requests during graceful drain.");
        HELP.put(MetricNames.HTTP_DRAIN_SECONDS, "Cumulative graceful drain duration in seconds.");
        HELP.put(MetricNames.HTTP_DRAIN_COMPLETED, "Total graceful drains completed with in-flight reaching zero.");
        HELP.put(MetricNames.HTTP_DRAIN_TIMEOUTS, "Total graceful drains that timed out and forced shutdown.");
        HELP.put(MetricNames.ASYNC_ACTIVE, "Current active async (AsyncContext.start) threads.");
        HELP.put(MetricNames.ASYNC_QUEUED, "Current queued async tasks.");
        HELP.put(MetricNames.ASYNC_MAX_THREADS, "Maximum async worker threads.");
        HELP.put(MetricNames.ASYNC_QUEUE_SIZE, "Configured async queue size.");
        HELP.put(MetricNames.ASYNC_POOL_SIZE, "Current async thread pool size.");
        HELP.put(MetricNames.ASYNC_REJECTED, "Total async tasks rejected due to saturation or shutdown.");
        HELP.put(MetricNames.JVM_MEMORY_HEAP_USED, "JVM heap memory used in bytes.");
        HELP.put(MetricNames.JVM_MEMORY_HEAP_COMMITTED, "JVM heap memory committed in bytes.");
        HELP.put(MetricNames.JVM_MEMORY_HEAP_MAX, "JVM heap memory maximum in bytes.");
        HELP.put(MetricNames.JVM_MEMORY_NONHEAP_USED, "JVM non-heap memory used in bytes.");
        HELP.put(MetricNames.JVM_GC_COUNT, "Total JVM garbage collection count.");
        HELP.put(MetricNames.JVM_GC_TIME_MS, "Total JVM garbage collection time in milliseconds.");
        HELP.put(MetricNames.JVM_THREADS_LIVE, "Current live JVM threads.");
        HELP.put(MetricNames.JVM_THREADS_DAEMON, "Current daemon JVM threads.");
        HELP.put(MetricNames.JVM_UPTIME_MS, "JVM uptime in milliseconds.");
        HELP.put(MetricNames.JVM_CPU_LOAD, "System load average (1 minute); -1 when unavailable.");
        HELP.put(MetricNames.JVM_AVAILABLE_PROCESSORS, "Available processors to the JVM.");
        HELP.put(MetricNames.CONTAINER_CONTEXTS, "Current number of servlet contexts.");
        HELP.put(MetricNames.CONTAINER_SESSIONS, "Current number of active sessions.");
        HELP.put(MetricNames.DEPLOYER_LEAK_DETECT_RUNS, "Total periodic deployer leak-detection rounds.");
        HELP.put(MetricNames.DEPLOYER_LEAK_DETECT_LEAKS, "Total references cleaned by periodic leak detection.");
    }

    private PrometheusTextFormatter() {
    }

    /**
     * 将指标快照格式化为 Prometheus text exposition 0.0.4 文本。
     *
     * @param snapshot     指标快照（name → value）
     * @param counterNames 计数器名集合（原始名，如 {@code owc.http.requests}）；null/空 = 全部按 gauge
     */
    public static String format(MetricsSnapshot snapshot, Set<String> counterNames) {
        Set<String> counters = counterNames == null ? Set.of() : counterNames;
        StringBuilder out = new StringBuilder(4096);
        for (Map.Entry<String, Double> entry : snapshot.values().entrySet()) {
            String original = entry.getKey();
            boolean counter = counters.contains(original);
            String name = metricName(original, counter);
            out.append("# HELP ").append(name).append(' ').append(escapeHelp(helpFor(original))).append('\n');
            out.append("# TYPE ").append(name).append(' ').append(counter ? "counter" : "gauge").append('\n');
            out.append(name).append(' ').append(formatValue(entry.getValue())).append('\n');
        }
        return out.toString();
    }

    /** 原始指标名 → Prometheus 指标名（{@code owc_<snake_case>}；counter 追加 {@code _total}）。 */
    public static String metricName(String original, boolean counter) {
        String snake = toSnake(original);
        String name = snake.startsWith("owc_") ? snake : "owc_" + snake;
        if (counter && !name.endsWith("_total")) {
            name = name + "_total";
        }
        return name;
    }

    /** 把 {@code owc.http.bytes.received} / {@code owc.async.maxThreads} 统一转成 {@code owc_http_bytes_received} / {@code owc_async_max_threads}。 */
    private static String toSnake(String raw) {
        StringBuilder out = new StringBuilder(raw.length() + 8);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '.' || c == '_' || c == '-' || c == ' ') {
                if (out.length() > 0 && out.charAt(out.length() - 1) != '_') {
                    out.append('_');
                }
            } else if (Character.isUpperCase(c)) {
                if (i > 0 && out.length() > 0 && out.charAt(out.length() - 1) != '_'
                        && Character.isLowerCase(raw.charAt(i - 1))) {
                    out.append('_');
                }
                out.append(Character.toLowerCase(c));
            } else if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                out.append(c);
            } else {
                if (out.length() > 0 && out.charAt(out.length() - 1) != '_') {
                    out.append('_');
                }
            }
        }
        String result = out.toString();
        while (result.endsWith("_")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    private static String helpFor(String original) {
        return HELP.getOrDefault(original, "OWC metric " + original + ".");
    }

    /** HELP 文本转义：反斜杠 → {@code \\}，换行 → {@code \n}。 */
    private static String escapeHelp(String text) {
        return text.replace("\\", "\\\\").replace("\n", "\\n");
    }

    /** Prometheus 文本值：整数型 double 无小数点；NaN/+Inf/-Inf 用规范记号。 */
    public static String formatValue(double value) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (value == Double.POSITIVE_INFINITY) {
            return "+Inf";
        }
        if (value == Double.NEGATIVE_INFINITY) {
            return "-Inf";
        }
        if (value == Math.rint(value) && Math.abs(value) < 9.007199254740992E15) {
            return Long.toString((long) value);
        }
        return Double.toString(value);
    }
}
