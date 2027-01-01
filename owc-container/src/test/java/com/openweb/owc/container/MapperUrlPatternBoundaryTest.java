package com.openweb.owc.container;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.MappingMatch;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * P2-5：Mapper 只收规范 URL 模式（部署兼容补前导 '/' 在 HostDeployer 完成）；钉住
 * {@code /*}、{@code *.jsp}、{@code /a/*}、{@code ""}、{@code /} 及非规范模式的边界。
 */
class MapperUrlPatternBoundaryTest {

    public static class DummyServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
        }
    }

    private ServletContainer container;

    @AfterEach
    void tearDown() throws Exception {
        if (container != null) {
            if (container.getState() == com.openweb.owc.core.lifecycle.LifecycleState.STARTED) {
                container.stop();
            }
            if (container.getState() != com.openweb.owc.core.lifecycle.LifecycleState.NEW) {
                container.destroy();
            }
        }
    }

    private Mapper startWithWildcard() throws Exception {
        container = new ServletContainer("", "localhost", null);
        container.servletContext().addServlet("wild", DummyServlet.class).addMapping("/*");
        container.init();
        container.start();
        return container.mapper();
    }

    @Test
    void wildcardPrefixPatternMatchesEverythingWithEmptyServletPath() throws Exception {
        Mapper mapper = startWithWildcard();
        MappingResult r = mapper.map("localhost", "/any/deep/path");
        assertThat(r.wrapper().name()).isEqualTo("wild");
        assertThat(r.mappingMatch()).isEqualTo(MappingMatch.PATH);
        assertThat(r.servletPath()).isEmpty();
        assertThat(r.pathInfo()).isEqualTo("/any/deep/path");
        assertThat(r.pattern()).isEqualTo("/*");
    }

    @Test
    void extensionPrefixAndDefaultPatternsRetainServletMappingSemantics() throws Exception {
        container = new ServletContainer("", "localhost", null);
        container.servletContext().addServlet("jsp", DummyServlet.class).addMapping("*.jsp");
        container.servletContext().addServlet("prefix", DummyServlet.class).addMapping("/a/*");
        container.servletContext().addServlet("default", DummyServlet.class).addMapping("/");
        container.init();
        container.start();
        Mapper mapper = container.mapper();

        MappingResult ext = mapper.map("localhost", "/dir/page.jsp");
        assertThat(ext.mappingMatch()).isEqualTo(MappingMatch.EXTENSION);
        assertThat(ext.pattern()).isEqualTo("*.jsp");
        assertThat(ext.matchValue()).isEqualTo("page");

        MappingResult prefix = mapper.map("localhost", "/a/b");
        assertThat(prefix.mappingMatch()).isEqualTo(MappingMatch.PATH);
        assertThat(prefix.servletPath()).isEqualTo("/a");
        assertThat(prefix.pathInfo()).isEqualTo("/b");

        MappingResult barePrefix = mapper.map("localhost", "/a");
        assertThat(barePrefix.servletPath()).isEqualTo("/a");
        assertThat(barePrefix.pathInfo()).isNull();

        MappingResult def = mapper.map("localhost", "/unmapped");
        assertThat(def.mappingMatch()).isEqualTo(MappingMatch.DEFAULT);
        assertThat(def.wrapper().name()).isEqualTo("default");
    }

    @Test
    void mapperRejectsNonCanonicalPatternsInsteadOfNormalizing() {
        Mapper mapper = new Mapper();
        for (String nonCanonical : new String[] {"legacy", "a/*", "*", "*.", "*./x", null}) {
            assertThatThrownBy(() -> mapper.addWrapper("localhost", "", nonCanonical, null))
                    .as("pattern %s", nonCanonical)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("canonical");
        }
    }

    @Test
    void programmaticAddMappingStillRejectsNonCanonicalPatterns() throws Exception {
        container = new ServletContainer("", "localhost", null);
        var bad = container.servletContext().addServlet("bad", DummyServlet.class);
        assertThatThrownBy(() -> bad.addMapping("legacy"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid url pattern");
        // 部署兼容归一化后的模式（HostDeployer 的产物）是规范模式，可被 addMapping 接受。
        var ok = container.servletContext().addServlet("ok", DummyServlet.class);
        assertThat(ok.addMapping("/WithoutLeadingSlashTest")).isEmpty();
    }
}
