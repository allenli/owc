package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.connector.http2.Hpack;
import com.openweb.owc.core.lifecycle.LifecycleState;

import owctest.web.MultipartEchoServlet;

/**
 * 2026-12-26 R6 严格审查回归（r6-cross F1/F2）：
 *  - F1: HTTP/2 StreamError（如 streaming body 收到无 END_STREAM 的 trailing HEADERS）必须走 abortStream 完整清理：
 *    RST 后 Worker 从 StreamingRequestBody.read() 解除、streams 表项移除（maxConcurrentStreams 槽位释放）、连接仍可用；
 *  - F2: HTTP/2 worker 池拒绝时先发 503（不再因先置 cancelled 而静默无帧）。
 */
class Http2StreamErrorCleanupIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;

    public static class SlowServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            try {
                Thread.sleep(2500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("slow");
        }
    }

    public static class OkServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("ok");
        }
    }

    private void start(String configJson) throws Exception {
        Path uploads = tempDir.resolve("uploads");
        Files.createDirectories(uploads);
        if (configJson != null) {
            Path conf = tempDir.resolve("conf");
            Files.createDirectories(conf);
            Files.writeString(conf.resolve("server.json"), configJson, StandardCharsets.UTF_8);
        }
        OwcServerBuilder builder = OwcServerBuilder.create().baseDir(tempDir).port(0);
        server = builder.webapp(ctx -> {
            ServletRegistration.Dynamic upload = ctx.addServlet("upload", MultipartEchoServlet.class);
            upload.addMapping("/h2/upload");
            upload.setMultipartConfig(new MultipartConfigElement(uploads.toString(), -1, -1, 0));
            ctx.addServlet("ok", OkServlet.class).addMapping("/h2/ok");
            ctx.addServlet("slow", SlowServlet.class).addMapping("/h2/slow");
        }).start();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (server != null) {
                if (server.getState() == LifecycleState.STARTED) {
                    server.stop();
                }
                if (server.getState() != LifecycleState.DESTROYED) {
                    server.destroy();
                }
            }
        } finally {
            server = null;
        }
    }

    private static List<Hpack.Header> postHeaders(String path, String contentType) {
        List<Hpack.Header> hs = new ArrayList<>();
        hs.add(new Hpack.Header(":method", "POST"));
        hs.add(new Hpack.Header(":scheme", "http"));
        hs.add(new Hpack.Header(":path", path));
        hs.add(new Hpack.Header(":authority", "127.0.0.1"));
        hs.add(new Hpack.Header("content-type", contentType));
        return hs;
    }

    private static int countBlockedWorkers() {
        int n = 0;
        for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
            String name = e.getKey().getName();
            if (!name.startsWith("owc-http-worker-")) {
                continue;
            }
            StackTraceElement[] st = e.getValue();
            if (st.length == 0) {
                continue;
            }
            String top = st[0].getClassName() + "." + st[0].getMethodName();
            String all = new String();
            for (StackTraceElement el : st) {
                all += el.getClassName() + "." + el.getMethodName() + ";";
            }
            if (all.contains("StreamingRequestBody.read") || all.contains("MultipartReader")) {
                n++;
                System.out.println("[R6PROBE] blocked worker " + name + " top=" + top + " wait="
                        + e.getKey().getState() + " stack=" + all);
            }
        }
        return n;
    }

    // ------------------------------------------------------------------
    // Probe 1: trailing HEADERS without END_STREAM on an in-flight streaming multipart body
    // ------------------------------------------------------------------
    @Test
    void streamErrorWakesBlockedWorkerAndRemovesStream() throws Exception {
        // 1 worker only: one leaked worker blocks all further requests on the server.
        start("{\"limits\": {\"maxThreads\": 1, \"maxQueueSize\": 1},"
                + " \"connectors\": [{\"port\": 0, \"http2\": {\"maxConcurrentStreams\": 2}}]}");
        String boundary = "----r6probe";
        String ct = "multipart/form-data; boundary=" + boundary;

        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            // multipart/form-data, no content-length, no END_STREAM -> h2 streaming dispatch
            client.sendHeaders(1, postHeaders("/h2/upload", ct), false);
            // send a partial body so the multipart parser is definitely blocked waiting for more
            client.sendData(1, ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"title\"\r\n\r\n"
                    + "hello").getBytes(StandardCharsets.US_ASCII), false);
            // give the worker time to dispatch and block in read()
            Thread.sleep(800);
            System.out.println("[R6PROBE] before invalid trailers: blockedWorkers=" + countBlockedWorkers());
            // trailing HEADERS without END_STREAM -> StreamError(PROTOCOL_ERROR)
            client.sendTrailers(1, Map.of("x-foo", "bar"), false);
            H2TestClient.Response r = client.awaitEnd(1, 4_000);
            System.out.println("[R6PROBE] stream1 response=" + (r == null ? "null"
                    : ("rst=" + r.rstError + " status=" + r.status + " end=" + r.endStream)));
            assertThat(r).isNotNull();
            assertThat(r.rstError).as("server should RST_STREAM(PROTOCOL_ERROR)").isEqualTo(0x1);

            Thread.sleep(800);
            int blocked = countBlockedWorkers();
            System.out.println("[R6PROBE] after invalid trailers: blockedWorkers=" + blocked);

            // Is the worker blocked in StreamingRequestBody.read() (not in the servlet doing work)?
            boolean stuck = false;
            for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
                if (!e.getKey().getName().startsWith("owc-http-worker-")) {
                    continue;
                }
                for (StackTraceElement el : e.getValue()) {
                    if (el.getClassName().endsWith("StreamingRequestBody")
                            && el.getMethodName().equals("read")) {
                        stuck = true;
                    }
                }
            }
            System.out.println("[R6PROBE] worker stuck in StreamingRequestBody.read()=" + stuck);

            // A normal follow-up request should be served by the worker; if the worker leaked it never will.
            client.sendGet(3, "/h2/ok");
            H2TestClient.Response ok = client.awaitEnd(3, 4_000);
            System.out.println("[R6PROBE] follow-up GET /h2/ok response=" + (ok == null ? "null"
                    : ("status=" + ok.status + " rst=" + ok.rstError + " end=" + ok.endStream)));
            assertThat(stuck).as("F1 修复后 worker 不应再卡在 StreamingRequestBody.read()").isFalse();
            assertThat(blocked).as("F1 修复后无阻塞 worker").isZero();
            assertThat(ok).as("follow-up GET should have been answered (not null)").isNotNull();
            assertThat(ok.status).isEqualTo(200);
        }
    }

    // ------------------------------------------------------------------
    // Probe 2: cancelled stream left in streams table -> consumes maxConcurrentStreams slot forever
    // ------------------------------------------------------------------
    @Test
    void streamErrorRemovesStreamSoMaxConcurrentStreamsSlotIsReleased() throws Exception {
        start("{\"limits\": {\"maxThreads\": 8, \"maxQueueSize\": 8},"
                + " \"connectors\": [{\"port\": 0, \"http2\": {\"maxConcurrentStreams\": 1}}]}");
        String boundary = "----r6probe2";
        String ct = "multipart/form-data; boundary=" + boundary;
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendHeaders(1, postHeaders("/h2/upload", ct), false);
            client.sendData(1, ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"title\"\r\n\r\n"
                    + "hello").getBytes(StandardCharsets.US_ASCII), false);
            Thread.sleep(500);
            client.sendTrailers(1, Map.of("x-foo", "bar"), false);
            H2TestClient.Response r1 = client.awaitEnd(1, 4_000);
            System.out.println("[R6PROBE2] stream1 rst=" + (r1 == null ? "null" : r1.rstError));

            // maxConcurrentStreams=1: if the cancelled stream was removed, stream 3 should be served (200).
            client.sendGet(3, "/h2/ok");
            H2TestClient.Response r3 = client.awaitEnd(3, 4_000);
            System.out.println("[R6PROBE2] stream3 (GET /h2/ok) => " + (r3 == null ? "null"
                    : ("status=" + r3.status + " rst=" + r3.rstError + " end=" + r3.endStream)));
            assertThat(r3).isNotNull();
            assertThat(r3.status).as("F1 修复后 cancelled stream 已移除：maxConcurrentStreams=1 下新流应 200").isEqualTo(200);
        }
    }

    // ------------------------------------------------------------------
    // Probe 3: HTTP/2 worker-pool rejection: is any response/RST ever sent?
    // ------------------------------------------------------------------
    @Test
    void workerPoolRejectionSends503() throws Exception {
        start("{\"limits\": {\"maxThreads\": 1, \"maxQueueSize\": 1}}");
        try (H2TestClient client = new H2TestClient(server.port())) {
            client.connectPriorKnowledge();
            client.sendGet(1, "/h2/slow"); // occupies the only worker for 2.5s
            Thread.sleep(300);
            client.sendGet(3, "/h2/slow"); // queued
            Thread.sleep(300);
            client.sendGet(5, "/h2/ok");   // rejected by ThreadPoolExecutor(AbortPolicy)
            H2TestClient.Response r5 = client.awaitEnd(5, 3_000);
            System.out.println("[R6PROBE3] rejected stream5 => " + (r5 == null ? "null (no response, no RST)"
                    : ("status=" + r5.status + " rst=" + r5.rstError + " end=" + r5.endStream
                    + " body=" + r5.bodyText())));
            assertThat(r5).as("F2 修复后 rejected stream 必须收到 503 响应（而非无帧挂起）").isNotNull();
            assertThat(r5.status).isEqualTo(503);
            assertThat(r5.endStream).isTrue();
        }
    }
}
