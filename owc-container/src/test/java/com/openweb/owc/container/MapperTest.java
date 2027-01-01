package com.openweb.owc.container;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.MappingMatch;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Mapper 路由单元测试：exact → 最长 prefix → extension → welcome → default。
 */
class MapperTest {

    public static class DummyServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
        }
    }

    private ServletContainer container;
    private Mapper mapper;

    @BeforeEach
    void setUp() throws Exception {
        container = new ServletContainer("", "localhost", null);
        var ctx = container.servletContext();
        ctx.addServlet("exact", DummyServlet.class).addMapping("/a/b");
        ctx.addServlet("prefix", DummyServlet.class).addMapping("/a/*");
        ctx.addServlet("deeper-prefix", DummyServlet.class).addMapping("/a/b/*");
        ctx.addServlet("ext", DummyServlet.class).addMapping("*.do");
        ctx.addServlet("default", DummyServlet.class).addMapping("/");
        ctx.addServlet("index", DummyServlet.class).addMapping("/index");
        container.context().addWelcomeFile("index");
        container.init();
        container.start();
        mapper = container.mapper();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (container.getState() == com.openweb.owc.core.lifecycle.LifecycleState.STARTED) {
            container.stop();
        }
        container.destroy();
    }

    @Test
    void exactMappingWinsOverPrefixAndExtension() {
        MappingResult r = mapper.map("localhost", "/a/b");
        assertThat(r.wrapper().name()).isEqualTo("exact");
        assertThat(r.servletPath()).isEqualTo("/a/b");
        assertThat(r.pathInfo()).isNull();
        assertThat(r.mappingMatch()).isEqualTo(MappingMatch.EXACT);
    }

    @Test
    void longestPrefixWinsAndComputesPathInfo() {
        MappingResult r = mapper.map("localhost", "/a/b/c");
        assertThat(r.wrapper().name()).isEqualTo("deeper-prefix");
        assertThat(r.servletPath()).isEqualTo("/a/b");
        assertThat(r.pathInfo()).isEqualTo("/c");

        MappingResult r2 = mapper.map("localhost", "/a/x/y");
        assertThat(r2.wrapper().name()).isEqualTo("prefix");
        assertThat(r2.servletPath()).isEqualTo("/a");
        assertThat(r2.pathInfo()).isEqualTo("/x/y");

        MappingResult exactPrefix = mapper.map("localhost", "/a");
        assertThat(exactPrefix.wrapper().name()).isEqualTo("prefix");
        assertThat(exactPrefix.servletPath()).isEqualTo("/a");
        assertThat(exactPrefix.pathInfo()).isNull();
    }

    @Test
    void extensionMappingMatchesSuffix() {
        MappingResult r = mapper.map("localhost", "/report/list.do");
        assertThat(r.wrapper().name()).isEqualTo("ext");
        assertThat(r.servletPath()).isEqualTo("/report/list.do");
        assertThat(r.pathInfo()).isNull();
        assertThat(r.mappingMatch()).isEqualTo(MappingMatch.EXTENSION);
        // Servlet 6.0 HttpServletMapping：EXTENSION 映射的 matchValue 是去扩展名后的末段（/report/list.do → list；TCK *.ts /a.ts → a）。
        assertThat(r.matchValue()).isEqualTo("list");
        assertThat(r.pattern()).isEqualTo("*.do");
    }

    @Test
    void defaultMappingIsFallback() {
        MappingResult r = mapper.map("localhost", "/unmapped/path");
        assertThat(r.wrapper().name()).isEqualTo("default");
        assertThat(r.mappingMatch()).isEqualTo(MappingMatch.DEFAULT);
        assertThat(r.servletPath()).isEqualTo("/unmapped/path");
        assertThat(r.pathInfo()).isNull();
    }

    @Test
    void welcomeFileResolvesDirectoryRequests() {
        MappingResult r = mapper.map("localhost", "/");
        assertThat(r.wrapper().name()).isEqualTo("index");
        assertThat(r.welcome()).isTrue();
        assertThat(r.servletPath()).isEqualTo("/index");
        assertThat(r.mappingMatch()).isEqualTo(MappingMatch.EXACT);
    }

    @Test
    void contextRootMappingTakesPriority() {
        // 注册了 ""（context root）映射时，"/" 应命中 CONTEXT_ROOT 而不是 welcome
        ServletContainer app = new ServletContainer("", "localhost", null);
        try {
            app.servletContext().addServlet("root", DummyServlet.class).addMapping("");
            app.servletContext().addServlet("index", DummyServlet.class).addMapping("/index");
            app.context().addWelcomeFile("index");
            app.init();
            app.start();
            MappingResult r = app.mapper().map("localhost", "/");
            assertThat(r.wrapper().name()).isEqualTo("root");
            assertThat(r.mappingMatch()).isEqualTo(MappingMatch.CONTEXT_ROOT);
            assertThat(r.servletPath()).isEmpty();
            assertThat(r.pathInfo()).isEqualTo("/");
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            try {
                if (app.getState() == com.openweb.owc.core.lifecycle.LifecycleState.STARTED) {
                    app.stop();
                }
                app.destroy();
            } catch (Exception ignored) {
                // cleanup best effort
            }
        }
    }

    @Test
    void unknownHostFallsBackToDefaultHost() {
        MappingResult r = mapper.map("unknown.example.com", "/a/b");
        assertThat(r.wrapper().name()).isEqualTo("exact");
        assertThat(r.host()).isNotNull();
        assertThat(r.host().name()).isEqualTo("localhost");
    }

    @Test
    void contextPathIsStrippedFromServletMapping() {
        ServletContainer app = new ServletContainer("/app", "localhost", null);
        try {
            app.servletContext().addServlet("hello", DummyServlet.class).addMapping("/hello");
            app.init();
            app.start();
            MappingResult r = app.mapper().map("localhost", "/app/hello");
            assertThat(r.contextPath()).isEqualTo("/app");
            assertThat(r.servletPath()).isEqualTo("/hello");
            assertThat(r.pathInfo()).isNull();
            assertThat(r.wrapper().name()).isEqualTo("hello");

            MappingResult outside = app.mapper().map("localhost", "/other");
            assertThat(outside.wrapper()).isNull();

            MappingResult anotherPrefix = app.mapper().map("localhost", "/app2/hello");
            assertThat(anotherPrefix.wrapper()).isNull();

            MappingResult root = app.mapper().map("localhost", "/app");
            assertThat(root.contextPath()).isEqualTo("/app");
            assertThat(root.servletPath()).isEqualTo("/");
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            try {
                if (app.getState() == com.openweb.owc.core.lifecycle.LifecycleState.STARTED) {
                    app.stop();
                }
                app.destroy();
            } catch (Exception ignored) {
                // cleanup best effort
            }
        }
    }
}
