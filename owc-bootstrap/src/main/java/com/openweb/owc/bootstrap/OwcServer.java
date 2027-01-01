package com.openweb.owc.bootstrap;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import javax.management.ObjectName;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.connector.ConnectorConfig;
import com.openweb.owc.connector.EchoRequestAdapter;
import com.openweb.owc.connector.Http11Connector;
import com.openweb.owc.connector.NioEndpoint;
import com.openweb.owc.connector.RequestAdapter;
import com.openweb.owc.container.AccessLogValve;
import com.openweb.owc.waf.WafConfig;
import com.openweb.owc.waf.WafManager;
import com.openweb.owc.container.ServletContainer;
import com.openweb.owc.container.StandardContext;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.jsp.JspOptions;
import com.openweb.owc.deployer.DeploymentState;
import com.openweb.owc.deployer.DeploymentStatus;
import com.openweb.owc.deployer.HostDeployer;
import com.openweb.owc.management.ManagementConfig;
import com.openweb.owc.management.ManagementContext;
import com.openweb.owc.management.ManagementServer;
import com.openweb.owc.monitor.DefaultMetricsRegistry;
import com.openweb.owc.monitor.JmxMetricsExporter;
import com.openweb.owc.monitor.JvmMetrics;
import com.openweb.owc.monitor.MetricNames;
import com.openweb.owc.monitor.MetricsAggregator;
import com.openweb.owc.monitor.MetricsSnapshot;
import com.openweb.owc.monitor.RemoteJmxConfig;
import com.openweb.owc.monitor.RemoteJmxServer;
import com.openweb.owc.servlet.ApplicationContextImpl;
import com.openweb.owc.servlet.AsyncExecutor;
import com.openweb.owc.servlet.SessionDefaults;
import com.openweb.owc.websocket.WsServerContainer;
import com.openweb.owc.core.Version;
import com.openweb.owc.core.config.ConfigException;
import com.openweb.owc.core.config.ConfigManager;
import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.core.config.JsonConfigManager;
import com.openweb.owc.core.config.StartupConfigValidator;
import com.openweb.owc.core.exception.OwcException;
import com.openweb.owc.core.lifecycle.LifecycleBase;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.core.runtime.DefaultOwcRuntime;
import com.openweb.owc.core.runtime.OwcRuntime;

/**
 * OWC 服务器（顶层组件）：生命周期 + 配置 + 事件 + 调度器 + HTTP 连接器。
 *
 * <p>Phase 3：装配 HTTP/1.1 连接器（业务面，默认 {@link EchoRequestAdapter} 验证链路）；
 * Phase 4 由 ContainerAdapter 替换默认适配器；Phase 6 起装配管理面与 HTTPS。</p>
 */
public final class OwcServer extends LifecycleBase implements ManagementContext {

    private static final Logger LOG = LoggerFactory.getLogger(OwcServer.class);

    /** 事件主题常量（进程内 EventBus）。 */
    public static final String TOPIC_SERVER_STARTED = "owc.server.started";
    public static final String TOPIC_SERVER_STOPPED = "owc.server.stopped";

    private final Path baseDir;
    private final Path configFile;
    private final int configuredPort;
    private final boolean portExplicit;
    /** 开发模式（--debug 或 server.json server.development=true；2026-12-26 第四轮接线为可变）。 */
    private volatile boolean development;
    /** OWC-CONFIG2 D3：诊断模式开启时把 logback root 级别临时切到 DEBUG，并在 destroy 时恢复。 */
    private volatile ch.qos.logback.classic.Level previousRootLevel;
    private volatile boolean developmentLogging;
    /** 服务实例名（server.json server.name；2026-12-26 第四轮接线；/api/v1/status 的 server 字段 = name/version）。 */
    private volatile String serverName = "OpenWeb Container";
    /** 主机名 / 引擎默认 Host（host.name / engine.defaultHost；2026-12-26 第四轮接线；单主机须一致）。 */
    private volatile String hostName = "localhost";
    private volatile String defaultHostName = "localhost";
    private final int schedulerThreads;
    private final RequestAdapter adapter;
    private final String contextPath;
    private final Consumer<ApplicationContextImpl> webappConfigurer;
    private final Consumer<StandardContext> contextConfigurer;
    private final Path deployDir;
    private final DeployerConfig deployerConfig;
    /** 实际应用部署目录（deployDir 解析后；multipart 管理上传落盘用）。 */
    private volatile Path applicationsDir;
    private final Boolean managementEnabled;
    private final Integer managementPort;
    private final Consumer<WsServerContainer> websocketConfigurer;

    private OwcRuntime runtime;
    private Http11Connector connector;
    private ServletContainer servletContainer;
    private HostDeployer deployer;
    private ManagementServer management;
    private WsServerContainer wsContainer;
    private AccessLogValve accessLogValve;
    private WafManager wafManager;
    private final DefaultMetricsRegistry metricsRegistry = new DefaultMetricsRegistry();
    private MetricsAggregator metricsAggregator;
    private JmxMetricsExporter metricsExporter;
    /** 远程 JMX（management.jmx.*；默认关闭）。init 时解析校验，start 时启动，stop 时关闭。 */
    private RemoteJmxConfig remoteJmxConfig;
    private RemoteJmxServer remoteJmx;
    private ScheduledFuture<?> metricsFuture;
    private long startedAtMs;
    /** server.shutdownGracePeriodSec（默认 30，0=立即关闭）；stop 时用于排空在途请求。 */
    private volatile int shutdownGracePeriodSec = 30;
    /** 优雅关闭 drain 中（stop 开始后置 true；ready() 返回 false）。 */
    private volatile boolean draining;
    /** drain 指标累计：耗时毫秒（→ owc.http.drain.seconds gauge）、完成/超时次数在 metricsRegistry 计数。 */
    private final AtomicLong drainTotalMs = new AtomicLong();

    OwcServer(OwcServerBuilder builder) {
        this.baseDir = builder.baseDir().toAbsolutePath().normalize();
        this.configFile = builder.configFile();
        this.configuredPort = builder.port();
        this.portExplicit = builder.portExplicit();
        this.development = builder.development();
        this.schedulerThreads = builder.schedulerThreads();
        this.adapter = builder.adapter();
        this.contextPath = builder.contextPath();
        this.webappConfigurer = builder.webappConfigurer();
        this.contextConfigurer = builder.contextConfigurer();
        this.deployDir = builder.deployDir();
        this.deployerConfig = builder.deployerConfig();
        this.managementEnabled = builder.managementEnabled();
        this.managementPort = builder.managementPort();
        this.websocketConfigurer = builder.websocketConfigurer();
    }

