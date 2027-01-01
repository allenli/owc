package com.openweb.owc.container;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * P2-3：{@code SecurityEnforcer.requiresAuthentication} 与 {@code enforce} 共用 {@link ConstraintMatch}
 * 单一匹配结果的谓词回归（含 deny-uncovered、deny-all、方法过滤、角色并集、传输保证）。
 */
class ConstraintMatchTest {

    private static SecurityConstraint constrained(String pattern, Set<String> methods, Set<String> roles) {
        return new SecurityConstraint(List.of(pattern), methods, Set.of(), true, roles,
                SecurityConstraint.TransportGuarantee.NONE);
    }

    private static SecurityConstraint unconstrained(String pattern, Set<String> methods) {
        return new SecurityConstraint(List.of(pattern), methods, Set.of(), false, Set.of(),
                SecurityConstraint.TransportGuarantee.NONE);
    }

    @Test
    void roleConstrainedMatchRequiresAuthenticationAndCarriesRoles() {
        List<SecurityConstraint> cs = List.of(constrained("/secure/*", Set.of(), Set.of("user", "admin")));
        ConstraintMatch m = ConstraintMatch.evaluate(cs, "/secure/x", "GET");
        assertThat(m.matched()).isTrue();
        assertThat(m.requiresAuth()).isTrue();
        assertThat(m.requiresAuthentication()).isTrue();
        assertThat(m.denyAll()).isFalse();
        assertThat(m.allowedRoles()).containsExactlyInAnyOrder("user", "admin");
        assertThat(m.transport()).isEqualTo(SecurityConstraint.TransportGuarantee.NONE);
        assertThat(m.denyUncovered()).isFalse();

        ConstraintMatch noMatch = ConstraintMatch.evaluate(cs, "/public/x", "GET");
        assertThat(noMatch.matched()).isFalse();
        assertThat(noMatch.requiresAuth()).isFalse();
        assertThat(noMatch.requiresAuthentication()).isFalse();
        assertThat(noMatch.allowedRoles()).isEmpty();
    }

    @Test
    void emptyAuthConstraintIsDenyAllAndNotMandatory() {
        // 旧 requiresAuthentication 谓词：c.authConstrained() && !c.roles().isEmpty() → deny-all 不算 mandatory。
        List<SecurityConstraint> cs = List.of(constrained("/deny/*", Set.of(), Set.of()));
        ConstraintMatch m = ConstraintMatch.evaluate(cs, "/deny/x", "GET");
        assertThat(m.matched()).isTrue();
        assertThat(m.requiresAuth()).isTrue();
        assertThat(m.denyAll()).isTrue();
        assertThat(m.requiresAuthentication()).isFalse();
        assertThat(m.allowedRoles()).isEmpty();
    }

    @Test
    void unconstrainedMatchIsNotMandatory() {
        List<SecurityConstraint> cs = List.of(unconstrained("/open/*", Set.of()));
        ConstraintMatch m = ConstraintMatch.evaluate(cs, "/open/x", "GET");
        assertThat(m.matched()).isTrue();
        assertThat(m.requiresAuth()).isFalse();
        assertThat(m.requiresAuthentication()).isFalse();
    }

    @Test
    void methodFilterAndMultipleConstraintsMergeLikeEnforce() {
        SecurityConstraint getOnly = constrained("/mixed/*", Set.of("GET"), Set.of("reader"));
        SecurityConstraint postOnly = constrained("/mixed/*", Set.of("POST"), Set.of("writer"));
        SecurityConstraint openAll = unconstrained("/mixed/*", Set.of());

        ConstraintMatch get = ConstraintMatch.evaluate(List.of(getOnly, postOnly, openAll), "/mixed/x", "GET");
        assertThat(get.matched()).isTrue();
        assertThat(get.requiresAuthentication()).isTrue();
        assertThat(get.allowedRoles()).containsExactly("reader");
        assertThat(get.denyAll()).isFalse();

        ConstraintMatch post = ConstraintMatch.evaluate(List.of(getOnly, postOnly, openAll), "/mixed/x", "POST");
        assertThat(post.allowedRoles()).containsExactly("writer");

        ConstraintMatch put = ConstraintMatch.evaluate(List.of(getOnly, postOnly, openAll), "/mixed/x", "PUT");
        assertThat(put.matched()).isTrue();
        assertThat(put.requiresAuth()).isFalse();
        assertThat(put.requiresAuthentication()).isFalse();
    }

