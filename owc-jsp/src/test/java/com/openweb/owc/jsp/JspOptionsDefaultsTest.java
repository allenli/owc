package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * R5 T3/T11 默认值单测：{@code jsp.taglib.enabled} 默认 true（不再是预览开关），
 * {@code jsp.el.static-access.enabled} 默认 true；显式 false 仍可关闭且可跨 toBuilder 保留。
 */
class JspOptionsDefaultsTest {

    @Test
    void taglibAndElStaticAccessAreEnabledByDefault() {
        JspOptions defaults = JspOptions.defaults();
        assertThat(defaults.taglibEnabled()).as("jsp.taglib.enabled 默认 true").isTrue();
        assertThat(defaults.staticAccessEnabled()).as("jsp.el.static-access.enabled 默认 true").isTrue();
        assertThat(JspOptions.builder().build().taglibEnabled()).isTrue();
        assertThat(JspOptions.builder().build().staticAccessEnabled()).isTrue();
        // 未变更的既有默认值。
        assertThat(defaults.deferredEnabled()).isTrue();
        assertThat(defaults.development()).isFalse();
        // R5.1：jsp.el.engine 已删除（EL 引擎固定 Expressly；不再有 elEngine()/legacyEl()）。
    }

    @Test
    void explicitFalseDisablesTaglibAndStaticAccessAndSurvivesToBuilder() {
        JspOptions legacy = JspOptions.builder().taglibEnabled(false).staticAccessEnabled(false).build();
        assertThat(legacy.taglibEnabled()).isFalse();
        assertThat(legacy.staticAccessEnabled()).isFalse();

        // toBuilder 必须保留显式关闭（否则页面级 options 复制会把开关静默恢复为默认 true）。
        JspOptions copied = legacy.toBuilder().development(true).build();
        assertThat(copied.taglibEnabled()).isFalse();
        assertThat(copied.staticAccessEnabled()).isFalse();
        assertThat(copied.development()).isTrue();

        // 其他选项不受影响。
        JspOptions onlyStaticOff = JspOptions.builder().staticAccessEnabled(false).build();
        assertThat(onlyStaticOff.staticAccessEnabled()).isFalse();
        assertThat(onlyStaticOff.taglibEnabled()).isTrue();
    }
}