    @Override
    protected String componentName() {
        return "OwcServer";
    }

    @Override
    protected void initInternal() throws OwcException {
        ensureDirectories();
        Path effectiveConfig = configFile != null
                ? configFile.toAbsolutePath().normalize()
                : baseDir.resolve("conf").resolve("server.json");
        // 管理台（admin-console 等）据此定位真实配置路径/运行根（支持 --config / --baseDir 自定义）
        System.setProperty("owc.configFile", effectiveConfig.toString());
        System.setProperty("owc.baseDir", baseDir.toAbsolutePath().normalize().toString());
        ConfigManager configManager = JsonConfigManager.create(effectiveConfig);
        runtime = new DefaultOwcRuntime(configManager, schedulerThreads);
        validateConfig(configManager.root());
        // 2026-12-26 第四轮：server.name / server.development / host.name / engine.defaultHost / session.* 接线
        // OWC-CONFIG2 P0：约束校验已统一由 StartupConfigValidator 在 validateConfig 完成（与 owc check 共用）；
        // 这里只做已校验值的读取与默认值推导（文案/错误行为保持不变）。
        ConfigNode bootstrapRoot = configManager.root();
        String configuredServerName = bootstrapRoot.text("server.name", "OpenWeb Container").trim();
        this.serverName = configuredServerName;
        if (bootstrapRoot.flag("server.development", false)) {
            this.development = true;
        }
        applyDevelopmentLogging();
        String configuredHost = bootstrapRoot.child("host").text("name", null);
        String configuredDefaultHost = bootstrapRoot.child("engine").text("defaultHost", null);
        if (configuredHost == null) {
            configuredHost = configuredDefaultHost != null ? configuredDefaultHost : "localhost";
        }
        if (configuredDefaultHost == null) {
            configuredDefaultHost = configuredHost;
        }
        configuredHost = configuredHost.trim();
        configuredDefaultHost = configuredDefaultHost.trim();
        this.hostName = configuredHost;
        this.defaultHostName = configuredDefaultHost;
        SessionDefaults sessionDefaults = readSessionDefaults(bootstrapRoot);
        // 远程 JMX 配置（management.jmx.*；默认关闭）：init 期即校验（端口/文件/非回环必须 TLS），失败 fail-fast
        remoteJmxConfig = RemoteJmxConfig.from(configManager.root(), baseDir);

        // Phase 6：指标采集（JVM + 连接器 + 容器）；聚合 10s；JMX 域 owc
        JvmMetrics.register(metricsRegistry);
        metricsAggregator = new MetricsAggregator(metricsRegistry, MetricsAggregator.DEFAULT_INTERVAL_MS);
        metricsRegistry.gauge(MetricNames.CONTAINER_CONTEXTS, () -> {
            ServletContainer c = servletContainer;
            return c == null ? 0 : c.contexts().size();
        });
        metricsRegistry.gauge(MetricNames.CONTAINER_SESSIONS, () -> {
            ServletContainer c = servletContainer;
            if (c == null) {
                return 0;
            }
            int total = 0;
            for (StandardContext context : c.contexts()) {
                var sm = context.sessionManager();
                if (sm instanceof com.openweb.owc.session.DefaultSessionManager dsm) {
                    total += dsm.activeSessions();
                }
            }
            return total;
        });
        // 2026-12-26：drain 指标（在途 gauge + 累计秒 + 完成/超时计数）
        metricsRegistry.gauge(MetricNames.HTTP_DRAIN_INFLIGHT, () -> {
            Http11Connector c = connector;
            NioEndpoint ep = c == null ? null : c.endpoint();
            return ep == null ? 0 : ep.inFlight();
        });
        metricsRegistry.gauge(MetricNames.HTTP_DRAIN_SECONDS, () -> drainTotalMs.get() / 1000.0);
        metricsRegistry.counter(MetricNames.HTTP_DRAIN_COMPLETED);
        metricsRegistry.counter(MetricNames.HTTP_DRAIN_TIMEOUTS);
        // 2026-12-26 第四轮：静态资源缓存统计（DefaultServlet 静态注册表聚合；owc-monitor / Prometheus / JMX 可读）
        metricsRegistry.gauge(MetricNames.HTTP_STATIC_CACHE_LOOKUPS,
                () -> (double) com.openweb.owc.servlet.DefaultServlet.staticCacheStats().lookups());
        metricsRegistry.gauge(MetricNames.HTTP_STATIC_CACHE_HITS,
                () -> (double) com.openweb.owc.servlet.DefaultServlet.staticCacheStats().hits());
        metricsRegistry.gauge(MetricNames.HTTP_STATIC_CACHE_SIZE_BYTES,
                () -> (double) com.openweb.owc.servlet.DefaultServlet.staticCacheStats().sizeBytes());
        metricsRegistry.gauge(MetricNames.HTTP_STATIC_CACHE_EVICTIONS,
                () -> (double) com.openweb.owc.servlet.DefaultServlet.staticCacheStats().evictions());
        metricsRegistry.gauge(MetricNames.HTTP_STATIC_CACHE_INSTANCES,
                () -> (double) com.openweb.owc.servlet.DefaultServlet.staticCacheStats().instances());
        // 2026-12-26：async 线程池指标（进程级 owc-async-N；未初始化时为 0 / 默认配置）
        metricsRegistry.gauge(MetricNames.ASYNC_ACTIVE, AsyncExecutor::activeCount);
        metricsRegistry.gauge(MetricNames.ASYNC_QUEUED, AsyncExecutor::queuedCount);
        metricsRegistry.gauge(MetricNames.ASYNC_MAX_THREADS, AsyncExecutor::maxThreads);
        metricsRegistry.gauge(MetricNames.ASYNC_QUEUE_SIZE, AsyncExecutor::queueSize);
        metricsRegistry.gauge(MetricNames.ASYNC_POOL_SIZE, AsyncExecutor::threadCount);
        metricsRegistry.gauge(MetricNames.ASYNC_REJECTED, () -> (double) AsyncExecutor.rejectedCount());
        // 2026-12-26：部署器周期泄漏检测指标（HostDeployer 每 owc.leakDetectIntervalMs 执行一轮）
        metricsRegistry.gauge(MetricNames.DEPLOYER_LEAK_DETECT_RUNS, () -> {
            HostDeployer d = deployer;
            return d == null ? 0 : d.leakDetectRuns();
        });
        metricsRegistry.gauge(MetricNames.DEPLOYER_LEAK_DETECT_LEAKS, () -> {
            HostDeployer d = deployer;
            return d == null ? 0 : d.leakDetectLeaksFound();
        });

        if (webappConfigurer != null || deployDir != null) {
            ServletContainer container;
            if (webappConfigurer != null) {
                container = new ServletContainer(contextPath, hostName, runtime.scheduler());
                container.setRealm(loadDefaultRealm());
                container.setSessionDefaults(sessionDefaults);
                // 2026-12-26 R7-A4（F-m2）：ServletContext.getVirtualServerName() 返回配置的 host.name。
                container.setContextAttribute(
                        com.openweb.owc.servlet.ApplicationContextImpl.VIRTUAL_SERVER_NAME_ATTRIBUTE, hostName);
                container.engine().setDefaultHost(defaultHostName);
                webappConfigurer.accept(container.servletContext());
                if (contextConfigurer != null) {
                    contextConfigurer.accept(container.context());
                }
                configureSessionStore(container);
                container.init();
            } else {
                container = ServletContainer.forHost(hostName, runtime.scheduler());
                container.setRealm(loadDefaultRealm());
                container.setSessionDefaults(sessionDefaults);
                // 2026-12-26 R7-A4（F-m2）：对之后部署器 addContext 的应用同样生效（setContextAttribute 会保存并应用）。
                container.setContextAttribute(
                        com.openweb.owc.servlet.ApplicationContextImpl.VIRTUAL_SERVER_NAME_ATTRIBUTE, hostName);
                container.engine().setDefaultHost(defaultHostName);
                configureSessionStore(container);
                container.init();
            }
            this.servletContainer = container;

            // Phase 6：访问日志（CLF/combined/pattern；accessLog.enabled 默认 true，可关）
            ConfigNode accessLogConfig = configManager.root().child("accessLog");
            if (accessLogConfig.flag("enabled", true)) {
                String accessPattern = accessLogConfig.text("pattern", "combined");
                String accessDir = accessLogConfig.text("dir", "logs");
                Path accessFile = baseDir.resolve(accessDir).resolve("access.log");
                // OWC-CONFIG2 D8：opt-in 按大小轮转（rotateSizeMb 单位 MiB；<=0 关闭；keepFiles 0=只留当前）。
                long rotateSizeMb = accessLogConfig.longNumber("rotateSizeMb", 0L);
                int keepFiles = accessLogConfig.number("keepFiles", 5);
                AccessLogValve valve = new AccessLogValve(accessFile, accessPattern, rotateSizeMb, keepFiles);
                container.engine().pipeline().addValve(valve);
                this.accessLogValve = valve;
            }

            if (deployDir != null) {
                Path appBase = deployDir.isAbsolute() ? deployDir : baseDir.resolve(deployDir.toString());
                this.applicationsDir = appBase;
                Path workDir = baseDir.resolve("work").resolve("deploy");
                // jsp.* 配置：enabled（默认 true，自动注册 *.jsp）、development（默认 false）、
                // taglib.enabled（默认 **true**；显式 false 回到 0.8.x legacy 翻译器）、
                // el.static-access.enabled（默认 true；显式 false 关闭 EL 静态字段/方法 + ImportHandler 解析）、
                // el.deferred.enabled（默认 true）、taglib/el 限额
                // （R5.1：EL 引擎固定 Expressly；原 jsp.el.engine 无效键已删除，不再读取）
                ConfigNode jspCfg = configManager.root().child("jsp");
                com.openweb.owc.jsp.JspOptions baseJsp = deployerConfig.jspOptions();
                JspOptions jspOptions = JspOptions.builder()
                        .development(jspCfg.flag("development", deployerConfig.jspDevelopment()))
                        .taglibEnabled(jspCfg.flag("taglib.enabled", baseJsp.taglibEnabled()))
                        .maxTldBytes(jspCfg.number("taglib.max-tld-bytes", baseJsp.maxTldBytes()))
                        .maxTags(jspCfg.number("taglib.max-tags", baseJsp.maxTags()))
                        .maxTagDepth(jspCfg.number("taglib.max-depth", baseJsp.maxTagDepth()))
                        .maxBodyBytes(jspCfg.number("taglib.max-body-bytes", baseJsp.maxBodyBytes()))
                        .maxExpressionLength(jspCfg.number("el.max-expression-length", baseJsp.maxExpressionLength()))
                        .uriAliases(baseJsp.uriAliases())
                        .deferredEnabled(jspCfg.flag("el.deferred.enabled", baseJsp.deferredEnabled()))
                        .staticAccessEnabled(jspCfg.flag("el.static-access.enabled", baseJsp.staticAccessEnabled()))
                        .build();
                // 配置缺省时沿用 builder 提供的 DeployerConfig（默认 jspAutoRegister=true / development=false）
                DeployerConfig effectiveDeployerConfig = deployerConfig.withJsp(
                        jspCfg.flag("enabled", deployerConfig.jspAutoRegister()), jspOptions);
                // host.autoDeploy / host.deployCheckIntervalSec → 自动部署轮询。OWC-CONFIG2 P0：DeployerConfig
                // 默认 scanIntervalMs 已统一为 10000ms（与模板/管理台/文档一致）；显式 deployCheckIntervalSec
                // 由 StartupConfigValidator 校验为 1..3600（越界/类型错启动 fail-fast，不再静默夹取）。
                ConfigNode hostCfg = configManager.root().child("host");
                boolean hostAutoDeploy = hostCfg.flag("autoDeploy", effectiveDeployerConfig.autoDeploy());
                long hostScanMs = hostCfg.exists("deployCheckIntervalSec")
                        ? (long) hostCfg.number("deployCheckIntervalSec", 10) * 1000L
                        : effectiveDeployerConfig.scanIntervalMs();
                // host.reloadable（2026-12-30，Tomcat Context reloadable 对应语义）：目录应用 reload-sensitive
                // 文件变化 → Context reload（不重启 OWC）；缺省跟随 host.autoDeploy（兼容既有行为），显式 true/false
                // 后与 autoDeploy 独立生效。调度器在 autoDeploy || reloadable 时运行。
                boolean hostReloadable;
                if (hostCfg.exists("reloadable")) {
                    hostReloadable = hostCfg.flag("reloadable", effectiveDeployerConfig.reloadable());
                } else if (effectiveDeployerConfig.reloadableExplicit()) {
                    hostReloadable = effectiveDeployerConfig.reloadable();
                } else {
                    hostReloadable = hostAutoDeploy;
                }
                effectiveDeployerConfig = effectiveDeployerConfig.withHost(hostAutoDeploy, hostScanMs)
                        .withReloadable(hostReloadable);
                // host.unpackWars（默认 true；缺省沿用 builder 值）→ DeployerConfig.unpackWars：
                // false = packed 模式（WAR 以只读 zipfs 直接运行，不解压到 work/deploy）；重启生效。
                boolean hostUnpackWars = hostCfg.flag("unpackWars", effectiveDeployerConfig.unpackWars());
                // 2026-12-28 大型遗留 WAR（LegacyApp 8.5.7.2：9.3 万条目 / 605MB / 扫描 class 255MB）：
                // host.maxEntries / host.maxExtractedBytes 可覆盖默认（200,000 / 1 GiB）；用于注解/WS 扫描与 WAR 解压/预检。
                int hostMaxEntries = hostCfg.exists("maxEntries")
                        ? hostCfg.number("maxEntries", effectiveDeployerConfig.maxEntries())
                        : effectiveDeployerConfig.maxEntries();
                long hostMaxExtractedBytes = hostCfg.exists("maxExtractedBytes")
                        ? hostCfg.longNumber("maxExtractedBytes", effectiveDeployerConfig.maxExtractedBytes())
                        : effectiveDeployerConfig.maxExtractedBytes();
                if (hostMaxEntries < 1 || hostMaxExtractedBytes < 1) {
                    throw new ConfigException("host.maxEntries / host.maxExtractedBytes must be >= 1, got "
                            + hostMaxEntries + " / " + hostMaxExtractedBytes);
                }
                if (hostUnpackWars != effectiveDeployerConfig.unpackWars()
                        || hostMaxEntries != effectiveDeployerConfig.maxEntries()
                        || hostMaxExtractedBytes != effectiveDeployerConfig.maxExtractedBytes()) {
                    // DeployerConfig 暂无 withUnpackWars；用现有 getter 重建副本，保留其余字段原值。
                    effectiveDeployerConfig = DeployerConfig.builder()
                            .autoDeploy(effectiveDeployerConfig.autoDeploy())
                            .unpackWars(hostUnpackWars)
                            .scanIntervalMs(effectiveDeployerConfig.scanIntervalMs())
                            .maxExtractedBytes(hostMaxExtractedBytes)
                            .maxEntries(hostMaxEntries)
                            .jspAutoRegister(effectiveDeployerConfig.jspAutoRegister())
                            .jspOptions(effectiveDeployerConfig.jspOptions())
                            .reloadable(effectiveDeployerConfig.reloadable())
                            .build();
                }
                HostDeployer hostDeployer = new HostDeployer(container, appBase, workDir,
                        runtime.scheduler(), effectiveDeployerConfig);
                hostDeployer.init();
                this.deployer = hostDeployer;
            }
        }

        // WebSocket 服务端容器：声明了端点或存在 Servlet 容器时都创建（Servlet 程序化升级
        // upgradeHttpToWebSocket 只依赖 ServletContext 属性，无需预先注册端点）。
        if (websocketConfigurer != null || servletContainer != null) {
            ConfigNode wsConfig = configManager.root().child("websocket");
            WsServerContainer ws = new WsServerContainer();
            ws.setMaxMessageSize(wsConfig.number("maxMessageSize", 1024 * 1024));
            ws.setDefaultMaxSessionIdleTimeout(wsConfig.number("idleTimeoutMs", 60_000));
            if (websocketConfigurer != null) {
                websocketConfigurer.accept(ws);
            }
            this.wsContainer = ws;
            if (servletContainer != null) {
                // R6B-WS-01 方案 A（2026-12-27）：WebSocket 握手鉴权门——预升级路径在端点匹配后、写
                // 101/200 前调用容器适配器，按目标 Context 的 security-constraint / @ServletSecurity
                // 执行身份建立与 URL 约束；per-context 子容器（HostDeployer.createContextContainer）
                // 继承同一 authorizer。
                ws.setHandshakeAuthorizer(servletContainer.adapter()::authorizeUpgrade);
                // Jakarta WebSocket 2.1：每个 Context 的 ServletContext 规范属性指向 ServerContainer
                // （已存在与之后部署（动态 addContext）的 Context 都生效）。
                servletContainer.setContextAttribute("jakarta.websocket.server.ServerContainer", ws);
            }
        }

        // Phase 10 P1：WAF（OWC-DESIGN-009；waf.enabled 默认 false → 不注册 Valve，零开销；
        // 运行期开关/模式/重载经管理 API /api/v1/waf/* 与 owc-cli waf）
        try {
            WafConfig wafConfig = WafConfig.from(configManager.root(), baseDir);
            WafManager wm = new WafManager(wafConfig, metricsRegistry);
            this.wafManager = wm;
            if (servletContainer != null) {
                wm.attach(servletContainer.engine().pipeline());
            }
        } catch (Exception e) {
            LOG.warn("WAF init failed (WAF disabled): {}", e.toString());
        }

        ConnectorConfig connectorConfig = ConnectorConfig.fromConfig(
                configManager.root(), portExplicit ? configuredPort : -1, baseDir);
        // R9-SEC-04：server.allowTrace（与 SecurityChecklist H-05 同一键）接线到容器入口；默认 false = 拒绝 TRACE。
        if (servletContainer != null) {
            servletContainer.adapter().setAllowTrace(bootstrapRoot.flag("server.allowTrace", false));
        }
        if (servletContainer != null && connectorConfig.tlsEnabled() && connectorConfig.tls().hsts()) {
            servletContainer.adapter().setHstsEnabled(true);
        }
        Http11Connector httpConnector = new Http11Connector(connectorConfig, runtime.scheduler());
        httpConnector.setMetrics(metricsRegistry);
        if (wsContainer != null) {
            httpConnector.addUpgradeProtocol(wsContainer.upgradeProtocol());
        }
        httpConnector.setAdapter(servletContainer != null
                ? servletContainer.adapter()
                : (adapter != null ? adapter : new EchoRequestAdapter()));
        httpConnector.init();
        this.connector = httpConnector;

        // Phase 6：管理面独立连接器（默认关闭；management.port 存在或 enabled=true 或 builder 覆盖时启用）
        ManagementConfig managementConfig = ManagementConfig.from(configManager.root(), baseDir);
        boolean mgmtEnabled = managementEnabled != null ? managementEnabled : managementConfig.enabled();
        if (mgmtEnabled) {
            if (managementPort != null) {
                managementConfig = managementConfig.withPort(managementPort);
            }
            ManagementServer mgmt = new ManagementServer(managementConfig, this, baseDir, runtime.scheduler());
            mgmt.init();
            this.management = mgmt;
        }

        LOG.info("{} initialized (baseDir={}, config={}, development={}, port={})",
                serverInfo(), baseDir, effectiveConfig, development, httpConnector.port());
    }

