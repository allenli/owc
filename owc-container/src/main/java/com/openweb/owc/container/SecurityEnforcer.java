package com.openweb.owc.container;

import java.io.IOException;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.servlet.ApplicationContextImpl;
import com.openweb.owc.servlet.RequestData;
import com.openweb.owc.servlet.RequestImpl;
import com.openweb.owc.servlet.ResponseImpl;
import com.openweb.owc.servlet.ServletRegistrationImpl;
import com.openweb.owc.servlet.security.SecurityContext;

/**
 * 容器管理认证的约束求值与执行（OWC-DESIGN-014，2026-12-25）。
 *
 * <p>在 {@link ContainerAdapter#service} 中、Filter 链/Servlet 之前调用：
 * 尝试以 {@code Authorization} 头认证（或 CLIENT-CERT 的 TLS 对端证书认证）→ 按
 * {@code <security-constraint>} 判定 → 按 JSR-250 {@code @RolesAllowed} / {@code @DenyAll} /
 * {@code @PermitAll}（2026-12-26）判定 → 401（挑战）/ 403。</p>
 *
 * <p><b>JSR-250 与 URL 约束的合并语义</b>：{@code <security-constraint>} / {@code @ServletSecurity}
 * 是容器级 URL 约束，先按既有规则判定；JSR-250 注解是叠加在目标 Servlet（类/方法）上的第二层授权，
 * 两层取<b>交集</b>（最严格）：任一拒绝即拒绝。因此 {@code @PermitAll} 只覆盖类级的 JSR-250 注解，
 * <b>不会</b>放行被 URL 约束拒绝的请求；{@code @RolesAllowed} 也不会放宽 URL 约束的角色要求。</p>
 */
final class SecurityEnforcer {

    private static final Logger LOG = LoggerFactory.getLogger(SecurityEnforcer.class);

    private SecurityEnforcer() {
    }

    /** 为请求创建认证上下文（每请求一个；realm 可为 null → 无法登录）。 */
    static SecurityContext newContext(StandardContext context) {
        LoginConfig lc = context.loginConfig();
        String method = lc != null && !lc.authMethod().isEmpty() ? lc.authMethod() : SecurityContext.BASIC;
        String realmName = lc != null && !lc.realmName().isEmpty() ? lc.realmName() : "OWC";
        String formLogin = lc == null ? "" : lc.formLoginPage();
        String formError = lc == null ? "" : lc.formErrorPage();
        return new SecurityContext(context.realm(), method, realmName, context.securityRoleSet(),
                formLogin, formError);
    }

    /**
     * Jakarta Authentication Servlet profile：该请求是否「需要认证」（用于 MessageInfo map 的
     * {@code jakarta.security.auth.message.MessagePolicy.isMandatory} 以及 request MessagePolicy）。
     *
     * <p>与 {@link #enforce} 的 URL 约束判定同源：任一匹配当前 path+method 的 security-constraint
     * （含 {@code @ServletSecurity} 扫描/程序化注册产物）带非空 auth-constraint → true。
     * 空 auth-constraint（deny-all）不要求认证（直接拒绝），不视为 mandatory。静态资源同样适用。</p>
     */
    static boolean requiresAuthentication(StandardContext context, RequestImpl request) {
        // P2-3：与 enforce 共用 ConstraintMatch.evaluate 的单一匹配结果（不再重写约束谓词）。
        return ConstraintMatch.evaluate(context.securityConstraints(), pathWithinContext(request),
                request.getMethod()).requiresAuthentication();
    }

