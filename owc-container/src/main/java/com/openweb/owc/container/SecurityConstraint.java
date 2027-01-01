package com.openweb.owc.container;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * {@code <security-constraint>} 运行时模型（OWC-DESIGN-014，2026-12-25）。
 *
 * <p>由 {@code HostDeployer} 从 web.xml 定义转换而来；判定在 {@link SecurityEnforcer}。</p>
 */
public final class SecurityConstraint {

    /** {@code <user-data-constraint><transport-guarantee>}。 */
    public enum TransportGuarantee {
        NONE, INTEGRAL, CONFIDENTIAL;

        public static TransportGuarantee parse(String text) {
            if (text == null || text.isBlank()) {
                return NONE;
            }
            try {
                return valueOf(text.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return NONE;
            }
        }
    }

    private final List<String> urlPatterns;
    private final Set<String> httpMethods;
    private final Set<String> httpMethodOmissions;
    private final boolean authConstrained;
    private final Set<String> roles;
    private final TransportGuarantee transportGuarantee;
    /** 仅作 {@code <deny-uncovered-http-methods/>} 标记（2026-12-26 R6 审查 M3）；不参与普通 URL 约束匹配。 */
    private final boolean denyUncoveredMarker;

    public SecurityConstraint(List<String> urlPatterns, Set<String> httpMethods, Set<String> httpMethodOmissions,
                              boolean authConstrained, Set<String> roles, TransportGuarantee transportGuarantee) {
        this(urlPatterns, httpMethods, httpMethodOmissions, authConstrained, roles, transportGuarantee, false);
    }

    private SecurityConstraint(List<String> urlPatterns, Set<String> httpMethods, Set<String> httpMethodOmissions,
                               boolean authConstrained, Set<String> roles, TransportGuarantee transportGuarantee,
                               boolean denyUncoveredMarker) {
        this.urlPatterns = urlPatterns == null ? List.of() : List.copyOf(urlPatterns);
        this.httpMethods = httpMethods == null ? Set.of() : Set.copyOf(httpMethods);
        this.httpMethodOmissions = httpMethodOmissions == null ? Set.of() : Set.copyOf(httpMethodOmissions);
        this.authConstrained = authConstrained;
        this.roles = roles == null ? Set.of() : Set.copyOf(roles);
        this.transportGuarantee = transportGuarantee == null ? TransportGuarantee.NONE : transportGuarantee;
        this.denyUncoveredMarker = denyUncoveredMarker;
    }

    /**
     * {@code <deny-uncovered-http-methods/>} 标记（2026-12-26 R6 审查 M3）。由部署器在声明该标志时
     * 加入 Context 的约束列表；{@link SecurityEnforcer} 识别后对「最匹配 URL pattern 上未被任何约束覆盖」
     * 的 HTTP 方法返回 403。
     */
    public static SecurityConstraint denyUncoveredMarker() {
        return new SecurityConstraint(List.of(), Set.of(), Set.of(), false, Set.of(), TransportGuarantee.NONE, true);
    }

    public boolean isDenyUncoveredMarker() {
        return denyUncoveredMarker;
    }

    public List<String> urlPatterns() {
        return urlPatterns;
    }

    public Set<String> httpMethods() {
        return httpMethods;
    }

    public Set<String> httpMethodOmissions() {
        return httpMethodOmissions;
    }

    /** 是否出现 {@code <auth-constraint>}（出现但无 role-name → 拒绝所有角色）。 */
    public boolean authConstrained() {
        return authConstrained;
    }

    /**
     * 允许的角色（Servlet 6.0 §13.8.2）：{@code "**"} = 任意已认证用户（与角色无关）；
     * {@code "*"} = 部署描述符中声明的全部角色名（用户须至少持有其中一个声明角色）。
     */
    public Set<String> roles() {
        return roles;
    }

    public TransportGuarantee transportGuarantee() {
        return transportGuarantee;
    }

    /** 该约束是否覆盖给定「上下文内路径 + HTTP 方法」。 */
    public boolean matches(String pathWithinContext, String method) {
        if (!matchesMethod(method)) {
            return false;
        }
        return matchesUrl(pathWithinContext);
    }

