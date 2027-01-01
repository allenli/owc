package com.openweb.owc.waf;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.container.Pipeline;
import com.openweb.owc.core.Version;
import com.openweb.owc.core.scheduler.Scheduler;
import com.openweb.owc.monitor.Counter;
import com.openweb.owc.monitor.MetricsRegistry;
import com.openweb.owc.servlet.RequestImpl;
import com.openweb.owc.servlet.ResponseImpl;

/**
 * WAF 运行时控制面 + 请求/响应检查入口（OWC-DESIGN-009；P1 + P2/P3）。
 *
 * <p>持有不可变 {@link Runtime} 快照（配置/规则集/排除项/引擎 + 各功能组件 + 生效 enabled/mode），运行期通过
 * {@link #setEnabled(boolean)}/{@link #setMode(WafMode)}/{@link #reload()}/{@link #resetState()}
 * 原子替换；持久态写 {@code conf/waf/state.json}。{@link #attach(Pipeline)} 后按 active 增删 {@link WafValve}。</p>
 *
 * <p>检查顺序（{@link #inspect}）：自动封禁 → 威胁情报 blocklist → 上传检测 → 签名引擎（CRS+OWC 规则）→ 登录撞库防护。
 * 响应侧（{@link #afterResponse}）：CSP 响应头 → 响应规则（CRS 950–956）→ 响应钓鱼检测。</p>
 */
public final class WafManager {

    private static final Logger LOG = LoggerFactory.getLogger(WafManager.class);

