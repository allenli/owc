package com.openweb.owc.bootstrap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * JVM 关闭钩子：SIGTERM/SIGINT/Ctrl+C/console handler 三平台一致触发优雅关闭。
 *
 * <p>stop() 幂等：与程序内 requestShutdown（管理面，Phase 6）并发触发时安全。</p>
 */
public final class ShutdownHook extends Thread {

    private static final Logger LOG = LoggerFactory.getLogger(ShutdownHook.class);

    private final OwcServer server;

    public ShutdownHook(OwcServer server) {
        super("owc-shutdown-hook");
        this.server = server;
    }

    @Override
    public void run() {
        LOG.info("Shutdown signal received, stopping OWC...");
        try {
            server.stop();
        } catch (Exception e) {
            LOG.error("Graceful shutdown failed: {}", e.getMessage(), e);
        } finally {
            // 2026-12-26 第三轮：即使 stop() 失败（如 init/start 失败进入 FAILED 状态），也尽力 destroy 清理
            try {
                server.destroy();
            } catch (Exception e) {
                LOG.error("Graceful destroy failed: {}", e.getMessage(), e);
            }
        }
    }
}