    /**
     * 执行安全约束。返回 true = 继续处理请求；false = 已写入 401/403/302（调用方不得再 invoke 应用）。
     *
     * @param target 请求映射到的目标 Servlet（可为 null：无 Servlet 匹配，例如仅 Filter 接管）
     */
    static boolean enforce(StandardContext context, RequestImpl request, ResponseImpl response,
                           SecurityContext sec, Wrapper target) throws IOException {
        // JASPIC 模式：认证由 ServerAuthModule 完成（validateRequest 已由 JaspicSupport 在进入本方法前调用），
        // 不再执行容器管理认证（BASIC/DIGEST/FORM/CLIENT-CERT 的 Authorization 解析与会话恢复），
        // 仅继续执行 <security-constraint>/@ServletSecurity URL 约束 + JSR-250 授权（使用 JASPIC 身份）。
        if (!sec.isJaspic()) {
            // 0) 若请求带 Authorization 头，先尝试认证（无效凭据不直接报错，交由约束判定）
            String authorization = request.getHeader("Authorization");
            if (authorization != null) {
                // DIGEST auth-int（2026-12-26）需要请求实体体原始字节：非流式请求体已由连接器整包缓冲
                // （RequestData.body() 直接返回缓存，不消费、不影响 Servlet 读取）；流式请求体（HTTP/1.1
                // multipart 流式）尚未物化 → 传 null，auth-int 明确拒绝（401），qop=auth 不受影响。
                byte[] entityBody = null;
                if (SecurityContext.DIGEST.equals(sec.authMethod())) {
                    RequestData data = request.data();
                    if (data != null && !data.hasStreamingBody()) {
                        entityBody = data.body();
                    }
                }
                SecurityContext.HeaderAuthResult authResult = sec.tryHeaderAuthDetailed(
                        authorization, request.getMethod(), authTarget(request), entityBody);
                // 2026-12-26 第三轮 G：DIGEST 认证成功 → Authentication-Info 响应头（RFC 7616 §3.5：
                // nextnonce / qop / rspauth / cnonce / nc）。BASIC / 失败 → 不发该头。
                if (authResult.authenticated() && authResult.authenticationInfo() != null) {
                    response.setHeader("Authentication-Info", authResult.authenticationInfo());
                }
            }
            // 0a) CLIENT-CERT（2026-12-26）：TLS 对端证书（ContainerAdapter 填充的请求属性）CN → 用户名。
            //     证书信任链已由 TLS 层（tls.trustStore + clientAuth=want|need）校验；所有路径（含未约束）都建立身份。
            if (SecurityContext.CLIENT_CERT.equals(sec.authMethod()) && !sec.isAuthenticated()) {
                Object certs = request.getAttribute(SecurityContext.X509_CERTIFICATE_ATTR);
                if (certs instanceof X509Certificate[] chain) {
                    sec.tryClientCertAuth(chain);
                }
            }
            // 0b) FORM 登录（2026-12-25）：会话身份恢复 + j_security_check 处理
            if (SecurityContext.FORM.equals(sec.authMethod())) {
                if (!sec.isAuthenticated()) {
                    HttpSession session = request.getSession(false);
                    Object savedUser = session == null ? null : session.getAttribute(SecurityContext.FORM_USER_ATTR);
                    if (savedUser instanceof String u && !u.isBlank()) {
                        if (!sec.loginFromSession(u)) {
                            session.removeAttribute(SecurityContext.FORM_USER_ATTR);
                        }
                    }
                }
                if ("/j_security_check".equals(pathWithinContext(request))) {
                    handleFormCheck(request, response, sec);
                    return false;
                }
            }
        }

        // 1) 容器级 URL 约束（<security-constraint> / @ServletSecurity 扫描产物）
        //    P2-3：与 requiresAuthentication 共用 ConstraintMatch.evaluate 的单一匹配结果。
        ConstraintMatch match = ConstraintMatch.evaluate(context.securityConstraints(),
                pathWithinContext(request), request.getMethod());
        // 1.0) 2026-12-26 R6 审查 M3：<deny-uncovered-http-methods/>（Servlet 6.0 §13.8.4）。
        //      取「最佳匹配 URL pattern」上适用于该 pattern 的约束并集，若请求方法未被任何约束覆盖
        //      （http-method / http-method-omission / 无方法=全部），一律 403（匿名/已认证均拒绝）。
        if (match.denyUncovered()) {
            deny(response, HttpServletResponse.SC_FORBIDDEN);
            return false;
        }
        if (match.matched()) {
            // 1a) 传输保证：CONFIDENTIAL / INTEGRAL 要求 TLS；明文 → 403
            if (match.transport() != SecurityConstraint.TransportGuarantee.NONE && !request.isSecure()) {
                deny(response, HttpServletResponse.SC_FORBIDDEN);
                return false;
            }
            if (match.requiresAuth()) {
                // 1b) 需要认证（空 auth-constraint = 拒绝所有：匿名挑战 / 已认证 403）
                if (match.denyAll()) {
                    if (sec.isAuthenticated() || sec.isJaspic()) {
                        // JASPIC 模式：空 auth-constraint 是「拒绝所有」→ 匿名请求也必须 403；
                        // 不得走 challenge() 抢发容器管理的 401/WWW-Authenticate（挑战由 SAM 负责，
                        // 与 unauthenticated() 的 sec.isJaspic() 分支及设计 §7 一致）。
                        deny(response, HttpServletResponse.SC_FORBIDDEN);
                    } else {
                        challenge(response, sec);
                    }
                    return false;
                }
                if (!sec.isAuthenticated()) {
                    unauthenticated(request, response, sec);
                    return false;
                }
                // 1c) 已认证：角色判定（Servlet 6.0 §13.8.2）
                //     "**" = 任意已认证用户（与角色无关）；"*" = 部署描述符声明的全部角色名并集
                //     （用户须至少持有其中一个已声明角色；无角色用户 / 未声明任何角色 → 不通过）。
                boolean roleOk = false;
                Set<String> allowedRoles = match.allowedRoles();
                if (allowedRoles.contains("**")) {
                    roleOk = true; // 已认证（前面已检查）即通过
                } else {
                    Set<String> userRoles = sec.roles();
                    Set<String> declaredRoles = context.securityRoleSet();
                    for (String role : allowedRoles) {
                        if ("*".equals(role)) {
                            for (String declared : declaredRoles) {
                                if (userRoles.contains(declared)) {
                                    roleOk = true;
                                    break;
                                }
                            }
                        } else if (userRoles.contains(role)) {
                            roleOk = true;
                        }
                        if (roleOk) {
                            break;
                        }
                    }
                }
                if (!roleOk) {
                    deny(response, HttpServletResponse.SC_FORBIDDEN);
                    return false;
                }
            }
        }
        // 2) JSR-250 注解层（2026-12-26）：@RolesAllowed / @DenyAll / @PermitAll（目标 Servlet 类/方法）
        //    M-3：metadata-complete="true" → 该层整体跳过（URL 约束已在上方按原逻辑执行）。
        return enforceJsr250(context, request, response, sec, target);
    }

