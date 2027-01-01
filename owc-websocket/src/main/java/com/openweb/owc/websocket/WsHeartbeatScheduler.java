package com.openweb.owc.websocket;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * WebSocket 心跳/idleTimeout 扫描调度器（进程级共享，单个 daemon 线程）。
 *
 * <p>只扫描「当前存在打开会话」的容器（{@link WsServerContainer#sessionOpened} 注册、
 * 会话清空时注销）。线程为 daemon，不阻塞 JVM 退出；周期 100ms，足够覆盖测试中的小超时
 * （如 200–400ms），对默认 60s 空闲超时的开销也可忽略。</p>
 */
final class WsHeartbeatScheduler {

    private static final Logger LOG = LoggerFactory.getLogger(WsHeartbeatScheduler.class);

    /** 扫描周期（毫秒）。 */
    static final long SCAN_INTERVAL_MS = 100L;

    private static final Set<WsServerContainer> CONTAINERS = ConcurrentHashMap.newKeySet();

    private static volatile ScheduledExecutorService executor;

    private WsHeartbeatScheduler() {
    }

    static void register(WsServerContainer container) {
        CONTAINERS.add(container);
        ensureStarted();
    }

    static void unregister(WsServerContainer container) {
        CONTAINERS.remove(container);
    }

    private static void ensureStarted() {
        if (executor != null) {
            return;
        }
        synchronized (WsHeartbeatScheduler.class) {
            if (executor != null) {
                return;
            }
            ScheduledExecutorService created = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "owc-ws-heartbeat");
                thread.setDaemon(true);
                return thread;
            });
            created.scheduleWithFixedDelay(WsHeartbeatScheduler::scan,
                    SCAN_INTERVAL_MS, SCAN_INTERVAL_MS, TimeUnit.MILLISECONDS);
            executor = created;
        }
    }

    private static void scan() {
        for (WsServerContainer container : CONTAINERS) {
            try {
                container.sweepIdleConnections();
            } catch (Throwable t) {
                LOG.warn("WebSocket heartbeat sweep failed: {}", t.toString());
            }
        }
    }

    /** 测试/诊断：当前已注册容器数。 */
    static int registeredContainers() {
        return CONTAINERS.size();
    }
}