    @Override
    protected void startInternal() throws OwcException {
        startedAtMs = System.currentTimeMillis();
        if (servletContainer != null) {
            servletContainer.start();
        }
        if (deployer != null) {
            deployer.start();
        }
        connector.start();
        if (management != null) {
            management.start();
        }
        WafManager wmUpdater = wafManager;
        if (wmUpdater != null) {
            wmUpdater.startUpdater(runtime.scheduler());
        }
        metricsAggregator.run();
        metricsFuture = runtime.scheduler().scheduleAtFixedRate(metricsAggregator,
                metricsAggregator.intervalMs(), metricsAggregator.intervalMs(), TimeUnit.MILLISECONDS);
        try {
            metricsExporter = new JmxMetricsExporter(metricsRegistry, Version.serverInfo());
            metricsExporter.register(new ObjectName("owc:type=Metrics,port=" + connector.port()));
        } catch (Exception e) {
            LOG.warn("JMX metrics export unavailable: {}", e.toString());
        }
        // 可选远程 JMX（management.jmx.enabled=true）：在本地 MBean 注册后启动 RMI 连接器；
        // 开启即强制 password/access 认证；TLS 见 RemoteJmxServer。启动失败 → 服务启动失败（不静默降级）。
        if (remoteJmxConfig != null && remoteJmxConfig.enabled()) {
            try {
                remoteJmx = RemoteJmxServer.start(remoteJmxConfig, ManagementFactory.getPlatformMBeanServer());
            } catch (IOException e) {
                throw new OwcException("Failed to start remote JMX (" + remoteJmxConfig.serviceUrl() + "): "
                        + e.getMessage(), e);
            }
        }
        // 嵌入式模式：运行时 shutdown 请求（管理面 POST /api/v1/server/shutdown）→ 停止并销毁本服务器；
        // Bootstrap.main 在 start 之后会覆盖为带 latch 的处理器（前台进程等待退出）。
        if (runtime instanceof DefaultOwcRuntime defaultRuntime) {
            defaultRuntime.setShutdownHandler(() -> {
                try {
                    if (getState() == LifecycleState.STARTED) {
                        stop();
                    }
                    if (getState() != LifecycleState.DESTROYED) {
                        destroy();
                    }
                } catch (Exception e) {
                    LOG.warn("Runtime shutdown handler failed: {}", e.toString());
                }
            });
        }
        runtime.events().publish(new ServerEvent(TOPIC_SERVER_STARTED, this));
        LOG.info("{} started in {} ms (http port: {}, development: {})",
                serverInfo(), System.currentTimeMillis() - startedAtMs, connector.port(), development);
    }