    /**
     * 派发目标（forward / include / error-page / AsyncContext.dispatch）的 JSR-250 重算
     * （2026-12-26 第三轮 M-1，P2 审查 M-1）。由 {@link StandardContext#dispatch} 在调用目标 Servlet/Filter
     * 链之前调用；只重算 JSR-250 注解层（{@code <security-constraint>} / {@code @ServletSecurity} 仍按
     * 原始请求 URI 在初始 REQUEST 上判定，不在派发目标上重算）。
     *
     * <p>安全语义：@RolesAllowed / @DenyAll / @PermitAll 是<b>目标 Servlet</b> 的方法级授权，因此每次派发到
     * 目标都要重算（方法级优先于类级）。角色判定使用<b>原始认证身份</b>（不用外层 Servlet 的 run-as；
     * run-as 不得授予目标访问权），并应用<b>目标 Servlet</b> 的 {@code <security-role-ref>} 映射。
     * 拒绝时：未认证 → 按认证方式走既有 challenge（BASIC/DIGEST 401、FORM 302 登录页并保存原始
     * request-target、CLIENT-CERT 401）；已认证角色不足 / @DenyAll → 403；@PermitAll → 放行。
     * 目标 Servlet 的 service 不会被调用。</p>
     *
     * <p>响应已提交 / 已进入 HTTP/2 流式输出时无法改状态：不写 401/403（仅 WARN 记录），同样不调用目标
     * （安全拒绝仍成立）。</p>
     *
     * <p>无认证上下文（{@code request.securityContext() == null}，例如未经 {@link ContainerAdapter#service}
     * 的容器内部直接派发/单测）→ 不改变既有行为。{@code metadata-complete="true"} → 跳过（M-3）。</p>
     */
    static boolean enforceDispatchTarget(StandardContext context, RequestImpl request, ResponseImpl response,
                                         Wrapper target) throws IOException {
        if (context.isMetadataComplete()) {
            return true;
        }
        SecurityContext sec = request.securityContext();
        if (sec == null) {
            return true;
        }
        return enforceJsr250(context, request, response, sec, target);
    }

    // ------------------------------------------------------------------
    // 未认证处理（URL 约束与 JSR-250 共用）
    // ------------------------------------------------------------------