    /** 该约束的任一 {@code <url-pattern>} 是否匹配路径（不考虑 HTTP 方法）。 */
    public boolean matchesUrl(String pathWithinContext) {
        for (String pattern : urlPatterns) {
            if (matchesUrlPattern(pattern, pathWithinContext)) {
                return true;
            }
        }
        return false;
    }

    /** 该约束是否覆盖给定 HTTP 方法（{@code <http-method>} / {@code <http-method-omission>} 语义）。 */
    public boolean coversMethod(String method) {
        return matchesMethod(method);
    }

    private boolean matchesMethod(String method) {
        if (method == null) {
            return httpMethods.isEmpty() && httpMethodOmissions.isEmpty();
        }
        if (!httpMethods.isEmpty()) {
            return httpMethods.contains(method);
        }
        if (!httpMethodOmissions.isEmpty()) {
            return !httpMethodOmissions.contains(method);
        }
        return true;
    }

    /**
     * URL 模式匹配（Servlet 映射语义）：
     * <ul>
     *   <li>{@code /*} 与 {@code /} → 匹配全部路径；</li>
     *   <li>{@code /prefix/*} → 匹配 {@code /prefix} 与 {@code /prefix/...}；</li>
     *   <li>{@code *.ext} → 按扩展名；</li>
     *   <li>其余 → 精确匹配。</li>
     * </ul>
     */
    public static boolean matchesUrlPattern(String pattern, String path) {
        if (pattern == null || path == null) {
            return false;
        }
        if ("/*".equals(pattern) || "/".equals(pattern)) {
            return path.startsWith("/");
        }
        if (pattern.endsWith("/*")) {
            String prefix = pattern.substring(0, pattern.length() - 1); // 含尾 '/'
            String bare = prefix.substring(0, prefix.length() - 1);
            return path.equals(bare) || path.startsWith(prefix);
        }
        if (pattern.startsWith("*.")) {
            int dot = path.lastIndexOf('.');
            return dot >= 0 && path.substring(dot).equals(pattern.substring(1));
        }
        return pattern.equals(path);
    }

    /**
     * 返回匹配给定路径的「最佳」URL pattern（Servlet 映射优先级：精确 &gt; 最长前缀 &gt; 扩展名 &gt; 默认
     * {@code /*} / {@code /}）；无匹配 → null（2026-12-26 R6 审查 M3，用于 deny-uncovered-http-methods）。
     */
    public static String bestMatchingPattern(Iterable<SecurityConstraint> constraints, String path) {
        if (constraints == null || path == null) {
            return null;
        }
        String best = null;
        int bestRank = -1;
        int bestLength = -1;
        for (SecurityConstraint c : constraints) {
            if (c == null || c.denyUncoveredMarker) {
                continue;
            }
            for (String pattern : c.urlPatterns) {
                if (!matchesUrlPattern(pattern, path)) {
                    continue;
                }
                int rank;
                if ("/*".equals(pattern) || "/".equals(pattern)) {
                    rank = 0;
                } else if (pattern.startsWith("*.")) {
                    rank = 1;
                } else if (pattern.endsWith("/*")) {
                    rank = 2;
                } else {
                    rank = 3;
                }
                if (rank > bestRank || (rank == bestRank && pattern.length() > bestLength)) {
                    best = pattern;
                    bestRank = rank;
                    bestLength = pattern.length();
                }
            }
        }
        return best;
    }

    @Override
    public String toString() {
        return "SecurityConstraint{patterns=" + urlPatterns + ", methods=" + httpMethods
                + ", omissions=" + httpMethodOmissions + ", authConstrained=" + authConstrained
                + ", roles=" + roles + ", transport=" + transportGuarantee + '}';
    }

    /** 诊断用：角色并集（保持顺序）。 */
    static Set<String> unionRoles(Iterable<SecurityConstraint> constraints) {
        Set<String> out = new LinkedHashSet<>();
        for (SecurityConstraint c : constraints) {
            out.addAll(c.roles());
        }
        return out;
    }
}
