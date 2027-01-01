package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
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

/**
 * R9 S-22：{@code ServletResponse.setBufferSize} 语义（Servlet 6.0 + Tomcat 10.1/11）。
 *
 * <p>规范只规定「内容已写/已提交后调用 → IllegalStateException」；Tomcat 的
 * {@code OutputBuffer.setBufferSize} 对 {@code <= 0} 不抛异常（不缩小缓冲）→ 保持当前缓冲 no-op。
 * 旧实现把 {@code bufferSize} 直接设为 0/负数 → 之后每次 write 自动提交（副作用）。正数设置照旧生效；
 * 已写内容/已提交 → ISE 不变。</p>
 */
class R9FixSetBufferSizeTest {

    @TempDir
    java.nio.file.Path tempDir;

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
            server = null;
        }
    }

    /** setBufferSize(0) / setBufferSize(-7)：no-op（保持当前 8192），后续小写入不自动提交。 */
    public static class BufferSizeNoOpServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            int def = resp.getBufferSize();
            resp.setBufferSize(0);
            int zero = resp.getBufferSize();
            resp.setBufferSize(-7);
            int neg = resp.getBufferSize();
            resp.getWriter().print("def=" + def + ";zero=" + zero + ";neg=" + neg
                    + ";committed=" + resp.isCommitted());
        }
    }

    /** 正数设置照旧生效：16384 缓冲下写入 9001 字符不自动提交（默认 8192 会提交）。 */
    public static class BufferSizePositiveServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.setBufferSize(16384);
            int sz = resp.getBufferSize();
            resp.getWriter().write("x".repeat(9000));
            boolean after9000 = resp.isCommitted();
            resp.getWriter().write("y");
            boolean after9001 = resp.isCommitted();
            resp.getWriter().print("|sz=" + sz + ";after9000=" + after9000 + ";after9001=" + after9001);
        }
    }

    /** 内容已写（未提交）→ setBufferSize ISE。 */
    public static class BufferSizeWrittenIseServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getOutputStream().write("hello".getBytes(StandardCharsets.UTF_8));
            String result;
            try {
                resp.setBufferSize(1024);
                result = "NO-ISE";
            } catch (IllegalStateException e) {
                result = "ISE";
            }
            resp.getOutputStream().write(("|afterWritten=" + result).getBytes(StandardCharsets.UTF_8));
        }
    }

    /** 已提交（flushBuffer）→ setBufferSize ISE。 */
    public static class BufferSizeCommittedIseServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getOutputStream().write("hello".getBytes(StandardCharsets.UTF_8));
            resp.flushBuffer();
            String result;
            try {
                resp.setBufferSize(1024);
                result = "NO-ISE";
            } catch (IllegalStateException e) {
                result = "ISE";
            }
            resp.getOutputStream().write(("|afterCommitted=" + result).getBytes(StandardCharsets.UTF_8));
        }
    }

    private void start() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir.resolve("base")).port(0)
                .webapp(ctx -> {
                    ctx.addServlet("noop", BufferSizeNoOpServlet.class).addMapping("/buf-noop");
                    ctx.addServlet("pos", BufferSizePositiveServlet.class).addMapping("/buf-pos");
                    ctx.addServlet("written", BufferSizeWrittenIseServlet.class).addMapping("/buf-written");
                    ctx.addServlet("committed", BufferSizeCommittedIseServlet.class).addMapping("/buf-committed");
                })
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(15)).GET().build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    void nonPositiveBufferSizeIsNoOpLikeTomcat() throws Exception {
        start();
        HttpResponse<String> r = get("/buf-noop");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body())
                .as("setBufferSize(0/-7) must not change current buffer and must not auto-commit later writes")
                .isEqualTo("def=8192;zero=8192;neg=8192;committed=false");
    }

    @Test
    void positiveBufferSizeStillAppliesAndWrittenOrCommittedThrowsIse() throws Exception {
        start();
        HttpResponse<String> pos = get("/buf-pos");
        assertThat(pos.statusCode()).isEqualTo(200);
        assertThat(pos.body()).as("positive setBufferSize(16384) still raises auto-commit threshold")
                .startsWith("x".repeat(9000) + "y|sz=16384;after9000=false;after9001=false");

        HttpResponse<String> written = get("/buf-written");
        assertThat(written.statusCode()).isEqualTo(200);
        assertThat(written.body()).as("content already written → setBufferSize throws ISE")
                .isEqualTo("hello|afterWritten=ISE");

        HttpResponse<String> committed = get("/buf-committed");
        assertThat(committed.statusCode()).isEqualTo(200);
        assertThat(committed.body()).as("committed response → setBufferSize throws ISE")
                .isEqualTo("hello|afterCommitted=ISE");
    }
}
