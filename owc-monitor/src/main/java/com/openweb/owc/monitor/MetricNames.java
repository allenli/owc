package com.openweb.owc.monitor;

/**
 * 指标名常量（管理 API / JMX / 日志共用）。
 */
public final class MetricNames {

    private MetricNames() {
    }

    // ---- HTTP 业务面 ----
    public static final String HTTP_REQUESTS = "owc.http.requests";
    public static final String HTTP_ERRORS = "owc.http.errors";
    public static final String HTTP_BYTES_RECEIVED = "owc.http.bytes.received";
    public static final String HTTP_BYTES_SENT = "owc.http.bytes.sent";
    /** sendfile 零拷贝（2026-12-25）：走 sendfile 的响应次数 / 经 sendfile 写出的字节数。 */
    public static final String HTTP_SENDFILE_REQUESTS = "owc.http.sendfile.requests";
    public static final String HTTP_SENDFILE_BYTES = "owc.http.sendfile.bytes";
    /** 静态资源内存缓存（2026-12-26 第四轮；owc-monitor gauge）：累计查找 / 命中 / 估算字节 / 淘汰 + 缓存实例数。 */
    public static final String HTTP_STATIC_CACHE_LOOKUPS = "owc.http.staticCache.lookups";
    public static final String HTTP_STATIC_CACHE_HITS = "owc.http.staticCache.hits";
    public static final String HTTP_STATIC_CACHE_SIZE_BYTES = "owc.http.staticCache.sizeBytes";
    public static final String HTTP_STATIC_CACHE_EVICTIONS = "owc.http.staticCache.evictions";
    public static final String HTTP_STATIC_CACHE_INSTANCES = "owc.http.staticCache.instances";
    public static final String HTTP_REJECTED = "owc.http.rejected";
    public static final String CONNECTIONS_ACTIVE = "owc.connections.active";
    public static final String HTTP_WORKERS_ACTIVE = "owc.http.workers.active";
    public static final String HTTP_WORKERS_QUEUED = "owc.http.workers.queued";
    public static final String HTTP_WORKERS_MAX = "owc.http.workers.max";

    // ---- 优雅关闭 drain（2026-12-26）----
    /** 当前在途（尚未写回）HTTP 请求数（drain 期实时值；gauge）。 */
    public static final String HTTP_DRAIN_INFLIGHT = "owc.http.drain.inflight";
    /** 累计 drain 耗时（秒；每次 stop 的 drain 阶段结束时累加；单调递增的 gauge 值）。 */
    public static final String HTTP_DRAIN_SECONDS = "owc.http.drain.seconds";
    /** drain 正常完成（在途归零）的次数（counter）。 */
    public static final String HTTP_DRAIN_COMPLETED = "owc.http.drain.completed";
    /** drain 超时强制关闭的次数（counter；与 completed 对照判断是否用满 grace）。 */
    public static final String HTTP_DRAIN_TIMEOUTS = "owc.http.drain.timeouts";

    // ---- async 线程池（AsyncContext.start 的 owc-async-N；2026-12-26）----
    public static final String ASYNC_ACTIVE = "owc.async.active";
    public static final String ASYNC_QUEUED = "owc.async.queued";
    public static final String ASYNC_MAX_THREADS = "owc.async.maxThreads";
    public static final String ASYNC_QUEUE_SIZE = "owc.async.queueSize";
    public static final String ASYNC_POOL_SIZE = "owc.async.poolSize";
    /** 因饱和/关闭中累计被拒绝的 async 任务数（单调递增；由 AsyncExecutor.rejectedCount() 读取）。 */
    public static final String ASYNC_REJECTED = "owc.async.rejected";

    // ---- JVM ----
    public static final String JVM_MEMORY_HEAP_USED = "owc.jvm.memory.heap.used";
    public static final String JVM_MEMORY_HEAP_COMMITTED = "owc.jvm.memory.heap.committed";
    public static final String JVM_MEMORY_HEAP_MAX = "owc.jvm.memory.heap.max";
    public static final String JVM_MEMORY_NONHEAP_USED = "owc.jvm.memory.nonheap.used";
    public static final String JVM_GC_COUNT = "owc.jvm.gc.count";
    public static final String JVM_GC_TIME_MS = "owc.jvm.gc.time.ms";
    public static final String JVM_THREADS_LIVE = "owc.jvm.threads.live";
    public static final String JVM_THREADS_DAEMON = "owc.jvm.threads.daemon";
    public static final String JVM_UPTIME_MS = "owc.jvm.uptime.ms";
    public static final String JVM_CPU_LOAD = "owc.jvm.cpu.load";
    public static final String JVM_AVAILABLE_PROCESSORS = "owc.jvm.available.processors";

    // ---- 容器 ----
    public static final String CONTAINER_CONTEXTS = "owc.container.contexts";
    public static final String CONTAINER_SESSIONS = "owc.container.sessions";

    // ---- 部署器周期泄漏检测（2026-12-26；HostDeployer 每 owc.leakDetectIntervalMs 执行一轮）----
    public static final String DEPLOYER_LEAK_DETECT_RUNS = "owc.deployer.leakDetect.runs";
    /** 周期泄漏检测累计清理到的引用数（JDBC 驱动 + ThreadLocal）。 */
    public static final String DEPLOYER_LEAK_DETECT_LEAKS = "owc.deployer.leakDetect.leaks";
}
