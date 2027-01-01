package com.openweb.owc.servlet;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.text.Normalizer;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

/**
 * 默认静态资源 Servlet（补齐 Phase 6 未交付的「默认 Servlet」；0.9.0 / Phase 9 追加）。
 *
 * <p>由 {@code HostDeployer} 在部署期自动注册并映射到 {@code "/"}（应用已在 web.xml 中声明了自己的
 * {@code "/"} 映射时让位，与 Tomcat 的 DefaultServlet 定位一致）。职责：</p>
 * <ul>
 *   <li>从 docBase 提供静态文件（HTML/CSS/JS/图片/字体/视频/下载文件等），按扩展名给出 MIME；</li>
 *   <li>{@code GET}/{@code HEAD}/{@code OPTIONS}；其它方法 → 405（{@code Allow: GET, HEAD, OPTIONS}）；</li>
 *   <li>条件请求：{@code ETag}（{@code "len-mtime"}，强校验；gzip 变体加 {@code -gzip}）、{@code Last-Modified}、
 *       {@code If-Match} / {@code If-Unmodified-Since} → 412，{@code If-None-Match} / {@code If-Modified-Since} → 304；
 *       {@code Range}（单段 206 / 多段 {@code multipart/byteranges} / 416）与 {@code If-Range}（ETag 强比较或 HTTP 日期）；</li>
 *   <li>内容协商与缓存（2026-12-25 增强）：可压缩类型 + 1 KiB–8 MiB + 无 Range + 响应未被应用 Filter 包装时，
 *       对 {@code Accept-Encoding: gzip} 做动态 gzip（{@code Content-Encoding: gzip}、{@code Vary: Accept-Encoding}、
 *       变体 ETag）；默认 {@code Cache-Control: public, max-age=3600}（{@code ServletContext} 属性可覆盖）；</li>
 *   <li>预压缩变体（precompressed，2026-12-25 追加）：存在 {@code <file>.gz} 且不早于原文件时，接受 gzip 的请求
 *       直接发送该变体（不再动态压缩）；{@code Range} 请求始终按 identity 处理；</li>
 *   <li>目录列表（listings，2026-12-25 追加）：默认关闭（无 welcome → 404）；仅当 servlet init-param
 *       {@code listings=true}（web.xml 自行声明 {@code com.openweb.owc.servlet.DefaultServlet}）或
 *       {@code ServletContext} 属性 {@code com.openweb.owc.servlet.directoryListing=true} 时，生成带
 *       {@code ../} 与目录/文件条目的 HTML 列表（HTML 转义 + URL 编码；隐藏点文件/WEB-INF/META-INF/JSP 源）；</li>
 *   <li>静态资源内存缓存（OWC-DESIGN-011，2026-12-25）：默认开启——按请求路径缓存解析后的真实文件 / 元数据 /
 *       预压缩探测结果 + ≤{@code cacheObjectMaxSize}（默认 512 KiB）的内容字节；TTL（默认 5 s）到期重解析；
 *       容量（默认 10 MiB）超限按「过期 → 最久未用」淘汰；配置见 ServletContext 属性
 *       {@code com.openweb.owc.servlet.cache*} 与同名 init-param（{@code cachingAllowed}/{@code cacheMaxSize}/
 *       {@code cacheTtl}/{@code cacheObjectMaxSize}，Tomcat 同名同义）；</li>
 *   <li>目录：无尾斜杠 → 302 到带斜杠；带斜杠的目录 welcome 由 Mapper 解析（候选无映射时回退到本默认
 *       Servlet），仍为目录（无 welcome/无 index）→ 404，不做目录列表；</li>
 *   <li>安全：拒绝 {@code ..}/{@code \}/NUL、docBase 之外路径、符号链接逃逸；拒绝 {@code /WEB-INF}、
 *       {@code /META-INF}（大小写不敏感）；拒绝点文件/点目录（{@code .well-known} 例外）；不提供
 *       {@code .jsp/.jspx/.jspf/.tag/.tagx} 源文件（无 JSP Servlet 映射时也不泄漏源码）。</li>
 * </ul>
 */
