package com.openweb.owc.core.runtime;

import com.openweb.owc.core.Version;
import com.openweb.owc.core.config.ConfigManager;
import com.openweb.owc.core.event.EventBus;
import com.openweb.owc.core.registry.ComponentRegistry;
import com.openweb.owc.core.scheduler.Scheduler;

/**
 * 统一运行时上下文：单例，贯穿全部组件。
 *
 * <p>由 owc-bootstrap 创建并注入（显式装配，ADR-008）。</p>
 */
public interface OwcRuntime {

    ConfigManager config();

    ComponentRegistry registry();

    EventBus events();

    Scheduler scheduler();

    Version version();

    /**
     * 请求进程关闭（管理面/信号/异常触发）。
     * 幂等：首次请求触发关闭处理器，后续请求忽略。
     */
    void requestShutdown(String reason, int exitCode);

    boolean shutdownRequested();
}
