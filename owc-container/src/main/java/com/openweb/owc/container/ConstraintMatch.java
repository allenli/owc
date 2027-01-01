package com.openweb.owc.container;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 一次请求（上下文内 path + HTTP method）对 {@code <security-constraint>} / {@code @ServletSecurity}
 * URL 约束的唯一匹配结果（P2-3，2026-12-27）。
 *
 * <p>此前 {@link SecurityEnforcer#requiresAuthentication} 重写了一遍 {@link SecurityEnforcer#enforce}
 * 的「跳过 deny-uncovered 标记 → matches → authConstrained/roles」谓词；两处若各自演进会出现
 * {@code MessagePolicy.isMandatory} 与真实强制结果不一致。现两处都只调用
 * {@link #evaluate(List, String, String)}，谓词与执行同源：</p>
 * <ul>
 *   <li>{@link #requiresAuthentication()} = 任一匹配约束 {@code authConstrained} 且至少允许一个角色
 *       （空 auth-constraint 的 deny-all 不要求认证，直接拒绝；与旧谓词一致）；</li>
 *   <li>{@link #matched()} / {@link #requiresAuth()} / {@link #denyAll()} / {@link #allowedRoles()} /
 *       {@link #transport()} 供 {@code enforce} 做传输保证、挑战/拒绝与角色判定；</li>
 *   <li>{@link #denyUncovered()} 仅当存在 {@code <deny-uncovered-http-methods/>} 标记、请求有最佳匹配
 *       URL pattern 且该 pattern 上没有覆盖当前方法的约束时为 true（Servlet 6.0 §13.8.4）。</li>
 * </ul>
 *
 * <p>{@code denyUncoveredMarker} 不参与普通匹配；{@code requiresAuthentication} 不因 deny-uncovered
 * 标记改变（旧行为：仅影响 {@code enforce} 的 403）。</p>
 */
final class ConstraintMatch {

    private static final ConstraintMatch EMPTY = new ConstraintMatch(false, false, false, Set.of(),
            SecurityConstraint.TransportGuarantee.NONE, false);

    private final boolean matched;
    private final boolean requiresAuth;
    private final boolean denyAll;
    private final Set<String> allowedRoles;
    private final SecurityConstraint.TransportGuarantee transport;
    private final boolean denyUncovered;

    private ConstraintMatch(boolean matched, boolean requiresAuth, boolean denyAll, Set<String> allowedRoles,
                            SecurityConstraint.TransportGuarantee transport, boolean denyUncovered) {
        this.matched = matched;
        this.requiresAuth = requiresAuth;
        this.denyAll = denyAll;
        this.allowedRoles = allowedRoles;
        this.transport = transport;
        this.denyUncovered = denyUncovered;
    }

    /**
     * 对全部约束（含 deny-uncovered 标记）做一次匹配。
     *
     * @param allConstraints Context 的 {@code securityConstraints()}（可为 null/空）
     * @param path           上下文内请求路径
     * @param method         HTTP 方法
     */
    static ConstraintMatch evaluate(List<SecurityConstraint> allConstraints, String path, String method) {
        if (allConstraints == null || allConstraints.isEmpty()) {
            return EMPTY;
        }
        boolean denyUncoveredMarker = false;
        List<SecurityConstraint> constraints = new ArrayList<>(allConstraints.size());
        for (SecurityConstraint c : allConstraints) {
            if (c == null) {
                continue;
            }
            if (c.isDenyUncoveredMarker()) {
                denyUncoveredMarker = true;
            } else {
                constraints.add(c);
            }
        }
        if (constraints.isEmpty()) {
            return EMPTY;
        }
        boolean matched = false;
        boolean requiresAuth = false;
        boolean denyAll = false;
        Set<String> allowedRoles = new LinkedHashSet<>();
        SecurityConstraint.TransportGuarantee transport = SecurityConstraint.TransportGuarantee.NONE;
        for (SecurityConstraint c : constraints) {
            if (!c.matches(path, method)) {
                continue;
            }
            matched = true;
            if (c.transportGuarantee().ordinal() > transport.ordinal()) {
                transport = c.transportGuarantee();
            }
            if (!c.authConstrained()) {
                continue;
            }
            requiresAuth = true;
            allowedRoles.addAll(c.roles());
            if (c.roles().isEmpty()) {
                denyAll = true;
            }
        }
        boolean denyUncovered = false;
        if (denyUncoveredMarker) {
            String bestPattern = SecurityConstraint.bestMatchingPattern(constraints, path);
            if (bestPattern != null) {
                boolean methodCovered = false;
                for (SecurityConstraint c : constraints) {
                    if (c.urlPatterns().contains(bestPattern) && c.coversMethod(method)) {
                        methodCovered = true;
                        break;
                    }
                }
                denyUncovered = !methodCovered;
            }
        }
        return new ConstraintMatch(matched, requiresAuth, denyAll, Set.copyOf(allowedRoles), transport,
                denyUncovered);
    }

    /** 任一匹配约束是否带 auth-constraint（含 deny-all 的空 auth-constraint）。 */
    boolean matched() {
        return matched;
    }

    boolean requiresAuth() {
        return requiresAuth;
    }

    /**
     * 是否「需要认证」（JASPIC MessagePolicy.isMandatory 口径）：至少一个匹配约束带非空角色列表。
     * 空 auth-constraint（deny-all）直接拒绝，不算 mandatory；与旧 {@code requiresAuthentication} 同义。
     */
    boolean requiresAuthentication() {
        return requiresAuth && !allowedRoles.isEmpty();
    }

    boolean denyAll() {
        return denyAll;
    }

    Set<String> allowedRoles() {
        return allowedRoles;
    }

    SecurityConstraint.TransportGuarantee transport() {
        return transport;
    }

    /** {@code <deny-uncovered-http-methods/>} 是否要求对该请求 403（未覆盖方法）。 */
    boolean denyUncovered() {
        return denyUncovered;
    }
}
