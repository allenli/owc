package com.openweb.owc.management;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.openweb.owc.connector.ConnectorRequest;
import com.openweb.owc.connector.ConnectorResponse;
import com.openweb.owc.connector.RequestAdapter;
import com.openweb.owc.deployer.Deployer;
import com.openweb.owc.deployer.DeploymentState;
import com.openweb.owc.deployer.DeploymentStatus;
import com.openweb.owc.http.HttpResponseMessage;
import com.openweb.owc.http.HttpStatus;
import com.openweb.owc.monitor.MetricsSnapshot;
import com.openweb.owc.monitor.PrometheusTextFormatter;
import com.openweb.owc.security.ManagementUser;
import com.openweb.owc.security.ManagementUserStore;
import com.openweb.owc.security.Pbkdf2PasswordHash;
import com.openweb.owc.security.Role;
import com.openweb.owc.waf.WafManager;
import com.openweb.owc.waf.WafMode;

/**
 * 管理 REST API 适配器（挂在独立管理连接器的 {@link RequestAdapter} 上）。
 *
 * <p>安全：Bearer token（PBKDF2 校验）、RBAC（viewer/operator/admin）、每来源 10 req/s 限流、
 * 连续失败 5 次锁定 15 分钟、全部管理请求写 JSON 行审计日志。健康检查端点免认证。</p>
 */
public final class ManagementAdapter implements RequestAdapter {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ManagementConfig config;
    private final ManagementContext context;
    private final ManagementUserStore users;
    private final Pbkdf2PasswordHash hasher = new Pbkdf2PasswordHash();
    private final AuditLogger audit;
    private final RateLimiter rateLimiter;
    private final LoginGuard loginGuard = new LoginGuard();

    public ManagementAdapter(ManagementConfig config, ManagementContext context, Path baseDir, AuditLogger audit) {
        this.config = config;
        this.context = context;
        this.audit = audit;
        this.rateLimiter = new RateLimiter(config.rateLimitPerSec());
        ManagementUserStore loaded;
        try {
            loaded = ManagementUserStore.load(config.resolveUsersFile(baseDir));
        } catch (IOException | RuntimeException e) {
            System.err.println("[owc-management] failed to load mgmt-users: " + e);
            loaded = ManagementUserStore.parse(List.of());
        }
        this.users = loaded;
    }

    public ManagementUserStore users() {
        return users;
    }

    public RateLimiter rateLimiter() {
        return rateLimiter;
    }

    public LoginGuard loginGuard() {
        return loginGuard;
    }

    // ------------------------------------------------------------------

    @Override
    public void service(ConnectorRequest request, ConnectorResponse response) throws Exception {
        long started = System.currentTimeMillis();
        String method = request.message().method() == null ? "GET" : request.message().method().name();
        String path = request.message().path() == null ? "/" : request.message().path();
        String query = request.message().queryString();
        String remote = request.remoteAddr();
        String actor = "-";
        String roles = "";
        String action;
        int status;
        Object body;
        String detail = "";
        Outcome outcome = null;
        try {
            outcome = handle(request, method, path, query, remote);
            status = outcome.status;
            body = outcome.body;
            actor = outcome.actor;
            roles = outcome.roles;
            action = outcome.action;
            detail = outcome.detail;
        } catch (Exception e) {
            status = 500;
            body = error("internal_error", String.valueOf(e.getMessage()));
            action = method + " " + path;
            detail = e.getClass().getSimpleName();
        }
        if (outcome != null && outcome.rawText != null) {
            writeText(response, status, outcome.rawText);
        } else {
            writeJson(response, status, body);
        }
        boolean isHealth = path.equals("/api/v1/health") || path.startsWith("/api/v1/health/");
        if (config.auditEnabled() && !isHealth) {
            audit.append(AuditLogger.entry(actor, roles, remote, method, path, action, status,
                    System.currentTimeMillis() - started, detail));
        }
    }

