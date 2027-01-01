package com.openweb.owc.management;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.openweb.owc.deployer.Deployer;
import com.openweb.owc.monitor.MetricsSnapshot;
import com.openweb.owc.waf.WafManager;

/**
 * 管理面访问服务器运行时的桥接接口（由 owc-bootstrap 的 OwcServer 实现）。
 */
public interface ManagementContext {

    /** 服务器信息（如 OpenWeb Container/0.6.0-SNAPSHOT）。 */
    String serverInfo();

    long uptimeMs();

    int httpPort();

    /** 就绪：连接器已启动且无正在部署的应用。 */
    boolean ready();

    MetricsSnapshot metrics();

    /**
     * 已注册计数器名（原始名，如 {@code owc.http.requests}）。供 {@code /api/v1/metrics/prometheus}
     * 判定 {@code # TYPE counter} 与 {@code _total} 后缀；默认空集 = 全部按 gauge 导出。
     */
    default Set<String> metricCounterNames() {
        return Set.of();
    }

    Deployer deployer();

    Path baseDir();

    /** 异步请求优雅关闭（由实现调度到 Scheduler，避免在管理面 Worker 线程内停自己）。 */
    void requestShutdown(String reason);

    /** WAF 控制面（Phase 10 P1；默认 null = 未启用 WAF 的宿主/测试桩）。 */
    default WafManager waf() {
        return null;
    }

    /** 实际配置文件路径（默认 `<baseDir>/conf/server.json`；`/api/v1/config` 只读视图用）。 */
    default Path configFile() {
        Path dir = baseDir();
        return dir == null ? null : dir.resolve("conf").resolve("server.json");
    }

    /** 是否处于优雅关闭 drain 中（`/api/v1/status` 的 `draining`；默认 false）。 */
    default boolean draining() {
        return false;
    }

    /** HTTP Worker 线程池统计（`/api/v1/threads` 的 `workerPool`；默认空）。 */
    default Map<String, Object> threadPoolStats() {
        return Map.of();
    }

    /** async 线程池统计（`/api/v1/threads` 的 `asyncPool`；默认空）。 */
    default Map<String, Object> asyncPoolStats() {
        return Map.of();
    }

    /** 连接器汇总（`active` / `maxConnections`；默认空）。 */
    default Map<String, Object> connectionStats() {
        return Map.of();
    }

    /** 活跃连接快照列表（`/api/v1/connections` 的 `connections`；默认空）。 */
    default List<Map<String, Object>> connectionSnapshots() {
        return List.of();
    }

    /** 应用部署目录（默认 `<baseDir>/apps`；multipart WAR 上传落盘用）。 */
    default Path applicationsDir() {
        Path dir = baseDir();
        return dir == null ? null : dir.resolve("apps");
    }
}
