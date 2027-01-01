package com.openweb.owc.security;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import com.openweb.owc.core.config.ConfigException;
import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.core.config.StartupConfigValidator;

/**
 * 安全配置检查清单（docs/security/security-checklist.md）的唯一实现。
 *
 * <p>{@code owc check} 与启动前校验共用；ERROR 未通过 → 拒绝启动/非零退出，WARN 未通过 → 告警。</p>
 */
public final class SecurityChecklist {

    private SecurityChecklist() {
    }

    /**
     * 评估配置。
     *
     * @param root    配置根（缺失键使用设计默认值）
     * @param baseDir 运行基目录（用于 mgmt-users / keystore / conf 权限检查；可为 null 跳过文件类检查）
     */
    public static List<CheckResult> evaluate(ConfigNode root, Path baseDir) throws ConfigException {
        List<CheckResult> results = new ArrayList<>();
        ConfigNode management = root.child("management");
        ConfigNode limits = root.child("limits");
        ConfigNode server = root.child("server");
        ConfigNode session = root.child("session");
        List<ConfigNode> tlsNodes = tlsNodes(root);
        List<StartupConfigValidator.Violation> startupViolations = StartupConfigValidator.validate(root);

        // ============ 1. 管理面 ============
        String bind = management.text("bind", "127.0.0.1");
        boolean loopback = isLoopback(bind);
        boolean allowRemote = management.flag("allowRemote", false);
        // OWC-CONFIG2 P0（M-04 修正）：只认真实 management.tls.keyStore（非空）；删除不存在的 tls.enabled 伪键。
        String mgmtKeyStore = management.child("tls").text("keyStore", null);
        boolean mgmtTls = mgmtKeyStore != null && !mgmtKeyStore.isBlank();

        results.add(new CheckResult("M-01", "管理连接器绑定回环地址", Severity.ERROR,
                loopback || allowRemote,
                loopback ? "管理面绑定回环地址 " + bind
                        : (allowRemote ? "非回环绑定 " + bind + " 且已显式 allowRemote=true（需 TLS）"
                                : "管理面绑定非回环地址 " + bind + " 且未显式 allowRemote=true → 拒绝启动")));

        // OWC-CONFIG2 D1：仅接受 Bearer token（trim/忽略大小写）；none/off/其它值/类型错误均阻断。
        String authMode = "token";
        String authTypeError = null;
        try {
            authMode = management.text("auth", "token").trim();
        } catch (ConfigException e) {
            authMode = "<invalid>";
            authTypeError = e.getMessage();
        }
        boolean authEnabled = "token".equalsIgnoreCase(authMode);
        results.add(new CheckResult("M-02", "管理认证已启用（仅 Bearer token）", Severity.ERROR, authEnabled,
                authTypeError != null ? authTypeError
                        : (authEnabled ? "认证模式=token" : "management.auth=\"" + authMode
                                + "\" 不受支持；仅支持 token（不保留 none/off/匿名模式）→ 拒绝启动")));

        results.add(checkManagementUsersFile(management, baseDir));

        results.add(new CheckResult("M-04", "管理面 TLS（远程绑定场景）", Severity.WARN,
                loopback || mgmtTls,
                loopback ? "本机回环场景，管理面 TLS 可选"
                        : (mgmtTls ? "远程绑定且已配置管理面 TLS" : "远程绑定但未配置管理面 TLS → 拒绝启动")));

        boolean auditEnabled = management.flag("audit", true);
        results.add(new CheckResult("M-05", "审计日志已启用", Severity.ERROR, auditEnabled,
                auditEnabled ? "审计日志开启" : "审计日志被关闭 → 拒绝启动"));

        int rateLimit = management.number("rateLimitPerSec", 10);
        results.add(new CheckResult("M-06", "管理 API 限流已配置", Severity.WARN, rateLimit > 0,
                rateLimit > 0 ? "限流 " + rateLimit + " req/s" : "未配置管理 API 限流（rateLimitPerSec<=0）"));

        results.add(checkAdminConsoleExposure(root, baseDir));

        // ============ 2. TLS（HTTPS 连接器） ============
        results.addAll(evaluateTls(tlsNodes, baseDir));

        // ============ 3. HTTP 业务面 ============
        int maxRequestLineSize = limits.number("maxRequestLineSize", 8192);
        int maxHeaderSize = limits.number("maxHeaderSize", 16384);
        int maxHeaderCount = limits.number("maxHeaderCount", 100);
        long maxRequestBodySize = limits.longNumber("maxRequestBodySize", 10L * 1024 * 1024);
        boolean relaxed = maxRequestLineSize > 8192 || maxHeaderSize > 16384
                || maxHeaderCount > 100 || maxRequestBodySize > 10L * 1024 * 1024;
        results.add(new CheckResult("H-01", "请求限制参数未放宽默认值", Severity.WARN, !relaxed,
                relaxed ? "限制参数宽于默认值（需记录理由）：requestLine=" + maxRequestLineSize
                        + ", header=" + maxHeaderSize + ", headerCount=" + maxHeaderCount
                        + ", body=" + maxRequestBodySize
                        : "请求限制为默认安全值"));

        int headerTimeout = limits.number("headerTimeoutMs", 20000);
        int writeTimeout = limits.number("writeTimeoutMs", 60000);
        int connectionTimeout = limits.number("connectionTimeoutMs", 60000);
        boolean timeouts = headerTimeout > 0 && writeTimeout > 0 && connectionTimeout > 0;
        results.add(new CheckResult("H-02", "头/体读取超时已配置", Severity.ERROR, timeouts,
                timeouts ? "headerTimeoutMs=" + headerTimeout + ", writeTimeoutMs=" + writeTimeout
                        : "存在 0/负超时配置 → 拒绝启动"));

        int maxConnections = limits.number("maxConnections", 8192);
        int acceptCount = limits.number("acceptCount", 100);
        int maxThreads = limits.number("maxThreads", 128); // 2026-12-26 R6 F-m3：与 ConnectorConfig 默认一致
        int maxQueueSize = limits.number("maxQueueSize", 200); // 2026-12-26 R6 F-m3
        boolean finite = maxConnections > 0 && acceptCount > 0 && maxThreads > 0 && maxQueueSize > 0
                && maxConnections <= 1_000_000 && maxThreads <= 10_000;
        results.add(new CheckResult("H-03", "maxConnections/acceptCount/maxThreads 为有限值", Severity.ERROR, finite,
                finite ? "maxConnections=" + maxConnections + ", acceptCount=" + acceptCount
                        + ", maxThreads=" + maxThreads + ", maxQueueSize=" + maxQueueSize
                        : "存在无界/非有限值 → 拒绝启动"));

        // OWC-CONFIG2 D5：删除全局 server.directoryListing 键；目录列表仅由 DefaultServlet 的每应用
        // listings/上下文属性控制（默认关闭）。H-04 保留为恒定校验（不提供全局开启开关）。
        results.add(new CheckResult("H-04", "目录列表关闭", Severity.ERROR, true,
                "由 DefaultServlet 每应用 listings/上下文属性控制（默认关闭；全局不提供开启开关）"));

        boolean allowTrace = server.flag("allowTrace", false);
        results.add(new CheckResult("H-05", "TRACE/CONNECT 拒绝", Severity.WARN, !allowTrace,
                allowTrace ? "允许 TRACE/CONNECT（应拒绝）" : "TRACE/CONNECT 默认拒绝"));

        boolean showServerInfo = server.flag("showServerInfo", false);
        results.add(new CheckResult("H-06", "Server 头不含版本", Severity.WARN, !showServerInfo,
                showServerInfo ? "server.showServerInfo=true 披露版本信息" : "Server 头为 OWC（不含版本）"));

        // OWC-CONFIG2 D4：删除 server.securityHeaders 键；容器强制输出安全响应头（应用可自行覆盖/补充）。
        results.add(new CheckResult("H-07", "安全响应头默认输出", Severity.WARN, true,
                "容器强制输出 X-Content-Type-Options/X-Frame-Options/Referrer-Policy（不可关闭）"));

        // OWC-CONFIG2 D3：server.development / --debug = 诊断模式（DEBUG 日志；错误页仍脱敏，不接详细错误页），
        // 故 H-08 由 ERROR 降为 WARN（开发/诊断态不阻断 owc check/启动）。
        boolean development = server.flag("development", false);
        results.add(new CheckResult("H-08", "错误页脱敏（生产 profile）", Severity.WARN, !development,
                development ? "server.development=true（诊断模式：DEBUG 日志；错误页仍脱敏，不展示堆栈）"
                        : "错误页脱敏（不展示堆栈）"));

        // OWC-CONFIG2 P0：启动期约束与 OwcServer 共用 StartupConfigValidator（H-09/H-10/D-06/S-05/S-06）。
        results.add(new CheckResult("H-09", "启动期限制/停机范围", Severity.ERROR,
                violations(startupViolations, "limits.maxThreads", "limits.maxConnections",
                        "limits.maxRequestBodySize", "limits.maxHeaderSize", "limits.maxRequestLineSize",
                        "server.shutdownGracePeriodSec").isEmpty(),
                detailOr(startupViolations, "与启动校验一致（maxThreads/maxConnections≥1、maxRequestBodySize≥0、"
                        + "maxHeaderSize/maxRequestLineSize≥64、shutdownGracePeriodSec≥0）",
                        "limits.maxThreads", "limits.maxConnections", "limits.maxRequestBodySize",
                        "limits.maxHeaderSize", "limits.maxRequestLineSize", "server.shutdownGracePeriodSec")));
        results.add(new CheckResult("H-10", "服务标识与主机名一致", Severity.ERROR,
                violations(startupViolations, "server.name", "host.name", "engine.defaultHost").isEmpty(),
                detailOr(startupViolations, "server.name 1..128 无控制字符；host.name 与 engine.defaultHost 一致",
                        "server.name", "host.name", "engine.defaultHost")));

        // ============ 4. 会话 ============
        boolean httpOnly = session.flag("httpOnly", true);
        results.add(new CheckResult("S-01", "Cookie HttpOnly", Severity.ERROR, httpOnly,
                httpOnly ? "JSESSIONID HttpOnly=true" : "Cookie HttpOnly 被关闭 → 拒绝启动"));

        String sameSite = session.text("sameSite", "Lax");
        boolean sameSiteOk = !"None".equalsIgnoreCase(sameSite) || !tlsNodes.isEmpty();
        results.add(new CheckResult("S-02", "Cookie SameSite", Severity.WARN, sameSiteOk,
                sameSiteOk ? "SameSite=" + sameSite : "SameSite=None 但未启用 TLS → 拒绝启动"));

        int timeoutMin = session.number("timeoutMin", 30);
        results.add(new CheckResult("S-03", "会话超时有限值", Severity.ERROR, timeoutMin > 0,
                timeoutMin > 0 ? "session.timeoutMin=" + timeoutMin : "会话超时为 0/无界 → 拒绝启动"));

        // OWC-CONFIG2 D6：删除 session.idGenerator 键；固定使用 SecureRandom（不提供弱生成器开关）。
        results.add(new CheckResult("S-04", "会话 ID 生成器为安全随机源", Severity.ERROR, true,
                "固定 SecureRandom 16B → base64url（不可切换弱生成器）"));
        results.add(new CheckResult("S-05", "会话持久化", Severity.ERROR,
                violations(startupViolations, "session.persistence", "session.jdbc.url").isEmpty(),
                detailOr(startupViolations, "session.persistence ∈ memory|file|jdbc；jdbc 时 session.jdbc.url 已配置",
                        "session.persistence", "session.jdbc.url")));
        results.add(new CheckResult("S-06", "会话默认值", Severity.ERROR,
                violations(startupViolations, "session.timeoutMin", "session.cookieName", "session.sameSite",
                        "session.maxSessionsPerContext").isEmpty(),
                detailOr(startupViolations, "timeoutMin 1..1440、cookieName 合法、sameSite ∈ Lax|Strict|None、"
                        + "maxSessionsPerContext≥1",
                        "session.timeoutMin", "session.cookieName", "session.sameSite",
                        "session.maxSessionsPerContext")));

        // ============ 5. 部署与文件 ============
        results.add(checkConfDir(baseDir));
        results.add(new CheckResult("D-06", "host 扩展约束", Severity.ERROR,
                violations(startupViolations, "host.maxEntries", "host.maxExtractedBytes", "host.unpackWars",
                        "host.deployCheckIntervalSec").isEmpty(),
                detailOr(startupViolations, "host.maxEntries/maxExtractedBytes≥1、unpackWars 布尔、"
                        + "deployCheckIntervalSec 1..3600",
                        "host.maxEntries", "host.maxExtractedBytes", "host.unpackWars",
                        "host.deployCheckIntervalSec")));
        results.add(new CheckResult("D-02", "WAR 展开校验（zip 炸弹/穿越）", Severity.ERROR, true,
                "由代码强制：WarExtractor 校验路径穿越与解压上限"));
        results.add(new CheckResult("D-03", "web.xml 解析禁 DTD/外部实体", Severity.ERROR, true,
                "由代码强制：WebXmlParser 禁用 DTD 与外部实体"));
        results.add(new CheckResult("D-04", "发行包不含默认应用", Severity.ERROR, true,
                "由发行装配脚本强制：owc-distribution 不打包 examples"));
        results.add(new CheckResult("D-05", "WEB-INF/META-INF 访问保护", Severity.ERROR, true,
                "由默认 Servlet/资源保护实现（Phase 6）"));
        // ============ 4. WAF（Phase 10 P1，OWC-DESIGN-009；仅当配置了 waf.* 时检查） ============
        results.addAll(checkWaf(root, baseDir));
        return results;
    }

