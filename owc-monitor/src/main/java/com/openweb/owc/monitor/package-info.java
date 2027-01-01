/**
 * owc-monitor：监控模块（自研轻量指标库 + JMX 通道）。
 *
 * <p>指标类型：Counter/Gauge/Histogram（定桶直方图，P50/P95/P99）；
 * MBean 域 "owc"；远程 JMX 默认禁用（docs/security/threat-model.md）。</p>
 *
 * <p>实现状态：Phase 6 已交付（MetricsRegistry/JvmMetrics/MetricsAggregator/JmxMetricsExporter）。</p>
 */
package com.openweb.owc.monitor;
