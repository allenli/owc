package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * R7-A2 顺带项：S-15 相对 RequestDispatcher、S-16 相对 sendRedirect、S-19 getParameterMap 不可变、S-12 pathTranslated。
 */
class R7FixServletCompatIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    public static class RelDispatchServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
            String pi = req.getPathInfo();
            if (pi != null && pi.endsWith("/rel")) {
                req.getRequestDispatcher("target?q=1").forward(req, resp);
                return;
            }
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("REACHED pathInfo=" + pi + " query=" + req.getQueryString()
                    + " uri=" + req.getRequestURI());
        }
    }

    public static class RedirServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String pi = req.getPathInfo();
            if ("/next".equals(pi)) {
                resp.sendRedirect("next?x=1");
            } else if ("/sub/deep".equals(pi)) {
                resp.sendRedirect("../up?y=2");
            } else if ("/lead".equals(pi)) {
                resp.sendRedirect("/abs/path");
            } else if ("/queryonly".equals(pi)) {
                resp.sendRedirect("?x=1");
            } else {
                resp.sendError(404);
            }
        }
    }

    public static class ParamMapServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            Map<String, String[]> map = req.getParameterMap();
            boolean immutable;
            try {
                map.put("p", new String[] {"hack"});
                immutable = false;
            } catch (UnsupportedOperationException e) {
                immutable = true;
            }
            String[] values = map.get("p");
            String before = values[0];
            values[0] = "HACKED";
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("immutable=" + immutable + " before=" + before
                    + " after=" + req.getParameter("p")
                    + " afterMap=" + req.getParameterMap().get("p")[0]);
        }
    }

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

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private void start(Path base) throws Exception {
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .webapp(ctx -> {
                    ctx.addServlet("dir", RelDispatchServlet.class).addMapping("/dir/*");
                    ctx.addServlet("redir", RedirServlet.class).addMapping("/redir/*");
                    ctx.addServlet("params", ParamMapServlet.class).addMapping("/params");
                }).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    @Test
    void relativeRequestDispatcherResolvesAgainstCurrentRequest() throws Exception {
        start(tempDir.resolve("s15"));
        HttpResponse<String> r = get("/dir/sub/rel");
        assertThat(r.statusCode()).as("body=" + r.body()).isEqualTo(200);
        assertThat(r.body()).contains("REACHED pathInfo=/sub/target query=q=1 uri=/dir/sub/target");

        HttpResponse<String> r2 = get("/dir/rel");
        assertThat(r2.statusCode()).isEqualTo(200);
        assertThat(r2.body()).contains("REACHED pathInfo=/target query=q=1 uri=/dir/target");
    }

    @Test
    void relativeSendRedirectIsAbsoluteizedWhileAbsolutePathsStayStable() throws Exception {
        start(tempDir.resolve("s16"));
        String origin = "http://127.0.0.1:" + server.port();

        HttpResponse<String> r = get("/redir/next");
        assertThat(r.statusCode()).isEqualTo(302);
        assertThat(r.headers().firstValue("location").orElse("")).isEqualTo(origin + "/redir/next?x=1");

        HttpResponse<String> up = get("/redir/sub/deep");
        assertThat(up.statusCode()).isEqualTo(302);
        assertThat(up.headers().firstValue("location").orElse("")).isEqualTo(origin + "/redir/up?y=2");

        HttpResponse<String> lead = get("/redir/lead");
        assertThat(lead.statusCode()).isEqualTo(302);
        // Servlet 6.0 §5.5：根相对 Location 也绝对化为 scheme://host:port + path。
        assertThat(lead.headers().firstValue("location").orElse("")).isEqualTo(origin + "/abs/path");

        HttpResponse<String> q = get("/redir/queryonly");
        assertThat(q.statusCode()).isEqualTo(302);
        assertThat(q.headers().firstValue("location").orElse("")).isEqualTo(origin + "/redir/queryonly?x=1");
    }

    @Test
    void parameterMapIsImmutableAndValueArraysAreCopies() throws Exception {
        start(tempDir.resolve("s19"));
        HttpResponse<String> r = get("/params?p=orig&p=two");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("immutable=true before=orig after=orig afterMap=orig");
    }
}