public final class DefaultServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    /** 解析用：宽松 RFC 1123（兼容旧的单数字日）。 */
    private static final DateTimeFormatter HTTP_DATE =
            DateTimeFormatter.RFC_1123_DATE_TIME.withLocale(Locale.US).withZone(ZoneOffset.UTC);

    /** 输出用（2026-12-26 R6 H5）：IMF-fixdate，day 两位补零（Last-Modified / If-Range 等）。 */
    private static final DateTimeFormatter HTTP_DATE_OUTPUT =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.ENGLISH)
                    .withZone(ZoneOffset.UTC);

    private static final int STREAM_CHUNK = 64 * 1024;

    /** ServletContext 属性：web.xml 的 welcome-file 列表（HostDeployer 部署时写入）。 */
    public static final String WELCOME_FILES_ATTRIBUTE = "com.openweb.owc.servlet.welcomeFiles";

    /** ServletContext 属性：覆盖默认 {@code Cache-Control} 值；显式空串 → 不发送 Cache-Control。 */
    public static final String CACHE_CONTROL_ATTRIBUTE = "com.openweb.owc.servlet.cacheControl";

    /** 静态资源默认 Cache-Control（1 小时；ETag 仍可做 304 复验）。 */
    public static final String DEFAULT_CACHE_CONTROL = "public, max-age=3600";

    /** 动态 gzip 的体积阈值（<1 KiB 不压；>8 MiB 不压，避免整文件入内存）。 */
    private static final int GZIP_MIN_BYTES = 1024;
    private static final long GZIP_MAX_BYTES = 8L * 1024 * 1024;

    /** 单次 Range 请求允许的最大段数；超过则忽略 Range 返回 200（防放大 / DoS）。 */
    private static final int MAX_RANGES = 16;

    /**
     * 多段 Range（multipart/byteranges）响应体总字节上限（2026-12-26 R6 S-04）。
     *
     * <p>HTTP/1.1 响应体整包进入 {@code ResponseImpl} 的堆缓冲：合并重叠/重复区间后，多段总长仍可达整份
     * 文件大小；若再叠加 16 段互不相交的大区间，单请求即可分配数倍于文件的堆。超限时按 RFC 7233 允许的
     * 「忽略 Range」处理，回退 200 整文件（明文 HTTP/1.1 走 sendfile 零拷贝，不再额外占堆）。</p>
     */
    private static final long DEFAULT_MULTIRANGE_MAX_BYTES = 8L * 1024 * 1024;

    /** ServletContext 属性 / init-param：多段 Range 总字节上限（字节；<=0 → 使用默认值）。 */
    public static final String MULTIRANGE_MAX_BYTES_ATTRIBUTE = "com.openweb.owc.servlet.multirangeMaxBytes";
    public static final String MULTIRANGE_MAX_BYTES_INIT_PARAM = "multirangeMaxBytes";
    /** R7-SERVLET-07：文档/配置中 historical 驼峰拼写别名（multiRangeMaxBytes）；与 multirangeMaxBytes 等价。 */
    public static final String MULTIRANGE_MAX_BYTES_ATTRIBUTE_ALIAS = "com.openweb.owc.servlet.multiRangeMaxBytes";
    public static final String MULTIRANGE_MAX_BYTES_INIT_PARAM_ALIAS = "multiRangeMaxBytes";

    /** 目录列表开关（Tomcat DefaultServlet 的 listings；默认 false）。ServletContext 属性：Boolean 或 "true"。 */
    public static final String DIRECTORY_LISTING_ATTRIBUTE = "com.openweb.owc.servlet.directoryListing";

    /** 目录列表开关的 servlet init-param 名（应用在 web.xml 中声明 DefaultServlet 时可用）。 */
    public static final String DIRECTORY_LISTING_INIT_PARAM = "listings";

    // ---- 静态资源内存缓存（OWC-DESIGN-011）：ServletContext 属性（优先）/ init-param 名与默认值（与 Tomcat 同名同义） ----
    public static final String CACHING_ALLOWED_ATTRIBUTE = "com.openweb.owc.servlet.cachingAllowed";
    public static final String CACHE_MAX_SIZE_ATTRIBUTE = "com.openweb.owc.servlet.cacheMaxSize";
    public static final String CACHE_TTL_ATTRIBUTE = "com.openweb.owc.servlet.cacheTtl";
    public static final String CACHE_OBJECT_MAX_SIZE_ATTRIBUTE = "com.openweb.owc.servlet.cacheObjectMaxSize";
    public static final String CACHING_ALLOWED_INIT_PARAM = "cachingAllowed";
    public static final String CACHE_MAX_SIZE_INIT_PARAM = "cacheMaxSize";
    public static final String CACHE_TTL_INIT_PARAM = "cacheTtl";
    public static final String CACHE_OBJECT_MAX_SIZE_INIT_PARAM = "cacheObjectMaxSize";

    /** 默认缓存开启；10 MiB 上限；TTL 5 s；单对象 ≤512 KiB（且 ≤ maxSize/20）。 */
    private static final boolean DEFAULT_CACHING_ALLOWED = true;
    private static final long DEFAULT_CACHE_MAX_SIZE_KB = 10240L;
    private static final long DEFAULT_CACHE_TTL_MS = 5000L;
    private static final long DEFAULT_CACHE_OBJECT_MAX_SIZE_KB = 512L;

    // ---- R8 B1 性能：逐目录「真实条目名索引」缓存（短 TTL + 目录 mtime 校验 + 有界容量） ----
    /** ServletContext 属性 / init-param：真实条目名索引缓存 TTL（毫秒；0 → 不跨请求缓存，仅同请求 memo）。 */
    public static final String CASE_CACHE_TTL_ATTRIBUTE = "com.openweb.owc.servlet.caseCacheTtlMs";
    public static final String CASE_CACHE_TTL_INIT_PARAM = "caseCacheTtlMs";
    /** 默认 1000 ms（保守）；目录项增/删/改名会先由目录 mtime 变化触发立即失效，TTL 只是额外上限。 */
    private static final long DEFAULT_CASE_CACHE_TTL_MS = 1000L;
    /**
     * 有界（R9-PERF-01 调整）：最多缓存 256 个目录 / 131072 个条目名（原 65536）。
     *
     * <p>65536 项目录本身 + 祖先/兄弟目录至少占 1 个名字：旧预算 65536 下「祖先 + 大目录」必超限，
     * 导致大目录与祖先互相 LRU 逐出（每请求重列 + 重建 ~12MB map）。新预算 131072 可同时容纳
     * 65536 项大目录与最多 65536 个祖先/兄弟名字；最坏 131072 名 ≈ 24MB/实例（实测 ~189B/名）。
     * 条目数超过 maxNames/2 的「大目录」由 {@link CaseIndexCache} 的「大目录保护 + 祖先 pinned」策略
     * 避免与祖先/小目录互相逐出 thrash。</p>
     */
    private static final int CASE_CACHE_MAX_DIRS = 256;
    private static final long CASE_CACHE_MAX_NAMES = 131_072L;

    // ---- sendfile（2026-12-25；OWC-DESIGN-011 §5）：ServletContext 属性（优先）/ init-param 名与默认值 ----
    public static final String USE_SENDFILE_ATTRIBUTE = "com.openweb.owc.servlet.useSendfile";
    public static final String SENDFILE_SIZE_ATTRIBUTE = "com.openweb.owc.servlet.sendfileSize";
    public static final String USE_SENDFILE_INIT_PARAM = "useSendfile";
    public static final String SENDFILE_SIZE_INIT_PARAM = "sendfileSize";
    /** sendfile 默认开启；阈值默认 48 KiB（与 Tomcat sendfileSize 同量级）。 */
    private static final boolean DEFAULT_USE_SENDFILE = true;
    private static final long DEFAULT_SENDFILE_SIZE_KB = 48L;

    private static final DateTimeFormatter LISTING_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC);
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private static final List<String> DEFAULT_WELCOME_FILES = List.of("index.html", "index.htm", "index.jsp");

    private static final Map<String, String> MIME = Map.ofEntries(
            Map.entry("html", "text/html"), Map.entry("htm", "text/html"), Map.entry("shtml", "text/html"),
            Map.entry("css", "text/css"), Map.entry("js", "application/javascript"),
            Map.entry("mjs", "application/javascript"), Map.entry("json", "application/json"),
            Map.entry("map", "application/json"), Map.entry("txt", "text/plain"),
            Map.entry("text", "text/plain"), Map.entry("log", "text/plain"), Map.entry("md", "text/plain"),
            Map.entry("csv", "text/csv"), Map.entry("xml", "application/xml"), Map.entry("xsl", "application/xml"),
            Map.entry("xsd", "application/xml"), Map.entry("yaml", "text/plain"), Map.entry("yml", "text/plain"),
            Map.entry("properties", "text/plain"), Map.entry("ini", "text/plain"), Map.entry("conf", "text/plain"),
            Map.entry("svg", "image/svg+xml"), Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"),
            Map.entry("jpeg", "image/jpeg"), Map.entry("gif", "image/gif"), Map.entry("bmp", "image/bmp"),
            Map.entry("ico", "image/x-icon"), Map.entry("webp", "image/webp"), Map.entry("avif", "image/avif"),
            Map.entry("tif", "image/tiff"), Map.entry("tiff", "image/tiff"),
            Map.entry("woff", "font/woff"), Map.entry("woff2", "font/woff2"), Map.entry("ttf", "font/ttf"),
            Map.entry("otf", "font/otf"), Map.entry("eot", "application/vnd.ms-fontobject"),
            Map.entry("mp4", "video/mp4"), Map.entry("webm", "video/webm"), Map.entry("ogv", "video/ogg"),
            Map.entry("mp3", "audio/mpeg"), Map.entry("wav", "audio/wav"), Map.entry("ogg", "audio/ogg"),
            Map.entry("m4a", "audio/mp4"), Map.entry("flac", "audio/flac"),
            Map.entry("pdf", "application/pdf"), Map.entry("zip", "application/zip"),
            Map.entry("gz", "application/gzip"), Map.entry("tar", "application/x-tar"),
            Map.entry("7z", "application/x-7z-compressed"), Map.entry("rar", "application/vnd.rar"),
            Map.entry("doc", "application/msword"), Map.entry("docx",
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            Map.entry("xls", "application/vnd.ms-excel"), Map.entry("xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
            Map.entry("ppt", "application/vnd.ms-powerpoint"), Map.entry("pptx",
                    "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
            Map.entry("wasm", "application/wasm"));

    private final Path configuredDocBase;

    /** 静态资源内存缓存（init() 中按配置创建；null → 不缓存）。 */
    private StaticResourceCache resourceCache;

    /** R8 B1：matchesExactCase 的逐目录真实条目名索引缓存（init() 中按配置重建；默认保守开启）。 */
    private CaseIndexCache caseIndexCache = new CaseIndexCache(
            DEFAULT_CASE_CACHE_TTL_MS, CASE_CACHE_MAX_DIRS, CASE_CACHE_MAX_NAMES);

    /**
     * 已初始化的静态缓存实例（2026-12-26 第四轮；供 owc-monitor 只读统计）。DefaultServlet init 注册 / destroy 注销；
     * 键为 servlet 实例（identity）；测试/多 Context 各自独立累计，聚合口径为全部在役缓存之和。
     */
    private static final ConcurrentHashMap<DefaultServlet, StaticResourceCache> STATIC_CACHES = new ConcurrentHashMap<>();

    /** 静态缓存统计快照（不可变；2026-12-26 第四轮；owc-monitor gauge 读取）。 */
    public record StaticCacheStats(long lookups, long hits, long sizeBytes, long evictions, int instances) {
    }

    /** 聚合全部在役静态资源缓存的统计（无缓存 → 全 0；2026-12-26 第四轮）。 */
    public static StaticCacheStats staticCacheStats() {
        long lookups = 0;
        long hits = 0;
        long sizeBytes = 0;
        long evictions = 0;
        for (StaticResourceCache cache : STATIC_CACHES.values()) {
            lookups += cache.lookupCount();
            hits += cache.hitCount();
            sizeBytes += cache.sizeBytes();
            evictions += cache.evictionCount();
        }
        return new StaticCacheStats(lookups, hits, sizeBytes, evictions, STATIC_CACHES.size());
    }

    /** R8 B1：逐目录真实条目名索引的聚合统计（不可变；测试/运维读取）。 */
    public record StaticCaseIndexStats(long lookups, long hits, long directoryListings, int directories, long names) {
    }

    private static final ConcurrentHashMap<DefaultServlet, CaseIndexCache> CASE_INDEXES = new ConcurrentHashMap<>();

    /** 聚合全部在役 DefaultServlet 的真实条目名索引统计（无实例 → 全 0）。 */
    public static StaticCaseIndexStats staticCaseIndexStats() {
        long lookups = 0;
        long hits = 0;
        long listings = 0;
        long names = 0;
        int dirs = 0;
        for (CaseIndexCache c : CASE_INDEXES.values()) {
            lookups += c.lookups.get();
            hits += c.hits.get();
            listings += c.directoryListings.get();
            names += c.nameCount.get();
            dirs += c.directories.size();
        }
        return new StaticCaseIndexStats(lookups, hits, listings, dirs, names);
    }

    /** sendfile（init() 中按配置设置）：开关 + 阈值（字节；≤0 → 禁用）。 */
    private boolean sendfileEnabled = DEFAULT_USE_SENDFILE;
    private long sendfileSizeBytes = DEFAULT_SENDFILE_SIZE_KB * 1024L;
    /** 多段 Range 总字节上限（init() 中按配置设置；默认 8 MiB）。 */
    private long multirangeMaxBytes = DEFAULT_MULTIRANGE_MAX_BYTES;

    /** 无参构造（供 web.xml/反射式注册）：docBase 取 {@code ServletContext.getRealPath("/")}。 */
    public DefaultServlet() {
        this.configuredDocBase = null;
    }

    /** 部署器注册用：显式传入 webapp docBase（展开目录）。 */
    public DefaultServlet(Path docBase) {
        this.configuredDocBase = docBase == null ? null : docBase.toAbsolutePath().normalize();
    }

    @Override
    public void init() throws ServletException {
        super.init();
        this.resourceCache = createResourceCache();
        long caseTtlMs = parseCacheLong(readCacheConfig(CASE_CACHE_TTL_ATTRIBUTE, CASE_CACHE_TTL_INIT_PARAM),
                DEFAULT_CASE_CACHE_TTL_MS);
        this.caseIndexCache = new CaseIndexCache(caseTtlMs, CASE_CACHE_MAX_DIRS, CASE_CACHE_MAX_NAMES);
        this.sendfileEnabled = parseCacheBool(readCacheConfig(USE_SENDFILE_ATTRIBUTE, USE_SENDFILE_INIT_PARAM),
                DEFAULT_USE_SENDFILE);
        long sendfileKb = parseCacheLong(readCacheConfig(SENDFILE_SIZE_ATTRIBUTE, SENDFILE_SIZE_INIT_PARAM),
                DEFAULT_SENDFILE_SIZE_KB);
        this.sendfileSizeBytes = Math.max(0L, sendfileKb) * 1024L;
        String multirangeCfg = readCacheConfig(MULTIRANGE_MAX_BYTES_ATTRIBUTE, MULTIRANGE_MAX_BYTES_INIT_PARAM);
        if (multirangeCfg == null || multirangeCfg.isBlank()) {
            // R7-SERVLET-07：兼容文档拼写 multiRangeMaxBytes（属性与 init-param 双名）。
            multirangeCfg = readCacheConfig(MULTIRANGE_MAX_BYTES_ATTRIBUTE_ALIAS, MULTIRANGE_MAX_BYTES_INIT_PARAM_ALIAS);
        }
        long mrBytes = parseCacheLong(multirangeCfg, DEFAULT_MULTIRANGE_MAX_BYTES);
        this.multirangeMaxBytes = mrBytes > 0 ? mrBytes : DEFAULT_MULTIRANGE_MAX_BYTES;
        if (this.resourceCache != null) {
            STATIC_CACHES.put(this, this.resourceCache);
        }
        CASE_INDEXES.put(this, this.caseIndexCache);
    }

    @Override
    public void destroy() {
        // 2026-12-26 第四轮：注销静态缓存统计（避免卸载后残留引用/重复计数）
        STATIC_CACHES.remove(this);
        CASE_INDEXES.remove(this);
        super.destroy();
    }

    @Override
    protected void service(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        String method = req.getMethod();
        if ("GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method)) {
            super.service(req, resp);
            return;
        }
        resp.setHeader("Allow", "GET, HEAD, OPTIONS");
        resp.sendError(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        serve(req, resp, false);
    }

    @Override
    protected void doHead(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        serve(req, resp, true);
    }

    // ------------------------------------------------------------------

    private Path docBase() {
        if (configuredDocBase != null) {
            return configuredDocBase;
        }
        String real = null;
        try {
            real = getServletContext() == null ? null : getServletContext().getRealPath("/");
        } catch (RuntimeException ignored) {
            // fall through
        }
        if (real == null) {
            return null;
        }
        try {
            return Path.of(real).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String requestPath(HttpServletRequest req) {
        String sp = req.getServletPath();
        String pi = req.getPathInfo();
        String path = (sp == null ? "" : sp) + (pi == null ? "" : pi);
        if (path.isEmpty()) {
            path = "/";
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        return path;
    }

    private void serve(HttpServletRequest req, HttpServletResponse resp, boolean headOnly) throws IOException {
        Path docBase = docBase();
        if (docBase == null) {
            resp.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        String path = requestPath(req);
        if (isForbiddenPath(path)) {
            resp.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        StaticResourceCache cache = this.resourceCache;
        StaticResourceCache.Entry cached = cache == null ? null : cache.get(path);

        Path file;
        long lastModified;
        long length;
        StaticResourceCache.Precompressed pre;
        byte[] content;

        if (cached != null) {
            // 命中：直接使用缓存（不再 toRealPath / stat / 读盘）
            file = cached.realFile;
            lastModified = cached.lastModified;
            length = cached.length;
            pre = cached.precompressed;
            content = cached.content;
        } else {
            Path resolved = resolveUnder(docBase, path);
            if (resolved == null) {
                resp.sendError(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            // R8 B1 性能：同一请求内 memoize 已解析目录的真实条目名（welcome 二次校验不再重复 Files.list）。
            Map<Path, Map<String, String>> caseMemo = new HashMap<>();
            // 2026-12-26 R6 B1（Blocker）：macOS/Windows 默认大小写不敏感文件系统（APFS/NTFS）上，
            // docBase.resolve(rel) 会把 /Admin/secret.txt 解析到 /admin/secret.txt，而 URL 安全约束
            // （SecurityConstraint / Mapper）按规范保持大小写敏感 → 受约束静态目录可被大小写变体匿名读取。
            // 这里逐段校验真实目录条目名称与请求路径完全一致（不一致 → 404）；不修改约束/映射的大小写语义。
            // R7/R8 B1：返回按真实目录项解析出的路径（NFC 归一化匹配 + 大小写敏感），
            // 后续 isDirectory/RegularFile/toRealPath 必须使用真实条目名；否则 Linux（大小写敏感、
            // 不归一化文件系统）上 NFC 请求 NFD 存储文件会在 Files.isRegularFile 处误判 404。
            resolved = resolveExactCase(docBase, path, caseMemo);
            if (resolved == null) {
                resp.sendError(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            boolean dir = Files.isDirectory(resolved);
            if (dir) {
                // 目录请求：无尾斜杠 → 302 到带斜杠（让相对链接正确）
                if (!path.endsWith("/")) {
                    String location = encodeLocation(req.getContextPath() + path + "/");
                    String query = req.getQueryString();
                    if (query != null && !query.isEmpty()) {
                        location = location + "?" + query;
                    }
                    resp.setStatus(HttpServletResponse.SC_MOVED_TEMPORARILY);
                    resp.setHeader("Location", location);
                    resp.setContentLength(0);
                    return;
                }
                // 带斜杠的目录：按 welcome-file 列表找可服务文件（index.html/index.htm/index.jsp 为容器默认）。
                Path welcomeFile = findWelcome(docBase, path, caseMemo);
                if (welcomeFile == null) {
                    if (directoryListingEnabled()) {
                        serveDirectoryListing(req, resp, docBase, resolved, path, headOnly);
                        return;
                    }
                    resp.sendError(HttpServletResponse.SC_NOT_FOUND);
                    return;
                }
                resolved = welcomeFile;
            }
            if (!Files.isRegularFile(resolved)) {
                resp.sendError(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            String lowerResolved = resolved.getFileName().toString().toLowerCase(Locale.ROOT);
            if (isJspSourceName(lowerResolved)) {
                // 不通过默认 Servlet 泄漏 JSP/标签源文件（*.jsp 正常由 JspServlet 映射先接走）
                resp.sendError(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            // 符号链接逃逸：真实路径必须仍在 docBase 内
            Path realBase;
            try {
                Path realFile = resolved.toRealPath();
                realBase = docBase.toRealPath();
                if (!realFile.startsWith(realBase)) {
                    resp.sendError(HttpServletResponse.SC_NOT_FOUND);
                    return;
                }
                // 2026-12-26 R6 S-17：docBase 内的符号链接别名（如 alias.txt -> secret.jsp）在 toRealPath 后
                // 才暴露真实文件名/路径 → 按真实相对路径再拦截 JSP 源与 WEB-INF/META-INF（不能只看请求路径名）。
                if (isForbiddenRealTarget(realBase, realFile)) {
                    resp.sendError(HttpServletResponse.SC_NOT_FOUND);
                    return;
                }
                resolved = realFile;
            } catch (IOException e) {
                resp.sendError(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            try {
                lastModified = Files.getLastModifiedTime(resolved).toMillis();
                length = Files.size(resolved);
            } catch (IOException e) {
                resp.sendError(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            String lowerFinal = resolved.getFileName().toString().toLowerCase(Locale.ROOT);
            pre = lowerFinal.endsWith(".gz") ? null : findPrecompressed(resolved, lastModified, realBase);
            content = null;
            if (cache != null && cache.enabled() && length > 0 && length <= cache.objectMaxSizeBytes()) {
                try {
                    content = Files.readAllBytes(resolved);
                } catch (IOException ignored) {
                    content = null; // 读失败 → 后续按原流式路径尝试
                }
            }
            if (cache != null && cache.enabled()) {
                cache.put(path, new StaticResourceCache.Entry(resolved, length, lastModified, pre, content));
            }
            file = resolved;
        }

        // 缓存字节必须与声明的文件长度一致：stat 与 readAllBytes 之间文件被并发修改时，
        // content.length 可能与 length 不符 → 丢弃缓存字节，回退文件流式路径，避免按错误的长度切片。
        if (content != null && content.length != length) {
            content = null;
        }

        String lowerName = file.getFileName().toString().toLowerCase(Locale.ROOT);
        String mime = mimeType(lowerName);
        // R9-CONT-02：静态 error-page 派发（ERROR / jakarta.servlet.error.status_code）必须返回完整错误页：
        // 忽略 Range（含 If-Range / 多段 / 416）——否则错误页被切成 206 片段或变成 416，违背错误派发语义。
        // 普通静态请求的 Range 语义不变。
        String rangeHeader = isErrorDispatch(req) ? null : req.getHeader("Range");

        // 内容协商（2026-12-25 增强 + precompressed 追加）：
        //  1) 有预压缩变体（<file>.gz，mtime 不早于原文件）且接受 gzip → 直接发 .gz（content-encoding: gzip）；
        //  2) 否则，可压缩类型 + 1 KiB–8 MiB + 接受 gzip → 动态 gzip；
        //  3) Range 请求 / 响应被应用 Filter 包装（典型：应用自带 GZipFilter → HttpServletResponseWrapper）→ 一律 identity，
        //     后者让应用自行压缩，避免默认 Servlet 与应用 Filter 双重 gzip。
        boolean wrapped = isApplicationWrapped(resp);
        boolean gzipAccepted = acceptsGzip(req.getHeader("Accept-Encoding"));
        boolean rangeFree = rangeHeader == null && !wrapped;
        boolean compressible = isCompressible(mime);
        boolean dynamicGzipEligible = compressible && length >= GZIP_MIN_BYTES && length <= GZIP_MAX_BYTES;
        boolean encodeGzip = rangeFree && gzipAccepted && (pre != null || dynamicGzipEligible);
        boolean usePrecompressed = encodeGzip && pre != null;
        boolean useGzip = encodeGzip && !usePrecompressed;

        String etag = usePrecompressed
                ? "\"" + pre.length() + "-" + pre.lastModified() + "-gzip\""
                : (useGzip ? "\"" + length + "-" + lastModified + "-gzip\"" : "\"" + length + "-" + lastModified + "\"");

        resp.setHeader("ETag", etag);
        resp.setHeader("Last-Modified", HTTP_DATE_OUTPUT.format(Instant.ofEpochMilli(lastModified))); // 2026-12-26 R6 H5：IMF-fixdate
        if (!useGzip && !usePrecompressed) {
            resp.setHeader("Accept-Ranges", "bytes");
        }
        String cacheControl = cacheControlValue();
        if (cacheControl != null) {
            resp.setHeader("Cache-Control", cacheControl);
        }
        if (compressible || pre != null) {
            resp.setHeader("Vary", "Accept-Encoding");
        }

        // 条件请求（RFC 7232 优先级：If-Match → If-Unmodified-Since → If-None-Match → If-Modified-Since）
        // R8-CONT-03：静态 error-page 派发（ERROR 或存在 jakarta.servlet.error.status_code）不得因条件请求头
        // 被改成 304/412——错误页必须保留容器状态（500/404）并返回完整页面。普通静态请求语义不变。
        if (!isErrorDispatch(req)) {
            String ifMatch = req.getHeader("If-Match");
            if (ifMatch != null) {
                if (!etagStrongMatches(ifMatch, etag)) {
                    resp.setStatus(HttpServletResponse.SC_PRECONDITION_FAILED);
                    return;
                }
            } else {
                Long ius = parseHttpDate(req.getHeader("If-Unmodified-Since"));
                if (ius != null && lastModified / 1000L > ius / 1000L) {
                    resp.setStatus(HttpServletResponse.SC_PRECONDITION_FAILED);
                    return;
                }
            }
            String ifNoneMatch = req.getHeader("If-None-Match");
            if (ifNoneMatch != null && etagMatches(ifNoneMatch, etag)) {
                resp.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
                return;
            }
            if (ifNoneMatch == null) {
                Long ims = parseHttpDate(req.getHeader("If-Modified-Since"));
                if (ims != null && lastModified / 1000L <= ims / 1000L) {
                    resp.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
                    return;
                }
            }
        }

        // 预压缩 .gz 变体（直接发 .gz 字节；Content-Type 仍为原文件 MIME）
        if (usePrecompressed) {
            resp.setContentType(mime);
            resp.setHeader("Content-Encoding", "gzip");
            resp.setContentLengthLong(pre.length());
            setOkUnlessErrorDispatch(req, resp);
            if (headOnly) {
                return;
            }
            OutputStream pout = ResponseImpl.containerOutputStream(resp);
            copyFileRange(pre.file(), 0, pre.length(), pout);
            pout.flush();
            return;
        }

        // 动态 gzip 完整表示（Range 请求始终按 identity 处理，保持字节区间语义简单）
        if (useGzip) {
            byte[] compressed = content != null ? gzipBytes(content) : gzipBytes(file);
            resp.setContentType(mime);
            resp.setHeader("Content-Encoding", "gzip");
            resp.setContentLengthLong(compressed.length);
            setOkUnlessErrorDispatch(req, resp);
            if (headOnly) {
                return;
            }
            OutputStream gzOut = ResponseImpl.containerOutputStream(resp);
            gzOut.write(compressed);
            gzOut.flush();
            return;
        }

        // Range（RFC 7233）：单段 → 206；多段 → multipart/byteranges；无可满足 → 416；非法/超限 → 忽略（200 整文件）
        if (rangeHeader != null) {
            String ifRange = req.getHeader("If-Range");
            if (ifRange != null && !ifRangeMatches(ifRange, etag, lastModified)) {
                rangeHeader = null; // If-Range 不匹配 → 忽略 Range，返回整文件
            }
        }
        List<long[]> ranges = null;
        if (rangeHeader != null && length > 0 && rangeHeader.regionMatches(true, 0, "bytes=", 0, 6)) {
            ranges = parseRanges(rangeHeader.substring(6).trim(), length, multirangeMaxBytes);
        }
        if (ranges != null && ranges.isEmpty()) {
            resp.setHeader("Content-Range", "bytes */" + length);
            resp.sendError(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
            return;
        }
        if (ranges != null && ranges.size() > 1) {
            serveMultipartRanges(resp, file, mime, length, ranges, headOnly, content);
            return;
        }

        long start = 0;
        long end = length - 1;
        boolean partial = false;
        if (ranges != null) {
            start = ranges.get(0)[0];
            end = ranges.get(0)[1];
            partial = true;
        }

        resp.setContentType(mime);
        long contentLength = end - start + 1;
        resp.setContentLengthLong(contentLength);
        if (partial) {
            resp.setStatus(HttpServletResponse.SC_PARTIAL_CONTENT);
            resp.setHeader("Content-Range", "bytes " + start + "-" + end + "/" + length);
        } else {
            // R7-CONT-02：ERROR 派发（静态 error-page）时保留容器设定的 500/404 等状态，不得被 200 覆盖。
            setOkUnlessErrorDispatch(req, resp);
        }
        if (headOnly) {
            return;
        }
        // sendfile（2026-12-25；OWC-DESIGN-011 §5；R7 S-05 2026-12-26 扩展 TLS HTTP/1.1）：identity 大文件 → 不写体，
        // 交连接器写「文件体」。条件：非 HEAD、未被应用 Filter 包装、长度 ≥ sendfileSize、identity（gzip/预压缩已提前返回）。
        // HTTP/1.x 明文：连接器 FileChannel.transferTo 零拷贝；HTTP/1.x TLS：连接器固定 64 KiB 分块读 + SSLEngine
        // 流式写出（不再整文件读入 ResponseImpl 堆缓冲 → 单请求 OOM）；HTTP/2 明文/TLS：Http2Handler 按流控分块读文件。
        ResponseImpl rawResponse = responseImpl(resp);
        // 打包 WAR（zipfs）中的资源不支持 FileChannel 零拷贝（Path.toFile() 不可用）→ 不走 sendfile，回退流式写出。
        if (rawResponse != null && file.getFileSystem() == FileSystems.getDefault()
                && sendfileEligible(req, length)) {
            rawResponse.setFileBody(file, start, contentLength);
            return;
        }
        OutputStream os = ResponseImpl.containerOutputStream(resp);
        if (content != null) {
            writeCachedRange(content, start, contentLength, os);
        } else {
            copyFileRange(file, start, contentLength, os);
        }
        os.flush();
    }

    // ------------------------------------------------------------------
    // sendfile（2026-12-25；OWC-DESIGN-011 §5）

    /**
     * 是否走「文件体」：非 HEAD + 未被 Filter 包装 + 长度 ≥ 阈值。
     * （gzip / precompressed 分支在调用前已 return；多段 Range 在调用前已走 multipart 分支。）
     *
     * <p>HTTP/1.x（R7 S-05）：明文 → 连接器 {@code FileChannel.transferTo} 零拷贝；TLS → 连接器固定 64 KiB
     * 分块读文件经 SSLEngine 流式写出（TLS 下 sendfile 不可用，旧实现回退为整文件入堆 byte[] → OOM）。
     * HTTP/2（2026-12-26）：明文 h2c 与 TLS h2 均保留文件体，由 {@code Http2Handler} 按流控窗口分块读文件
     * 发 DATA 帧（不再把整个文件读入内存）；TLS 下经升级写队列加密写出。</p>
     */
    private boolean sendfileEligible(HttpServletRequest req, long length) {
        if (!sendfileEnabled || sendfileSizeBytes <= 0) {
            return false;
        }
        // 阈值按「资源文件长度」判定（与 Tomcat sendfileSize 同义）；Range 只改变 offset/length，不改变阈值
        if (length <= 0 || length < sendfileSizeBytes) {
            return false;
        }
        String protocol = req.getProtocol();
        if (protocol == null) {
            return false;
        }
        if (protocol.startsWith("HTTP/1.")) {
            // R7 S-05：TLS HTTP/1.1 也保留文件体（连接器分块流式写出），不再走整文件入堆的 byte[] 回退。
            return true;
        }
        return protocol.equals("HTTP/2.0");
    }

    /** 取容器内部 ResponseImpl（仅当响应未被应用 Filter 包装）；被包装 → null（回退字节体）。 */
    private static ResponseImpl responseImpl(HttpServletResponse resp) {
        if (resp instanceof ResponseImpl r) {
            return r;
        }
        if (resp instanceof ResponseFacade f && f.getResponse() instanceof ResponseImpl r) {
            return r;
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 2026-12-25 增强：多段 Range / 条件请求补齐 / 动态 gzip 协商 / Cache-Control

    /** 多段 Range → {@code 206 multipart/byteranges}（每段带 Content-Type + Content-Range；HEAD 只回头）。 */
    private void serveMultipartRanges(HttpServletResponse resp, Path file, String mime, long length,
            List<long[]> ranges, boolean headOnly, byte[] content) throws IOException {
        String boundary = "owc_" + Long.toHexString(System.nanoTime())
                + Long.toHexString(ThreadLocalRandom.current().nextLong());
        byte[] closing = ("--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);
        List<byte[]> headers = new ArrayList<>(ranges.size());
        long total = closing.length;
        for (long[] r : ranges) {
            byte[] h = ("--" + boundary + "\r\nContent-Type: " + mime + "\r\nContent-Range: bytes "
                    + r[0] + "-" + r[1] + "/" + length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
            headers.add(h);
            total += h.length + (r[1] - r[0] + 1) + 2; // 每段数据后跟 CRLF
        }
        resp.setStatus(HttpServletResponse.SC_PARTIAL_CONTENT);
        resp.setHeader("Content-Type", "multipart/byteranges; boundary=" + boundary);
        resp.setContentLengthLong(total);
        if (headOnly) {
            return;
        }
        OutputStream os = ResponseImpl.containerOutputStream(resp);
        byte[] crlf = {'\r', '\n'};
        if (content == null && file.getFileSystem() != FileSystems.getDefault()) {
            // zipfs（打包 WAR）不支持 RandomAccessFile：多段 Range 一次读入内存（与缓存命中路径一致）。
            content = Files.readAllBytes(file);
        }
        try (RandomAccessFile raf = content == null ? new RandomAccessFile(file.toFile(), "r") : null) {
            for (int i = 0; i < ranges.size(); i++) {
                long[] r = ranges.get(i);
                long partLength = r[1] - r[0] + 1;
                os.write(headers.get(i));
                if (content != null) {
                    writeCachedRange(content, r[0], partLength, os);
                } else {
                    copyRange(raf, os, r[0], partLength);
                }
                os.write(crlf);
            }
            os.write(closing);
        }
        os.flush();
    }

    /** 从已 seek 位置起，把 [start, start+count) 的字节流式写往 os（64 KiB 分块）。 */
    private static void copyRange(RandomAccessFile raf, OutputStream os, long start, long count) throws IOException {
        raf.seek(start);
        byte[] buf = new byte[STREAM_CHUNK];
        long remaining = count;
        while (remaining > 0) {
            int want = (int) Math.min(buf.length, remaining);
            int n = raf.read(buf, 0, want);
            if (n < 0) {
                break;
            }
            os.write(buf, 0, n);
            remaining -= n;
        }
    }

    /**
     * 将 file 的 [start, start+count) 区间写入 os：普通文件系统走 RandomAccessFile（保留原 seek 路径），
     * zipfs（unpackWars=false 的打包 WAR）不支持 toFile() → 回退 Files.newInputStream 流式跳过+拷贝。
     */
    private static void copyFileRange(Path file, long start, long count, OutputStream os) throws IOException {
        if (file.getFileSystem() == FileSystems.getDefault()) {
            try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
                copyRange(raf, os, start, count);
            }
            return;
        }
        try (InputStream in = Files.newInputStream(file)) {
            long toSkip = start;
            byte[] skipBuf = null;
            while (toSkip > 0) {
                if (skipBuf == null) {
                    skipBuf = new byte[STREAM_CHUNK];
                }
                int n = in.read(skipBuf, 0, (int) Math.min(skipBuf.length, toSkip));
                if (n < 0) {
                    throw new IOException("Unexpected EOF while skipping to offset " + start + " in " + file);
                }
                toSkip -= n;
            }
            byte[] buf = new byte[STREAM_CHUNK];
            long remaining = count;
            while (remaining > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (n < 0) {
                    throw new IOException("Unexpected EOF while reading " + count + " bytes at offset " + start
                            + " in " + file);
                }
                os.write(buf, 0, n);
                remaining -= n;
            }
        }
    }

    /**
     * 把已缓存字节数组的 {@code [start, start + count)} 区间写入 {@code os}。
     *
     * <p>安全约束：{@code start}/{@code count} 来自请求 {@code Range}（外部可控），不得直接窄化
     * {@code (int)} 后传给 {@code OutputStream.write(byte[], int, int)}（大值会截断成错误的偏移/长度）。
     * 因此先相对 {@code content.length} 做严格边界校验：通过后 {@code 0 <= start <= content.length}
     * 且 {@code 0 <= count <= content.length - start}，二者必然落在 {@code int} 范围内，
     * 再用 {@link Math#toIntExact(long)} 精确窄化（越界即抛异常，不静默截断）；校验失败同样抛出
     * {@link IOException}，不会写出部分数据或触发数组越界。</p>
     */
    private static void writeCachedRange(byte[] content, long start, long count, OutputStream os) throws IOException {
        if (start < 0 || count < 0 || start > (long) content.length - count) {
            throw new IOException("Cached content range out of bounds: start=" + start + ", count=" + count
                    + ", content.length=" + content.length);
        }
        os.write(content, Math.toIntExact(start), Math.toIntExact(count));
    }

    /** 动态 gzip（整文件入内存；调用方已限制 ≤8 MiB）。 */
    private static byte[] gzipBytes(Path file) throws IOException {
        byte[] raw = Files.readAllBytes(file);
        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(64, raw.length / 2));
        try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
            gz.write(raw);
        }
        return bos.toByteArray();
    }

    /** 动态 gzip（内存字节，2026-12-25 缓存内容复用；产物与按文件压缩一致）。 */
    private static byte[] gzipBytes(byte[] raw) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(64, raw.length / 2));
        try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
            gz.write(raw);
        }
        return bos.toByteArray();
    }

    // ------------------------------------------------------------------
    // 静态资源内存缓存配置（OWC-DESIGN-011）：ServletContext 属性优先 → init-param → 默认值

    /** 读取缓存配置：ServletContext 属性（优先）→ servlet init-param → null（用默认值）。 */
    private String readCacheConfig(String attribute, String initParam) {
        try {
            ServletContext sc = getServletContext();
            Object v = sc == null ? null : sc.getAttribute(attribute);
            if (v != null) {
                return String.valueOf(v);
            }
        } catch (RuntimeException ignored) {
            // fall through
        }
        try {
            ServletConfig cfg = getServletConfig();
            return cfg == null ? null : cfg.getInitParameter(initParam);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static long parseCacheLong(String raw, long def) {
        if (raw == null || raw.isBlank()) {
            return def;
        }
        try {
            long v = Long.parseLong(raw.trim());
            return v >= 0 ? v : def;
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static boolean parseCacheBool(String raw, boolean def) {
        if (raw == null) {
            return def;
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.equals("true") || s.equals("1") || s.equals("yes") || s.equals("on")) {
            return true;
        }
        if (s.equals("false") || s.equals("0") || s.equals("no") || s.equals("off")) {
            return false;
        }
        return def;
    }

    /** 由配置创建缓存：enabled 默认 true；maxSize 10240 KiB；TTL 5000 ms；objectMaxSize 512 KiB（≤ maxSize/20）。 */
    private StaticResourceCache createResourceCache() {
        boolean allowed = parseCacheBool(readCacheConfig(CACHING_ALLOWED_ATTRIBUTE, CACHING_ALLOWED_INIT_PARAM),
                DEFAULT_CACHING_ALLOWED);
        long maxKb = parseCacheLong(readCacheConfig(CACHE_MAX_SIZE_ATTRIBUTE, CACHE_MAX_SIZE_INIT_PARAM),
                DEFAULT_CACHE_MAX_SIZE_KB);
        long ttlMs = parseCacheLong(readCacheConfig(CACHE_TTL_ATTRIBUTE, CACHE_TTL_INIT_PARAM),
                DEFAULT_CACHE_TTL_MS);
        long objectKb = parseCacheLong(
                readCacheConfig(CACHE_OBJECT_MAX_SIZE_ATTRIBUTE, CACHE_OBJECT_MAX_SIZE_INIT_PARAM),
                DEFAULT_CACHE_OBJECT_MAX_SIZE_KB);
        long maxBytes = Math.max(0L, maxKb) * 1024L;
        long objectBytes = Math.max(0L, Math.min(objectKb * 1024L, maxBytes / 20));
        return new StaticResourceCache(allowed, maxBytes,
                (int) Math.min(objectBytes, Integer.MAX_VALUE), ttlMs);
    }

    /** Cache-Control 取值：ServletContext 属性可覆盖（空串 → 不发）；未设置 → 默认 1 小时。 */
    private String cacheControlValue() {
        try {
            ServletContext sc = getServletContext();
            Object v = sc == null ? null : sc.getAttribute(CACHE_CONTROL_ATTRIBUTE);
            if (v instanceof String s) {
                return s.trim().isEmpty() ? null : s.trim();
            }
        } catch (RuntimeException ignored) {
            // fall through to default
        }
        return DEFAULT_CACHE_CONTROL;
    }

    /**
     * 响应是否被应用 Filter 包装：OWC 自己的门面（{@link ResponseFacade} / {@link ResponseImpl}）不算；
     * 其余（如应用 GZipFilter 的 {@code HttpServletResponseWrapper}）视为应用自行掌控编码 → 跳过动态 gzip。
     */
    private static boolean isApplicationWrapped(HttpServletResponse resp) {
        return !(resp instanceof ResponseFacade) && !(resp instanceof ResponseImpl);
    }

    /**
     * 查找可用的预压缩变体：同目录 {@code <file>.gz} 存在、mtime 不早于原文件（陈旧则回退动态 gzip / identity）、
     * 真实路径仍在 docBase 内。
     */
    private static StaticResourceCache.Precompressed findPrecompressed(Path file, long origMtime, Path realBase) {
        try {
            Path gz = file.resolveSibling(file.getFileName().toString() + ".gz");
            if (!Files.isRegularFile(gz)) {
                return null;
            }
            long gzMtime = Files.getLastModifiedTime(gz).toMillis();
            if (gzMtime < origMtime) {
                return null; // 陈旧（原文件更新过）→ 忽略预压缩
            }
            Path realGz = gz.toRealPath();
            if (!realGz.startsWith(realBase)) {
                return null;
            }
            return new StaticResourceCache.Precompressed(realGz, Files.size(realGz), gzMtime);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** 目录列表开关：servlet init-param {@code listings} 优先；否则 ServletContext 属性；默认 false。 */
    private boolean directoryListingEnabled() {
        try {
            ServletConfig cfg = getServletConfig();
            String v = cfg == null ? null : cfg.getInitParameter(DIRECTORY_LISTING_INIT_PARAM);
            if (v != null) {
                return truthy(v);
            }
        } catch (RuntimeException ignored) {
            // fall through
        }
        try {
            ServletContext sc = getServletContext();
            Object v = sc == null ? null : sc.getAttribute(DIRECTORY_LISTING_ATTRIBUTE);
            if (v instanceof Boolean b) {
                return b;
            }
            if (v instanceof String s) {
                return truthy(s);
            }
        } catch (RuntimeException ignored) {
            // fall through
        }
        return false;
    }

    private static boolean truthy(String v) {
        String s = v.trim().toLowerCase(Locale.ROOT);
        return s.equals("true") || s.equals("1") || s.equals("yes") || s.equals("on");
    }

    /**
     * 目录列表（listings=true 时）：生成简洁 HTML 索引（目录优先、文件按名排序；`../` 父目录链接；
     * 文件名 HTML 转义 + URL 编码；隐藏点文件 / WEB-INF / META-INF / JSP 源；{@code Cache-Control: no-store}）。
     */
    private void serveDirectoryListing(HttpServletRequest req, HttpServletResponse resp, Path docBase, Path dir,
            String path, boolean headOnly) throws IOException {
        try {
            Path realDir = dir.toRealPath();
            Path realBase = docBase.toRealPath();
            if (!realDir.startsWith(realBase)) {
                resp.sendError(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            dir = realDir;
        } catch (IOException e) {
            resp.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        List<Path> children = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.forEach(children::add);
        }
        children.sort((a, b) -> {
            boolean da = Files.isDirectory(a);
            boolean db = Files.isDirectory(b);
            if (da != db) {
                return da ? -1 : 1;
            }
            return a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString());
        });

        String displayPath = req.getContextPath().isEmpty() ? path : req.getContextPath() + path;
        StringBuilder sb = new StringBuilder(4096);
        sb.append("<!doctype html>\n<html lang=\"zh-CN\">\n<head>\n<meta charset=\"utf-8\">\n")
                .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
                .append("<title>Index of ").append(htmlEscape(displayPath)).append("</title>\n")
                .append("<style>body{font:14px/1.6 -apple-system,BlinkMacSystemFont,'PingFang SC','Microsoft YaHei',sans-serif;margin:0;padding:32px;background:#f1f2ef;color:#14161a}")
                .append("main{max-width:960px;margin:0 auto}h1{font-size:20px;font-family:ui-monospace,Menlo,Consolas,monospace;font-weight:600;word-break:break-all}")
                .append("table{width:100%;border-collapse:collapse;background:#fff;border:1px solid #e0e1da;border-radius:10px;overflow:hidden}")
                .append("th,td{text-align:left;padding:8px 14px;border-bottom:1px solid #ecece6;font-size:13px}")
                .append("th{font-family:ui-monospace,Menlo,monospace;font-size:10px;letter-spacing:.08em;text-transform:uppercase;color:#747a86;background:#f8f8f6}")
                .append("td:last-child,th:last-child{text-align:right;white-space:nowrap}")
                .append("td:first-child{word-break:break-all}td:first-child a{color:#2b52d6;text-decoration:none}td:first-child a:hover{text-decoration:underline}")
                .append(".meta{color:#747a86;font-size:11.5px;margin-top:10px}</style>\n")
                .append("</head>\n<body>\n<main>\n<h1>Index of ").append(htmlEscape(displayPath)).append("</h1>\n")
                .append("<table>\n<thead><tr><th>Name</th><th>Last modified</th><th>Size</th></tr></thead>\n<tbody>\n");
        if (!"/".equals(path)) {
            sb.append("<tr><td><a href=\"../\">../</a></td><td></td><td>—</td></tr>\n");
        }
        for (Path child : children) {
            String name = child.getFileName().toString();
            String lower = name.toLowerCase(Locale.ROOT);
            if (isForbiddenPath("/" + name) || isJspSourceName(lower)) {
                continue; // 点文件 / WEB-INF / META-INF / JSP 源 不出现在列表中
            }
            boolean isDir;
            long mtime;
            long size = -1;
            try {
                isDir = Files.isDirectory(child);
                mtime = Files.getLastModifiedTime(child).toMillis();
                if (!isDir) {
                    size = Files.size(child);
                }
            } catch (IOException e) {
                continue;
            }
            String href = urlEncodeSegment(name) + (isDir ? "/" : "");
            sb.append("<tr><td><a href=\"").append(href).append("\">").append(htmlEscape(name)).append(isDir ? "/" : "")
                    .append("</a></td><td>").append(LISTING_TIME.format(Instant.ofEpochMilli(mtime))).append("</td><td>")
                    .append(isDir ? "—" : humanSize(size)).append("</td></tr>\n");
        }
        sb.append("</tbody>\n</table>\n<p class=\"meta\">OWC 默认静态资源 Servlet · 目录列表（listings）已启用 · 仅列出可下载的静态条目</p>\n")
                .append("</main>\n</body>\n</html>\n");

        byte[] body = sb.toString().getBytes(StandardCharsets.UTF_8);
        resp.setStatus(HttpServletResponse.SC_OK);
        resp.setContentType("text/html;charset=UTF-8");
        resp.setHeader("Cache-Control", "no-store");
        resp.setHeader("X-Content-Type-Options", "nosniff");
        resp.setContentLengthLong(body.length);
        if (headOnly) {
            return;
        }
        OutputStream os = ResponseImpl.containerOutputStream(resp);
        os.write(body);
        os.flush();
    }

    private static boolean isJspSourceName(String lowerName) {
        return lowerName.endsWith(".jsp") || lowerName.endsWith(".jspx") || lowerName.endsWith(".jspf")
                || lowerName.endsWith(".tag") || lowerName.endsWith(".tagx");
    }

    private static String htmlEscape(String s) {
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> b.append("&amp;");
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&#39;");
                default -> b.append(c);
            }
        }
        return b.toString();
    }

    /** URL 路径段编码：仅保留 unreserved（A-Z a-z 0-9 - _ . ~），其余按 UTF-8 百分号编码。 */
    private static String urlEncodeSegment(String name) {
        StringBuilder sb = new StringBuilder(name.length() + 16);
        for (byte b : name.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~') {
                sb.append((char) c);
            } else {
                sb.append('%').append(HEX[(c >> 4) & 0xf]).append(HEX[c & 0xf]);
            }
        }
        return sb.toString();
    }

    private static String humanSize(long size) {
        if (size < 1024) {
            return size + " B";
        }
        if (size < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f KB", size / 1024.0);
        }
        if (size < 1024L * 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f MB", size / (1024.0 * 1024));
        }
        return String.format(Locale.ROOT, "%.2f GB", size / (1024.0 * 1024 * 1024));
    }

    /** 可做 gzip 的内容类型：text/*、JS/JSON/XML、SVG、XHTML、RSS/Atom、manifest、wasm。 */
    private static boolean isCompressible(String mime) {
        if (mime == null) {
            return false;
        }
        int semi = mime.indexOf(';');
        String base = (semi >= 0 ? mime.substring(0, semi) : mime).trim().toLowerCase(Locale.ROOT);
        if (base.startsWith("text/")) {
            return true;
        }
        return switch (base) {
            case "application/javascript", "application/json", "application/xml", "application/xhtml+xml",
                    "image/svg+xml", "application/rss+xml", "application/atom+xml", "application/manifest+json",
                    "application/wasm" -> true;
            default -> false;
        };
    }

    /** 解析 Accept-Encoding：gzip / x-gzip / * 的 q 值（q=0 视为不接受；未列 gzip 且无 * → 不接受）。 */
    private static boolean acceptsGzip(String header) {
        if (header == null || header.isBlank()) {
            return false;
        }
        double explicit = -1;
        double star = -1;
        for (String raw : header.split(",")) {
            String[] seg = raw.trim().split(";");
            if (seg.length == 0) {
                continue;
            }
            String enc = seg[0].trim().toLowerCase(Locale.ROOT);
            if (enc.isEmpty()) {
                continue;
            }
            double q = 1.0;
            for (int i = 1; i < seg.length; i++) {
                String p = seg[i].trim();
                if (p.regionMatches(true, 0, "q=", 0, 2)) {
                    try {
                        q = Double.parseDouble(p.substring(2).trim());
                    } catch (NumberFormatException e) {
                        q = 0;
                    }
                }
            }
            if ("gzip".equals(enc) || "x-gzip".equals(enc)) {
                explicit = Math.max(explicit, q);
            } else if ("*".equals(enc)) {
                star = Math.max(star, q);
            }
        }
        return (explicit >= 0 ? explicit : star) > 0;
    }

    /**
     * 解析 Range 规格（已去掉 {@code bytes=} 前缀）。
     *
     * @return {@code null}：语法非法 / 段数超限 / 多段总字节超限 → 调用方忽略 Range 返回 200 整文件；
     *         空列表：没有任何可满足的段 → 416；否则为按起点升序、已合并重叠/相邻区间的闭区间 [start, end]。
     */
    private static List<long[]> parseRanges(String spec, long length, long maxTotalBytes) {
        if (spec == null || spec.isEmpty()) {
            return null;
        }
        String[] parts = spec.split(",", -1);
        if (parts.length > MAX_RANGES) {
            return null; // 段数过多（防放大 / DoS）→ 忽略 Range
        }
        List<long[]> out = new ArrayList<>();
        for (String raw : parts) {
            String part = raw.trim();
            if (part.isEmpty()) {
                continue; // 容忍尾随逗号 / 空段
            }
            int dash = part.indexOf('-');
            if (dash < 0) {
                return null;
            }
            String sPart = part.substring(0, dash).trim();
            String ePart = part.substring(dash + 1).trim();
            long start;
            long end;
            try {
                if (sPart.isEmpty()) {
                    if (ePart.isEmpty()) {
                        return null;
                    }
                    long suffix = Long.parseLong(ePart);
                    if (suffix <= 0) {
                        continue; // 不可满足
                    }
                    start = Math.max(0, length - suffix);
                    end = length - 1;
                } else {
                    start = Long.parseLong(sPart);
                    if (start < 0) {
                        return null;
                    }
                    if (ePart.isEmpty()) {
                        end = length - 1;
                    } else {
                        end = Long.parseLong(ePart);
                        if (end < start) {
                            continue; // 逆序 → 该段不可满足
                        }
                    }
                    if (start >= length) {
                        continue; // 不可满足
                    }
                    end = Math.min(end, length - 1);
                }
            } catch (NumberFormatException e) {
                return null; // 非法数字 → 忽略整个 Range
            }
            out.add(new long[]{start, end});
        }
        return mergeRanges(out, maxTotalBytes);
    }

    /**
     * 2026-12-26 R6 S-04：排序并合并重叠/相邻区间（{@code bytes=0-1,0-1} → 单区间 {@code 0-1}），
     * 再校验多段总字节上限（超过 → 返回 null 让调用方忽略 Range 回退 200 整文件，避免 16× 放大入堆）。
     * 合并后各区间互不相交且总长 ≤ 文件长度；只有 1 段时由调用方走单段 206 路径。
     */
    private static List<long[]> mergeRanges(List<long[]> parsed, long maxTotalBytes) {
        if (parsed.isEmpty()) {
            return parsed;
        }
        List<long[]> sorted = new ArrayList<>(parsed);
        sorted.sort((a, b) -> Long.compare(a[0], b[0]));
        List<long[]> merged = new ArrayList<>(sorted.size());
        long total = 0;
        for (long[] r : sorted) {
            long[] last = merged.isEmpty() ? null : merged.get(merged.size() - 1);
            if (last != null && r[0] <= last[1] + 1) {
                if (r[1] > last[1]) {
                    last[1] = r[1];
                }
            } else {
                merged.add(new long[]{r[0], r[1]});
            }
        }
        if (merged.size() > 1) {
            // 仅多段（multipart/byteranges）需要总字节上限：单段 206 可走 sendfile 零拷贝，无放大问题。
            for (long[] r : merged) {
                total += r[1] - r[0] + 1;
                if (total > maxTotalBytes) {
                    return null; // 多段总字节超限 → 忽略 Range（200 整文件；明文 h1 可走 sendfile，不额外占堆）
                }
            }
        }
        return merged;
    }

    /** If-Range：ETag → 强比较；否则按 HTTP 日期（lastModified ≤ date 时可用）。 */
    private static boolean ifRangeMatches(String ifRange, String etag, long lastModified) {
        String v = ifRange.trim();
        if (v.isEmpty()) {
            return false;
        }
        if (v.startsWith("\"") || v.startsWith("W/") || v.startsWith("w/")) {
            return etagStrongMatches(v, etag);
        }
        Long date = parseHttpDate(v);
        return date != null && lastModified / 1000L <= date / 1000L;
    }

    /** If-Match / If-Range 的强比较：{@code W/} 弱标签永不匹配；{@code *} 匹配任意当前表示。 */
    private static boolean etagStrongMatches(String header, String etag) {
        for (String part : header.split(",")) {
            String candidate = part.trim();
            if ("*".equals(candidate)) {
                return true;
            }
            if (candidate.startsWith("W/") || candidate.startsWith("w/")) {
                continue;
            }
            if (candidate.equals(etag)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------

    private Path findWelcome(Path docBase, String dirPath, Map<Path, Map<String, String>> caseMemo) {
        for (String w : welcomeFiles()) {
            if (w == null || w.isEmpty() || w.startsWith("/") || w.contains("..") || w.contains("\\")) {
                continue;
            }
            String welcomePath = dirPath + w;
            // 2026-12-26 R6 B1：welcome 文件同样要求目录条目大小写与请求完全一致（否则 /Admin/ 可变体命中）；
            // 使用真实条目名路径（NFC/NFD 等价在大小写敏感文件系统上也能命中）。
            Path candidate = resolveExactCase(docBase, welcomePath, caseMemo);
            if (candidate != null && Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private List<String> welcomeFiles() {
        try {
            ServletContext sc = getServletContext();
            Object v = sc == null ? null : sc.getAttribute(WELCOME_FILES_ATTRIBUTE);
            if (v instanceof List<?> list) {
                List<String> out = new ArrayList<>();
                for (Object o : list) {
                    if (o instanceof String s && !s.isBlank()) {
                        out.add(s);
                    }
                }
                if (!out.isEmpty()) {
                    return out;
                }
            }
        } catch (RuntimeException ignored) {
            // fall through to defaults
        }
        return DEFAULT_WELCOME_FILES;
    }

    /** 与默认静态文件服务相关的路径拒绝规则（防穿越 / 受保护目录 / 点文件 / JSP 源）。 */
    private static boolean isForbiddenPath(String path) {
        if (path == null) {
            return true;
        }
        String normalized = path.replace('\\', '/');
        if (normalized.indexOf('\0') >= 0) {
            return true;
        }
        for (String seg : normalized.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                return true;
            }
            String lower = seg.toLowerCase(Locale.ROOT);
            if (lower.startsWith(".") && !".well-known".equals(lower)) {
                return true; // 点文件/点目录（.git/.env/.DS_Store…）
            }
        }
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (lower.equals("/web-inf") || lower.startsWith("/web-inf/")) {
            return true;
        }
        if (lower.equals("/meta-inf") || lower.startsWith("/meta-inf/")) {
            return true;
        }
        return false;
    }

    private static Path resolveUnder(Path docBase, String path) {
        try {
            String rel = path.startsWith("/") ? path.substring(1) : path;
            Path candidate = docBase.resolve(rel).normalize();
            if (!candidate.startsWith(docBase)) {
                return null;
            }
            return candidate;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 2026-12-26 R6 B1：逐段校验请求路径与 docBase 下真实目录条目名称「大小写完全一致」。
     *
     * <p>在大小写不敏感文件系统（macOS APFS / Windows NTFS）上，{@code Path.resolve} 会把 {@code Admin}
     * 解析到 {@code admin} 目录；而 URL 约束映射按规范是大小写敏感的，造成受保护静态目录被大小写变体绕过。
     * 逐段精确比较目录项名称（{@code equals}，区分大小写）即可在任意文件系统上统一语义：
     * 大小写不一致 → null → 404。缓存命中路径的 key 是区分大小写的请求路径，校验发生在首次解析（put 之前）。</p>
     *
     * <p>R8 B1 性能：不再为每段 {@code Files.list} 整个目录；改用 {@link CaseIndexCache} 的逐目录
     * 「NFC 归一化名 → 真实条目名」索引（同请求 memo 优先 → 短 TTL + 目录 mtime 校验的跨请求缓存 → 首次列举）。
     * 语义保持：NFC/NFD 归一后仍大小写敏感（{@code /Admin} → 404）；目录项增/删/改名由目录 mtime 变化立即失效；
     * 目录不可读/非目录 → null。返回真实条目名组成的路径，后续 stat/目录判断/符号链接校验均基于它
     * （NFD 存储 + NFC 请求在大小写敏感 FS 上也能走通；macOS 大小写不敏感 FS 不再掩盖此差异）。</p>
     */
    private Path resolveExactCase(Path docBase, String requestPath, Map<Path, Map<String, String>> caseMemo) {
        if (requestPath == null) {
            return null;
        }
        String rel = requestPath.replace('\\', '/');
        if (rel.startsWith("/")) {
            rel = rel.substring(1);
        }
        Path current = docBase;
        CaseIndexCache index = this.caseIndexCache;
        for (String seg : rel.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                return null;
            }
            // 目录真实条目名索引：同请求 memo → 跨请求缓存（mtime 校验）→ 列举一次；非目录/不可读 → null。
            Map<String, String> names = index.names(current, caseMemo);
            if (names == null) {
                return null;
            }
            // 两侧均 NFC 归一后比较，但仍是大小写敏感的精确 equals（名称 → 真实条目名）。
            String actual = names.get(normalizeNfc(seg));
            if (actual == null) {
                return null;
            }
            current = current.resolve(actual);
        }
        return current;
    }

    /**
     * R8 B1：{@code matchesExactCase} 的逐目录真实条目名索引缓存（每 DefaultServlet 实例一个，默认保守开启）。
     *
     * <p>键为目录绝对/规范路径，值为「NFC 归一化条目名 → 真实条目名」映射 + 建立索引时的目录 mtime。
     * 原实现每个请求（资源缓存 miss / TTL 到期 / {@code cachingAllowed=false} 时）对路径每一段都
     * {@code Files.list} 整个目录：大目录/深路径 O(entries × depth)/请求，welcome 还会再列一遍。
     * 现在同一目录在 TTL 内只列举一次，welcome/重复请求直接命中；目录项的增/删/改名会更新目录 mtime，
     * 命中前校验 mtime（不等 → 重建），因此「新文件立即可见 / 大小写改名立即生效」语义不变；
     * TTL 只是额外上限（默认 1000 ms，{@code caseCacheTtlMs=0} → 仅保留同一请求内 memo）。</p>
     *
     * <p>有界：最多 {@value #CASE_CACHE_MAX_DIRS} 个目录 / {@value #CASE_CACHE_MAX_NAMES} 个条目名
     * （R9-PERF-01：原 65536 名与祖先共享预算 → 65536 项目录 + docroot 互相逐出 thrash；现提到 131072 名
     * 并改淘汰策略，见 {@code store(...)}）。预算按「当前驻留的全部目录条目名之和」计（含祖先/兄弟）；
     * 单目录条目名超过总上限则不缓存（仅本次请求 memo）。
     * 并发：读路径无锁（{@link ConcurrentHashMap}）；写/淘汰路径 {@code synchronized}。</p>
     */
    private static final class CaseIndexCache {

        private static final class DirIndex {
            final Map<String, String> names; // NFC 归一化名 → 真实条目名
            final FileTime mtime;            // 建立索引时的目录 mtime：目录项变更 → 立即失效
            volatile long expiresAt;
            volatile long lastAccess;

            DirIndex(Map<String, String> names, FileTime mtime) {
                this.names = names;
                this.mtime = mtime;
            }
        }

        private final long ttlMs;
        private final int maxDirs;
        private final long maxNames;
        private final ConcurrentHashMap<Path, DirIndex> directories = new ConcurrentHashMap<>();
        private final AtomicLong nameCount = new AtomicLong();
        private final AtomicLong lookups = new AtomicLong();
        private final AtomicLong hits = new AtomicLong();
        private final AtomicLong directoryListings = new AtomicLong();

        CaseIndexCache(long ttlMs, int maxDirs, long maxNames) {
            this.ttlMs = Math.max(0L, ttlMs);
            this.maxDirs = Math.max(1, maxDirs);
            this.maxNames = Math.max(0L, maxNames);
        }

        /** 取目录的真实条目名索引（NFC 归一化名 → 真实名）；目录不存在/不可读/非目录 → null。 */
        Map<String, String> names(Path dir, Map<Path, Map<String, String>> memo) {
            lookups.incrementAndGet();
            Map<String, String> local = memo.get(dir);
            if (local != null) {
                hits.incrementAndGet();
                return local;
            }
            Map<String, String> loaded = lookup(dir, memo);
            if (loaded != null) {
                memo.put(dir, loaded);
            }
            return loaded;
        }

        private Map<String, String> lookup(Path dir, Map<Path, Map<String, String>> memo) {
            long now = System.currentTimeMillis();
            if (ttlMs > 0) {
                DirIndex e = directories.get(dir);
                if (e != null) {
                    if (now < e.expiresAt && sameDirectoryMtime(dir, e.mtime)) {
                        e.lastAccess = now;
                        hits.incrementAndGet();
                        return e.names;
                    }
                    remove(dir, e);
                }
            }
            FileTime before;
            try {
                before = Files.getLastModifiedTime(dir);
            } catch (IOException | RuntimeException e) {
                return null;
            }
            Map<String, String> names = new HashMap<>();
            try (Stream<Path> children = Files.list(dir)) {
                directoryListings.incrementAndGet();
                for (Path child : (Iterable<Path>) children::iterator) {
                    Path name = child.getFileName();
                    if (name != null) {
                        names.putIfAbsent(normalizeNfc(name.toString()), name.toString());
                    }
                }
            } catch (IOException | RuntimeException e) {
                return null;
            }
            if (ttlMs > 0) {
                try {
                    FileTime after = Files.getLastModifiedTime(dir);
                    // 列目录期间目录项若发生变化（mtime 前后不等）→ 本次结果仍用于本请求，但不入缓存。
                    if (after.equals(before)) {
                        // pinned：本次请求已解析的祖先目录（names() 每解析一层即写入 memo）——不被淘汰。
                        store(dir, names, before, now, memo.keySet());
                    }
                } catch (IOException | RuntimeException ignored) {
                    // 目录在列目录期间被删/不可 stat → 不缓存
                }
            }
            return names;
        }

        private static boolean sameDirectoryMtime(Path dir, FileTime expected) {
            try {
                return expected.equals(Files.getLastModifiedTime(dir));
            } catch (IOException | RuntimeException e) {
                return false;
            }
        }

        /**
         * 写入目录索引（R9-PERF-01：预算 131072 + 大目录保护 + 当前请求祖先 pinned + 先算后逐）。
         *
         * <p>旧实现：只要 {@code nameCount + names.size() > maxNames} 就按 LRU 整目录逐出直到放得下。
         * 旧默认 65536 下「祖先（docroot 至少 1 名）+ 65536 项大目录」必超限 → docroot 与大目录互相逐出，
         * 每次请求都重列 2 个目录并重建 ~12MB 映射（0 命中）。新策略：</p>
         * <ul>
         *   <li><b>pinned</b>：本次请求已解析的祖先目录（{@code memo.keySet()}）永不被淘汰；</li>
         *   <li><b>大目录保护</b>：条目数 &gt; {@code maxNames/2} 的目录视为「大目录」；大目录只允许被另一个
         *       大目录替换，小目录请求不会逐出已缓存的大目录（避免小请求触发整目录重列/重建）；</li>
         *   <li><b>先算后逐</b>：先回收过期条目（pinned 除外），再预检「可回收量是否覆盖 names/dirs 缺口」；
         *       不足（如 pinned 祖先 + 新目录本身超预算）→ <b>不逐出任何条目，直接跳过本次缓存</b>
         *       （保留现有缓存，仅本次请求用 memo）；足够才按 LRU 整目录淘汰；</li>
         *   <li>单目录条目数 &gt; maxNames → 永不缓存（仅本次请求 memo）。</li>
         * </ul>
         *
         * <p>默认 131072 名预算下：65536 项目录 + docroot（及最多 65536 个祖先/兄弟名字）可驻留；
         * 两个 65536 项目录 + docroot（131073 名）仍超出预算 1 名，属正常 LRU 替换（工作集 > 预算），
         * 不会逐出 pinned 祖先、也不会因一次大目录请求清空所有小目录缓存（大目录之间才可互替）。</p>
         */
        private synchronized void store(Path dir, Map<String, String> names, FileTime mtime, long now,
                Set<Path> pinned) {
            if (names.size() > maxNames) {
                return; // 单目录超过总预算：永不缓存（仅本次请求 memo）
            }
            // 同目录旧条目（TTL 到期 / mtime 变化后的重建）先移除并归还预算。
            DirIndex prev = directories.remove(dir);
            if (prev != null) {
                nameCount.addAndGet(-prev.names.size());
            }
            // 过期条目先回收（pinned 祖先保留：本请求还要用，且避免祖先/大目录互逐）。
            for (Path key : new ArrayList<>(directories.keySet())) {
                if (pinned.contains(key)) {
                    continue;
                }
                DirIndex e = directories.get(key);
                if (e != null && now >= e.expiresAt && directories.remove(key, e)) {
                    nameCount.addAndGet(-e.names.size());
                }
            }
            long needNames = nameCount.get() + names.size() - maxNames;
            int needDirs = directories.size() + 1 - maxDirs;
            if (needNames > 0 || needDirs > 0) {
                boolean incomingLarge = names.size() > maxNames / 2;
                List<Map.Entry<Path, DirIndex>> candidates = new ArrayList<>();
                for (Map.Entry<Path, DirIndex> me : directories.entrySet()) {
                    if (pinned.contains(me.getKey())) {
                        continue; // 当前请求祖先：绝不逐出
                    }
                    if (!incomingLarge && me.getValue().names.size() > maxNames / 2) {
                        continue; // 小目录不逐出已缓存的大目录
                    }
                    candidates.add(me);
                }
                candidates.sort(Comparator.comparingLong(me -> me.getValue().lastAccess));
                // 可行性预检：候选可回收量必须覆盖缺口，否则一个都不逐出（跳过本次缓存，保留现有缓存）。
                long reclaimableNames = 0;
                int reclaimableDirs = 0;
                for (Map.Entry<Path, DirIndex> me : candidates) {
                    reclaimableNames += me.getValue().names.size();
                    reclaimableDirs++;
                }
                if (reclaimableNames < needNames || reclaimableDirs < needDirs) {
                    return;
                }
                for (Map.Entry<Path, DirIndex> me : candidates) {
                    if (needNames <= 0 && needDirs <= 0) {
                        break;
                    }
                    DirIndex victim = me.getValue();
                    if (directories.remove(me.getKey(), victim)) {
                        nameCount.addAndGet(-victim.names.size());
                        needNames -= victim.names.size();
                        needDirs--;
                    }
                }
                if (needNames > 0 || needDirs > 0) {
                    return; // 防御：并发下未腾够则放弃本次写入（已逐出的条目自然释放）
                }
            }
            DirIndex entry = new DirIndex(names, mtime);
            entry.expiresAt = now + ttlMs;
            entry.lastAccess = now;
            DirIndex old = directories.put(dir, entry);
            if (old != null) {
                nameCount.addAndGet(-old.names.size());
            }
            nameCount.addAndGet(names.size());
        }

        private synchronized void remove(Path dir, DirIndex expected) {
            if (directories.remove(dir, expected)) {
                nameCount.addAndGet(-expected.names.size());
            }
        }
    }

    /** R7-SERVLET-04：Unicode 规范化（NFC），用于目录项名与请求路径段的等价比较。 */
    private static String normalizeNfc(String s) {
        return Normalizer.isNormalized(s, Normalizer.Form.NFC) ? s : Normalizer.normalize(s, Normalizer.Form.NFC);
    }

    /**
     * R7-CONT-02：静态 error-page 派发（DispatcherType.ERROR 或存在 {@code jakarta.servlet.error.status_code}）
     * 时不要用 200 覆盖容器设定的错误状态（500/404 等）。
     */
    private static void setOkUnlessErrorDispatch(HttpServletRequest req, HttpServletResponse resp) {
        if (isErrorDispatch(req)) {
            return;
        }
        resp.setStatus(HttpServletResponse.SC_OK);
    }

    private static boolean isErrorDispatch(HttpServletRequest req) {
        try {
            if (req.getAttribute("jakarta.servlet.error.status_code") != null) {
                return true;
            }
        } catch (RuntimeException ignored) {
            // fall through
        }
        try {
            return req.getDispatcherType() == jakarta.servlet.DispatcherType.ERROR;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 2026-12-26 R6 S-17：按 toRealPath 后的真实相对路径再拦截 JSP 源与 WEB-INF/META-INF。
     * （符号链接别名通常不带 .jsp 扩展名，仅按请求路径名判断会漏放 JSP 源。）
     */
    private static boolean isForbiddenRealTarget(Path realBase, Path realFile) {
        Path rel;
        try {
            rel = realBase.relativize(realFile);
        } catch (IllegalArgumentException e) {
            return true;
        }
        for (Path part : rel) {
            String lower = part.toString().toLowerCase(Locale.ROOT);
            if (isJspSourceName(lower) || "web-inf".equals(lower) || "meta-inf".equals(lower)) {
                return true;
            }
            // R7-SERVLET-03：真实路径中的点文件/点目录（如 symlink → .env / .git）同样拒绝；
            // RFC 8615 的 .well-known 例外保留。
            String name = part.toString();
            if (name.startsWith(".") && !".well-known".equals(name) && !".".equals(name) && !"..".equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static String mimeType(String fileName) {
        int dot = fileName.lastIndexOf('.');
        String ext = dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        String mime = MIME.get(ext);
        if (mime == null) {
            return "application/octet-stream";
        }
        if (mime.startsWith("text/") || mime.equals("application/javascript") || mime.equals("application/json")
                || mime.equals("application/xml") || mime.equals("image/svg+xml")) {
            return mime + ";charset=UTF-8";
        }
        return mime;
    }

    private static boolean etagMatches(String header, String etag) {
        for (String part : header.split(",")) {
            String candidate = part.trim();
            if ("*".equals(candidate)) {
                return true;
            }
            if (candidate.startsWith("W/")) {
                candidate = candidate.substring(2).trim();
            }
            if (candidate.equals(etag)) {
                return true;
            }
        }
        return false;
    }

    private static Long parseHttpDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            ZonedDateTime zdt = ZonedDateTime.parse(value.trim(), HTTP_DATE);
            return zdt.toInstant().toEpochMilli();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** 目录重定向 Location：保留 "/" 与 unreserved，其余按 UTF-8 百分号编码（防 CRLF/头注入）。 */
    private static String encodeLocation(String path) {
        StringBuilder sb = new StringBuilder(path.length() + 16);
        for (byte b : path.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '/' || c == '-' || c == '_' || c == '.' || c == '~' || c == '%') {
                sb.append((char) c);
            } else {
                sb.append('%').append(Character.toUpperCase(Character.forDigit((c >> 4) & 0xf, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
            }
        }
        return sb.toString();
    }
}
