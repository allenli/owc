package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;

/** R7-SERVLET-02（S-09 残余）：setCharacterEncoding 覆盖 contentType 内旧 charset（两种调用顺序）。 */
class R7FixResponseCharsetTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    public static class TypeThenEncodingServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/html;charset=ISO-8859-1");
            resp.setCharacterEncoding("UTF-8");
            byte[] body = ("enc=" + resp.getCharacterEncoding() + ";ct=" + resp.getContentType())
                    .getBytes(StandardCharsets.UTF_8);
            resp.getOutputStream().write(body);
        }
    }

    public static class EncodingThenTypeServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setCharacterEncoding("UTF-8");
            resp.setContentType("text/html;charset=ISO-8859-1");
            byte[] body = ("enc=" + resp.getCharacterEncoding() + ";ct=" + resp.getContentType())
                    .getBytes(StandardCharsets.UTF_8);
            resp.getOutputStream().write(body);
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

    private HttpResponse<byte[]> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    void setCharacterEncodingAfterContentTypeOverridesCharset() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir.resolve("a")).port(0)
                .webapp(ctx -> {
                    ctx.addServlet("a", TypeThenEncodingServlet.class).addMapping("/a");
                    ctx.addServlet("b", EncodingThenTypeServlet.class).addMapping("/b");
                }).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();

        HttpResponse<byte[]> a = get("/a");
        assertThat(a.statusCode()).isEqualTo(200);
        String ctA = a.headers().firstValue("content-type").orElse("");
        assertThat(ctA).as("setCharacterEncoding(UTF-8) after contentType ISO-8859-1 must override").isEqualTo("text/html;charset=UTF-8");
        String bodyA = new String(a.body(), StandardCharsets.UTF_8);
        assertThat(bodyA).isEqualTo("enc=UTF-8;ct=text/html;charset=UTF-8");

        // 反向顺序：最后一次 setContentType 携带的 charset 生效（规范：setContentType 更新 characterEncoding）
        HttpResponse<byte[]> b = get("/b");
        assertThat(b.statusCode()).isEqualTo(200);
        String ctB = b.headers().firstValue("content-type").orElse("");
        assertThat(ctB).isEqualTo("text/html;charset=ISO-8859-1");
        String bodyB = new String(b.body(), StandardCharsets.UTF_8);
        assertThat(bodyB).isEqualTo("enc=ISO-8859-1;ct=text/html;charset=ISO-8859-1");
    }
}