    /** 一次重载的结果。 */
    public record ReloadResult(boolean ok, String message, int included, int skipped, long atMs) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", ok);
            m.put("message", message);
            m.put("included", included);
            m.put("skipped", skipped);
            m.put("atMs", atMs);
            return m;
        }
    }

    private static final class Runtime {
        final WafConfig cfg;
        final WafFeatureConfig feats;
        final WafRuleSet ruleSet;
        final WafExclusions exclusions;
        final WafEngine engine;
        final LoginProtector loginProtector;
        final UploadInspector uploadInspector;
        final WafBlocklist blocklist;
        final AutoBan autoBan;
        final boolean requestActive;
        final boolean responseActive;
        final boolean cspActive;
        final boolean active;
        final WafMode effectiveMode;
        final long loadedAtMs;
        final String loadError;

        Runtime(WafConfig cfg, WafFeatureConfig feats, WafRuleSet ruleSet, WafExclusions exclusions,
                WafEngine engine, LoginProtector loginProtector, UploadInspector uploadInspector,
                WafBlocklist blocklist, AutoBan autoBan, boolean requestActive, boolean responseActive,
                boolean cspActive, boolean active, WafMode effectiveMode, long loadedAtMs, String loadError) {
            this.cfg = cfg;
            this.feats = feats;
            this.ruleSet = ruleSet;
            this.exclusions = exclusions;
            this.engine = engine;
            this.loginProtector = loginProtector;
            this.uploadInspector = uploadInspector;
            this.blocklist = blocklist;
            this.autoBan = autoBan;
            this.requestActive = requestActive;
            this.responseActive = responseActive;
            this.cspActive = cspActive;
            this.active = active;
            this.effectiveMode = effectiveMode;
            this.loadedAtMs = loadedAtMs;
            this.loadError = loadError;
        }
    }

    private final WafConfig config;
    private final MetricsRegistry metrics;
    private final WafEventLogger eventLogger;
    private final Counter cRequests;
    private final Counter cDetected;
    private final Counter cBlocked;
    private final Counter cErrors;
    private final Counter cLoginBlocked;
    private final Counter cUploadBlocked;
    private final Counter cThreatBlocked;
    private final Counter cResponseBlocked;
    private final Counter cAutobanBans;
    private final Counter cArgsTruncated;

    private volatile Runtime runtime;
    private volatile WafStateStore.State state;
    private volatile Pipeline pipeline;
    private volatile WafValve valve;
    private volatile boolean valveAttached;
    /** R9-D5-04：WAF 阀一旦首次启用即常驻 pipeline（不再运行期 remove，避免共享 Valve.next 被并发重写跳过 WAF）。 */
    private volatile boolean valveResident;
    private final Object controlLock = new Object();
    private volatile ReloadResult lastReload;
    private final long createdAtMs = System.currentTimeMillis();
    private final long startedAtMs = System.currentTimeMillis();
    /** P2 RuleUpdater（可选；由 startUpdater 创建；null = 未启用/未启动）。 */
    private volatile RuleUpdater updater;

    public WafManager(WafConfig config, MetricsRegistry metrics) {
        this.config = config;
        this.metrics = metrics;
        this.state = WafStateStore.load(config.stateFile());
        this.eventLogger = new WafEventLogger(config.logFile(), config.logEnabled(),
                config.logIncludeQuery(), config.logIncludeBodyBytes(), config.logMaxBytes(),
                config.logKeepFiles());
        if (metrics != null) {
            this.cRequests = metrics.counter("owc.waf.requests");
            this.cDetected = metrics.counter("owc.waf.detected");
            this.cBlocked = metrics.counter("owc.waf.blocked");
            this.cErrors = metrics.counter("owc.waf.errors");
            this.cLoginBlocked = metrics.counter("owc.waf.login.blocked");
            this.cUploadBlocked = metrics.counter("owc.waf.upload.blocked");
            this.cThreatBlocked = metrics.counter("owc.waf.threat.blocked");
            this.cResponseBlocked = metrics.counter("owc.waf.response.blocked");
            this.cAutobanBans = metrics.counter("owc.waf.autoban.bans");
            this.cArgsTruncated = metrics.counter("owc.waf.args.truncated");
            metrics.gauge("owc.waf.rules.loaded", () -> {
                Runtime r = runtime;
                return r == null || r.ruleSet == null ? 0 : r.ruleSet.includedCount();
            });
        } else {
            this.cRequests = null;
            this.cDetected = null;
            this.cBlocked = null;
            this.cErrors = null;
            this.cLoginBlocked = null;
            this.cUploadBlocked = null;
            this.cThreatBlocked = null;
            this.cResponseBlocked = null;
            this.cAutobanBans = null;
            this.cArgsTruncated = null;
        }
        this.runtime = buildRuntime();
        warmUp(this.runtime);
        LOG.info("WAF initialized: active={}, mode={}, rules={} (included={}, skipped={}), request={}, response={}, csp={}",
                runtime.active, runtime.effectiveMode.id(),
                runtime.ruleSet == null ? "?" : runtime.ruleSet.name(),
                runtime.ruleSet == null ? 0 : runtime.ruleSet.includedCount(),
                runtime.ruleSet == null ? 0 : runtime.ruleSet.skippedCount(),
                runtime.requestActive, runtime.responseActive, runtime.cspActive);
    }

    private Runtime buildRuntime() {
        return buildRuntime(state);
    }

    /** R9-D5-02：按候选 state 构建运行时（不修改字段；供控制面先校验后提交，失败保留旧 runtime/state）。 */
    private Runtime buildRuntime(WafStateStore.State st) {
        boolean enabled = st.enabled() != null ? st.enabled() : config.enabled();
        WafMode mode = st.mode() != null ? st.mode() : config.mode();
        WafFeatureConfig f = config.features();
        String rsName = st.ruleset() != null && !st.ruleset().isBlank() ? st.ruleset() : config.ruleset();
        WafConfig effCfg = config.withRuleset(rsName);
        try {
            WafRuleSet rs = WafRuleSetLoader.load(effCfg);
            WafExclusions ex = WafExclusions.load(config.exclusionsFile(), config.defaultExclusions());
            WafEngine engine = new WafEngine(rs, ex, config.paranoiaLevel(), config.anomalyThreshold(),
                    config.scanBudgetMs(), config.maxInspectValueChars(), f.response.scanBudgetMs,
                    config.ruleSoftTimeoutMs(), config.crs());
            LoginProtector lp = f.login.enabled ? new LoginProtector(f.login) : null;
            UploadInspector up = f.upload.enabled ? new UploadInspector(f.upload) : null;
            WafBlocklist bl = null;
            if (f.blocklist.enabled) {
                bl = WafBlocklist.load(f.blocklist.file);
            }
            AutoBan ab = f.autoban.enabled ? new AutoBan(f.autoban) : null;
            boolean requestActive = enabled && mode != WafMode.OFF;
            boolean responseActive = f.response.enabled;
            boolean cspActive = f.response.cspEnabled;
            boolean active = requestActive || responseActive || cspActive;
            return new Runtime(config, f, rs, ex, engine, lp, up, bl, ab, requestActive, responseActive, cspActive,
                    active, mode, System.currentTimeMillis(), null);
        } catch (Exception e) {
            LOG.warn("WAF ruleset load failed: {}", e.toString());
            WafExclusions ex = WafExclusions.load(config.exclusionsFile(), config.defaultExclusions());
            boolean responseActive = f.response.enabled;
            boolean cspActive = f.response.cspEnabled;
            return new Runtime(config, f, null, ex, null, null, null, null, null, false, responseActive, cspActive,
                    responseActive || cspActive, mode, System.currentTimeMillis(),
                    e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /** 候选 state 若声明请求侧启用但规则集加载失败（engine==null）→ 拒绝（保留 last-known-good）。 */
    private Runtime buildCandidateOrThrow(WafStateStore.State candidate) throws java.io.IOException {
        Runtime nr = buildRuntime(candidate);
        boolean wantsRequest = candidate.enabled() != null ? candidate.enabled() : config.enabled();
        WafMode m = candidate.mode() != null ? candidate.mode() : config.mode();
        if (wantsRequest && m != WafMode.OFF && (nr == null || nr.engine == null)) {
            throw new java.io.IOException("规则集不可用（保留旧版）: "
                    + (nr == null || nr.loadError == null ? "unknown" : nr.loadError));
        }
        return nr;
    }

    public WafConfig config() {
        return config;
    }

    public boolean active() {
        Runtime r = runtime;
        return r != null && r.active;
    }

    public WafMode effectiveMode() {
        Runtime r = runtime;
        return r == null ? WafMode.OFF : r.effectiveMode;
    }

    /** 引擎直接求值（测试/离线用；不应用 block 响应/日志）。 */
    public WafVerdict evaluate(WafRequestContext ctx) {
        Runtime r = runtime;
        if (r == null || r.engine == null) {
            return WafVerdict.clean();
        }
        return r.engine.evaluate(ctx);
    }

    // ------------------------------------------------------------------ pipeline 接线

    public void attach(Pipeline pipeline) {
        this.pipeline = pipeline;
        syncValve();
    }

    private void syncValve() {
        Pipeline p = pipeline;
        if (p == null) {
            return;
        }
        Runtime r = runtime;
        boolean active = r != null && r.active;
        if (active) {
            if (valve == null) {
                valve = new WafValve(this);
            }
            if (!valveResident) {
                p.addValve(valve);
                valveResident = true;
            }
            valveAttached = true;
        } else {
            // R9-D5-04：不 removeValve——阀常驻，按 runtime 早退（inspect/prepareResponse/afterResponse 均为 O(1) 空操作）。
            // valveAttached 保持「当前逻辑启用/已接入」语义（关闭后 false），兼容既有 status/测试。
            valveAttached = false;
        }
    }

    public boolean valveAttached() {
        return valveAttached;
    }

    // ------------------------------------------------------------------ 请求检查

    /**
     * 检查一个请求。返回 true = 已写出拦截响应（Valve 短路）；false = 继续调用链。
     */
    public boolean inspect(RequestImpl request, ResponseImpl response) {
        Runtime rt = runtime;
        if (rt == null || !rt.requestActive || rt.engine == null) {
            return false;
        }
        inc(cRequests);
        WafRequestContext ctx;
        try {
            ctx = WafRequestContext.of(request, rt.cfg);
        } catch (Throwable t) {
            return fail(rt, null, response, t);
        }
        try {
            if (rt.exclusions.allowRequest(ctx)) {
                return false;
            }
            // R9-WAF-04：参数提取被 waf.maxArgs / maxInspectValueChars 截断时记指标 + ARGS-TRUNCATED 事件
            // （避免“超限截断”静默发生；默认 maxArgs=10000 与容器 maxParameterCount 默认对齐）。
            if (ctx.argsTruncated()) {
                inc(cArgsTruncated);
                logArgsTruncated(rt, ctx);
            }
            boolean blockMode = rt.effectiveMode == WafMode.BLOCK;

            // 0) 自动封禁（已封 IP → 直接拦截）
            if (rt.autoBan != null) {
                String ip = clientIp(rt, ctx);
                if (rt.autoBan.isBanned(ip)) {
                    boolean wrote = emitGuard(rt, ctx, response, blockMode, 991101, "AUTOBAN", "WARNING",
                            "Client IP temporarily auto-banned", "REMOTE_ADDR", "AUTO-BAN", 0, true);
                    if (wrote) {
                        return true;
                    }
                }
            }

            // 1) 威胁情报 blocklist
            if (rt.blocklist != null) {
                WafBlocklist.Hit h = rt.blocklist.match(ctx);
                if (h != null) {
                    inc(cThreatBlocked);
                    boolean wrote = emitGuard(rt, ctx, response, blockMode, h.ruleId(), "THREAT", "WARNING",
                            h.message(), h.matchedVar(), h.code(), 0, true);
                    registerViolation(rt, ctx);
                    if (wrote) {
                        return true;
                    }
                }
            }

            // 2) 上传/木马检测（在签名引擎前：避免大 body 的 CRS 扫描成本）
            if (rt.uploadInspector != null) {
                List<UploadInspector.Finding> fs = rt.uploadInspector.inspect(ctx);
                for (UploadInspector.Finding f : fs) {
                    int id = uploadRuleId(f.code());
                    inc(cUploadBlocked);
                    boolean wrote = emitGuard(rt, ctx, response, blockMode, id, "UPLOAD", "CRITICAL",
                            f.message() + " [" + f.fileName() + "]", "MULTIPART:" + f.fileName(), f.code(), 0, true);
                    registerViolation(rt, ctx);
                    if (wrote) {
                        return true;
                    }
                }
            }

            // 3) 签名引擎（CRS 请求侧 + OWC 自研规则）
            WafVerdict verdict = rt.engine.evaluate(ctx);
            if (verdict.matched()) {
                inc(cDetected);
                boolean block = verdict.blocked() && blockMode;
                if (block) {
                    inc(cBlocked);
                }
                String action = block ? "blocked" : "detected";
                logMatches(rt, ctx, verdict, action);
                if (rt.cfg.addHeader()) {
                    response.setHeader(WafBlockResponse.HEADER_WAF, action);
                }
                response.setHeader(WafBlockResponse.HEADER_REQUEST_ID, ctx.requestId());
                if (block) {
                    registerViolation(rt, ctx);
                    WafBlockResponse.write(response, rt.cfg, ctx.requestId(), "blocked");
                    return true;
                }
                if (verdict.blocked()) {
                    registerViolation(rt, ctx);
                }
            }

            // 4) 登录撞库/暴力破解防护
            if (rt.loginProtector != null) {
                LoginProtector.Decision d = rt.loginProtector.check(ctx);
                if (d.matched()) {
                    boolean block = d.block() && blockMode;
                    if (block) {
                        inc(cLoginBlocked);
                        logGuard(rt, ctx, "blocked", d.ruleId(), "LOGIN", "WARNING", d.message(), d.matchedVar(),
                                d.code(), d.retryAfterSeconds());
                        if (rt.cfg.addHeader()) {
                            response.setHeader(WafBlockResponse.HEADER_WAF, "blocked");
                        }
                        response.setHeader(WafBlockResponse.HEADER_REQUEST_ID, ctx.requestId());
                        WafBlockResponse.write(response, rt.cfg, ctx.requestId(), "blocked", d.status(),
                                d.retryAfterSeconds());
                        registerViolation(rt, ctx);
                        return true;
                    }
                    logGuard(rt, ctx, "detected", d.ruleId(), "LOGIN", "WARNING", d.message(), d.matchedVar(),
                            d.code(), d.retryAfterSeconds());
                    if (rt.cfg.addHeader()) {
                        response.setHeader(WafBlockResponse.HEADER_WAF, "detected");
                    }
                    response.setHeader(WafBlockResponse.HEADER_REQUEST_ID, ctx.requestId());
                }
            }
            return false;
        } catch (Throwable t) {
            return fail(rt, ctx, response, t);
        }
    }

    private static int uploadRuleId(String code) {
        return switch (code == null ? "" : code) {
            case "UPLOAD-EXT" -> 990201;
            case "UPLOAD-NAME" -> 990202;
            case "UPLOAD-MIME" -> 990203;
            case "UPLOAD-EMBEDDED-SCRIPT" -> 990204;
            case "UPLOAD-WEBSHELL" -> 990205;
            default -> 990299;
        };
    }

    private static String clientIp(Runtime rt, WafRequestContext ctx) {
        return LoginProtector.resolveClientIp(rt.feats.login.trustedProxies, ctx);
    }

    /** 自动封禁累计（仅 block 模式命中，或 autoban.countInDetect=true）。 */
    private void registerViolation(Runtime rt, WafRequestContext ctx) {
        if (rt.autoBan == null) {
            return;
        }
        boolean blockMode = rt.effectiveMode == WafMode.BLOCK;
        if (!blockMode && !rt.feats.autoban.countInDetect) {
            return;
        }
        String ip = clientIp(rt, ctx);
        boolean banned = rt.autoBan.recordViolation(ip);
        if (banned) {
            inc(cAutobanBans);
            logGuard(rt, ctx, "detected", 991102, "AUTOBAN", "WARNING",
                    "Auto-ban triggered for IP " + ip + " (threshold=" + rt.feats.autoban.threshold + " / "
                            + rt.feats.autoban.windowSeconds + "s, ban=" + rt.feats.autoban.banSeconds + "s)",
                    "REMOTE_ADDR", "AUTO-BAN-TRIGGER", rt.feats.autoban.banSeconds);
        }
    }

    /** guard 命中（非签名规则）：记录事件，block 模式写响应并返回 true。 */
    private boolean emitGuard(Runtime rt, WafRequestContext ctx, ResponseImpl response, boolean blockMode,
                              int ruleId, String family, String severity, String msg, String matchedVar,
                              String code, int retryAfterSeconds, boolean blockWorthy) {
        boolean block = blockMode && blockWorthy;
        if (block) {
            inc(cBlocked);
            logGuard(rt, ctx, "blocked", ruleId, family, severity, msg, matchedVar, code, retryAfterSeconds);
            if (rt.cfg.addHeader()) {
                response.setHeader(WafBlockResponse.HEADER_WAF, "blocked");
            }
            response.setHeader(WafBlockResponse.HEADER_REQUEST_ID, ctx.requestId());
            int status = 429 == retryAfterSeconds ? 429 : rt.cfg.blockStatus();
            WafBlockResponse.write(response, rt.cfg, ctx.requestId(), "blocked", status, retryAfterSeconds);
            return true;
        }
        logGuard(rt, ctx, "detected", ruleId, family, severity, msg, matchedVar, code, retryAfterSeconds);
        if (rt.cfg.addHeader()) {
            response.setHeader(WafBlockResponse.HEADER_WAF, "detected");
        }
        response.setHeader(WafBlockResponse.HEADER_REQUEST_ID, ctx.requestId());
        return false;
    }

    private void logGuard(Runtime rt, WafRequestContext ctx, String action, int ruleId, String family,
                          String severity, String msg, String matchedVar, String code, int retryAfter) {
        Map<String, Object> e = baseEvent(rt, ctx, action);
        e.put("ruleId", ruleId);
        e.put("ruleFamily", family);
        e.put("severity", severity);
        e.put("msg", msg);
        e.put("score", 0);
        e.put("phase", 0);
        e.put("matchedVar", matchedVar == null ? "" : matchedVar);
        e.put("code", code == null ? "" : code);
        if (retryAfter > 0) {
            e.put("retryAfter", retryAfter);
        }
        eventLogger.log(e);
    }

    // ------------------------------------------------------------------ 响应侧（P3）

    /**
     * 响应后处理（Valve 在 next() 返回后调用）：CSP 响应头；若 {@code waf.response.enabled} →
     * CRS 950–956 响应规则 + 响应钓鱼检测（detect 记录 / block 时替换为 403 容器页）。
     */
    /**
     * 2026-12-26 R6 审查 F3/L2（Major）：在调用应用链之前（首次 flush/streaming 之前）应用响应侧前置策略：
     *  - {@code waf.response.enabled}（响应体扫描：CRS 950–956 / 钓鱼）：关闭本请求的 h2 应用层流式输出 →
     *    响应整包缓冲，由 {@link #afterResponse} 完整扫描并正确 block/detect。否则首块 >8KiB 自动 flush 后
     *    WAF 只能记录 blocked 却已发送 200（或整段绕过），构成安全控制 fail-open。
     *  - {@code waf.response.csp.enabled}：提前设置 CSP 头 → 静态/flush/sendfile/h2 流式等 later-committed
     *    响应不再因 afterResponse 时 setHeader no-op 而缺失 CSP（CSP-only 不关闭流式）。
     * 仅当 {@link #inspect} 放行（未请求拦截）时由 {@link WafValve} 调用。
     */
    void prepareResponse(RequestImpl request, ResponseImpl response) {
        Runtime rt = runtime;
        if (rt == null || response == null) {
            return;
        }
        if (rt.responseActive) {
            // R7-CROSS-01：不再无条件关闭 h2 应用层流式。改为有界缓冲（上限 maxBufferedBytes）：应用显式
            // flush 或缓冲超限时先扫描已缓冲前缀（block/detect 仍然生效），未拦截则切回流式并跳过后段扫描。
            WafFeatureConfig.Response rc = rt.feats.response;
            int cap = Math.max(rc.maxInspectBodyBytes, rc.maxBufferedBytes);
            response.enableWafResponseBuffering(cap, (resp) ->
                    handleResponseBufferBoundary(rt, request, resp));
        }
        if (rt.cspActive) {
            applyCsp(rt, response);
        }
    }

    /** R7-CROSS-01：有界缓冲边界（应用显式 flush / 缓冲超限）：扫描已缓冲前缀；未拦截返回 false 由 ResponseImpl 切回流式。 */
    private boolean handleResponseBufferBoundary(Runtime rt, RequestImpl request, ResponseImpl response) {
        try {
            boolean blocked = scanResponse(rt, request, response);
            if (!blocked) {
                logResponseScanBoundary(request);
            }
            return blocked;
        } catch (Throwable t) {
            logResponseError(request, t);
            return false;
        }
    }

    /** 记录响应体扫描在流式边界截断（后续字节未扫描）；供审计/排障，不阻断响应。 */
    private void logResponseScanBoundary(RequestImpl request) {
        try {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("requestId", request.getRequestId());
            e.put("method", request.getMethod());
            e.put("path", request.getRequestURI());
            e.put("action", "error");
            e.put("ruleId", 0);
            e.put("ruleFamily", "RESPONSE-SKIP");
            e.put("severity", "NOTICE");
            e.put("msg", "WAF response body scan stopped at streaming boundary; remaining bytes are not inspected");
            e.put("phase", 4);
            e.put("matchedVar", "RESPONSE_BODY");
            e.put("engine", "owc-waf/" + Version.VERSION);
            eventLogger.log(e);
        } catch (RuntimeException ignored) {
            // 审计失败不影响响应
        }
    }

    /** R9-WAF-04：参数提取截断事件（ARGS-TRUNCATED，NOTICE；不阻断请求，仅提示存在未检查参数）。 */
    private void logArgsTruncated(Runtime rt, WafRequestContext ctx) {
        try {
            Map<String, Object> e = baseEvent(rt, ctx, "error");
            e.put("ruleId", 0);
            e.put("ruleFamily", "ARGS-TRUNCATED");
            e.put("severity", "NOTICE");
            e.put("msg", "WAF args extraction truncated at maxArgs=" + rt.cfg.maxArgs()
                    + " / maxInspectValueChars=" + rt.cfg.maxInspectValueChars()
                    + " (collections=" + ctx.argsTruncatedKinds()
                    + "); remaining parameters/values are not inspected");
            e.put("phase", 0);
            e.put("matchedVar", "ARGS");
            eventLogger.log(e);
        } catch (RuntimeException ignored) {
            // 审计失败不影响请求
        }
    }

    private void logResponseError(RequestImpl request, Throwable t) {
        inc(cErrors);
        LOG.warn("WAF response inspection error: {}", t.toString());
        WafEventLogger lg = eventLogger;
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("requestId", request.getRequestId());
        e.put("method", request.getMethod());
        e.put("path", request.getRequestURI());
        e.put("action", "error");
        e.put("ruleId", 0);
        e.put("ruleFamily", "error");
        e.put("severity", "ERROR");
        e.put("msg", "WAF response inspection error: " + abbreviate(t.toString(), 200));
        e.put("engine", "owc-waf/" + Version.VERSION);
        lg.log(e);
    }

    public void afterResponse(RequestImpl request, ResponseImpl response) {
        Runtime rt = runtime;
        if (rt == null) {
            return;
        }
        WafFeatureConfig.Response rc = rt.feats.response;
        if (!rc.cspEnabled && !rc.enabled) {
            return;
        }
        try {
            if (rc.cspEnabled) {
                applyCsp(rt, response);
            }
            if (!rc.enabled) {
                return;
            }
            // R7-CROSS-01：有界缓冲边界已扫描前缀（并可能已 block/detect / 切回流式）→ 不重复扫描。
            if (response.isWafBufferBoundaryHandled()) {
                return;
            }
            // R9-D5-01：同一响应只扫描一次（afterResponse 与最终提交钩子幂等）。
            if (!response.markWafResponseScanned()) {
                return;
            }
            scanResponse(rt, request, response);
        } catch (Throwable t) {
            logResponseError(request, t);
        }
    }

    /**
     * 响应体扫描与动作（CRS 950–956 / 钓鱼检测）：返回 true 表示已按 block 模式拦截并改写为 403。
     * 同一逻辑同时服务于 afterResponse（整包缓冲响应）与有界缓冲边界（R7-CROSS-01）。
     */
    private boolean scanResponse(Runtime rt, RequestImpl request, ResponseImpl response) {
        WafFeatureConfig.Response rc = rt.feats.response;
        WafRequestContext ctx = WafRequestContext.of(request, rt.cfg);
        if (rt.exclusions.allowRequest(ctx)) {
            return false;
        }
        Map<String, List<String>> rh = new LinkedHashMap<>();
        for (String[] pair : response.headerPairs()) {
            rh.computeIfAbsent(pair[0], k -> new ArrayList<>()).add(pair[1]);
        }
        String ct = response.getContentType();
        int bodyCap = Math.max(1024, rc.maxInspectBodyBytes);
        byte[] body;
        if (response.hasFileBody()) {
            // 2026-12-26 第五轮：sendfile 文件体响应此前 bodyBytes() 为空 → 响应规则被绕过；
            // 改为有界读取文件前缀（文本类；≤ maxInspectBodyBytes）进入同一扫描管线。
            body = readSendfileBodyPrefix(response, bodyCap, ct);
        } else {
            body = response.bodyBytes();
        }

        // 响应压缩体（Content-Encoding: gzip / x-gzip / deflate）：扫描前有界解压（防压缩炸弹；超限只扫上限前缀）。
        // 解压成功后 WAF 上下文按「解码后的实体」呈现：移除 Content-Encoding / Content-Length，
        // 否则 CRS 950010（RESPONSE_HEADERS:Content-Encoding 命中 → skipAfter 整族 body 规则）会把 950–956 全部跳过。
        String contentEncoding = headerValue(rh, "Content-Encoding");
        WafResponseBodyDecoder.Result decoded = WafResponseBodyDecoder.decode(contentEncoding, body, bodyCap);
        boolean bodyDecoded = false;
        if (decoded.error() != null) {
            if (decoded.unsupported()) {
                // 未支持的合法压缩编码（br/zstd/多编码）：明确跳过 body 扫描（不 fail-closed）；
                // phase 3 响应头规则仍照常运行。
                LOG.debug("WAF response body scan skipped: {}", decoded.error());
                logResponseDecodeIssue(rt, ctx, decoded.error());
            } else {
                // 声明 gzip/deflate 但内容非法/截断：安全边界——不崩溃、不当作明文乱扫。
                // failMode=open（默认）：记 error 事件/指标并跳过 body 扫描（响应原样返回，phase 3 头规则照常）；
                // failMode=closed：与引擎失败语义一致 → 容器 403（不泄露内部细节）。
                inc(cErrors);
                LOG.warn("WAF response body decompression failed (failMode={}): {}",
                        rt.cfg.failMode().id(), decoded.error());
                logResponseDecodeIssue(rt, ctx, decoded.error());
                if (rt.cfg.failMode() == WafFailMode.CLOSED) {
                    inc(cBlocked);
                    inc(cResponseBlocked);
                    response.prepareForErrorDispatch();
                    response.setHeader("Content-Encoding", null);
                    WafBlockResponse.write(response, rt.cfg, ctx.requestId(), "blocked");
                    // R8-CROSS-01：边界 block 后封口，后续应用 write/flush 不得追加到 403 / 重开流式。
                    response.sealAfterWafBlock();
                    return true;
                }
            }
            body = new byte[0];
        } else {
            if (decoded.truncated()) {
                LOG.debug("WAF response body decompressed beyond {} bytes; scanning truncated prefix only", bodyCap);
            }
            body = decoded.body();
            bodyDecoded = decoded.decoded();
            if (bodyDecoded) {
                removeHeaderIgnoreCase(rh, "Content-Encoding");
                removeHeaderIgnoreCase(rh, "Content-Length");
            }
        }
        // 性能：仅文本类响应体送响应规则；二进制（图片/JS/CSS/字体等）仍跑 phase 3 头规则，但不扫 body
        if (!isTextual(ct, body)) {
            body = new byte[0];
        }
        ctx.attachResponse(response.getStatus(), rh, body, ct, rc.maxInspectBodyBytes);
        boolean blockMode = rt.effectiveMode == WafMode.BLOCK;
        List<WafMatch> matches = new ArrayList<>();
        boolean blocked = false;
        int respScore = 0;

        if (rc.crs && rt.engine != null) {
            WafVerdict v = rt.engine.evaluateResponse(ctx);
            if (v.matched()) {
                matches.addAll(v.matches());
                blocked |= v.blocked();
                respScore = v.score();
            }
        }
        if (rc.phishing) {
            String text = ctx.responseBodyText();
            if (isHtml(ct, text)) {
                String host = requestHost(ctx);
                List<PhishingDetector.Finding> fs = PhishingDetector.inspect(text, host, rc.phishingAllowedDomains);
                for (PhishingDetector.Finding f : fs) {
                    matches.add(new WafMatch(f.ruleId(), f.message(), "WARNING",
                            List.of("OWC-WAF", "OWC-WAF/PHISHING"), 4, f.matchedVar(), false, "PHISHING"));
                }
                if (!fs.isEmpty()) {
                    blocked = true; // 钓鱼响应（外域表单/跳转）在 block 模式直接替换为 403
                }
            }
        }
        if (matches.isEmpty()) {
            return false;
        }
        inc(cDetected);
        boolean block = blockMode && blocked;
        if (block) {
            inc(cBlocked);
            inc(cResponseBlocked);
        }
        String action = block ? "blocked" : "detected";
        logMatches(rt, ctx, new WafVerdict(matches, respScore, blocked, false), action);
        if (block) {
            String rid = ctx.requestId();
            response.prepareForErrorDispatch();
            if (bodyDecoded) {
                // 拦截页是明文 HTML：不能再保留压缩编码头（否则客户端按 gzip/deflate 解码 403 页失败）。
                response.setHeader("Content-Encoding", null);
            }
            WafBlockResponse.write(response, rt.cfg, rid, "blocked");
            // R8-CROSS-01：block 后封口（边界路径下应用可能继续写；正常整包路径此时应用已返回，无副作用）。
            response.sealAfterWafBlock();
            return true;
        }
        // 2026-12-26 R6 F3/L2：detect 标记头对「committed 但尚未真正发出头」的响应也要生效
        // （h1 flush/静态、sendfile、WAF 有界缓冲前缀扫描）；h2 已开始流式（头已发）则忽略。
        if (rt.cfg.addHeader()) {
            response.setWafResponseHeader(WafBlockResponse.HEADER_WAF, "detected");
        }
        response.setWafResponseHeader(WafBlockResponse.HEADER_REQUEST_ID, ctx.requestId());
        return false;
    }

    /**
     * 读取 sendfile 文件体的有界前缀供响应侧 WAF 扫描（2026-12-26 第五轮）。
     *
     * <p>仅文本类 Content-Type（{@link #textualContentType}；Content-Type 缺省时读前缀交 isTextual 嗅探）；
     * 最多 {@code cap} 字节（与内存响应体同口径 `maxInspectBodyBytes`）；短文件读实际长度。读取失败 →
     * WARN + 空（不阻断/不改写响应）。不修改文件、不缓存；命中 block 时 {@code WafBlockResponse.write}
     * 会清除 fileBody 并写出 403 明文（零拷贝不生效，属预期）。</p>
     */
    private static byte[] readSendfileBodyPrefix(ResponseImpl response, int cap, String contentType) {
        Path path = response.fileBodyPath();
        long length = response.fileBodyLength();
        long offset = response.fileBodyOffset();
        if (path == null || length <= 0 || offset < 0
                || (contentType != null && !textualContentType(contentType))) {
            return new byte[0];
        }
        int n = (int) Math.min(length, cap);
        byte[] buf = new byte[n];
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
            ByteBuffer bb = ByteBuffer.wrap(buf);
            long pos = offset;
            while (bb.hasRemaining()) {
                int read = ch.read(bb, pos);
                if (read < 0) {
                    break;
                }
                pos += read;
            }
            return bb.position() == n ? buf : java.util.Arrays.copyOf(buf, bb.position());
        } catch (IOException e) {
            LOG.warn("WAF sendfile response body prefix read failed ({}): {}", path, e.toString());
            return new byte[0];
        }
    }

    /** 文本类 Content-Type 判定（与 {@link #isTextual(String, byte[])} 的 Content-Type 分支一致）。 */
    private static boolean textualContentType(String contentType) {
        String l = contentType.toLowerCase(Locale.ROOT);
        return l.contains("text/") || l.contains("html") || l.contains("xml") || l.contains("json")
                || l.contains("javascript") || l.contains("x-www-form-urlencoded")
                || l.contains("ecmascript") || l.contains("graphql");
    }

    private void applyCsp(Runtime rt, ResponseImpl response) {
        WafFeatureConfig.Response rc = rt.feats.response;
        String header = rc.cspReportOnly ? "Content-Security-Policy-Report-Only" : "Content-Security-Policy";
        if (response.containsHeader(header) || response.containsHeader("Content-Security-Policy")) {
            return;
        }
        response.setHeader(header, rc.cspPolicy);
    }

    /** 聚合某个响应头的全部值（大小写不敏感；多值以 ", " 连接；不存在 → null）。 */
    private static String headerValue(Map<String, List<String>> headers, String name) {
        StringBuilder sb = null;
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (!e.getKey().equalsIgnoreCase(name)) {
                continue;
            }
            for (String v : e.getValue()) {
                if (sb == null) {
                    sb = new StringBuilder();
                } else {
                    sb.append(", ");
                }
                sb.append(v == null ? "" : v);
            }
        }
        return sb == null ? null : sb.toString();
    }

    private static void removeHeaderIgnoreCase(Map<String, List<String>> headers, String name) {
        headers.keySet().removeIf(k -> k.equalsIgnoreCase(name));
    }

    /** 响应体未扫描事件（非法 gzip / 不支持的压缩编码）：不崩溃、可审计；action=error（waf.log 既有 error 语义）。 */
    private void logResponseDecodeIssue(Runtime rt, WafRequestContext ctx, String detail) {
        Map<String, Object> e = baseEvent(rt, ctx, "error");
        e.put("ruleId", 0);
        e.put("ruleFamily", "RESPONSE-DECODE");
        e.put("severity", "WARNING");
        e.put("msg", "WAF response body not scanned: " + abbreviate(detail, 200));
        e.put("phase", 4);
        e.put("matchedVar", "RESPONSE_BODY");
        eventLogger.log(e);
    }

    /** 文本类响应体（值得做响应体规则扫描）；二进制跳过 body 扫描。 */
    private static boolean isTextual(String contentType, byte[] body) {
        if (body == null || body.length == 0) {
            return false;
        }
        if (contentType != null) {
            return textualContentType(contentType);
        }
        // 无 Content-Type：嗅探前若干字节是否多为可打印文本
        int n = Math.min(body.length, 512);
        int printable = 0;
        for (int i = 0; i < n; i++) {
            int b = body[i] & 0xff;
            if (b == 9 || b == 10 || b == 13 || (b >= 32 && b < 127) || b >= 0x80) {
                printable++;
            }
        }
        return printable * 10 >= n * 8;
    }

    private static boolean isHtml(String contentType, String body) {
        if (contentType != null) {
            String l = contentType.toLowerCase(Locale.ROOT);
            if (l.contains("text/html") || l.contains("application/xhtml")) {
                return true;
            }
            if (l.contains("text/plain") || l.contains("application/json") || l.contains("javascript")) {
                return false;
            }
        }
        if (body == null) {
            return false;
        }
        String h = body.length() > 4096 ? body.substring(0, 4096) : body;
        String l = h.toLowerCase(Locale.ROOT);
        return l.contains("<html") || l.contains("<form") || l.contains("<body");
    }

    private static String requestHost(WafRequestContext ctx) {
        String h = ctx.firstHeader("host");
        if (h == null) {
            return ctx.serverName();
        }
        String v = h.trim().toLowerCase(Locale.ROOT);
        if (v.startsWith("[")) {
            int end = v.indexOf(']');
            return end > 0 ? v.substring(0, end + 1) : v;
        }
        int colon = v.indexOf(':');
        return colon >= 0 ? v.substring(0, colon) : v;
    }

    // ------------------------------------------------------------------ 失败语义

    private boolean fail(Runtime rt, WafRequestContext ctx, ResponseImpl response, Throwable t) {
        inc(cErrors);
        LOG.warn("WAF evaluation error (failMode={}): {}", rt.cfg.failMode().id(), t.toString());
        Map<String, Object> e = baseEvent(rt, ctx, "error");
        e.put("ruleId", 0);
        e.put("ruleFamily", "error");
        e.put("severity", "ERROR");
        e.put("msg", "WAF engine error: " + abbreviate(t.toString(), 200));
        eventLogger.log(e);
        if (rt.cfg.failMode() == WafFailMode.CLOSED) {
            String rid = ctx == null ? "" : ctx.requestId();
            WafBlockResponse.write(response, rt.cfg, rid, "fail-closed");
            return true;
        }
        return false;
    }

    private void logMatches(Runtime rt, WafRequestContext ctx, WafVerdict verdict, String action) {
        List<WafMatch> matches = verdict.matches();
        int max = Math.min(20, matches.size());
        for (int i = 0; i < max; i++) {
            WafMatch m = matches.get(i);
            Map<String, Object> e = baseEvent(rt, ctx, action);
            e.put("ruleId", m.ruleId());
            String fam;
            if (m.ruleId() >= 991000) {
                fam = m.family() == null || m.family().isBlank() ? "GUARD" : m.family();
            } else if (m.ruleId() >= 980000) {
                fam = "OWC";
            } else {
                fam = String.valueOf(m.ruleId() / 1000);
            }
            e.put("ruleFamily", fam);
            e.put("severity", m.severity());
            e.put("msg", m.msg());
            e.put("score", verdict.score());
            e.put("phase", m.phase());
            e.put("matchedVar", m.matchedVar() == null ? "" : m.matchedVar());
            e.put("directDeny", m.directDeny());
            eventLogger.log(e);
        }
    }

    private Map<String, Object> baseEvent(Runtime rt, WafRequestContext ctx, String action) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("requestId", ctx == null ? "" : ctx.requestId());
        e.put("clientIp", ctx == null ? "" : ctx.remoteAddr());
        e.put("method", ctx == null ? "" : ctx.method());
        e.put("path", ctx == null ? "" : ctx.path());
        e.put("context", ctx == null ? "" : ctx.contextPath());
        e.put("action", action);
        e.put("mode", rt.effectiveMode.id());
        e.put("ruleVersion", rt.ruleSet == null ? "" : rt.ruleSet.version());
        e.put("engine", "owc-waf/" + Version.VERSION);
        if (ctx != null) {
            if (rt.cfg.logIncludeQuery() && !ctx.query().isEmpty()) {
                e.put("query", ctx.query());
            }
            if (rt.cfg.logIncludeBodyBytes() > 0 && ctx.body().length > 0) {
                int n = Math.min(ctx.body().length, rt.cfg.logIncludeBodyBytes());
                String preview = new String(ctx.body(), 0, n, StandardCharsets.UTF_8);
                e.put("bodyPreview", preview);
            }
        }
        return e;
    }

    private static void inc(Counter c) {
        if (c != null) {
            c.increment();
        }
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    // ------------------------------------------------------------------ 控制面

    /** 运行期开/关（持久化 state.json；独立于 server.json 的默认值）。 */
    public Map<String, Object> setEnabled(boolean enabled) throws java.io.IOException {
        synchronized (controlLock) {
            WafStateStore.State cur = state;
            WafMode mode = cur.mode() != null ? cur.mode() : config.mode();
            if (enabled && mode == WafMode.OFF) {
                mode = WafMode.DETECT;
            }
            // R9-D5-02：先构建候选 runtime（含规则集加载校验）→ 再持久化 state → 再替换 runtime；
            // 任一失败恢复旧 state/旧 runtime（last-known-good）。
            WafStateStore.State next = new WafStateStore.State(enabled, mode, cur.ruleset());
            Runtime nr = buildCandidateOrThrow(next);
            try {
                WafStateStore.save(config.stateFile(), next);
            } catch (java.io.IOException e) {
                state = cur;
                throw e;
            }
            state = next;
            runtime = nr;
            syncValve();
            warmUp(nr);
            return status();
        }
    }

    /** 运行期切模式（非 off 隐含启用；持久化）。 */
    public Map<String, Object> setMode(WafMode mode) throws java.io.IOException {
        synchronized (controlLock) {
            if (mode == null) {
                throw new IllegalArgumentException("mode required");
            }
            WafStateStore.State cur = state;
            WafStateStore.State next = mode == WafMode.OFF
                    ? new WafStateStore.State(cur.enabled(), WafMode.OFF, cur.ruleset())
                    : new WafStateStore.State(true, mode, cur.ruleset());
            Runtime nr = buildCandidateOrThrow(next);
            try {
                WafStateStore.save(config.stateFile(), next);
            } catch (java.io.IOException e) {
                state = cur;
                throw e;
            }
            state = next;
            runtime = nr;
            syncValve();
            warmUp(nr);
            return status();
        }
    }

    /** 删除运行态持久覆盖 → 回到 server.json 默认。 */
    public Map<String, Object> resetState() throws java.io.IOException {
        synchronized (controlLock) {
            WafStateStore.State cur = state;
            Runtime oldRt = runtime;
            Runtime nr = buildCandidateOrThrow(WafStateStore.State.EMPTY);
            WafStateStore.clear(config.stateFile());
            state = WafStateStore.State.EMPTY;
            runtime = nr;
            syncValve();
            warmUp(nr);
            return status();
        }
    }

    /** 热加载 rulesDir（规则/exclusions）；失败保留旧运行时。 */
    public ReloadResult reload() {
        synchronized (controlLock) {
            long at = System.currentTimeMillis();
            try {
                WafStateStore.State st0 = WafStateStore.load(config.stateFile());
                String rsName = st0.ruleset() != null && !st0.ruleset().isBlank() ? st0.ruleset() : config.ruleset();
                WafConfig effCfg = config.withRuleset(rsName);
                WafRuleSet rs = WafRuleSetLoader.load(effCfg);
                // R9-D5-02：空/被清空规则集（included=0）或不可加载规则集不得替换运行时；保留 last-known-good。
                if (rs.includedCount() < 1) {
                    throw new java.io.IOException("规则集无可用规则（included=0，保留旧版）: " + rsName);
                }
                WafExclusions ex = WafExclusions.load(config.exclusionsFile(), config.defaultExclusions());
                WafEngine engine = new WafEngine(rs, ex, config.paranoiaLevel(), config.anomalyThreshold(),
                        config.scanBudgetMs(), config.maxInspectValueChars(),
                        config.features().response.scanBudgetMs, config.ruleSoftTimeoutMs(), config.crs());
                WafStateStore.State st = WafStateStore.load(config.stateFile());
                boolean enabled = st.enabled() != null ? st.enabled() : config.enabled();
                WafMode mode = st.mode() != null ? st.mode() : config.mode();
                WafFeatureConfig f = config.features();
                LoginProtector lp = f.login.enabled ? new LoginProtector(f.login) : null;
                UploadInspector up = f.upload.enabled ? new UploadInspector(f.upload) : null;
                WafBlocklist bl = f.blocklist.enabled ? WafBlocklist.load(f.blocklist.file) : null;
                AutoBan ab = f.autoban.enabled ? new AutoBan(f.autoban) : null;
                boolean requestActive = enabled && mode != WafMode.OFF;
                boolean responseActive = f.response.enabled;
                boolean cspActive = f.response.cspEnabled;
                boolean active = requestActive || responseActive || cspActive;
                runtime = new Runtime(config, f, rs, ex, engine, lp, up, bl, ab, requestActive, responseActive,
                        cspActive, active, mode, at, null);
                state = st;
                syncValve();
                warmUp(runtime);
                lastReload = new ReloadResult(true, "reloaded " + rs.name() + " " + rs.version(),
                        rs.includedCount(), rs.skippedCount(), at);
                return lastReload;
            } catch (Exception e) {
                lastReload = new ReloadResult(false, "reload failed: " + e.getMessage(), 0, 0, at);
                return lastReload;
            }
        }
    }

    public ReloadResult lastReload() {
        return lastReload;
    }

    // ------------------------------------------------------------------ 状态视图

    public Map<String, Object> status() {
        Runtime rt = runtime;
        WafStateStore.State st = state;
        boolean configuredEnabled = config.enabled();
        boolean effectiveEnabled = st.enabled() != null ? st.enabled() : configuredEnabled;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", effectiveEnabled);
        m.put("mode", rt == null ? config.mode().id() : rt.effectiveMode.id());
        m.put("active", rt != null && rt.active);
        m.put("requestActive", rt != null && rt.requestActive);
        m.put("responseActive", rt != null && rt.responseActive);
        m.put("cspActive", rt != null && rt.cspActive);
        m.put("paranoiaLevel", config.paranoiaLevel());
        m.put("anomalyThreshold", config.anomalyThreshold());
        m.put("failMode", config.failMode().id());
        m.put("engine", "owc-waf/" + Version.VERSION);
        Map<String, Object> cf = new LinkedHashMap<>();
        cf.put("enabled", configuredEnabled);
        cf.put("mode", config.mode().id());
        cf.put("rulesDir", String.valueOf(config.rulesDir()));
        cf.put("ruleset", config.ruleset());
        cf.put("blockStatus", config.blockStatus());
        cf.put("maxInspectBodyBytes", config.maxInspectBodyBytes());
        cf.put("maxArgs", config.maxArgs());
        cf.put("scanBudgetMs", config.scanBudgetMs());
        cf.put("maxInspectValueChars", config.maxInspectValueChars());
        cf.put("ruleSoftTimeoutMs", config.ruleSoftTimeoutMs());
        cf.put("responseScanBudgetMs", config.features().response.scanBudgetMs);
        cf.put("logEnabled", config.logEnabled());
        cf.put("logFile", String.valueOf(config.logFile()));
        cf.put("logMaxBytes", config.logMaxBytes());
        cf.put("logKeepFiles", config.logKeepFiles());
        m.put("configured", cf);
        // CRS 运行时 TX 默认（§18.10）：参数限额（920360/920370/920380 门控）、UTF-8 校验（920250 门控）、
        // XML 属性检查；activeTxGatedRules 列出当前配置下默认生效的 TX 门控规则 id。
        m.put("crs", config.crs().toMap());
        Map<String, Object> logStatus = new LinkedHashMap<>();
        logStatus.put("file", String.valueOf(config.logFile()));
        logStatus.put("enabled", config.logEnabled());
        logStatus.put("maxBytes", config.logMaxBytes());
        logStatus.put("keepFiles", config.logKeepFiles());
        logStatus.put("rotations", eventLogger.rotationCount());
        m.put("log", logStatus);
        m.put("stateFile", String.valueOf(config.stateFile()));
        m.put("stateOverride", Map.of("enabled", st.enabled() == null ? "" : String.valueOf(st.enabled()),
                "mode", st.mode() == null ? "" : st.mode().id()));
        m.put("ruleset", rulesetMap(rt));
        WafExclusions ex = rt == null ? null : rt.exclusions;
        Map<String, Object> exm = new LinkedHashMap<>();
        exm.put("rules", ex == null ? 0 : ex.ruleCount());
        exm.put("allow", ex == null ? 0 : ex.allowCount());
        // 内置默认 allow（管理台 API）：不计入上面的 allow（exclusions.json 配置条目计数）。
        exm.put("builtinAllow", ex != null ? ex.builtinAllow()
                : (config.defaultExclusions() ? WafExclusions.DEFAULT_ALLOWED_PATHS : List.of()));
        exm.put("defaultExclusions", config.defaultExclusions());
        exm.put("warnings", ex == null ? List.of() : ex.warnings());
        exm.put("defaultExcluded", ex == null ? List.of() : ex.builtinExcluded());
        m.put("exclusions", exm);
        m.put("stats", statsMap());
        m.put("lastReload", lastReload == null ? null : lastReload.toMap());
        m.put("features", featuresMap(rt));
        RuleUpdater ru = updater;
        m.put("update", ru == null ? defaultUpdateStatus(rt) : ru.status());
        m.put("valveAttached", valveAttached);
        m.put("createdAtMs", createdAtMs);
        m.put("startedAtMs", startedAtMs);
        return m;
    }

    private Map<String, Object> defaultUpdateStatus(Runtime rt) {
        Map<String, Object> u = new LinkedHashMap<>();
        WafFeatureConfig.Update uc = config.features().update;
        u.put("implemented", true);
        u.put("enabled", uc.enabled);
        u.put("channel", uc.channel);
        u.put("feed", uc.feed);
        u.put("feedUrl", uc.feedUrl);
        u.put("autoApply", uc.autoApply);
        u.put("verify", uc.verify);
        u.put("intervalHours", uc.intervalHours);
        u.put("lastCheck", null);
        u.put("lastSuccess", null);
        u.put("lastError", null);
        u.put("availableVersion", null);
        u.put("activeRuleset", rt == null || rt.ruleSet == null ? "" : rt.ruleSet.version());
        u.put("note", "updater 未启动（WafManager.startUpdater 未调用）");
        return u;
    }

    private Map<String, Object> featuresMap(Runtime rt) {
        Map<String, Object> f = new LinkedHashMap<>();
        WafFeatureConfig feats = config.features();
        f.put("login", feats.login.enabled);
        f.put("upload", feats.upload.enabled);
        f.put("blocklist", feats.blocklist.enabled);
        f.put("autoban", feats.autoban.enabled);
        f.put("response", feats.response.enabled);
        f.put("csp", feats.response.cspEnabled);
        if (rt != null) {
            f.put("loginState", rt.loginProtector == null ? null : rt.loginProtector.snapshot());
            f.put("autobanState", rt.autoBan == null ? null : rt.autoBan.snapshot());
            if (rt.blocklist != null) {
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("size", rt.blocklist.size());
                b.put("ips", rt.blocklist.ipCount());
                b.put("domains", rt.blocklist.domainCount());
                b.put("userAgents", rt.blocklist.uaCount());
                b.put("paths", rt.blocklist.pathCount());
                b.put("hashes", rt.blocklist.hashCount());
                b.put("source", rt.blocklist.source());
                b.put("updatedAt", rt.blocklist.updatedAt());
                b.put("warnings", rt.blocklist.warnings());
                f.put("blocklistState", b);
            }
            f.put("uploadState", Map.of("enabled", feats.upload.enabled, "paths", feats.upload.paths,
                    "blockExtensions", feats.upload.blockExtensions.size()));
        }
        return f;
    }

    private Map<String, Object> statsMap() {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("requests", cRequests == null ? 0 : cRequests.get());
        s.put("detected", cDetected == null ? 0 : cDetected.get());
        s.put("blocked", cBlocked == null ? 0 : cBlocked.get());
        s.put("errors", cErrors == null ? 0 : cErrors.get());
        s.put("loginBlocked", cLoginBlocked == null ? 0 : cLoginBlocked.get());
        s.put("uploadBlocked", cUploadBlocked == null ? 0 : cUploadBlocked.get());
        s.put("threatBlocked", cThreatBlocked == null ? 0 : cThreatBlocked.get());
        s.put("responseBlocked", cResponseBlocked == null ? 0 : cResponseBlocked.get());
        s.put("autobanBans", cAutobanBans == null ? 0 : cAutobanBans.get());
        s.put("argsTruncated", cArgsTruncated == null ? 0 : cArgsTruncated.get());
        return s;
    }

    private Map<String, Object> rulesetMap(Runtime rt) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (rt == null || rt.ruleSet == null) {
            m.put("loaded", false);
            m.put("error", rt == null ? "" : rt.loadError);
            return m;
        }
        WafRuleSet rs = rt.ruleSet;
        m.put("loaded", true);
        m.put("name", rs.name());
        m.put("version", rs.version());
        m.put("source", rs.source());
        m.put("sourceSha256", rs.sourceSha256());
        m.put("engineMin", rs.engineMin());
        m.put("license", rs.license());
        m.put("builtin", rs.builtin());
        m.put("files", rs.files());
        m.put("included", rs.includedCount());
        m.put("skipped", rs.skippedCount());
        m.put("skippedByReason", rs.skippedByReason());
        m.put("markers", rs.markerCount());
        m.put("warnings", rs.warnings());
        m.put("loadedAtMs", rs.loadedAtMs());
        m.put("trippedRules", rt.engine == null ? List.of() : rt.engine.trippedRuleIds());
        m.put("costlyRules", rt.engine == null ? List.of() : rt.engine.costlyRuleIds());
        m.put("softTimeouts", rt.engine == null ? 0 : rt.engine.softTimeoutCount());
        return m;
    }

    /** 规则摘要/明细（{@code ?detail=1}）。 */
    public Map<String, Object> rules(boolean detail) {
        Runtime rt = runtime;
        Map<String, Object> m = new LinkedHashMap<>();
        if (rt == null || rt.ruleSet == null) {
            m.put("loaded", false);
            m.put("error", rt == null ? "" : rt.loadError);
            return m;
        }
        WafRuleSet rs = rt.ruleSet;
        m.put("name", rs.name());
        m.put("version", rs.version());
        m.put("included", rs.includedCount());
        m.put("skipped", rs.skippedCount());
        m.put("skippedByReason", rs.skippedByReason());
        if (detail) {
            List<Map<String, Object>> list = new ArrayList<>();
            for (WafRule r : rs.rules()) {
                if (r.isMarker()) {
                    continue;
                }
                Map<String, Object> rm = new LinkedHashMap<>();
                rm.put("id", r.id);
                rm.put("phase", r.phase);
                rm.put("severity", r.severity);
                rm.put("msg", r.msg);
                rm.put("operator", r.operator);
                rm.put("family", r.family());
                rm.put("tags", r.tags);
                list.add(rm);
            }
            m.put("rules", list);
            List<Map<String, Object>> sk = new ArrayList<>();
            for (SecRuleParser.Skipped s : rs.skipped()) {
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("id", s.id());
                sm.put("file", s.file());
                sm.put("reason", s.reason());
                sk.add(sm);
            }
            m.put("skippedDetail", sk);
        }
        return m;
    }

    // ------------------------------------------------------------------ RuleUpdater 接线（P2）

    /** 启动规则自动更新调度器（OwcServer 在 start 后调用；waf.update.enabled=false 时无操作）。 */
    public void startUpdater(Scheduler scheduler) {
        if (!config.features().update.enabled || scheduler == null) {
            return;
        }
        synchronized (controlLock) {
            RuleUpdater ru = new RuleUpdater(this, config, scheduler);
            this.updater = ru;
            ru.start();
            LOG.info("WAF rule updater scheduled (channel={}, feed={}, interval={}h)",
                    config.features().update.channel, config.features().update.feed,
                    config.features().update.intervalHours);
        }
    }

    public RuleUpdater updater() {
        return updater;
    }

    /** 更新成功后切换生效规则集（state.ruleset 覆盖 + 重建运行时）。 */
    public Map<String, Object> activateRuleset(String rulesetName) throws java.io.IOException {
        synchronized (controlLock) {
            // R9-WAF-03：先校验规则集名/编译/included>0，再提交 state 与 runtime；失败保留旧运行时与旧 state。
            if (rulesetName == null || rulesetName.isBlank() || rulesetName.equals(".")
                    || rulesetName.equals("..") || rulesetName.contains("..")) {
                throw new java.io.IOException("非法规则集名: " + rulesetName);
            }
            WafRuleSet candidateRs;
            try {
                candidateRs = WafRuleSetLoader.load(config.withRuleset(rulesetName));
            } catch (Exception e) {
                throw new java.io.IOException("规则集加载失败（保留旧版）: " + e.getMessage(), e);
            }
            if (candidateRs.includedCount() < 1) {
                throw new java.io.IOException("规则集无可用规则（included=0，保留旧版）: " + rulesetName);
            }
            WafStateStore.State cur = state;
            WafStateStore.State next = new WafStateStore.State(cur.enabled(), cur.mode(), rulesetName);
            state = next;
            Runtime nextRt = buildRuntime();
            if (nextRt == null || nextRt.ruleSet == null || nextRt.engine == null) {
                state = cur;
                throw new java.io.IOException("规则集构建失败（保留旧版）: "
                        + (nextRt == null || nextRt.loadError == null ? "unknown" : nextRt.loadError));
            }
            try {
                WafStateStore.save(config.stateFile(), next);
            } catch (java.io.IOException e) {
                state = cur;
                throw e;
            }
            runtime = nextRt;
            syncValve();
            warmUp(nextRt);
            return status();
        }
    }

    /** 回滚：切到上一规则集（state.ruleset）。也用于 reset。 */
    public void setStateRulesetQuiet(String rulesetName) throws java.io.IOException {
        // R9-D5-02：与 activateRuleset 同源校验（加载成功且 included≥1 才提交 state/runtime；失败保留旧版）。
        activateRuleset(rulesetName);
    }

    // ------------------------------------------------------------------ 预热/关闭

    /**
     * 启动/重载/切换后的 JIT 暖机（仅 active 时；跑若干合成请求）。
     */
    private void warmUp(Runtime rt) {
        if (rt == null || rt.engine == null) {
            return;
        }
        try {
            long t0 = System.nanoTime();
            if (rt.requestActive) {
                java.util.Map<String, List<String>> h = new java.util.LinkedHashMap<>();
                h.put("Host", List.of("localhost"));
                h.put("Content-Type", List.of("application/x-www-form-urlencoded"));
                WafRequestContext[] corpus = {
                        WafRequestContext.forTest("GET", "/search", "q=hello+world&page=2", null, h, "127.0.0.1"),
                        WafRequestContext.forTest("POST", "/login", null,
                                "account=001&password=Abc%40123456&checkDigit=1234", h, "127.0.0.1"),
                        WafRequestContext.forTest("GET", "/search", "id=1%27%20OR%20%271%27%3D%271", null, h, "127.0.0.1"),
                        WafRequestContext.forTest("GET", "/greet", "q=%3Cscript%3Ealert(1)%3C/script%3E", null, h, "127.0.0.1")
                };
                for (int i = 0; i < 8; i++) {
                    for (WafRequestContext c : corpus) {
                        rt.engine.evaluate(c);
                    }
                }
                // 大表单暖机：让 941140/941170 等长值二次回溯规则在启动期被标记为「慢规则」并启用软时间片，
                // 同时预热大参数路径的 JIT（否则首个大表单请求会慢一个数量级）。
                WafRequestContext big = WafRequestContext.forTest("POST", "/business/form!save.action",
                        "ck=6FKQOLDJI2OIN2U4CL7UIRYJJ7XRRTKP", warmBigBody(), h, "127.0.0.1");
                for (int i = 0; i < 3; i++) {
                    rt.engine.evaluate(big);
                }
            }
            if (rt.responseActive && rt.feats.response.crs) {
                WafRequestContext rc = WafRequestContext.forTest("GET", "/business/homePage!to_homePage.action",
                        "fromMenu=true", null,
                        java.util.Map.of("Host", List.of("localhost")), "127.0.0.1");
                byte[] body = warmHtml().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                rc.attachResponse(200, java.util.Map.of("Content-Type", List.of("text/html;charset=UTF-8")),
                        body, "text/html;charset=UTF-8", rt.feats.response.maxInspectBodyBytes);
                for (int i = 0; i < 2; i++) {
                    rt.engine.evaluateResponse(rc);
                }
            }
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            LOG.debug("WAF warm-up done in {} ms", ms);
        } catch (Throwable t) {
            LOG.debug("WAF warm-up skipped: {}", t.toString());
        }
    }

    /** warm-up 大表单（40 参数 × 200 字符 ≈ 8KB，典型业务表单规模）。 */
    private static String warmBigBody() {
        StringBuilder sb = new StringBuilder(9000);
        for (int i = 0; i < 40; i++) {
            if (i > 0) {
                sb.append('&');
            }
            sb.append("field").append(i).append('=');
            sb.append("x".repeat(188)).append(i);
        }
        return sb.toString();
    }

    /** warm-up 响应 HTML（≈30KB 良性页面）。 */
    private static String warmHtml() {
        StringBuilder sb = new StringBuilder(32_000);
        sb.append("<html><head><title>warmup</title></head><body><div class=\"main\">");
        while (sb.length() < 28_000) {
            sb.append("<div class=\"row\"><span>项目名称：科研项目数据</span><a href=\"/business/detail?id=123\">查看详情</a></div>");
        }
        return sb.append("</div></body></html>").toString();
    }

    public void close() {
        RuleUpdater ru = updater;
        if (ru != null) {
            ru.stop();
        }
        eventLogger.close();
    }
}