    /**
     * WAF 配置检查（W-01..W-10）。
     *
     * <p>为保持默认配置（无 waf 段）与 0.9.x 行为一致，**仅当 server.json 出现 waf.* 键时**才产出 W-* 项；
     * 未配置 WAF 时不产生告警（owc check 默认仍全绿）。</p>
     */
    private static List<CheckResult> checkWaf(ConfigNode root, Path baseDir) throws ConfigException {
        List<CheckResult> out = new ArrayList<>();
        if (!root.exists("waf.enabled") && !root.exists("waf.mode") && !root.exists("waf.rulesDir")) {
            return out;
        }
        ConfigNode waf = root.child("waf");
        boolean enabled = waf.flag("enabled", false);
        String mode = waf.text("mode", "detect");
        String failMode = waf.text("failMode", "open");
        boolean updateEnabled = waf.flag("update.enabled", false);
        out.add(new CheckResult("W-01", "WAF 已启用", Severity.WARN, enabled,
                enabled ? "waf.enabled=true"
                        : "waf.enabled=false → 生产建议启用 WAF（OWC-DESIGN-009；默认关闭以保持既有行为）"));
        out.add(new CheckResult("W-02", "WAF 处于 block 模式", Severity.WARN,
                enabled && "block".equalsIgnoreCase(mode),
                "waf.mode=" + mode + (enabled && "block".equalsIgnoreCase(mode) ? ""
                        : " → 建议先 detect 观测再切 block（部署前完成负样本回归）")));
        boolean rulesDirOk = baseDir == null;
        String rulesDetail = "未提供 baseDir，跳过规则目录检查";
        if (baseDir != null) {
            String rd = waf.text("rulesDir", "conf/waf");
            Path dir = baseDir.resolve(rd).normalize();
            rulesDirOk = !Files.exists(dir) || (Files.isDirectory(dir) && Files.isReadable(dir));
            rulesDetail = !Files.exists(dir)
                    ? "未找到 " + dir + " → 将使用内置 owc-crs 规则包（如需自定义/覆盖，创建该目录）"
                    : (rulesDirOk ? "规则目录 " + dir + " 存在且可读" : "规则目录不可读: " + dir);
        }
        out.add(new CheckResult("W-03", "WAF 规则目录可读/规则包可用", Severity.WARN, rulesDirOk, rulesDetail));
        String verifyMode = waf.text("update.verify", "sha256");
        String pubKey = waf.text("update.publicKey", "");
        boolean updateConfigOk = updateEnabled && verifyMode != null
                && verifyMode.toLowerCase(java.util.Locale.ROOT).contains("sha256")
                && (!verifyMode.toLowerCase(java.util.Locale.ROOT).contains("ed25519") || !pubKey.isBlank());
        out.add(new CheckResult("W-04", "WAF 规则自动更新/校验", Severity.WARN, updateConfigOk,
                updateConfigOk ? "waf.update.enabled=true（verify=" + verifyMode + "）"
                        : (updateEnabled ? "waf.update.enabled=true 但校验配置不完整（verify=" + verifyMode
                        + "，ed25519 需 publicKey）→ 补齐"
                        : "waf.update.enabled=false（未启用自动更新；可手工维护规则目录 + owc waf reload）")));
        out.add(new CheckResult("W-05", "WAF 失败语义 failMode=closed（可选）", Severity.WARN,
                "closed".equalsIgnoreCase(failMode),
                "waf.failMode=" + failMode + " → open 保可用性；高安全场景可设 closed（引擎错误时 403）"));
        boolean dirPermOk = true;
        String dirPermDetail = "未找到 WAF 规则目录（使用内置规则包），跳过权限检查";
        if (baseDir != null) {
            Path dir = baseDir.resolve(waf.text("rulesDir", "conf/waf")).normalize();
            if (Files.isDirectory(dir)) {
                Set<PosixFilePermission> perms = posixPerms(dir);
                if (perms == null) {
                    dirPermDetail = "文件系统不支持 POSIX 权限位，跳过";
                } else {
                    dirPermOk = !perms.contains(PosixFilePermission.GROUP_WRITE)
                            && !perms.contains(PosixFilePermission.OTHERS_WRITE);
                    dirPermDetail = dirPermOk ? "WAF 规则目录权限安全（组/其他不可写）"
                            : "WAF 规则目录组/其他用户可写 → 应 700/750（可能被篡改）";
                }
            }
        }
        out.add(new CheckResult("W-06", "WAF 规则目录权限", Severity.ERROR, dirPermOk, dirPermDetail));
        boolean loginProtection = waf.flag("login.enabled", false);
        int loginPaths = waf.children("login.paths").size();
        boolean loginOk = loginProtection && loginPaths > 0;
        out.add(new CheckResult("W-07", "WAF 登录撞库/暴力破解防护", Severity.WARN, loginOk,
                loginOk ? "waf.login.enabled=true（paths=" + loginPaths + "）"
                        : (loginProtection ? "waf.login.enabled=true 但未配置 waf.login.paths → 不生效"
                        : "waf.login.enabled=false → 未启用撞库/暴力破解防护（建议配置登录端点 + 阈值）")));
        boolean uploadProtection = waf.flag("upload.enabled", false);
        int uploadPaths = waf.children("upload.paths").size();
        boolean uploadOk = uploadProtection && uploadPaths > 0;
        out.add(new CheckResult("W-08", "WAF 上传/木马检测", Severity.WARN, uploadOk,
                uploadOk ? "waf.upload.enabled=true（paths=" + uploadPaths + "）"
                        : (uploadProtection ? "waf.upload.enabled=true 但未配置 waf.upload.paths → 不生效"
                        : "waf.upload.enabled=false → 未启用上传/木马检测（应用侧上传校验必需）")));
        boolean exclOk = true;
        String exclDetail = "未配置 exclusions（默认无排除）";
        if (baseDir != null) {
            Path ex = waf.text("exclusionsFile", null) == null
                    ? baseDir.resolve(waf.text("rulesDir", "conf/waf")).resolve("exclusions.json")
                    : baseDir.resolve(waf.text("exclusionsFile", null));
            if (Files.isRegularFile(ex)) {
                try {
                    long size = Files.size(ex);
                    exclOk = size <= 256 * 1024;
                    exclDetail = exclOk ? "exclusions.json 存在（" + size + "B）；请人工复核无过宽 allow"
                            : "exclusions.json 过大（" + size + "B）→ 可能含过宽排除，请复核";
                } catch (java.io.IOException e) {
                    exclDetail = "exclusions.json 读取失败: " + e.getMessage();
                }
            }
        }
        out.add(new CheckResult("W-09", "WAF 排除/白名单未过宽", Severity.WARN, exclOk, exclDetail));
        int bodyCap = waf.number("maxInspectBodyBytes", 131072);
        int budget = waf.number("scanBudgetMs", 50);
        int maxArgs = waf.number("maxArgs", 10000);
        int maxValue = waf.number("maxInspectValueChars", 1024);
        int soft = waf.number("ruleSoftTimeoutMs", 2);
        boolean capsOk = bodyCap >= 1024 && bodyCap <= 1024 * 1024 && budget >= 1 && budget <= 200
                && maxArgs >= 1 && maxArgs <= 10000
                && maxValue >= 64 && maxValue <= 1_048_576
                && soft >= 0 && soft <= 1000;
        out.add(new CheckResult("W-10", "WAF 检查上限合理（body/预算/参数数/单值/软时间片）", Severity.WARN, capsOk,
                "maxInspectBodyBytes=" + bodyCap + ", scanBudgetMs=" + budget + ", maxArgs=" + maxArgs
                        + ", maxInspectValueChars=" + maxValue + ", ruleSoftTimeoutMs=" + soft
                        + (capsOk ? "" : " → 超出建议范围（1KiB–1MiB / 1–200ms / 1–10000 / 64–1Mi–1M / 0–1000）")));
        // OWC-CONFIG2 P0：W-11 state.json 权限（与 W-06 目录权限互补；stateFile = <rulesDir>/state.json）。
        boolean stateOk = true;
        String stateDetail = "未创建 state.json（沿用 server.json 默认；waf reset 等价）";
        if (baseDir != null) {
            Path stateFile = baseDir.resolve(waf.text("rulesDir", "conf/waf")).resolve("state.json").normalize();
            if (Files.isRegularFile(stateFile)) {
                Set<PosixFilePermission> statePerms = posixPerms(stateFile);
                if (statePerms == null) {
                    stateDetail = "文件系统不支持 POSIX 权限位，跳过";
                } else {
                    stateOk = !hasGroupOrOther(statePerms);
                    stateDetail = stateOk ? "state.json 权限为属主独占 (600)"
                            : "state.json 组/其他用户可访问（应 600；可能被篡改控制面覆盖态）";
                }
            }
        }
        out.add(new CheckResult("W-11", "WAF 控制面状态文件权限", Severity.WARN, stateOk, stateDetail));
        return out;
    }

