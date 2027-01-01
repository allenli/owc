package com.openweb.owc.deployer;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import jakarta.servlet.ServletRegistration;
import jakarta.servlet.FilterRegistration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.classloader.JarScanner;
import com.openweb.owc.classloader.LeakDetector;
import com.openweb.owc.classloader.WebappClassLoader;
import com.openweb.owc.container.ServletContainer;
import com.openweb.owc.container.StandardContext;
import com.openweb.owc.core.exception.OwcException;
import com.openweb.owc.core.lifecycle.LifecycleBase;
import com.openweb.owc.core.lifecycle.LifecycleException;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.core.scheduler.Scheduler;
import com.openweb.owc.servlet.ApplicationContextImpl;
import com.openweb.owc.servlet.DefaultServlet;
import com.openweb.owc.servlet.UrlPatternSupport;
import com.openweb.owc.jsp.JspServlet;
import com.openweb.owc.jsp.taglib.TaglibMapping;
import com.openweb.owc.jsp.taglib.TldParser;
import com.openweb.owc.jsp.taglib.TldScanner;
import com.openweb.owc.websocket.WsServerContainer;
import com.openweb.owc.websocket.WsWarDeployer;

/**
 * 主机级部署器：WAR / 展开目录部署、卸载、重载、热部署（轮询 appBase）、失败回滚、泄漏清理。
 *
 * <p>部署管线：WarExtractor（Zip Slip / zip bomb 防护）→ WebappClassLoader →
 * WebXmlParser（web.xml + web-fragment 合并，禁 DTD/XXE）→ AnnotationScanner（ASM）→
 * SciProcessor（SCI + @HandlesTypes）→ StandardContext init/start。</p>
 */
public final class HostDeployer extends LifecycleBase implements Deployer {

    private static final Logger LOG = LoggerFactory.getLogger(HostDeployer.class);
    private static final String DEPLOYED_SUBDIR = "deployed";

    /** 系统属性：周期泄漏检测间隔（毫秒；默认 {@value #DEFAULT_LEAK_DETECT_INTERVAL_MS}；<=0 禁用）。 */
    public static final String LEAK_DETECT_INTERVAL_PROPERTY = "owc.leakDetectIntervalMs";
    /** 周期泄漏检测默认间隔：60s（对已部署应用周期调用 {@link LeakDetector#cleanup}）。 */
    public static final long DEFAULT_LEAK_DETECT_INTERVAL_MS = 60_000L;

    private final ServletContainer container;
    private final Path appBase;
    private final Path workDir;
    private final Scheduler scheduler;
    private final DeployerConfig config;
    private final AnnotationScanner annotationScanner = new AnnotationScanner();
    private final SciProcessor sciProcessor = new SciProcessor();

    private final Object lock = new Object();
    private final Map<String, DeploymentStatus> statuses = new LinkedHashMap<>();
    private final Map<String, Deployment> deployments = new LinkedHashMap<>();
    private final Map<String, Long> failedStamps = new HashMap<>();
    /** 显式 undeploy 的制品 stamp：制品未变化前不再自动重部署（避免扫描线程立刻把刚卸载的应用装回来）。 */
    private final Map<String, Long> suppressedStamps = new HashMap<>();
    /** 每个已部署 webapp 的独立 WebSocket 容器（contextPath → 子容器；卸载/失败时 detach）。 */
    private final Map<String, WsServerContainer> wsContextContainers = new HashMap<>();
    /** {@code contextPathOf} 的 {@code <default-context-path>} 解析缓存（artifact → stamp + 路径）。 */
    private final Map<Path, DefaultContextPath> defaultContextPathCache = new ConcurrentHashMap<>();
    /** appBase 内同一 context 多制品冲突的告警去重（key=context|chosen|ignored；冲突消失时清理）。 */
    private final Set<String> warnedContextConflicts = new HashSet<>();

    /** 缓存项：制品 stamp 不变时无需重复读 WEB-INF/web.xml。 */
    private record DefaultContextPath(long stamp, String contextPath) {
    }

    private volatile ScheduledFuture<?> scanFuture;
    /** 周期泄漏检测任务（60s 默认；系统属性 owc.leakDetectIntervalMs 可覆盖；<=0 禁用）。 */
    private volatile ScheduledFuture<?> leakDetectFuture;
    private final AtomicLong leakDetectRuns = new AtomicLong();
    private final AtomicLong leakDetectLeaks = new AtomicLong();

    private static final class Deployment {
        final Path artifact;
        final long stamp;
        final StandardContext context;
        final WebappClassLoader classLoader;
        /** unpackWars=false 时挂载的 WAR zipfs；展开/目录部署为 null。卸载/失败/stop 时 close。 */
        final FileSystem warFileSystem;
        /** appBase 之外显式手工部署（目录或 WAR）：不因不在 appBase 被当作「源已移除」卸载。 */
        final boolean external;
        /** reload-sensitive 指纹（目录：WEB-INF class/lib/web.xml 及非 JSP 开发模式时的 JSP/TLD；WAR=文件 stamp）。 */
        final long reloadStamp;
        /** JSP 是否处于「请求时热编译」状态（jsp.development=true 且已注册 *.jsp 映射）：此时 JSP/TLD 变更不触发 reload。 */
        final boolean jspLive;

        Deployment(Path artifact, long stamp, StandardContext context, WebappClassLoader classLoader,
                   FileSystem warFileSystem, boolean external, long reloadStamp, boolean jspLive) {
            this.artifact = artifact;
            this.stamp = stamp;
            this.context = context;
            this.classLoader = classLoader;
            this.warFileSystem = warFileSystem;
            this.external = external;
            this.reloadStamp = reloadStamp;
            this.jspLive = jspLive;
        }
    }

    /** prepareWebappRoot 结果：webapp 根目录 + 打包 WAR 时挂载的 zipfs（需由部署器关闭）。 */
    private record PreparedWebapp(Path root, FileSystem warFileSystem) {
    }

    public HostDeployer(ServletContainer container, Path appBase, Path workDir, Scheduler scheduler,
                        DeployerConfig config) {
        this.container = container;
        this.appBase = appBase.toAbsolutePath().normalize();
        this.workDir = workDir.toAbsolutePath().normalize();
        this.scheduler = scheduler;
        this.config = config == null ? DeployerConfig.defaults() : config;
    }

