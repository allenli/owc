package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestEvent;
import jakarta.servlet.ServletRequestListener;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.SessionCookieConfig;
import jakarta.servlet.SessionTrackingMode;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.deployer.DeploymentState;
import com.openweb.owc.deployer.DeploymentStatus;

/**
 * TCK-D 部署/核心修复回归（Servlet 6.0 §4.4 初始化时机、{@code <jsp-file>} 声明、映射冲突原子性）。
 */
class TckDeployCoreRegressionTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                server.destroy();
            }
        }
    }

    private static HttpClient client() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    // ------------------------------------------------------------------
    // D1/D2：声明式监听器 contextInitialized 中 addServlet/addFilter/addListener/
    //        setInitParameter/setSessionTrackingModes/SessionCookieConfig 成功并生效
    // ------------------------------------------------------------------

    public static class LateServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("late-ok|filter=" + req.getAttribute("filterRan")
                    + "|listener=" + req.getAttribute("listenerRan"));
        }
    }

    public static class LateFilter implements Filter {
        @Override
        public void init(FilterConfig filterConfig) {
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            request.setAttribute("filterRan", true);
            chain.doFilter(request, response);
        }

        @Override
        public void destroy() {
        }
    }

    public static class LateRequestListener implements ServletRequestListener {
        @Override
        public void requestInitialized(ServletRequestEvent sre) {
            sre.getServletRequest().setAttribute("listenerRan", true);
        }

        @Override
        public void requestDestroyed(ServletRequestEvent sre) {
        }
    }

    public static class ConfiguredServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            ServletContext sc = getServletContext();
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write(sc.getAttribute("cfg") + "|modes=" + sc.getEffectiveSessionTrackingModes());
        }
    }

    /** 启动后（请求处理期间）调用配置 API 必须仍抛 IllegalStateException。 */
    public static class ProbeServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            ServletContext sc = getServletContext();
            StringBuilder sb = new StringBuilder();
            sb.append("addServlet=").append(expectIse(() -> sc.addServlet("x", LateServlet.class)));
            sb.append(";addFilter=").append(expectIse(() -> sc.addFilter("f", LateFilter.class)));
            sb.append(";addListener=").append(expectIse(() -> sc.addListener(new LateRequestListener())));
            sb.append(";setInitParameter=").append(expectIse(() -> sc.setInitParameter("k", "v")));
            sb.append(";setSessionTrackingModes=").append(expectIse(
                    () -> sc.setSessionTrackingModes(EnumSet.of(SessionTrackingMode.COOKIE))));
            sb.append(";cookieConfig=").append(expectIse(() -> {
                SessionCookieConfig cfg = sc.getSessionCookieConfig();
                cfg.setName("SHOULD_FAIL");
            }));
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write(sb.toString());
        }

        private static String expectIse(Runnable action) {
            try {
                action.run();
                return "NO_EXCEPTION";
            } catch (IllegalStateException expected) {
                return "ISE";
            }
        }
    }

    @Test
    void declaredListenerMayRegisterAndConfigureDuringContextInitialized() throws Exception {
        Path base = tempDir.resolve("listener-reg");
        server = OwcServerBuilder.create().baseDir(base).port(0).webapp(ctx -> {
            ctx.addListener(new ServletContextListener() {
                @Override
                public void contextInitialized(ServletContextEvent event) {
                    ServletContext sc = event.getServletContext();
                    sc.addServlet("late", LateServlet.class).addMapping("/late");
                    sc.addFilter("lateFilter", LateFilter.class)
                            .addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), true, "/late");
                    sc.addListener(new LateRequestListener());
                    sc.setInitParameter("p", "v");
                    sc.setSessionTrackingModes(EnumSet.of(SessionTrackingMode.COOKIE));
                    SessionCookieConfig cfg = sc.getSessionCookieConfig();
                    cfg.setName("TCKCOOKIE");
                    cfg.setPath("/");
                    sc.setAttribute("cfg", cfg.getName() + ":" + sc.getInitParameter("p"));
                }

                @Override
                public void contextDestroyed(ServletContextEvent event) {
                }
            });
            ctx.addServlet("probe", ProbeServlet.class).addMapping("/probe");
            ctx.addServlet("configured", ConfiguredServlet.class).addMapping("/configured");
        }).start();
        http = client();

        HttpResponse<String> late = get("/late");
        assertThat(late.statusCode()).as("body=" + late.body()).isEqualTo(200);
        assertThat(late.body()).isEqualTo("late-ok|filter=true|listener=true");

        HttpResponse<String> configured = get("/configured");
        assertThat(configured.statusCode()).isEqualTo(200);
        assertThat(configured.body()).isEqualTo("TCKCOOKIE:v|modes=[COOKIE]");

        HttpResponse<String> probe = get("/probe");
        assertThat(probe.statusCode()).isEqualTo(200);
        assertThat(probe.body()).isEqualTo("addServlet=ISE;addFilter=ISE;addListener=ISE;setInitParameter=ISE;"
                + "setSessionTrackingModes=ISE;cookieConfig=ISE");
    }

    // ------------------------------------------------------------------
    // D3：<jsp-file> 无 <servlet-class> 的 servlet 声明可部署并渲染 JSP
    // ------------------------------------------------------------------

    @Test
    void jspFileServletDescriptorDeploysAndRenders() throws Exception {
        Path base = tempDir.resolve("jspfile-base");
        Path app = base.resolve("apps").resolve("jspfile");
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("hello.jsp"), "<%= \"jsp-file-ok\" %>", StandardCharsets.UTF_8);
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet>
                    <servlet-name>JspFileServlet</servlet-name>
                    <jsp-file>/hello.jsp</jsp-file>
                  </servlet>
                  <servlet-mapping>
                    <servlet-name>JspFileServlet</servlet-name>
                    <url-pattern>/hello</url-pattern>
                  </servlet-mapping>
                </web-app>
                """, StandardCharsets.UTF_8);
        server = OwcServerBuilder.create().baseDir(base).port(0).deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build()).start();
        http = client();

        DeploymentStatus st = null;
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            st = server.deployer().status("/jspfile");
            if (st != null && st.state() != DeploymentState.DEPLOYING) {
                break;
            }
            Thread.sleep(50);
        }
        assertThat(st).isNotNull();
        assertThat(st.state()).as("message=" + st.message()).isEqualTo(DeploymentState.RUNNING);

        HttpResponse<String> res = get("/jspfile/hello");
        assertThat(res.statusCode()).as("body=" + res.body()).isEqualTo(200);
        assertThat(res.body()).contains("jsp-file-ok");
    }

    // ------------------------------------------------------------------
    // SCI：addMapping 冲突时整体不生效（TCK servletcontext305#testAddServletNotFound → 404）
    // ------------------------------------------------------------------

    public static class MappedServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.getWriter().write("mapped");
        }
    }

    @Test
    void addMappingConflictLeavesServletUnmapped() throws Exception {
        Path base = tempDir.resolve("conflict-base");
        server = OwcServerBuilder.create().baseDir(base).port(0).webapp(ctx -> {
            ctx.addServlet("existing", MappedServlet.class).addMapping("/existing");
            var reg = ctx.addServlet("conflicting", MappedServlet.class);
            java.util.Set<String> conflicts = reg.addMapping("/ok", "/existing");
            ctx.setAttribute("conflicts", String.join(",", conflicts));
            ctx.setAttribute("mappings", String.join(",", reg.getMappings()));
        }).start();
        http = client();

        assertThat(server.servletContainer().servletContext().getAttribute("conflicts")).isEqualTo("/existing");
        assertThat(server.servletContainer().servletContext().getAttribute("mappings")).isEqualTo("");
        assertThat(get("/ok").statusCode()).as("/ok must be 404 when mapping had a conflict").isEqualTo(404);
        assertThat(get("/conflicting-ok").statusCode()).isEqualTo(404);
    }
}
