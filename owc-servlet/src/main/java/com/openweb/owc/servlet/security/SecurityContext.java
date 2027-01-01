package com.openweb.owc.servlet.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 请求级认证状态与 BASIC / DIGEST 校验（OWC-DESIGN-014，2026-12-25）。
 *
 * <p>由容器在派发前创建（每请求一个；不跨请求共享认证状态），{@code RequestImpl} 的
 * {@code getAuthType/getRemoteUser/getUserPrincipal/isUserInRole/authenticate/login/logout}
 * 均委派给它。支持：</p>
 * <ul>
 *   <li><b>BASIC</b>（RFC 7617）：{@code Authorization: Basic base64(user:pass)}，401 challenge
 *       {@code Basic realm="..."}；</li>
 *   <li><b>DIGEST</b>（RFC 2617 / 7616）：挑战 {@code algorithm=SHA-256, qop="auth,auth-int", userhash=true}；
 *       校验客户端声明：{@code SHA-256} 用 SHA-256 hex，{@code MD5} 或缺省 {@code algorithm} 用 MD5 hex
 *       （向后兼容）；{@code MD5-sess} / {@code SHA-256-sess}（RFC 7616 §3.4.2 会话 A1，需 cnonce）；
 *       {@code userhash=true}（username = H(username:realm)，按 Realm 用户表 hash 查找，RFC 7616 §3.4.4）；
 *       支持 {@code qop="auth"}、{@code qop="auth-int"}（对请求实体体做 hash，body 不可得 → 拒绝）与无 qop
 *       的 RFC 2069 形式；成功另有 {@code Authentication-Info} 头值（nextnonce / qop / rspauth / cnonce / nc，
 *       见 {@link #tryHeaderAuthDetailed}）；无状态 HMAC nonce（5 分钟有效）+ {@code opaque} 校验；
 *       {@code nc} 重放防护（按 nonce 单调递增，进程内 nonce 使用表有界 FIFO 淘汰，线程安全）；</li>
 *   <li><b>CLIENT-CERT</b>（2026-12-26）：TLS 对端提供的受信客户端证书 subject <b>CN → 用户名</b>；
 *       证书信任链已由 TLS 层（{@code tls.trustStore} + {@code tls.clientAuth=want|need}）校验。
 *       Realm 中存在同名用户 → 沿用其角色；不存在 → 仍认证为该 CN 但无角色（命中角色约束则 403）。
 *       无证书 / 无 CN → 未认证（直接 401，无 {@code WWW-Authenticate}）。</li>
 *   <li>程序化 {@code login(user, pass)} / {@code logout()} / {@code authenticate(response)}。</li>
 * </ul>
 */
public final class SecurityContext {

    public static final String BASIC = "BASIC";
    public static final String DIGEST = "DIGEST";
    /** FORM 登录（Servlet 6.0 §14.4；2026-12-25 认证后续）。 */
    public static final String FORM = "FORM";
    /** 业务面 CLIENT-CERT 认证（TLS 对端证书 subject CN → 用户名；2026-12-26）。 */
    public static final String CLIENT_CERT = "CLIENT-CERT";
    /**
     * {@code HttpServletRequest.getAuthType()} 对客户端证书认证返回的 Servlet API 常量
     * （{@code HttpServletRequest.CLIENT_CERT_AUTH = "CLIENT_CERT"}，下划线）；注意与 web.xml
     * {@code <auth-method>CLIENT-CERT</auth-method>}（连字符）区分。TCK clientcert 断言此值。
     */
    public static final String CLIENT_CERT_AUTH_TYPE = "CLIENT_CERT";

    /**
     * TLS 对端客户端证书链的请求属性名（Servlet 规范常量；leaf 在索引 0）。
     * 只要 TLS 对端提供了证书（不限于 CLIENT-CERT 登录）就由 ContainerAdapter 填充。
     */
    public static final String X509_CERTIFICATE_ATTR = "jakarta.servlet.request.X509Certificate";
    /** Servlet 6.0 §6.5：TLS 协商的 cipher suite 请求属性（String）。 */
    public static final String CIPHER_SUITE_ATTR = "jakarta.servlet.request.cipher_suite";
    /** Servlet 6.0 §6.5：TLS 对称密钥长度（Integer，bits）。 */
    public static final String KEY_SIZE_ATTR = "jakarta.servlet.request.key_size";

    /** FORM 会话属性：已认证用户名（由 SecurityEnforcer 写入/读取）。 */
    public static final String FORM_USER_ATTR = "com.openweb.owc.auth.form.user";
    /** FORM 会话属性：未认证请求被拦截时的原始 request-target（登录成功后回跳）。 */
    public static final String FORM_SAVED_REQUEST_ATTR = "com.openweb.owc.auth.form.saved";
    /**
     * JASPIC 认证会话属性（jakarta.servlet.http.registerSession；OWC 私有）。
     * P2-7：仅为 {@link JaspicSessionStore#ATTRIBUTE} 的兼容别名；读写/清除统一走 {@link JaspicSessionStore}。
     */
    public static final String JASPIC_SESSION_ATTR = JaspicSessionStore.ATTRIBUTE;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final byte[] SECRET = new byte[32];
    private static final long NONCE_TTL_MS = 5 * 60 * 1000L;
    /**
     * DIGEST nonce 使用表硬上限（2026-12-26 第三轮 C，审查 m-2）：条目数超过该值时淘汰最早记录的条目。
     * 表本身是 {@link LinkedHashMap}（插入顺序 = 首次记录顺序）→ 清理/淘汰都从最旧条目开始，均摊 O(1)，
     * 不再每次认证做全表扫描，也不会被大量未过期 nonce 灌爆内存。
     */
    public static final int NONCE_CACHE_MAX = 4096;
    /**
     * DIGEST nonce 使用表（2026-12-26；第三轮 C 改为有界）：nonce → 已接受的最大 nc / 过期时间。
     * 进程内共享（nonce 是进程级签名的）；访问在 {@link #NONCE_LOCK} 内同步 → 「检查 + 记录 + 淘汰」
     * 原子（同 nonce 的 nc 严格递增、重放/回退拒绝）。
     */
    private static final LinkedHashMap<String, NonceUse> NONCE_USES = new LinkedHashMap<>(256, 0.75f, false);
    private static final Object NONCE_LOCK = new Object();
    /** Digest opaque 记忆化（2026-12-26 性能优化）：opaque 只由 realmName + 进程级 SECRET 决定（SECRET 启动后不变），
     *  同一 realmName 的值恒定 → 每请求不再 MD5。值与旧实现逐位相同。 */
    private static final java.util.concurrent.ConcurrentHashMap<String, String> OPAQUE_CACHE = new ConcurrentHashMap<>();

    /**
     * nonce 使用记录：{@code lastNc} = 已接受的最大 nc（无 qop 的 RFC 2069 形式用 {@link Long#MAX_VALUE}
     * 标记已用，之后任何 qop/nc 复用都会被拒绝）；{@code expiresAt} = 条目可清理的墙钟时间。
     */
    private record NonceUse(long lastNc, long expiresAt) {
    }

    /**
     * 请求头认证结果（2026-12-26 第三轮 G）：{@code authenticated} 是否成功；成功且为 DIGEST 时
     * {@code authenticationInfo} 为应写入响应 {@code Authentication-Info} 头部的值（RFC 7616 §3.5；
     * BASIC / 失败为 null）。
     */
    public record HeaderAuthResult(boolean authenticated, String authenticationInfo) {
        public static final HeaderAuthResult FAILED = new HeaderAuthResult(false, null);
        public static final HeaderAuthResult AUTHENTICATED = new HeaderAuthResult(true, null);
    }

    static {
        RANDOM.nextBytes(SECRET);
    }

    private final Realm realm;
    private final String authMethod;
    private final String realmName;
    private final Set<String> declaredRoles;
    private final String opaque;
    private final String formLoginPage;
    private final String formErrorPage;

    private volatile String authType;
    /**
     * 请求期<b>唯一</b>身份（R4 去重）：容器管理认证写入 {@link RealmPrincipal}（BASIC/DIGEST/FORM/CLIENT-CERT），
     * Jakarta Authentication 的 SAM 通过 {@code CallerPrincipalCallback} 给出的 Principal 原样写入（保留自定义类型）。
     * {@code getRemoteUser()} / {@code isAuthenticated()} 均由此单一字段派生，不再并存 username + jaspicPrincipal。
     */
    private volatile Principal principal;
    private volatile Set<String> roles = Set.of();
    /** 当前请求的 JASPIC bridge（非 null → 本请求按 Jakarta Authentication Servlet profile 处理）。 */
    private volatile JaspicHandler jaspicHandler;
    /** 运行时私有状态（MessageInfo/ServerAuthContext/Subject 等，由 owc-container JaspicSupport 持有）。 */
    private volatile Object jaspicState;

    public SecurityContext(Realm realm, String authMethod, String realmName) {
        this(realm, authMethod, realmName, Set.of(), "", "");
    }

    public SecurityContext(Realm realm, String authMethod, String realmName, Set<String> declaredRoles) {
        this(realm, authMethod, realmName, declaredRoles, "", "");
    }

    public SecurityContext(Realm realm, String authMethod, String realmName, Set<String> declaredRoles,
                           String formLoginPage, String formErrorPage) {
        this.realm = realm;
        this.authMethod = authMethod == null || authMethod.isBlank()
                ? null : upperIfNeeded(authMethod.trim());
        this.realmName = realmName == null || realmName.isEmpty() ? "OWC" : realmName;
        // Set.copyOf 对不可变集合（Set.of / Set.copyOf 产物）直接返回原实例 → 常量集合零分配
        this.declaredRoles = declaredRoles == null ? Set.of() : Set.copyOf(declaredRoles);
        String realmKey = this.realmName;
        this.opaque = OPAQUE_CACHE.computeIfAbsent(realmKey, r -> md5Hex("opaque:" + r + ":" + hex(SECRET)).substring(0, 16));
        this.formLoginPage = formLoginPage == null ? "" : formLoginPage.trim();
        this.formErrorPage = formErrorPage == null ? "" : formErrorPage.trim();
    }

    /** 已是大写 ASCII / 无 ASCII 小写时直接返回（等价于 toUpperCase(Locale.ROOT)，避免每请求分配）。 */
    private static String upperIfNeeded(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || c >= 0x80) {
                return s.toUpperCase(Locale.ROOT);
            }
        }
        return s;
    }

    // ------------------------------------------------------------------
    // 状态
    // ------------------------------------------------------------------

    public String authMethod() {
        return authMethod;
    }

    public String realmName() {
        return realmName;
    }

    /** FORM 的 {@code <form-login-page>}（未配置为空串）。 */
    public String formLoginPage() {
        return formLoginPage;
    }

    /** FORM 的 {@code <form-error-page>}（未配置为空串）。 */
    public String formErrorPage() {
        return formErrorPage;
    }

    /**
     * 未认证时是否可返回 401（BASIC / DIGEST 带 {@code WWW-Authenticate} 挑战；
     * CLIENT-CERT 无 challenge scheme，直接 401）。其它未知 auth-method → false（403）。
     */
    public boolean supportsChallenge() {
        return BASIC.equals(authMethod) || DIGEST.equals(authMethod) || CLIENT_CERT.equals(authMethod);
    }

    public boolean isAuthenticated() {
        return principal != null;
    }

    public String getAuthType() {
        return authType;
    }

    public String getRemoteUser() {
        Principal p = principal;
        return p == null ? null : p.getName();
    }

    public Principal getUserPrincipal() {
        return principal;
    }

    public Set<String> roles() {
        return roles;
    }

    public boolean isUserInRole(String role) {
        if (role == null || "*".equals(role) || !isAuthenticated()) {
            return false;
        }
        if ("**".equals(role)) {
            return !declaredRoles.contains("**");
        }
        return roles.contains(role);
    }

    // ------------------------------------------------------------------
    // 程序化 login / logout
    // ------------------------------------------------------------------

    /**
     * 按 Realm 校验用户名/口令并建立身份。已认证 → false（调用方抛 ServletException）。
     * 成功时 authType = 配置的认证方式（未配置 → BASIC）。
     */
    public boolean login(String user, String password) {
        if (isAuthenticated()) {
            return false;
        }
        Realm.User u = realm == null || user == null ? null : realm.find(user);
        if (u == null || !passwordMatches(u.password(), password)) {
            return false;
        }
        establish(u, authMethod == null ? BASIC : authMethod);
        return true;
    }

    public void logout() {
        setIdentity(null, Set.of(), null);
    }

    // ------------------------------------------------------------------
    // Jakarta Authentication (JASPIC) Servlet profile 身份
    // ------------------------------------------------------------------

    /** 当前请求是否由 JASPIC 运行时管理（配置了 provider）。 */
    public boolean isJaspic() {
        return jaspicHandler != null;
    }

    public JaspicHandler jaspicHandler() {
        return jaspicHandler;
    }

    public void setJaspicHandler(JaspicHandler jaspicHandler) {
        this.jaspicHandler = jaspicHandler;
    }

    public Object jaspicState() {
        return jaspicState;
    }

    public void setJaspicState(Object jaspicState) {
        this.jaspicState = jaspicState;
    }

    /**
     * 设置 JASPIC 身份（principal 原样保留）。
     *
     * @param principal SAM 回调给出的 Principal；null → 清除身份（匿名）
     * @param roles     角色集合；null → 空集合
     * @param type      authType；null 时保留/回退当前 authType
     */
    public void setJaspicIdentity(Principal principal, Set<String> roles, String type) {
        setIdentity(principal, roles, type);
    }

    /** 用已注册的认证会话状态恢复身份（在 validateRequest 之前，供 SAM 读取）。 */
    public void restoreJaspicIdentity(Principal principal, Set<String> roles, String type) {
        if (principal == null) {
            return;
        }
        setJaspicIdentity(principal, roles, type);
    }

    /**
     * 用 {@link JaspicSessionStore} 读出的会话快照恢复请求期视图（P2-7：SecurityContext 只消费快照，
     * 不自行保存/清理 HttpSession 属性）。null → 无操作（保持匿名）。
     */
    public void restoreJaspicIdentity(JaspicSessionStore.Snapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        restoreJaspicIdentity(snapshot.principal(), snapshot.roles(), snapshot.authType());
    }

    /** 清除 JASPIC 身份（不触碰会话注册状态）。 */
    public void clearJaspicIdentity() {
        setJaspicIdentity(null, Set.of(), null);
    }

    /**
     * 供 {@code PasswordValidationCallback} 使用：只校验用户名/口令，不改变请求身份。
     */
    public boolean checkPassword(String user, String password) {
        if (realm == null || user == null || password == null) {
            return false;
        }
        Realm.User u = realm.find(user);
        return u != null && passwordMatches(u.password(), password);
    }

    /**
     * 从会话恢复 FORM 登录身份：按用户名查 Realm 重新建立 {@code authType=FORM} 的身份。
     * 用户不存在/Realm 未配置 → false（调用方清除会话属性）。
     */
    public boolean loginFromSession(String user) {
        if (isAuthenticated()) {
            return true;
        }
        Realm.User u = realm == null || user == null || user.isBlank() ? null : realm.find(user);
        if (u == null) {
            return false;
        }
        establish(u, FORM);
        return true;
    }

    // ------------------------------------------------------------------
    // 请求头认证（BASIC / DIGEST）
    // ------------------------------------------------------------------

    /**
     * 尝试用请求的 {@code Authorization} 头认证。成功 → 建立身份并返回 true。
     * 失败（无效凭据 / 不受支持 / 无头）→ false（调用方决定是否 401）。
     *
     * <p>此重载不带实体体字节：{@code qop="auth"} 正常工作；{@code qop="auth-int"} 因无法计算
     * entity-body hash 一律拒绝（调用方应使用带 {@code entityBody} 的重载）。</p>
     */
    public boolean tryHeaderAuth(String authorization, String method, String requestUri) {
        return tryHeaderAuth(authorization, method, requestUri, null);
    }

    /**
     * 尝试用请求的 {@code Authorization} 头认证（DIGEST {@code auth-int} 需要请求实体体字节）。
     *
     * @param entityBody 请求实体体原始字节；{@code null} 表示该路径无法取得（例如流式请求体尚未物化、
     *                   或调用方未提供）→ 仅影响 {@code qop="auth-int"}（明确拒绝，不猜空 body）；
     *                   空数组表示「实体体为空」（合法，auth-int 对空 body 求 hash）
     */
    public boolean tryHeaderAuth(String authorization, String method, String requestUri, byte[] entityBody) {
        return tryHeaderAuthDetailed(authorization, method, requestUri, entityBody).authenticated();
    }

    /**
     * 与 {@link #tryHeaderAuth(String, String, String, byte[])} 相同，但成功时返回完整结果：
     * DIGEST 认证成功附带 RFC 7616 §3.5 的 {@code Authentication-Info} 头值（含 nextnonce / qop /
     * rspauth / cnonce / nc），供 {@code SecurityEnforcer} 写入响应；BASIC 或失败 → 无该头。
     *
     * <p>{@code RequestImpl.authenticate()} 的程序化 3 参路径只用 boolean 结果（不写响应头）→ 该路径不发送
     * {@code Authentication-Info}（边界见设计文档 §11）。</p>
     */
    public HeaderAuthResult tryHeaderAuthDetailed(String authorization, String method, String requestUri,
                                                  byte[] entityBody) {
        if (authorization == null || realm == null) {
            return HeaderAuthResult.FAILED;
        }
        String a = authorization.trim();
        if (BASIC.equals(authMethod)) {
            return a.regionMatches(true, 0, "Basic ", 0, 6) && verifyBasic(a.substring(6).trim())
                    ? HeaderAuthResult.AUTHENTICATED : HeaderAuthResult.FAILED;
        }
        if (DIGEST.equals(authMethod) && a.regionMatches(true, 0, "Digest ", 0, 7)) {
            return verifyDigest(a.substring(7).trim(), method, requestUri, entityBody);
        }
        return HeaderAuthResult.FAILED;
    }

    /**
     * 尝试用 TLS 对端客户端证书认证（2026-12-26，CLIENT-CERT）：仅当配置的 auth-method 为
     * {@code CLIENT-CERT} 且尚未认证时生效。取 leaf 证书（{@code certs[0]}）subject 的 CN 作为用户名。
     *
     * <p>证书链信任性由 TLS 握手（trustStore）保证，此处不重复做路径校验；证书存在但无 CN /
     * 解析失败 → 不建立身份（返回 false，调用方 401）。CN 在 Realm 中存在 → 沿用其角色；
     * 不存在 → 仍以该 CN 认证，角色为空（安全默认：信任锚是 TLS trustStore，Realm 仅做角色增强）。</p>
     */
    public boolean tryClientCertAuth(X509Certificate[] certs) {
        if (!CLIENT_CERT.equals(authMethod) || isAuthenticated() || certs == null || certs.length == 0
                || certs[0] == null) {
            return false;
        }
        String cn = commonName(certs[0]);
        if (cn == null || cn.isBlank()) {
            return false;
        }
        String user = cn.trim();
        Realm.User u = realm == null ? null : realm.find(user);
        if (u != null) {
            establish(u, CLIENT_CERT_AUTH_TYPE);
        } else {
            setIdentity(new RealmPrincipal(user), Set.of(), CLIENT_CERT_AUTH_TYPE);
        }
        return true;
    }

    /** 取 X.509 subject 的 CN（与 ManagementAdapter 同一规则；解析失败 / 无 CN → null）。 */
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

    private boolean verifyBasic(String b64) {
        try {
            byte[] raw = Base64.getDecoder().decode(b64);
            String decoded = new String(raw, StandardCharsets.UTF_8);
            int colon = decoded.indexOf(':');
            if (colon < 0) {
                return false;
            }
            String user = decoded.substring(0, colon);
            String password = decoded.substring(colon + 1);
            Realm.User u = realm.find(user);
            if (u == null || !passwordMatches(u.password(), password)) {
                return false;
            }
            establish(u, BASIC);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private HeaderAuthResult verifyDigest(String params, String method, String requestUri, byte[] entityBody) {
        try {
            Map<String, String> p = parseAuthParams(params);
            String user = p.get("username");
            String response = p.get("response");
            if (user == null || response == null) {
                return HeaderAuthResult.FAILED;
            }
            if (!realmName.equals(p.get("realm"))) {
                return HeaderAuthResult.FAILED;
            }
            String uri = p.get("uri");
            if (uri == null || !uri.equals(requestUri)) {
                return HeaderAuthResult.FAILED;
            }
            if (p.get("opaque") != null && !opaque.equals(p.get("opaque"))) {
                return HeaderAuthResult.FAILED;
            }
            // 算法（RFC 7616 §3.3 / §3.4.2）：大小写不敏感、忽略首尾空白；支持基础算法与 -sess 会话变体：
            //   MD5 / 缺省 → MD5；SHA-256 → SHA-256；MD5-sess → MD5；SHA-256-sess → SHA-256；其它 → 401。
            // challenge 仍只宣告 SHA-256（客户端可显式选 MD5 / MD5-sess / SHA-256-sess）。
            String algorithmParam = p.get("algorithm");
            String alg = algorithmParam == null ? "" : algorithmParam.trim();
            String algorithm;
            boolean session;
            if (alg.isEmpty() || alg.equalsIgnoreCase("MD5")) {
                algorithm = "MD5";
                session = false;
            } else if (alg.equalsIgnoreCase("SHA-256")) {
                algorithm = "SHA-256";
                session = false;
            } else if (alg.equalsIgnoreCase("MD5-sess")) {
                algorithm = "MD5";
                session = true;
            } else if (alg.equalsIgnoreCase("SHA-256-sess")) {
                algorithm = "SHA-256";
                session = true;
            } else {
                return HeaderAuthResult.FAILED;
            }
            String nonce = p.get("nonce");
            if (!validNonce(nonce)) {
                return HeaderAuthResult.FAILED;
            }
            // userhash=true（RFC 7616 §3.4.4）：Authorization 的 username = H(username:realm)（基础 hash 算法）。
            // 服务端遍历 realm 用户表按 hash 常数时间比对找到真实用户；A1 仍使用真实用户名（见 §3.9.2 示例）。
            String userhashParam = p.get("userhash");
            boolean userhash = userhashParam != null && "true".equalsIgnoreCase(userhashParam.trim());
            Realm.User u = userhash ? findByUsernameHash(user, algorithm) : realm.find(user);
            if (u == null || u.password() == null) {
                return HeaderAuthResult.FAILED;
            }
            String qop = p.get("qop");
            boolean hasQop = qop != null && !qop.isEmpty();
            String nc = p.get("nc");
            if (hasQop && parseNc(nc) < 0) {
                return HeaderAuthResult.FAILED; // qop 形式要求合法 nc（8 hex digits，>0；RFC 7616 §3.4）
            }
            String cnonce = p.get("cnonce");
            if (session && cnonce == null) {
                return HeaderAuthResult.FAILED; // -sess 的 A1 依赖 cnonce（RFC 7616 §3.4.2）：缺失 → 401
            }
            // HA1 = H(user:realm:password)；-sess → HA1 = H(HA1:nonce:cnonce)
            String ha1 = hashHex(algorithm, u.name() + ":" + realmName + ":" + u.password());
            if (session) {
                ha1 = hashHex(algorithm, ha1 + ":" + nonce + ":" + cnonce);
            }
            String qopNorm = hasQop ? qop.toLowerCase(Locale.ROOT) : null;
            String entityHash = null;
            String expected;
            if (!hasQop) {
                // RFC 2069 兼容形式：response = H(HA1:nonce:HA2)
                String ha2 = hashHex(algorithm, method + ":" + uri);
                expected = hashHex(algorithm, ha1 + ":" + nonce + ":" + ha2);
            } else {
                if (cnonce == null) {
                    return HeaderAuthResult.FAILED;
                }
                String ha2;
                if ("auth".equals(qopNorm)) {
                    ha2 = hashHex(algorithm, method + ":" + uri);
                } else if ("auth-int".equals(qopNorm)) {
                    // RFC 7616 §3.4.3：HA2 = H(method:uri:H(entity-body))。实体体不可得（null）→ 明确拒绝。
                    if (entityBody == null) {
                        return HeaderAuthResult.FAILED;
                    }
                    entityHash = hashHex(algorithm, entityBody);
                    ha2 = hashHex(algorithm, method + ":" + uri + ":" + entityHash);
                } else {
                    return HeaderAuthResult.FAILED;
                }
                expected = hashHex(algorithm,
                        ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":" + qopNorm + ":" + ha2);
            }
            if (!constantTimeEquals(expected, response.toLowerCase(Locale.ROOT))) {
                return HeaderAuthResult.FAILED;
            }
            // nc 重放防护（2026-12-26）：响应校验通过后原子记录；同 nonce 的 nc 必须严格递增。
            // 无 qop 的旧形式没有 nc → 按 nonce 只允许使用一次（同样防重放）。
            boolean fresh = hasQop ? recordNonceCount(nonce, nc) : recordNonceWithoutQop(nonce);
            if (!fresh) {
                return HeaderAuthResult.FAILED;
            }
            establish(u, DIGEST);
            // Authentication-Info（RFC 7616 §3.5）：仅成功的 DIGEST 请求附带（含 qop/nc/cnonce/rspauth）。
            return new HeaderAuthResult(true,
                    authenticationInfo(algorithm, ha1, nonce, uri, hasQop, qopNorm, nc, cnonce, entityHash));
        } catch (RuntimeException e) {
            return HeaderAuthResult.FAILED;
        }
    }

    /**
     * userhash=true 的按 hash 查用户（RFC 7616 §3.4.4）：{@code username = H(username:realm)}，算法为基础
     * hash 算法（MD5 / SHA-256）。遍历 {@link Realm#users()}（默认空 → 自定义 Realm 不支持 userhash → 401）；
     * 逐候选常数时间比对，命中返回真实用户。
     */
    private Realm.User findByUsernameHash(String hashedUsername, String algorithm) {
        if (hashedUsername == null || hashedUsername.isEmpty() || realm == null) {
            return null;
        }
        String given = hashedUsername.toLowerCase(Locale.ROOT);
        Realm.User matched = null;
        for (Realm.User candidate : realm.users()) {
            if (candidate == null || candidate.name() == null) {
                continue;
            }
            String expected = hashHex(algorithm, candidate.name() + ":" + realmName);
            if (MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                    given.getBytes(StandardCharsets.UTF_8))) {
                matched = candidate;
            }
        }
        return matched;
    }

    /**
     * 构造 RFC 7616 §3.5 的 {@code Authentication-Info} 头值：
     * {@code nextnonce="<新 nonce>", qop=<qop>, rspauth="<hex>", cnonce="<...>", nc=<8hex>}
     * （无 qop 的 RFC 2069 兼容形式只发 nextnonce + rspauth）。rspauth 的 A2 方法为空：
     * auth → {@code ":" + uri}；auth-int → {@code ":" + uri + ":" + H(entity-body)}；
     * {@code rspauth = H(HA1:nonce:nc:cnonce:qop:HA2')}（无 qop → {@code H(HA1:nonce:HA2')}）。
     *
     * <p>nextnonce 每次签发一个新的合法 nonce（进程 SECRET 签名、时间窗有效）：采用 nextnonce 的客户端以
     * nc=00000001 重新计数可用；忽略 nextnonce 继续用旧 nonce 递增 nc 也可用（旧 nonce 的 TTL 内）。
     * 头值只含 hex 摘要 / nonce / cnonce，绝不包含口令。</p>
     */
    private static String authenticationInfo(String algorithm, String ha1, String nonce, String uri,
                                             boolean hasQop, String qopNorm, String nc, String cnonce,
                                             String entityHash) {
        String ha2;
        if (hasQop && "auth-int".equals(qopNorm)) {
            ha2 = hashHex(algorithm, ":" + uri + ":" + entityHash);
        } else {
            ha2 = hashHex(algorithm, ":" + uri);
        }
        String rspauth;
        if (hasQop) {
            rspauth = hashHex(algorithm, ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":" + qopNorm + ":" + ha2);
        } else {
            rspauth = hashHex(algorithm, ha1 + ":" + nonce + ":" + ha2);
        }
        StringBuilder sb = new StringBuilder("nextnonce=\"").append(newNonce()).append("\", ");
        if (hasQop) {
            sb.append("qop=").append(qopNorm).append(", ");
        }
        sb.append("rspauth=\"").append(rspauth).append('"');
        if (hasQop) {
            sb.append(", cnonce=\"").append(escapeQuoted(cnonce)).append("\", nc=").append(nc);
        }
        return sb.toString();
    }

    /**
     * 校验并解析 {@code nc}（RFC 7616 §3.4：8 个 hex 数字，首请求为 00000001）。非法 / 0 → -1。
     */
    private static long parseNc(String nc) {
        if (nc == null || nc.length() != 8) {
            return -1L;
        }
        long v = 0L;
        for (int i = 0; i < 8; i++) {
            char c = nc.charAt(i);
            int d;
            if (c >= '0' && c <= '9') {
                d = c - '0';
            } else if (c >= 'a' && c <= 'f') {
                d = c - 'a' + 10;
            } else if (c >= 'A' && c <= 'F') {
                d = c - 'A' + 10;
            } else {
                return -1L;
            }
            v = (v << 4) | d;
        }
        return v == 0L ? -1L : v;
    }

    /**
     * 原子记录 nonce 的 nc：仅当 {@code nc > 已接受的最大 nc} 才接受（防重放 / 防乱序）。
     * 过期条目视为不存在（但过期 nonce 本身已无法通过 {@link #validNonce}，这里只是清理）。
     */
    private static boolean recordNonceCount(String nonce, String ncHex) {
        long nc = parseNc(ncHex);
        if (nc < 0) {
            return false;
        }
        long now = System.currentTimeMillis();
        long expiresAt = nonceExpiresAt(nonce);
        synchronized (NONCE_LOCK) {
            purgeExpiredNonceUsesLocked(now);
            NonceUse prev = NONCE_USES.get(nonce);
            if (prev != null && prev.expiresAt() >= now) {
                if (nc <= prev.lastNc()) {
                    return false;
                }
                // 更新已有条目：LinkedHashMap（非 access-order）保持原插入顺序 → 仍按首次记录先后淘汰
                NONCE_USES.put(nonce, new NonceUse(nc, expiresAt));
            } else {
                if (prev != null) {
                    NONCE_USES.remove(nonce); // 过期条目重新激活 → 排到队尾（视为最新）
                }
                NONCE_USES.put(nonce, new NonceUse(nc, expiresAt));
            }
            evictNonceUsesToCapLocked();
        }
        return true;
    }

    /** 无 qop 的 RFC 2069 形式：同一 nonce 只允许成功使用一次（用 {@link Long#MAX_VALUE} 标记已用）。 */
    private static boolean recordNonceWithoutQop(String nonce) {
        long now = System.currentTimeMillis();
        long expiresAt = nonceExpiresAt(nonce);
        synchronized (NONCE_LOCK) {
            purgeExpiredNonceUsesLocked(now);
            NonceUse prev = NONCE_USES.get(nonce);
            if (prev != null && prev.expiresAt() >= now) {
                return false;
            }
            if (prev != null) {
                NONCE_USES.remove(nonce);
            }
            NONCE_USES.put(nonce, new NonceUse(Long.MAX_VALUE, expiresAt));
            evictNonceUsesToCapLocked();
        }
        return true;
    }

    /**
     * 从表头（最早记录）开始清理已过期条目，遇到首个未过期条目即停 → 均摊 O(1)，不做全表扫描。
     * 插入顺序 ≈ nonce 时间戳顺序（nonce TTL 5 分钟 + 60s 时钟偏差 → 生命周期有界）；极少数乱序
     * 条目由硬上限淘汰兜底。
     */
    private static void purgeExpiredNonceUsesLocked(long now) {
        Iterator<Map.Entry<String, NonceUse>> it = NONCE_USES.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().expiresAt() >= now) {
                break;
            }
            it.remove();
        }
    }

    /**
     * 硬上限（2026-12-26 第三轮 C，审查 m-2）：条目数超过 {@link #NONCE_CACHE_MAX} 时淘汰最早记录的
     * 条目（FIFO）。被淘汰条目的 nonce 仍在 5 分钟 TTL 内 → 其历史 nc 重放窗口至多剩余 TTL；这是
     * 「有界内存 + 不因灌表而 DoS 所有新认证」之间的取舍（见设计文档 §11）。淘汰只发生在表满时，
     * 每次至多移除超出上限的条数（通常 1 条）→ 均摊 O(1)。
     */
    private static void evictNonceUsesToCapLocked() {
        if (NONCE_USES.size() <= NONCE_CACHE_MAX) {
            return;
        }
        Iterator<Map.Entry<String, NonceUse>> it = NONCE_USES.entrySet().iterator();
        while (NONCE_USES.size() > NONCE_CACHE_MAX && it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    /**
     * 供测试/诊断：当前 nonce 使用表条目数（始终 ≤ {@link #NONCE_CACHE_MAX}）。不参与认证逻辑。
     */
    public static int nonceUseTableSize() {
        synchronized (NONCE_LOCK) {
            return NONCE_USES.size();
        }
    }

    private static Map<String, String> parseAuthParams(String s) {
        Map<String, String> map = new LinkedHashMap<>();
        int i = 0;
        int n = s.length();
        while (i < n) {
            while (i < n && (s.charAt(i) == ',' || Character.isWhitespace(s.charAt(i)))) {
                i++;
            }
            if (i >= n) {
                break;
            }
            int eq = s.indexOf('=', i);
            if (eq < 0) {
                break;
            }
            String key = s.substring(i, eq).trim().toLowerCase(Locale.ROOT);
            i = eq + 1;
            while (i < n && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
            String value;
            if (i < n && s.charAt(i) == '"') {
                StringBuilder sb = new StringBuilder();
                i++;
                while (i < n) {
                    char c = s.charAt(i);
                    if (c == '\\' && i + 1 < n) {
                        sb.append(s.charAt(i + 1));
                        i += 2;
                        continue;
                    }
                    if (c == '"') {
                        i++;
                        break;
                    }
                    sb.append(c);
                    i++;
                }
                value = sb.toString();
            } else {
                int comma = s.indexOf(',', i);
                if (comma < 0) {
                    comma = n;
                }
                value = s.substring(i, comma).trim();
                i = comma;
            }
            map.put(key, value);
        }
        return map;
    }

    // ------------------------------------------------------------------
    // 挑战（WWW-Authenticate 值，不含头名）
    // ------------------------------------------------------------------

    /** 生成 401 挑战头值；不支持的 auth-method → null。 */
    public String challenge() {
        if (BASIC.equals(authMethod)) {
            return "Basic realm=\"" + escapeQuoted(realmName) + "\"";
        }
        if (DIGEST.equals(authMethod)) {
            // 2026-12-26：宣告 SHA-256 + auth/auth-int；仍接受显式 algorithm=MD5 / 缺省 algorithm 的旧客户端。
            // 2026-12-26 第三轮 G：宣告 userhash=true（RFC 7616 §3.4.4 SHOULD）→ 支持 userhash 的客户端可哈希
            // 用户名；不支持/忽略该参数的客户端照常使用明文 username（逐参数解析，不影响既有客户端）。
            // 服务端同时接受 MD5-sess / SHA-256-sess（客户端可选，不写入 challenge）。
            return "Digest realm=\"" + escapeQuoted(realmName) + "\", qop=\"auth,auth-int\", nonce=\""
                    + newNonce() + "\", opaque=\"" + opaque + "\", algorithm=SHA-256, userhash=true";
        }
        return null;
    }

    private static String escapeQuoted(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    // ------------------------------------------------------------------
    // 无状态 nonce（HMAC 签名 + 时间戳）
    // ------------------------------------------------------------------

    private static String newNonce() {
        long ts = System.currentTimeMillis();
        byte[] rand = new byte[8];
        RANDOM.nextBytes(rand);
        String raw = Long.toHexString(ts) + ":" + hex(rand);
        String mac = mac(raw);
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((raw + ":" + mac).getBytes(StandardCharsets.UTF_8));
    }

    private static boolean validNonce(String nonce) {
        return nonceTimestamp(nonce) >= 0L;
    }

    /**
     * 校验 nonce 的 MAC 与时间窗；合法 → 签发时间戳（毫秒），否则 -1。
     * 拆出时间戳供 nc 使用表的过期时间计算。
     */
    private static long nonceTimestamp(String nonce) {
        if (nonce == null || nonce.isEmpty()) {
            return -1L;
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(nonce), StandardCharsets.UTF_8);
            int last = decoded.lastIndexOf(':');
            if (last <= 0) {
                return -1L;
            }
            String raw = decoded.substring(0, last);
            String mac = decoded.substring(last + 1);
            if (!constantTimeEquals(mac(raw), mac)) {
                return -1L;
            }
            int colon = raw.indexOf(':');
            long ts = Long.parseLong(raw.substring(0, colon), 16);
            long now = System.currentTimeMillis();
            return now - ts <= NONCE_TTL_MS && ts <= now + 60_000L ? ts : -1L;
        } catch (RuntimeException e) {
            return -1L;
        }
    }

    /** nonce 使用表条目的过期时间（nonce 时间戳 + TTL + 60s 时钟偏差；解析失败 → 当前时间）。 */
    private static long nonceExpiresAt(String nonce) {
        long ts = nonceTimestamp(nonce);
        return ts < 0L ? System.currentTimeMillis() : ts + NONCE_TTL_MS + 60_000L;
    }

    private static String mac(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(raw.getBytes(StandardCharsets.UTF_8));
            md.update(SECRET);
            return hex(md.digest());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private void establish(Realm.User u, String type) {
        setIdentity(new RealmPrincipal(u.name()), u.roles(), type);
    }

    /**
     * 请求身份的<b>唯一</b>写入路径：容器管理认证与 JASPIC 回调都经此设置 principal/roles/authType。
     * principal == null → 匿名并清除 authType；type 为空时在已认证状态下保留既有 authType。
     */
    private void setIdentity(Principal newPrincipal, Set<String> newRoles, String type) {
        this.principal = newPrincipal;
        this.roles = newRoles == null ? Set.of() : Set.copyOf(newRoles);
        if (newPrincipal == null) {
            this.authType = null;
        } else if (type != null && !type.isEmpty()) {
            this.authType = type;
        }
    }

    private static boolean passwordMatches(String stored, String given) {
        if (stored == null || given == null) {
            return false;
        }
        return MessageDigest.isEqual(stored.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    static String md5Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            return hex(md.digest(s.getBytes(StandardCharsets.ISO_8859_1)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return hex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 按 DIGEST 算法对字符串求 hex：{@code SHA-256} → UTF-8 字节的 SHA-256；否则 MD5（ISO-8859-1，RFC 2617 兼容）。
     */
    private static String hashHex(String algorithm, String s) {
        return "SHA-256".equals(algorithm) ? sha256Hex(s) : md5Hex(s);
    }

    /** 按 DIGEST 算法对原始实体体字节求 hex（auth-int 的 H(entity-body)；与字符串编码无关）。 */
    private static String hashHex(String algorithm, byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256".equals(algorithm) ? "SHA-256" : "MD5");
            return hex(md.digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }

    /** 供测试/诊断：当前声明角色（只读）。 */
    public Set<String> declaredRoles() {
        return declaredRoles;
    }
}
