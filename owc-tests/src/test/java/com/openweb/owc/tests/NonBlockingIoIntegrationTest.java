package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.servlet.ApplicationContextImpl;

/**
 * 非阻塞 IO（Servlet 3.1+ 的 {@link ReadListener} / {@link WriteListener}）端到端测试（2026-12-25 追加）。
 *
 * <p>OWC 的请求体/响应体在容器内全量缓冲 → isReady() 恒 true，回调在 AsyncContext.start 的异步线程触发：
 * ReadListener → onDataAvailable（可有进展地多次）→ onAllDataRead；WriteListener → onWritePossible；
 * 回调抛错 → onError。需在 startAsync() 之后设置 listener；null → NullPointerException（Servlet 6.0 / TCK readlistener1）；未异步 → IllegalStateException。</p>
 */
class NonBlockingIoIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    private void start(java.util.function.Consumer<ApplicationContextImpl> configurer) throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp("", configurer)
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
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
                        .timeout(Duration.ofSeconds(15)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                        .timeout(Duration.ofSeconds(15)).header("Content-Type", "text/plain")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    // ------------------------------------------------------------------
    // 测试用 Servlet
    // ------------------------------------------------------------------

    /** 每次 onDataAvailable 只读 5 字节（依赖容器在有进展时重复回调），读完 onAllDataRead 写回结果并 complete。 */
    public static class ReadListenerServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) {
            AsyncContext ctx = req.startAsync();
            try {
                ServletInputStream in = req.getInputStream();
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                AtomicInteger calls = new AtomicInteger();
                in.setReadListener(new ReadListener() {
                    @Override
                    public void onDataAvailable() throws IOException {
                        calls.incrementAndGet();
                        byte[] tmp = new byte[5];
                        int n = in.read(tmp, 0, tmp.length);
                        if (n > 0) {
                            buf.write(tmp, 0, n);
                        }
                    }

                    @Override
                    public void onAllDataRead() {
                        try {
                            resp.setContentType("text/plain;charset=UTF-8");
                            resp.getWriter().write("data=" + buf.toString(StandardCharsets.UTF_8)
                                    + ";calls=" + calls.get() + ";finished=" + in.isFinished()
                                    + ";ready=" + in.isReady());
                        } catch (IOException ignored) {
                            // ignore
                        } finally {
                            ctx.complete();
                        }
                    }

                    @Override
                    public void onError(Throwable t) {
                        ctx.complete();
                    }
                });
            } catch (IOException e) {
                ctx.complete();
            }
        }
    }

    /** 在 onWritePossible 内 while(isReady()) 分块写出，写完 complete。 */
    public static class WriteListenerServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            AsyncContext ctx = req.startAsync();
            try {
                resp.setContentType("text/plain;charset=UTF-8");
                ServletOutputStream out = resp.getOutputStream();
                String[] chunks = {"write-", "nonblocking-", "ok"};
                int[] idx = {0};
                out.setWriteListener(new WriteListener() {
                    @Override
                    public void onWritePossible() throws IOException {
                        while (out.isReady() && idx[0] < chunks.length) {
                            out.write(chunks[idx[0]++].getBytes(StandardCharsets.UTF_8));
                        }
                        if (idx[0] >= chunks.length) {
                            ctx.complete();
                        }
                    }

                    @Override
                    public void onError(Throwable t) {
                        ctx.complete();
                    }
                });
            } catch (IOException e) {
                ctx.complete();
            }
        }
    }

    /** 校验：未 startAsync → IllegalStateException；null listener → NullPointerException；isReady 恒 true。 */
    public static class NonBlockingSpecServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            ServletInputStream in = req.getInputStream();
            ServletOutputStream out = resp.getOutputStream();
            StringBuilder sb = new StringBuilder();
            ReadListener noopRead = new ReadListener() {
                @Override
                public void onDataAvailable() {
                }

                @Override
                public void onAllDataRead() {
                }

                @Override
                public void onError(Throwable t) {
                }
            };
            WriteListener noopWrite = new WriteListener() {
                @Override
                public void onWritePossible() {
                }

                @Override
                public void onError(Throwable t) {
                }
            };
            try {
                in.setReadListener(noopRead);
            } catch (IllegalStateException e) {
                sb.append("readBeforeAsync=ISE;");
            }
            try {
                out.setWriteListener(noopWrite);
            } catch (IllegalStateException e) {
                sb.append("writeBeforeAsync=ISE;");
            }
            AsyncContext ctx = req.startAsync();
            try {
                in.setReadListener(null);
            } catch (NullPointerException e) {
                sb.append("readNull=NPE;");
            }
            try {
                out.setWriteListener(null);
            } catch (NullPointerException e) {
                sb.append("writeNull=NPE;");
            }
            sb.append("ready=").append(in.isReady()).append(',').append(out.isReady()).append(';');
            resp.setContentType("text/plain;charset=UTF-8");
            // 已取 getOutputStream()（用于 setWriteListener 校验）→ 不能再用 getWriter()，统一用输出流写
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            in.setReadListener(new ReadListener() {
                @Override
                public void onDataAvailable() {
                }

                @Override
                public void onAllDataRead() {
                    try {
                        out.write("allRead=true".getBytes(StandardCharsets.UTF_8));
                    } catch (IOException ignored) {
                        // ignore
                    }
                    ctx.complete();
                }

                @Override
                public void onError(Throwable t) {
                    ctx.complete();
                }
            });
        }
    }

    /** onDataAvailable 抛错 → 容器回调 onError(Throwable)；onError 写回错误信息并 complete。 */
    public static class ReadErrorServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) {
            AsyncContext ctx = req.startAsync();
            try {
                ServletInputStream in = req.getInputStream();
                in.setReadListener(new ReadListener() {
                    @Override
                    public void onDataAvailable() {
                        throw new IllegalStateException("boom");
                    }

                    @Override
                    public void onAllDataRead() {
                        ctx.complete();
                    }

                    @Override
                    public void onError(Throwable t) {
                        try {
                            resp.setContentType("text/plain;charset=UTF-8");
                            resp.getWriter().write("error=" + t.getClass().getSimpleName() + ":" + t.getMessage());
                        } catch (IOException ignored) {
                            // ignore
                        }
                        ctx.complete();
                    }
                });
            } catch (IOException e) {
                ctx.complete();
            }
        }
    }

    // ------------------------------------------------------------------
    // 测试
    // ------------------------------------------------------------------

    @Test
    void readListenerGetsBodyInRepeatedCallbacksAndAllDataRead() throws Exception {
        start(ctx -> {
            var reg = ctx.addServlet("readnb", ReadListenerServlet.class);
            reg.setAsyncSupported(true);
            reg.addMapping("/read-nb");
        });
        String payload = "nonblocking-read-payload-0123456789";
        HttpResponse<String> res = post("/read-nb", payload);
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo(
                "data=" + payload + ";calls=" + res.body().replaceAll(".*;calls=(\\d+).*", "$1")
                        + ";finished=true;ready=true");
        // 5 字节/次、载荷 34 字节 → 至少多次 onDataAvailable 回调
        int calls = Integer.parseInt(res.body().replaceAll(".*;calls=(\\d+).*", "$1"));
        assertThat(calls).isGreaterThanOrEqualTo(2);
    }

    @Test
    void writeListenerWritesResponseAndCompletesAsync() throws Exception {
        start(ctx -> {
            var reg = ctx.addServlet("writenb", WriteListenerServlet.class);
            reg.setAsyncSupported(true);
            reg.addMapping("/write-nb");
        });
        HttpResponse<String> res = get("/write-nb");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("write-nonblocking-ok");
    }

    @Test
    void nonBlockingIoRequiresAsyncModeAndNonNullListener() throws Exception {
        start(ctx -> {
            var reg = ctx.addServlet("nbspec", NonBlockingSpecServlet.class);
            reg.setAsyncSupported(true);
            reg.addMapping("/nb-spec");
        });
        HttpResponse<String> res = get("/nb-spec");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo(
                "readBeforeAsync=ISE;writeBeforeAsync=ISE;readNull=NPE;writeNull=NPE;ready=true,true;allRead=true");
    }

    @Test
    void readListenerCallbackFailureInvokesOnError() throws Exception {
        start(ctx -> {
            var reg = ctx.addServlet("readerr", ReadErrorServlet.class);
            reg.setAsyncSupported(true);
            reg.addMapping("/read-err");
        });
        HttpResponse<String> res = post("/read-err", "abc");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("error=IllegalStateException:boom");
    }
}
