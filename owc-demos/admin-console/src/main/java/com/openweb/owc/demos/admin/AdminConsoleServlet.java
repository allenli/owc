package com.openweb.owc.demos.admin;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import javax.net.ssl.KeyManagerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * OWC 管理台（admin-console）：OWC 配置中心 + 即时操作 + 应用 / WAF / 日志。
 *
 * <p>设计要点：
 * <ul>
 *   <li>配置来源 = 与服务器同一份 {@code conf/server.json}（由 {@code owc.configFile} 系统属性定位，缺省
 *       {@code <owc.baseDir>/conf/server.json}）；本应用只读写该文件并做类型/范围/枚举校验，写前备份
 *       {@code conf/server.json.bak}，原子替换。</li>
 *   <li><b>生效方式如实标注</b>：OWC 运行期不热加载 {@code server.json}，除 WAF 开关/模式外的键均为
 *       「重启生效」（restart）；{@code waf.enabled} / {@code waf.mode} 标为「即时」（hot）——它们可通过
 *       管理面 WAF 控制面写入 {@code conf/waf/state.json} 立即生效（本应用在保存时若拿到管理面 token 会
 *       顺手调用 {@code /api/v1/waf/*} 热应用；否则提示去「即时操作」连接 token 或重启）。</li>
 *   <li>即时操作（WAF 开关/模式/重置/重载、应用重载/卸载/部署等）通过服务端代理调用本机管理面
 *       REST（{@code http://127.0.0.1:<management.port>/api/v1/*}，Bearer token 由页面输入并放在
 *       {@code X-OWC-Token} 请求头，只保存在浏览器 sessionStorage，不落盘/不写日志）。</li>
 * </ul>
 */
public final class AdminConsoleServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ObjectMapper PRETTY = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZONE);
    private static final String EFFECT_HOT = "hot";
    private static final String EFFECT_RESTART = "restart";

    // ---- 2026-12-25 增强：108 字段之外的额外面板（原始 JSON / 回滚 / WAF 排除项 / TLS）
    private static final DateTimeFormatter BACKUP_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZONE);
    private static final int MAX_TIMESTAMP_BACKUPS = 12;
    private static final Pattern ROLLBACK_NAME = Pattern.compile("^server\\.json\\.bak(?:-\\d{8}-\\d{6}(?:-\\d+)?)?$");
    private static final Pattern EXCL_BACKUP_NAME = Pattern.compile("^exclusions\\.json\\.bak(?:-\\d{8}-\\d{6}(?:-\\d+)?)?$");
    private static final Pattern BACKUP_STAMP_SUFFIX = Pattern.compile("^(\\d{8}-\\d{6})(?:-\\d+)?$");
    private static final int MAX_RAW_BODY = 2 * 1024 * 1024;
    private static final int MAX_EXCL_BODY = 512 * 1024;
    private static final int MAX_EXCL_ENTRIES = 500;
    private static final int MAX_KEYSTORE_PATH_CHARS = 4096;
    private static final int MAX_UPLOAD_BYTES = 64 * 1024 * 1024; // 与管理面 MAX_UPLOAD_BYTES 一致
    private static final List<String> TLS_PROTOCOLS = List.of("TLSv1.3", "TLSv1.2");
    private static final List<String> TLS_WEAK_TOKENS = List.of("NULL", "EXPORT", "ANON", "3DES", "RC4", "DES_CBC", "MD5");
    private static final List<String> TLS_TYPES = List.of("PKCS12", "JKS", "JCEKS");
    private static final Pattern TLS_TYPE_RE = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final Pattern DATE_RE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern METHOD_RE = Pattern.compile("^[A-Za-z]+$");

    // ---- 2026-12-26 残余增强：WAR 上传 / exclusions 备份回滚 / 管理台写操作审计
    // 管理台本地写操作（非 /api/mgmt 代理）成功后追加 logs/audit.jsonl 一行（字段对齐管理面 AuditEntry）。
    // /api/mgmt 代理的开发写操作由管理面自己审计（actor=token 用户名），这里不重复记录。
    private static final String AUDIT_DETAIL_ATTR = "owc.console.audit.detail";
    private static final String AUDIT_FAILED_ATTR = "owc.console.audit.failed";
    private static final String AUDIT_ROLES_ATTR = "owc.console.audit.roles";
    private static final Object AUDIT_LOCK = new Object();
    /**
     * R9-D5-05（2026-12-26）：配置/排除项「读-改-写 + 备份」统一互斥锁。saveConfig / saveRawConfig /
     * rollbackConfig / saveTls / saveExclusions / rollbackExclusions 整个处理在锁内串行（含备份与写入），
     * 避免并发读同一旧快照导致丢更新/备份错版本/成功响应与实际落盘不一致。
     */
    private static final Object CONFIG_LOCK = new Object();
    private static final Map<String, String> CONSOLE_AUDIT_ACTIONS = Map.of(
            "/api/config", "config.save",
            "/api/config/raw", "config.raw.save",
            "/api/config/rollback", "config.rollback",
            "/api/config/tls", "config.tls.save",
            "/api/waf/exclusions", "waf.exclusions.save",
            "/api/waf/exclusions/rollback", "waf.exclusions.rollback",
            "/api/applications/upload", "applications.upload");

    private static final List<Map<String, Object>> SCHEMA = buildSchema();
    private static final Map<String, Map<String, Object>> FIELD_BY_KEY = indexSchema();

    private volatile String template;
    private volatile HttpClient http;

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void init() throws ServletException {
        try (InputStream in = getServletContext().getResourceAsStream("/WEB-INF/admin-console.html")) {
            if (in == null) {
                throw new ServletException("missing /WEB-INF/admin-console.html");
            }
            template = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ServletException("failed to load admin console template", e);
        }
    }

    // ------------------------------------------------------------------ dispatch

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String path = suffix(req);
        try {
            if (guard(req, resp, false, false)) {
                return;
            }
            switch (path) {
                case "/", "/index.html" -> writeHtml(resp, template);
                case "/api/overview" -> json(resp, 200, overview(req));
                case "/api/config" -> json(resp, 200, configPayload());
                case "/api/config/raw" -> {
                    // 未脱敏原文：需 admin 角色 token（即使 loopback）；写操作同款守卫。
                    if (guard(req, resp, true, true)) {
                        return;
                    }
                    getRawConfig(resp);
                }
                case "/api/config/backups" -> json(resp, 200, backupsPayload());
                case "/api/config/tls" -> json(resp, 200, tlsPayload());
                case "/api/waf/exclusions" -> json(resp, 200, exclusionsPayload());
                case "/api/logs" -> json(resp, 200, logs(req));
                case "/favicon.ico" -> resp.setStatus(204);
                default -> json(resp, 404, err("not_found", "未知路径：" + path));
            }
        } catch (Exception e) {
            json(resp, 500, err("internal_error", String.valueOf(e.getMessage())));
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String path = suffix(req);
        long startedMs = System.currentTimeMillis();
        try {
            handleConsolePost(req, resp, path);
        } catch (Exception e) {
            json(resp, 500, err("internal_error", String.valueOf(e.getMessage())));
        } finally {
            // 2026-12-26 第四轮：管理台本地写操作的失败/被拒（400/401/403/413/415/500 及 upload 业务失败）也入审计；
            // /api/mgmt 代理由管理面自行审计（不在映射表内）。
            auditConsoleWrite(req, path, resp.getStatus(), startedMs);
        }
    }

    /** 管理台本地 POST 处理（审计由 {@link #doPost} 的 finally 统一记录：成功 + 失败/被拒都写 logs/audit.jsonl）。 */
    private void handleConsolePost(HttpServletRequest req, HttpServletResponse resp, String path) throws IOException {
        // 2026-12-26：multipart WAR 上传（POST /api/applications/upload）是唯一接受 multipart/form-data 的写接口；
        // 其余 POST 仍仅接受 application/json（防 CSRF 的简单跨站请求）。
        boolean multipartUpload = "/api/applications/upload".equals(path);
        if (multipartUpload) {
            String ct = req.getContentType();
            if (ct == null || !ct.toLowerCase(Locale.ROOT).trim().startsWith("multipart/form-data")) {
                json(resp, 415, err("unsupported_media_type",
                        "WAR 上传仅接受 Content-Type: multipart/form-data（字段 file，文件名 <name>.war）"));
                return;
            }
        } else if (!isJsonRequest(req)) {
            json(resp, 415, err("unsupported_media_type",
                    "POST 仅接受 Content-Type: application/json（防 CSRF 的简单跨站请求）"));
            return;
        }
        boolean adminRequired = switch (path) {
            case "/api/config", "/api/config/raw", "/api/config/rollback",
                    "/api/config/tls", "/api/waf/exclusions", "/api/waf/exclusions/rollback",
                    "/api/applications/upload" -> true;
            default -> false;
        };
        if (guard(req, resp, true, adminRequired)) {
            return;
        }
        switch (path) {
            // R9-D5-05：配置写/回滚/排除项写统一在 CONFIG_LOCK 内串行（读-校验-备份-写 + 联动）。
            case "/api/config" -> withConfigLock(() -> saveConfig(req, resp));
            case "/api/config/raw" -> withConfigLock(() -> saveRawConfig(req, resp));
            case "/api/config/rollback" -> withConfigLock(() -> rollbackConfig(req, resp));
            case "/api/config/tls" -> withConfigLock(() -> saveTls(req, resp));
            case "/api/waf/exclusions" -> withConfigLock(() -> saveExclusions(req, resp));
            case "/api/waf/exclusions/rollback" -> withConfigLock(() -> rollbackExclusions(req, resp));
            case "/api/applications/upload" -> uploadApplication(req, resp);
            case "/api/mgmt" -> proxyMgmt(req, resp);
            default -> json(resp, 404, err("not_found", "未知路径：" + path));
        }
    }

    /**
     * 管理台本地写操作审计（2026-12-26 第四轮扩展为成功+失败都记）：由 doPost finally 调用。
     * 2xx 且未标记业务失败 → 原成功审计（detail 缺省空）；否则失败审计（detail 缺省 {@code result=failed,status=<code>}，
     * 只含状态/错误码等非敏感摘要，不含配置值/口令/raw 正文/token）。
     */
    private static void auditConsoleWrite(HttpServletRequest req, String path, int status, long startedMs) {
        String action = CONSOLE_AUDIT_ACTIONS.get(path);
        if (action == null) {
            return;
        }
        boolean failed = Boolean.TRUE.equals(req.getAttribute(AUDIT_FAILED_ATTR)) || status < 200 || status >= 300;
        Object d = req.getAttribute(AUDIT_DETAIL_ATTR);
        String detail;
        if (d != null && !String.valueOf(d).isEmpty()) {
            detail = String.valueOf(d);
        } else if (failed) {
            detail = "result=failed,status=" + status;
        } else {
            detail = "";
        }
        appendConsoleAudit(req, path, action, status, startedMs, detail);
    }

    private static String suffix(HttpServletRequest req) {
        String uri = req.getRequestURI();
        String ctx = req.getContextPath();
        String p = ctx != null && !ctx.isEmpty() && uri.startsWith(ctx) ? uri.substring(ctx.length()) : uri;
        if (p.isEmpty()) {
            return "/";
        }
        // 去掉尾部斜杠（/api/config/ → /api/config）
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    private static void writeHtml(HttpServletResponse resp, String html) throws IOException {
        resp.setStatus(200);
        resp.setContentType("text/html;charset=UTF-8");
        resp.setCharacterEncoding("UTF-8");
        resp.setHeader("Cache-Control", "no-cache");
        resp.getWriter().write(html);
    }

    private static void json(HttpServletResponse resp, int status, Object body) throws IOException {
        resp.setStatus(status);
        resp.setContentType("application/json;charset=UTF-8");
        resp.setCharacterEncoding("UTF-8");
        resp.setHeader("Cache-Control", "no-cache");
        resp.getWriter().write(MAPPER.writeValueAsString(body));
    }

    /** 未脱敏内容（原始 JSON）专用：禁止浏览器/代理缓存响应体。 */
    private static void jsonNoStore(HttpServletResponse resp, int status, Object body) throws IOException {
        resp.setStatus(status);
        resp.setContentType("application/json;charset=UTF-8");
        resp.setCharacterEncoding("UTF-8");
        resp.setHeader("Cache-Control", "no-store");
        resp.setHeader("Pragma", "no-cache");
        resp.getWriter().write(MAPPER.writeValueAsString(body));
    }

    private static Map<String, Object> err(String code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", code);
        m.put("message", message);
        return m;
    }

    // ------------------------------------------------------------------ 管理台写操作审计（logs/audit.jsonl）

    /**
     * 追加一条管理台写操作审计记录到 {@code logs/audit.jsonl}（2026-12-26）。
     *
     * <p>字段与管理面 {@code AuditEntry} 完全对齐：{@code ts / actor / roles / remote / method / path /
     * action / status / durationMs / detail}（合法 JSONL → 管理面 {@code AuditLogger.recent()} 与
     * {@code GET /api/v1/audit} 可直接读取）。{@code actor} 固定为 {@code "admin-console"}（管理面
     * {@code /api/v1/status} 只返回 roles、不返回用户名；角色记在 {@code roles}）；{@code detail} 只含
     * 计数 / 键名 / 备份文件名等非敏感摘要，<b>不含任何配置值、口令、raw 正文或 token</b>。
     *
     * <p>2026-12-26 第四轮：成功与失败/被拒的本地写操作都记审计（失败由 {@code AUDIT_FAILED_ATTR} / 非 2xx 判定，
     * detail 为 {@code result=failed,...} 或错误码摘要）；写审计失败不中断请求处理（best effort，stderr 留痕）；
     * 权限收紧为 600（POSIX）。
     */
    private static void appendConsoleAudit(HttpServletRequest req, String path, String action, int status,
                                           long startedMs, String detail) {
        try {
            Path file = home().resolve("logs").resolve("audit.jsonl");
            Files.createDirectories(file.getParent());
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("ts", Instant.now().toString());
            entry.put("actor", "admin-console");
            Object roles = req.getAttribute(AUDIT_ROLES_ATTR);
            entry.put("roles", roles == null ? "" : String.valueOf(roles));
            entry.put("remote", req.getRemoteAddr() == null ? "" : req.getRemoteAddr());
            entry.put("method", "POST");
            entry.put("path", req.getRequestURI() == null ? path : req.getRequestURI());
            entry.put("action", action);
            entry.put("status", status);
            entry.put("durationMs", Math.max(0L, System.currentTimeMillis() - startedMs));
            entry.put("detail", detail == null ? "" : detail);
            String line = MAPPER.writeValueAsString(entry) + "\n";
            synchronized (AUDIT_LOCK) {
                Files.writeString(file, line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
                try {
                    Files.setPosixFilePermissions(file, EnumSet.of(
                            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
                } catch (UnsupportedOperationException | IOException ignored) {
                    // 非 POSIX 文件系统：跳过权限收紧（与管理面 AuditLogger 行为一致）
                }
            }
        } catch (Exception e) {
            System.err.println("[admin-console] audit append failed: " + e);
        }
    }

    /** 写操作处理成功后设置审计 detail（仅计数 / 键名 / 备份名等非敏感摘要）。 */
    private static void setAuditDetail(HttpServletRequest req, String detail) {
        req.setAttribute(AUDIT_DETAIL_ATTR, detail);
    }

    @FunctionalInterface
    private interface ConfigWriteAction {
        void run() throws IOException;
    }

    /** R9-D5-05：配置写串行化入口（同一 JVM 内单锁；跨进程并发仍由原子替换/备份唯一名兜底）。 */
    private static void withConfigLock(ConfigWriteAction action) throws IOException {
        synchronized (CONFIG_LOCK) {
            action.run();
        }
    }

    /** 审计 detail 用：键名列表（截断到 24 个；只记键名，不记值）。 */
    private static String auditKeys(List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return "";
        }
        int max = 24;
        String s = String.join("|", keys.subList(0, Math.min(max, keys.size())));
        return keys.size() > max ? s + "|…(+" + (keys.size() - max) + ")" : s;
    }

    // ------------------------------------------------------------------ paths / config IO

    private static Path home() {
        String p = System.getProperty("owc.baseDir");
        if (p == null || p.isBlank()) {
            p = System.getProperty("owc.home");
        }
        return Path.of(p == null || p.isBlank() ? "." : p).toAbsolutePath().normalize();
    }

    private static Path configPath() {
        String p = System.getProperty("owc.configFile");
        if (p != null && !p.isBlank()) {
            return Path.of(p).toAbsolutePath().normalize();
        }
        return home().resolve("conf").resolve("server.json");
    }

    private static Path resolveHomePath(String p, Path fallback) {
        if (p == null || p.isBlank()) {
            return fallback;
        }
        Path raw = Path.of(p);
        return raw.isAbsolute() ? raw : home().resolve(raw).normalize();
    }

    /** 路径字符串是否含控制字符（含 NUL）：文件路径不应包含，统一拒绝以免平台相关解析差异。 */
    private static boolean hasControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    // ------------------------------------------------------------------ 安全守卫（2026-12-25 方案 A）
    // 设计：管理台默认仅 loopback 可访问；非回环 HTTP → 403；远程必须 HTTPS + 有效 X-OWC-Token；
    //       写操作（POST /api/config）必须携带有效 admin token；POST 仅接受 application/json（防 CSRF 简单请求）。

    private static final String TOKEN_HEADER = "X-OWC-Token";
    /** token → 已校验角色缓存（10s；避免每次写都额外调用管理面 /api/v1/status 触发 10 req/s 限流）。 */
    private final ConcurrentHashMap<String, CachedToken> tokenCache = new ConcurrentHashMap<>();

    private record CachedToken(long expiresAtMs, List<String> roles) {
    }

    private static boolean isLoopbackAddress(String addr) {
        if (addr == null || addr.isBlank()) {
            return false;
        }
        String a = addr.trim();
        if (a.startsWith("[")) {
            int e = a.indexOf(']');
            if (e > 0) {
                a = a.substring(1, e);
            }
        }
        if ("::1".equals(a) || "0:0:0:0:0:0:0:1".equals(a) || "localhost".equalsIgnoreCase(a)) {
            return true;
        }
        if (a.startsWith("::ffff:")) {
            a = a.substring(7);
        }
        return a.startsWith("127.");
    }

    // ------------------------------------------------------------------
    // R9-SEC-02（2026-12-26）：DNS rebinding 防护——Host / Origin 校验。
    // 仅信任回环主机名（127.0.0.1 / localhost / [::1]）+ 可选部署白名单
    // （系统属性 owc.adminConsole.allowedHosts，逗号分隔精确主机名）。remoteAddr 回环仍是必要条件，
    // 但不能单独作为信任依据：浏览器同源页面可经 DNS rebinding 让 remoteAddr=127.0.0.1 而 Host=evil.example。
    // ------------------------------------------------------------------

    /** 解析 Host 头（可带端口）→ 规范小写主机名；非法/带 userinfo/多主机/未加括号 IPv6 → null。 */
    private static String normalizeHostHeader(String hostHeader) {
        if (hostHeader == null) {
            return null;
        }
        String h = hostHeader.trim();
        if (h.isEmpty() || h.length() > 255 || h.indexOf('@') >= 0 || h.indexOf('/') >= 0
                || h.indexOf('\\') >= 0 || h.indexOf(',') >= 0 || h.indexOf(' ') >= 0 || h.indexOf('\t') >= 0
                || h.indexOf('\r') >= 0 || h.indexOf('\n') >= 0) {
            return null;
        }
        String host;
        String port = null;
        if (h.startsWith("[")) {
            int close = h.indexOf(']');
            if (close <= 1) {
                return null;
            }
            host = h.substring(0, close + 1);
            if (close + 1 < h.length()) {
                if (h.charAt(close + 1) != ':') {
                    return null;
                }
                port = h.substring(close + 2);
            }
        } else {
            int colon = h.indexOf(':');
            if (colon >= 0) {
                if (h.indexOf(':', colon + 1) >= 0) {
                    return null; // 未加括号 IPv6 / 多冒号
                }
                host = h.substring(0, colon);
                port = h.substring(colon + 1);
            } else {
                host = h;
            }
        }
        if (host.isEmpty()) {
            return null;
        }
        if (port != null) {
            if (port.isEmpty() || port.length() > 5) {
                return null;
            }
            for (int i = 0; i < port.length(); i++) {
                if (!Character.isDigit(port.charAt(i))) {
                    return null;
                }
            }
            int p = Integer.parseInt(port);
            if (p < 1 || p > 65535) {
                return null;
            }
        }
        return host.toLowerCase(Locale.ROOT);
    }

    private static boolean isAllowedHost(String hostHeader) {
        String host = normalizeHostHeader(hostHeader);
        if (host == null) {
            return false;
        }
        if ("127.0.0.1".equals(host) || "localhost".equals(host) || "[::1]".equals(host)) {
            return true;
        }
        String extra = System.getProperty("owc.adminConsole.allowedHosts", "");
        if (!extra.isBlank()) {
            for (String item : extra.split(",")) {
                String allowed = item.trim().toLowerCase(Locale.ROOT);
                if (!allowed.isEmpty() && allowed.equals(host)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 有 Origin 时必须为回环源（http/https）；无 Origin（curl/同源导航）允许。 */
    private static boolean isAllowedOrigin(String originHeader) {
        if (originHeader == null || originHeader.isBlank()) {
            return true;
        }
        String o = originHeader.trim();
        if ("null".equalsIgnoreCase(o)) {
            return false;
        }
        try {
            URI u = new URI(o);
            String scheme = u.getScheme();
            if (scheme == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                return false;
            }
            if (u.getRawUserInfo() != null || u.getRawQuery() != null || u.getRawFragment() != null) {
                return false;
            }
            String path = u.getRawPath();
            if (path != null && !path.isEmpty() && !"/".equals(path)) {
                return false;
            }
            String host = u.getHost();
            if (host == null) {
                return false;
            }
            host = host.toLowerCase(Locale.ROOT);
            if (host.startsWith("[") && host.endsWith("]")) {
                host = host.substring(1, host.length() - 1);
            }
            return "127.0.0.1".equals(host) || "localhost".equals(host) || "::1".equals(host);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isJsonRequest(HttpServletRequest req) {
        String ct = req.getContentType();
        return ct != null && ct.toLowerCase(Locale.ROOT).trim().startsWith("application/json");
    }

    /** 返回 true 表示已写出错误响应（403/401/503）。 */
    private boolean guard(HttpServletRequest req, HttpServletResponse resp, boolean write, boolean requireAdmin)
            throws IOException {
        // R9-SEC-02：Host/Origin 校验必须先于 loopback 免 token 判定（DNS rebinding 时 remoteAddr=回环但 Host 非本机）。
        if (!isAllowedHost(req.getHeader("Host"))) {
            json(resp, 403, err("invalid_host",
                    "Host 头不是允许的本机管理台地址（仅 127.0.0.1 / localhost / [::1] 及可选白名单）"));
            return true;
        }
        String origin = req.getHeader("Origin");
        if (!isAllowedOrigin(origin)) {
            json(resp, 403, err("invalid_origin", "拒绝跨源 Origin 访问 admin-console（仅允许回环源）"));
            return true;
        }
        boolean loopback = isLoopbackAddress(req.getRemoteAddr());
        String token = req.getHeader(TOKEN_HEADER);
        if (!loopback && !req.isSecure()) {
            json(resp, 403, err("admin_console_local_only",
                    "admin-console 默认仅本机可访问（非回环 HTTP 请求 403）。"
                            + "远程管理请用 SSH 隧道（ssh -L 18084:127.0.0.1:18084 <user>@<host>），"
                            + "或经 HTTPS 连接器 + 有效管理面 token 访问。"));
            return true;
        }
        if (!loopback || write) {
            if (token == null || token.isBlank()) {
                json(resp, 401, err("token_required",
                        "需要管理面 Bearer token（X-OWC-Token 头）：在页面「即时操作 → 管理面连接」输入，"
                                + "或用 bin/owc-cli user-add --name admin --roles admin 生成"));
                return true;
            }
            String cacheKey = token.trim();
            List<String> roles;
            CachedToken cached = tokenCache.get(cacheKey);
            if (cached != null && cached.expiresAtMs() > System.currentTimeMillis()) {
                roles = cached.roles();
            } else {
                MgmtResult r = mgmtCall(cacheKey, "GET", "/api/v1/status", null);
                if (r.status == 599) {
                    json(resp, 503, err("management_unreachable", "管理面不可达，无法校验 token"));
                    return true;
                }
                if (r.status == 429) {
                    json(resp, 429, err("rate_limited", "管理面限流（10 req/s），请稍后重试"));
                    return true;
                }
                if (r.status != 200) {
                    json(resp, 401, err("invalid_token", "管理面 token 无效或已失效（HTTP " + r.status + "）"));
                    return true;
                }
                roles = new ArrayList<>();
                if (r.data instanceof Map<?, ?> m && m.get("roles") instanceof List<?> rl) {
                    for (Object o : rl) {
                        roles.add(String.valueOf(o).toLowerCase(Locale.ROOT));
                    }
                }
                if (tokenCache.size() > 64) {
                    tokenCache.clear();
                }
                tokenCache.put(cacheKey, new CachedToken(System.currentTimeMillis() + 10_000L, roles));
            }
            // 供写操作审计使用（AuditEntry.roles：与 token 校验结果一致，如 "admin" / "operator"）。
            req.setAttribute(AUDIT_ROLES_ATTR, String.join(",", roles));
            if (requireAdmin && !roles.contains("admin")) {
                json(resp, 403, err("admin_required", "需要 admin 角色 token（保存配置属于管理权限）"));
                return true;
            }
        }
        return false;
    }

    private static Object redactConfig(Object node) {
        if (node instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                if (isSensitiveKey(key)) {
                    out.put(key, "***");
                } else {
                    out.put(key, redactConfig(e.getValue()));
                }
            }
            return out;
        }
        if (node instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            for (Object item : list) {
                out.add(redactConfig(item));
            }
            return out;
        }
        return node;
    }

    private static boolean isSensitiveKey(String key) {
        String k = key.toLowerCase(Locale.ROOT);
        return k.contains("password") || k.contains("secret") || k.contains("token")
                || k.contains("credential");
    }

    private static Map<String, Object> readConfigTree() throws IOException {
        Path cf = configPath();
        if (!Files.isRegularFile(cf)) {
            throw new IOException("配置文件不存在：" + cf);
        }
        Object root = MAPPER.readValue(Files.readString(cf, StandardCharsets.UTF_8), Object.class);
        if (!(root instanceof Map)) {
            throw new IOException("配置文件根节点不是 JSON 对象：" + cf);
        }
        return (Map<String, Object>) root;
    }

    private static Map<String, Object> flatten(Object node, String prefix, Map<String, Object> out) {
        if (node instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                String k = prefix.isEmpty() ? String.valueOf(e.getKey()) : prefix + "." + e.getKey();
                flatten(e.getValue(), k, out);
            }
        } else if (node instanceof List<?> l) {
            for (int i = 0; i < l.size(); i++) {
                flatten(l.get(i), prefix + "." + i, out);
            }
        } else {
            out.put(prefix, node);
        }
        return out;
    }

    private static Object freshValue(Map<String, Object> flat, Map<String, Object> field) {
        String key = String.valueOf(field.get("key"));
        if (flat.containsKey(key)) {
            return flat.get(key);
        }
        if ("connectors.0.http2.idleTimeoutMs".equals(key)) {
            // 2026-12-26：未配置时运行时继承 limits.keepAliveTimeoutMs（默认 30000）→ 展示生效值（schema def 仅兜底）
            Object inherited = flat.get("limits.keepAliveTimeoutMs");
            if (inherited != null) {
                return inherited;
            }
        }
        return field.get("def");
    }

    @SuppressWarnings("unchecked")
    private static boolean setPath(Object root, String key, Object value) {
        String[] parts = key.split("\\.");
        Object cur = root;
        for (int i = 0; i < parts.length - 1; i++) {
            String p = parts[i];
            if (cur instanceof Map<?, ?> m) {
                Map<String, Object> map = (Map<String, Object>) m;
                Object next = map.get(p);
                if (next == null) {
                    // 2026-12-26：默认 server.json 可能缺少中间节点（如 connectors[0].http2）→ 按 schema 键补建
                    //（整条 key 已由 FIELD_BY_KEY 校验，安全）；否则 http2.* 等新字段永远保存 400 write_failed。
                    // 下一段是数字索引（数组元素）时不自动建 Map：残缺配置缺 connectors 数组时不能误建为对象。
                    if (i + 1 < parts.length && parts[i + 1].matches("\\d+")) {
                        return false;
                    }
                    next = new LinkedHashMap<String, Object>();
                    map.put(p, next);
                }
                cur = next;
            } else if (cur instanceof List<?> l) {
                try {
                    int idx = Integer.parseInt(p);
                    if (idx < 0 || idx >= l.size()) {
                        return false;
                    }
                    cur = l.get(idx);
                } catch (NumberFormatException e) {
                    return false;
                }
            } else {
                return false;
            }
            if (cur == null) {
                return false;
            }
        }
        String last = parts[parts.length - 1];
        if (cur instanceof Map<?, ?> m) {
            ((Map<String, Object>) m).put(last, value);
            return true;
        }
        if (cur instanceof List<?> l) {
            try {
                int idx = Integer.parseInt(last);
                List<Object> cast = (List<Object>) l;
                if (idx < 0 || idx >= cast.size()) {
                    return false;
                }
                cast.set(idx, value);
                return true;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return false;
    }

    /**
     * 原子替换任意配置文件（tmp + ATOMIC_MOVE，不支持时普通 move）。不做备份——备份由调用方决定。
     */
    private static void atomicReplaceConfig(Path cf, String text) throws IOException {
        Path dir = cf.getParent();
        if (dir != null) {
            Files.createDirectories(dir);
        }
        Path tmp = cf.resolveSibling(cf.getFileName() + ".tmp-" + System.nanoTime());
        Files.writeString(tmp, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        try {
            // R9-SEC-01：临时文件先收紧为 0600 再原子替换（否则新文件按 umask 得到 644，
            // server.json 内的 TLS/JDBC/SNI 口令会对同机其他用户可读）。非 POSIX 文件系统跳过。
            restrictToOwner(tmp);
            Files.move(tmp, cf, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, cf, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // best effort cleanup
            }
            throw e;
        }
    }

    /** R9-SEC-01：把机密配置文件（server.json/exclusions.json 及备份）收紧为 0600；非 POSIX 优雅降级。 */
    private static void restrictToOwner(Path file) {
        try {
            Files.setPosixFilePermissions(file, EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 POSIX 文件系统（如 Windows）：跳过权限收紧（由 ACL/继承控制）
        }
    }

    /** 某文件的时间戳备份名匹配器（{@code <name>.bak-<yyyyMMdd-HHmmss>[-N]}）。 */
    private static Pattern timestampedBackupPattern(Path file) {
        return Pattern.compile("^" + Pattern.quote(file.getFileName().toString())
                + "\\.bak-\\d{8}-\\d{6}(-\\d+)?$");
    }

    /** 时间戳备份（如 server.json.bak-<yyyyMMdd-HHmmss> / exclusions.json.bak-<…>），按文件名倒序（最新在前）。 */
    private static List<Path> timestampedBackups(Path cf) {
        List<Path> out = new ArrayList<>();
        Path dir = cf.getParent();
        if (dir == null || !Files.isDirectory(dir)) {
            return out;
        }
        String prefix = cf.getFileName() + ".bak-";
        Pattern pat = timestampedBackupPattern(cf);
        try (var s = Files.list(dir)) {
            s.filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith(prefix) && pat.matcher(n).matches();
                    })
                    .forEach(out::add);
        } catch (IOException ignored) {
            // 备份目录不可读 → 视为无时间戳备份
        }
        out.sort((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString()));
        return out;
    }

    private static void pruneTimestampedBackups(Path cf, String preserveName) {
        List<Path> list = timestampedBackups(cf);
        for (int i = MAX_TIMESTAMP_BACKUPS; i < list.size(); i++) {
            Path p = list.get(i);
            if (preserveName != null && p.getFileName().toString().equals(preserveName)) {
                continue;
            }
            try {
                Files.deleteIfExists(p);
            } catch (IOException ignored) {
                // 清理失败不影响写入
            }
        }
    }

    /**
     * 写盘前备份当前文件：{@code <name>.bak}（上一版，保持既有语义）+ {@code <name>.bak-<时间戳>}
     * （保留最近 {@link #MAX_TIMESTAMP_BACKUPS} 份）。server.json 与 exclusions.json 共用（2026-12-26 起）。
     * 返回时间戳备份文件名；文件不存在返回 null。
     */
    private static String backupCurrentFile(Path cf, String preserveName) throws IOException {
        if (!Files.isRegularFile(cf)) {
            return null;
        }
        Files.copy(cf, cf.resolveSibling(cf.getFileName() + ".bak"), StandardCopyOption.REPLACE_EXISTING);
        restrictToOwner(cf.resolveSibling(cf.getFileName() + ".bak"));
        String base = cf.getFileName() + ".bak-" + BACKUP_STAMP.format(Instant.now());
        // R9-D5-05：快照以 CREATE_NEW 语义（不带 REPLACE_EXISTING）创建，冲突时换唯一后缀，避免并发覆盖。
        Path snap = cf.resolveSibling(base);
        int n = 2;
        while (true) {
            try {
                Files.copy(cf, snap);
                break;
            } catch (java.nio.file.FileAlreadyExistsException e) {
                if (n > 1000) {
                    throw e;
                }
                snap = cf.resolveSibling(base + "-" + n);
                n++;
            }
        }
        String snapName = snap.getFileName().toString();
        restrictToOwner(snap);
        pruneTimestampedBackups(cf, preserveName == null ? snapName : preserveName);
        return snapName;
    }

    private static void writeConfigAtomically(Object root) throws IOException {
        Path cf = configPath();
        backupCurrentFile(cf, null);
        atomicReplaceConfig(cf, PRETTY.writeValueAsString(root) + "\n");
    }

    // ------------------------------------------------------------------ GET payloads

    private Map<String, Object> configPayload() throws IOException {
        Path cf = configPath();
        Map<String, Object> flat = new LinkedHashMap<>();
        String raw = "";
        boolean exists = Files.isRegularFile(cf);
        if (exists) {
            Object root = MAPPER.readValue(Files.readString(cf, StandardCharsets.UTF_8), Object.class);
            flatten(root, "", flat);
            raw = PRETTY.writeValueAsString(redactConfig(root));
        }
        List<Map<String, Object>> groups = new ArrayList<>();
        int total = 0;
        int hot = 0;
        int unwired = 0;
        for (Map<String, Object> g : SCHEMA) {
            Map<String, Object> gg = new LinkedHashMap<>();
            gg.put("id", g.get("id"));
            gg.put("title", g.get("title"));
            gg.put("desc", g.get("desc"));
            gg.put("effect", g.get("effect"));
            List<Map<String, Object>> fields = new ArrayList<>();
            for (Object fo : (List<?>) g.get("fields")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> f = (Map<String, Object>) fo;
                Map<String, Object> ff = new LinkedHashMap<>(f);
                ff.put("value", isSensitiveKey(String.valueOf(f.get("key"))) ? "***" : freshValue(flat, f));
                fields.add(ff);
                total++;
                if (EFFECT_HOT.equals(f.get("effect"))) {
                    hot++;
                } else if ("unwired".equals(f.get("effect"))) {
                    unwired++;
                }
            }
            gg.put("fields", fields);
            groups.add(gg);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("configFile", cf.toString());
        out.put("exists", exists);
        out.put("writable", exists && Files.isWritable(cf));
        out.put("mtimeMs", exists ? Files.getLastModifiedTime(cf).toMillis() : 0L);
        out.put("size", exists ? Files.size(cf) : 0L);
        out.put("groups", groups);
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("total", total);
        counts.put("hot", hot);
        counts.put("unwired", unwired);
        counts.put("restart", total - hot - unwired);
        out.put("counts", counts);
        out.put("raw", raw);
        return out;
    }

    private Map<String, Object> overview(HttpServletRequest req) throws IOException {
        String serverInfo = String.valueOf(getServletContext().getServerInfo());
        String version = serverInfo != null && serverInfo.contains("/") ? serverInfo.substring(serverInfo.indexOf('/') + 1) : "?";
        Path cf = configPath();
        boolean cfgExists = Files.isRegularFile(cf);
        Map<String, Object> flat = new LinkedHashMap<>();
        if (cfgExists) {
            flatten(MAPPER.readValue(Files.readString(cf, StandardCharsets.UTF_8), Object.class), "", flat);
        }
        int total = 0;
        int hot = 0;
        int unwired = 0;
        for (Map<String, Object> g : SCHEMA) {
            for (Object fo : (List<?>) g.get("fields")) {
                Map<?, ?> f = (Map<?, ?>) fo;
                total++;
                if (EFFECT_HOT.equals(f.get("effect"))) {
                    hot++;
                } else if ("unwired".equals(f.get("effect"))) {
                    unwired++;
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("app", "admin-console");
        out.put("title", "OWC 管理台");
        out.put("author", Map.of("name", "OpenWeb Container Project", "email", "allenli@users.noreply.github.com"));
        out.put("serverInfo", serverInfo);
        out.put("version", version);
        out.put("java", System.getProperty("java.version", "?"));
        out.put("contextPath", req.getContextPath() == null || req.getContextPath().isEmpty() ? "/" : req.getContextPath());
        out.put("baseDir", home().toString());
        out.put("configFile", cf.toString());
        out.put("configExists", cfgExists);
        out.put("configWritable", cfgExists && Files.isWritable(cf));
        out.put("configMtimeMs", cfgExists ? Files.getLastModifiedTime(cf).toMillis() : 0L);
        out.put("configMtime", cfgExists ? TS.format(Instant.ofEpochMilli(Files.getLastModifiedTime(cf).toMillis())) : "-");
        out.put("configSize", cfgExists ? Files.size(cf) : 0L);
        out.put("configBackup", Files.isRegularFile(cf.resolveSibling(cf.getFileName() + ".bak")));

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("total", total);
        counts.put("hot", hot);
        counts.put("unwired", unwired);
        counts.put("restart", total - hot - unwired);
        out.put("counts", counts);

        String rulesDir = String.valueOf(flat.getOrDefault("waf.rulesDir", "conf/waf"));
        Path rulesPath = resolveHomePath(rulesDir, home().resolve("conf/waf"));
        Path statePath = rulesPath.resolve("state.json");
        Object state = null;
        String stateRaw = null;
        if (Files.isRegularFile(statePath)) {
            try {
                stateRaw = Files.readString(statePath, StandardCharsets.UTF_8);
                state = MAPPER.readValue(stateRaw, Object.class);
            } catch (Exception e) {
                stateRaw = "（state.json 解析失败：" + e.getMessage() + "）";
            }
        }
        Map<String, Object> waf = new LinkedHashMap<>();
        waf.put("configEnabled", flat.get("waf.enabled"));
        waf.put("configMode", flat.get("waf.mode"));
        waf.put("paranoiaLevel", flat.get("waf.paranoiaLevel"));
        waf.put("anomalyThreshold", flat.get("waf.anomalyThreshold"));
        waf.put("rulesDir", rulesPath.toString());
        waf.put("stateFile", statePath.toString());
        waf.put("stateExists", Files.isRegularFile(statePath));
        waf.put("state", state);
        waf.put("stateRaw", stateRaw);
        out.put("waf", waf);

        Map<String, Object> mgmt = new LinkedHashMap<>();
        mgmt.put("port", flat.get("management.port"));
        mgmt.put("bind", flat.get("management.bind"));
        mgmt.put("enabled", flat.get("management.enabled"));
        mgmt.put("auth", flat.get("management.auth"));
        mgmt.put("tokenRequired", true);
        out.put("management", mgmt);

        // apps 目录（部署入口；准确状态需连接管理面）
        List<String> apps = new ArrayList<>();
        Path appsDir = home().resolve("apps");
        if (Files.isDirectory(appsDir)) {
            try (var s = Files.list(appsDir)) {
                s.filter(Files::isRegularFile).forEach(p -> apps.add(p.getFileName().toString()));
            } catch (IOException ignored) {
                // ignore
            }
        }
        java.util.Collections.sort(apps);
        out.put("appsDir", home().resolve("apps").toString());
        out.put("apps", apps);

        // 日志
        Path wafLog = resolveHomePath(str(flat.get("waf.log.file"), "logs/waf.log"), home().resolve("logs/waf.log"));
        Path auditLog = home().resolve("logs").resolve("audit.jsonl");
        Path owcLog = home().resolve("logs").resolve("owc.log");
        Map<String, Object> logs = new LinkedHashMap<>();
        logs.put("waf", logInfo(wafLog));
        logs.put("audit", logInfo(auditLog));
        logs.put("owc", logInfo(owcLog));
        out.put("logs", logs);

        out.put("now", TS.format(Instant.now()));
        return out;
    }

    private static String str(Object v, String fallback) {
        return v == null ? fallback : String.valueOf(v);
    }

    private static Map<String, Object> logInfo(Path p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("file", p.toString());
        m.put("path", p.toString());
        boolean exists = Files.isRegularFile(p);
        m.put("exists", exists);
        m.put("lines", exists ? countLines(p) : 0L);
        m.put("size", exists ? fileSize(p) : 0L);
        m.put("mtime", exists ? TS.format(Instant.ofEpochMilli(fileMtime(p))) : "-");
        return m;
    }

    private static long fileSize(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0L;
        }
    }

    private static long fileMtime(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static long countLines(Path p) {
        try (BufferedReader r = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
            long n = 0;
            while (r.readLine() != null) {
                n++;
            }
            return n;
        } catch (IOException e) {
            return 0L;
        }
    }

    private Map<String, Object> logs(HttpServletRequest req) {
        String type = req.getParameter("type");
        if (type == null || type.isBlank()) {
            type = "waf";
        }
        int limit = 40;
        try {
            limit = Math.max(1, Math.min(500, Integer.parseInt(req.getParameter("limit") == null ? "40" : req.getParameter("limit"))));
        } catch (NumberFormatException ignored) {
            // default
        }
        Path p;
        String label;
        switch (type) {
            case "audit" -> {
                p = home().resolve("logs").resolve("audit.jsonl");
                label = "logs/audit.jsonl";
            }
            case "owc" -> {
                p = home().resolve("logs").resolve("owc.log");
                label = "logs/owc.log";
            }
            default -> {
                type = "waf";
                Map<String, Object> flat;
                try {
                    flat = flatten(readConfigTree(), "", new LinkedHashMap<>());
                } catch (IOException e) {
                    flat = Map.of();
                }
                p = resolveHomePath(str(flat.get("waf.log.file"), "logs/waf.log"), home().resolve("logs/waf.log"));
                label = "waf.log";
            }
        }
        List<String> tail = tailLines(p, limit);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("type", type);
        out.put("label", label);
        out.put("file", p.toString());
        out.put("exists", Files.isRegularFile(p));
        out.put("total", Files.isRegularFile(p) ? countLines(p) : 0L);
        out.put("count", tail.size());
        out.put("lines", tail);
        return out;
    }

    private static List<String> tailLines(Path p, int limit) {
        List<String> all = new ArrayList<>();
        if (!Files.isRegularFile(p)) {
            return all;
        }
        try (BufferedReader r = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                all.add(line);
                if (all.size() > limit * 4) {
                    all = new ArrayList<>(all.subList(all.size() - limit * 2, all.size()));
                }
            }
        } catch (IOException e) {
            return List.of("（读取失败：" + e.getMessage() + "）");
        }
        if (all.size() > limit) {
            return new ArrayList<>(all.subList(all.size() - limit, all.size()));
        }
        return all;
    }

    // ------------------------------------------------------------------ POST: save config

    @SuppressWarnings("unchecked")
    private void saveConfig(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        Object parsed = readJsonBody(req);
        if (!(parsed instanceof Map)) {
            json(resp, 400, err("bad_request", "请求体必须是 JSON 对象：{\"changes\": {<key>: <value>}}"));
            return;
        }
        Object chObj = ((Map<String, Object>) parsed).get("changes");
        if (!(chObj instanceof Map)) {
            json(resp, 400, err("bad_request", "缺少 changes 对象：{\"changes\": {<key>: <value>}}"));
            return;
        }
        Map<String, Object> changes = (Map<String, Object>) chObj;
        if (changes.isEmpty()) {
            json(resp, 400, err("no_changes", "没有需要保存的更改"));
            return;
        }
        Map<String, Object> root;
        try {
            root = readConfigTree();
        } catch (IOException e) {
            json(resp, 409, err("config_unreadable", "无法读取配置文件：" + e.getMessage()));
            return;
        }
        Map<String, Object> flat = flatten(root, "", new LinkedHashMap<>());
        List<String> errors = new ArrayList<>();
        Map<String, Object> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : changes.entrySet()) {
            String key = e.getKey();
            Map<String, Object> field = FIELD_BY_KEY.get(key);
            if (field == null) {
                errors.add("未知配置项：" + key);
                continue;
            }
            if ("unwired".equals(field.get("effect"))) {
                errors.add("未接入运行时的保留键（修改不会生效，本台不提供编辑）：" + key);
                continue;
            }
            Object nv = normalize(field, e.getValue(), errors);
            if (nv != null || e.getValue() == null) {
                normalized.put(key, nv);
            }
        }
        if (!errors.isEmpty()) {
            Map<String, Object> out = err("validation_failed", "配置校验失败，未写入任何更改（配置文件保持不变）");
            out.put("errors", errors);
            json(resp, 400, out);
            return;
        }
        List<String> changed = new ArrayList<>();
        List<String> restartRequired = new ArrayList<>();
        List<String> hotKeys = new ArrayList<>();
        for (Map.Entry<String, Object> e : normalized.entrySet()) {
            String key = e.getKey();
            Object nv = e.getValue();
            Object old = freshValue(flat, FIELD_BY_KEY.get(key));
            if (Objects.equals(old, nv)) {
                continue;
            }
            if (!setPath(root, key, nv)) {
                errors.add("无法写入配置路径（结构不匹配）：" + key);
                continue;
            }
            changed.add(key);
            Map<String, Object> f = FIELD_BY_KEY.get(key);
            if (EFFECT_HOT.equals(f.get("effect"))) {
                hotKeys.add(key);
            } else {
                restartRequired.add(key);
            }
        }
        if (!errors.isEmpty()) {
            Map<String, Object> out = err("write_failed", "部分配置无法写入，未保存任何更改");
            out.put("errors", errors);
            json(resp, 400, out);
            return;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("saved", changed.size());
        out.put("changed", changed);
        out.put("restartRequired", restartRequired);
        out.put("hotKeys", hotKeys);
        List<String> hotApplied = new ArrayList<>();
        List<Map<String, Object>> hotPending = new ArrayList<>();
        if (changed.isEmpty()) {
            out.put("message", "没有实际变化（提交值与当前配置相同）。");
            out.put("hotApplied", hotApplied);
            out.put("hotPending", hotPending);
            setAuditDetail(req, "saved=0,noop=true");
            json(resp, 200, out);
            return;
        }
        writeConfigAtomically(root);
        out.put("writtenAt", TS.format(Instant.now()));

        // 即时项：若提供了管理面 token 则顺手热应用（WAF 控制面 → state.json）；否则提示待应用。
        String token = req.getHeader("X-OWC-Token");
        if (hotKeys.isEmpty()) {
            out.put("hotApplied", hotApplied);
            out.put("hotPending", hotPending);
        } else if (token == null || token.isBlank()) {
            for (String k : hotKeys) {
                hotPending.add(Map.of("key", k, "reason", "未连接管理面（未提供 token）"));
            }
        } else {
            List<String> applyErrors = new ArrayList<>();
            applyHotWaf(token.trim(), normalized, hotKeys, hotApplied, applyErrors);
            for (String k : hotKeys) {
                if (!hotApplied.contains(k)) {
                    hotPending.add(Map.of("key", k, "reason", applyErrors.isEmpty() ? "热应用失败（管理面未接受）" : String.join("；", applyErrors)));
                }
            }
        }
        out.put("hotApplied", hotApplied);
        out.put("hotPending", hotPending);
        // 重新读取：给出写后摘要（重启项仍未生效）
        Map<String, Object> freshFlat = flatten(root, "", new LinkedHashMap<>());
        out.put("wafEffectiveHint", "waf.enabled/waf.mode 的即时生效以 conf/waf/state.json 为准（控制面写入）；server.json 是下次启动的默认值。");
        if (!restartRequired.isEmpty()) {
            out.put("message", "已写入 conf/server.json（备份 server.json.bak）。其中 " + restartRequired.size()
                    + " 项需重启生效（bin/owc restart）；" + hotKeys.size() + " 项为 WAF 即时项"
                    + (hotPending.isEmpty() && !hotKeys.isEmpty() ? "（已通过管理面即时应用）" : "（见 hotPending）") + "。");
        } else {
            out.put("message", "已写入 conf/server.json（备份 server.json.bak）；" + (hotPending.isEmpty() ? "即时项已应用。" : "即时项待应用。"));
        }
        out.put("configFile", configPath().toString());
        out.put("configMtimeMs", Files.getLastModifiedTime(configPath()).toMillis());
        setAuditDetail(req, "saved=" + changed.size() + ",changed=" + auditKeys(changed)
                + ",hotApplied=" + hotApplied.size() + ",restartRequired=" + restartRequired.size());
        json(resp, 200, out);
    }

    private void applyHotWaf(String token, Map<String, Object> normalized, List<String> hotKeys,
                             List<String> applied, List<String> errors) {
        if (hotKeys.contains("waf.mode")) {
            Object mv = normalized.get("waf.mode");
            MgmtResult r = mgmtCall(token, "POST", "/api/v1/waf/mode", Map.of("mode", String.valueOf(mv)));
            if (r.status >= 200 && r.status < 300) {
                applied.add("waf.mode");
            } else {
                errors.add("waf.mode 热应用失败（HTTP " + r.status + "）");
            }
        }
        if (hotKeys.contains("waf.enabled")) {
            boolean enabled = Boolean.TRUE.equals(normalized.get("waf.enabled"));
            MgmtResult r = mgmtCall(token, "POST", enabled ? "/api/v1/waf/enable" : "/api/v1/waf/disable", null);
            if (r.status >= 200 && r.status < 300) {
                applied.add("waf.enabled");
            } else {
                errors.add("waf.enabled 热应用失败（HTTP " + r.status + "）");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Object readJsonBody(HttpServletRequest req) throws IOException {
        try (InputStream in = req.getInputStream()) {
            String body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            if (body.isBlank()) {
                return null;
            }
            return MAPPER.readValue(body, Object.class);
        } catch (Exception e) {
            return null;
        }
    }

    private static Object normalize(Map<String, Object> field, Object raw, List<String> errors) {
        String key = String.valueOf(field.get("key"));
        String label = String.valueOf(field.get("label"));
        String type = String.valueOf(field.get("type"));
        Object def = field.get("def");
        if (raw == null) {
            if (def == null) {
                errors.add(label + "（" + key + "）：不能为空");
            }
            return null;
        }
        switch (type) {
            case "bool" -> {
                if (raw instanceof Boolean) {
                    return raw;
                }
                if (raw instanceof String s && ("true".equalsIgnoreCase(s) || "false".equalsIgnoreCase(s))) {
                    return Boolean.parseBoolean(s);
                }
                errors.add(label + "（" + key + "）：需要 true / false");
                return null;
            }
            case "int" -> {
                Long lv = null;
                if (raw instanceof Number n) {
                    lv = n.longValue();
                    if (n instanceof Double || n instanceof Float) {
                        errors.add(label + "（" + key + "）：需要整数");
                        return null;
                    }
                } else if (raw instanceof String s && s.matches("-?\\d+")) {
                    try {
                        lv = Long.parseLong(s.trim());
                    } catch (NumberFormatException ignored) {
                        // fallthrough
                    }
                }
                if (lv == null) {
                    errors.add(label + "（" + key + "）：需要整数");
                    return null;
                }
                if (field.get("min") instanceof Number min && lv < min.longValue()) {
                    errors.add(label + "（" + key + "）：不能小于 " + min);
                    return null;
                }
                if (field.get("max") instanceof Number max && lv > max.longValue()) {
                    errors.add(label + "（" + key + "）：不能大于 " + max);
                    return null;
                }
                if (lv < Integer.MIN_VALUE || lv > Integer.MAX_VALUE) {
                    errors.add(label + "（" + key + "）：超出 int 范围");
                    return null;
                }
                return lv.intValue();
            }
            case "enum" -> {
                if (!(raw instanceof String s)) {
                    errors.add(label + "（" + key + "）：需要字符串枚举值");
                    return null;
                }
                @SuppressWarnings("unchecked")
                List<Object> opts = (List<Object>) field.get("options");
                if (opts != null && opts.stream().noneMatch(o -> String.valueOf(o).equals(s))) {
                    errors.add(label + "（" + key + "）：可选值 " + opts + "，收到 " + s);
                    return null;
                }
                return s;
            }
            case "stringList" -> {
                List<String> list = new ArrayList<>();
                if (raw instanceof List<?> l) {
                    for (Object o : l) {
                        if (o instanceof String s) {
                            list.add(s);
                        } else {
                            errors.add(label + "（" + key + "）：列表元素必须为字符串");
                            return null;
                        }
                    }
                } else if (raw instanceof String s) {
                    for (String part : s.split("[,\\n]")) {
                        String t = part.trim();
                        if (!t.isEmpty()) {
                            list.add(t);
                        }
                    }
                } else {
                    errors.add(label + "（" + key + "）：需要字符串列表或逗号分隔字符串");
                    return null;
                }
                return list;
            }
            default -> {
                if (raw instanceof String s) {
                    if ("management.usersFile".equals(key)) {
                        String pathError = validateUsersFilePath(s);
                        if (pathError != null) {
                            errors.add(label + "（" + key + "）：" + pathError);
                            return null;
                        }
                    }
                    return s;
                }
                errors.add(label + "（" + key + "）：需要字符串");
                return null;
            }
        }
    }

    /**
     * management.usersFile 路径安全校验（OWC-ADMIN-SCHEMA P2）：支持相对 OWC_HOME / 绝对路径（与
     * ManagementConfig.resolveUsersFile 一致），但拒绝空路径与 {@code ..} 目录穿越；相对路径解析后
     * 不得越出 OWC_HOME。启动/源码对 usersFile 仅做 Path 解析（无遍历限制），管理台表单取更严格的
     * 保存侧约束；raw JSON 面板仍按原文语义。
     */
    private static String validateUsersFilePath(String value) {
        if (value == null || value.isBlank()) {
            return "路径不能为空";
        }
        Path p;
        try {
            p = Path.of(value);
        } catch (InvalidPathException e) {
            return "路径非法：" + e.getReason();
        }
        for (Path part : p) {
            if ("..".equals(part.toString())) {
                return "路径不能包含 ..（防目录穿越）";
            }
        }
        if (!p.isAbsolute()) {
            Path base = home();
            if (!base.resolve(p).normalize().startsWith(base)) {
                return "相对路径不能越出 OWC_HOME";
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ POST: management proxy

    @SuppressWarnings("unchecked")
    private void proxyMgmt(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        Object parsed = readJsonBody(req);
        if (!(parsed instanceof Map)) {
            json(resp, 400, err("bad_request", "请求体必须是 JSON 对象：{\"method\":\"GET|POST\",\"path\":\"/api/v1/...\",\"body\":{...}}"));
            return;
        }
        Map<String, Object> body = (Map<String, Object>) parsed;
        String method = String.valueOf(body.getOrDefault("method", "GET")).toUpperCase();
        String path = String.valueOf(body.getOrDefault("path", ""));
        if (!("GET".equals(method) || "POST".equals(method))) {
            json(resp, 400, err("bad_request", "仅支持 GET / POST"));
            return;
        }
        if (!path.startsWith("/api/v1/")) {
            json(resp, 400, err("bad_request", "只允许代理 /api/v1/* 管理面路径"));
            return;
        }
        String token = req.getHeader("X-OWC-Token");
        if (token == null || token.isBlank()) {
            json(resp, 401, err("token_required", "需要管理面 Bearer token（在页面「即时操作 → 管理面连接」输入；用 bin/owc-cli user-add --name admin --roles admin 生成）"));
            return;
        }
        MgmtResult r = mgmtCall(token.trim(), method, path, body.get("body"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", r.status >= 200 && r.status < 300);
        out.put("status", r.status);
        out.put("data", r.data);
        json(resp, 200, out);
    }

    private HttpClient client() {
        HttpClient c = http;
        if (c == null) {
            synchronized (this) {
                if (http == null) {
                    http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
                }
                c = http;
            }
        }
        return c;
    }

    private static int mgmtPort() {
        try {
            Map<String, Object> flat = flatten(readConfigTree(), "", new LinkedHashMap<>());
            Object p = flat.get("management.port");
            if (p instanceof Number n) {
                return n.intValue();
            }
            if (p instanceof String s) {
                return Integer.parseInt(s.trim());
            }
        } catch (Exception ignored) {
            // fall through
        }
        return 9080;
    }

    private MgmtResult mgmtCall(String token, String method, String path, Object bodyObj) {
        try {
            String url = "http://127.0.0.1:" + mgmtPort() + path;
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20));
            if ("POST".equals(method)) {
                String jsonBody = bodyObj == null ? "{}" : MAPPER.writeValueAsString(bodyObj);
                b.header("Content-Type", "application/json");
                b.POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
            } else {
                b.GET();
            }
            if (token != null && !token.isBlank()) {
                b.header("Authorization", "Bearer " + token.trim());
            }
            b.header("Accept", "application/json");
            HttpResponse<String> r = client().send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            Object data;
            try {
                data = r.body() == null || r.body().isBlank() ? null : MAPPER.readValue(r.body(), Object.class);
            } catch (Exception e) {
                data = r.body();
            }
            return new MgmtResult(r.statusCode(), data);
        } catch (Exception e) {
            return new MgmtResult(599, Map.of("error", "management_unreachable", "message", String.valueOf(e.getMessage())));
        }
    }

    private record MgmtResult(int status, Object data) {
    }

    // ------------------------------------------------------------------ 2026-12-26：multipart WAR 上传
    // POST /admin-console/api/applications/upload
    //   multipart/form-data 原样转发 → 管理面 POST /api/v1/applications（Bearer token 取自 X-OWC-Token）。
    //   守卫：仅 loopback（非回环 HTTP → 403）、admin token（无 → 401、不足 → 403）、multipart/form-data（否则 415）；
    //   请求体上限 64 MiB（与管理面一致；业务连接器 limits.maxRequestBodySize 默认 10 MiB 会更早生效 → 需调大并重启）。
    //   文件名字段（file|war，<name>.war）与部署语义 / 错误由管理面校验；返回 {ok,status,data}（与 /api/mgmt 同形）。

    /** 读取原始请求体（有界；超过 maxBytes → null）。 */
    private static byte[] readRawBytes(HttpServletRequest req, int maxBytes) throws IOException {
        try (InputStream in = req.getInputStream()) {
            byte[] b = in.readNBytes(maxBytes + 1);
            return b.length > maxBytes ? null : b;
        }
    }

    /**
     * POST /api/applications/upload：读取 multipart 原始字节 + 原 Content-Type → 转发管理面
     * {@code POST /api/v1/applications}（带 {@code Authorization: Bearer <token>}）→ {@code {ok,status,data}}。
     */
    private void uploadApplication(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        byte[] body = readRawBytes(req, MAX_UPLOAD_BYTES);
        if (body == null) {
            json(resp, 413, err("payload_too_large",
                    "WAR 上传过大：上限 " + MAX_UPLOAD_BYTES + " 字节（64 MiB，与管理面一致）"));
            return;
        }
        if (body.length == 0) {
            json(resp, 400, err("bad_request",
                    "空上传请求体：需要 multipart/form-data，字段 file（文件名 <name>.war）"));
            return;
        }
        String token = req.getHeader(TOKEN_HEADER);
        MgmtResult r = mgmtUpload(token == null ? "" : token.trim(), req.getContentType(), body);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", r.status >= 200 && r.status < 300);
        out.put("status", r.status);
        out.put("data", r.data);
        if (Boolean.TRUE.equals(out.get("ok")) && r.data instanceof Map<?, ?> dm) {
            setAuditDetail(req, "uploaded=" + str(dm.get("uploaded"), "?")
                    + ",contextPath=" + str(dm.get("contextPath"), "?")
                    + ",state=" + str(dm.get("state"), "?")
                    + ",size=" + str(dm.get("size"), "?"));
        } else {
            // HTTP 仍是 200（与 /api/mgmt 同形的包装），但管理面拒绝了部署 → 2026-12-26 第四轮：记失败审计
            // （AUDIT_FAILED_ATTR 标记 + detail 标记 result=failed；不记敏感值）。
            req.setAttribute(AUDIT_FAILED_ATTR, Boolean.TRUE);
            String code = r.data instanceof Map<?, ?> dm ? str(dm.get("error"), "") : "";
            setAuditDetail(req, "result=failed,uploadStatus=" + r.status
                    + (code.isEmpty() ? "" : ",error=" + code));
        }
        json(resp, 200, out);
    }

    /** 把 multipart 请求体原样转发给管理面 POST /api/v1/applications（保留 Content-Type/boundary，带 Bearer token）。 */
    private MgmtResult mgmtUpload(String token, String contentType, byte[] body) {
        try {
            String url = "http://127.0.0.1:" + mgmtPort() + "/api/v1/applications";
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(120));
            b.header("Content-Type", contentType);
            b.header("Accept", "application/json");
            if (token != null && !token.isBlank()) {
                b.header("Authorization", "Bearer " + token.trim());
            }
            b.POST(HttpRequest.BodyPublishers.ofByteArray(body));
            HttpResponse<String> r = client().send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            Object data;
            try {
                data = r.body() == null || r.body().isBlank() ? null : MAPPER.readValue(r.body(), Object.class);
            } catch (Exception e) {
                data = r.body();
            }
            return new MgmtResult(r.statusCode(), data);
        } catch (Exception e) {
            return new MgmtResult(599, Map.of("error", "management_unreachable", "message", String.valueOf(e.getMessage())));
        }
    }

    // ==================================================================
    // 2026-12-25 增强：108 字段之外的额外面板
    //   1) 原始 JSON 编辑：GET/POST /api/config/raw（未脱敏原文仅 admin 可读；保存前 JSON 语法 + 轻量结构校验）
    //   2) 配置回滚：GET /api/config/backups、POST /api/config/rollback（server.json.bak + 时间戳备份）
    //   3) WAF 排除项：GET/POST /api/waf/exclusions（沿用 conf/waf/exclusions.json 格式；保存后尝试 waf reload）
    //   4) TLS 证书：GET/POST /api/config/tls（connectors[0].tls；口令脱敏/*** 保持；按 TlsContextFactory 校验）
    // 这些 API 都不改变 SCHEMA 的 12 组 108 字段计数（2026-12-26：新增 http2 组；2026-12-30：P2 追加 16 键）。
    // ==================================================================

    private static String readBodyText(HttpServletRequest req, int maxBytes) throws IOException {
        try (InputStream in = req.getInputStream()) {
            byte[] b = in.readNBytes(maxBytes + 1);
            if (b.length > maxBytes) {
                return null;
            }
            return new String(b, StandardCharsets.UTF_8);
        }
    }

    private static String shortError(Throwable e) {
        String s = e == null ? null : e.getMessage();
        if (s == null || s.isBlank()) {
            return e == null ? "unknown" : e.getClass().getSimpleName();
        }
        s = s.replace('\n', ' ').replace('\r', ' ').trim();
        return s.length() > 240 ? s.substring(0, 240) + "…" : s;
    }

    /** 叶子路径扁平化后的差异（新增/删除/修改的键；不返回任何值，避免把敏感值写进响应）。 */
    private static List<String> diffKeys(Map<String, Object> oldFlat, Map<String, Object> newFlat) {
        Set<String> keys = new TreeSet<>();
        keys.addAll(oldFlat.keySet());
        keys.addAll(newFlat.keySet());
        List<String> changed = new ArrayList<>();
        for (String k : keys) {
            if (!Objects.equals(oldFlat.get(k), newFlat.get(k))) {
                changed.add(k);
            }
        }
        return changed;
    }

    private static String validateRawStructure(Map<String, Object> root) {
        for (String section : List.of("server", "engine", "host", "limits", "session", "management",
                "accessLog", "jsp", "websocket", "waf")) {
            Object v = root.get(section);
            if (v != null && !(v instanceof Map)) {
                return "顶层键 " + section + " 必须是 JSON 对象";
            }
        }
        Object conns = root.get("connectors");
        if (conns != null) {
            if (!(conns instanceof List<?> l) || l.isEmpty()) {
                return "connectors 必须是非空数组（connectors[0] 为连接器对象）";
            }
            if (!(l.get(0) instanceof Map)) {
                return "connectors[0] 必须是 JSON 对象";
            }
            Object tls = ((Map<?, ?>) l.get(0)).get("tls");
            if (tls != null && !(tls instanceof Map)) {
                return "connectors[0].tls 必须是 JSON 对象";
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ raw JSON

    private void getRawConfig(HttpServletResponse resp) throws IOException {
        Path cf = configPath();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("configFile", cf.toString());
        out.put("redacted", false);
        out.put("secretNotice", "本接口返回未脱敏的原始配置（含真实密码/密钥），仅 admin 角色 token 可读取；请勿分享本页内容。");
        boolean exists = Files.isRegularFile(cf);
        out.put("exists", exists);
        out.put("mtimeMs", exists ? fileMtime(cf) : 0L);
        out.put("size", exists ? fileSize(cf) : 0L);
        if (exists) {
            try {
                Map<String, Object> root = readConfigTree();
                out.put("raw", PRETTY.writeValueAsString(root) + "\n");
                out.put("topLevelKeys", new ArrayList<>(root.keySet()));
            } catch (IOException | RuntimeException e) {
                json(resp, 409, err("config_unreadable", "无法读取 / 解析 conf/server.json：" + shortError(e)));
                return;
            }
        } else {
            out.put("raw", "");
        }
        jsonNoStore(resp, 200, out);
    }

    @SuppressWarnings("unchecked")
    private void saveRawConfig(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String bodyText = readBodyText(req, MAX_RAW_BODY);
        if (bodyText == null) {
            json(resp, 413, err("payload_too_large", "请求体过大（上限 " + MAX_RAW_BODY + " 字节）"));
            return;
        }
        Object parsedBody;
        try {
            parsedBody = MAPPER.readValue(bodyText, Object.class);
        } catch (Exception e) {
            json(resp, 400, err("bad_request", "请求体必须是 JSON 对象：{\"raw\": \"<server.json 文本>\"}"));
            return;
        }
        if (!(parsedBody instanceof Map<?, ?> bm) || !(bm.get("raw") instanceof String rawText)) {
            json(resp, 400, err("bad_request", "缺少 raw 字符串：{\"raw\": \"<server.json 文本>\"}"));
            return;
        }
        if (rawText.isBlank()) {
            json(resp, 400, err("invalid_json", "raw 为空：未写入任何内容"));
            return;
        }
        Object parsed;
        try {
            parsed = MAPPER.readValue(rawText, Object.class);
        } catch (JsonProcessingException e) {
            Map<String, Object> out = err("invalid_json", "JSON 语法错误，未写入任何内容：" + e.getOriginalMessage());
            if (e.getLocation() != null) {
                out.put("line", e.getLocation().getLineNr());
                out.put("column", e.getLocation().getColumnNr());
            }
            json(resp, 400, out);
            return;
        } catch (Exception e) {
            json(resp, 400, err("invalid_json", "JSON 解析失败，未写入任何内容：" + shortError(e)));
            return;
        }
        if (!(parsed instanceof Map<?, ?> pm)) {
            json(resp, 400, err("invalid_json", "根节点必须是 JSON 对象（{...}），未写入任何内容"));
            return;
        }
        Map<String, Object> root = (Map<String, Object>) pm;
        String structErr = validateRawStructure(root);
        if (structErr != null) {
            json(resp, 400, err("invalid_config_structure", "结构校验失败，未写入任何内容：" + structErr));
            return;
        }
        Map<String, Object> oldRoot;
        try {
            oldRoot = readConfigTree();
        } catch (IOException e) {
            json(resp, 409, err("config_unreadable", "无法读取当前配置（无法比对/备份）：" + shortError(e)));
            return;
        }
        List<String> changed = diffKeys(flatten(oldRoot, "", new LinkedHashMap<>()), flatten(root, "", new LinkedHashMap<>()));
        List<String> restartKeys = new ArrayList<>();
        List<String> hotKeys = new ArrayList<>();
        for (String k : changed) {
            if ("waf.enabled".equals(k) || "waf.mode".equals(k)) {
                hotKeys.add(k);
            } else {
                restartKeys.add(k);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("configFile", configPath().toString());
        if (changed.isEmpty()) {
            out.put("rawSaved", false);
            out.put("saved", 0);
            out.put("changed", List.of());
            out.put("restartRequired", false);
            out.put("restartKeys", List.of());
            out.put("hotKeys", List.of());
            out.put("hotApplied", List.of());
            out.put("hotPending", List.of());
            out.put("message", "没有实际变化（提交的 JSON 与当前配置一致）；未写入文件。");
            setAuditDetail(req, "rawSaved=false,saved=0,noop=true");
            json(resp, 200, out);
            return;
        }
        writeConfigAtomically(root);
        out.put("rawSaved", true);
        out.put("saved", changed.size());
        out.put("changed", changed);
        out.put("restartRequired", !restartKeys.isEmpty());
        out.put("restartKeys", restartKeys);
        out.put("hotKeys", hotKeys);
        out.put("writtenAt", TS.format(Instant.now()));
        List<String> hotApplied = new ArrayList<>();
        List<Map<String, Object>> hotPending = new ArrayList<>();
        if (!hotKeys.isEmpty()) {
            String token = req.getHeader(TOKEN_HEADER);
            Map<String, Object> normalized = new LinkedHashMap<>();
            Map<String, Object> newFlat = flatten(root, "", new LinkedHashMap<>());
            for (String k : hotKeys) {
                normalized.put(k, newFlat.get(k));
            }
            List<String> applyErrors = new ArrayList<>();
            applyHotWaf(token == null ? "" : token.trim(), normalized, hotKeys, hotApplied, applyErrors);
            for (String k : hotKeys) {
                if (!hotApplied.contains(k)) {
                    hotPending.add(Map.of("key", k,
                            "reason", applyErrors.isEmpty() ? "热应用失败（管理面未接受）" : String.join("；", applyErrors)));
                }
            }
        }
        out.put("hotApplied", hotApplied);
        out.put("hotPending", hotPending);
        out.put("backupFile", configPath().resolveSibling(configPath().getFileName() + ".bak").toString());
        out.put("configMtimeMs", Files.getLastModifiedTime(configPath()).toMillis());
        setAuditDetail(req, "rawSaved=true,saved=" + changed.size() + ",changed=" + auditKeys(changed)
                + ",restartRequired=" + !restartKeys.isEmpty());
        if (restartKeys.isEmpty()) {
            out.put("message", "已写入 conf/server.json（备份 server.json.bak）。仅 WAF 即时项变更（"
                    + String.join("、", hotKeys) + "）；即时应用结果见 hotApplied / hotPending。");
        } else {
            out.put("message", "已写入 conf/server.json（备份 server.json.bak）。共 " + changed.size() + " 项变化，其中 "
                    + restartKeys.size() + " 项需重启生效（bin/owc restart）"
                    + (hotKeys.isEmpty() ? "。" : "；" + hotKeys.size() + " 项 WAF 即时项见 hotApplied / hotPending。"));
        }
        json(resp, 200, out);
    }

    // ------------------------------------------------------------------ backups / rollback

    private static Map<String, Object> backupEntry(Path p, String kind, String label) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", p.getFileName().toString());
        m.put("kind", kind);
        m.put("label", label);
        m.put("size", fileSize(p));
        m.put("mtimeMs", fileMtime(p));
        m.put("mtime", TS.format(Instant.ofEpochMilli(fileMtime(p))));
        return m;
    }

    private Map<String, Object> backupsPayload() {
        Path cf = configPath();
        Path dir = cf.getParent();
        List<Map<String, Object>> list = new ArrayList<>();
        Path bak = cf.resolveSibling(cf.getFileName() + ".bak");
        if (Files.isRegularFile(bak)) {
            list.add(backupEntry(bak, "previous", "上一版（最近一次写入前）"));
        }
        for (Path p : timestampedBackups(cf)) {
            list.add(backupEntry(p, "timestamped", "时间戳备份"));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("configFile", cf.toString());
        out.put("dir", dir == null ? "" : dir.toString());
        out.put("backups", list);
        out.put("maxTimestamped", MAX_TIMESTAMP_BACKUPS);
        boolean exists = Files.isRegularFile(cf);
        Map<String, Object> cur = new LinkedHashMap<>();
        cur.put("exists", exists);
        cur.put("size", exists ? fileSize(cf) : 0L);
        cur.put("mtimeMs", exists ? fileMtime(cf) : 0L);
        cur.put("mtime", exists ? TS.format(Instant.ofEpochMilli(fileMtime(cf))) : "-");
        out.put("current", cur);
        out.put("note", "server.json.bak = 最近一次写入前的上一版；server.json.bak-<时间戳> = 每次写入前快照（保留最近 "
                + MAX_TIMESTAMP_BACKUPS + " 份）。回滚会把当前 server.json 先备份为 server.json.bak + 时间戳快照，再原子替换为所选备份。");
        // 2026-12-26：同时返回 WAF 排除项（exclusions.json）的备份列表；回滚 server.json 可选联动恢复。
        Map<String, Object> excl = exclusionsBackupsPayload();
        out.put("exclusions", excl);
        out.put("exclusionsBackups", excl.get("backups"));
        return out;
    }

    /**
     * WAF 排除项备份列表（2026-12-26）：{@code exclusions.json.bak}（上一版）+ {@code exclusions.json.bak-<时间戳>}
     * 时间戳快照（最近 {@link #MAX_TIMESTAMP_BACKUPS} 份）；与 {@link #backupsPayload()} 的 server 备份同形。
     */
    private static Map<String, Object> exclusionsBackupsPayload() {
        Path p = exclusionsFilePath();
        Path dir = p.getParent();
        List<Map<String, Object>> list = new ArrayList<>();
        Path bak = p.resolveSibling(p.getFileName() + ".bak");
        if (Files.isRegularFile(bak)) {
            list.add(backupEntry(bak, "previous", "上一版（最近一次保存前）"));
        }
        for (Path b : timestampedBackups(p)) {
            list.add(backupEntry(b, "timestamped", "时间戳快照"));
        }
        Map<String, Object> ex = new LinkedHashMap<>();
        ex.put("ok", true);
        ex.put("path", p.toString());
        ex.put("dir", dir == null ? "" : dir.toString());
        boolean exists = Files.isRegularFile(p);
        ex.put("exists", exists);
        ex.put("backups", list);
        ex.put("count", list.size());
        ex.put("maxTimestamped", MAX_TIMESTAMP_BACKUPS);
        Map<String, Object> cur = new LinkedHashMap<>();
        cur.put("exists", exists);
        cur.put("size", exists ? fileSize(p) : 0L);
        cur.put("mtimeMs", exists ? fileMtime(p) : 0L);
        cur.put("mtime", exists ? TS.format(Instant.ofEpochMilli(fileMtime(p))) : "-");
        ex.put("current", cur);
        ex.put("note", "exclusions.json.bak = 最近一次保存前的上一版；exclusions.json.bak-<时间戳> = 每次保存前快照（保留最近 "
                + MAX_TIMESTAMP_BACKUPS + " 份）。可在回滚面板单独恢复排除项快照，或在回滚 server.json 时传 "
                + "includeExclusions / exclusionsFrom 联动恢复。");
        return ex;
    }

    /** 从 server.json 备份名提取时间戳（server.json.bak-<yyyyMMdd-HHmmss>[-N] → yyyyMMdd-HHmmss；.bak → null）。 */
    private static String backupStampOf(String serverBackupName) {
        if (serverBackupName == null || !serverBackupName.startsWith("server.json.bak-")) {
            return null;
        }
        Matcher m = BACKUP_STAMP_SUFFIX.matcher(serverBackupName.substring("server.json.bak-".length()));
        return m.matches() ? m.group(1) : null;
    }

    @SuppressWarnings("unchecked")
    private void rollbackConfig(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String bodyText = readBodyText(req, 64 * 1024);
        Map<String, Object> body;
        if (bodyText == null || bodyText.isBlank()) {
            body = Map.of();
        } else {
            Object parsed;
            try {
                parsed = MAPPER.readValue(bodyText, Object.class);
            } catch (Exception e) {
                json(resp, 400, err("bad_request", "请求体必须是 JSON 对象：{\"from\": \"server.json.bak\"}"));
                return;
            }
            if (!(parsed instanceof Map<?, ?> pm)) {
                json(resp, 400, err("bad_request", "请求体必须是 JSON 对象：{\"from\": \"server.json.bak\"}"));
                return;
            }
            body = (Map<String, Object>) pm;
        }
        String from = "server.json.bak";
        if (body.get("from") != null) {
            if (!(body.get("from") instanceof String fs)) {
                json(resp, 400, err("invalid_backup", "from 必须是备份文件名（server.json.bak 或 server.json.bak-<yyyyMMdd-HHmmss>）"));
                return;
            }
            from = fs.trim();
        }
        if (!ROLLBACK_NAME.matcher(from).matches()) {
            json(resp, 400, err("invalid_backup", "备份名非法：只允许 server.json.bak 或 server.json.bak-<yyyyMMdd-HHmmss>（不接受路径）"));
            return;
        }
        Path cf = configPath();
        Path cfDir = cf.getParent();
        Path src = cf.resolveSibling(from).normalize();
        if (cfDir == null || !Objects.equals(src.getParent(), cfDir) || !Files.isRegularFile(src)) {
            json(resp, 404, err("backup_not_found", "备份不存在：" + from));
            return;
        }
        // 安全治理（CodeQL java/path-injection #2）：from 已由 ROLLBACK_NAME 白名单约束为「备份文件名」，
        // 这里再做纵深防御——把目录与候选备份解析为真实路径（消解符号链接/..），并校验真实路径仍位于
        // 配置文件的同目录内；备份文件只能是 server.json.bak* 且必须与 server.json 同目录。
        Path realDir = null;
        Path realSrc = null;
        try {
            realDir = cfDir.toRealPath();
            realSrc = src.toRealPath();
        } catch (IOException ignored) {
            // 目录/备份不存在或不可解析 → 按「备份不存在」处理（与既有 404 语义一致）
        }
        if (realDir == null || realSrc == null || !realSrc.startsWith(realDir)
                || !realDir.equals(realSrc.getParent()) || !Files.isRegularFile(realSrc)) {
            json(resp, 404, err("backup_not_found", "备份不存在：" + from));
            return;
        }
        src = realSrc;
        // ---- 2026-12-26：exclusions 联动恢复参数。默认不传 → 行为与既有完全一致（只回滚 server.json）----
        boolean includeExclusions = false;
        Object incObj = body.get("includeExclusions");
        if (incObj != null) {
            if (incObj instanceof Boolean ib) {
                includeExclusions = ib;
            } else if (incObj instanceof String is
                    && ("true".equalsIgnoreCase(is.trim()) || "false".equalsIgnoreCase(is.trim()))) {
                includeExclusions = "true".equalsIgnoreCase(is.trim());
            } else {
                json(resp, 400, err("bad_request", "includeExclusions 必须是布尔值 true/false"));
                return;
            }
        }
        String exclusionsFrom = null;
        if (body.get("exclusionsFrom") != null) {
            if (!(body.get("exclusionsFrom") instanceof String efs) || efs.isBlank()) {
                json(resp, 400, err("invalid_exclusions_backup",
                        "exclusionsFrom 必须是排除项备份文件名（exclusions.json.bak 或 exclusions.json.bak-<yyyyMMdd-HHmmss>）"));
                return;
            }
            exclusionsFrom = efs.trim();
            if (!EXCL_BACKUP_NAME.matcher(exclusionsFrom).matches()) {
                json(resp, 400, err("invalid_exclusions_backup",
                        "排除项备份名非法：只允许 exclusions.json.bak 或 exclusions.json.bak-<yyyyMMdd-HHmmss>（不接受路径）"));
                return;
            }
            includeExclusions = true;
        }
        // 在写任何文件之前先解析 / 校验两边的备份（校验失败 → 400，两个文件都不动）。
        Path exPath = includeExclusions ? exclusionsFilePath() : null;
        Path exSrc = null;
        String exName = null;
        Map<String, Object> exDoc = null;
        String exRestoreSkipped = null;
        if (exPath != null) {
            Path exDir = exPath.getParent();
            if (exclusionsFrom != null) {
                exName = exclusionsFrom;
                exSrc = exPath.resolveSibling(exName).normalize();
                if (!Objects.equals(exSrc.getParent(), exDir) || !Files.isRegularFile(exSrc)) {
                    json(resp, 404, err("exclusions_backup_not_found", "排除项备份不存在：" + exName));
                    return;
                }
            } else {
                // 优先同刻快照：server.json.bak-<stamp> → exclusions.json.bak-<stamp>；
                // 找不到时回退上一版 exclusions.json.bak（server.json.bak 本身就是「上一版」语义）。
                List<String> candidates = new ArrayList<>();
                String stamp = backupStampOf(from);
                if (stamp != null) {
                    candidates.add("exclusions.json.bak-" + stamp);
                }
                candidates.add("exclusions.json.bak");
                for (String c : candidates) {
                    Path cand = exPath.resolveSibling(c).normalize();
                    if (Objects.equals(cand.getParent(), exDir) && Files.isRegularFile(cand)) {
                        exName = c;
                        exSrc = cand;
                        break;
                    }
                }
                if (exSrc == null) {
                    exRestoreSkipped = "no_exclusions_snapshot";
                }
            }
            if (exSrc != null) {
                // 安全治理（CodeQL java/path-injection #1）：exclusionsFrom 已由 EXCL_BACKUP_NAME 白名单约束，
                // 自动候选也是固定文件名；这里再校验「真实路径仍在 exclusions.json 同目录内」，
                // 防止符号链接把备份指向目录外（失败按备份不存在 / 无可用快照处理）。
                Path exRealDir = null;
                Path exRealSrc = null;
                try {
                    exRealDir = exDir == null ? null : exDir.toRealPath();
                    exRealSrc = exSrc.toRealPath();
                } catch (IOException ignored) {
                    // 目录/备份不存在或不可解析 → 视为不可用
                }
                if (exRealDir == null || exRealSrc == null || !exRealSrc.startsWith(exRealDir)
                        || !exRealDir.equals(exRealSrc.getParent()) || !Files.isRegularFile(exRealSrc)) {
                    if (exclusionsFrom != null) {
                        json(resp, 404, err("exclusions_backup_not_found", "排除项备份不存在：" + exName));
                        return;
                    }
                    exSrc = null;
                    exName = null;
                    exRestoreSkipped = "no_exclusions_snapshot";
                } else {
                    exSrc = exRealSrc;
                }
            }
            if (exSrc != null) {
                try {
                    Object exParsed = MAPPER.readValue(Files.readString(exSrc, StandardCharsets.UTF_8), Object.class);
                    if (!(exParsed instanceof Map<?, ?> exMap)) {
                        throw new IOException("根节点不是 JSON 对象");
                    }
                    if (exMap.get("rules") != null && !(exMap.get("rules") instanceof List<?>)) {
                        throw new IOException("rules 不是数组");
                    }
                    if (exMap.get("allow") != null && !(exMap.get("allow") instanceof List<?>)) {
                        throw new IOException("allow 不是数组");
                    }
                    exDoc = (Map<String, Object>) exMap;
                } catch (Exception e) {
                    json(resp, 400, err("exclusions_backup_unreadable",
                            "排除项备份不可用（未回滚任何文件）：" + shortError(e)));
                    return;
                }
            }
        }
        Map<String, Object> restoredRoot;
        try {
            String srcText = Files.readString(src, StandardCharsets.UTF_8);
            Object parsed = MAPPER.readValue(srcText, Object.class);
            if (!(parsed instanceof Map<?, ?> pm)) {
                throw new IOException("备份根节点不是 JSON 对象");
            }
            restoredRoot = (Map<String, Object>) pm;
        } catch (Exception e) {
            json(resp, 400, err("backup_unreadable", "备份不可用（无法解析为 JSON 对象）：" + shortError(e)));
            return;
        }
        String structErr = validateRawStructure(restoredRoot);
        if (structErr != null) {
            json(resp, 400, err("backup_unreadable", "备份结构校验失败（未回滚）：" + structErr));
            return;
        }
        Map<String, Object> oldRoot = null;
        try {
            oldRoot = readConfigTree();
        } catch (Exception ignored) {
            // 当前配置不可读时仍允许从备份恢复
        }
        String preSnapshot = backupCurrentFile(cf, from);
        atomicReplaceConfig(cf, PRETTY.writeValueAsString(restoredRoot) + "\n");
        List<String> changed = oldRoot == null ? List.of()
                : diffKeys(flatten(oldRoot, "", new LinkedHashMap<>()), flatten(restoredRoot, "", new LinkedHashMap<>()));
        boolean changedAny = oldRoot == null || !changed.isEmpty();
        // ---- 2026-12-26：联动恢复 WAF 排除项（写前同样备份：.bak + 时间戳快照；随后尝试 waf reload）----
        String exPreSnapshot = null;
        boolean exChanged = false;
        boolean exReloaded = false;
        Integer exReloadStatus = null;
        String exReloadError = null;
        if (exDoc != null) {
            String oldExText = null;
            try {
                oldExText = Files.isRegularFile(exPath) ? Files.readString(exPath, StandardCharsets.UTF_8) : null;
            } catch (IOException ignored) {
                // 当前 exclusions 不可读 → 按有变化处理
            }
            String newExText = PRETTY.writeValueAsString(exDoc) + "\n";
            exChanged = !newExText.equals(oldExText);
            try {
                exPreSnapshot = backupCurrentFile(exPath, exName);
                atomicReplaceConfig(exPath, newExText);
            } catch (IOException e) {
                json(resp, 500, err("exclusions_write_failed",
                        "server.json 已回滚，但 WAF 排除项恢复写盘失败：" + shortError(e)));
                return;
            }
            String token = req.getHeader(TOKEN_HEADER);
            MgmtResult rr = mgmtCall(token == null ? "" : token.trim(), "POST", "/api/v1/waf/reload", null);
            exReloaded = rr.status >= 200 && rr.status < 300;
            exReloadStatus = rr.status;
            if (!exReloaded) {
                if (rr.status == 599) {
                    exReloadError = "管理面不可达（可能 management.enabled=false）";
                } else {
                    String em = rr.data instanceof Map<?, ?> rdm && rdm.get("message") != null
                            ? "：" + rdm.get("message") : "";
                    exReloadError = "HTTP " + rr.status + em;
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("restoredFrom", from);
        out.put("saved", changed.size());
        out.put("changed", changed);
        out.put("restartRequired", changedAny);
        out.put("restartKeys", changed);
        out.put("previousStateBackup", preSnapshot);
        out.put("backupFile", cf.resolveSibling(cf.getFileName() + ".bak").toString());
        out.put("writtenAt", TS.format(Instant.now()));
        out.put("configFile", cf.toString());
        out.put("configMtimeMs", Files.getLastModifiedTime(cf).toMillis());
        out.put("wafHint", "若变更了 waf.enabled / waf.mode，也可在「即时操作」热应用；但 conf/waf/state.json 的运行期覆盖仍优先于 server.json。");
        out.put("exclusionsRequested", exPath != null);
        out.put("exclusionsRestored", exDoc != null);
        out.put("exclusionsFrom", exDoc != null ? exName : null);
        out.put("exclusionsBackup", exPreSnapshot);
        out.put("exclusionsChanged", exChanged);
        out.put("exclusionsReloaded", exReloaded);
        out.put("exclusionsReloadPending", exDoc != null && !exReloaded);
        out.put("exclusionsReloadHttpStatus", exReloadStatus);
        if (exRestoreSkipped != null) {
            out.put("exclusionsRestoreSkipped", exRestoreSkipped);
        }
        if (exReloadError != null) {
            out.put("exclusionsReloadError", exReloadError);
        }
        if (exDoc != null) {
            out.put("wafReloadHint", exReloaded
                    ? "已调用 POST /api/v1/waf/reload 即时重载恢复后的 WAF 排除项。"
                    : "排除项文件已恢复但未重载：" + exReloadError + "；请到「即时操作 → 重载规则」或执行 owc-cli waf reload。");
        }
        StringBuilder msg = new StringBuilder();
        if (!changedAny) {
            msg.append("已从 ").append(from).append(" 重写 conf/server.json；内容与当前配置一致（备份已按写前备份语义更新）。无需重启。");
        } else {
            msg.append("已从 ").append(from).append(" 恢复 conf/server.json（回滚前状态已备份为 server.json.bak 与 ")
                    .append(preSnapshot == null ? "（无当前文件）" : preSnapshot).append("）。")
                    .append(oldRoot == null ? "当前配置此前不可读；" : "共 " + changed.size() + " 项变化；")
                    .append("需重启生效（bin/owc restart）。");
        }
        if (exDoc != null) {
            msg.append(" 已同时恢复 WAF 排除项快照 ").append(exName).append("（写前快照 ")
                    .append(exPreSnapshot == null ? "（此前无文件）" : exPreSnapshot).append("；")
                    .append(exChanged ? "内容有变化" : "内容与当前一致").append("）；")
                    .append(exReloaded ? "已调用 waf reload 即时重载。"
                            : "waf reload 未成功（" + exReloadError + "），请到「即时操作 → 重载规则」或执行 owc-cli waf reload。");
        } else if (exRestoreSkipped != null) {
            msg.append(" 未找到可联动的 exclusions 快照，WAF 排除项保持不变；可稍后单独恢复排除项快照。");
        }
        out.put("message", msg.toString());
        setAuditDetail(req, "restoredFrom=" + from + ",changed=" + changed.size()
                + ",exclusionsRestored=" + (exDoc != null)
                + (exDoc != null ? ",exclusionsFrom=" + exName + ",exclusionsChanged=" + exChanged
                        + ",exclusionsReloaded=" + exReloaded : "")
                + (exRestoreSkipped != null ? ",exclusionsSkipped=" + exRestoreSkipped : ""));
        json(resp, 200, out);
    }

    // ------------------------------------------------------------------ TLS (connectors[0].tls)

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstConnector(Map<String, Object> root) {
        Object conns = root.get("connectors");
        if (conns instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> tlsNode(Map<String, Object> root) {
        Map<String, Object> c0 = firstConnector(root);
        if (c0 == null) {
            return null;
        }
        Object tls = c0.get("tls");
        return tls instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    private static List<String> tlsStringList(Object v) {
        List<String> out = new ArrayList<>();
        if (v instanceof List<?> l) {
            for (Object o : l) {
                if (o != null) {
                    String s = String.valueOf(o).trim();
                    if (!s.isEmpty()) {
                        out.add(s);
                    }
                }
            }
        }
        return out;
    }

    /** 与 TlsContextFactory.isDefaultPassword 保持一致（启动时会被拒绝的口令）。 */
    private static boolean isDefaultTlsPassword(String pw) {
        if (pw == null) {
            return true;
        }
        String l = pw.toLowerCase(Locale.ROOT);
        return l.isEmpty() || l.equals("changeit") || l.equals("password") || l.equals("secret")
                || l.equals("owc") || l.equals("123456");
    }

    private static List<String> parseTlsStringList(Object v, String field, List<String> errors) {
        List<String> out = new ArrayList<>();
        if (v == null) {
            return out;
        }
        if (v instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof String s) {
                    String t = s.trim();
                    if (!t.isEmpty()) {
                        out.add(t);
                    }
                } else {
                    errors.add(field + " 列表元素必须为字符串");
                    return null;
                }
            }
            return out;
        }
        if (v instanceof String s) {
            for (String part : s.split("[,\\n]")) {
                String t = part.trim();
                if (!t.isEmpty()) {
                    out.add(t);
                }
            }
            return out;
        }
        errors.add(field + " 需要字符串数组或逗号分隔字符串");
        return null;
    }

    private static void tlsWarningsForPath(Path ksPath, List<String> warnings) {
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(ksPath);
            if (perms.contains(PosixFilePermission.GROUP_READ) || perms.contains(PosixFilePermission.GROUP_WRITE)
                    || perms.contains(PosixFilePermission.OTHERS_READ) || perms.contains(PosixFilePermission.OTHERS_WRITE)) {
                warnings.add("keystore 文件权限较宽（同组/其他用户可读），建议 chmod 600：" + ksPath);
            }
        } catch (Exception ignored) {
            // 非 POSIX 文件系统：跳过
        }
    }

    private Map<String, Object> tlsPayload() throws IOException {
        Path cf = configPath();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("configFile", cf.toString());
        out.put("group", "108 字段之外额外面板（connectors[0].tls，不属于 108 字段 schema）");
        Map<String, Object> root = readConfigTree();
        Map<String, Object> tls = tlsNode(root);
        String keyStore = tls == null ? "" : str(tls.get("keyStore"), "").trim();
        String type = tls == null ? "PKCS12" : str(tls.get("keyStoreType"), "PKCS12").trim();
        if (type.isEmpty()) {
            type = "PKCS12";
        }
        String storePwd = tls == null || tls.get("keyStorePassword") == null ? null : String.valueOf(tls.get("keyStorePassword"));
        String keyPwd = tls == null || tls.get("keyPassword") == null ? null : String.valueOf(tls.get("keyPassword"));
        boolean storeSet = storePwd != null && !storePwd.isEmpty();
        boolean keySet = keyPwd != null && !keyPwd.isEmpty();
        boolean hsts = tls != null && Boolean.TRUE.equals(tls.get("hsts"));
        List<String> protocols = tls == null ? List.of() : tlsStringList(tls.get("protocols"));
        if (protocols.isEmpty()) {
            protocols = new ArrayList<>(TLS_PROTOCOLS);
        }
        List<String> ciphers = tls == null ? List.of() : tlsStringList(tls.get("cipherSuites"));
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("keyStore", keyStore);
        values.put("keyStoreType", type);
        values.put("keyStorePassword", storeSet ? "***" : "");
        values.put("keyPassword", keySet ? "***" : "");
        values.put("hsts", hsts);
        values.put("protocols", protocols);
        values.put("cipherSuites", ciphers);
        out.put("present", tls != null);
        out.put("enabled", !keyStore.isEmpty());
        out.put("values", values);
        Map<String, Object> passwordSet = new LinkedHashMap<>();
        passwordSet.put("keyStorePassword", storeSet);
        passwordSet.put("keyPassword", keySet);
        out.put("passwordSet", passwordSet);
        Path ksPath = keyStore.isEmpty() ? null : resolveHomePath(keyStore, home());
        out.put("keyStoreResolved", ksPath == null ? "" : ksPath.toString());
        out.put("keyStoreExists", ksPath != null && Files.isRegularFile(ksPath));
        List<String> warnings = new ArrayList<>();
        if (!keyStore.isEmpty()) {
            if (ksPath == null || !Files.isRegularFile(ksPath)) {
                warnings.add("keyStore 文件不存在：" + (ksPath == null ? keyStore : ksPath));
            } else {
                tlsWarningsForPath(ksPath, warnings);
            }
            if (isDefaultTlsPassword(storePwd)) {
                warnings.add("keyStorePassword 为空或为示例/默认口令：启动时 TlsContextFactory 会拒绝");
            }
            if (!TLS_TYPES.contains(type.toUpperCase(Locale.ROOT))) {
                warnings.add("keyStoreType=" + type + " 非常用类型（PKCS12 / JKS / JCEKS）");
            }
            for (String p : protocols) {
                if (!TLS_PROTOCOLS.contains(p)) {
                    warnings.add("TLS 协议不在白名单（仅 " + TLS_PROTOCOLS + "）：" + p);
                }
            }
            for (String c : ciphers) {
                String upper = c.toUpperCase(Locale.ROOT);
                for (String w : TLS_WEAK_TOKENS) {
                    if (upper.contains(w)) {
                        warnings.add("密码套件包含弱算法（" + w + "）：" + c);
                        break;
                    }
                }
            }
        }
        out.put("warnings", warnings);
        out.put("secretNotice", "keyStorePassword / keyPassword 已脱敏为 ***；保存时提交 *** 表示保持原值不变，提交空字符串表示移除该口令。");
        out.put("restartRequiredHint", "TLS 配置写入 server.json 后需重启生效（bin/owc restart）。");
        out.put("note", "connectors[0].tls 不属于 108 字段 schema，是独立面板；keyStore 留空 = 不启用 TLS（明文 HTTP）。");
        return out;
    }

    @SuppressWarnings("unchecked")
    private void saveTls(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String bodyText = readBodyText(req, 256 * 1024);
        if (bodyText == null) {
            json(resp, 413, err("payload_too_large", "请求体过大（上限 262144 字节）"));
            return;
        }
        Object parsedBody;
        try {
            parsedBody = MAPPER.readValue(bodyText, Object.class);
        } catch (Exception e) {
            json(resp, 400, err("bad_request", "请求体必须是 JSON 对象（TLS 字段）"));
            return;
        }
        if (!(parsedBody instanceof Map<?, ?> pm)) {
            json(resp, 400, err("bad_request", "请求体必须是 JSON 对象（TLS 字段）"));
            return;
        }
        Map<String, Object> body = (Map<String, Object>) pm;
        Set<String> allowedKeys = Set.of("keyStore", "keyStoreType", "keyStorePassword", "keyPassword",
                "hsts", "protocols", "cipherSuites");
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        for (String k : body.keySet()) {
            if (!allowedKeys.contains(k)) {
                errors.add("未知 TLS 字段：" + k + "（允许：" + allowedKeys + "）");
            }
        }
        Map<String, Object> root;
        try {
            root = readConfigTree();
        } catch (IOException e) {
            json(resp, 409, err("config_unreadable", "无法读取配置文件：" + shortError(e)));
            return;
        }
        Map<String, Object> c0 = firstConnector(root);
        if (c0 == null) {
            json(resp, 409, err("config_unreadable", "配置缺少 connectors[0] 连接器对象，无法写入 TLS 配置"));
            return;
        }
        Map<String, Object> tls = tlsNode(root);
        String oldKeyStore = tls == null ? "" : str(tls.get("keyStore"), "").trim();
        String oldType = tls == null ? "PKCS12" : str(tls.get("keyStoreType"), "PKCS12").trim();
        if (oldType.isEmpty()) {
            oldType = "PKCS12";
        }
        String oldStorePwd = tls == null ? "" : str(tls.get("keyStorePassword"), "");
        String oldKeyPwd = tls == null ? "" : str(tls.get("keyPassword"), "");
        boolean oldHsts = tls != null && Boolean.TRUE.equals(tls.get("hsts"));
        List<String> oldProtocols = tls == null ? List.of() : tlsStringList(tls.get("protocols"));
        if (oldProtocols.isEmpty()) {
            oldProtocols = new ArrayList<>(TLS_PROTOCOLS);
        }
        List<String> oldCiphers = tls == null ? List.of() : tlsStringList(tls.get("cipherSuites"));

        String keyStore = oldKeyStore;
        if (body.containsKey("keyStore")) {
            Object v = body.get("keyStore");
            if (v == null) {
                keyStore = "";
            } else if (v instanceof String s) {
                keyStore = s.trim();
            } else {
                errors.add("keyStore 需要字符串");
            }
        }
        String type = oldType;
        if (body.containsKey("keyStoreType")) {
            Object v = body.get("keyStoreType");
            if (v == null) {
                type = "PKCS12";
            } else if (v instanceof String s) {
                type = s.trim();
                if (type.isEmpty()) {
                    type = "PKCS12";
                }
            } else {
                errors.add("keyStoreType 需要字符串");
            }
        }
        String storePwd = oldStorePwd;
        if (body.containsKey("keyStorePassword")) {
            Object v = body.get("keyStorePassword");
            if (v == null || (v instanceof String s && s.equals("***"))) {
                // *** / null = 保持原值
            } else if (v instanceof String s) {
                storePwd = s;
            } else {
                errors.add("keyStorePassword 需要字符串（*** = 保持不变）");
            }
        }
        String keyPwd = oldKeyPwd;
        if (body.containsKey("keyPassword")) {
            Object v = body.get("keyPassword");
            if (v == null || (v instanceof String s && s.equals("***"))) {
                // *** / null = 保持原值
            } else if (v instanceof String s) {
                keyPwd = s;
            } else {
                errors.add("keyPassword 需要字符串（*** = 保持不变）");
            }
        }
        boolean hsts = oldHsts;
        if (body.containsKey("hsts")) {
            Object v = body.get("hsts");
            if (v instanceof Boolean bb) {
                hsts = bb;
            } else {
                errors.add("hsts 需要 true / false");
            }
        }
        List<String> protocols = oldProtocols;
        if (body.containsKey("protocols")) {
            List<String> parsedList = parseTlsStringList(body.get("protocols"), "protocols", errors);
            if (parsedList != null) {
                protocols = parsedList;
            }
        }
        List<String> ciphers = oldCiphers;
        if (body.containsKey("cipherSuites")) {
            List<String> parsedList = parseTlsStringList(body.get("cipherSuites"), "cipherSuites", errors);
            if (parsedList != null) {
                ciphers = parsedList;
            }
        }
        List<String> normProtocols = new ArrayList<>();
        if (protocols.isEmpty()) {
            normProtocols.addAll(TLS_PROTOCOLS);
        } else {
            for (String p : protocols) {
                if (!TLS_PROTOCOLS.contains(p)) {
                    errors.add("TLS 协议不在白名单（仅 " + TLS_PROTOCOLS + "）：" + p);
                }
                if (!normProtocols.contains(p)) {
                    normProtocols.add(p);
                }
            }
            if (normProtocols.isEmpty()) {
                normProtocols.addAll(TLS_PROTOCOLS);
            }
        }
        List<String> normCiphers = new ArrayList<>();
        for (String c : ciphers) {
            String upper = c.toUpperCase(Locale.ROOT);
            for (String w : TLS_WEAK_TOKENS) {
                if (upper.contains(w)) {
                    errors.add("TLS 密码套件包含弱算法（" + w + "）：" + c);
                    break;
                }
            }
            if (!normCiphers.contains(c)) {
                normCiphers.add(c);
            }
        }
        boolean enable = !keyStore.isEmpty();
        if (enable) {
            if (!TLS_TYPE_RE.matcher(type).matches()) {
                errors.add("keyStoreType 非法（仅字母/数字/._-，≤64 字符）：" + type);
            }
            if (!TLS_TYPES.contains(type.toUpperCase(Locale.ROOT))) {
                warnings.add("keyStoreType=" + type + " 非常用类型（PKCS12 / JKS / JCEKS）；如 JDK 支持可保留");
            }
            if (storePwd == null || storePwd.isEmpty()) {
                errors.add("keyStore 已配置但 keyStorePassword 为空（TlsContextFactory 启动校验会拒绝）");
            } else {
                if (storePwd.length() > 1024) {
                    errors.add("keyStorePassword 过长（上限 1024 字符）");
                }
                if (isDefaultTlsPassword(storePwd)) {
                    errors.add("keyStorePassword 为示例/默认口令（changeit/password/secret/owc/123456），启动时会被拒绝");
                }
                if (storePwd.length() < 8) {
                    warnings.add("keyStorePassword 较短（<8 字符），建议使用更长口令");
                }
            }
            if (keyPwd != null && keyPwd.length() > 1024) {
                errors.add("keyPassword 过长（上限 1024 字符）");
            }
            // 安全治理（CodeQL java/path-injection #3）：keyStore 是管理员显式配置的 TLS 证书库路径
            // （文档语义：相对 OWC_HOME 或绝对路径，见 docs/deployment/configuration.md），属于「按设计接受
            // 文件路径」的管理功能；这里做输入约束 + 真实路径规范化（消解符号链接/..，仅接受已存在的
            // 普通文件），不改变「允许任意绝对/相对路径」的既有契约。残余的「管理员可指定任意文件作为
            // keystore 读取」风险按设计接受（该端点已受 admin token + loopback/HTTPS 守卫，且仅尝试
            // KeyStore.load，不回显文件内容）。
            Path ksPath = null;
            Path ksReal = null;
            if (keyStore.length() > MAX_KEYSTORE_PATH_CHARS || hasControlChars(keyStore)) {
                errors.add("keyStore 路径非法（不能包含控制字符/NUL，且长度上限 "
                        + MAX_KEYSTORE_PATH_CHARS + " 字符）");
            } else {
                try {
                    ksPath = resolveHomePath(keyStore, home());
                    ksReal = ksPath.toRealPath();
                } catch (InvalidPathException e) {
                    errors.add("keyStore 路径非法：" + shortError(e));
                } catch (IOException ignored) {
                    // 文件不存在 / 路径不可解析 → 下面按「不存在」报错
                }
            }
            if (ksPath == null) {
                // 已在上面记录「路径非法」错误
            } else if (ksReal == null || !Files.isRegularFile(ksReal)) {
                errors.add("keyStore 文件不存在或不是普通文件：" + ksPath + "（相对路径按 OWC_HOME 解析）");
            } else if (errors.isEmpty()) {
                // 与启动时 TlsContextFactory 相同的 JCA 路径：加载 keystore + 解锁私钥（提前发现类型/口令错误）
                KeyStore ks = null;
                try (InputStream in = Files.newInputStream(ksReal)) {
                    ks = KeyStore.getInstance(type);
                    ks.load(in, storePwd.toCharArray());
                } catch (Exception e) {
                    errors.add("无法加载 keyStore（type=" + type + "）：" + shortError(e) + "（请检查 keyStoreType / keyStorePassword）");
                    ks = null;
                }
                if (ks != null) {
                    String effKeyPwd = (keyPwd == null || keyPwd.isEmpty()) ? storePwd : keyPwd;
                    try {
                        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                        kmf.init(ks, effKeyPwd.toCharArray());
                    } catch (Exception e) {
                        errors.add("无法用 keyPassword 解锁 keystore 私钥：" + shortError(e)
                                + "（请检查 keyPassword；留空则回退 keyStorePassword）");
                    }
                }
                tlsWarningsForPath(ksReal, warnings);
            }
            if (!hsts) {
                warnings.add("TLS 已启用但 hsts=false：建议开启 HSTS（仅对 HTTPS 响应生效）");
            }
        }
        if (!errors.isEmpty()) {
            Map<String, Object> out = err("tls_validation_failed", "TLS 配置校验失败，未写入任何更改（配置文件保持不变）");
            out.put("errors", errors);
            json(resp, 400, out);
            return;
        }
        Map<String, Object> newTls = new LinkedHashMap<>();
        if (enable) {
            if (tls != null) {
                newTls.putAll(tls);
            }
            newTls.put("keyStore", keyStore);
            newTls.put("keyStoreType", type);
            newTls.put("keyStorePassword", storePwd);
            if (keyPwd == null || keyPwd.isEmpty()) {
                newTls.remove("keyPassword");
            } else {
                newTls.put("keyPassword", keyPwd);
            }
            newTls.put("hsts", hsts);
            newTls.put("protocols", normProtocols);
            newTls.put("cipherSuites", normCiphers);
        }
        List<String> changed = new ArrayList<>();
        if (!Objects.equals(oldKeyStore, keyStore)) {
            changed.add("connectors.0.tls.keyStore");
        }
        if (enable) {
            if (!Objects.equals(oldType, type)) {
                changed.add("connectors.0.tls.keyStoreType");
            }
            if (!Objects.equals(oldStorePwd, storePwd)) {
                changed.add("connectors.0.tls.keyStorePassword");
            }
            if (!Objects.equals(oldKeyPwd, keyPwd == null ? "" : keyPwd)) {
                changed.add("connectors.0.tls.keyPassword");
            }
            if (oldHsts != hsts) {
                changed.add("connectors.0.tls.hsts");
            }
            if (!Objects.equals(oldProtocols, normProtocols)) {
                changed.add("connectors.0.tls.protocols");
            }
            if (!Objects.equals(oldCiphers, normCiphers)) {
                changed.add("connectors.0.tls.cipherSuites");
            }
        } else if (tls != null) {
            for (String k : List.of("keyStoreType", "keyStorePassword", "keyPassword", "hsts", "protocols", "cipherSuites")) {
                if (tls.containsKey(k)) {
                    changed.add("connectors.0.tls." + k);
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("configFile", configPath().toString());
        if (changed.isEmpty()) {
            out.put("saved", 0);
            out.put("changed", List.of());
            out.put("restartRequired", false);
            out.put("restartKeys", List.of());
            out.put("warnings", warnings);
            out.put("message", "没有实际变化（TLS 配置与当前一致）；未写入文件。");
            setAuditDetail(req, "saved=0,noop=true");
            json(resp, 200, out);
            return;
        }
        if (enable) {
            c0.put("tls", newTls);
        } else {
            c0.remove("tls");
        }
        writeConfigAtomically(root);
        out.put("saved", changed.size());
        out.put("changed", changed);
        out.put("restartRequired", true);
        out.put("restartKeys", changed);
        out.put("warnings", warnings);
        out.put("writtenAt", TS.format(Instant.now()));
        out.put("configMtimeMs", Files.getLastModifiedTime(configPath()).toMillis());
        if (enable) {
            out.put("message", "已写入 conf/server.json（备份 server.json.bak）；TLS 配置（connectors[0].tls）需重启生效（bin/owc restart）。保存后 keyStore 存在即启用 HTTPS 连接器。");
        } else {
            out.put("message", "已写入 conf/server.json（备份 server.json.bak）；已清空 keyStore 并移除 connectors[0].tls（含口令）→ 重启后回退明文 HTTP（bin/owc restart）。");
        }
        // 审计 detail 只含变更键名（如 connectors.0.tls.keyStorePassword），绝不含口令值。
        setAuditDetail(req, "saved=" + changed.size() + ",changed=" + auditKeys(changed));
        json(resp, 200, out);
    }

    // ------------------------------------------------------------------ WAF exclusions (conf/waf/exclusions.json)

    private static Path exclusionsFilePath() {
        Map<String, Object> flat;
        try {
            flat = flatten(readConfigTree(), "", new LinkedHashMap<>());
        } catch (Exception e) {
            flat = Map.of();
        }
        String rulesDir = str(flat.get("waf.rulesDir"), "conf/waf");
        Path dir = resolveHomePath(rulesDir, home().resolve("conf").resolve("waf"));
        Object exc = flat.get("waf.exclusionsFile");
        if (exc instanceof String s && !s.isBlank()) {
            return resolveHomePath(s, home().resolve("conf").resolve("waf").resolve("exclusions.json"));
        }
        return dir.resolve("exclusions.json").normalize();
    }

    private Map<String, Object> exclusionsPayload() {
        Path p = exclusionsFilePath();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("path", p.toString());
        out.put("file", p.toString());
        out.put("exists", Files.isRegularFile(p));
        out.put("version", 1);
        List<Object> rules = new ArrayList<>();
        List<Object> allow = new ArrayList<>();
        String rawText = "";
        String parseError = null;
        if (Files.isRegularFile(p)) {
            try {
                rawText = Files.readString(p, StandardCharsets.UTF_8);
                if (!rawText.isBlank()) {
                    Object parsed = MAPPER.readValue(rawText, Object.class);
                    if (parsed instanceof Map<?, ?> m) {
                        if (m.get("version") instanceof Number n) {
                            out.put("version", n.intValue());
                        }
                        if (m.get("rules") instanceof List<?> rl) {
                            rules.addAll(rl);
                        }
                        if (m.get("allow") instanceof List<?> al) {
                            allow.addAll(al);
                        }
                        rawText = PRETTY.writeValueAsString(parsed) + "\n";
                    } else {
                        parseError = "exclusions.json 根节点不是 JSON 对象";
                    }
                }
            } catch (Exception e) {
                parseError = "exclusions.json 解析失败：" + shortError(e);
            }
        }
        out.put("rules", rules);
        out.put("allow", allow);
        out.put("raw", rawText);
        if (parseError != null) {
            out.put("parseError", parseError);
        }
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("rules", rules.size());
        counts.put("allow", allow.size());
        out.put("counts", counts);
        out.put("reloadRequired", true);
        out.put("note", "保存会整文件替换 exclusions.json（写前备份 exclusions.json.bak + 时间戳快照 exclusions.json.bak-<yyyyMMdd-HHmmss>，保留最近 12 份）并尝试调用管理面 POST /api/v1/waf/reload 即时重载；失败时文件已保存，请到「即时操作 → 重载规则」或执行 owc-cli waf reload。快照可在「配置回滚」面板单独恢复（POST /api/waf/exclusions/rollback），或在回滚 server.json 时联动恢复（includeExclusions）。");
        return out;
    }

    private static void checkExclusionExpires(Map<String, Object> e, String p, List<String> errors, List<String> warnings) {
        Object v = e.get("expires");
        if (v == null) {
            return;
        }
        if (!(v instanceof String s)) {
            errors.add(p + ".expires 必须是 YYYY-MM-DD 日期字符串");
            return;
        }
        String t = s.trim();
        if (t.isEmpty()) {
            e.remove("expires");
            return;
        }
        if (!DATE_RE.matcher(t).matches()) {
            errors.add(p + ".expires 需为 YYYY-MM-DD 格式：" + t);
            return;
        }
        try {
            LocalDate d = LocalDate.parse(t);
            e.put("expires", t);
            if (d.isBefore(LocalDate.now())) {
                warnings.add(p + ".expires=" + t + " 已过期：WAF 加载时会自动失效");
            }
        } catch (Exception ex) {
            errors.add(p + ".expires 非法日期：" + t);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> normalizeExclusionRules(Object obj, List<String> errors, List<String> warnings) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (obj == null) {
            return out;
        }
        if (!(obj instanceof List<?> list)) {
            errors.add("rules 必须是数组");
            return out;
        }
        if (list.size() > MAX_EXCL_ENTRIES) {
            errors.add("rules 条目过多（上限 " + MAX_EXCL_ENTRIES + "）");
            return out;
        }
        int idx = 0;
        for (Object o : list) {
            idx++;
            String p = "rules[" + idx + "]";
            if (!(o instanceof Map<?, ?> m)) {
                errors.add(p + " 必须是 JSON 对象");
                continue;
            }
            Map<String, Object> e = new LinkedHashMap<>((Map<String, Object>) m);
            boolean hasId = false;
            boolean hasPath = false;
            boolean hasArg = false;
            boolean hasMethod = false;
            Object idsObj = e.get("ruleIds");
            if (idsObj != null) {
                if (!(idsObj instanceof List<?> ids)) {
                    errors.add(p + ".ruleIds 必须是数组（规则 ID 整数或规则族名）");
                } else {
                    if (ids.size() > 200) {
                        errors.add(p + ".ruleIds 条数过多（上限 200）");
                    }
                    List<Object> norm = new ArrayList<>();
                    for (Object id : ids) {
                        if (id instanceof Integer || id instanceof Long) {
                            norm.add(id);
                        } else if (id instanceof String s) {
                            String t = s.trim();
                            if (t.isEmpty()) {
                                errors.add(p + ".ruleIds 元素不能为空字符串");
                            } else {
                                norm.add(t);
                            }
                        } else {
                            errors.add(p + ".ruleIds 只能为整数或字符串（规则 ID / 规则族名）");
                        }
                    }
                    if (norm.isEmpty()) {
                        e.remove("ruleIds");
                    } else {
                        e.put("ruleIds", norm);
                        hasId = true;
                    }
                }
            }
            for (String f : new String[]{"path", "arg"}) {
                Object v = e.get(f);
                if (v == null) {
                    continue;
                }
                if (!(v instanceof String s)) {
                    errors.add(p + "." + f + " 必须是字符串（正则）");
                    continue;
                }
                if (s.isBlank()) {
                    e.remove(f);
                    continue;
                }
                if (s.length() > 4096) {
                    errors.add(p + "." + f + " 过长（上限 4096 字符）");
                }
                // 安全治理（CodeQL java/regex-injection #31/#32）：这里的「正则」本身就是 WAF 排除项的管理员
                // 配置内容（按设计接受正则，不能用 Pattern.LITERAL/Pattern.quote 改变语义）。除语法校验与
                // 4096 字符上限外，再按 WAF 同一策略拒绝病态正则（嵌套量词/超大上界/超长），避免保存后对
                // 每个请求路径/参数匹配时发生灾难性回溯（ReDoS）；不安全模式一律不编译、不落盘。
                String unsafe = ExclusionRegexSafety.check(s);
                if (unsafe != null) {
                    errors.add(p + "." + f + " 正则不安全（ReDoS 防护，已拒绝）：" + unsafe + "（" + s + "）");
                } else {
                    try {
                        Pattern.compile(s);
                    } catch (PatternSyntaxException ex) {
                        errors.add(p + "." + f + " 正则非法：" + ex.getDescription() + "（" + s + "）");
                    }
                }
                if ("path".equals(f)) {
                    hasPath = true;
                } else {
                    hasArg = true;
                }
            }
            Object methodObj = e.get("method");
            if (methodObj != null) {
                if (!(methodObj instanceof String ms)) {
                    errors.add(p + ".method 必须是字符串");
                } else {
                    String mt = ms.trim();
                    if (mt.isEmpty()) {
                        e.remove("method");
                    } else if (!METHOD_RE.matcher(mt).matches()) {
                        errors.add(p + ".method 非法（需为 HTTP 方法名，如 GET / POST）：" + mt);
                    } else {
                        e.put("method", mt.toUpperCase(Locale.ROOT));
                        hasMethod = true;
                    }
                }
            }
            Object reasonObj = e.get("reason");
            if (reasonObj != null) {
                if (!(reasonObj instanceof String rs)) {
                    errors.add(p + ".reason 必须是字符串");
                } else if (rs.length() > 1000) {
                    errors.add(p + ".reason 过长（上限 1000 字符）");
                }
            }
            checkExclusionExpires(e, p, errors, warnings);
            if (!hasId && !hasPath && !hasArg && !hasMethod) {
                errors.add(p + " 至少需要 ruleIds / path / arg / method 之一（否则会排除全部规则，已拒绝）");
            }
            out.add(e);
        }
        return out;
    }

    private static boolean isValidIpOrCidr(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String t = raw.trim();
        int slash = t.indexOf('/');
        String addr = slash >= 0 ? t.substring(0, slash) : t;
        if (slash >= 0) {
            String pfx = t.substring(slash + 1);
            if (!pfx.matches("\\d{1,3}")) {
                return false;
            }
            int n = Integer.parseInt(pfx);
            int max = addr.contains(":") ? 128 : 32;
            if (n < 0 || n > max) {
                return false;
            }
        }
        if (addr.contains(":")) {
            if (!addr.matches("[0-9a-fA-F:.]+")) {
                return false;
            }
            try {
                return InetAddress.getByName(addr) instanceof Inet6Address;
            } catch (Exception e) {
                return false;
            }
        }
        if (!addr.matches("\\d{1,3}(?:\\.\\d{1,3}){3}")) {
            return false;
        }
        for (String part : addr.split("\\.")) {
            if (Integer.parseInt(part) > 255) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> normalizeExclusionAllow(Object obj, List<String> errors, List<String> warnings) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (obj == null) {
            return out;
        }
        if (!(obj instanceof List<?> list)) {
            errors.add("allow 必须是数组");
            return out;
        }
        if (list.size() > MAX_EXCL_ENTRIES) {
            errors.add("allow 条目过多（上限 " + MAX_EXCL_ENTRIES + "）");
            return out;
        }
        int idx = 0;
        for (Object o : list) {
            idx++;
            String p = "allow[" + idx + "]";
            if (!(o instanceof Map<?, ?> m)) {
                errors.add(p + " 必须是 JSON 对象");
                continue;
            }
            Map<String, Object> e = new LinkedHashMap<>((Map<String, Object>) m);
            boolean hasPath = false;
            boolean hasIp = false;
            Object pathObj = e.get("path");
            if (pathObj != null) {
                if (!(pathObj instanceof String s)) {
                    errors.add(p + ".path 必须是字符串（正则）");
                } else if (s.isBlank()) {
                    e.remove("path");
                } else if (s.length() > 4096) {
                    errors.add(p + ".path 过长（上限 4096 字符）");
                } else {
                    // 同 normalizeExclusionRules：拒绝病态正则（ReDoS 防护）；不安全模式不编译、不落盘。
                    String unsafe = ExclusionRegexSafety.check(s);
                    if (unsafe != null) {
                        errors.add(p + ".path 正则不安全（ReDoS 防护，已拒绝）：" + unsafe + "（" + s + "）");
                    } else {
                        try {
                            Pattern.compile(s);
                            hasPath = true;
                        } catch (PatternSyntaxException ex) {
                            errors.add(p + ".path 正则非法：" + ex.getDescription() + "（" + s + "）");
                        }
                    }
                }
            }
            Object ipObj = e.get("ip");
            if (ipObj != null) {
                List<String> ips = new ArrayList<>();
                boolean badType = false;
                if (ipObj instanceof String s) {
                    for (String part : s.split("[,\\s]+")) {
                        if (!part.isBlank()) {
                            ips.add(part.trim());
                        }
                    }
                    if (ips.isEmpty()) {
                        e.remove("ip");
                    }
                } else if (ipObj instanceof List<?> il) {
                    for (Object io : il) {
                        if (io instanceof String s) {
                            if (!s.isBlank()) {
                                ips.add(s.trim());
                            }
                        } else {
                            errors.add(p + ".ip 列表元素必须为字符串");
                            badType = true;
                        }
                    }
                    if (ips.isEmpty() && !badType) {
                        e.remove("ip");
                    }
                } else {
                    errors.add(p + ".ip 必须是字符串（IP/CIDR，可逗号分隔）或字符串数组");
                    badType = true;
                }
                if (!badType && !ips.isEmpty()) {
                    for (String ip : ips) {
                        if (!isValidIpOrCidr(ip)) {
                            errors.add(p + ".ip 非法 IP/CIDR：" + ip);
                        } else {
                            hasIp = true;
                        }
                    }
                    e.put("ip", ipObj);
                }
            }
            Object reasonObj = e.get("reason");
            if (reasonObj != null) {
                if (!(reasonObj instanceof String rs)) {
                    errors.add(p + ".reason 必须是字符串");
                } else if (rs.length() > 1000) {
                    errors.add(p + ".reason 过长（上限 1000 字符）");
                }
            }
            checkExclusionExpires(e, p, errors, warnings);
            if (!hasPath && !hasIp) {
                errors.add(p + " 至少需要 path 或 ip 之一（否则白名单条目不生效/过宽，已拒绝）");
            }
            out.add(e);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private void saveExclusions(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String bodyText = readBodyText(req, MAX_EXCL_BODY);
        if (bodyText == null) {
            json(resp, 413, err("payload_too_large", "请求体过大（上限 " + MAX_EXCL_BODY + " 字节）"));
            return;
        }
        Object parsed;
        try {
            parsed = MAPPER.readValue(bodyText, Object.class);
        } catch (Exception e) {
            json(resp, 400, err("invalid_json", "请求体不是合法 JSON：" + shortError(e)));
            return;
        }
        if (!(parsed instanceof Map<?, ?> pm)) {
            json(resp, 400, err("bad_request", "请求体必须是 JSON 对象：{\"version\":1,\"rules\":[...],\"allow\":[...]}"));
            return;
        }
        Map<String, Object> body = (Map<String, Object>) pm;
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Object ver = body.get("version");
        if (ver != null) {
            boolean okVer = (ver instanceof Integer i && i == 1) || (ver instanceof Long l && l == 1L)
                    || (ver instanceof String s && "1".equals(s.trim()));
            if (!okVer) {
                errors.add("version 仅支持 1（收到 " + ver + "）");
            }
        }
        List<Map<String, Object>> rules = normalizeExclusionRules(body.get("rules"), errors, warnings);
        List<Map<String, Object>> allow = normalizeExclusionAllow(body.get("allow"), errors, warnings);
        if (!errors.isEmpty()) {
            Map<String, Object> out = err("validation_failed", "WAF 排除项校验失败，未写入任何更改（exclusions.json 保持不变）");
            out.put("errors", errors);
            json(resp, 400, out);
            return;
        }
        Path p = exclusionsFilePath();
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("version", 1);
        doc.put("rules", rules);
        doc.put("allow", allow);
        String backupName = null;
        String backupSnapshot = null;
        if (Files.isRegularFile(p)) {
            // 2026-12-26：exclusions 保存也保留时间戳快照（.bak + .bak-<yyyyMMdd-HHmmss>[-N]，最近 12 份）
            // —— 供「配置回滚」面板单独恢复，或在回滚 server.json 时联动恢复。
            backupName = p.getFileName() + ".bak";
            backupSnapshot = backupCurrentFile(p, null);
        }
        atomicReplaceConfig(p, PRETTY.writeValueAsString(doc) + "\n");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("saved", true);
        out.put("rules", rules.size());
        out.put("allow", allow.size());
        out.put("path", p.toString());
        out.put("backup", backupName);
        out.put("backupSnapshot", backupSnapshot);
        out.put("warnings", warnings);
        out.put("writtenAt", TS.format(Instant.now()));
        // 保存后尝试即时重载（复用本次请求的 admin token；失败不回滚文件）
        String token = req.getHeader(TOKEN_HEADER);
        MgmtResult rr = mgmtCall(token == null ? "" : token.trim(), "POST", "/api/v1/waf/reload", null);
        boolean reloaded = rr.status >= 200 && rr.status < 300;
        out.put("reloaded", reloaded);
        out.put("reloadPending", !reloaded);
        out.put("reloadHttpStatus", rr.status);
        if (reloaded && rr.data instanceof Map<?, ?> rm) {
            out.put("included", rm.get("included"));
            out.put("skipped", rm.get("skipped"));
            out.put("reloadMessage", rm.get("message"));
        } else if (!reloaded) {
            String why;
            if (rr.status == 599) {
                why = "管理面不可达（可能 management.enabled=false 或 token 校验失败）";
            } else {
                String em = rr.data instanceof Map<?, ?> rdm && rdm.get("message") != null ? "：" + rdm.get("message") : "";
                why = "HTTP " + rr.status + em;
            }
            out.put("reloadError", why);
        }
        out.put("restartRequired", false);
        out.put("message", reloaded
                ? "已保存 WAF 排除项（rules " + rules.size() + " / allow " + allow.size() + "），并已调用 waf reload 即时重载（本次 reload 成功；失败会保留旧版）。"
                : "已保存 WAF 排除项（rules " + rules.size() + " / allow " + allow.size() + "），但即时重载未成功："
                        + out.get("reloadError") + "。文件已写入，请到「即时操作 → 重载规则」手动重载（失败会保留旧版）。");
        setAuditDetail(req, "rules=" + rules.size() + ",allow=" + allow.size() + ",reloaded=" + reloaded
                + (backupName != null ? ",backup=" + backupName + ",snapshot=" + backupSnapshot : ""));
        json(resp, 200, out);
    }

    // ------------------------------------------------------------------ 2026-12-26：exclusions 快照回滚

    /**
     * POST /api/waf/exclusions/rollback：单独恢复 WAF 排除项快照（{@code {"from":"exclusions.json.bak[-<stamp>]"}}）。
     * 只接受白名单备份名（不接受路径）；写前把当前 exclusions.json 同样备份为 .bak + 时间戳快照（可再次回滚）；
     * 恢复后尝试 {@code POST /api/v1/waf/reload} 即时重载。需 admin token + application/json。
     */
    @SuppressWarnings("unchecked")
    private void rollbackExclusions(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String bodyText = readBodyText(req, 64 * 1024);
        Map<String, Object> body = Map.of();
        if (bodyText != null && !bodyText.isBlank()) {
            Object parsed;
            try {
                parsed = MAPPER.readValue(bodyText, Object.class);
            } catch (Exception e) {
                json(resp, 400, err("bad_request", "请求体必须是 JSON 对象：{\"from\": \"exclusions.json.bak\"}"));
                return;
            }
            if (!(parsed instanceof Map<?, ?> pm)) {
                json(resp, 400, err("bad_request", "请求体必须是 JSON 对象：{\"from\": \"exclusions.json.bak\"}"));
                return;
            }
            body = (Map<String, Object>) pm;
        }
        String from = null;
        if (body.get("from") instanceof String fs && !fs.isBlank()) {
            from = fs.trim();
        }
        if (from == null) {
            json(resp, 400, err("invalid_exclusions_backup",
                    "缺少 from：只允许 exclusions.json.bak 或 exclusions.json.bak-<yyyyMMdd-HHmmss>"));
            return;
        }
        if (!EXCL_BACKUP_NAME.matcher(from).matches()) {
            json(resp, 400, err("invalid_exclusions_backup",
                    "排除项备份名非法：只允许 exclusions.json.bak 或 exclusions.json.bak-<yyyyMMdd-HHmmss>（不接受路径）"));
            return;
        }
        Path p = exclusionsFilePath();
        Path pDir = p.getParent();
        Path src = p.resolveSibling(from).normalize();
        if (pDir == null || !Objects.equals(src.getParent(), pDir) || !Files.isRegularFile(src)) {
            json(resp, 404, err("exclusions_backup_not_found", "排除项备份不存在：" + from));
            return;
        }
        // 安全治理（CodeQL java/path-injection #4）：from 已由 EXCL_BACKUP_NAME 白名单约束，这里再做
        // 真实路径边界校验（消解符号链接/.. 后必须仍与 exclusions.json 同目录），并只读取真实路径。
        Path realDir = null;
        Path realSrc = null;
        try {
            realDir = pDir.toRealPath();
            realSrc = src.toRealPath();
        } catch (IOException ignored) {
            // 目录/备份不存在或不可解析 → 按「备份不存在」处理（与既有 404 语义一致）
        }
        if (realDir == null || realSrc == null || !realSrc.startsWith(realDir)
                || !realDir.equals(realSrc.getParent()) || !Files.isRegularFile(realSrc)) {
            json(resp, 404, err("exclusions_backup_not_found", "排除项备份不存在：" + from));
            return;
        }
        src = realSrc;
        Map<String, Object> doc;
        try {
            Object parsed = MAPPER.readValue(Files.readString(src, StandardCharsets.UTF_8), Object.class);
            if (!(parsed instanceof Map<?, ?> pm)) {
                throw new IOException("根节点不是 JSON 对象");
            }
            if (pm.get("rules") != null && !(pm.get("rules") instanceof List<?>)) {
                throw new IOException("rules 不是数组");
            }
            if (pm.get("allow") != null && !(pm.get("allow") instanceof List<?>)) {
                throw new IOException("allow 不是数组");
            }
            doc = (Map<String, Object>) pm;
        } catch (Exception e) {
            json(resp, 400, err("exclusions_backup_unreadable", "排除项备份不可用（未恢复）：" + shortError(e)));
            return;
        }
        String oldText = null;
        try {
            oldText = Files.isRegularFile(p) ? Files.readString(p, StandardCharsets.UTF_8) : null;
        } catch (IOException ignored) {
            // 当前文件不可读 → 按有变化处理
        }
        String newText = PRETTY.writeValueAsString(doc) + "\n";
        boolean changed = !newText.equals(oldText);
        String preSnapshot = backupCurrentFile(p, from);
        atomicReplaceConfig(p, newText);
        // 与 saveExclusions 相同：复用本次请求的 admin token 尝试即时重载（失败不回滚文件）
        String token = req.getHeader(TOKEN_HEADER);
        MgmtResult rr = mgmtCall(token == null ? "" : token.trim(), "POST", "/api/v1/waf/reload", null);
        boolean reloaded = rr.status >= 200 && rr.status < 300;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("restoredFrom", from);
        out.put("path", p.toString());
        out.put("changed", changed);
        out.put("rules", doc.get("rules") instanceof List<?> rl ? rl.size() : 0);
        out.put("allow", doc.get("allow") instanceof List<?> al ? al.size() : 0);
        out.put("previousStateBackup", preSnapshot);
        out.put("backupFile", p.resolveSibling(p.getFileName() + ".bak").toString());
        out.put("writtenAt", TS.format(Instant.now()));
        out.put("reloaded", reloaded);
        out.put("reloadPending", !reloaded);
        out.put("reloadHttpStatus", rr.status);
        if (reloaded) {
            if (rr.data instanceof Map<?, ?> rm) {
                out.put("included", rm.get("included"));
                out.put("skipped", rm.get("skipped"));
                out.put("reloadMessage", rm.get("message"));
            }
        } else if (rr.status == 599) {
            out.put("reloadError", "管理面不可达（可能 management.enabled=false 或 token 校验失败）");
        } else {
            String em = rr.data instanceof Map<?, ?> rdm && rdm.get("message") != null ? "：" + rdm.get("message") : "";
            out.put("reloadError", "HTTP " + rr.status + em);
        }
        out.put("restartRequired", false);
        out.put("message", "已从 " + from + " 恢复 WAF 排除项（" + (changed ? "内容有变化" : "内容与当前一致")
                + "；写前快照 " + (preSnapshot == null ? "（此前无文件）" : preSnapshot) + "）。"
                + (reloaded ? "已调用 waf reload 即时重载。"
                        : "waf reload 未成功（" + out.get("reloadError") + "）；请到「即时操作 → 重载规则」或执行 owc-cli waf reload。"));
        setAuditDetail(req, "restoredFrom=" + from + ",changed=" + changed + ",rules=" + out.get("rules")
                + ",allow=" + out.get("allow") + ",reloaded=" + reloaded);
        json(resp, 200, out);
    }

    // ------------------------------------------------------------------ schema

    private static Map<String, Object> field(String key, String label, String type, String effect, Object def, String hint) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("key", key);
        f.put("label", label);
        f.put("type", type);
        f.put("effect", effect);
        if (def != null) {
            f.put("def", def);
        }
        if (hint != null) {
            f.put("hint", hint);
        }
        return f;
    }

    private static Map<String, Object> s(String key, String label, String def, String hint) {
        return field(key, label, "string", EFFECT_RESTART, def, hint);
    }

    private static Map<String, Object> b(String key, String label, boolean def, String hint) {
        return field(key, label, "bool", EFFECT_RESTART, def, hint);
    }

    private static Map<String, Object> i(String key, String label, int def, int min, int max, String hint) {
        Map<String, Object> f = field(key, label, "int", EFFECT_RESTART, def, hint);
        f.put("min", min);
        f.put("max", max);
        return f;
    }

    private static Map<String, Object> e(String key, String label, String def, String hint, String... opts) {
        Map<String, Object> f = field(key, label, "enum", EFFECT_RESTART, def, hint);
        f.put("options", List.of(opts));
        return f;
    }

    private static Map<String, Object> l(String key, String label, List<String> def, String hint) {
        return field(key, label, "stringList", EFFECT_RESTART, def, hint);
    }

    private static Map<String, Object> hot(Map<String, Object> f) {
        f.put("effect", EFFECT_HOT);
        return f;
    }

    /** 未接入运行时的保留键：schema 中照常展示与读取值，但不可编辑（保存时拒绝），矩阵单列。 */
    private static Map<String, Object> w(Map<String, Object> f) {
        f.put("effect", "unwired");
        return f;
    }

    private static Map<String, Object> group(String id, String title, String desc, List<Map<String, Object>> fields) {
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("id", id);
        g.put("title", title);
        g.put("desc", desc);
        g.put("fields", fields);
        return g;
    }

    private static Map<String, Map<String, Object>> indexSchema() {
        Map<String, Map<String, Object>> m = new LinkedHashMap<>();
        for (Map<String, Object> g : SCHEMA) {
            for (Object fo : (List<?>) g.get("fields")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> f = (Map<String, Object>) fo;
                m.put(String.valueOf(f.get("key")), f);
            }
        }
        return m;
    }

    private static List<Map<String, Object>> buildSchema() {
        List<Map<String, Object>> gs = new ArrayList<>();
        gs.add(group("server", "基础", "服务端标识、开发模式与关闭宽限期。showServerInfo（Server 响应头）、shutdownGracePeriodSec（drain）、server.name（/api/v1/status 的 server 字段）与 server.development（诊断模式，等价 --debug）均在启动时读取 → 重启生效；server.pidFile 由启动脚本（bin/owc / owc.ps1）读取 → 重启生效（2026-12-30 起 108 字段全部接入，无未接入保留键）。",
                List.of(s("server.name", "服务器名称", "OpenWeb Container", "服务实例名（重启生效）；/api/v1/status 的 server 字段 = <name>/<version>（默认与版本信息一致）。"),
                        b("server.showServerInfo", "显示 Server 信息", false, "false 时 Server 头不暴露版本号（推荐生产保持 false）。连接器启动时读取 → 重启生效。"),
                        b("server.development", "诊断模式（开发）", false, "true（或 bin/owc run --debug）= 诊断模式：启动时 logback root 切 DEBUG（停止/销毁恢复）；错误页仍脱敏、不输出堆栈；生产保持 false。重启生效；owc check H-08 为 WARN。"),
                        i("server.shutdownGracePeriodSec", "优雅关闭宽限期（秒）", 30, 1, 600, "停服时 drain 等待在途请求/异步任务 ≤ 本值（0=立即；默认 30）；重启生效（2026-12-26 接入）。"),
                        s("server.pidFile", "PID 文件", "logs/owc.pid", "PID 文件路径（相对 OWC_HOME 或绝对路径）；bin/owc start/stop/status 与 owc.ps1 读取（--config 可指定配置；重启生效）。"))));
        gs.add(group("connectors", "连接器", "业务面 HTTP 接入（connectors[0]）。名称 / 协议 / 端口 / 绑定地址在连接器启动时读取 → 重启生效。",
                List.of(s("connectors.0.name", "连接器名称", "http", "连接器名称（启动日志/诊断用；重启生效）。"),
                        i("connectors.0.port", "HTTP 端口", 8080, 1, 65535, "默认 8080；改后需重启（或用 bin/owc run --port N 临时覆盖）。"),
                        s("connectors.0.bind", "绑定地址", "0.0.0.0", "0.0.0.0 = 所有网卡；仅本机用 127.0.0.1。"),
                        e("connectors.0.protocol", "协议", "HTTP/1.1", "仅支持 HTTP/1.1；其它值启动校验 fail-fast（重启生效）。", "HTTP/1.1"))));
        gs.add(group("http2", "HTTP/2", "HTTP/2 连接器设置（connectors[0].http2.*；2026-12-26 纳入配置中心）。连接器启动时读取 → 重启生效。",
                List.of(i("connectors.0.http2.idleTimeoutMs", "连接空闲超时（毫秒）", 30000, 0, 3600000,
                                "无活跃流且无待写字节 → GOAWAY(NO_ERROR) 并关闭；0 = 禁用（未配置时继承 limits.keepAliveTimeoutMs，默认 30000）。"),
                        i("connectors.0.http2.maxHeaderListSize", "Header List 上限（字节）", 16384, 1024, 1048576,
                                "Σ(name+value+32)（含伪头）；超限 431（不建流、连接可继续用）。"),
                        i("connectors.0.http2.maxConcurrentStreams", "最大并发流", 128, 1, 4096,
                                "SETTINGS_MAX_CONCURRENT_STREAMS；超限新流 RST_STREAM(REFUSED_STREAM)。"),
                        i("connectors.0.http2.streamReadTimeoutMs", "流级读超时（毫秒）", 30000, 0, 3600000,
                                "半开请求流超时 → RST_STREAM(CANCEL)；<=0 禁用；检测粒度 limits.sweepIntervalMs。"))));
        gs.add(group("limits", "限制与超时", "连接 / 线程 / 请求头 / 请求体上限。全部在连接器启动时读取 → 重启生效。",
                List.of(i("limits.maxConnections", "最大连接数", 8192, 1, 1000000, null),
                        i("limits.acceptCount", "accept 队列长度", 100, 0, 100000, null),
                        i("limits.maxThreads", "工作线程上限", 128, 1, 10000, "默认 128（2026-12-26 Tier 3 起）；小响应高吞吐可 32–64（需补偿 maxQueueSize），阻塞型负载可设 200。"),
                        i("limits.maxQueueSize", "任务队列上限", 200, 0, 1000000, "默认 200（2026-12-26 Tier 3 起，与 maxThreads=128 合计 328 在途）。"),
                        i("limits.connectionTimeoutMs", "连接超时（ms）", 60000, 0, 3600000, null),
                        i("limits.keepAliveTimeoutMs", "Keep-Alive 超时（ms）", 30000, 0, 3600000, null),
                        i("limits.headerTimeoutMs", "请求头超时（ms）", 20000, 0, 3600000, null),
                        i("limits.writeTimeoutMs", "写响应超时（ms）", 60000, 0, 3600000, null),
                        i("limits.maxKeepAliveRequests", "Keep-Alive 最大请求数", 100, 1, 1000000, null),
                        i("limits.maxRequestLineSize", "请求行上限（字节）", 8192, 256, 1048576, null),
                        i("limits.maxHeaderSize", "请求头上限（字节）", 16384, 256, 1048576, null),
                        i("limits.maxHeaderCount", "请求头个数上限", 100, 1, 10000, null),
                        i("limits.maxRequestBodySize", "请求体上限（字节）", 10485760, 1, 2147483647, "默认 10MB；大文件上传需调大（重启生效）。"))));
        gs.add(group("host", "主机与部署", "自动部署与轮询间隔、主机名、WAR 解压方式。部署器启动时读取 → 重启生效（autoDeploy=false 后仍会在启动时扫描一次 apps/）。host.name 与 engine.defaultHost 须一致（单主机）；host.reloadable 仍为 schema 外 raw 键（目录部署热更新开关，默认跟随 host.autoDeploy，见配置文档）。",
                List.of(s("engine.defaultHost", "默认主机名", "localhost", "引擎默认 Host；须与 host.name 一致（单主机；重启生效）。"),
                        s("host.name", "主机名", "localhost", "Host 名（单主机；与 engine.defaultHost 一致；重启生效）。"),
                        b("host.autoDeploy", "自动部署（轮询）", true, "true：按 deployCheckIntervalSec 轮询 apps/ 新/变更 WAR 并部署；false：仅启动时扫描一次 apps/（之后不自动增删；管理面可 deploy appBase 之外的路径）。"),
                        i("host.deployCheckIntervalSec", "轮询间隔（秒）", 10, 1, 3600, "自动部署扫描间隔（毫秒 = 秒 × 1000）。"),
                        b("host.unpackWars", "解压 WAR（unpackWars）", true, "true=解压 WAR 到 work/deploy；false=zipfs 只读直接运行（packed）；键存在时可用 OWC_HOST_UNPACK_WARS 覆盖。"))));
        gs.add(group("session", "会话", "会话持久化（persistence / storeDir；jdbc 时 `session.jdbc.*` 走 raw JSON）与 Cookie / 超时 / 上限默认值。均在启动时读取 → 重启生效；web.xml <session-config> 显式 session-timeout 优先于 session.timeoutMin。",
                List.of(s("session.cookieName", "Cookie 名", "JSESSIONID", "会话 Cookie 名（重启生效；默认 JSESSIONID）。"),
                        i("session.timeoutMin", "会话超时（分钟）", 30, 1, 1440, "默认会话超时（重启生效）；web.xml <session-config> 显式值优先。"),
                        b("session.httpOnly", "HttpOnly", true, "会话 Cookie HttpOnly（重启生效；默认 true）。"),
                        e("session.sameSite", "SameSite", "Lax", "会话 Cookie SameSite=Lax|Strict|None（重启生效；默认 Lax）。", "Lax", "Strict", "None"),
                        i("session.maxSessionsPerContext", "每上下文会话上限", 10000, 1, 10000000, "每 Context 活动会话上限（重启生效；达到上限且无失效会话可清理 → 新会话创建抛 IllegalStateException）。"),
                        e("session.persistence", "会话持久化", "memory", "memory = 内存；file = 每 Context 独立 FileSessionStore（session.storeDir；重启恢复；属性需 Serializable）；jdbc = 每 Context 独立 JdbcSessionStore（2026-12-26；session.jdbc.* 为 schema 外 raw JSON 键）。启动时读取 → 重启生效。", "memory", "file", "jdbc"),
                        s("session.storeDir", "会话存储目录", "work/sessions", "session.persistence=file 时相对 OWC_HOME 的存储目录。"))));
        gs.add(group("management", "管理面", "管理 REST 端口 / 绑定 / 认证 / 用户库 / 审计 / 限流。管理服务器启动时创建 → 重启生效。",
                List.of(b("management.enabled", "启用管理面", true, "false 时不启动 9080 管理服务（CLI 不可用）。"),
                        s("management.bind", "绑定地址", "127.0.0.1", "保持 127.0.0.1（仅本机）；改 0.0.0.0 会暴露管理面。"),
                        i("management.port", "管理端口", 9080, 1, 65535, null),
                        e("management.auth", "认证方式", "token", "当前支持 Bearer token。", "token"),
                        s("management.usersFile", "管理面用户库", "conf/mgmt-users", "用户库路径（相对 OWC_HOME 或绝对路径；owc-cli user-add 写入，600）；非口令字段。"),
                        b("management.audit", "审计日志", true, "写 logs/audit.jsonl（每次管理调用一条）。"),
                        i("management.rateLimitPerSec", "限流（次/秒/来源）", 10, 1, 1000, null))));
        gs.add(group("accessLog", "访问日志", "业务面访问日志开关 / 格式 / 目录。AccessLogValve 启动时装配 → 重启生效。",
                List.of(b("accessLog.enabled", "启用访问日志", true, null),
                        s("accessLog.pattern", "日志格式", "combined", "combined / clf / 自定义模式。"),
                        s("accessLog.dir", "日志目录", "logs", "相对 OWC_HOME。"))));
        gs.add(group("jsp", "JSP", "JSP 编译开关与开发模式。Deployer 启动时读取 → 重启生效。",
                List.of(b("jsp.enabled", "启用 JSP", true, "false 时不自动注册 JSP Servlet。"),
                        b("jsp.development", "JSP 开发模式", false, "true 时 JSP 变更自动重编译（生产保持 false）。"))));
        gs.add(group("websocket", "WebSocket", "空闲超时与消息上限。WebSocket 容器启动时创建 → 重启生效。",
                List.of(i("websocket.idleTimeoutMs", "空闲超时（ms）", 60000, 1000, 3600000, null),
                        i("websocket.maxMessageSize", "单条消息上限（字节）", 1048576, 1024, 104857600, null))));
        gs.add(group("waf", "应用层 WAF · 核心", "规则引擎与请求侧检查。除 enabled / mode 外均在 WAF 启动装配时读取 → 重启生效。",
                List.of(hot(b("waf.enabled", "启用 WAF（即时）", false, "可即时：管理面 WAF 控制面写 state.json；默认 server.json 为 false。")),
                        hot(e("waf.mode", "WAF 模式（即时）", "detect", "detect 只记录；block 命中即阻断；off 等同关闭。可通过控制面即时切换。", "off", "detect", "block")),
                        i("waf.paranoiaLevel", "Paranoia Level", 1, 1, 4, "CRS 偏执级别 1–4（越高越严格、误报越多）。"),
                        i("waf.anomalyThreshold", "异常分阈值", 5, 1, 100, "命中累计 >= 阈值才阻断（默认 5；演示用 3）。"),
                        e("waf.failMode", "失败模式", "open", "open = 引擎异常放行；closed = 异常拒绝。", "open", "closed"),
                        s("waf.rulesDir", "规则目录", "conf/waf", "相对 OWC_HOME（rulesets/、custom/、exclusions.json、state.json）。"),
                        s("waf.ruleset", "规则集", "owc-crs", "owc-crs（CRS 4.25.2 + OWC 自研）等。"),
                        b("waf.defaultExclusions", "默认白名单", true, "启用内置误报排除。"),
                        i("waf.maxInspectBodyBytes", "最大检查体（字节）", 131072, 0, 2147483647, null),
                        i("waf.maxArgs", "最大参数个数", 10000, 1, 100000, "默认 10000（与容器 maxParameterCount 默认对齐；R9-WAF-04）。"),
                        i("waf.scanBudgetMs", "扫描预算（ms）", 50, 1, 10000, null),
                        i("waf.maxInspectValueChars", "单值检查上限（字符）", 1024, 32, 1048576, null),
                        i("waf.ruleSoftTimeoutMs", "单规则软时间片（ms）", 2, 1, 1000, null),
                        i("waf.block.status", "阻断状态码", 403, 400, 599, null),
                        b("waf.addHeader", "添加 WAF 响应头", true, "响应带 X-OWC-WAF 等头。"),
                        b("waf.log.enabled", "启用 WAF 日志", true, null),
                        s("waf.log.file", "WAF 日志文件", "logs/waf.log", null),
                        b("waf.log.includeQuery", "日志包含 query", false, "开启会把查询串写入 waf.log（可能含敏感参数）。"),
                        i("waf.log.includeBodyBytes", "日志包含请求体字节", 0, 0, 65536, null))));
        gs.add(group("waf.ext", "应用层 WAF · 扩展防护", "撞库（IP / 账号阈值）/ 上传 / 响应侧（CRS / 钓鱼 / 检查上限 / 扫描预算）/ CSP / 威胁情报 / 自动封禁 / 规则更新（通道 / 自动应用 / 公钥）。均在 WAF 启动装配时读取 → 重启生效。",
                List.of(b("waf.login.enabled", "登录撞库防护", false, null),
                        l("waf.login.paths", "登录路径", List.of(), "如 [\"/waf-demo/login\"]；逗号分隔。"),
                        e("waf.login.action", "撞库动作", "block429", null, "block429", "block403", "log"),
                        i("waf.login.ip.maxAttempts", "每 IP 尝试次数阈值", 20, 1, 100000, "每 IP 登录尝试次数阈值（默认 20）。"),
                        i("waf.login.ip.windowSeconds", "每 IP 统计窗口（秒）", 60, 1, 86400, "每 IP 尝试计数窗口（秒；默认 60）。"),
                        i("waf.login.ip.blockSeconds", "每 IP 封禁时长（秒）", 300, 1, 86400, "每 IP 命中阈值后的封禁时长（秒；默认 300）。"),
                        i("waf.login.account.maxAttempts", "每账号尝试次数阈值", 30, 1, 100000, "每账号（跨 IP）登录尝试次数阈值（默认 30）。"),
                        i("waf.login.account.windowSeconds", "每账号统计窗口（秒）", 300, 1, 86400, "每账号尝试计数窗口（秒；默认 300）。"),
                        i("waf.login.account.blockSeconds", "每账号封禁时长（秒）", 900, 1, 86400, "每账号命中阈值后的封禁时长（秒；默认 900）。"),
                        b("waf.upload.enabled", "上传检查", false, null),
                        l("waf.upload.paths", "上传路径", List.of(), "如 [\"/waf-demo/upload\"]。"),
                        b("waf.upload.contentSniff", "内容嗅探", true, "按魔数判断真实类型。"),
                        b("waf.upload.webshellHeuristics", "WebShell 启发式", true, "检测 JSP 一句话/回显等特征。"),
                        b("waf.response.enabled", "响应侧检查", false, null),
                        b("waf.response.crs", "CRS 响应规则", true, "outbound 异常评分 >= waf.anomalyThreshold → block 模式 403。"),
                        b("waf.response.phishing", "钓鱼检测", true, "外域 form action / meta refresh / JS 跳转；block 模式 403。"),
                        i("waf.response.maxInspectBodyBytes", "响应体检查上限（字节）", 65536, 1024, 67108864, "响应体检查上限（字节；范围 1024..67108864，默认 65536；源码钳制 [1024, 64MiB]）；gzip/x-gzip 先有界解压再扫描。"),
                        i("waf.response.scanBudgetMs", "响应扫描预算（ms）", 100, 1, 10000, "响应侧扫描预算（ms；范围 1..10000，默认 100；源码 <=0 回退默认 100）。"),
                        b("waf.response.csp.enabled", "CSP 头", false, null),
                        s("waf.response.csp.policy", "CSP policy", "default-src 'self'", null),
                        b("waf.response.csp.reportOnly", "CSP Report-Only", true, "true = Content-Security-Policy-Report-Only。"),
                        l("waf.response.allowedDomains", "钓鱼检测外域白名单", List.of(), "钓鱼检测外域白名单（相等/子域）；如 [\"example.com\"]；逗号分隔。"),
                        b("waf.blocklist.enabled", "威胁情报 blocklist", false, "启用后需配置 file；内容改动可 waf reload 即时重读。"),
                        s("waf.blocklist.file", "blocklist 文件", "conf/waf/blocklist.json", null),
                        b("waf.autoban.enabled", "自动封禁", false, null),
                        i("waf.autoban.threshold", "自动封禁阈值", 5, 1, 100000, "窗口内命中次数达到即封禁。"),
                        i("waf.autoban.windowSeconds", "自动封禁窗口（秒）", 60, 1, 86400, null),
                        i("waf.autoban.banSeconds", "封禁时长（秒）", 600, 1, 86400, null),
                        b("waf.autoban.countInDetect", "detect 模式也计数", false, null),
                        b("waf.update.enabled", "规则自动更新调度", false, "启用后需重启（调度器启动时装配）；关闭时 update API 返回 503。"),
                        e("waf.update.channel", "更新通道", "lts", "owasp-crs feed 通道：lts=4.25.x / latest。", "lts", "latest"),
                        e("waf.update.feed", "更新源", "owasp-crs", "owasp-crs / url。", "owasp-crs", "url"),
                        s("waf.update.feedUrl", "自定义 feed URL", "", "feed=url 时使用。"),
                        i("waf.update.intervalHours", "更新间隔（小时）", 24, 1, 720, null),
                        b("waf.update.autoApply", "自检通过后自动切换", true, "true=自检通过后自动切换；false=只下载/校验/自检不切换。"),
                        e("waf.update.verify", "签名校验", "sha256", "sha256 / sha256+ed25519。", "sha256", "sha256+ed25519"),
                        s("waf.update.publicKey", "Ed25519 公钥", "", "verify 含 ed25519 时必填（X.509/SPKI base64 或 PEM 公钥；非口令）。"))));
        return gs;
    }
}