    private static List<StartupConfigValidator.Violation> violations(
            List<StartupConfigValidator.Violation> all, String... fields) {
        Set<String> wanted = Set.of(fields);
        List<StartupConfigValidator.Violation> out = new ArrayList<>();
        for (StartupConfigValidator.Violation v : all) {
            if (wanted.contains(v.field())) {
                out.add(v);
            }
        }
        return out;
    }

    private static String detailOr(List<StartupConfigValidator.Violation> all, String okDetail,
            String... fields) {
        List<StartupConfigValidator.Violation> mine = violations(all, fields);
        if (mine.isEmpty()) {
            return okDetail;
        }
        StringBuilder sb = new StringBuilder();
        for (StartupConfigValidator.Violation v : mine) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(v.message());
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------

    private static CheckResult checkManagementUsersFile(ConfigNode management, Path baseDir) throws ConfigException {
        if (baseDir == null) {
            return new CheckResult("M-03", "mgmt-users 文件权限", Severity.ERROR, true,
                    "未提供 baseDir，跳过文件权限检查");
        }
        Path usersFile = baseDir.resolve(management.text("usersFile", ManagementUserStore.DEFAULT_FILE));
        if (!Files.isRegularFile(usersFile)) {
            return new CheckResult("M-03", "mgmt-users 文件权限", Severity.ERROR, false,
                    "mgmt-users 不存在: " + usersFile + " → 无法启用 token 认证");
        }
        Set<PosixFilePermission> perms = posixPerms(usersFile);
        if (perms == null) {
            return new CheckResult("M-03", "mgmt-users 文件权限", Severity.ERROR, true,
                    "当前文件系统不支持 POSIX 权限位，跳过检查");
        }
        boolean tight = !hasGroupOrOther(perms);
        return new CheckResult("M-03", "mgmt-users 文件权限", Severity.ERROR, tight,
                tight ? "mgmt-users 权限为属主独占 (600)" : "mgmt-users 组/其他用户可访问（应 600）→ 拒绝启动");
    }

    private static CheckResult checkConfDir(Path baseDir) {
        if (baseDir == null) {
            return new CheckResult("D-01", "conf/ 目录权限", Severity.WARN, true, "未提供 baseDir，跳过");
        }
        Path conf = baseDir.resolve("conf");
        if (!Files.isDirectory(conf)) {
            return new CheckResult("D-01", "conf/ 目录权限", Severity.WARN, true, "conf 目录尚未创建（默认安全）");
        }
        Set<PosixFilePermission> perms = posixPerms(conf);
        if (perms == null) {
            return new CheckResult("D-01", "conf/ 目录权限", Severity.WARN, true, "当前文件系统不支持 POSIX 权限位，跳过");
        }
        boolean tight = !hasGroupOrOther(perms);
        return new CheckResult("D-01", "conf/ 目录权限", Severity.WARN, tight,
                tight ? "conf/ 权限为属主独占" : "conf/ 组/其他用户可访问（建议 700）");
    }

    private static List<CheckResult> evaluateTls(List<ConfigNode> tlsNodes, Path baseDir) throws ConfigException {
        List<CheckResult> results = new ArrayList<>();
        if (tlsNodes.isEmpty()) {
            for (String[] item : new String[][] {
                    {"T-01", "协议版本仅 TLS1.2/TLS1.3"},
                    {"T-02", "密码套件白名单（无弱算法）"},
                    {"T-03", "密钥库文件存在且口令非默认值"},
                    {"T-04", "私钥文件权限"},
                    {"T-05", "证书有效期检查"},
                    {"T-06", "HSTS 建议开启"}}) {
                results.add(new CheckResult(item[0], item[1], Severity.WARN, true, "未启用 TLS 连接器（跳过）"));
            }
            return results;
        }
        boolean protocolsOk = true;
        boolean ciphersOk = true;
        boolean keystoreOk = true;
        boolean keyPermsOk = true;
        boolean certOk = true;
        boolean hstsOk = true;
        StringBuilder protocolsDetail = new StringBuilder();
        StringBuilder sniDetail = new StringBuilder();
        for (ConfigNode tls : tlsNodes) {
            // T-01
            List<String> protocols = new ArrayList<>();
            for (ConfigNode p : tls.children("protocols")) {
                String text = p.text("", null);
                if (text != null) {
                    protocols.add(text);
                }
            }
            if (protocols.isEmpty()) {
                protocols = List.of("TLSv1.2", "TLSv1.3");
            }
            for (String protocol : protocols) {
                if (!TlsContextFactory.ALLOWED_PROTOCOLS.contains(protocol)) {
                    protocolsOk = false;
                    protocolsDetail.append("非法协议 ").append(protocol).append("; ");
                }
            }
            // T-02
            for (ConfigNode c : tls.children("cipherSuites")) {
                String suite = c.text("", null);
                if (suite != null) {
                    String upper = suite.toUpperCase(java.util.Locale.ROOT);
                    for (String weak : new String[] {"NULL", "EXPORT", "ANON", "3DES", "RC4"}) {
                        if (upper.contains(weak)) {
                            ciphersOk = false;
                        }
                    }
                }
            }
            // T-03/T-04/T-05：默认证书 + SNI 多证书（2026-12-26）逐条目校验
            List<String[]> stores = new ArrayList<>();
            stores.add(new String[] {tls.text("keyStore", null), tls.text("keyStoreType", "PKCS12"),
                    tls.text("keyStorePassword", null), "默认"});
            for (ConfigNode sni : tls.children("sni")) {
                String sniHost = sni.text("host", null);
                try {
                    TlsSniConfig.normalizeAndValidateHost(sniHost);
                } catch (IllegalArgumentException e) {
                    keystoreOk = false;
                    sniDetail.append(e.getMessage()).append("; ");
                }
                stores.add(new String[] {sni.text("keyStore", null), sni.text("keyStoreType", "PKCS12"),
                        sni.text("keyStorePassword", null), "sni[" + sniHost + "]"});
            }
            for (String[] store : stores) {
                String keyStore = store[0];
                String storeType = store[1];
                String password = store[2];
                // T-03
                Path ksPath = keyStore == null ? null : TlsContextFactory.resolve(keyStore, baseDir);
                if (ksPath == null || !Files.isRegularFile(ksPath) || TlsContextFactory.isDefaultPassword(password)) {
                    keystoreOk = false;
                }
                // T-04
                if (ksPath != null && Files.isRegularFile(ksPath)) {
                    Set<PosixFilePermission> perms = posixPerms(ksPath);
                    if (perms != null && hasGroupOrOther(perms)) {
                        keyPermsOk = false;
                    }
                }
                // T-05
                if (ksPath != null && Files.isRegularFile(ksPath) && password != null) {
                    try (InputStream in = Files.newInputStream(ksPath)) {
                        KeyStore ks = KeyStore.getInstance(
                                storeType == null || storeType.isBlank() ? "PKCS12" : storeType);
                        ks.load(in, password.toCharArray());
                        for (String alias : Collections.list(ks.aliases())) {
                            Certificate cert = ks.getCertificate(alias);
                            if (cert instanceof X509Certificate x509) {
                                Instant notAfter = x509.getNotAfter().toInstant();
                                if (notAfter.isBefore(Instant.now().plus(30, ChronoUnit.DAYS))) {
                                    certOk = false;
                                }
                            }
                        }
                    } catch (Exception e) {
                        certOk = false;
                    }
                } else {
                    certOk = false;
                }
            }
            // T-06
            if (!tls.flag("hsts", false)) {
                hstsOk = false;
            }
        }
        results.add(new CheckResult("T-01", "协议版本仅 TLS1.2/TLS1.3", Severity.ERROR, protocolsOk,
                protocolsOk ? "协议白名单 TLSv1.2/TLSv1.3" : protocolsDetail.toString().trim()));
        results.add(new CheckResult("T-02", "密码套件白名单（无 NULL/EXPORT/匿名/弱算法）", Severity.ERROR, ciphersOk,
                ciphersOk ? "未配置弱套件（使用 JDK 安全默认）" : "显式配置了弱密码套件 → 拒绝启动"));
        results.add(new CheckResult("T-03", "密钥库文件存在且口令非默认值", Severity.ERROR, keystoreOk,
                keystoreOk ? "keystore（含 SNI 条目）存在且口令非默认值"
                        : "keystore 缺失/使用示例口令/SNI 配置非法 → 拒绝启动" + sniDetail));
        results.add(new CheckResult("T-04", "私钥文件权限", Severity.WARN, keyPermsOk,
                keyPermsOk ? "keystore 权限为属主独占" : "keystore 组/其他用户可读（建议 600）"));
        results.add(new CheckResult("T-05", "证书有效期检查", Severity.WARN, certOk,
                certOk ? "证书有效且距过期 > 30 天" : "证书缺失/过期/临期(<30d)或无法读取"));
        results.add(new CheckResult("T-06", "HSTS 建议开启", Severity.WARN, hstsOk,
                hstsOk ? "HSTS 已开启" : "HTTPS 未开启 HSTS（建议 tls.hsts=true）"));
        return results;
    }

    private static List<ConfigNode> tlsNodes(ConfigNode root) throws ConfigException {
        List<ConfigNode> result = new ArrayList<>();
        for (ConfigNode connector : root.children("connectors")) {
            ConfigNode tls = connector.child("tls");
            if (tls.text("keyStore", null) != null) {
                result.add(tls);
            }
        }
        return result;
    }

    /**
     * M-07：管理台（admin-console）暴露面（2026-12-25 方案 A）。
     * admin-console 与业务连接器同口部署时：默认仅回环可访问（非回环 HTTP → 403）；远程仅 HTTPS + 有效 token。
     */
    private static CheckResult checkAdminConsoleExposure(ConfigNode root, Path baseDir) throws ConfigException {
        if (baseDir == null) {
            return new CheckResult("M-07", "管理台（admin-console）暴露面", Severity.WARN, true,
                    "未提供 baseDir，跳过 admin-console 暴露检查");
        }
        // OWC-CONFIG2 D7：删除 host.appBase；应用目录固定为 <baseDir>/apps。
        Path apps = baseDir.resolve("apps").normalize();
        boolean present = Files.exists(apps.resolve("admin-console.war"))
                || Files.exists(apps.resolve("admin-console"));
        if (!present) {
            return new CheckResult("M-07", "管理台（admin-console）暴露面", Severity.WARN, true,
                    "未在 " + apps + " 检测到 admin-console（不适用）");
        }
        List<ConfigNode> connectors = root.children("connectors");
        String remoteBind = null;
        for (ConfigNode c : connectors) {
            String bind = c.text("bind", "0.0.0.0");
            if (!isLoopback(bind)) {
                remoteBind = bind;
                break;
            }
        }
        if (remoteBind == null) {
            return new CheckResult("M-07", "管理台（admin-console）暴露面", Severity.WARN, true,
                    "admin-console 已部署；业务连接器仅回环");
        }
        return new CheckResult("M-07", "管理台（admin-console）暴露面", Severity.WARN, true,
                "admin-console 已部署，业务连接器非回环（bind=" + remoteBind
                        + "）：管理台默认仅本机（非回环 HTTP → 403）；远程仅 HTTPS 连接器 + 有效管理面 token"
                        + "（或 SSH 隧道）；不建议作为公网管理入口");
    }

    private static boolean isLoopback(String bind) {
        if (bind == null) {
            return false;
        }
        String b = bind.trim().toLowerCase(java.util.Locale.ROOT);
        return b.equals("127.0.0.1") || b.equals("::1") || b.equals("localhost") || b.startsWith("127.");
    }

    private static Set<PosixFilePermission> posixPerms(Path path) {
        try {
            return Files.getPosixFilePermissions(path);
        } catch (UnsupportedOperationException | IOException e) {
            return null;
        }
    }

    private static boolean hasGroupOrOther(Set<PosixFilePermission> perms) {
        for (PosixFilePermission p : perms) {
            if (p == PosixFilePermission.GROUP_READ || p == PosixFilePermission.GROUP_WRITE
                    || p == PosixFilePermission.GROUP_EXECUTE
                    || p == PosixFilePermission.OTHERS_READ || p == PosixFilePermission.OTHERS_WRITE
                    || p == PosixFilePermission.OTHERS_EXECUTE) {
                return true;
            }
        }
        return false;
    }
}
