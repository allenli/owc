package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import jakarta.servlet.SessionCookieConfig;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * R7-A4（R6 S-13）回归：SessionCookieConfig
 * <ul>
 *   <li>{@code setMaxAge}/{@code setDomain} 在初始化前编程式设置后真实生效（Set-Cookie Domain/Max-Age）。</li>
 *   <li>ServletContext 初始化（freeze）后所有 setter 抛 {@link IllegalStateException}，且配置值不变。</li>
 * </ul>
 */
class R7FixServletA4CookieConfigTest {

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

    public static class SessionCookieServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            HttpSession session = req.getSession(true);
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().print("sid=" + session.getId());
        }
    }

    public static class FreezeProbeServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            SessionCookieConfig cfg = req.getServletContext().getSessionCookieConfig();
            StringBuilder sb = new StringBuilder();
            sb.append("setName=").append(outcome(() -> cfg.setName("CHANGED"))).append(';');
            sb.append("setDomain=").append(outcome(() -> cfg.setDomain("changed.test"))).append(';');
            sb.append("setPath=").append(outcome(() -> cfg.setPath("/changed"))).append(';');
            sb.append("setComment=").append(outcome(() -> cfg.setComment("changed"))).append(';');
            sb.append("setHttpOnly=").append(outcome(() -> cfg.setHttpOnly(false))).append(';');
            sb.append("setSecure=").append(outcome(() -> cfg.setSecure(true))).append(';');
            sb.append("setMaxAge=").append(outcome(() -> cfg.setMaxAge(5))).append(';');
            sb.append("setAttribute=").append(outcome(() -> cfg.setAttribute("SameSite", "None"))).append(';');
            // 配置值未被冻结后的 setter 改写
            sb.append("name=").append(cfg.getName()).append(';');
            sb.append("domain=").append(cfg.getDomain()).append(';');
            sb.append("maxAge=").append(cfg.getMaxAge()).append(';');
            sb.append("httpOnly=").append(cfg.isHttpOnly()).append(';');
            sb.append("secure=").append(cfg.isSecure()).append(';');
            sb.append("sameSite=").append(cfg.getAttribute("SameSite"));
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().print(sb);
        }

        private static String outcome(Runnable setter) {
            try {
                setter.run();
                return "NO_ISE";
            } catch (IllegalStateException e) {
                return "ISE";
            }
        }
    }

    private void start(java.util.function.Consumer<com.openweb.owc.servlet.ApplicationContextImpl> app)
            throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0).webapp(app).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void programmaticMaxAgeAndDomainAreEmittedInSetCookie() throws Exception {
        start(app -> {
            app.getSessionCookieConfig().setName("A4SID");
            app.getSessionCookieConfig().setDomain("example.test");
            app.getSessionCookieConfig().setMaxAge(3600);
            app.addServlet("s", SessionCookieServlet.class).addMapping("/s");
        });
        HttpResponse<String> r = get("/s");
        assertThat(r.statusCode()).isEqualTo(200);
        List<String> cookies = r.headers().allValues("set-cookie");
        String sid = cookies.stream().filter(c -> c.startsWith("A4SID=")).findFirst().orElseThrow();
        assertThat(sid).contains("Domain=example.test").contains("Max-Age=3600");
    }

    @Test
    void settersThrowIseAfterServletContextInitializationAndKeepValues() throws Exception {
        start(app -> {
            app.getSessionCookieConfig().setName("A4SID");
            app.getSessionCookieConfig().setDomain("example.test");
            app.getSessionCookieConfig().setMaxAge(3600);
            app.addServlet("f", FreezeProbeServlet.class).addMapping("/f");
        });
        // 从 ServletContext 外部（测试线程）在初始化后调用 setter 同样必须抛 ISE
        SessionCookieConfig sc = server.servletContainer().servletContext().getSessionCookieConfig();
        assertThatThrownBy(() -> sc.setName("x")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> sc.setDomain("x.test")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> sc.setPath("/x")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> sc.setComment("x")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> sc.setHttpOnly(false)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> sc.setSecure(true)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> sc.setMaxAge(5)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> sc.setAttribute("SameSite", "None")).isInstanceOf(IllegalStateException.class);

        HttpResponse<String> r = get("/f");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body())
                .contains("setName=ISE;setDomain=ISE;setPath=ISE;setComment=ISE;setHttpOnly=ISE;setSecure=ISE;"
                        + "setMaxAge=ISE;setAttribute=ISE;")
                .endsWith("name=A4SID;domain=example.test;maxAge=3600;httpOnly=true;secure=false;sameSite=Lax");
        // 初始化后被拒绝的 setter 没有改写配置
        assertThat(sc.getName()).isEqualTo("A4SID");
        assertThat(sc.getDomain()).isEqualTo("example.test");
        assertThat(sc.getMaxAge()).isEqualTo(3600);
    }
}
