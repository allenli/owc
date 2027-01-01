package com.openweb.owc.monitor;

import java.util.Map;

/**
 * JMX MBean 契约（域 {@code owc}，{@code owc:type=Metrics}）。
 */
public interface OwcMetricsMXBean {

    /** 服务器信息（如 OpenWeb Container/0.6.0-SNAPSHOT）。 */
    String getServerInfo();

    /** JVM 运行时长（毫秒）。 */
    long getUptimeMs();

    /** 当前全部指标快照（指标名 → 值）。 */
    Map<String, Double> getMetrics();
}