    @Override
    protected void stopInternal() throws OwcException {
        long stopStartMs = System.currentTimeMillis();
        int graceSec = shutdownGracePeriodSec;
        draining = true;
        Http11Connector current = connector;
        NioEndpoint endpoint = current == null ? null : current.endpoint();
        int initialInFlight = endpoint == null ? 0 : endpoint.inFlight();
        LOG.info("{} stopping: graceful drain (shutdownGracePeriodSec={}, inFlight={})",
                Version.serverInfo(), graceSec, initialInFlight);

        // ① 停接入：关闭监听 socket（不再 accept 新连接）；已有连接上的新请求 → 503 + Connection: close。
        //    不在这里关闭已有连接 —— 在途请求需要在 drain 期内完成写回。
        if (current != null) {
            current.beginDrain();
        }

        // ② 等待在途：HTTP 请求（含 async 等待）响应写回完成后计数归零；最多等 shutdownGracePeriodSec 秒。
        //    grace=0 → 跳过等待，直接强制关闭（保持既有快速关闭语义）。
        boolean drainComplete = true;
        if (endpoint != null && graceSec > 0) {
            long deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(graceSec);
            int lastLogged = -1;
            while (true) {
                int inFlight = endpoint.inFlight();
                if (inFlight <= 0) {
                    break;
                }
                if (inFlight != lastLogged) {
                    LOG.info("draining: waiting for {} in-flight request(s) (grace {}s)", inFlight, graceSec);
                    lastLogged = inFlight;
                }
                long remainingNs = deadlineNs - System.nanoTime();
                if (remainingNs <= 0) {
                    drainComplete = false;
                    break;
                }
                try {
                    Thread.sleep(Math.min(20L, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNs))));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    drainComplete = false;
                    break;
                }
            }
        } else if (endpoint != null) {
            drainComplete = endpoint.inFlight() <= 0;
        }
        long drainElapsedMs = System.currentTimeMillis() - stopStartMs;
        int remainingInFlight = endpoint == null ? 0 : endpoint.inFlight();
        if (drainComplete) {
            LOG.info("drain complete in {} ms (inFlight=0)", drainElapsedMs);
        } else {
            LOG.warn("drain timed out after {} ms (grace {}s): {} in-flight request(s) still active; forcing shutdown",
                    drainElapsedMs, graceSec, remainingInFlight);
        }
        // 2026-12-26：drain 指标（完成/超时计数 + 累计耗时秒；/api/v1/metrics 与 10s 聚合可读）
        drainTotalMs.addAndGet(Math.max(0L, drainElapsedMs));
        if (drainComplete) {
            metricsRegistry.counter(MetricNames.HTTP_DRAIN_COMPLETED).increment();
        } else {
            metricsRegistry.counter(MetricNames.HTTP_DRAIN_TIMEOUTS).increment();
        }
        // 排空后短暂让出 Poller：HTTP/2 等路径的响应帧是「入队 → Poller 写回」，在 drain 归零瞬间
        // 立刻 connector.stop() 可能截断最后一个已入队响应；等约 40ms 让其冲刷完。
        if (drainComplete && initialInFlight > 0 && graceSec > 0) {
            try {
                Thread.sleep(40L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        // ③ 关闭 async 线程池（owc-async-* 与 owc-async-timer）：在剩余 grace 内等待；
        //    已超时 / grace=0 → 立即 shutdownNow 中断。
        try {
            long remainingMs = drainComplete
                    ? Math.max(0L, TimeUnit.SECONDS.toMillis(graceSec) - drainElapsedMs) : 0L;
            AsyncExecutor.shutdown(remainingMs);
        } catch (Throwable t) {
            LOG.warn("Failed to shut down async executor: {}", t.toString());
        }

        // ④ WebSocket 会话清理：向升级后的连接发送 1001 关闭帧并关闭（随后 connector.stop 兜底关闭剩余连接）
        WsServerContainer ws = wsContainer;
        if (ws != null) {
            ws.closeAllSessions();
        }

        // ⑤ 停连接器（关闭剩余连接 + worker 池）→ 部署器 → Servlet 容器 → 管理面最后
        //    （管理面最后停：drain 期间 /health/ready 仍可查询到 DOWN，且管理面 shutdown 的 202 已先写回）
        if (current != null) {
            current.stop();
        }
        // 兜底：强制关闭阶段可能有极晚到达的 async 启动重新创建了执行器；连接器停稳后再清一次（无池时 no-op）
        try {
            AsyncExecutor.shutdown(0L);
        } catch (Throwable t) {
            LOG.debug("Async executor cleanup after connector stop failed: {}", t.toString());
        }
        if (deployer != null) {
            deployer.stop();
        }
        if (servletContainer != null) {
            servletContainer.stop();
        }
        if (management != null) {
            management.stop();
        }
        RemoteJmxServer jmx = remoteJmx;
        if (jmx != null) {
            jmx.stop();
            remoteJmx = null;
        }
        AccessLogValve accessLog = accessLogValve;
        if (accessLog != null) {
            accessLog.close();
        }
        WafManager wm = wafManager;
        if (wm != null) {
            wm.close();
        }
        ScheduledFuture<?> future = metricsFuture;
        if (future != null) {
            future.cancel(false);
            metricsFuture = null;
        }
        JmxMetricsExporter exporter = metricsExporter;
        if (exporter != null) {
            exporter.unregister();
            metricsExporter = null;
        }
        runtime.events().publish(new ServerEvent(TOPIC_SERVER_STOPPED, this));
    }

    @Override
    protected void destroyInternal() throws OwcException {
        if (management != null) {
            management.destroy();
        }
        if (deployer != null) {
            deployer.destroy();
        }
        if (servletContainer != null) {
            servletContainer.destroy();
        }
        Http11Connector current = connector;
        if (current != null) {
            current.destroy();
        }
        runtime.scheduler().shutdown();
        LOG.info("{} destroyed", Version.serverInfo());
        restoreDevelopmentLogging();
    }

    /** OWC-CONFIG2 D3：开发/诊断模式（--debug 或 server.development=true）→ logback root 切 DEBUG。 */
    private void applyDevelopmentLogging() {
        if (!development || developmentLogging) {
            return;
        }
        org.slf4j.Logger root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        if (root instanceof ch.qos.logback.classic.Logger lb) {
            previousRootLevel = lb.getLevel();
            lb.setLevel(ch.qos.logback.classic.Level.DEBUG);
            developmentLogging = true;
            LOG.info("Development mode: root log level set to DEBUG (detailed error pages stay disabled)");
        }
    }

    /** 恢复进入诊断模式前的 root 日志级别（避免测试/嵌入宿主被永久改为 DEBUG）。 */
    private void restoreDevelopmentLogging() {
        if (!developmentLogging) {
            return;
        }
        try {
            org.slf4j.Logger root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
            if (root instanceof ch.qos.logback.classic.Logger lb && previousRootLevel != null) {
                lb.setLevel(previousRootLevel);
            }
        } finally {
            developmentLogging = false;
            previousRootLevel = null;
        }
    }

    /** 统一运行时上下文（Phase 3 起向各组件注入）。 */
    public OwcRuntime runtime() {
        if (runtime == null) {
            throw new IllegalStateException("OwcServer not initialized yet");
        }
        return runtime;
    }

    /** HTTP 连接器（start 后可用）。 */
    public Http11Connector connector() {
        return connector;
    }

    /** Servlet 容器（通过 {@link OwcServerBuilder#webapp} 配置时可用）。 */
    public ServletContainer servletContainer() {
        return servletContainer;
    }

    /** 应用部署器（通过 {@link OwcServerBuilder#deploy} 配置时可用）。 */
    public HostDeployer deployer() {
        return deployer;
    }

    /** 指标注册表（Phase 6）。 */
    public DefaultMetricsRegistry metricsRegistry() {
        return metricsRegistry;
    }

    /** 远程 JMX 连接器（management.jmx.enabled=true 且已 start 时非 null；stop 后置 null）。 */
    public RemoteJmxServer remoteJmx() {
        return remoteJmx;
    }

    /** 最近一次 10s 聚合的快照（start 后可用）。 */
    public MetricsSnapshot metricsSnapshot() {
        MetricsAggregator aggregator = metricsAggregator;
        return aggregator == null ? MetricsSnapshot.empty() : aggregator.latest();
    }

    /** 访问日志 Valve（如果启用）。 */
    public AccessLogValve accessLogValve() {
        return accessLogValve;
    }

    /** WAF 控制面（Phase 10 P1；始终创建，waf.enabled 默认 false 时不注册 Valve）。 */
    public WafManager wafManager() {
        return wafManager;
    }

    @Override
    public WafManager waf() {
        return wafManager;
    }

    // ---- 管理面只读运行时视图（2026-12-25：/api/v1/config · /threads · /connections） ----

    @Override
    public Path applicationsDir() {
        Path dir = applicationsDir;
        return dir != null ? dir : baseDir.resolve("apps");
    }

    @Override
    public Path configFile() {
        return configFile != null ? configFile.toAbsolutePath().normalize()
                : baseDir.resolve("conf").resolve("server.json");
    }

    @Override
    public Map<String, Object> threadPoolStats() {
        Http11Connector c = connector;
        NioEndpoint ep = c == null ? null : c.endpoint();
        ThreadPoolExecutor pool = ep == null ? null : ep.workerPool();
        if (pool == null) {
            return Map.of();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", "owc-http-worker");
        m.put("poolSize", pool.getPoolSize());
        m.put("activeCount", pool.getActiveCount());
        m.put("corePoolSize", pool.getCorePoolSize());
        m.put("maximumPoolSize", pool.getMaximumPoolSize());
        m.put("largestPoolSize", pool.getLargestPoolSize());
        m.put("queueSize", pool.getQueue().size());
        m.put("queueRemainingCapacity", pool.getQueue().remainingCapacity());
        m.put("taskCount", pool.getTaskCount());
        m.put("completedTaskCount", pool.getCompletedTaskCount());
        return m;
    }

    @Override
    public Map<String, Object> asyncPoolStats() {
        // AsyncContext.start 的进程级 owc-async-N 线程池（有界线程 + 有界队列；未初始化时统计为 0）
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", "owc-async");
        m.put("maxThreads", AsyncExecutor.maxThreads());
        m.put("queueSize", AsyncExecutor.queueSize());
        m.put("active", AsyncExecutor.activeCount());
        m.put("queued", AsyncExecutor.queuedCount());
        m.put("poolSize", AsyncExecutor.threadCount());
        m.put("rejected", AsyncExecutor.rejectedCount());
        m.put("initialized", AsyncExecutor.isActive());
        return m;
    }

    @Override
    public Map<String, Object> connectionStats() {
        Http11Connector c = connector;
        NioEndpoint ep = c == null ? null : c.endpoint();
        if (ep == null) {
            return Map.of();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("active", ep.connectionCount());
        m.put("maxConnections", ep.config().maxConnections());
        return m;
    }

    @Override
    public List<Map<String, Object>> connectionSnapshots() {
        Http11Connector c = connector;
        NioEndpoint ep = c == null ? null : c.endpoint();
        if (ep == null) {
            return List.of();
        }
        long now = System.currentTimeMillis();
        List<Map<String, Object>> out = new ArrayList<>();
        for (NioEndpoint.ConnectionSnapshot s : ep.connectionSnapshots()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.id());
            m.put("remoteAddr", s.remoteAddr());
            m.put("remotePort", s.remotePort());
            m.put("state", s.state());
            m.put("tls", s.tls());
            m.put("keepAlive", s.keepAlive());
            m.put("upgraded", s.upgraded());
            m.put("lastActivityMs", s.lastActivityMs());
            m.put("idleMs", Math.max(0, now - s.lastActivityMs()));
            m.put("requestCount", s.requestCount());
            out.add(m);
        }
        return out;
    }

    /** 管理面服务器（通过 {@link OwcServerBuilder#management()} 启用时可用）。 */
    public ManagementServer management() {
        return management;
    }

    /** WebSocket 服务端容器（通过 {@link OwcServerBuilder#websocket} 启用时可用）。 */
    public WsServerContainer websocket() {
        return wsContainer;
    }

    // ------------------------------------------------------------------
    // ManagementContext（owc-management 管理面访问运行时的桥接）
    // ------------------------------------------------------------------

    @Override
    public String serverInfo() {
        // 2026-12-26 第四轮：server.name 接线（默认 "OpenWeb Container" → 与 Version.serverInfo() 完全一致）
        String name = serverName;
        return (name == null || name.isEmpty() ? "OpenWeb Container" : name) + "/" + Version.VERSION;
    }

    @Override
    public long uptimeMs() {
        long started = startedAtMs;
        return started == 0 ? 0 : Math.max(0, System.currentTimeMillis() - started);
    }

    @Override
    public int httpPort() {
        return port();
    }

    @Override
    public boolean ready() {
        if (draining || getState() != LifecycleState.STARTED) {
            return false;
        }
        Http11Connector c = connector;
        if (c == null || c.getState() != LifecycleState.STARTED) {
            return false;
        }
        HostDeployer d = deployer;
        if (d != null) {
            for (DeploymentStatus status : d.statuses()) {
                if (status.state() == DeploymentState.DEPLOYING) {
                    return false;
                }
            }
        }
        return true;
    }

    /** 是否处于优雅关闭 drain 中（stop 开始后为 true；期间 /health/ready 返回 DOWN）。 */
    @Override
    public boolean draining() {
        return draining;
    }

    /** 生效的 server.shutdownGracePeriodSec（秒；0=立即关闭，默认 30）。 */
    public int shutdownGracePeriodSec() {
        return shutdownGracePeriodSec;
    }

    @Override
    public MetricsSnapshot metrics() {
        // 即时快照（/api/v1/metrics 反映当前值）；10s 聚合快照经 metricsSnapshot()
        return metricsRegistry.snapshot();
    }

    @Override
    public Set<String> metricCounterNames() {
        // /api/v1/metrics/prometheus 的 TYPE/_total 判定：计数器集合来自同一注册表
        return metricsRegistry.counterNames();
    }

    @Override
    public void requestShutdown(String reason) {
        // 异步：避免在管理面 Worker 线程内停止管理连接器自身（先让 202 响应写回）。
        // 延迟 1s：全量负载/GC 停顿下响应写出可能晚于 200ms，过短的窗口会让 202 丢失（CLI 偶发失败）。
        runtime.scheduler().schedule(() -> runtime.requestShutdown(reason, 0), 1000, TimeUnit.MILLISECONDS);
    }

    public Path baseDir() {
        return baseDir;
    }

    /** 实际 HTTP 端口（init 后有效；port=0 时为系统分配端口）。 */
    public int port() {
        Http11Connector current = connector;
        return current == null ? configuredPort : current.port();
    }

    public boolean development() {
        return development;
    }

    /** 默认 Realm：{@code <baseDir>/conf/realm.properties}（不存在 → null = 未配置；OWC-DESIGN-014）。 */
    private com.openweb.owc.servlet.security.Realm loadDefaultRealm() {
        try {
            return com.openweb.owc.servlet.security.PropertiesRealm.loadIfExists(
                    baseDir.resolve("conf").resolve("realm.properties"));
        } catch (java.io.IOException e) {
            LOG.warn("Failed to load conf/realm.properties: {}", e.toString());
            return null;
        }
    }

    /**
     * 会话持久化配置（每个 Context 独立 store 实例）：
     * <ul>
     *   <li>{@code session.persistence=file} → {@code FileSessionStore}（{@code session.storeDir} 默认 work/sessions）；</li>
     *   <li>{@code session.persistence=jdbc} → {@code JdbcSessionStore}（{@code session.jdbc.url/user/password/table/initSchema}）；
     *       启动期即初始化（连接 + 建表/探测）→ 失败 fail-fast，不回退内存存储。</li>
     * </ul>
     */
    private void configureSessionStore(ServletContainer container) throws ConfigException {
        try {
            ConfigNode session = runtime.config().root().child("session");
            String persistence = session.text("persistence", "memory").trim();
            if ("file".equalsIgnoreCase(persistence)) {
                String storeDir = session.text("storeDir", "work/sessions");
                Path sessionDirectory = baseDir.resolve(storeDir);
                container.setSessionStoreFactory(
                        () -> new com.openweb.owc.session.FileSessionStore(sessionDirectory));
                LOG.info("Session persistence enabled (file store: {})", sessionDirectory);
            } else if ("jdbc".equalsIgnoreCase(persistence)) {
                ConfigNode jdbc = session.child("jdbc");
                final String url = jdbc.text("url", "").trim();
                final String user = jdbc.text("user", null);
                final String password = jdbc.text("password", null);
                final String table = jdbc.text("table", com.openweb.owc.session.JdbcSessionStore.DEFAULT_TABLE);
                final boolean initSchema = jdbc.flag("initSchema", true);
                if (url.isEmpty()) {
                    throw new ConfigException("session.jdbc.url is required when session.persistence=jdbc");
                }
                // 启动期 fail-fast：建表/探测表并验证连接（实例无状态，可丢弃）
                final String validatedTable;
                try {
                    com.openweb.owc.session.JdbcSessionStore prototype = new com.openweb.owc.session.JdbcSessionStore(
                            url, user, password, table, initSchema);
                    prototype.initialize();
                    validatedTable = prototype.table();
                } catch (Exception e) {
                    throw new ConfigException("JDBC session store initialization failed: " + e.getMessage(), e);
                }
                container.setSessionStoreFactory(
                        () -> new com.openweb.owc.session.JdbcSessionStore(
                                url, user, password, validatedTable, initSchema));
                LOG.info("Session persistence enabled (jdbc store: table={}, initSchema={})", validatedTable, initSchema);
            }
        } catch (ConfigException e) {
            throw e;
        } catch (Exception e) {
            LOG.warn("Session persistence configuration failed: {}", e.toString());
        }
    }

    private void ensureDirectories() throws ConfigException {
        try {
            Files.createDirectories(baseDir.resolve("logs"));
            Files.createDirectories(baseDir.resolve("work"));
            Files.createDirectories(baseDir.resolve("temp"));
            Files.createDirectories(baseDir.resolve("apps"));
        } catch (Exception e) {
            throw new ConfigException("Failed to create base directories under [" + baseDir + "]: "
                    + e.getMessage(), e);
        }
    }

    /**
     * 读取 {@code session.*} 默认值（2026-12-26 第四轮接线：cookieName / timeoutMin / httpOnly / sameSite /
     * maxSessionsPerContext）；非法值启动 fail-fast。web.xml {@code <session-config>} 显式值优先（见 HostDeployer）。
     */
    private static SessionDefaults readSessionDefaults(ConfigNode root) throws ConfigException {
        // 约束（timeout/cookieName/sameSite/maxSessions）已由 StartupConfigValidator 在 validateConfig 校验；
        // 此处仅做已校验值的读取/规范化（保持 web.xml <session-config> 优先的既有语义）。
        ConfigNode session = root.child("session");
        int timeoutMin = session.number("timeoutMin", 30);
        String cookieName = session.text("cookieName", "JSESSIONID").trim();
        boolean httpOnly = session.flag("httpOnly", true);
        String sameSiteRaw = session.text("sameSite", "Lax").trim();
        String sameSite = switch (sameSiteRaw.toLowerCase(Locale.ROOT)) {
            case "lax" -> "Lax";
            case "strict" -> "Strict";
            case "none" -> "None";
            default -> throw new ConfigException("session.sameSite must be one of Lax|Strict|None, got \""
                    + sameSiteRaw + "\"");
        };
        int maxSessions = session.number("maxSessionsPerContext", 10000);
        return new SessionDefaults(timeoutMin, cookieName, httpOnly, sameSite, maxSessions);
    }

    /**
     * 启动前配置校验（fail-fast；完整安全校验由 owc check 承担，Phase 6）。
     *
     * <p>OWC-CONFIG2 P0：启动期约束统一由 {@link StartupConfigValidator} 校验（与 {@code owc check} 共用同一实现），
     * 首条违规按既有 ConfigException 文案抛出；此处只额外校验不在该共享清单内的 accessLog 轮转参数。</p>
     */
    private void validateConfig(ConfigNode root) throws ConfigException {
        List<StartupConfigValidator.Violation> violations = StartupConfigValidator.validate(root);
        if (!violations.isEmpty()) {
            throw new ConfigException(violations.get(0).message());
        }
        int shutdownGrace = root.number("server.shutdownGracePeriodSec", 30);
        this.shutdownGracePeriodSec = shutdownGrace;
        // OWC-CONFIG2 D8：accessLog 轮转参数（opt-in；rotateSizeMb<=0 关闭；keepFiles>=1）
        long rotateSizeMb = root.longNumber("accessLog.rotateSizeMb", 0L);
        if (rotateSizeMb < 0) {
            throw new ConfigException("accessLog.rotateSizeMb must be >= 0, got " + rotateSizeMb);
        }
        int keepFiles = root.number("accessLog.keepFiles", 5);
        if (keepFiles < 0 || keepFiles > 1000) {
            throw new ConfigException("accessLog.keepFiles must be 0..1000, got " + keepFiles);
        }
    }
}
