package com.openweb.owc.core.runtime;

import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.core.Version;
import com.openweb.owc.core.config.ConfigManager;
import com.openweb.owc.core.event.DefaultEventBus;
import com.openweb.owc.core.event.EventBus;
import com.openweb.owc.core.registry.ComponentRegistry;
import com.openweb.owc.core.registry.DefaultComponentRegistry;
import com.openweb.owc.core.scheduler.DefaultScheduler;
import com.openweb.owc.core.scheduler.Scheduler;

/**
 * {@link OwcRuntime} 默认实现。
 */
public final class DefaultOwcRuntime implements OwcRuntime {

    private static final Logger LOG = LoggerFactory.getLogger(DefaultOwcRuntime.class);

    private final ConfigManager config;
    private final ComponentRegistry registry = new DefaultComponentRegistry();
    private final EventBus events = new DefaultEventBus();
    private final Scheduler scheduler;
    private final Version version = Version.INSTANCE;

    private volatile Runnable shutdownHandler;
    private final AtomicBoolean shutdownRequested = new AtomicBoolean(false);
    private volatile int exitCode;

    public DefaultOwcRuntime(ConfigManager config, int schedulerThreads) {
        this.config = config;
        this.scheduler = new DefaultScheduler(schedulerThreads);
    }

    @Override
    public ConfigManager config() {
        return config;
    }

    @Override
    public ComponentRegistry registry() {
        return registry;
    }

    @Override
    public EventBus events() {
        return events;
    }

    @Override
    public Scheduler scheduler() {
        return scheduler;
    }

    @Override
    public Version version() {
        return version;
    }

    /** 注册关闭处理器（由 owc-bootstrap 设置，负责优雅关闭服务器）。 */
    public void setShutdownHandler(Runnable handler) {
        this.shutdownHandler = handler;
    }

    @Override
    public void requestShutdown(String reason, int exitCode) {
        if (shutdownRequested.compareAndSet(false, true)) {
            this.exitCode = exitCode;
            LOG.info("Shutdown requested: {} (exit code {})", reason, exitCode);
            Runnable handler = shutdownHandler;
            if (handler != null) {
                handler.run();
            }
        }
    }

    @Override
    public boolean shutdownRequested() {
        return shutdownRequested.get();
    }

    public int exitCode() {
        return exitCode;
    }
}
