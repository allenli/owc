package com.openweb.owc.monitor;

import java.util.Set;
import java.util.function.DoubleSupplier;

/**
 * 指标注册表：计数器（Counter）与量表（Gauge，按需采集）的统一入口。
 */
public interface MetricsRegistry {

    /** 获取或创建同名计数器。 */
    Counter counter(String name);

    /** 注册量表（supplier 在快照时求值）。 */
    Gauge gauge(String name, DoubleSupplier supplier);

    /** 对当前全部指标求值生成不可变快照。 */
    MetricsSnapshot snapshot();

    /** 已注册指标名（排序）。 */
    Set<String> names();

    /**
     * 已注册的计数器名（原始名，如 {@code owc.http.requests}）。用于 Prometheus 导出区分
     * counter/gauge（{@code # TYPE} 与 {@code _total} 后缀）；未覆写的实现默认空集 = 全部按 gauge。
     */
    default Set<String> counterNames() {
        return Set.of();
    }
}
