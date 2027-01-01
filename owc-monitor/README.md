# owc-monitor

> **作者 / 维护者**：OpenWeb Container Project

监控模块。

- 职责：JVM 内存监控、GC 监控、CPU 使用率、线程池状态、活跃连接数、请求总量、请求响应时间、错误率、应用运行状态、JMX MBean（域 `owc`）
- 依赖：owc-core
- 状态：✅ Phase 6 已交付（MetricsRegistry / JvmMetrics / MetricsAggregator / JmxMetricsExporter；8 项测试）