    @Override
    protected String componentName() {
        return "HostDeployer[" + appBase.getFileName() + "]";
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @Override
    protected void initInternal() throws OwcException {
        try {
            Files.createDirectories(appBase);
            Files.createDirectories(workDir.resolve(DEPLOYED_SUBDIR));
        } catch (IOException e) {
            throw new LifecycleException("Cannot prepare deployment directories: " + e.getMessage(), e);
        }
    }

    @Override
    protected void startInternal() throws OwcException {
        synchronized (lock) {
            scanLocked(true);
        }
        // 2026-12-30：autoDeploy 管 appBase 发现/增删/WAR 替换；reloadable 管已部署目录应用的
        // reload-sensitive 变更 → Context reload。两者任一开启都需要周期扫描（缺省 reloadable 跟随 autoDeploy）。
        if ((config.autoDeploy() || config.reloadable()) && scheduler != null) {
            scanFuture = scheduler.scheduleAtFixedRate(this::scanSafely,
                    config.scanIntervalMs(), config.scanIntervalMs(), TimeUnit.MILLISECONDS);
        }
        // 周期泄漏检测（2026-12-26）：默认 60s 对当前已部署应用调用 LeakDetector.cleanup；
        // 系统属性 owc.leakDetectIntervalMs 可覆盖（测试用短间隔），<=0 禁用。stop 时取消。
        long leakIntervalMs = leakDetectIntervalMs();
        if (leakIntervalMs > 0 && scheduler != null) {
            leakDetectFuture = scheduler.scheduleAtFixedRate(this::leakDetectSafely,
                    leakIntervalMs, leakIntervalMs, TimeUnit.MILLISECONDS);
        }
        LOG.info("HostDeployer started (appBase={}, autoDeploy={}, reloadable={}, scanIntervalMs={}, "
                        + "leakDetectIntervalMs={})",
                appBase, config.autoDeploy(), config.reloadable(), config.scanIntervalMs(), leakIntervalMs);
    }

    @Override
    protected void stopInternal() throws OwcException {
        ScheduledFuture<?> future = scanFuture;
        if (future != null) {
            future.cancel(false);
            scanFuture = null;
        }
        ScheduledFuture<?> leakFuture = leakDetectFuture;
        if (leakFuture != null) {
            leakFuture.cancel(false);
            leakDetectFuture = null;
        }
        synchronized (lock) {
            for (String contextPath : new ArrayList<>(deployments.keySet())) {
                try {
                    undeployLocked(contextPath);
                } catch (Throwable t) {
                    LOG.warn("Failed to undeploy [{}] during stop: {}", contextPath, t.toString());
                }
            }
        }
    }

    @Override
    protected void destroyInternal() throws OwcException {
        // 无额外资源
    }

    // ------------------------------------------------------------------
    // 周期泄漏检测（2026-12-26）
    // ------------------------------------------------------------------

    /**
     * 周期泄漏检测间隔（毫秒；默认 {@value #DEFAULT_LEAK_DETECT_INTERVAL_MS}，<=0 禁用）。
     * 可由系统属性 {@value #LEAK_DETECT_INTERVAL_PROPERTY} 覆盖（便于测试/调优；非法值回退默认）。
     */
    public static long leakDetectIntervalMs() {
        String raw = System.getProperty(LEAK_DETECT_INTERVAL_PROPERTY);
        if (raw == null || raw.isBlank()) {
            return DEFAULT_LEAK_DETECT_INTERVAL_MS;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            LOG.warn("Invalid {} value [{}]; using default {} ms",
                    LEAK_DETECT_INTERVAL_PROPERTY, raw, DEFAULT_LEAK_DETECT_INTERVAL_MS);
            return DEFAULT_LEAK_DETECT_INTERVAL_MS;
        }
    }

    /** 周期泄漏检测已执行轮数（累计；日志/指标/测试用）。 */
    public long leakDetectRuns() {
        return leakDetectRuns.get();
    }

    /** 周期泄漏检测累计清理到的引用数（JDBC 驱动 + ThreadLocal；累计；日志/指标/测试用）。 */
    public long leakDetectLeaksFound() {
        return leakDetectLeaks.get();
    }

    /** 周期任务入口：任何异常只记日志，绝不中断后续调度。 */
    private void leakDetectSafely() {
        try {
            leakDetectOnce();
        } catch (Throwable t) {
            LOG.warn("Periodic leak detection failed: {}", t.toString());
        }
    }

    /**
     * 执行一轮周期泄漏检测：对当前每个已部署应用调用 {@link LeakDetector#cleanupWithReport}。
     *
     * <p>清理到引用（JDBC 驱动 / ThreadLocal）时记 WARN 并累计泄漏计数；返回本轮汇总。
     * 与卸载时的同步 cleanup 独立（卸载路径不受影响）；本方法不抛异常。</p>
     */
    public LeakDetector.CleanupReport leakDetectOnce() {
        // 在锁内快照当前 deployments 的 classLoader（避免持有锁调用 cleanup / 打日志）
        List<Map.Entry<String, WebappClassLoader>> targets = new ArrayList<>();
        synchronized (lock) {
            for (Map.Entry<String, Deployment> entry : deployments.entrySet()) {
                targets.add(Map.entry(entry.getKey(), entry.getValue().classLoader));
            }
        }
        int drivers = 0;
        int locals = 0;
        for (Map.Entry<String, WebappClassLoader> target : targets) {
            String contextPath = target.getKey().isEmpty() ? "/" : target.getKey();
            try {
                LeakDetector.CleanupReport report = LeakDetector.cleanupWithReport(target.getValue());
                drivers += report.driversDeregistered();
                locals += report.threadLocalsCleared();
                if (report.total() > 0) {
                    LOG.warn("Leak detection cleaned {} reference(s) for [{}]: jdbcDrivers={}, threadLocals={}",
                            report.total(), contextPath, report.driversDeregistered(), report.threadLocalsCleared());
                }
            } catch (Throwable t) {
                LOG.debug("Leak detection failed for [{}]: {}", contextPath, t.toString());
            }
        }
        long runs = leakDetectRuns.incrementAndGet();
        int total = drivers + locals;
        if (total > 0) {
            long cumulative = leakDetectLeaks.addAndGet(total);
            LOG.warn("Periodic leak detection: cleaned {} reference(s) across {} deployed application(s) "
                    + "(runs={}, totalCleaned={})", total, targets.size(), runs, cumulative);
        } else {
            LOG.debug("Periodic leak detection: no leaks found (deployed={}, runs={})", targets.size(), runs);
        }
        return new LeakDetector.CleanupReport(drivers, locals);
    }

    // ------------------------------------------------------------------
    // Deployer
    // ------------------------------------------------------------------

    @Override
    public DeploymentStatus deploy(Path artifact) throws DeployException {
        synchronized (lock) {
            return deployLocked(artifact.toAbsolutePath().normalize());
        }
    }

    @Override
    public void undeploy(String contextPath) throws DeployException {
        synchronized (lock) {
            undeployLocked(normalizeContext(contextPath), true);
        }
    }

    @Override
    public void reload(String contextPath) throws DeployException {
        synchronized (lock) {
            reloadLocked(normalizeContext(contextPath));
        }
    }

    @Override
    public void start(String contextPath) throws DeployException {
        synchronized (lock) {
            startLocked(normalizeContext(contextPath));
        }
    }

    @Override
    public void stop(String contextPath) throws DeployException {
        synchronized (lock) {
            stopLocked(normalizeContext(contextPath));
        }
    }

    /** 启动一个已部署（STOPPED）的应用；已 RUNNING → 幂等返回。 */
    private void startLocked(String contextPath) throws DeployException {
        Deployment deployment = deployments.get(contextPath);
        if (deployment == null) {
            throw new DeployException("No deployment for context [" + contextPath + "]");
        }
        DeploymentStatus status = statuses.get(contextPath);
        try {
            if (deployment.context.getState() != LifecycleState.STARTED) {
                deployment.context.start();
            }
            if (status != null) {
                status.setState(DeploymentState.RUNNING, "");
            }
            LOG.info("Started [{}]", contextPath.isEmpty() ? "/" : contextPath);
        } catch (Throwable t) {
            String message = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            if (status != null) {
                status.setState(DeploymentState.FAILED, "start failed: " + message);
            }
            throw new DeployException("Failed to start [" + contextPath + "]: " + message, t);
        }
    }

    /** 停止一个已部署的应用（Context stop；保留 Deployment 以便再次 start）。 */
    private void stopLocked(String contextPath) throws DeployException {
        Deployment deployment = deployments.get(contextPath);
        if (deployment == null) {
            throw new DeployException("No deployment for context [" + contextPath + "]");
        }
        DeploymentStatus status = statuses.get(contextPath);
        try {
            if (deployment.context.getState() == LifecycleState.STARTED) {
                deployment.context.stop();
            }
            if (status != null) {
                status.setState(DeploymentState.STOPPED, "stopped by management API");
            }
            LOG.info("Stopped [{}]", contextPath.isEmpty() ? "/" : contextPath);
        } catch (Throwable t) {
            String message = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            throw new DeployException("Failed to stop [" + contextPath + "]: " + message, t);
        }
    }

    @Override
    public DeploymentStatus status(String contextPath) {
        synchronized (lock) {
            return statuses.get(normalizeContext(contextPath));
        }
    }

    @Override
    public List<DeploymentStatus> statuses() {
        synchronized (lock) {
            return new ArrayList<>(statuses.values());
        }
    }

    @Override
    public ClassLoader classLoader(String contextPath) {
        synchronized (lock) {
            Deployment deployment = deployments.get(normalizeContext(contextPath));
            return deployment == null ? null : deployment.classLoader;
        }
    }

    @Override
    public String contextPathOf(Path artifact) {
        // Servlet 6.0 §10.1：<default-context-path> 存在时优先于 WAR/目录名（TCK defaultcontextpath）。
        String fromDescriptor = defaultContextPathOf(artifact);
        if (fromDescriptor != null) {
            return fromDescriptor;
        }
        String name = artifact.getFileName().toString();
        if (name.toLowerCase(Locale.ROOT).endsWith(".war")) {
            name = name.substring(0, name.length() - 4);
        }
        if (name.isEmpty() || "ROOT".equals(name)) {
            return "";
        }
        return "/" + name;
    }

    /**
     * 读取制品 WEB-INF/web.xml 的 {@code <default-context-path>}（WAR 用 ZipFile 直接读条目，目录直接读文件；
     * 有界读取，解析失败/未声明 → null 回退按制品名）。按制品 stamp 缓存，避免扫描线程每轮重复解包。
     */
    private String defaultContextPathOf(Path artifact) {
        if (artifact == null) {
            return null;
        }
        long stamp;
        try {
            stamp = stampOf(artifact);
        } catch (RuntimeException e) {
            return null;
        }
        DefaultContextPath cached = defaultContextPathCache.get(artifact);
        if (cached != null && cached.stamp() == stamp) {
            return cached.contextPath();
        }
        String resolved = null;
        byte[] bytes = readWebXmlBytes(artifact);
        if (bytes != null) {
            try {
                WebXml web = new WebXmlParser().parse(new ByteArrayInputStream(bytes));
                resolved = normalizeDefaultContextPath(web.getDefaultContextPath());
            } catch (RuntimeException | DeployException e) {
                LOG.debug("Cannot read <default-context-path> from [{}]: {}", artifact, e.toString());
            }
        }
        defaultContextPathCache.put(artifact, new DefaultContextPath(stamp, resolved));
        return resolved;
    }

    /** 规范化 {@code <default-context-path>}："/" → ""；非法值 → null（回退制品名）。 */
    private static String normalizeDefaultContextPath(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String p = raw.trim();
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        if (p.contains("..") || p.contains("?") || p.contains("#") || p.contains("\\")) {
            return null;
        }
        return "/".equals(p) ? "" : p;
    }

    /** 有界读取制品 WEB-INF/web.xml（≤ 4 MiB）；不存在/读取失败 → null。 */
    private static byte[] readWebXmlBytes(Path artifact) {
        final int max = 4 * 1024 * 1024;
        try {
            if (Files.isDirectory(artifact)) {
                Path webXml = artifact.resolve("WEB-INF").resolve("web.xml");
                if (!Files.isRegularFile(webXml)) {
                    return null;
                }
                try (InputStream in = Files.newInputStream(webXml)) {
                    return readBounded(in, max);
                }
            }
            if (!Files.isRegularFile(artifact)) {
                return null;
            }
            try (ZipFile zf = new ZipFile(artifact.toFile())) {
                ZipEntry entry = zf.getEntry("WEB-INF/web.xml");
                if (entry == null || entry.isDirectory()) {
                    return null;
                }
                try (InputStream in = zf.getInputStream(entry)) {
                    return readBounded(in, max);
                }
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static byte[] readBounded(InputStream in, int max) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (out.size() + n > max) {
                return null;
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------------
    // 部署实现（持有 lock）
    // ------------------------------------------------------------------

    private DeploymentStatus deployLocked(Path artifact) throws DeployException {
        String contextPath = contextPathOf(artifact);
        if (deployments.containsKey(contextPath)) {
            undeployLocked(contextPath);
        }
        if (container.context(contextPath) != null) {
            throw new DeployException("Context path [" + contextPath + "] is already in use");
        }

        DeploymentStatus status = new DeploymentStatus(contextPath, artifact.toString());
        statuses.put(contextPath, status);
        status.setState(DeploymentState.DEPLOYING, "");
        failedStamps.remove(contextPath);
        suppressedStamps.remove(contextPath);

        StandardContext context = null;
        WebappClassLoader classLoader = null;
        FileSystem warFileSystem = null;
        ClassLoader previousTccl = Thread.currentThread().getContextClassLoader();
        try {
            PreparedWebapp prepared = prepareWebappRoot(artifact, contextPath);
            Path webappRoot = prepared.root();
            warFileSystem = prepared.warFileSystem();
            classLoader = new WebappClassLoader(webappRoot, HostDeployer.class.getClassLoader());
            // 部署期间 TCCL = WebappClassLoader：Spring/Struts/Spring Boot 等框架通过
            // ClassUtils.getDefaultClassLoader()（= TCCL）加载类/资源（contextClass、struts.xml、
            // AutoConfiguration.imports 等）——容器必须设置，否则框架找不到 WEB-INF/lib 中的类。
            Thread.currentThread().setContextClassLoader(classLoader);
            WebXml web = buildWebXml(webappRoot);

            context = container.addContext(contextPath);
            ApplicationContextImpl servletContext = context.servletContext();
            servletContext.setClassLoader(classLoader);
            servletContext.setDocBase(webappRoot);
            // Servlet 6.0 §4.4：ServletContext 属性 jakarta.servlet.context.tempdir 指向一个存在的目录（TCK GetServletTempDirTest）。
            try {
                Path contextTemp = contextTempDirFor(contextPath);
                Files.createDirectories(contextTemp);
                servletContext.setAttribute("jakarta.servlet.context.tempdir", contextTemp.toFile());
            } catch (IOException | RuntimeException e) {
                LOG.warn("Unable to prepare ServletContext temp dir for [{}]: {}", contextPath, e.toString());
            }
            // Jakarta WebSocket 2.1：为该 Context 安装独立的 WsServerContainer（ServletContext 属性
            // jakarta.websocket.server.ServerContainer 指向它）；后续 SCI 与 ServletContextListener
            // 通过该属性 addEndpoint() 的端点都进入本 webapp 的端点表，而不是全局容器。
            WsServerContainer wsContext = installWebSocketContext(contextPath, servletContext);
            // 2026-12-26：Servlet 6.0 addJspFile 的 JSP servlet 工厂（与自动注册共用同一配置）。
            servletContext.setJspServletFactory(jspFile -> newJspServlet(webappRoot, web, jspFile, servletContext));
            // 2026-12-27：JspFactory 默认实现必须在 ServletContextListener 执行之前安装——TCK
            // jsp_compelresolver_web / jsp_jspapplicationcontext_web 的 contextInitialized 会调用
            // JspFactory.getDefaultFactory().getJspApplicationContext(...)（此前仅在首个 JSP 请求的
            // JspServlet.ensureRuntime() 中安装 → contextInitialized 得到 null）。JspServlet 内保留幂等安装。
            installDefaultJspFactory();
            List<String> warnings = applyWebXml(context, servletContext, web);
            status.setWarnings(warnings);
            registerTldListeners(webappRoot, servletContext, web);
            registerJspIfNeeded(webappRoot, servletContext, web);
            // JSP 3.1 §JSP.6.2：jsp-property-group 的 URL 模式参与路由特异性比较（JSP 页面优先于同等/较弱 servlet 映射）。
            if (web != null && !web.getJspPropertyGroups().isEmpty()) {
                java.util.List<String> pgPatterns = new java.util.ArrayList<>();
                for (WebXml.JspPropertyGroupDef g : web.getJspPropertyGroups()) {
                    pgPatterns.addAll(g.getUrlPatterns());
                }
                context.setJspPropertyGroupPatterns(pgPatterns);
            }

            List<String> allClassNames = annotationScanner.scanAllClassNames(webappRoot,
                    new HashSet<>(web.getAnnotationExcludedJars()));
            sciProcessor.process(classLoader, servletContext, allClassNames);
            // WebSocket 2.1 WAR 集成：扫描 @ServerEndpoint / ServerApplicationConfig，校验（非法端点
            // 让部署 FAILED）并注册到本 Context 的 WsServerContainer。必须在 context.init() 之前完成：
            // ServletContextListener/SCI 在初始化期间还可继续 addEndpoint（spec/servercontainer/addendpoint）。
            if (wsContext != null) {
                deployWebSocketEndpoints(webappRoot, classLoader, wsContext);
            }
            // 默认静态资源 Servlet 的兜底注册必须在 SCI 之后：Spring Boot 的
            // SpringBootServletInitializer 在 SCI 期间动态注册 DispatcherServlet（映射 "/"）；
            // 若默认 Servlet 先占 "/" 会把 DispatcherServlet 压住（Spring Boot WAR → 404）。
            // 顺序：web.xml/注解/SCI 声明的 "/" 映射优先；都没有时才注册 owc-default（Tomcat 语义）。
            registerDefaultServletIfNeeded(webappRoot, servletContext, web);

            context.init();
            context.start();

            long stamp;
            long reloadStamp;
            boolean jspLive = false;
            if (Files.isDirectory(artifact)) {
                Fingerprint fp = fingerprintOf(artifact);
                stamp = fp.fullStamp();
                jspLive = isJspLive(servletContext);
                reloadStamp = reloadStampOf(fp, jspLive);
            } else {
                stamp = stampOf(artifact);
                reloadStamp = stamp;
            }
            boolean external = isExternalArtifact(artifact);
            deployments.put(contextPath, new Deployment(artifact, stamp, context, classLoader, warFileSystem,
                    external, reloadStamp, jspLive));
            status.setState(DeploymentState.RUNNING, "");
            LOG.info("Deployed [{}] from [{}]{}{}{}", contextPath.isEmpty() ? "/" : contextPath, artifact,
                    warFileSystem == null ? "" : " (packed WAR, zipfs; not unpacked)",
                    external ? " [manual external deployment]" : "",
                    Files.isDirectory(artifact) ? " (exploded directory; reloadable=" + config.reloadable()
                            + ", jspLive=" + jspLive + ")" : "");
            return status;
        } catch (Throwable t) {
            failedStamps.put(contextPath, stampOf(artifact));
            cleanupFailed(context, classLoader, warFileSystem, contextPath, artifact);
            String message = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            status.setState(DeploymentState.FAILED, message);
            LOG.warn("Deployment failed for [{}] from [{}]: {}", contextPath, artifact, message, t);
            throw new DeployException("Deployment failed for [" + contextPath + "]: " + message, t);
        } finally {
            Thread.currentThread().setContextClassLoader(previousTccl);
        }
    }

    /**
     * 为部署的 webapp Context 安装独立的 {@link WsServerContainer}：宿主容器由 ServletContainer 的
     * 全局 Context 属性（{@code jakarta.websocket.server.ServerContainer}）提供，子容器登记到宿主
     * 路由表并把本 Context 的 ServletContext 属性改为指向子容器。未启用 WebSocket 时返回 null。
     */
    private WsServerContainer installWebSocketContext(String contextPath,
                                                      ApplicationContextImpl servletContext) {
        Object attr = servletContext.getAttribute(WsServerContainer.SERVER_CONTAINER_ATTRIBUTE);
        if (!(attr instanceof WsServerContainer host)) {
            return null;
        }
        WsServerContainer child = host.createContextContainer(contextPath);
        wsContextContainers.put(contextPath, child);
        servletContext.setAttribute(WsServerContainer.SERVER_CONTAINER_ATTRIBUTE, child);
        return child;
    }

    /**
     * WebSocket 2.1 WAR 端点部署：ASM 扫描 → 校验/选择（{@code ServerApplicationConfig}）→
     * 注册进该 Context 的 {@link WsServerContainer}。非法端点/配置/重复路径 → DeployException，
     * 由 {@link #deployLocked} 捕获后整个应用 FAILED（negdep 期望行为）。
     */
    private void deployWebSocketEndpoints(Path webappRoot, ClassLoader classLoader,
                                          WsServerContainer contextContainer) throws DeployException {
        AnnotationScanner.WebSocketScan scan = annotationScanner.scanWebSocket(webappRoot,
                new JarScanner.ReadBudget(config.maxExtractedBytes(), config.maxEntries()));
        if (scan.endpointClasses().isEmpty() && scan.applicationConfigClasses().isEmpty()) {
            return;
        }
        try {
            WsWarDeployer.deploy(contextContainer, classLoader, scan.endpointClasses(),
                    scan.applicationConfigClasses(), scan.allClasses());
        } catch (Throwable t) {
            String message = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            throw new DeployException("WebSocket deployment failed: " + message, t);
        }
        LOG.info("WebSocket endpoints deployed: {} ({} annotated candidate class(es))",
                contextContainer.registeredPaths(), scan.endpointClasses().size());
    }

    /** 卸载/失败回滚：解除该 webapp 的子容器路由，关闭其所有 WebSocket 会话并清空端点表。 */
    private void removeWebSocketContext(String contextPath) {
        WsServerContainer child = wsContextContainers.remove(contextPath);
        if (child != null) {
            try {
                child.detach();
            } catch (Throwable t) {
                LOG.warn("Failed to detach WebSocket container for [{}]: {}", contextPath, t.toString());
            }
        }
    }

    /**
     * 自动注册 JSP Servlet（*.jsp / *.jspx 映射）—— 部署期能力（0.8.x 演示/兼容性补齐）：
     * 仅当 webapp 中存在 .jsp/.jspx 文件、且 config.jspAutoRegister=true 时启用；对应用未自行声明的
     * 扩展映射补注册（JSP 3.1：*.jspx 与 *.jsp 同为 JSP 默认映射，不能因为已有 *.jsp 就漏掉 *.jspx）。
     * web.xml 中显式声明的 JSP Servlet/映射优先（本方法让位）。
     */
    private void registerJspIfNeeded(Path webappRoot, ApplicationContextImpl servletContext, WebXml web) {
        if (!config.jspAutoRegister()) {
            return;
        }
        try {
            boolean hasJsp = servletContext.findServletByMapping("*.jsp") != null;
            boolean hasJspx = servletContext.findServletByMapping("*.jspx") != null;
            if (hasJsp && hasJspx) {
                return; // 应用已自行声明两种 JSP 映射（web.xml / 注解 / SCI）
            }
            if (!containsJspFile(webappRoot)) {
                return;
            }
            JspServlet jspServlet = newJspServlet(webappRoot, web, null, servletContext);
            ServletRegistration.Dynamic reg = servletContext.addServlet("owc-jsp", jspServlet);
            if (reg != null) {
                if (!hasJsp) {
                    reg.addMapping("*.jsp");
                }
                if (!hasJspx) {
                    reg.addMapping("*.jspx");
                }
                // JSP 3.1 §JSP.6.2 / JSP:SPEC:150.1：is-xml=true 的 jsp-property-group 所匹配的文件
                // 「必须按 JSP 文档解释」——即使扩展名不是 .jsp/.jspx（TCK configuration/xml
                // jspConfigurationIsXmlTrueTest 的 *.xsp）也要由 JSP Servlet 处理。应用已声明的映射优先。
                if (web != null) {
                    for (WebXml.JspPropertyGroupDef g : web.getJspPropertyGroups()) {
                        if (!g.isXml()) {
                            continue;
                        }
                        for (String p : g.getUrlPatterns()) {
                            if (p == null || p.isBlank()) {
                                continue;
                            }
                            String pattern = p.trim();
                            if ("*.jsp".equals(pattern) || "*.jspx".equals(pattern)
                                    || "/".equals(pattern) || "/*".equals(pattern)) {
                                continue; // 已映射或会劫持全应用静态资源
                            }
                            if (servletContext.findServletByMapping(pattern) != null) {
                                continue; // 应用显式映射优先
                            }
                            try {
                                reg.addMapping(pattern);
                            } catch (RuntimeException ignored) {
                                // 与其它 servlet 的映射冲突：保持应用既有映射
                            }
                        }
                    }
                }
                LOG.info("Auto-registered JSP servlet for [{}] (workDir={})",
                        servletContext.getContextPath(), jspServlet.workDir());
            }
        } catch (RuntimeException e) {
            LOG.warn("JSP auto-registration skipped: {}", e.toString());
        }
    }

    /** 幂等安装 JSP 默认工厂（首次部署时）；使监听器 contextInitialized 可取得 {@code JspFactory}。 */
    private static void installDefaultJspFactory() {
        try {
            if (jakarta.servlet.jsp.JspFactory.getDefaultFactory() == null) {
                jakarta.servlet.jsp.JspFactory.setDefaultFactory(
                        new com.openweb.owc.jsp.runtime.JspFactoryImpl());
            }
        } catch (RuntimeException | LinkageError e) {
            LOG.debug("JspFactory default registration skipped: {}", e.toString());
        }
    }

    /**
     * 创建 JSP servlet（2026-12-26 抽出）：供「自动注册（*.jsp）」与 {@code ServletContext.addJspFile} 共用——
     * webappRoot / workDir / JspOptions + web.xml 的 taglib 映射 / jsp-property-group；
     * {@code jspFile != null} 时固定渲染该 JSP（Servlet 6.0 addJspFile 语义）。
     */
    private JspServlet newJspServlet(Path webappRoot, WebXml web, String jspFile,
                                     ApplicationContextImpl servletContext) {
        // R9-DEPLOY-03：JSP 编译 work 按 context 隔离（work/jsp/<contextKey>/jsp/<hash>/{src,classes}），
        // 卸载/失败清理时只删本 context 的 work，避免 host 级共享目录无法安全归属与跨 context 覆盖。
        Path jspWork = jspWorkDirFor(servletContext.getContextPath());
        com.openweb.owc.jsp.JspOptions jspOptions = config.jspOptions();
        if (web != null && web.isLegacyJsp12()) {
            // JSP 1.2 语义（web.xml 2.3）：EL 缺省按字面量（isELIgnored 缺省 true）；page 指令仍可覆盖。
            jspOptions = (jspOptions == null ? com.openweb.owc.jsp.JspOptions.defaults() : jspOptions)
                    .toBuilder().elIgnored(true).build();
        }
        JspServlet jspServlet = new JspServlet(webappRoot, jspWork, jspOptions);
        if (jspFile != null) {
            jspServlet.jspFile(jspFile);
        }
        if (web != null && !web.getJspTaglibs().isEmpty()) {
            java.util.List<com.openweb.owc.jsp.taglib.TaglibMapping> mappings = new java.util.ArrayList<>();
            for (WebXml.JspTaglib t : web.getJspTaglibs()) {
                mappings.add(new com.openweb.owc.jsp.taglib.TaglibMapping(t.uri(), t.location()));
            }
            jspServlet.taglibMappings(mappings);
            LOG.info("JSP taglib mappings for [{}]: {}", servletContext.getContextPath(), mappings.size());
        }
        if (web != null && !web.getJspPropertyGroups().isEmpty()) {
            java.util.List<com.openweb.owc.jsp.JspPropertyGroup> groups = new java.util.ArrayList<>();
            for (WebXml.JspPropertyGroupDef g : web.getJspPropertyGroups()) {
                groups.add(new com.openweb.owc.jsp.JspPropertyGroup(
                        g.getUrlPatterns(), g.isElIgnored(), g.isScriptingInvalid(), g.getPageEncoding(),
                        g.isTrimDirectiveWhitespaces(), g.getIncludePreludes(), g.getIncludeCodas(),
                        g.isXml(), g.isDeferredSyntaxAllowedAsLiteral(), g.isXmlSpecified()));
            }
            jspServlet.propertyGroups(groups);
            LOG.info("JSP property groups for [{}]: {}", servletContext.getContextPath(), groups.size());
        }
        return jspServlet;
    }

    /**
     * 自动注册默认静态资源 Servlet（`/` 映射；Phase 9 追加，补齐 Phase 6 未交付的「默认 Servlet」）：
     * 仅当应用未在 web.xml/注解中自行声明 `/` 映射时启用（应用自声明的默认 Servlet 优先，与 Tomcat 一致）。
     * 同时把 web.xml 的 welcome-file 列表放入 ServletContext 属性，供 {@link DefaultServlet} 处理目录欢迎页。
     */
    private void registerDefaultServletIfNeeded(Path webappRoot, ApplicationContextImpl servletContext, WebXml web) {
        try {
            if (web != null) {
                servletContext.setAttribute(DefaultServlet.WELCOME_FILES_ATTRIBUTE,
                        List.copyOf(web.getWelcomeFiles()));
            }
            if (servletContext.findServletByMapping("/") != null) {
                return; // 应用已自行声明 "/" 映射 → 让位
            }
            ServletRegistration.Dynamic reg = servletContext.addServlet("owc-default",
                    new DefaultServlet(webappRoot));
            if (reg != null) {
                reg.addMapping("/");
                LOG.info("Auto-registered default static resource servlet for [{}]",
                        servletContext.getContextPath());
            }
        } catch (RuntimeException e) {
            LOG.warn("Default servlet auto-registration skipped: {}", e.toString());
        }
    }

    private static boolean containsJspFile(Path webappRoot) {
        try (Stream<Path> stream = Files.walk(webappRoot)) {
            return stream.anyMatch(p -> {
                if (!Files.isRegularFile(p)) {
                    return false;
                }
                String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return n.endsWith(".jsp") || n.endsWith(".jspx");
            });
        } catch (IOException e) {
            return false;
        }
    }

    private PreparedWebapp prepareWebappRoot(Path artifact, String contextPath) throws DeployException {
        if (Files.isDirectory(artifact)) {
            return new PreparedWebapp(artifact, null);
        }
        String name = artifact.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".war")) {
            throw new DeployException("Unsupported deployment artifact (expect .war or directory): " + artifact);
        }
        if (!config.unpackWars()) {
            // unpackWars=false（2026-12-26）：WAR 以 zipfs 只读挂载直接运行，不向 work/deploy 解压。
            // zipfs 由部署器持有：undeploy / 部署失败清理 / HostDeployer.stop 时 close。
            return mountPackedWar(artifact);
        }
        String dirName = deployedDirName(contextPath);
        Path expanded = workDir.resolve(DEPLOYED_SUBDIR).resolve(dirName);
        return new PreparedWebapp(
                new WarExtractor(config.maxExtractedBytes(), config.maxEntries()).extract(artifact, expanded), null);
    }

    /**
     * 把 WAR 挂载为 zipfs 并返回根路径（{@code /}）。挂载失败（损坏/非 zip 的 .war）→ {@link DeployException}。
     *
     * <p>用 {@link FileSystems#newFileSystem(Path, Map)}（而非 URI 重载）：每次部署得到独立 FileSystem，
     * 同 URI 重新部署不受 {@code FileSystemAlreadyExistsException} 影响；close 即释放底层 zip 句柄。</p>
     */
    private PreparedWebapp mountPackedWar(Path artifact) throws DeployException {
        FileSystem fs;
        try {
            fs = FileSystems.newFileSystem(artifact, Map.of());
        } catch (IOException | RuntimeException e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            throw new DeployException("Failed to mount WAR [" + artifact + "] as zip file system: " + message, e);
        }
        String label = artifact.getFileName() == null ? artifact.toString() : artifact.getFileName().toString();
        try {
            Path root = fs.getPath("/");
            // 2026-12-26 第三轮 C：packed WAR 上限（maxExtractedBytes / maxEntries）。
            // 挂载后、任何 web.xml/注解/SCI 扫描与类加载之前做有界预检；超限 → 关闭 zipfs 并把部署置 FAILED。
            // unpackWars=true：WarExtractor 在解压时执行「外层 + 嵌套 jar 内层」同一预算（R9-DEPLOY-02）。
            PackedWarLimiter.validate(artifact, config.maxExtractedBytes(), config.maxEntries());
            return new PreparedWebapp(root, fs);
        } catch (DeployException e) {
            closeWarFileSystem(fs, label);
            throw e;
        } catch (RuntimeException e) {
            closeWarFileSystem(fs, label);
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            throw new DeployException("Failed to mount WAR [" + artifact + "] as zip file system: " + message, e);
        }
    }

    /** 关闭打包 WAR 的 zipfs（best effort；重复 close 安全）。 */
    private static void closeWarFileSystem(FileSystem fs, String contextPath) {
        if (fs == null) {
            return;
        }
        try {
            if (fs.isOpen()) {
                fs.close();
            }
        } catch (IOException e) {
            LOG.warn("Failed to close WAR file system for [{}]: {}", contextPath, e.toString());
        }
    }

    /** 当前仍挂载的打包 WAR zipfs 数量（unpackWars=false；诊断/测试用）。 */
    public int mountedWarFileSystems() {
        synchronized (lock) {
            int count = 0;
            for (Deployment deployment : deployments.values()) {
                if (deployment.warFileSystem != null) {
                    count++;
                }
            }
            return count;
        }
    }

    private WebXml buildWebXml(Path webappRoot) throws DeployException {
        WebXml merged = new WebXml();
        // 先读主 web.xml：按 Servlet 6.0 §15.5.1，主 web.xml 的 metadata-complete="true" 表示
        // 「scanning of annotations and fragments will not occur at deployment time」——
        // 因此既要跳过注解扫描，也要跳过 web-fragment（如 javamelody-core 的 MonitoringFilter）。
        Path webXml = webappRoot.resolve("WEB-INF").resolve("web.xml");
        WebXml main = null;
        if (Files.isRegularFile(webXml)) {
            main = new WebXmlParser().parse(webXml);
        }
        List<WebXml> fragments = new ArrayList<>();
        List<Path> fragmentJarList = new ArrayList<>();
        if (main == null || !main.isMetadataComplete()) {
            try {
                // R9-DEPLOY-02：web-fragment 读取同样受部署配置的字节/条目预算约束（共享预算）。
                JarScanner.ReadBudget fragmentBudget = new JarScanner.ReadBudget(
                        config.maxExtractedBytes(), config.maxEntries());
                for (Path jar : JarScanner.fragmentJars(webappRoot)) {
                    byte[] fragmentBytes = JarScanner.readFragment(jar, fragmentBudget);
                    if (fragmentBytes != null) {
                        fragments.add(new WebXmlParser().parse(new ByteArrayInputStream(fragmentBytes)));
                        fragmentJarList.add(jar);
                    }
                }
            } catch (IOException e) {
                throw new DeployException("Failed to read web-fragment.xml: " + e.getMessage(), e);
            }
        }
        // Servlet 6.0 §8.2.3：主 web.xml 有 <absolute-ordering> 且未含 <others/> 时，未列出的片段 JAR
        // 完全不参与部署（描述符合并 + 注解扫描），如 TCK aordering4 的 RequestListener7/@WebServlet。
        List<Path> annotationExcludedJars = new ArrayList<>();
        if (main != null && main.isAbsoluteOrderingPresent()
                && !main.getAbsoluteOrdering().contains(WebXml.ABSOLUTE_OTHERS)) {
            // 只有「含 web-fragment.xml 且 <name> 被 <absolute-ordering> 列出」的 lib JAR 才参与注解扫描；
            // 未列出的片段 JAR 与根本没有 web-fragment.xml 的 JAR 一样不扫描（TCK aordering4：jar7 无
            // web-fragment.xml，仅含 @WebListener/@WebServlet 注解类 → 必须忽略；aordering3 空 ordering 同理）。
            Set<String> listed = new HashSet<>(main.getAbsoluteOrdering());
            Set<Path> includedJars = new HashSet<>();
            for (int i = 0; i < fragments.size(); i++) {
                String fn = fragments.get(i).getFragmentName();
                if (fn != null && listed.contains(fn)) {
                    includedJars.add(fragmentJarList.get(i).toAbsolutePath().normalize());
                }
            }
            try {
                for (Path jar : JarScanner.webInfLibJars(webappRoot)) {
                    if (!includedJars.contains(jar.toAbsolutePath().normalize())) {
                        annotationExcludedJars.add(jar);
                    }
                }
            } catch (IOException e) {
                throw new DeployException("Failed to enumerate WEB-INF/lib for absolute-ordering: " + e.getMessage(), e);
            }
        }
        // Servlet 6.0 §8.2.3：主 web.xml 总是先处理（其 listener/filter 顺序在前，定义优先）；
        // web-fragment 按 <absolute-ordering>（主 web.xml）或片段 <ordering>（before/after/others）排序后合并。
        if (main != null) {
            merged.merge(main, true);
        }
        for (WebXml fragment : orderFragments(fragments, main)) {
            merged.merge(fragment, false);
        }
        for (Path excluded : annotationExcludedJars) {
            merged.addAnnotationExcludedJar(excluded);
        }
        if (!merged.isMetadataComplete()) {
            // R9-DEPLOY-02：注解扫描的 class 读取与部署限额共享同一预算（单条 + 累计字节/条目）。
            JarScanner.ReadBudget scanBudget = new JarScanner.ReadBudget(
                    config.maxExtractedBytes(), config.maxEntries());
            annotationScanner.applyTo(merged,
                    annotationScanner.scan(webappRoot, scanBudget, new HashSet<>(annotationExcludedJars)));
        }
        return merged;
    }

    /**
     * web-fragment 排序（Servlet 6.0 §8.2.3）：
     * <ul>
     *   <li>主 web.xml 有 {@code <absolute-ordering>}：只合并被点名的片段（按声明顺序）；
     *       {@code <others/>} 处补入未被点名的片段；未点名且无 others 的片段被排除；</li>
     *   <li>否则按片段 {@code <ordering>}：{@code <before><others/>} 的片段最先，
     *       {@code <after><others/>} 的最后，其余按 before/after 具名约束拓扑排序（并列时保持 JAR 发现顺序）。</li>
     * </ul>
     */
    private static List<WebXml> orderFragments(List<WebXml> fragments, WebXml main) {
        if (fragments.size() <= 1) {
            return fragments;
        }
        Map<String, WebXml> byName = new LinkedHashMap<>();
        for (WebXml fragment : fragments) {
            if (fragment.getFragmentName() != null) {
                byName.putIfAbsent(fragment.getFragmentName(), fragment);
            }
        }
        List<WebXml> ordered = new ArrayList<>();
        if (main != null && main.isAbsoluteOrderingPresent()) {
            Set<WebXml> included = new HashSet<>();
            List<WebXml> others = new ArrayList<>();
            for (String name : main.getAbsoluteOrdering()) {
                if (WebXml.ABSOLUTE_OTHERS.equals(name)) {
                    for (WebXml fragment : fragments) {
                        if (!included.contains(fragment) && !others.contains(fragment)) {
                            others.add(fragment);
                        }
                    }
                } else {
                    WebXml fragment = byName.get(name);
                    if (fragment != null && included.add(fragment)) {
                        ordered.add(fragment);
                    }
                }
            }
            ordered.addAll(others);
            return ordered;
        }
        List<WebXml> first = new ArrayList<>();
        List<WebXml> middle = new ArrayList<>();
        List<WebXml> last = new ArrayList<>();
        for (WebXml fragment : fragments) {
            if (fragment.isBeforeOthers()) {
                first.add(fragment);
            } else if (fragment.isAfterOthers()) {
                last.add(fragment);
            } else {
                middle.add(fragment);
            }
        }
        LinkedHashSet<WebXml> remaining = new LinkedHashSet<>(middle);
        while (!remaining.isEmpty()) {
            WebXml pick = null;
            for (WebXml candidate : remaining) {
                boolean blocked = false;
                for (WebXml other : remaining) {
                    if (other == candidate) {
                        continue;
                    }
                    // other 必须先于 candidate：candidate 声明 after other，或 other 声明 before candidate。
                    if (candidate.getAfterNames().contains(other.getFragmentName())
                            || other.getBeforeNames().contains(candidate.getFragmentName())) {
                        blocked = true;
                        break;
                    }
                }
                if (!blocked) {
                    pick = candidate;
                    break;
                }
            }
            if (pick == null) {
                pick = remaining.iterator().next(); // 约束成环时退回发现顺序（容错）
            }
            ordered.add(pick);
            remaining.remove(pick);
        }
        ordered.addAll(0, first);
        ordered.addAll(last);
        return ordered;
    }

    @SuppressWarnings("unchecked")
    private List<String> applyWebXml(StandardContext context, ApplicationContextImpl servletContext, WebXml web)
            throws DeployException {
        // 2026-12-26 第三轮 M-3：metadata-complete 透传给容器（SecurityEnforcer 据此忽略 JSR-250 注解）
        context.setMetadataComplete(web.isMetadataComplete());
        // Servlet 6.0：<display-name> → getServletContextName()；web.xml version → getEffectiveMajor/MinorVersion();
        // <mime-mapping> → getMimeType() 自定义扩展名。
        if (web.getDisplayName() != null && !web.getDisplayName().isBlank()) {
            servletContext.setContextName(web.getDisplayName());
        }
        if (web.getVersion() != null) {
            servletContext.setEffectiveVersion(web.getVersion());
        }
        for (Map.Entry<String, String> mime : web.getMimeMappings().entrySet()) {
            servletContext.addMimeMapping(mime.getKey(), mime.getValue());
        }
        for (Map.Entry<String, String> entry : web.getContextParams().entrySet()) {
            servletContext.setInitParameter(entry.getKey(), entry.getValue());
        }
        for (String listener : web.getListeners()) {
            try {
                servletContext.addListener(listener);
            } catch (RuntimeException e) {
                throw new DeployException("Failed to register listener [" + listener + "]: " + e.getMessage(), e);
            }
        }
        for (WebXml.ServletDef def : web.getServlets().values()) {
            boolean hasClass = def.getClassName() != null && !def.getClassName().isEmpty();
            String jspFile = def.getJspFile();
            boolean hasJspFile = jspFile != null && !jspFile.isEmpty();
            if (!hasClass && !hasJspFile) {
                throw new DeployException("Servlet [" + def.getName() + "] has no servlet-class");
            }
            ServletRegistration.Dynamic reg;
            try {
                // Servlet 6.0 §13.2：<jsp-file> 且无 <servlet-class> → 注册为 JSP servlet（JspServlet 固定渲染该文件）。
                reg = hasClass
                        ? servletContext.addServlet(def.getName(), def.getClassName())
                        : servletContext.addJspFile(def.getName(), jspFile);
            } catch (RuntimeException e) {
                throw new DeployException("Failed to register servlet [" + def.getName() + "]: " + e.getMessage(), e);
            }
            if (reg == null) {
                throw new DeployException("Servlet [" + def.getName() + "] is already registered");
            }
            for (Map.Entry<String, String> init : def.getInitParams().entrySet()) {
                reg.setInitParameter(init.getKey(), init.getValue());
            }
            reg.setLoadOnStartup(def.getLoadOnStartup());
            reg.setAsyncSupported(def.isAsyncSupported());
            if (def.getRunAsRole() != null) {
                reg.setRunAsRole(def.getRunAsRole()); // <run-as>（2026-12-26）：保存到 ServletRegistration，派发时生效
            }
            if (def.getMultipartConfig() != null) {
                reg.setMultipartConfig(def.getMultipartConfig());
            }
            for (String mapping : def.getMappings()) {
                // Servlet 6.0 兼容：web.xml 中不带前导 '/' 的 url-pattern 按 "/" 前缀规范化（TCK compat LeadingSlash）。
                String normalized = UrlPatternSupport.normalizeDeploymentPattern(mapping);
                Set<String> conflicts = reg.addMapping(normalized);
                if (!conflicts.isEmpty()) {
                    throw new DeployException("Servlet mapping conflict for [" + normalized + "]: " + conflicts);
                }
            }
        }
        for (WebXml.FilterDef def : web.getFilters().values()) {
            if (def.getClassName() == null || def.getClassName().isEmpty()) {
                throw new DeployException("Filter [" + def.getName() + "] has no filter-class");
            }
            FilterRegistration.Dynamic reg;
            try {
                reg = servletContext.addFilter(def.getName(), def.getClassName());
            } catch (RuntimeException e) {
                throw new DeployException("Failed to register filter [" + def.getName() + "]: " + e.getMessage(), e);
            }
            if (reg == null) {
                throw new DeployException("Filter [" + def.getName() + "] is already registered");
            }
            for (Map.Entry<String, String> init : def.getInitParams().entrySet()) {
                reg.setInitParameter(init.getKey(), init.getValue());
            }
            reg.setAsyncSupported(def.isAsyncSupported());
            for (WebXml.FilterDef.UrlMapping mapping : def.getUrlMappings()) {
                reg.addMappingForUrlPatterns(mapping.dispatchers(), false, UrlPatternSupport.normalizeDeploymentPattern(mapping.pattern()));
            }
            for (WebXml.FilterDef.NameMapping mapping : def.getNameMappings()) {
                reg.addMappingForServletNames(mapping.dispatchers(), false, mapping.servletName());
            }
        }
        for (String welcome : web.getWelcomeFiles()) {
            context.addWelcomeFile(welcome);
        }
        for (WebXml.ErrorPageDef errorPage : web.getErrorPages()) {
            String location = errorPage.getLocation();
            if (location == null || !location.startsWith("/")) {
                throw new DeployException("Invalid error-page location: " + location);
            }
            if (errorPage.getErrorCode() != null) {
                context.addErrorPage(errorPage.getErrorCode(), location);
            } else if (errorPage.getExceptionType() != null) {
                try {
                    Class<?> type = Class.forName(errorPage.getExceptionType(), false,
                            servletContext.getClassLoader());
                    if (!Throwable.class.isAssignableFrom(type)) {
                        throw new DeployException("error-page exception-type is not a Throwable: "
                                + errorPage.getExceptionType());
                    }
                    context.addErrorPage((Class<? extends Throwable>) type, location);
                } catch (ClassNotFoundException e) {
                    throw new DeployException("error-page exception-type not found: "
                            + errorPage.getExceptionType(), e);
                }
            }
        }
        // ---- 容器管理认证（OWC-DESIGN-014）：<security-constraint> / <login-config> / <security-role> ----
        for (WebXml.SecurityConstraintDef def : web.getSecurityConstraints()) {
            com.openweb.owc.container.SecurityConstraint.TransportGuarantee guarantee;
            try {
                guarantee = com.openweb.owc.container.SecurityConstraint.TransportGuarantee
                        .valueOf(def.getTransportGuarantee().trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new DeployException("Invalid transport-guarantee: " + def.getTransportGuarantee());
            }
            List<String> constraintPatterns = new ArrayList<>();
            for (String pattern : def.getUrlPatterns()) {
                constraintPatterns.add(UrlPatternSupport.normalizeDeploymentPattern(pattern));
            }
            context.addSecurityConstraint(new com.openweb.owc.container.SecurityConstraint(
                    constraintPatterns,
                    new java.util.LinkedHashSet<>(def.getHttpMethods()),
                    new java.util.LinkedHashSet<>(def.getHttpMethodOmissions()),
                    def.isAuthConstrained(),
                    new java.util.LinkedHashSet<>(def.getRoles()),
                    guarantee));
        }
        // 2026-12-26 R6 审查 M3：<deny-uncovered-http-methods/> 标记（SecurityEnforcer 识别并拒绝未覆盖方法）
        if (web.isDenyUncoveredHttpMethods()) {
            context.addSecurityConstraint(
                    com.openweb.owc.container.SecurityConstraint.denyUncoveredMarker());
        }
        if (web.getLoginConfig() != null) {
            WebXml.LoginConfigDef lc = web.getLoginConfig();
            context.setLoginConfig(new com.openweb.owc.container.LoginConfig(
                    lc.getAuthMethod(), lc.getRealmName(), lc.getFormLoginPage(), lc.getFormErrorPage()));
        }
        for (String role : web.getSecurityRoles()) {
            context.addSecurityRole(role);
        }
        // <security-role-ref>（2026-12-25）：servlet 名 → role-name → role-link
        for (WebXml.ServletDef def : web.getServlets().values()) {
            if (!def.getRoleRefs().isEmpty()) {
                servletContext.setServletRoleRefs(def.getName(), def.getRoleRefs());
            }
        }
        if (web.getSessionTimeoutMinutes() != null) {
            servletContext.setSessionTimeout(web.getSessionTimeoutMinutes());
        }
        // R8 S-20：<request-character-encoding> / <response-character-encoding> 透传到 ServletContext
        // （必须在 freeze 前；非法 charset 名 → DeployException）。
        if (web.getRequestCharacterEncoding() != null) {
            try {
                servletContext.setRequestCharacterEncoding(web.getRequestCharacterEncoding());
            } catch (RuntimeException e) {
                throw new DeployException("Invalid <request-character-encoding>: "
                        + web.getRequestCharacterEncoding(), e);
            }
        }
        if (web.getResponseCharacterEncoding() != null) {
            try {
                servletContext.setResponseCharacterEncoding(web.getResponseCharacterEncoding());
            } catch (RuntimeException e) {
                throw new DeployException("Invalid <response-character-encoding>: "
                        + web.getResponseCharacterEncoding(), e);
            }
        }
        // 2026-12-26 R6 审查 M13：<session-config><cookie-config> 接入 SessionCookieConfig（name/secure/
        // http-only/domain/path/comment/max-age）；必须在 freeze 前（此处位于 context.init 之前）。
        WebXml.CookieConfigDef cookieConfig = web.getCookieConfig();
        if (cookieConfig != null) {
            jakarta.servlet.SessionCookieConfig sessionCookieConfig = servletContext.getSessionCookieConfig();
            if (cookieConfig.getName() != null && !cookieConfig.getName().isEmpty()) {
                sessionCookieConfig.setName(cookieConfig.getName());
            }
            if (cookieConfig.getDomain() != null && !cookieConfig.getDomain().isEmpty()) {
                sessionCookieConfig.setDomain(cookieConfig.getDomain());
            }
            if (cookieConfig.getPath() != null && !cookieConfig.getPath().isEmpty()) {
                sessionCookieConfig.setPath(cookieConfig.getPath());
            }
            if (cookieConfig.getComment() != null) {
                sessionCookieConfig.setComment(cookieConfig.getComment());
            }
            if (cookieConfig.getHttpOnly() != null) {
                sessionCookieConfig.setHttpOnly(cookieConfig.getHttpOnly());
            }
            if (cookieConfig.getSecure() != null) {
                sessionCookieConfig.setSecure(cookieConfig.getSecure());
            }
            if (cookieConfig.getMaxAge() != null) {
                sessionCookieConfig.setMaxAge(cookieConfig.getMaxAge());
            }
        }
        // 2026-12-26 第三轮 J：部署期角色引用校验（Tomcat validateSecurityRoles 口径）——
        // <auth-constraint>（含 @ServletSecurity 转换结果）/ <run-as> / <security-role-ref> 的 <role-link>
        // 引用了未声明的角色（<security-role> 或 @DeclareRoles）→ WARN + 自动补声明（不 fail 部署）。
        return validateSecurityRoleReferences(context, web);
    }

    /**
     * 部署期角色引用校验（对齐 Tomcat {@code ContextConfig.validateSecurityRoles}）：
     * <ul>
     *   <li>{@code <auth-constraint><role-name>}（含 {@code @ServletSecurity} 生成的约束；{@code *} 除外）；</li>
     *   <li>{@code <servlet><run-as><role-name>}；</li>
     *   <li>{@code <security-role-ref><role-link>}（缺省 role-link 表示同名，不校验/不告警）。</li>
     * </ul>
     * 未在 {@code <security-role>} 或 {@code @DeclareRoles} 声明的角色：记 WARN、加入返回的 warnings
     * （{@link DeploymentStatus#warnings()}）并自动加入上下文安全角色（与 Tomcat 一致，不使部署失败）。
     */
    private List<String> validateSecurityRoleReferences(StandardContext context, WebXml web) {
        List<String> warnings = new ArrayList<>();
        Set<String> declared = new java.util.LinkedHashSet<>(web.getSecurityRoles());
        for (WebXml.SecurityConstraintDef def : web.getSecurityConstraints()) {
            for (String role : def.getRoles()) {
                warnUndeclaredRole(role, "<auth-constraint>", declared, context, warnings);
            }
        }
        for (WebXml.ServletDef def : web.getServlets().values()) {
            warnUndeclaredRole(def.getRunAsRole(), "<run-as>", declared, context, warnings);
            for (Map.Entry<String, String> ref : def.getRoleRefs().entrySet()) {
                String link = ref.getValue();
                if (link == null || link.isEmpty()) {
                    continue; // 无 role-link：按 role-name 自身判定，无需声明
                }
                warnUndeclaredRole(link, "<role-link>", declared, context, warnings);
            }
        }
        String path = context.path() == null || context.path().isEmpty() ? "/" : context.path();
        for (String warning : warnings) {
            LOG.warn("Deployment role validation [{}]: {}", path, warning);
        }
        return warnings;
    }

    private static void warnUndeclaredRole(String role, String where, Set<String> declared,
                                           StandardContext context, List<String> warnings) {
        if (role == null || role.isEmpty() || "*".equals(role) || "**".equals(role) || declared.contains(role)) {
            // "*" 任意已认证 / "**" OWC 扩展「任意已认证且未声明」：均不当作需声明的角色（"**" 被加入 declared 会翻转语义）
            return;
        }
        warnings.add("Security role name [" + role + "] used in " + where
                + " without being declared in <security-role> or @DeclareRoles");
        declared.add(role);
        // Tomcat 行为：未声明的引用角色自动补充为应用安全角色（不因告警使部署失败）。
        context.addSecurityRole(role);
    }

    // ------------------------------------------------------------------
    // work 目录清理（R9-DEPLOY-03）
    // ------------------------------------------------------------------

    /** unpack WAR 的展开目录名：contextPath="/" → ROOT，"/foo" → foo（与 prepareWebappRoot 一致）。 */
    private static String deployedDirName(String contextPath) {
        return contextPath == null || contextPath.isEmpty() ? "ROOT" : contextPath.substring(1);
    }

    /**
     * 每个 context 独立的 JSP 编译 work 根目录（{@code workDir/jsp/<contextKey>}；{@code JspCompiler}
     * 再在其下追加 {@code jsp/<hash>/{src,classes}}）。key 含 contextPath 的哈希，避免路径字符/冲突。
     */
    private Path jspWorkDirFor(String contextPath) {
        return workDir.resolve("jsp").resolve(contextKey(contextPath));
    }

    /** 每个 context 独立的 ServletContext 临时目录（{@code jakarta.servlet.context.tempdir}）。 */
    private Path contextTempDirFor(String contextPath) {
        return workDir.resolve("temp").resolve(contextKey(contextPath));
    }

    private static String contextKey(String contextPath) {
        if (contextPath == null || contextPath.isEmpty()) {
            return "ROOT";
        }
        String trimmed = contextPath.startsWith("/") ? contextPath.substring(1) : contextPath;
        String safe = trimmed.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isEmpty() || ".".equals(safe) || "..".equals(safe)) {
            safe = "ctx";
        }
        return safe + "-" + Integer.toHexString(contextPath.hashCode());
    }

    /**
     * Servlet 6.0 §4.4：TLD（{@code /WEB-INF/**.tld} 与 {@code WEB-INF/lib/*.jar!META-INF/**.tld}）中的
     * {@code <listener>} 监听器在部署期注册；它们不属于 web.xml/web-fragment/@WebListener 声明式监听器，
     * contextInitialized 中的程序化配置方法须抛 UnsupportedOperationException。
     */
    private void registerTldListeners(Path webappRoot, ApplicationContextImpl servletContext, WebXml web) {
        try {
            List<TaglibMapping> mappings = new ArrayList<>();
            for (WebXml.JspTaglib taglib : web.getJspTaglibs()) {
                mappings.add(new TaglibMapping(taglib.uri(), taglib.location()));
            }
            TldParser parser = new TldParser(config.jspOptions().maxTldBytes(), config.jspOptions().maxTags());
            TldScanner.Result result = new TldScanner(parser).scan(webappRoot, mappings);
            for (String listenerClass : result.listenerClasses()) {
                servletContext.addTldListener(listenerClass);
                LOG.info("Registered TLD listener [{}] for [{}]", listenerClass, servletContext.getContextPath());
            }
        } catch (Throwable t) {
            LOG.warn("TLD listener scan failed for [{}]: {}", servletContext.getContextPath(), t.toString());
        }
    }

    /**
     * 删除 unpack WAR 的展开目录（仅当制品是真实文件 {@code *.war}、非 packed zipfs、且目录位于
     * {@code workDir/deployed} 之下）；目录部署与 appBase 中的原 WAR 永不触碰。
     */
    private void cleanupExpandedDir(Path artifact, FileSystem warFileSystem, String contextPath) {
        if (warFileSystem != null || artifact == null || !config.unpackWars()) {
            return;
        }
        String name = artifact.getFileName() == null ? "" : artifact.getFileName().toString();
        if (!name.toLowerCase(Locale.ROOT).endsWith(".war") || !Files.isRegularFile(artifact)) {
            return;
        }
        Path deployedRoot = workDir.resolve(DEPLOYED_SUBDIR);
        Path expanded = deployedRoot.resolve(deployedDirName(contextPath)).normalize();
        if (!expanded.startsWith(deployedRoot)) {
            LOG.warn("Refusing to remove expanded dir outside work/deployed for [{}]: {}", contextPath, expanded);
            return;
        }
        deleteWorkDirBestEffort(expanded, "expanded deployment directory", contextPath);
    }

    /** 删除本 context 的 JSP 编译 work（其他 context 的 work 不受影响）。 */
    private void cleanupJspWorkDir(String contextPath) {
        deleteWorkDirBestEffort(jspWorkDirFor(contextPath), "JSP work directory", contextPath);
    }

    /** best-effort 递归删除 work 子目录；失败只 WARN，不影响 undeploy / 失败清理流程。 */
    private void deleteWorkDirBestEffort(Path dir, String what, String contextPath) {
        if (dir == null) {
            return;
        }
        try {
            if (Files.exists(dir)) {
                WarExtractor.deleteRecursively(dir);
            }
            if (Files.exists(dir)) {
                LOG.warn("Failed to remove {} for [{}] (still exists): {}", what, contextPath, dir);
            } else {
                LOG.debug("Removed {} for [{}]: {}", what, contextPath, dir);
            }
        } catch (IOException | RuntimeException e) {
            LOG.warn("Failed to remove {} for [{}] ({}): {}", what, contextPath, dir, e.toString());
        }
    }

    private void cleanupFailed(StandardContext context, WebappClassLoader classLoader, FileSystem warFileSystem,
                               String contextPath, Path artifact) {
        if (context != null) {
            try {
                if (context.getState() == LifecycleState.STARTED) {
                    context.stop();
                }
            } catch (Throwable ignored) {
                // best effort
            }
            try {
                LifecycleState state = context.getState();
                if (state != LifecycleState.NEW && state != LifecycleState.DESTROYED) {
                    context.destroy();
                }
            } catch (Throwable ignored) {
                // best effort
            }
        }
        // R6-B P2-5：先摘除 WS 子容器，再移除 Servlet Context；避免二者之间出现
        // “Mapper 已无该 Context、旧 WS 端点仍 match → 鉴权门回退默认 Context”的短暂窗口。
        removeWebSocketContext(contextPath);
        try {
            container.removeContext(contextPath);
        } catch (Throwable ignored) {
            // best effort
        }
        if (classLoader != null) {
            try {
                classLoader.close();
            } catch (IOException ignored) {
                // best effort
            }
        }
        // 失败清理：zipfs 必须在 context/classLoader 释放后关闭（否则残留文件句柄/内存映射）。
        closeWarFileSystem(warFileSystem, contextPath);
        // R9-DEPLOY-03：失败回滚也在 classloader/zipfs 释放后清理本 context 的展开目录与 JSP work。
        cleanupExpandedDir(artifact, warFileSystem, contextPath);
        cleanupJspWorkDir(contextPath);
    }

    private void undeployLocked(String contextPath) {
        undeployLocked(contextPath, false);
    }

    /**
     * @param suppressAutoRedeploy true = 显式 undeploy：记录当前制品 stamp，扫描线程在制品变化/被删除前不再自动部署
     */
    private void undeployLocked(String contextPath, boolean suppressAutoRedeploy) {
        Deployment deployment = deployments.remove(contextPath);
        DeploymentStatus status = statuses.get(contextPath);
        if (deployment == null) {
            if (status != null && status.state() != DeploymentState.UNDEPLOYED) {
                status.setState(DeploymentState.UNDEPLOYED, "not deployed");
            }
            return;
        }
        if (status == null) {
            status = new DeploymentStatus(contextPath, deployment.artifact.toString());
            statuses.put(contextPath, status);
        }
        try {
            stopAndDestroy(deployment.context);
        } catch (Throwable t) {
            LOG.warn("Failed to stop context [{}]: {}", contextPath, t.toString());
        }
        try {
            LeakDetector.cleanup(deployment.classLoader);
        } catch (Throwable t) {
            LOG.debug("LeakDetector cleanup failed: {}", t.toString());
        }
        try {
            deployment.classLoader.close();
        } catch (IOException e) {
            LOG.warn("Failed to close WebappClassLoader for [{}]: {}", contextPath, e.toString());
        }
        // 卸载：关闭打包 WAR 的 zipfs（在 context/classLoader 释放之后；重部署时重新挂载）。
        closeWarFileSystem(deployment.warFileSystem, contextPath);
        // R6-B P2-5：同 undeployLocked，先摘 WS 端点再移除 Context。
        removeWebSocketContext(contextPath);
        container.removeContext(contextPath);
        // R9-DEPLOY-03：classloader/zipfs 关闭且 context 移除后，best-effort 清理 work 下的展开目录
        // 与本 context 的 JSP 编译 work（不触碰 appBase 原 WAR；失败仅 WARN）。
        cleanupExpandedDir(deployment.artifact, deployment.warFileSystem, contextPath);
        cleanupJspWorkDir(contextPath);
        failedStamps.remove(contextPath);
        if (suppressAutoRedeploy && !deployment.external) {
            suppressedStamps.put(contextPath, stampOf(deployment.artifact));
        }
        status.setState(DeploymentState.UNDEPLOYED, "");
        LOG.info("Undeployed [{}]", contextPath.isEmpty() ? "/" : contextPath);
    }

    private static void stopAndDestroy(StandardContext context) throws LifecycleException {
        LifecycleState state = context.getState();
        if (state == LifecycleState.STARTED) {
            context.stop();
            state = context.getState();
        }
        if (state == LifecycleState.STOPPED || state == LifecycleState.FAILED
                || state == LifecycleState.INITIALIZED) {
            context.destroy();
        }
    }

    private void reloadLocked(String contextPath) throws DeployException {
        Deployment deployment = deployments.get(contextPath);
        if (deployment == null) {
            throw new DeployException("No deployment for context [" + contextPath + "]");
        }
        Path artifact = deployment.artifact;
        undeployLocked(contextPath);
        deployLocked(artifact);
    }

    // ------------------------------------------------------------------
    // 热部署轮询
    // ------------------------------------------------------------------

    private void scanSafely() {
        try {
            synchronized (lock) {
                scanLocked(false);
            }
        } catch (Throwable t) {
            LOG.warn("Deployment scan failed: {}", t.toString());
        }
    }

    /**
     * 一轮部署扫描。
     *
     * @param initial true = 启动时扫描（即使 autoDeploy=false 也按当前 appBase 部署一次，兼容既有语义）；
     *                false = 周期扫描（autoDeploy=false 时不做 appBase 发现/增删，仅 reloadable 监控已有目录）
     */
    private void scanLocked(boolean initial) {
        if (!Files.isDirectory(appBase)) {
            return;
        }
        boolean auto = config.autoDeploy();
        boolean discover = auto || initial;
        boolean reloadable = config.reloadable();
        Set<String> seen = new HashSet<>();

        // 1) appBase 发现/增删/替换（autoDeploy=true 或启动首次扫描）：WAR 文件替换仍在此处理；
        //    目录内容变化交给下方 reloadable 阶段按 reload-sensitive 指纹处理。
        if (discover) {
            List<Path> artifacts;
            try {
                artifacts = listResolvedAppBaseArtifacts();
            } catch (IOException e) {
                LOG.debug("Cannot list appBase [{}]: {}", appBase, e.toString());
                return;
            }
            for (Path artifact : artifacts) {
                String contextPath = contextPathOf(artifact);
                seen.add(contextPath);
                long stamp = stampOf(artifact);
                Deployment existing = deployments.get(contextPath);
                try {
                    if (existing == null) {
                        Long failed = failedStamps.get(contextPath);
                        if (failed != null && failed == stamp) {
                            continue; // 同一失败制品不重复尝试
                        }
                        Long suppressed = suppressedStamps.get(contextPath);
                        if (suppressed != null && suppressed == stamp) {
                            continue; // 显式 undeploy 后、制品未变化：不自动重部署
                        }
                        if (suppressed != null) {
                            suppressedStamps.remove(contextPath); // 制品已变化 → 解除抑制
                        }
                        deployLocked(artifact);
                    } else if (!existing.artifact.equals(artifact)) {
                        // appBase 制品优先：替换同 context 的手工外部部署，或冲突中落败的旧制品/旧 WAR
                        LOG.info("Auto-deploy: [{}] takes precedence for context [{}] over [{}]",
                                artifact, displayContext(contextPath), existing.artifact);
                        deployLocked(artifact);
                    } else if (Files.isRegularFile(artifact) && existing.stamp != stamp) {
                        // appBase WAR 文件替换（既有热部署语义）；目录内容变化由 reloadable 阶段按分类处理
                        reloadLocked(contextPath);
                    }
                } catch (DeployException e) {
                    LOG.warn("Auto-deploy failed for [{}]: {}", contextPath, e.getMessage());
                } catch (Throwable t) {
                    LOG.warn("Auto-deploy error for [{}]: {}", contextPath, t.toString());
                }
            }
        } else {
            // autoDeploy=false 的周期扫描：不发现新应用、不删除/替换；保留现有 appBase 部署（供 reloadable 监控）
            for (Map.Entry<String, Deployment> entry : deployments.entrySet()) {
                if (!entry.getValue().external) {
                    seen.add(entry.getKey());
                }
            }
        }

        // 2) 手工外部部署（appBase 之外）：autoDeploy=true 时纳入同一轮管理，不再被当作「源已移除」
        // 自动卸载；源消失 → 自动卸载；WAR 文件替换 → reload。autoDeploy=false 时只由 reloadable 监控目录内容，
        // 不自动卸载缺失源（需显式 undeploy）。
        if (discover) {
            List<Map.Entry<String, Deployment>> externalDeployments = new ArrayList<>();
            for (Map.Entry<String, Deployment> entry : deployments.entrySet()) {
                if (entry.getValue().external) {
                    externalDeployments.add(entry);
                }
            }
            for (Map.Entry<String, Deployment> entry : externalDeployments) {
                String contextPath = entry.getKey();
                Deployment deployment = entry.getValue();
                if (deployments.get(contextPath) != deployment) {
                    continue; // 已被 appBase 制品替换
                }
                Path artifact = deployment.artifact;
                if (!Files.exists(artifact)) {
                    LOG.info("Manual deployment [{}] source [{}] no longer exists; auto-undeploying",
                            displayContext(contextPath), artifact);
                    try {
                        undeployLocked(contextPath);
                    } catch (Throwable t) {
                        LOG.warn("Auto-undeploy failed for manual deployment [{}]: {}",
                                displayContext(contextPath), t.toString());
                    }
                    continue;
                }
                seen.add(contextPath);
                if (Files.isRegularFile(artifact)) {
                    long stamp = stampOf(artifact);
                    if (deployment.stamp != stamp) {
                        try {
                            LOG.info("Manual deployment [{}] WAR source changed; reloading from [{}]",
                                    displayContext(contextPath), artifact);
                            reloadLocked(contextPath);
                        } catch (DeployException e) {
                            LOG.warn("Manual deployment reload failed for [{}]: {}",
                                    displayContext(contextPath), e.getMessage());
                        } catch (Throwable t) {
                            LOG.warn("Manual deployment reload error for [{}]: {}",
                                    displayContext(contextPath), t.toString());
                        }
                    }
                }
            }
        }

        // 3) reloadable：目录应用（appBase 内 + 外部手工部署）reload-sensitive 文件变化 → Context reload。
        //    WEB-INF/classes、WEB-INF/lib、web.xml/web-fragment.xml 始终敏感；JSP/TLD 仅在
        //    「jsp.development=false 或应用尚未注册 *.jsp 映射」时敏感（否则由 JspServlet 请求时热编译）。
        //    静态文件（HTML/CSS/JS/图片等）不进入 reload-sensitive → 不触发 reload（按 cacheTtl 生效）。
        if (reloadable) {
            List<Map.Entry<String, Deployment>> candidates = new ArrayList<>();
            for (Map.Entry<String, Deployment> entry : deployments.entrySet()) {
                Deployment deployment = entry.getValue();
                if (deployment.artifact == null || !Files.isDirectory(deployment.artifact)) {
                    continue;
                }
                if (discover && !seen.contains(entry.getKey())) {
                    continue; // 已从 appBase 移除/被替换，交给 autoDeploy 清理
                }
                candidates.add(entry);
            }
            for (Map.Entry<String, Deployment> entry : candidates) {
                String contextPath = entry.getKey();
                Deployment deployment = entry.getValue();
                if (deployments.get(contextPath) != deployment) {
                    continue;
                }
                Path artifact = deployment.artifact;
                if (!Files.exists(artifact)) {
                    continue; // autoDeploy=false 时不自动卸载缺失源目录（auto=true 已在步骤 2/4 处理）
                }
                Fingerprint fp = fingerprintOf(artifact);
                long newReloadStamp = reloadStampOf(fp, deployment.jspLive);
                if (deployment.reloadStamp != newReloadStamp) {
                    try {
                        LOG.info("Reloadable change detected for [{}]; reloading from [{}]", displayContext(contextPath),
                                artifact);
                        reloadLocked(contextPath);
                    } catch (DeployException e) {
                        LOG.warn("Reloadable reload failed for [{}]: {}", displayContext(contextPath), e.getMessage());
                    } catch (Throwable t) {
                        LOG.warn("Reloadable reload error for [{}]: {}", displayContext(contextPath), t.toString());
                    }
                }
            }
        }

        // 4) autoDeploy 清理：appBase 内已移除 / 外部手工部署源已不存在的应用自动卸载
        if (discover) {
            for (String contextPath : new ArrayList<>(deployments.keySet())) {
                if (seen.contains(contextPath)) {
                    continue;
                }
                try {
                    undeployLocked(contextPath);
                } catch (Throwable t) {
                    LOG.warn("Auto-undeploy failed for [{}]: {}", contextPath, t.toString());
                }
            }
        }
        if (discover) {
            suppressedStamps.keySet().removeIf(contextPath -> !seen.contains(contextPath));
        }
    }

    /** appBase 候选制品（目录 / .war），按 context 去重：exploded 目录优先于 WAR，其余按文件名排序取第一个。 */
    private List<Path> listResolvedAppBaseArtifacts() throws IOException {
        List<Path> listed = new ArrayList<>();
        try (Stream<Path> stream = Files.list(appBase)) {
            stream.filter(this::isArtifact).sorted().forEach(p -> listed.add(p.toAbsolutePath().normalize()));
        }
        Map<String, List<Path>> candidatesByContext = new LinkedHashMap<>();
        for (Path artifact : listed) {
            candidatesByContext.computeIfAbsent(contextPathOf(artifact), k -> new ArrayList<>()).add(artifact);
        }
        List<Path> resolved = new ArrayList<>();
        Set<String> activeConflictKeys = new HashSet<>();
        for (Map.Entry<String, List<Path>> entry : candidatesByContext.entrySet()) {
            List<Path> candidates = entry.getValue();
            Path chosen = candidates.get(0);
            if (candidates.size() > 1) {
                for (Path c : candidates) {
                    if (Files.isDirectory(c)) {
                        chosen = c;
                        break;
                    }
                }
                List<String> ignored = new ArrayList<>();
                for (Path c : candidates) {
                    if (!c.equals(chosen)) {
                        ignored.add(c.getFileName().toString());
                    }
                }
                String key = entry.getKey() + "|" + chosen.getFileName() + "|" + String.join(",", ignored);
                activeConflictKeys.add(key);
                if (warnedContextConflicts.add(key)) {
                    LOG.warn("Multiple artifacts in appBase map to context [{}]: using [{}] "
                                    + "(exploded directory takes precedence over WAR), ignoring {}",
                            displayContext(entry.getKey()), chosen.getFileName(), ignored);
                }
            }
            resolved.add(chosen);
        }
        warnedContextConflicts.retainAll(activeConflictKeys);
        return resolved;
    }

    /** 目录指纹：fullStamp=全量（失败/抑制/替换判断）；coreStamp=WEB-INF class/lib/web.xml/web-fragment；jspStamp=JSP/tag/TLD。 */
    private record Fingerprint(long fullStamp, long coreStamp, long jspStamp) {
        static final Fingerprint EMPTY = new Fingerprint(0L, 0L, 0L);
    }

    /**
     * 一次遍历目录同时计算全量 stamp 与分类 stamp（供 reloadable 判定）。
     * 分类：WEB-INF/web.xml、WEB-INF/web-fragment.xml、WEB-INF/classes/**、WEB-INF/lib/** → core；
     * *.jsp / *.jspx / *.tag / *.tagx / *.tld → jsp；其它文件（静态资源等）只计入 fullStamp。
     */
    private Fingerprint fingerprintOf(Path artifact) {
        try {
            if (Files.isRegularFile(artifact)) {
                long s = Files.getLastModifiedTime(artifact).toMillis() * 31L + Files.size(artifact);
                return new Fingerprint(s, s, 0L);
            }
            long dirMtime = Files.getLastModifiedTime(artifact).toMillis();
            long fullMax = dirMtime;
            long fullSize = 0;
            int fullCount = 0;
            long coreMax = 0;
            long coreSize = 0;
            int coreCount = 0;
            long jspMax = 0;
            long jspSize = 0;
            int jspCount = 0;
            try (Stream<Path> stream = Files.walk(artifact)) {
                java.util.Iterator<Path> iterator = stream.iterator();
                while (iterator.hasNext()) {
                    Path path = iterator.next();
                    if (!Files.isRegularFile(path)) {
                        continue;
                    }
                    long lastModified = Files.getLastModifiedTime(path).toMillis();
                    long size = Files.size(path);
                    fullMax = Math.max(fullMax, lastModified);
                    fullSize += size;
                    fullCount++;
                    String rel = artifact.relativize(path).toString().replace('\\', '/');
                    if (isCoreReloadPath(rel)) {
                        coreMax = Math.max(coreMax, lastModified);
                        coreSize += size;
                        coreCount++;
                    } else if (isJspLikePath(rel)) {
                        jspMax = Math.max(jspMax, lastModified);
                        jspSize += size;
                        jspCount++;
                    }
                }
            }
            return new Fingerprint(
                    fullMax * 31L + fullSize + fullCount,
                    coreCount == 0 ? 0L : coreMax * 31L + coreSize + coreCount,
                    jspCount == 0 ? 0L : jspMax * 31L + jspSize + jspCount);
        } catch (IOException e) {
            return Fingerprint.EMPTY;
        }
    }

    private static boolean isCoreReloadPath(String relativePath) {
        return "WEB-INF/web.xml".equals(relativePath)
                || "WEB-INF/web-fragment.xml".equals(relativePath)
                || relativePath.startsWith("WEB-INF/classes/")
                || relativePath.startsWith("WEB-INF/lib/");
    }

    private static boolean isJspLikePath(String relativePath) {
        String lower = relativePath.toLowerCase(Locale.ROOT);
        return lower.endsWith(".jsp") || lower.endsWith(".jspx") || lower.endsWith(".tag")
                || lower.endsWith(".tagx") || lower.endsWith(".tld");
    }

    /**
     * reload-sensitive stamp：jspLive=true 时只看 core（JSP/TLD 由 JspServlet 请求时热编译）；
     * 否则 core 与 jsp 都计入（JSP/TLD 变化通过 Context reload 生效；首次 JSP 也会触发 reload 注册 JSP Servlet）。
     */
    private static long reloadStampOf(Fingerprint fp, boolean jspLive) {
        if (jspLive) {
            return fp.coreStamp();
        }
        if (fp.coreStamp() == 0L && fp.jspStamp() == 0L) {
            return 0L;
        }
        return fp.coreStamp() * 1_000_003L + fp.jspStamp() * 31L + 1L;
    }

    /** JSP 是否已处于请求时热编译状态：jsp.development=true 且当前应用已注册 *.jsp 映射。 */
    private boolean isJspLive(ApplicationContextImpl servletContext) {
        return config.jspOptions().development() && servletContext != null
                && servletContext.findServletByMapping("*.jsp") != null;
    }

    /** artifact 是否位于 appBase 之外（显式手工部署；appBase 内制品由自动部署扫描管理）。 */
    private boolean isExternalArtifact(Path artifact) {
        return artifact == null || !artifact.startsWith(appBase);
    }

    private static String displayContext(String contextPath) {
        return contextPath == null || contextPath.isEmpty() ? "/" : contextPath;
    }

    private boolean isArtifact(Path path) {
        String name = path.getFileName().toString();
        if (name.startsWith(".")) {
            return false;
        }
        if (Files.isDirectory(path)) {
            return true;
        }
        return Files.isRegularFile(path) && name.toLowerCase(Locale.ROOT).endsWith(".war");
    }

    private static long stampOf(Path artifact) {
        try {
            if (Files.isRegularFile(artifact)) {
                return Files.getLastModifiedTime(artifact).toMillis() * 31L + Files.size(artifact);
            }
            long maxModified = Files.getLastModifiedTime(artifact).toMillis();
            long totalSize = 0;
            int count = 0;
            try (Stream<Path> stream = Files.walk(artifact)) {
                java.util.Iterator<Path> iterator = stream.iterator();
                while (iterator.hasNext()) {
                    Path path = iterator.next();
                    if (Files.isRegularFile(path)) {
                        maxModified = Math.max(maxModified, Files.getLastModifiedTime(path).toMillis());
                        totalSize += Files.size(path);
                        count++;
                    }
                }
            }
            return maxModified * 31L + totalSize + count;
        } catch (IOException e) {
            return 0L;
        }
    }

    private static String normalizeContext(String path) {
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return "";
        }
        String p = path.startsWith("/") ? path : "/" + path;
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }
}
