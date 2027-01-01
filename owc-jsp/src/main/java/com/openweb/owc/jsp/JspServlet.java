package com.openweb.owc.jsp;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.jsp.JspFactory;

import com.openweb.owc.jsp.runtime.JspFactoryImpl;
import com.openweb.owc.jsp.runtime.JspRuntime;
import com.openweb.owc.jsp.runtime.TagPool;
import com.openweb.owc.jsp.taglib.TaglibMapping;
import com.openweb.owc.jsp.taglib.TaglibRegistry;

import jakarta.servlet.Servlet;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * JSP Servlet：按请求路径定位 webappRoot 下的 .jsp 文件 → 编译（缓存）→ 实例化并执行。
 *
 * <p>映射示例：{@code ctx.addServlet("jsp", new JspServlet(webappRoot, workDir)).addMapping("*.jsp")}；
 * 可与 welcome-file（如 index.jsp）配合。{@code development=true} 时源文件修改后自动重编译。</p>
 */
public final class JspServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;
    private static final Logger LOG = LoggerFactory.getLogger(JspServlet.class);

    private final Path webappRoot;
    private final Path workDir;
    /** Servlet 6.0 addJspFile：固定渲染的 JSP 路径（null = 按请求路径解析；2026-12-26）。 */
    private volatile String jspFile;
    private final boolean development;
    private final JspOptions options;
    private volatile JspCompiler compiler;
    private final ConcurrentHashMap<String, CachedJsp> cache = new ConcurrentHashMap<>();
    private final Object compileLock = new Object();
    /**
     * JSP tag pool（P2-7）：classic Tag handler 按 (class, 属性名集合) 复用；每 JspServlet 一份，
     * 经 JspRuntime.Env 暴露；destroy() 清空（不 static、不泄漏 webapp ClassLoader）。
     */
    private final TagPool tagPool = TagPool.create();
    /** jsp-property-group（2026-12-25；由 HostDeployer 部署时写入）。 */
    private volatile java.util.List<JspPropertyGroup> propertyGroups = java.util.List.of();

    private volatile TaglibRegistry registry;
    private volatile ClassLoader webappClassLoader;
    private volatile List<TaglibMapping> taglibMappings = List.of();
    private volatile boolean runtimeReady;
    /** 运行时是否已用 ServletContext 的 webapp 类加载器完成绑定（warmup 可能早于 servlet init）。 */
    private volatile boolean contextBound;
    /** JSP P3：预编译清单（默认从 webapp/WEB-INF/classes/META-INF/owc-jsp/manifest.properties 自动发现）。 */
    private volatile boolean precompiledEnabled = true;
    private volatile Path precompiledDir;
    private volatile JspPrecompiledIndex precompiledIndex;
    /** 预编译输出目录不在 webapp 类加载器路径上时的回退加载器（parent = webapp 类加载器）。 */
    private volatile ClassLoader precompiledClassLoader;
    private final AtomicInteger precompiledLoads = new AtomicInteger();

    private record CachedJsp(long lastModified, JspCompiler.CompiledJsp compiled, Servlet servlet) {
    }

    public JspServlet(Path webappRoot, Path workDir) {
        this(webappRoot, workDir, JspOptions.builder().development(true).build());
    }

    public JspServlet(Path webappRoot, Path workDir, boolean development) {
        this(webappRoot, workDir, JspOptions.builder().development(development).build());
    }

    public JspServlet(Path webappRoot, Path workDir, JspOptions options) {
        this.webappRoot = webappRoot.toAbsolutePath().normalize();
        this.workDir = workDir.toAbsolutePath().normalize();
        this.options = options == null ? JspOptions.defaults() : options;
        this.development = this.options.development();
        this.compiler = new JspCompiler(this.workDir);
    }

    /** 当前生效的 JSP 配置（诊断/测试）。 */
    public JspOptions options() {
        return options;
    }

    /**
     * Servlet 6.0 {@code ServletContext.addJspFile}：固定服务该 JSP 文件（任意映射路径都渲染它；null = 按请求路径）。
     * 由 {@code HostDeployer} 的 JSP servlet 工厂按 {@code jspFile} 设置；返回 this 便于链式。
     */
    public JspServlet jspFile(String jspFile) {
        this.jspFile = (jspFile == null || jspFile.isEmpty()) ? null : jspFile;
        return this;
    }

    /** 固定 JSP 文件（未设置 → null）。 */
    public String jspFile() {
        return jspFile;
    }

    /** 设置 web.xml {@code <jsp-config><jsp-property-group>} 列表（按 JSP 路径匹配出有效 options）。 */
    public void propertyGroups(java.util.List<JspPropertyGroup> propertyGroups) {
        this.propertyGroups = propertyGroups == null ? java.util.List.of() : java.util.List.copyOf(propertyGroups);
        synchronized (compileLock) {
            for (CachedJsp cached : cache.values()) {
                destroyQuietly(cached.servlet);
            }
            cache.clear();
        }
    }

    public java.util.List<JspPropertyGroup> propertyGroups() {
        return propertyGroups;
    }

    /** 当前 TLD 注册表（taglib 模式；未启用时为 null）。 */
    public TaglibRegistry taglibRegistry() {
        return registry;
    }

    /**
     * JSP P3：是否自动加载预编译产物（默认 true）。若 webapp 的 {@code WEB-INF/classes} 下存在
     * {@code owc jspc} 写出的 {@code META-INF/owc-jsp/manifest.properties}，首次请求/预热时直接加载预编译
     * 生成类与行号映射（不现场翻译/javac）；不存在清单时行为与未预编译完全一致。development 模式下若
     * JSP 源比清单新则回退现场编译。
     */
    public JspServlet precompiledEnabled(boolean enabled) {
        this.precompiledEnabled = enabled;
        return this;
    }

    /** JSP P3：显式指定预编译输出目录（默认 {@code <webappRoot>/WEB-INF/classes}）；null 恢复默认。 */
    public JspServlet precompiledDir(Path dir) {
        this.precompiledDir = dir == null ? null : dir.toAbsolutePath().normalize();
        return this;
    }

    /** JSP P3：直接注入预编译索引（测试/自定义布局）。 */
    public JspServlet precompiledIndex(JspPrecompiledIndex index) {
        this.precompiledIndex = index;
        return this;
    }

    /** JSP P3：已从预编译产物加载的页面次数（诊断/测试）。 */
    public int precompiledLoads() {
        return precompiledLoads.get();
    }

    /**
     * 预扫/预热（JSP P3）：在首个请求之前显式触发运行时初始化——构建 TLD 注册表（扫描 webapp/jar 的
     * {@code *.tld}，命中 {@link com.openweb.owc.jsp.taglib.TldCache} 缓存）与 JSP 编译器、注册 JspFactory。
     *
     * <p>幂等；可由部署完成钩子或运维在启动后调用，把 TLD 扫描/解析成本从首个 JSP 请求上摊薄。
     * 不预编译任何 JSP 页面（页面仍在首次请求时翻译/编译并缓存）。</p>
     *
     * <p>若调用时 Servlet 尚未 init（拿不到 ServletContext），先用线程上下文类加载器预扫构建；
     * 首个请求进入 {@link #service} 时再绑定到 ServletContext 的 webapp 类加载器（TLD 解析命中
     * {@link com.openweb.owc.jsp.taglib.TldCache}，不重复解析）。</p>
     */
    public void warmup() {
        ensureRuntime();
        if (!contextBound) {
            bindContextRuntime();
        }
        refreshRegistryIfStale();
    }

    /** 运行时（TLD 注册表/编译器）是否已初始化（诊断/测试）。 */
    public boolean runtimeReady() {
        return runtimeReady;
    }

    /** 诊断/测试：已编译缓存的 JSP 行号映射；尚未编译时返回 null。 */
    public JspLineMap lineMap(String jspPath) {
        CachedJsp cached = cache.get(jspPath);
        return cached == null ? null : cached.compiled.lineMap();
    }

    /** web.xml {@code <jsp-config><taglib>} 映射（由 HostDeployer 在部署时注入）。 */
    public JspServlet taglibMappings(List<TaglibMapping> mappings) {
        this.taglibMappings = mappings == null ? List.of() : List.copyOf(mappings);
        return this;
    }

    /**
     * 懒初始化运行时：取 webapp 类加载器（ServletContext.getClassLoader）作为 JSP 编译 classpath 与
     * tag 类加载器；taglib 模式构建 TLD 注册表并放入 ServletContext（生成代码经 JspRuntime 读取）；
     * 注册 JspFactory 默认实现。
     */
    private void ensureRuntime() {
        if (runtimeReady) {
            return;
        }
        synchronized (this) {
            if (runtimeReady) {
                return;
            }
            ServletContext sc = null;
            try {
                sc = getServletContext();
            } catch (RuntimeException ignored) {
                // not initialized as a servlet: fall back to default loader
            }
            ClassLoader cl = sc == null ? null : sc.getClassLoader();
            if (cl == null) {
                cl = Thread.currentThread().getContextClassLoader();
            }
            if (cl == null) {
                cl = JspServlet.class.getClassLoader();
            }
            TaglibRegistry reg = null;
            if (options.taglibEnabled()) {
                reg = TaglibRegistry.build(webappRoot, taglibMappings, options, cl);
                for (String warning : reg.warnings()) {
                    LOG.warn("JSP TLD: {}", warning);
                }
                LOG.info("JSP taglib support enabled: {} taglib(s) registered, {} TLD warning(s)",
                        reg.libraries().size(), reg.warnings().size());
                if (sc != null) {
                    sc.setAttribute(JspRuntime.ENV_ATTRIBUTE, new JspRuntime.Env(options, reg, cl, tagPool));
                }
            }
            this.webappClassLoader = cl;
            this.registry = reg;
            this.compiler = new JspCompiler(workDir, cl, options, reg);
            if (precompiledEnabled) {
                JspPrecompiledIndex idx = precompiledIndex;
                if (idx == null) {
                    Path dir = precompiledDir != null ? precompiledDir
                            : webappRoot.resolve("WEB-INF").resolve("classes");
                    idx = JspPrecompiledIndex.load(dir);
                }
                this.precompiledIndex = idx;
                this.precompiledClassLoader = null;
                if (!idx.isEmpty()) {
                    LOG.info("JSP precompiled index loaded: {} page(s) from {}", idx.size(), idx.baseDir());
                }
            } else {
                this.precompiledIndex = JspPrecompiledIndex.empty();
            }
            try {
                if (JspFactory.getDefaultFactory() == null) {
                    JspFactory.setDefaultFactory(new JspFactoryImpl());
                }
            } catch (Throwable t) {
                LOG.debug("JspFactory default registration skipped: {}", t.toString());
            }
            runtimeReady = true;
            this.contextBound = sc != null;
        }
    }

    /**
     * JSP P3：{@link #warmup()} 可能在 Servlet 尚未 init（无 ServletContext）时先以 TCCL 构建了运行时；
     * 首个请求（Servlet 已 init）时用 ServletContext 的 webapp 类加载器重新绑定注册表/编译器并写入
     * {@link JspRuntime#ENV_ATTRIBUTE}。TLD 解析命中 {@link com.openweb.owc.jsp.taglib.TldCache}，
     * 重建只做扫描/组装、不重复解析。
     */
    private void bindContextRuntime() {
        synchronized (this) {
            if (contextBound) {
                return;
            }
            ServletContext sc;
            try {
                sc = getServletContext();
            } catch (RuntimeException e) {
                return;
            }
            if (sc == null) {
                return;
            }
            ClassLoader cl = sc.getClassLoader();
            if (cl == null) {
                cl = webappClassLoader != null ? webappClassLoader : JspServlet.class.getClassLoader();
            }
            TaglibRegistry reg = null;
            if (options.taglibEnabled()) {
                reg = TaglibRegistry.build(webappRoot, taglibMappings, options, cl);
                for (String warning : reg.warnings()) {
                    LOG.warn("JSP TLD: {}", warning);
                }
            }
            this.webappClassLoader = cl;
            this.registry = reg;
            this.compiler = new JspCompiler(workDir, cl, options, reg);
            try {
                sc.setAttribute(JspRuntime.ENV_ATTRIBUTE, new JspRuntime.Env(options, reg, cl, tagPool));
            } catch (RuntimeException ignored) {
                // ignore
            }
            this.contextBound = true;
            LOG.debug("JSP runtime bound to ServletContext class loader");
        }
    }

    /** development 模式：TLD 文件/jar 变化 → 重建注册表（新 JSP 编译使用新 TLD）。 */
    private void refreshRegistryIfStale() {
        if (!options.taglibEnabled() || !options.development()) {
            return;
        }
        TaglibRegistry current = registry;
        if (current == null || !current.isStale()) {
            return;
        }
        synchronized (this) {
            current = registry;
            if (current == null || !current.isStale()) {
                return;
            }
            TaglibRegistry reg = TaglibRegistry.build(webappRoot, taglibMappings, options, webappClassLoader);
            this.registry = reg;
            this.compiler = new JspCompiler(workDir, webappClassLoader, options, reg);
            try {
                ServletContext sc = getServletContext();
                if (sc != null) {
                    sc.setAttribute(JspRuntime.ENV_ATTRIBUTE, new JspRuntime.Env(options, reg, webappClassLoader, tagPool));
                }
            } catch (RuntimeException ignored) {
                // ignore
            }
            LOG.info("JSP TLD registry refreshed (development): {} taglib(s)", reg.libraries().size());
        }
    }

    public Path webappRoot() {
        return webappRoot;
    }

    public Path workDir() {
        return workDir;
    }

    public boolean development() {
        return development;
    }

    /** 已编译缓存的 JSP 数量（诊断/测试）。 */
    public int cachedCount() {
        return cache.size();
    }

    /** tag handler 实例池统计（诊断/测试）。 */
    public TagPool.Stats tagPoolStats() {
        return tagPool.stats();
    }

    @Override
    protected void service(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        ensureRuntime();
        if (!contextBound) {
            bindContextRuntime();
        }
        // JSP 3.1：应用收到首个请求后 JspApplicationContext.addELResolver() 必须抛 IllegalStateException。
        try {
            JspFactoryImpl.markApplicationContextInitialized(getServletContext());
        } catch (RuntimeException ignored) {
            // not initialized as a servlet (warmup/unit paths): no ServletContext to mark
        }
        // JSP 3.1 §JSP.7.1：jsp_precompile 参数——缺省值/"true" → 仅预编译不执行；"false" → 正常执行；
        // 其它值 → 500（TCK precompileNegativeTest）。
        String precompile = req.getParameter("jsp_precompile");
        if (precompile != null) {
            String v = precompile.trim();
            if (!v.isEmpty() && !"true".equalsIgnoreCase(v) && !"false".equalsIgnoreCase(v)) {
                resp.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                        "Invalid jsp_precompile parameter value");
                return;
            }
            if (v.isEmpty() || "true".equalsIgnoreCase(v)) {
                refreshRegistryIfStale();
                String pcPath = resolveJspPath(req);
                if (pcPath != null) {
                    try {
                        Path pcFile = resolveFile(pcPath);
                        if (Files.isRegularFile(pcFile)) {
                            obtain(pcPath, pcFile);
                        }
                    } catch (JspCompilationException | IOException e) {
                        throw new ServletException("JSP precompile failed for " + pcPath + ": " + e.getMessage(), e);
                    }
                }
                return;
            }
        }
        refreshRegistryIfStale();
        String jspPath = resolveJspPath(req);
        if (jspPath == null) {
            resp.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        Path file;
        try {
            file = resolveFile(jspPath);
        } catch (IllegalArgumentException e) {
            resp.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        if (!Files.isRegularFile(file)) {
            resp.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        try {
            CachedJsp cached = obtain(jspPath, file);
            try {
                cached.servlet.service(req, resp);
            } catch (ServletException | IOException | RuntimeException e) {
                // JSP P3：运行期异常 → 日志映射回 JSP 源行（客户端仍只得到容器通用 500，不泄露源码/堆栈）
                logRuntimeError(jspPath, cached, e);
                throw e;
            }
        } catch (JspCompilationException e) {
            if (e.hasJspLocation()) {
                LOG.warn("JSP compilation failed for [{}] at {}: {}", jspPath, e.location(), e.getMessage());
            } else {
                LOG.warn("JSP compilation failed for [{}]: {}", jspPath, e.getMessage());
            }
            // 错误信息含 JSP 源 file:line（由 JspCompiler 映射）；为服务端诊断信息，不含源码/堆栈
            throw new ServletException("JSP compilation failed for " + jspPath + ": " + e.getMessage(), e);
        }
    }

    /**
     * 运行期失败日志：把生成类栈帧的行号经 {@link JspLineMap} 映射为 {@code jsp:line} 写入服务端日志
     * （WARN 摘要 + DEBUG 映射栈）；不向客户端输出额外内容。
     */
    private void logRuntimeError(String jspPath, CachedJsp cached, Throwable error) {
        JspLineMap map = cached.compiled.lineMap();
        JspLineMap.SourcePos pos = map == null ? null
                : map.mapThrowable(error, cached.compiled.className());
        if (pos != null) {
            LOG.warn("JSP runtime error for [{}] at {}: {}", jspPath, pos.display(), String.valueOf(error));
            if (LOG.isDebugEnabled()) {
                LOG.debug("JSP runtime error mapped stack for [{}]:\n{}", jspPath,
                        map.formatThrowable(error, cached.compiled.className()));
            }
        } else {
            LOG.warn("JSP runtime error for [{}]: {}", jspPath, String.valueOf(error));
        }
    }

    private CachedJsp obtain(String jspPath, Path file) throws JspCompilationException, IOException {
        long lastModified = Files.getLastModifiedTime(file).toMillis();
        CachedJsp cached = cache.get(jspPath);
        if (cached != null && (!development || cached.lastModified == lastModified)) {
            return cached;
        }
        synchronized (compileLock) {
            cached = cache.get(jspPath);
            if (cached != null && (!development || cached.lastModified == lastModified)) {
                return cached;
            }
            // JSP P3：优先使用 owc jspc 预编译产物（存在清单且未过期）；否则现场翻译+javac
            CachedJsp precompiled = obtainPrecompiled(jspPath, lastModified);
            if (precompiled != null) {
                cache.put(jspPath, precompiled);
                if (cached != null) {
                    destroyQuietly(cached.servlet);
                }
                return precompiled;
            }
            JspPropertyGroup.Resolved resolved = JspPropertyGroup.resolve(options, jspPath, propertyGroups);
            byte[] pageBytes = Files.readAllBytes(file);
            // JSP 3.1 §JSP.6.2：顶层 <jsp:root> 也可把 .jsp 识别为 JSP 文档（内容识别）。
            if (!resolved.options().isXml() && !jspPath.toLowerCase(java.util.Locale.ROOT).endsWith(".jspx")
                    && JspXmlConverter.looksLikeXmlDocument(pageBytes)) {
                resolved = new JspPropertyGroup.Resolved(
                        resolved.options().toBuilder().isXml(true).build(),
                        resolved.pageEncoding(), resolved.preludes(), resolved.codas());
            }
            Charset pageCharset;
            try {
                pageCharset = JspEncoding.resolveCharset(pageBytes, resolved.pageEncoding(), jspPath,
                        resolved.options().isXml());
            } catch (IllegalArgumentException e) {
                throw new JspCompilationException(e.getMessage(), null, e);
            }
            String source = JspEncoding.decode(pageBytes, pageCharset);
            JspOptions pageOptions = resolved.options().toBuilder().pageCharset(pageCharset.name()).build();
            if (resolved.hasFragments()) {
                if (resolved.options().isXml()) {
                    // JSP 文档：prelude/coda 是根元素首/尾的隐式静态包含，可与页面语法不同（经典 .jspf）；
                    // 作为根元素文本节点注入后由既有经典扫描器处理（不另起片段翻译器）。
                    java.util.List<String> preludes = new java.util.ArrayList<>();
                    for (String prelude : resolved.preludes()) {
                        preludes.add(readStaticFragment(prelude, pageCharset, "include-prelude", jspPath));
                    }
                    java.util.List<String> codas = new java.util.ArrayList<>();
                    for (String coda : resolved.codas()) {
                        codas.add(readStaticFragment(coda, pageCharset, "include-coda", jspPath));
                    }
                    source = JspXmlConverter.injectRootIncludes(source, preludes, codas, jspPath);
                } else {
                    StringBuilder combined = new StringBuilder(source.length() + 256);
                    for (String prelude : resolved.preludes()) {
                        combined.append(readStaticFragment(prelude, pageCharset, "include-prelude", jspPath));
                    }
                    combined.append(source);
                    for (String coda : resolved.codas()) {
                        combined.append(readStaticFragment(coda, pageCharset, "include-coda", jspPath));
                    }
                    source = combined.toString();
                }
            }
            JspCompiler.CompiledJsp compiled = compiler.compile(jspPath, source,
                    (currentPath, includeFile) -> resolveInclude(currentPath, includeFile, pageCharset),
                    pageOptions);
            CachedJsp next = createCached(lastModified, compiled, jspPath);
            cache.put(jspPath, next);
            if (cached != null) {
                destroyQuietly(cached.servlet);
            }
            LOG.debug("Compiled JSP [{}] -> {} (cached={})", jspPath, compiled.className(), cache.size());
            return next;
        }
    }

    /**
     * JSP P3：尝试从预编译清单加载页面生成类（+ 行号映射 sidecar）。返回 null 表示无清单/未命中/
     * development 模式下源比清单新/类加载失败 → 调用方回退现场编译。
     */
    private CachedJsp obtainPrecompiled(String jspPath, long lastModified) {
        JspPrecompiledIndex index = precompiledIndex;
        if (!precompiledEnabled || index == null || index.isEmpty()) {
            return null;
        }
        JspPrecompiledIndex.Entry entry = index.lookup(jspPath);
        if (entry == null) {
            return null;
        }
        if (development && lastModified > index.lastModified()) {
            LOG.info("Precompiled JSP [{}] is stale (source newer than manifest); compiling on demand", jspPath);
            return null;
        }
        try {
            Class<?> cls = loadPrecompiledClass(entry.className());
            if (!HttpJspBase.class.isAssignableFrom(cls)) {
                LOG.warn("Precompiled JSP [{}] class [{}] does not extend HttpJspBase; compiling on demand",
                        jspPath, entry.className());
                return null;
            }
            JspLineMap map = index.lineMap(entry);
            JspCompiler.CompiledJsp compiled = new JspCompiler.CompiledJsp(entry.className(), "",
                    entry.contentType(), cls, map);
            CachedJsp next = createCached(lastModified, compiled, jspPath);
            precompiledLoads.incrementAndGet();
            LOG.debug("Loaded precompiled JSP [{}] -> {} (mapped lines={})", jspPath, entry.className(),
                    map.mappedLineCount());
            return next;
        } catch (Exception | LinkageError e) {
            LOG.warn("Cannot load precompiled JSP [{}] ({}); falling back to on-demand compilation",
                    jspPath, String.valueOf(e));
            return null;
        }
    }

    /**
     * 加载预编译生成类：先经 webapp 类加载器（真实部署的 WebappClassLoader 含 WEB-INF/classes）；
     * 找不到时用指向预编译输出目录的回退 URLClassLoader（parent = webapp 类加载器；用于程序化注册
     * JspServlet 或 {@code --out} 非 WEB-INF/classes 的布局）。
     */
    private Class<?> loadPrecompiledClass(String className) throws ClassNotFoundException {
        String fqcn = "com.openweb.owc.jsp.generated." + className;
        ClassLoader base = webappClassLoader != null ? webappClassLoader : JspServlet.class.getClassLoader();
        try {
            return Class.forName(fqcn, true, base);
        } catch (ClassNotFoundException notOnWebappPath) {
            JspPrecompiledIndex idx = precompiledIndex;
            if (idx == null || idx.baseDir() == null) {
                throw notOnWebappPath;
            }
            ClassLoader loader = precompiledClassLoader;
            if (loader == null) {
                synchronized (this) {
                    loader = precompiledClassLoader;
                    if (loader == null) {
                        try {
                            loader = new URLClassLoader(new URL[] { idx.baseDir().toUri().toURL() }, base);
                        } catch (IOException e) {
                            throw notOnWebappPath;
                        }
                        precompiledClassLoader = loader;
                    }
                }
            }
            return Class.forName(fqcn, true, loader);
        }
    }

    private CachedJsp createCached(long lastModified, JspCompiler.CompiledJsp compiled, String jspPath)
            throws JspCompilationException {
        try {
            Servlet servlet = (Servlet) compiled.servletClass().getDeclaredConstructor().newInstance();
            servlet.init(new JspServletConfig(this, jspPath));
            return new CachedJsp(lastModified, compiled, servlet);
        } catch (Exception e) {
            throw new JspCompilationException("Cannot instantiate compiled JSP servlet: " + e.getMessage(),
                    compiled.javaSource(), e);
        }
    }

    private String resolveJspPath(HttpServletRequest req) {
        String fixed = jspFile;
        if (fixed != null) {
            return fixed; // addJspFile：映射到本 servlet 的任意路径都渲染该 JSP
        }
        String servletPath = req.getServletPath();
        String pathInfo = req.getPathInfo();
        String path = servletPath == null ? "" : servletPath;
        if (pathInfo != null && !pathInfo.isEmpty()) {
            path = path + pathInfo;
        }
        if (path.isEmpty() || !path.startsWith("/")) {
            return null;
        }
        int semicolon = path.indexOf(';');
        if (semicolon >= 0) {
            path = path.substring(0, semicolon);
        }
        return path;
    }

    private Path resolveFile(String jspPath) {
        if (jspPath == null || jspPath.contains("..") || jspPath.contains("\\") || jspPath.contains("\0")) {
            throw new IllegalArgumentException("Illegal JSP path: " + jspPath);
        }
        // webappRoot 可能位于 zipfs（WAR 未解包）：必须用其 FileSystem 的 Path 实现，否则 resolve 抛
        // ProviderMismatchException（默认文件系统下等价于 Path.of）
        Path relative = webappRoot.getFileSystem()
                .getPath(jspPath.startsWith("/") ? jspPath.substring(1) : jspPath);
        Path resolved = webappRoot.resolve(relative).normalize();
        if (!resolved.startsWith(webappRoot)) {
            throw new IllegalArgumentException("JSP path escapes webapp root: " + jspPath);
        }
        return resolved;
    }

    private String resolveInclude(String currentJspPath, String includeFile, Charset pageCharset)
            throws IOException {
        String target;
        if (includeFile.startsWith("/")) {
            target = includeFile;
        } else {
            int slash = currentJspPath.lastIndexOf('/');
            target = currentJspPath.substring(0, slash + 1) + includeFile;
        }
        Path file = resolveFile(target);
        byte[] bytes = Files.readAllBytes(file);
        Charset cs;
        try {
            cs = JspEncoding.resolveFragmentCharset(bytes, pageCharset, target);
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage(), e);
        }
        return JspEncoding.decode(bytes, cs);
    }

    /**
     * 读取 jsp-property-group 的 {@code include-prelude}/{@code include-coda} 静态包含片段（上下文内绝对路径）。
     * 缺失/越界/编码非法 → {@link JspCompilationException}（明确错误 → 500）。
     */
    private String readStaticFragment(String contextPath, Charset pageCharset, String kind, String jspPath)
            throws JspCompilationException {
        if (contextPath == null || contextPath.isBlank()) {
            return "";
        }
        if (!contextPath.startsWith("/") || contextPath.contains("..") || contextPath.contains("\\")
                || contextPath.contains("\0")) {
            throw new JspCompilationException("Invalid " + kind + " path [" + contextPath + "] for " + jspPath
                    + ": must be a context-absolute path without traversal");
        }
        Path file;
        try {
            file = resolveFile(contextPath);
        } catch (IllegalArgumentException e) {
            throw new JspCompilationException("Invalid " + kind + " path [" + contextPath + "] for " + jspPath
                    + ": " + e.getMessage(), null, e);
        }
        if (!Files.isRegularFile(file)) {
            throw new JspCompilationException("jsp-property-group " + kind + " [" + contextPath + "] not found ("
                    + jspPath + ")");
        }
        try {
            byte[] bytes = Files.readAllBytes(file);
            Charset cs = JspEncoding.resolveFragmentCharset(bytes, pageCharset, contextPath);
            return JspEncoding.decode(bytes, cs);
        } catch (IOException e) {
            throw new JspCompilationException("Cannot read " + kind + " [" + contextPath + "] for " + jspPath
                    + ": " + e.getMessage(), null, e);
        } catch (IllegalArgumentException e) {
            throw new JspCompilationException(e.getMessage(), null, e);
        }
    }

    private static void destroyQuietly(Servlet servlet) {
        try {
            servlet.destroy();
        } catch (Throwable ignored) {
            // best effort
        }
    }

    @Override
    public void destroy() {
        for (CachedJsp cached : cache.values()) {
            destroyQuietly(cached.servlet);
        }
        cache.clear();
        try {
            ServletContext sc = getServletContext();
            if (sc != null) {
                sc.removeAttribute(JspRuntime.ENV_ATTRIBUTE);
            }
        } catch (RuntimeException ignored) {
            // ignore
        }
        // 先摘掉 Env / 页面缓存，再清空 tag 池（释放全部 tag 实例与 Class 引用，避免 ClassLoader 泄漏）
        tagPool.clear();
        registry = null;
        ClassLoader pre = precompiledClassLoader;
        precompiledClassLoader = null;
        if (pre instanceof URLClassLoader urlLoader) {
            try {
                urlLoader.close();
            } catch (IOException ignored) {
                // best effort
            }
        }
        super.destroy();
    }

    /** 向生成的 JSP Servlet 提供 ServletConfig（ServletContext 来自 JspServlet 自身）。 */
    private static final class JspServletConfig implements ServletConfig {
        private final JspServlet jspServlet;
        private final String jspPath;

        JspServletConfig(JspServlet jspServlet, String jspPath) {
            this.jspServlet = jspServlet;
            this.jspPath = jspPath;
        }

        @Override
        public String getServletName() {
            return "jsp:" + jspPath;
        }

        @Override
        public ServletContext getServletContext() {
            return jspServlet.getServletContext();
        }

        @Override
        public String getInitParameter(String name) {
            return jspServlet.getInitParameter(name);
        }

        @Override
        public Enumeration<String> getInitParameterNames() {
            return jspServlet.getInitParameterNames();
        }
    }
}
