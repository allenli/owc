package com.openweb.owc.monitor;

import java.lang.management.ManagementFactory;
import java.util.Map;

import javax.management.JMException;
import javax.management.MBeanServer;
import javax.management.ObjectName;

/**
 * 将指标注册表导出为 JMX MBean（域 {@code owc}）。
 */
public final class JmxMetricsExporter implements OwcMetricsMXBean {

    public static final String DEFAULT_OBJECT_NAME = "owc:type=Metrics";

    private final MetricsRegistry registry;
    private final String serverInfo;
    private volatile ObjectName registeredName;

    public JmxMetricsExporter(MetricsRegistry registry, String serverInfo) {
        this.registry = registry;
        this.serverInfo = serverInfo;
    }

    public ObjectName register() throws JMException {
        return register(new ObjectName(DEFAULT_OBJECT_NAME));
    }

    public ObjectName register(ObjectName name) throws JMException {
        MBeanServer server = ManagementFactory.getPlatformMBeanServer();
        if (server.isRegistered(name)) {
            try {
                server.unregisterMBean(name);
            } catch (JMException ignored) {
                // 已有同名 MBean 无法替换时继续尝试注册
            }
        }
        server.registerMBean(this, name);
        this.registeredName = name;
        return name;
    }

    public void unregister() {
        ObjectName name = registeredName;
        if (name == null) {
            return;
        }
        registeredName = null;
        try {
            MBeanServer server = ManagementFactory.getPlatformMBeanServer();
            if (server.isRegistered(name)) {
                server.unregisterMBean(name);
            }
        } catch (JMException ignored) {
            // best effort
        }
    }

    @Override
    public String getServerInfo() {
        return serverInfo;
    }

    @Override
    public long getUptimeMs() {
        return ManagementFactory.getRuntimeMXBean().getUptime();
    }

    @Override
    public Map<String, Double> getMetrics() {
        return registry.snapshot().values();
    }
}
