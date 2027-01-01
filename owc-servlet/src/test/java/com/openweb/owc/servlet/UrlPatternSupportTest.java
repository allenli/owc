package com.openweb.owc.servlet;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * P2-5：固化 URL 模式职责边界 —— 部署兼容归一化（web.xml 历史遗留补前导 {@code /}）只做一次；
 * {@code ServletRegistration} / {@code FilterRegistration} / {@code Mapper} 只接受规范模式。
 */
class UrlPatternSupportTest {

    @Test
    void deploymentNormalizationAddsLeadingSlashOnlyForLegacyBarePatterns() {
        // web.xml 历史遗留：不带前导 '/' 的精确模式补 '/'（TCK compat LeadingSlash）。
        assertThat(UrlPatternSupport.normalizeDeploymentPattern("WithoutLeadingSlashTest"))
                .isEqualTo("/WithoutLeadingSlashTest");
        assertThat(UrlPatternSupport.normalizeDeploymentPattern("a/*")).isEqualTo("/a/*");
        assertThat(UrlPatternSupport.normalizeDeploymentPattern("  spaced  ")).isEqualTo("/spaced");
        // 已规范 / 空 / 扩展名模式不变。
        assertThat(UrlPatternSupport.normalizeDeploymentPattern("/")).isEqualTo("/");
        assertThat(UrlPatternSupport.normalizeDeploymentPattern("/*")).isEqualTo("/*");
        assertThat(UrlPatternSupport.normalizeDeploymentPattern("/a/*")).isEqualTo("/a/*");
        assertThat(UrlPatternSupport.normalizeDeploymentPattern("*.jsp")).isEqualTo("*.jsp");
        assertThat(UrlPatternSupport.normalizeDeploymentPattern("")).isEmpty();
        assertThat(UrlPatternSupport.normalizeDeploymentPattern("   ")).isEmpty();
        assertThat(UrlPatternSupport.normalizeDeploymentPattern(null)).isNull();
    }

    @Test
    void canonicalPatternBoundaries() {
        // 合法：context root、默认、前缀、扩展名、精确路径。
        assertThat(UrlPatternSupport.isCanonicalPattern("")).isTrue();
        assertThat(UrlPatternSupport.isCanonicalPattern("/")).isTrue();
        assertThat(UrlPatternSupport.isCanonicalPattern("/*")).isTrue();
        assertThat(UrlPatternSupport.isCanonicalPattern("/a/*")).isTrue();
        assertThat(UrlPatternSupport.isCanonicalPattern("*.jsp")).isTrue();
        assertThat(UrlPatternSupport.isCanonicalPattern("*.do")).isTrue();
        assertThat(UrlPatternSupport.isCanonicalPattern("/a/b")).isTrue();

        // 非法：无前导 '/'（需部署期归一化）、裸 '*'、'*.'、扩展名含 '/'、null。
        assertThat(UrlPatternSupport.isCanonicalPattern("foo")).isFalse();
        assertThat(UrlPatternSupport.isCanonicalPattern("a/*")).isFalse();
        assertThat(UrlPatternSupport.isCanonicalPattern("*")).isFalse();
        assertThat(UrlPatternSupport.isCanonicalPattern("*.")).isFalse();
        assertThat(UrlPatternSupport.isCanonicalPattern("*./x")).isFalse();
        assertThat(UrlPatternSupport.isCanonicalPattern("*.jsp/x")).isFalse();
        assertThat(UrlPatternSupport.isCanonicalPattern(null)).isFalse();
    }

    @Test
    void kindOfClassifiesCanonicalPatternsAndRejectsNonCanonical() {
        assertThat(UrlPatternSupport.kindOf("")).isEqualTo(UrlPatternSupport.Kind.CONTEXT_ROOT);
        assertThat(UrlPatternSupport.kindOf("/")).isEqualTo(UrlPatternSupport.Kind.DEFAULT);
        assertThat(UrlPatternSupport.kindOf("/*")).isEqualTo(UrlPatternSupport.Kind.PATH);
        assertThat(UrlPatternSupport.kindOf("/a/*")).isEqualTo(UrlPatternSupport.Kind.PATH);
        assertThat(UrlPatternSupport.kindOf("*.jsp")).isEqualTo(UrlPatternSupport.Kind.EXTENSION);
        assertThat(UrlPatternSupport.kindOf("/a")).isEqualTo(UrlPatternSupport.Kind.EXACT);
        assertThat(UrlPatternSupport.kindOf("/a/*/b")).isEqualTo(UrlPatternSupport.Kind.EXACT);
        // 非规范（含部署器兼容前的裸名）不由 Mapper 分类/兜底。
        assertThat(UrlPatternSupport.kindOf("foo")).isNull();
        assertThat(UrlPatternSupport.kindOf(null)).isNull();
    }

    @Test
    void normalizedLegacyPatternBecomesCanonicalAndMapperAcceptsOnlyCanonical() {
        String legacy = "WithoutLeadingSlashTest";
        assertThat(UrlPatternSupport.isCanonicalPattern(legacy)).isFalse();
        assertThat(UrlPatternSupport.isCanonicalPattern(UrlPatternSupport.normalizeDeploymentPattern(legacy))).isTrue();
        // 不应把部署兼容归一化混入 Mapper：扩展名/空串在归一化前后语义稳定。
        for (String canonical : new String[] {"/*", "*.jsp", "/a/*", "", "/"}) {
            assertThat(UrlPatternSupport.normalizeDeploymentPattern(canonical)).isEqualTo(canonical);
            assertThat(UrlPatternSupport.isCanonicalPattern(canonical)).isTrue();
        }
    }
}