    /**
     * 未认证请求按认证方式走既有 challenge：FORM → 保存原始 request-target + 302 登录页；
     * CLIENT-CERT → 401（无 WWW-Authenticate）；BASIC / DIGEST → 401 + challenge；不支持的机制 → 403。
     */
    private static void unauthenticated(RequestImpl request, ResponseImpl response, SecurityContext sec)
            throws IOException {
        if (response.isCommitted() || response.isStreamingActive()) {
            // 派发目标重算（M-1）：响应已提交/已流式输出 → 无法写 401/302；仅记录，调用方不调用目标。
            LOG.warn("Unauthenticated access to dispatch target rejected without challenge: response already "
                    + "committed/streaming (target not invoked)");
            return;
        }
        if (sec.isJaspic()) {
            // JASPIC 模式：SAM 已返回 SUCCESS 但未建立身份（或身份不足）→ 容器不得抢先发
            // BASIC/DIGEST/FORM 挑战（挑战由 SAM 负责）；直接拒绝访问（403）。
            deny(response, HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        if (SecurityContext.FORM.equals(sec.authMethod())) {
            String loginPage = sec.formLoginPage();
            if (loginPage == null || loginPage.isBlank() || loginPage.equals(pathWithinContext(request))) {
                deny(response, HttpServletResponse.SC_FORBIDDEN); // 未配置 form-login-page（或登录页自身受约束）→ 403
                return;
            }
            HttpSession session = request.getSession(true);
            if (session != null) {
                session.setAttribute(SecurityContext.FORM_SAVED_REQUEST_ATTR,
                        savedRequestTarget(request));
            }
            redirect(request, response, loginPage);
            return;
        }
        if (!sec.supportsChallenge()) {
            deny(response, HttpServletResponse.SC_FORBIDDEN); // 不支持的 auth-method
            return;
        }
        challenge(response, sec);
    }

    /**
     * FORM 登录成功后回跳的 request-target：初始 REQUEST 沿用既有（{@code getRequestURI()[?query]}）；
     * 派发目标（forward/include/error/async）重算触发登录时，requestURI 已是目标路径，因此改用原始
     * request-target（{@link RequestData#rawRequestTarget()}，即原始请求行 target）→ 登录后回到用户最初
     * 请求的入口 URL（而不是被派发到的目标路径）。
     */
    private static String savedRequestTarget(RequestImpl request) {
        if (request.getDispatcherType() != null && request.getDispatcherType() != DispatcherType.REQUEST) {
            RequestData data = request.data();
            if (data != null) {
                String raw = data.rawRequestTarget();
                if (isSafeLocalRedirectTarget(raw)) {
                    return raw;
                }
                // 2026-12-26 第三轮审查 B-1（开放重定向）：原始 request-target 可能是 `//evil.example/x`
                // （浏览器按 scheme-relative 解析 → 跳外站）或 absolute-form；此时回退「原始请求（规范化）路径 + query」。
                String uri = data.requestURI();
                String q = data.queryString();
                if (uri != null && !uri.isEmpty()) {
                    String target = q == null || q.isEmpty() ? uri : uri + "?" + q;
                    if (isSafeLocalRedirectTarget(target)) {
                        return target;
                    }
                }
            }
        }
        String uri = request.getRequestURI();
        String q = request.getQueryString();
        String target = q == null || q.isEmpty() ? uri : uri + "?" + q;
        return isSafeLocalRedirectTarget(target) ? target : null;
    }

    /**
     * 仅接受**单 `/` 开头**的站内 origin-form 路径作为登录后回跳（拒绝 `//` scheme-relative、absolute-form、
     * 反斜杠、CR/LF/NUL）。2026-12-26 第三轮审查 B-1。
     */
    private static boolean isSafeLocalRedirectTarget(String target) {
        if (target == null || target.isEmpty() || target.charAt(0) != '/') {
            return false;
        }
        if (target.length() > 1 && target.charAt(1) == '/') {
            return false;
        }
        return target.indexOf('\\') < 0 && target.indexOf('\r') < 0
                && target.indexOf('\n') < 0 && target.indexOf('\0') < 0;
    }

    // ------------------------------------------------------------------
    // JSR-250：@RolesAllowed / @DenyAll / @PermitAll（2026-12-26）
    // ------------------------------------------------------------------

    private static final int ACCESS_NONE = 0;
    private static final int ACCESS_PERMIT = 1;
    private static final int ACCESS_DENY = 2;
    private static final int ACCESS_ROLES = 3;
    private static final AccessDecision NONE = new AccessDecision(ACCESS_NONE, List.of());
    private static final AccessDecision PERMIT = new AccessDecision(ACCESS_PERMIT, List.of());
    private static final AccessDecision DENY = new AccessDecision(ACCESS_DENY, List.of());

    /**
     * JSR-250 访问决策。{@code kind}：NONE（无注解）/ PERMIT（@PermitAll）/ DENY（@DenyAll 或空角色列表）/
     * ROLES（{@code @RolesAllowed} 的非空角色名列表）。
     */
    private record AccessDecision(int kind, List<String> roles) {
    }

    /**
     * JSR-250 注解层求值（在 URL 约束通过之后）。
     *
     * <p>注解定位：目标 Servlet 类 = 映射 Wrapper 的 {@code ServletRegistration} 声明的类（程序化实例注册则取实例的
     * 类；不提前实例化/初始化 Servlet）。HTTP 方法 → 处理器方法（{@code doGet}/{@code doPost}/…，{@code HEAD}
     * 在 {@code doHead} 无注解时回退 {@code doGet}；其它方法 → {@code doXxx}）；另检查被覆写的
     * {@code service(HttpServletRequest, HttpServletResponse)} 与 {@code service(ServletRequest, ServletResponse)}。
     * 优先级：{@code doXxx} > 具体 {@code service} > 通用 {@code service} > 类级（沿父类链）；**方法级注解优先于类级**
     * （方法上的 {@code @PermitAll} 可覆盖类上的 {@code @RolesAllowed}/{@code @DenyAll}，反之亦然）。同一元素上多个
     * 注解同时出现时取最严格：{@code @DenyAll} > {@code @RolesAllowed} > {@code @PermitAll}。
     *
     * <p>角色判定复用 {@code request.isUserInRole(role)} 的语义（含<b>目标</b> Servlet 的
     * {@code <security-role-ref>} 映射；见 {@link #hasRole}）。M-1 起该层对初始 REQUEST 目标与每次派发
     * 目标（forward/include/error/async）都执行；<b>M-3：{@code metadata-complete="true"} 时整层跳过</b>：
     * <ul>
     *   <li>{@code @RolesAllowed} 非空列表：未认证 → 按认证方式 challenge（BASIC/DIGEST 401、FORM 302 登录页、
     *       CLIENT-CERT 401 无挑战头）；已认证但不在任一角色 → 403；</li>
     *   <li>角色名 {@code "*"}：Servlet 规范规定 {@code isUserInRole("*")} 恒 false、{@code "*"} 在 rolesAllowed 中
     *       无特殊含义 → 实际拒绝所有（匿名先 401 挑战）；任意已认证用户用 {@code "**"}（既有语义：已认证且应用未
     *       声明 {@code "**"} 角色）；</li>
     *   <li>空角色列表 {@code @RolesAllowed({})}：无角色被允许，等同 {@code @DenyAll} → 403（匿名也 403，不发挑战）；</li>
     *   <li>{@code @DenyAll}：无论是否认证一律 403；{@code @PermitAll}：注解层放行（URL 约束仍生效）。</li>
     * </ul>
     */
    private static boolean enforceJsr250(StandardContext context, RequestImpl request, ResponseImpl response,
                                         SecurityContext sec, Wrapper target) throws IOException {
        if (context.isMetadataComplete()) {
            // M-3（2026-12-26 第三轮）：web.xml metadata-complete="true" → 忽略全部 JSR-250 注解
            // （@RolesAllowed / @DenyAll / @PermitAll）；<security-constraint> / @ServletSecurity 的 URL 约束
            // 已在调用方按原逻辑执行，不受影响。
            return true;
        }
        Class<?> servletClass = targetServletClass(target);
        if (servletClass == null) {
            return true;
        }
        AccessDecision decision = resolveJsr250(servletClass, request.getMethod());
        if (decision == null || decision.kind() == ACCESS_NONE || decision.kind() == ACCESS_PERMIT) {
            return true;
        }
        if (decision.kind() == ACCESS_DENY) {
            deny(response, HttpServletResponse.SC_FORBIDDEN);
            return false;
        }
        // ACCESS_ROLES
        if (!sec.isAuthenticated()) {
            unauthenticated(request, response, sec);
            return false;
        }
        for (String role : decision.roles()) {
            if (hasRole(context, target, sec, role)) {
                return true;
            }
        }
        deny(response, HttpServletResponse.SC_FORBIDDEN);
        return false;
    }

    /**
     * JSR-250 角色判定（2026-12-26 第三轮 M-1）：先按<b>目标 Servlet</b> 的 {@code <security-role-ref>}
     * 做 role-name → role-link 映射（查目标 Context 的 role-ref 表；与 {@code request.isUserInRole} 的映射
     * 规则一致：映射存在即用 role-link，空 link → false），再查原始 {@link SecurityContext} 的身份角色。
     *
     * <p>派发目标重算时不能直接用 {@code request.isUserInRole}：a) named dispatch 不更新当前
     * {@code servletName} → 会取到外层 Servlet 的 role-ref；b) 外层 Servlet 的 {@code run-as} 作用域在
     * forward/include 期间仍生效 → 会把 run-as 角色带入目标授权判定（run-as 不得授予受保护目标访问权）。
     * 初始 REQUEST 时 run-as 尚未生效、servletName 已是目标 → 与旧实现（{@code request.isUserInRole}）等价。</p>
     */
    private static boolean hasRole(StandardContext context, Wrapper target, SecurityContext sec, String role) {
        if (role == null || "*".equals(role) || "**".equals(role)) {
            return sec.isUserInRole(role);
        }
        ApplicationContextImpl sc = context == null ? null : context.servletContext();
        String servletName = target == null ? null : target.servletName();
        Map<String, String> refs = sc == null || servletName == null || servletName.isEmpty()
                ? null : sc.servletRoleRefs(servletName);
        if (refs != null && refs.containsKey(role)) {
            String link = refs.get(role);
            return link != null && !link.isEmpty() && sec.isUserInRole(link);
        }
        return sec.isUserInRole(role);
    }

    /** 目标 Servlet 类（不触发实例化/init）：StandardWrapper 的注册信息；无法确定 → null。 */
    private static Class<?> targetServletClass(Wrapper target) {
        if (target instanceof StandardWrapper sw) {
            ServletRegistrationImpl reg = sw.registration();
            if (reg != null) {
                if (reg.servletClass() != null) {
                    return reg.servletClass();
                }
                if (reg.servletInstance() != null) {
                    return reg.servletInstance().getClass();
                }
            }
        }
        return null;
    }

    /** 解析目标 Servlet 对 HTTP 方法的 JSR-250 访问决策；null = 无注解（放行）。 */
    private static AccessDecision resolveJsr250(Class<?> servletClass, String httpMethod) {
        Class<?>[] httpParams = {HttpServletRequest.class, HttpServletResponse.class};
        Class<?>[] genericParams = {ServletRequest.class, ServletResponse.class};
        // 1) HTTP 方法处理器 doXxx（最具体）
        String doName = doMethodName(httpMethod);
        if (doName != null) {
            AccessDecision d = methodDecision(servletClass, doName, httpParams);
            if (d != null) {
                return d;
            }
            if ("HEAD".equalsIgnoreCase(httpMethod)) {
                // HttpServlet.doHead 默认委派 doGet → doHead 未标注时沿用 doGet 的约束
                d = methodDecision(servletClass, "doGet", httpParams);
                if (d != null) {
                    return d;
                }
            }
        }
        // 2) 被覆写的 service(HttpServletRequest, HttpServletResponse)
        AccessDecision d = methodDecision(servletClass, "service", httpParams);
        if (d != null) {
            return d;
        }
        // 3) service(ServletRequest, ServletResponse)
        d = methodDecision(servletClass, "service", genericParams);
        if (d != null) {
            return d;
        }
        // 4) 类级（沿继承链）
        for (Class<?> c = servletClass; c != null && c != Object.class; c = c.getSuperclass()) {
            AccessDecision cd = annotationDecision(c);
            if (cd != null) {
                return cd;
            }
        }
        return null;
    }

    /** HTTP 方法 → HttpServlet 处理器方法名（GET→doGet、…；其它方法如 PATCH→doPatch）。 */
    private static String doMethodName(String httpMethod) {
        if (httpMethod == null || httpMethod.isEmpty()) {
            return null;
        }
        String m = httpMethod.toUpperCase(Locale.ROOT);
        return switch (m) {
            case "GET" -> "doGet";
            case "HEAD" -> "doHead";
            case "POST" -> "doPost";
            case "PUT" -> "doPut";
            case "DELETE" -> "doDelete";
            case "OPTIONS" -> "doOptions";
            case "TRACE" -> "doTrace";
            default -> "do" + Character.toUpperCase(m.charAt(0)) + m.substring(1).toLowerCase(Locale.ROOT);
        };
    }

    /**
     * 沿类继承链查找 {@code name(params)} 方法上的 JSR-250 注解——**到第一个声明该方法的类即止**。
     *
     * <p>2026-12-26 P2 审查 B-1：JSR-250/EJB 方法注解**不被覆写继承**——子类 override 了方法但未加注解时，
     * 不得沿用父类同名方法的注解（否则父类 {@code @PermitAll} 会绕过子类类级 {@code @RolesAllowed}，或
     * 子类类级 {@code @DenyAll} 会被父类方法注解绕过）。因此：声明该方法的类有注解 → 采用；无注解 →
     * 返回 {@code null}（回落到 service/类级判定），不再上溯父类同名方法。仅当子类**未声明**该方法（真正继承
     * 父类方法）时才使用父类方法上的注解。</p>
     */
    private static AccessDecision methodDecision(Class<?> servletClass, String name, Class<?>... params) {
        for (Class<?> c = servletClass; c != null && c != Object.class; c = c.getSuperclass()) {
            Method m;
            try {
                m = c.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException | SecurityException ignored) {
                continue; // 该方法在该层未声明 → 继续向父类查找（继承方法）
            }
            return annotationDecision(m); // 声明即止：无注解 → null（不得上溯父类同名方法）
        }
        return null;
    }

    /** 读取一个元素（类或方法）上的 JSR-250 注解；同时出现多个时最严格优先：DenyAll > RolesAllowed > PermitAll。 */
    private static AccessDecision annotationDecision(AnnotatedElement element) {
        if (element.isAnnotationPresent(DenyAll.class)) {
            return DENY;
        }
        RolesAllowed rolesAllowed = element.getAnnotation(RolesAllowed.class);
        if (rolesAllowed != null) {
            String[] roles = rolesAllowed.value();
            if (roles == null || roles.length == 0) {
                return DENY; // 空角色列表：无角色允许（JSR-250 仅定义「角色名列表」；按最严格 = 拒绝所有）
            }
            return new AccessDecision(ACCESS_ROLES, List.of(roles));
        }
        if (element.isAnnotationPresent(PermitAll.class)) {
            return PERMIT;
        }
        return null;
    }

    // ------------------------------------------------------------------
    // FORM / 挑战 / 工具
    // ------------------------------------------------------------------

    /**
     * FORM 的 {@code /j_security_check} 处理（Servlet 6.0 §14.4）：校验 {@code j_username}/{@code j_password}
     * → 成功：写会话身份并 302 回跳保存的原始请求；失败：302 到 {@code form-error-page}。
     */
    private static void handleFormCheck(RequestImpl request, ResponseImpl response, SecurityContext sec)
            throws IOException {
        String contextPath = request.getContextPath() == null ? "" : request.getContextPath();
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            redirect(request, response, sec.formLoginPage());
            return;
        }
        boolean hadSession = request.getSession(false) != null;
        HttpSession session = request.getSession(true);
        boolean freshLogin = false;
        if (!sec.isAuthenticated()) {
            String user = request.getParameter("j_username");
            String pass = request.getParameter("j_password");
            boolean ok = user != null && pass != null && sec.login(user, pass);
            if (!ok) {
                sec.logout();
                String errorPage = sec.formErrorPage();
                if (errorPage == null || errorPage.isBlank()) {
                    response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                } else {
                    redirect(request, response, errorPage);
                }
                return;
            }
            freshLogin = true;
        }
        if (freshLogin && hadSession) {
            // session fixation 防护（2026-12-26）：登录成功更换会话 ID（同一会话对象 → 属性/登录态保留；旧 ID 失效）。
            // 仅当登录前已有会话时更换：新建会话的 ID 本身即随机（且 changeSessionId 会再发一次 Set-Cookie）。
            request.changeSessionId();
        }
        Object saved = session == null ? null : session.getAttribute(SecurityContext.FORM_SAVED_REQUEST_ATTR);
        if (session != null) {
            session.setAttribute(SecurityContext.FORM_USER_ATTR, sec.getRemoteUser());
            session.removeAttribute(SecurityContext.FORM_SAVED_REQUEST_ATTR);
        }
        // saved 是原始 request-target（已含 contextPath，如 /ctx/secure/x?q=1）→ 302；否则回上下文根
        // 2026-12-26 第三轮审查 B-1：写 Location 前再做站内路径校验（防 `//evil` scheme-relative 开放重定向）
        String target = saved instanceof String s && isSafeLocalRedirectTarget(s) ? s : null;
        if (target == null) {
            target = (contextPath == null ? "" : contextPath) + "/";
        }
        // Servlet 6.0 §5.5 / TCK secform：FORM 登录后的 302 Location 必须为绝对 URL（TCK 客户端按 URL 解析
        // Location，相对路径会触发 MalformedURLException: no protocol）。sendRedirect 会按 scheme/host/port
        // 与 context path 构造绝对 Location。
        response.sendRedirect(target);
    }

    /** 重定向到上下文内页面（{@code page} 为 web.xml 的 form-login-page/form-error-page 等，须以 / 开头）。 */
    private static void redirect(RequestImpl request, ResponseImpl response, String page) throws IOException {
        String contextPath = request.getContextPath() == null ? "" : request.getContextPath();
        // FORM challenge / j_security_check 失败回错误页同样输出绝对 Location（见 handleFormCheck 注释）。
        response.sendRedirect(contextPath + page);
    }

    private static void challenge(ResponseImpl response, SecurityContext sec) throws IOException {
        if (response.isCommitted() || response.isStreamingActive()) {
            // 派发目标重算（M-1）：响应已提交/已流式输出 → 无法写 WWW-Authenticate + 401；仅记录，不调用目标。
            LOG.warn("Authentication challenge for dispatch target cannot be sent: response already "
                    + "committed/streaming (target not invoked)");
            return;
        }
        if (SecurityContext.CLIENT_CERT.equals(sec.authMethod())) {
            // CLIENT-CERT（2026-12-26）：无 WWW-Authenticate scheme；未认证直接 401
            deny(response, HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        String challenge = sec.challenge();
        if (challenge == null) {
            deny(response, HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        response.setHeader("WWW-Authenticate", challenge);
        response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
    }

    private static void deny(ResponseImpl response, int status) throws IOException {
        if (response.isCommitted() || response.isStreamingActive()) {
            // 派发目标重算（M-1）：已提交/已流式输出 → 写不了 403/401；仅记录（安全拒绝 = 不调用目标）。
            LOG.warn("Security rejection ({}) for dispatch target cannot be written: response already "
                    + "committed/streaming (target not invoked)", status);
            return;
        }
        response.sendError(status);
    }

    private static String authTarget(RequestImpl request) {
        // 2026-12-26 P2 审查 M-2：DIGEST 的 uri 必须与客户端 request-target 原样比较（RPC 7616：Request-URI
        // from Request-Line）。getRequestURI() 是规范化/解码后的路径（%xx 解码、dot-segment 折叠），
        // 含 %xx / dot-segment / // 的受限路径会因此 401。优先使用原始 request-target。
        RequestData data = request.data();
        if (data != null) {
            String raw = data.rawRequestTarget();
            if (raw != null && !raw.isEmpty()) {
                return raw;
            }
        }
        String uri = request.getRequestURI();
        String q = request.getQueryString();
        return q == null || q.isEmpty() ? uri : uri + "?" + q;
    }

    private static String pathWithinContext(RequestImpl request) {
        // S-11：getRequestURI() 已是原始（未解码/未规范化）request-target path；URL 约束匹配与
        // /j_security_check 判定必须继续使用解码/规范化后的派发路径（与映射同源），避免约束绕过。
        String uri = request.decodedRequestURI();
        String cp = request.getContextPath();
        if (uri == null || uri.isEmpty()) {
            return "/";
        }
        if (cp != null && !cp.isEmpty() && uri.startsWith(cp)) {
            String p = uri.substring(cp.length());
            return p.isEmpty() ? "/" : p;
        }
        return uri;
    }
}