    @Test
    void roleAndDenyAllConstraintsMatchingTogetherKeepBothSignals() {
        SecurityConstraint role = constrained("/both/*", Set.of(), Set.of("user"));
        SecurityConstraint deny = constrained("/both/*", Set.of(), Set.of());
        ConstraintMatch m = ConstraintMatch.evaluate(List.of(role, deny), "/both/x", "GET");
        assertThat(m.requiresAuth()).isTrue();
        assertThat(m.denyAll()).isTrue();
        assertThat(m.allowedRoles()).containsExactly("user");
        // enforce 先看 denyAll（拒绝所有），但 requiresAuthentication 仍为 true（存在带角色的匹配约束）。
        assertThat(m.requiresAuthentication()).isTrue();
    }

    @Test
    void transportGuaranteeTakesStrongestMatchingConstraint() {
        SecurityConstraint integral = new SecurityConstraint(List.of("/t/*"), Set.of(), Set.of(), false, Set.of(),
                SecurityConstraint.TransportGuarantee.INTEGRAL);
        SecurityConstraint confidential = new SecurityConstraint(List.of("/t/*"), Set.of(), Set.of(), false, Set.of(),
                SecurityConstraint.TransportGuarantee.CONFIDENTIAL);
        ConstraintMatch m = ConstraintMatch.evaluate(List.of(integral, confidential), "/t/x", "GET");
        assertThat(m.transport()).isEqualTo(SecurityConstraint.TransportGuarantee.CONFIDENTIAL);
    }

    @Test
    void denyUncoveredMarkerOnlyRejectsUncoveredMethods() {
        SecurityConstraint getOnly = constrained("/u/*", Set.of("GET"), Set.of("user"));
        List<SecurityConstraint> withMarker = List.of(getOnly, SecurityConstraint.denyUncoveredMarker());

        ConstraintMatch get = ConstraintMatch.evaluate(withMarker, "/u/x", "GET");
        assertThat(get.denyUncovered()).isFalse();
        assertThat(get.requiresAuthentication()).isTrue();

        ConstraintMatch post = ConstraintMatch.evaluate(withMarker, "/u/x", "POST");
        assertThat(post.denyUncovered()).isTrue();
        assertThat(post.matched()).isFalse();
        assertThat(post.requiresAuthentication()).isFalse();
        // requiresAuthentication 不因 deny-uncovered 标记变为 true（旧行为：只影响 enforce 的 403）。
        assertThat(post.requiresAuth()).isFalse();
    }

    @Test
    void denyUncoveredMarkerAloneOrWithNoMatchingPatternDoesNothing() {
        ConstraintMatch onlyMarker = ConstraintMatch.evaluate(
                List.of(SecurityConstraint.denyUncoveredMarker()), "/x", "GET");
        assertThat(onlyMarker.matched()).isFalse();
        assertThat(onlyMarker.denyUncovered()).isFalse();
        assertThat(onlyMarker.requiresAuthentication()).isFalse();

        SecurityConstraint other = constrained("/other/*", Set.of("GET"), Set.of("user"));
        ConstraintMatch unmatched = ConstraintMatch.evaluate(
                List.of(other, SecurityConstraint.denyUncoveredMarker()), "/x", "POST");
        assertThat(unmatched.denyUncovered()).isFalse();
    }

    @Test
    void nullOrEmptyConstraintsAreSafe() {
        ConstraintMatch none = ConstraintMatch.evaluate(null, "/x", "GET");
        assertThat(none.matched()).isFalse();
        assertThat(none.requiresAuthentication()).isFalse();
        assertThat(none.denyUncovered()).isFalse();
        assertThat(ConstraintMatch.evaluate(List.of(), "/x", "GET").matched()).isFalse();
    }

    @Test
    void nonConstrainedPatternsDoNotRequireAuthenticationEvenWithRoleConstraintsElsewhere() {
        SecurityConstraint open = unconstrained("/a/*", Set.of());
        SecurityConstraint role = constrained("/b/*", Set.of(), Set.of("user"));
        assertThat(ConstraintMatch.evaluate(List.of(open, role), "/a/x", "GET").requiresAuthentication()).isFalse();
        assertThat(ConstraintMatch.evaluate(List.of(open, role), "/b/x", "GET").requiresAuthentication()).isTrue();
    }
}