    private Outcome handle(ConnectorRequest request, String method, String path, String query, String remote)
            throws Exception {
        // 1) 限流（每来源 10 req/s）
        if (!rateLimiter.tryAcquire(remote)) {
            return new Outcome(429, error("rate_limited", "rate limit exceeded"), "-", "",
                    "rate_limited", "");
        }
        // 2) 健康检查免认证
        if (path.equals("/api/v1/health") || path.startsWith("/api/v1/health/")) {
            return handleHealth(method, path, remote);
        }
        // 3) 连续失败锁定
        if (loginGuard.isLocked(remote)) {
            return new Outcome(423, error("locked", "too many failed attempts; try again later"),
                    "-", "", "locked", "");
        }
        // 4) 认证：Bearer token 优先；无有效 token 时回退 mTLS 客户端证书（2026-12-25）
        String authorization = request.message().header("Authorization");
        Optional<ManagementUser> authenticated = authenticate(authorization);
        ManagementUser certificateUser = null;
        if (authenticated.isEmpty()) {
            certificateUser = certificateUser(request);
        }
        if (authenticated.isEmpty() && certificateUser == null) {
            if (authorization != null) {
                loginGuard.recordFailure(remote);
            }
            return new Outcome(401, error("unauthorized", "valid Bearer token required"), "-", "",
                    "unauthorized", "");
        }
        loginGuard.reset(remote);
        ManagementUser user = authenticated.isPresent() ? authenticated.get() : certificateUser;
        String actor = user.name();
        String roles = user.rolesText();

        // 5) 路由 + RBAC
        if (path.equals("/api/v1/status") && method.equals("GET")) {
            if (!user.hasRole(Role.VIEWER)) {
                return forbidden(user, Role.VIEWER);
            }
            return new Outcome(200, statusBody(user), actor, roles, "status", "");
        }
        if (path.equals("/api/v1/metrics") && method.equals("GET")) {
            if (!user.hasRole(Role.VIEWER)) {
                return forbidden(user, Role.VIEWER);
            }
            MetricsSnapshot snapshot = context.metrics();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("timestampMs", snapshot.timestampMs());
            body.put("metrics", snapshot.values());
            return new Outcome(200, body, actor, roles, "metrics", "");
        }
        // Prometheus text exposition 0.0.4（与 /api/v1/metrics 同鉴权/同 RBAC：VIEWER；数据来自同一即时快照）
        if (path.equals("/api/v1/metrics/prometheus") && method.equals("GET")) {
            if (!user.hasRole(Role.VIEWER)) {
                return forbidden(user, Role.VIEWER);
            }
            MetricsSnapshot snapshot = context.metrics();
            String text = PrometheusTextFormatter.format(snapshot, context.metricCounterNames());
            return new Outcome(200, null, actor, roles, "metrics.prometheus", "", text);
        }
        if (path.equals("/api/v1/applications") && method.equals("GET")) {
            if (!user.hasRole(Role.VIEWER)) {
                return forbidden(user, Role.VIEWER);
            }
            return new Outcome(200, applicationsBody(), actor, roles, "applications.list", "");
        }
        if (path.equals("/api/v1/applications") && method.equals("POST")) {
            if (!user.hasRole(Role.OPERATOR)) {
                return forbidden(user, Role.OPERATOR);
            }
            return deploy(user, actor, roles, request);
        }
        if (path.equals("/api/v1/applications/reload") && method.equals("POST")) {
            if (!user.hasRole(Role.OPERATOR)) {
                return forbidden(user, Role.OPERATOR);
            }
            return reload(user, actor, roles, request);
        }
        if (path.equals("/api/v1/applications/undeploy") && method.equals("POST")) {
            if (!user.hasRole(Role.OPERATOR)) {
                return forbidden(user, Role.OPERATOR);
            }
            return undeploy(user, actor, roles, request);
        }
        // 单应用详情（GET /api/v1/applications/{ctx}）与 start/stop（POST /api/v1/applications/{ctx}/start|stop）
        if (path.startsWith("/api/v1/applications/") && !path.equals("/api/v1/applications/reload")
                && !path.equals("/api/v1/applications/undeploy")) {
            String rest = path.substring("/api/v1/applications/".length());
            if (rest.endsWith("/start") || rest.endsWith("/stop")) {
                String op = rest.endsWith("/start") ? "start" : "stop";
                String ctxRaw = rest.substring(0, rest.length() - op.length() - 1);
                if (!ctxRaw.isEmpty() && !ctxRaw.contains("/")) {
                    if (!method.equals("POST")) {
                        return new Outcome(405, error("method_not_allowed", "POST required"), actor, roles,
                                "applications." + op, "");
                    }
                    if (!user.hasRole(Role.OPERATOR)) {
                        return forbidden(user, Role.OPERATOR);
                    }
                    return manageLifecycle(actor, roles, op, ctxRaw);
                }
            } else if (!rest.isEmpty() && !rest.contains("/")) {
                if (!method.equals("GET")) {
                    return new Outcome(405, error("method_not_allowed", "GET required"), actor, roles,
                            "applications.get", "");
                }
                if (!user.hasRole(Role.VIEWER)) {
                    return forbidden(user, Role.VIEWER);
                }
                return applicationDetail(actor, roles, rest);
            }
        }
        if (path.equals("/api/v1/logs") && method.equals("GET")) {
            // R9-SEC-03（2026-12-26）：audit 日志与 /api/v1/audit 同属 admin-only（AuditLogger 约定 /
            // threat-model「审计仅 admin 可读」）；operator 经 logs?name=audit 不得绕过 admin 门禁。
            String logName = queryParam(query, "name");
            if (logName == null || logName.isBlank()) {
                logName = queryParam(query, "type");
            }
            boolean auditLog = logName != null && "audit".equalsIgnoreCase(logName.trim());
            Role required = auditLog ? Role.ADMIN : Role.OPERATOR;
            if (!user.hasRole(required)) {
                return forbidden(user, required);
            }
            return logsBody(actor, roles, query);
        }
        if (path.equals("/api/v1/config") && method.equals("GET")) {
            if (!user.hasRole(Role.VIEWER)) {
                return forbidden(user, Role.VIEWER);
            }
            return new Outcome(200, configBody(), actor, roles, "config.read", "");
        }
        if (path.equals("/api/v1/threads") && method.equals("GET")) {
            if (!user.hasRole(Role.VIEWER)) {
                return forbidden(user, Role.VIEWER);
            }
            return new Outcome(200, threadsBody(), actor, roles, "threads.read", "");
        }
        if (path.equals("/api/v1/connections") && method.equals("GET")) {
            if (!user.hasRole(Role.VIEWER)) {
                return forbidden(user, Role.VIEWER);
            }
            return new Outcome(200, connectionsBody(), actor, roles, "connections.read", "");
        }
        if (path.equals("/api/v1/audit") && method.equals("GET")) {
            if (!user.hasRole(Role.ADMIN)) {
                return forbidden(user, Role.ADMIN);
            }
            int limit = parseInt(queryParam(query, "limit"), 100);
            limit = Math.max(1, Math.min(1000, limit));
            List<Map<String, Object>> entries = new ArrayList<>();
            for (AuditEntry entry : audit.recent(limit)) {
                entries.add(entry.toMap());
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("count", entries.size());
            body.put("entries", entries);
            return new Outcome(200, body, actor, roles, "audit.read", "");
        }
        if (path.equals("/api/v1/server/shutdown") && method.equals("POST")) {
            if (!user.hasRole(Role.ADMIN)) {
                return forbidden(user, Role.ADMIN);
            }
            context.requestShutdown("management API by " + user.name());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "shutting-down");
            return new Outcome(202, body, actor, roles, "server.shutdown", "");
        }
        // WAF 控制面（Phase 10 P1）：/api/v1/waf/*
        if (path.equals("/api/v1/waf") || path.startsWith("/api/v1/waf/")) {
            return handleWaf(user, actor, roles, method, path, query, request);
        }
        // 6) 未匹配：已知路径但方法不对 → 405；其余（含 /api/v1/ 下的未知子路径）→ 404
        boolean knownPath = path.equals("/api/v1/status") || path.equals("/api/v1/metrics")
                || path.equals("/api/v1/metrics/prometheus")
                || path.equals("/api/v1/applications") || path.equals("/api/v1/applications/reload")
                || path.equals("/api/v1/applications/undeploy") || path.equals("/api/v1/audit")
                || path.startsWith("/api/v1/applications/") || path.equals("/api/v1/logs")
                || path.equals("/api/v1/server/shutdown")
                || path.equals("/api/v1/config") || path.equals("/api/v1/threads")
                || path.equals("/api/v1/connections");
        if (knownPath) {
            return new Outcome(405, error("method_not_allowed", "method " + method + " not allowed for " + path),
                    actor, roles, method + " " + path, "");
        }
        return new Outcome(404, error("not_found", "no such management resource: " + path),
                actor, roles, method + " " + path, "");
    }

    // ------------------------------------------------------------------
    // 路由实现
    // ------------------------------------------------------------------

    private Outcome handleHealth(String method, String path, String remote) {
        if (!method.equals("GET")) {
            return new Outcome(405, error("method_not_allowed", "GET required"), "-", "", "health", "");
        }
        if (path.equals("/api/v1/health/live")) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "UP");
            return new Outcome(200, body, "-", "", "health.live", "");
        }
        if (path.equals("/api/v1/health/ready")) {
            boolean ready = context.ready();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", ready ? "UP" : "DOWN");
            return new Outcome(ready ? 200 : 503, body, "-", "", "health.ready", "");
        }
        boolean ready = context.ready();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", ready ? "UP" : "DEGRADED");
        body.put("liveness", "UP");
        body.put("readiness", ready ? "UP" : "DOWN");
        body.put("server", context.serverInfo());
        body.put("uptimeMs", context.uptimeMs());
        body.put("httpPort", context.httpPort());
        return new Outcome(200, body, "-", "", "health", "");
    }

    private Map<String, Object> statusBody(ManagementUser user) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("server", context.serverInfo());
        body.put("uptimeMs", context.uptimeMs());
        body.put("httpPort", context.httpPort());
        body.put("baseDir", String.valueOf(context.baseDir()));
        body.put("ready", context.ready());
        // 优雅关闭 drain 状态（stop 开始后 true；期间 /health/ready 为 DOWN，新请求 503）
        body.put("draining", context.draining());
        Deployer deployer = context.deployer();
        body.put("applications", deployer == null ? 0 : deployer.statuses().size());
        // 当前 token 的角色（admin-console 等代理据此做写操作的角色校验；2026-12-25）
        List<String> roleNames = new ArrayList<>();
        for (Role role : user.roles()) {
            roleNames.add(role.name().toLowerCase(Locale.ROOT));
        }
        body.put("roles", roleNames);
        return body;
    }

    // ---- 运行时只读视图（2026-12-25：/api/v1/config · /threads · /connections） ----

    private Map<String, Object> configBody() throws IOException {
        Path file = context.configFile();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("configFile", file == null ? null : file.toString());
        body.put("baseDir", context.baseDir() == null ? null : context.baseDir().toString());
        body.put("readOnly", true);
        body.put("note", "只读视图（敏感值已脱敏：key 含 password/secret/token/credential → \"***\"）；"
                + "配置写入请用 admin-console 或直接编辑 server.json（除 WAF 开关/模式外更改需重启生效）；无 PUT /api/v1/config。");
        if (file == null || !Files.exists(file)) {
            body.put("exists", false);
            body.put("config", null);
            return body;
        }
        body.put("exists", true);
        body.put("size", Files.size(file));
        body.put("mtimeMs", Files.getLastModifiedTime(file).toMillis());
        Object parsed;
        try {
            parsed = MAPPER.readValue(Files.readAllBytes(file), Object.class);
        } catch (IOException e) {
            throw new IOException("cannot parse config file " + file + ": " + e.getMessage(), e);
        }
        body.put("config", redactConfig(parsed));
        return body;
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

    private Map<String, Object> threadsBody() {
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        Map<Long, Thread> threads = new HashMap<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            threads.put(t.getId(), t);
        }
        List<Map<String, Object>> list = new ArrayList<>();
        Map<String, Integer> byState = new LinkedHashMap<>();
        List<Long> ids = new ArrayList<>(threads.keySet());
        ids.sort(Long::compareTo);
        for (Long id : ids) {
            Thread t = threads.get(id);
            if (t == null) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", t.getId());
            item.put("name", t.getName());
            String state = t.getState() == null ? "UNKNOWN" : t.getState().name();
            item.put("state", state);
            item.put("daemon", t.isDaemon());
            item.put("priority", t.getPriority());
            item.put("interrupted", t.isInterrupted());
            StackTraceElement[] stack = t.getStackTrace();
            List<String> frames = new ArrayList<>();
            for (int i = 0; i < Math.min(stack.length, 8); i++) {
                frames.add(stack[i].toString());
            }
            item.put("stack", frames);
            list.add(item);
            byState.merge(state, 1, Integer::sum);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestampMs", System.currentTimeMillis());
        body.put("total", bean.getThreadCount());
        body.put("peak", bean.getPeakThreadCount());
        body.put("daemon", bean.getDaemonThreadCount());
        body.put("byState", byState);
        body.put("workerPool", context.threadPoolStats());
        // async 线程池（AsyncContext.start 的 owc-async-N：上界/队列/活跃/排队/拒绝计数）
        body.put("asyncPool", context.asyncPoolStats());
        body.put("threads", list);
        return body;
    }

    private Map<String, Object> connectionsBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestampMs", System.currentTimeMillis());
        body.putAll(context.connectionStats());
        body.put("connections", context.connectionSnapshots());
        return body;
    }

    private Map<String, Object> applicationsBody() {
        List<Map<String, Object>> apps = new ArrayList<>();
        Deployer deployer = context.deployer();
        if (deployer != null) {
            List<DeploymentStatus> statuses = new ArrayList<>(deployer.statuses());
            statuses.sort(Comparator.comparing(DeploymentStatus::contextPath));
            for (DeploymentStatus status : statuses) {
                apps.add(applicationMap(status));
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("applications", apps);
        return body;
    }

    private static Map<String, Object> applicationMap(DeploymentStatus status) {
        Map<String, Object> app = new LinkedHashMap<>();
        app.put("contextPath", status.contextPath().isEmpty() ? "/" : status.contextPath());
        app.put("state", status.state().name());
        app.put("sourcePath", status.sourcePath());
        app.put("message", status.message());
        app.put("deployTime", status.deployTime());
        app.put("updatedAt", status.updatedAt());
        return app;
    }

    /** 解码并校验 path 中的 context 段（不接受 / \ .. NUL；返回 "/name" 或 null）。 */
    private static String decodeContextPath(String raw) {
        try {
            String d = java.net.URLDecoder.decode(raw, StandardCharsets.UTF_8);
            if (d.isEmpty() || d.contains("/") || d.contains("\\") || d.contains("..") || d.contains("\0")) {
                return null;
            }
            return "/" + d;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String displayContext(String contextPath) {
        return contextPath == null || contextPath.isEmpty() ? "/" : contextPath;
    }

    /** GET /api/v1/applications/{ctx}：单应用详情（与列表项同形；未知 context → 404）。 */
    private Outcome applicationDetail(String actor, String roles, String ctxRaw) {
        String action = "applications.get";
        Deployer deployer = context.deployer();
        if (deployer == null) {
            return new Outcome(409, error("deployer_unavailable", "deployment is not enabled"), actor, roles,
                    action, ctxRaw);
        }
        String ctx = decodeContextPath(ctxRaw);
        if (ctx == null) {
            return new Outcome(400, error("bad_request", "invalid context path: " + ctxRaw), actor, roles,
                    action, ctxRaw);
        }
        DeploymentStatus status = deployer.status(ctx);
        if (status == null) {
            return new Outcome(404, error("application_not_found", "no such application: " + displayContext(ctx)),
                    actor, roles, action, ctx);
        }
        return new Outcome(200, applicationMap(status), actor, roles, action, ctx);
    }

    /** POST /api/v1/applications/{ctx}/start|stop：启动/停止已部署应用（不卸载；可再次 start）。 */
    private Outcome manageLifecycle(String actor, String roles, String op, String ctxRaw) {
        String action = "applications." + op;
        Deployer deployer = context.deployer();
        if (deployer == null) {
            return new Outcome(409, error("deployer_unavailable", "deployment is not enabled"), actor, roles,
                    action, ctxRaw);
        }
        String ctx = decodeContextPath(ctxRaw);
        if (ctx == null) {
            return new Outcome(400, error("bad_request", "invalid context path: " + ctxRaw), actor, roles,
                    action, ctxRaw);
        }
        if (deployer.status(ctx) == null) {
            return new Outcome(404, error("application_not_found", "no such application: " + displayContext(ctx)),
                    actor, roles, action, ctx);
        }
        try {
            if ("start".equals(op)) {
                deployer.start(ctx);
            } else {
                deployer.stop(ctx);
            }
            DeploymentStatus status = deployer.status(ctx);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("contextPath", displayContext(ctx));
            body.put("state", status == null ? "UNKNOWN" : status.state().name());
            return new Outcome(200, body, actor, roles, action, ctx);
        } catch (Exception e) {
            return new Outcome(400, error(op + "_failed", String.valueOf(e.getMessage())), actor, roles, action, ctx);
        }
    }

    // ------------------------------------------------------------------
    // 日志尾部（GET /api/v1/logs?tail=N&name=owc|access|audit|waf）— 2026-12-25
    // ------------------------------------------------------------------

    private static final int LOG_TAIL_DEFAULT = 200;
    private static final int LOG_TAIL_MAX = 2000;
    private static final long LOG_READ_MAX_BYTES = 2L * 1024 * 1024;

    private Outcome logsBody(String actor, String roles, String query) {
        String action = "logs.read";
        String name = queryParam(query, "name");
        if (name == null || name.isBlank()) {
            name = queryParam(query, "type");
        }
        if (name == null || name.isBlank()) {
            name = "owc";
        }
        name = name.trim().toLowerCase(Locale.ROOT);
        String file;
        switch (name) {
            case "owc" -> file = "owc.log";
            case "access" -> file = "access.log";
            case "audit" -> file = "audit.jsonl";
            case "waf" -> file = "waf.log";
            default -> {
                return new Outcome(400, error("bad_request", "unknown log name '" + name
                        + "'; use owc|access|audit|waf"), actor, roles, action, name);
            }
        }
        int tail = parseInt(queryParam(query, "tail"), LOG_TAIL_DEFAULT);
        tail = Math.max(1, Math.min(LOG_TAIL_MAX, tail));
        Path base = context.baseDir();
        Path logFile = base == null ? null : base.resolve("logs").resolve(file).normalize();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("file", String.valueOf(logFile));
        body.put("tail", tail);
        if (logFile == null || !Files.isRegularFile(logFile)) {
            body.put("exists", false);
            body.put("lines", List.of());
            body.put("count", 0);
            return new Outcome(200, body, actor, roles, action, name);
        }
        try {
            List<String> lines = new ArrayList<>();
            for (String line : tailLines(logFile, tail)) {
                lines.add(maskLogLine(line));
            }
            body.put("exists", true);
            body.put("lines", lines);
            body.put("count", lines.size());
            body.put("size", Files.size(logFile));
            body.put("masked", true);
            return new Outcome(200, body, actor, roles, action, name);
        } catch (IOException e) {
            return new Outcome(500, error("internal_error", "cannot read log: " + e.getMessage()), actor, roles,
                    action, name);
        }
    }

    /** 读文件尾部最多 maxLines 行（只读末尾 ≤2 MiB；起始在文件中间时丢弃可能不完整的第一行）。 */
    private static List<String> tailLines(Path file, int maxLines) throws IOException {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file.toFile(), "r")) {
            long len = raf.length();
            long start = Math.max(0L, len - LOG_READ_MAX_BYTES);
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            String text = new String(buf, StandardCharsets.UTF_8);
            String[] parts = text.split("\n", -1);
            List<String> out = new ArrayList<>();
            int from = start > 0 ? 1 : 0;
            for (int i = from; i < parts.length; i++) {
                String line = parts[i];
                if (line.endsWith("\r")) {
                    line = line.substring(0, line.length() - 1);
                }
                if (i == parts.length - 1 && line.isEmpty()) {
                    continue;
                }
                out.add(line);
            }
            if (out.size() > maxLines) {
                out = new ArrayList<>(out.subList(out.size() - maxLines, out.size()));
            }
            return out;
        }
    }

    /** 日志脱敏（尽力而为）：Bearer 凭据 / token、password、secret、api_key、credential 等字段值 → ***。 */
    private static String maskLogLine(String line) {
        String s = line.replaceAll("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{8,}", "$1***");
        s = s.replaceAll("(?i)((?:token|password|passwd|secret|api[_-]?key|credential)[\\w.-]*\\s*[:=]\\s*\"?)([^\"\\s,}&]+)",
                "$1***");
        return s;
    }

    // ------------------------------------------------------------------
    // multipart WAR 上传部署（POST /api/v1/applications，Content-Type: multipart/form-data）
    // ------------------------------------------------------------------

    private static final long MAX_UPLOAD_BYTES = 64L * 1024 * 1024;

    private Outcome deployUpload(String actor, String roles, ConnectorRequest request, String contentType) {
        String action = "applications.deploy";
        byte[] body = request.message().body();
        if (body == null || body.length == 0) {
            return new Outcome(400, error("bad_request", "empty multipart body"), actor, roles, action, "");
        }
        if (body.length > MAX_UPLOAD_BYTES) {
            return new Outcome(413, error("payload_too_large", "upload exceeds 64 MiB"), actor, roles, action, "");
        }
        List<MultipartFormData.Part> parts = MultipartFormData.parse(body, contentType);
        if (parts == null || parts.isEmpty()) {
            return new Outcome(400, error("bad_request", "invalid multipart/form-data (need boundary + file part)"),
                    actor, roles, action, "");
        }
        MultipartFormData.Part filePart = null;
        for (MultipartFormData.Part p : parts) {
            if (p.filename() != null && !p.filename().isBlank()
                    && ("file".equals(p.name()) || "war".equals(p.name()))) {
                filePart = p;
                break;
            }
        }
        if (filePart == null) {
            for (MultipartFormData.Part p : parts) {
                if (p.filename() != null && !p.filename().isBlank()) {
                    filePart = p;
                    break;
                }
            }
        }
        if (filePart == null) {
            return new Outcome(400, error("bad_request", "multipart field 'file' (with filename) required"),
                    actor, roles, action, "");
        }
        String filename = MultipartFormData.basename(filePart.filename());
        if (filename == null || !filename.toLowerCase(Locale.ROOT).endsWith(".war")
                || !filename.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,120}")) {
            return new Outcome(400, error("bad_request",
                    "upload filename must be a plain <name>.war (letters/digits/._-)"), actor, roles, action,
                    String.valueOf(filename));
        }
        Deployer deployer = context.deployer();
        if (deployer == null) {
            return new Outcome(409, error("deployer_unavailable", "deployment is not enabled"), actor, roles,
                    action, filename);
        }
        Path appDir = context.applicationsDir();
        if (appDir == null) {
            return new Outcome(409, error("deployer_unavailable", "applications directory unavailable"), actor,
                    roles, action, filename);
        }
        Path target = appDir.resolve(filename).normalize();
        if (!target.startsWith(appDir.normalize())) {
            return new Outcome(400, error("bad_request", "invalid upload filename"), actor, roles, action, filename);
        }
        try {
            Files.createDirectories(appDir);
            // R9-D5-06（2026-12-26）：先写同目录唯一临时文件（`.` 前缀 → HostDeployer.isArtifact 忽略，
            // 自动扫描不会看到半成品），完整写入后再原子替换目标 WAR。不再 TRUNCATE_EXISTING 直接写目标：
            // unpackWars=false 时旧应用 zipfs 仍挂载旧文件，原子替换不会截断旧 inode；扫描也不会在写入中
            // 拆掉旧应用。先写完整 → ATOMIC_MOVE/REPLACE_EXISTING（不支持原子移动时退化为 move，仍在写完后）。
            Path tmp = appDir.resolve("." + filename + ".upload-" + System.nanoTime() + ".tmp");
            boolean moved = false;
            try {
                Files.write(tmp, filePart.bytes(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                moved = true;
            } finally {
                if (!moved) {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (IOException ignored) {
                        // best effort cleanup
                    }
                }
            }
        } catch (IOException e) {
            return new Outcome(500, error("internal_error", "cannot store upload: " + e.getMessage()), actor, roles,
                    action, filename);
        }
        try {
            DeploymentStatus status = deployer.deploy(target);
            Map<String, Object> bodyOut = new LinkedHashMap<>();
            bodyOut.put("contextPath", status.contextPath().isEmpty() ? "/" : status.contextPath());
            bodyOut.put("state", status.state().name());
            bodyOut.put("uploaded", filename);
            bodyOut.put("size", filePart.bytes().length);
            return new Outcome(201, bodyOut, actor, roles, action, filename);
        } catch (Exception e) {
            try {
                Files.deleteIfExists(target); // 部署失败：清理上传制品（避免扫描线程反复尝试）
            } catch (IOException ignored) {
                // best effort
            }
            return new Outcome(400, error("deploy_failed", String.valueOf(e.getMessage())), actor, roles, action,
                    filename);
        }
    }

    private Outcome deploy(ManagementUser user, String actor, String roles, ConnectorRequest request) {
        String contentType = request.message().header("Content-Type");
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("multipart/form-data")) {
            return deployUpload(actor, roles, request, contentType);
        }
        Map<String, Object> json = readJsonBody(request);
        if (json == null) {
            return new Outcome(400, error("bad_request", "JSON body with {\"path\": \"...\"} required"),
                    actor, roles, "applications.deploy", "");
        }
        Object pathValue = json.get("path");
        if (!(pathValue instanceof String pathText) || pathText.isBlank()) {
            return new Outcome(400, error("bad_request", "missing 'path'"), actor, roles, "applications.deploy", "");
        }
        Deployer deployer = context.deployer();
        if (deployer == null) {
            return new Outcome(409, error("deployer_unavailable", "deployment is not enabled"),
                    actor, roles, "applications.deploy", String.valueOf(pathValue));
        }
        try {
            Path artifact = Path.of(pathText);
            if (!artifact.isAbsolute()) {
                Path base = context.baseDir();
                if (base != null) {
                    artifact = base.resolve(artifact); // 文档语义：相对路径按 <baseDir>（$OWC_HOME）解析
                }
            }
            DeploymentStatus status = deployer.deploy(artifact);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("contextPath", status.contextPath().isEmpty() ? "/" : status.contextPath());
            body.put("state", status.state().name());
            return new Outcome(201, body, actor, roles, "applications.deploy", String.valueOf(pathValue));
        } catch (Exception e) {
            return new Outcome(400, error("deploy_failed", String.valueOf(e.getMessage())),
                    actor, roles, "applications.deploy", String.valueOf(pathValue));
        }
    }

    private Outcome reload(ManagementUser user, String actor, String roles, ConnectorRequest request) {
        Map<String, Object> json = readJsonBody(request);
        Object cp = json == null ? null : json.get("contextPath");
        if (!(cp instanceof String contextPath)) {
            return new Outcome(400, error("bad_request", "JSON body with {\"contextPath\": \"/app\"} required"),
                    actor, roles, "applications.reload", "");
        }
        Deployer deployer = context.deployer();
        if (deployer == null) {
            return new Outcome(409, error("deployer_unavailable", "deployment is not enabled"), actor, roles,
                    "applications.reload", contextPath);
        }
        try {
            deployer.reload(contextPath);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("contextPath", contextPath.isEmpty() ? "/" : contextPath);
            body.put("state", deployer.status(contextPath) == null ? "UNKNOWN"
                    : deployer.status(contextPath).state().name());
            return new Outcome(200, body, actor, roles, "applications.reload", contextPath);
        } catch (Exception e) {
            return new Outcome(400, error("reload_failed", String.valueOf(e.getMessage())),
                    actor, roles, "applications.reload", contextPath);
        }
    }

    private Outcome undeploy(ManagementUser user, String actor, String roles, ConnectorRequest request) {
        Map<String, Object> json = readJsonBody(request);
        Object cp = json == null ? null : json.get("contextPath");
        if (!(cp instanceof String contextPath)) {
            return new Outcome(400, error("bad_request", "JSON body with {\"contextPath\": \"/app\"} required"),
                    actor, roles, "applications.undeploy", "");
        }
        Deployer deployer = context.deployer();
        if (deployer == null) {
            return new Outcome(409, error("deployer_unavailable", "deployment is not enabled"), actor, roles,
                    "applications.undeploy", contextPath);
        }
        try {
            deployer.undeploy(contextPath);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("contextPath", contextPath.isEmpty() ? "/" : contextPath);
            body.put("state", DeploymentState.UNDEPLOYED.name());
            return new Outcome(200, body, actor, roles, "applications.undeploy", contextPath);
        } catch (Exception e) {
            return new Outcome(400, error("undeploy_failed", String.valueOf(e.getMessage())),
                    actor, roles, "applications.undeploy", contextPath);
        }
    }

    // ------------------------------------------------------------------
    // WAF 控制面（Phase 10 P1，OWC-DESIGN-009）
    // ------------------------------------------------------------------

    private Outcome handleWaf(ManagementUser user, String actor, String roles, String method, String path,
                              String query, ConnectorRequest request) {
        WafManager waf = context.waf();
        if (waf == null) {
            return new Outcome(503, error("waf_unavailable", "WAF is not available on this server"),
                    actor, roles, "waf", "");
        }
        try {
            switch (path) {
                case "/api/v1/waf/status":
                    if (!method.equals("GET")) {
                        break;
                    }
                    if (!user.hasRole(Role.VIEWER)) {
                        return forbidden(user, Role.VIEWER);
                    }
                    return new Outcome(200, waf.status(), actor, roles, "waf.status", "");
                case "/api/v1/waf/rules": {
                    if (!method.equals("GET")) {
                        break;
                    }
                    if (!user.hasRole(Role.VIEWER)) {
                        return forbidden(user, Role.VIEWER);
                    }
                    String d = queryParam(query, "detail");
                    boolean detail = "1".equals(d) || "true".equalsIgnoreCase(d);
                    return new Outcome(200, waf.rules(detail), actor, roles, "waf.rules", detail ? "detail" : "");
                }
                case "/api/v1/waf/enable":
                    if (!method.equals("POST")) {
                        break;
                    }
                    if (!user.hasRole(Role.ADMIN)) {
                        return forbidden(user, Role.ADMIN);
                    }
                    return new Outcome(200, waf.setEnabled(true), actor, roles, "waf.enable", "");
                case "/api/v1/waf/disable":
                    if (!method.equals("POST")) {
                        break;
                    }
                    if (!user.hasRole(Role.ADMIN)) {
                        return forbidden(user, Role.ADMIN);
                    }
                    return new Outcome(200, waf.setEnabled(false), actor, roles, "waf.disable", "");
                case "/api/v1/waf/mode": {
                    if (!method.equals("POST")) {
                        break;
                    }
                    if (!user.hasRole(Role.ADMIN)) {
                        return forbidden(user, Role.ADMIN);
                    }
                    Map<String, Object> json = readJsonBody(request);
                    Object mv = json == null ? null : json.get("mode");
                    WafMode mode = mv instanceof String ms ? WafMode.parse(ms, null) : null;
                    if (mode == null) {
                        return new Outcome(400, error("bad_request",
                                "JSON body with {\"mode\": \"off|detect|block\"} required"),
                                actor, roles, "waf.mode", "");
                    }
                    return new Outcome(200, waf.setMode(mode), actor, roles, "waf.mode", mode.id());
                }
                case "/api/v1/waf/reset":
                    if (!method.equals("POST")) {
                        break;
                    }
                    if (!user.hasRole(Role.ADMIN)) {
                        return forbidden(user, Role.ADMIN);
                    }
                    return new Outcome(200, waf.resetState(), actor, roles, "waf.reset", "");
                case "/api/v1/waf/reload": {
                    if (!method.equals("POST")) {
                        break;
                    }
                    if (!user.hasRole(Role.OPERATOR)) {
                        return forbidden(user, Role.OPERATOR);
                    }
                    WafManager.ReloadResult rr = waf.reload();
                    if (!rr.ok()) {
                        return new Outcome(500, error("reload_failed", rr.message()), actor, roles,
                                "waf.reload", "");
                    }
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("ok", true);
                    body.put("message", rr.message());
                    body.put("included", rr.included());
                    body.put("skipped", rr.skipped());
                    body.put("atMs", rr.atMs());
                    body.put("status", waf.status());
                    return new Outcome(200, body, actor, roles, "waf.reload", "");
                }
                case "/api/v1/waf/update": {
                    if (!method.equals("POST")) {
                        break;
                    }
                    if (!user.hasRole(Role.OPERATOR)) {
                        return forbidden(user, Role.OPERATOR);
                    }
                    com.openweb.owc.waf.RuleUpdater ru = waf.updater();
                    if (ru == null) {
                        return new Outcome(503, error("update_unavailable",
                                "waf.update.enabled=false（或未启用调度器）→ 开启后重启服务器"),
                                actor, roles, "waf.update", "");
                    }
                    Map<String, Object> json = readJsonBody(request);
                    boolean checkOnly = json != null && Boolean.TRUE.equals(json.get("check"));
                    Map<String, Object> result = checkOnly ? ru.checkNow() : ru.updateNow(true);
                    int code = Boolean.FALSE.equals(result.get("ok")) ? 500 : 200;
                    return new Outcome(code, result, actor, roles,
                            checkOnly ? "waf.update.check" : "waf.update", "");
                }
                case "/api/v1/waf/rollback": {
                    if (!method.equals("POST")) {
                        break;
                    }
                    if (!user.hasRole(Role.ADMIN)) {
                        return forbidden(user, Role.ADMIN);
                    }
                    com.openweb.owc.waf.RuleUpdater ru = waf.updater();
                    if (ru == null) {
                        return new Outcome(503, error("update_unavailable",
                                "waf.update.enabled=false（或未启用调度器）→ 开启后重启服务器"),
                                actor, roles, "waf.rollback", "");
                    }
                    Map<String, Object> json = readJsonBody(request);
                    Object v = json == null ? null : json.get("version");
                    Map<String, Object> result = ru.rollback(v instanceof String vs ? vs : null);
                    int code = Boolean.FALSE.equals(result.get("ok")) ? 500 : 200;
                    return new Outcome(code, result, actor, roles, "waf.rollback", "");
                }
                default:
                    return new Outcome(404, error("not_found", "no such management resource: " + path),
                            actor, roles, method + " " + path, "");
            }
            return new Outcome(405, error("method_not_allowed", "method " + method + " not allowed for " + path),
                    actor, roles, method + " " + path, "");
        } catch (Exception e) {
            return new Outcome(500, error("waf_error", String.valueOf(e.getMessage())), actor, roles,
                    "waf.error", e.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------
    // 认证 / 辅助
    // ------------------------------------------------------------------

    private Optional<ManagementUser> authenticate(String authorization) {
        if (authorization == null) {
            return Optional.empty();
        }
        String header = authorization.trim();
        if (header.length() <= 7 || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return Optional.empty();
        }
        String token = header.substring(7).trim();
        if (token.isEmpty()) {
            return Optional.empty();
        }
        return users.authenticate(token, hasher);
    }

    /**
     * mTLS（2026-12-25）：受信客户端证书 → 取 subject CN 作为 {@code mgmt-users} 用户名（角色沿用该用户）。
     * 无证书 / 未映射（CN 不在 mgmt-users）/ 解析失败 → null（此时若无有效 Bearer token → 401）。
     */
    private ManagementUser certificateUser(ConnectorRequest request) {
        X509Certificate[] certs;
        try {
            certs = request.peerCertificates();
        } catch (RuntimeException e) {
            return null;
        }
        if (certs == null || certs.length == 0 || certs[0] == null) {
            return null;
        }
        String cn = commonName(certs[0]);
        if (cn == null || cn.isBlank()) {
            return null;
        }
        return users.forName(cn.trim()).orElse(null);
    }

    /** 取 X.509 subject 的 CN（仅解析 CN；解析失败 → null）。 */
    private static String commonName(X509Certificate cert) {
        try {
            javax.naming.ldap.LdapName name = new javax.naming.ldap.LdapName(
                    cert.getSubjectX500Principal().getName());
            for (javax.naming.ldap.Rdn rdn : name.getRdns()) {
                if ("CN".equalsIgnoreCase(rdn.getType())) {
                    Object v = rdn.getValue();
                    return v == null ? null : String.valueOf(v);
                }
            }
        } catch (javax.naming.InvalidNameException | RuntimeException e) {
            return null;
        }
        return null;
    }

    private Outcome forbidden(ManagementUser user, Role required) {
        return new Outcome(403, error("forbidden", "requires role " + required.name().toLowerCase(Locale.ROOT)),
                user.name(), user.rolesText(), "forbidden", "");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readJsonBody(ConnectorRequest request) {
        byte[] bytes = request.message().body();
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        try {
            Object parsed = MAPPER.readValue(bytes, Object.class);
            return parsed instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String queryParam(String query, String name) {
        if (query == null) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            if (key.equals(name)) {
                return eq >= 0 ? pair.substring(eq + 1) : "";
            }
        }
        return null;
    }

    private static int parseInt(String text, int def) {
        if (text == null || text.isEmpty()) {
            return def;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static Map<String, Object> error(String code, String message) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("error", code);
        map.put("message", message == null ? "" : message);
        return map;
    }

    private static void writeJson(ConnectorResponse response, int status, Object body) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(body);
        HttpResponseMessage message = response.message();
        HttpStatus known = HttpStatus.fromCode(status);
        if (known != null) {
            message.status(known);
        } else {
            message.status(status, defaultReason(status));
        }
        message.headers().set("Content-Type", "application/json; charset=utf-8");
        message.headers().set("Cache-Control", "no-store");
        message.headers().set("X-Content-Type-Options", "nosniff");
        response.output().write(bytes);
    }

    /** Prometheus 文本响应（Content-Type: text/plain; version=0.0.4; charset=utf-8；与 JSON 同样 no-store/nosniff）。 */
    private static void writeText(ConnectorResponse response, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        HttpResponseMessage message = response.message();
        HttpStatus known = HttpStatus.fromCode(status);
        if (known != null) {
            message.status(known);
        } else {
            message.status(status, defaultReason(status));
        }
        message.headers().set("Content-Type", PrometheusTextFormatter.CONTENT_TYPE);
        message.headers().set("Cache-Control", "no-store");
        message.headers().set("X-Content-Type-Options", "nosniff");
        response.output().write(bytes);
    }

    private static String defaultReason(int code) {
        return switch (code) {
            case 423 -> "Locked";
            case 201 -> "Created";
            case 202 -> "Accepted";
            default -> "Status";
        };
    }

    private static final class Outcome {
        final int status;
        final Object body;
        final String actor;
        final String roles;
        final String action;
        final String detail;
        /** 非 null → 原样文本响应（Prometheus 等），否则按 JSON 写 body。 */
        final String rawText;

        Outcome(int status, Object body, String actor, String roles, String action, String detail) {
            this(status, body, actor, roles, action, detail, null);
        }

        Outcome(int status, Object body, String actor, String roles, String action, String detail, String rawText) {
            this.status = status;
            this.body = body;
            this.actor = actor;
            this.roles = roles;
            this.action = action;
            this.detail = detail;
            this.rawText = rawText;
        }
    }

    /** 测试辅助：解码响应体 JSON（供集成测试断言）。 */
    public static Map<String, Object> decode(byte[] body) throws IOException {
        return MAPPER.readValue(new String(body, StandardCharsets.UTF_8), Map.class);
    }
}
