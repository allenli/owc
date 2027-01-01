package com.openweb.owc.connector;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.openweb.owc.core.scheduler.DefaultScheduler;
import com.openweb.owc.core.scheduler.Scheduler;

/**
 * 连接器端到端集成测试：真实 Socket ↔ NIO Endpoint ↔ EchoRequestAdapter。
 */
class Http11ConnectorTest {

    private Scheduler scheduler;
    private Http11Connector connector;

    private void startConnector(ConnectorConfig.Builder builder) throws Exception {
        scheduler = new DefaultScheduler(1);
        ConnectorConfig config = builder.bindHost("127.0.0.1").port(0).build();
        connector = new Http11Connector(config, scheduler);
        connector.setAdapter(new EchoRequestAdapter());
        connector.init();
        connector.start();
    }

    @BeforeEach
    void setUp() throws Exception {
        startConnector(ConnectorConfig.builder());
    }

    @AfterEach
    void tearDown() throws Exception {
        if (connector != null) {
            if (connector.getState() == com.openweb.owc.core.lifecycle.LifecycleState.STARTED) {
                connector.stop();
            }
            connector.destroy();
        }
        if (scheduler != null) {
            scheduler.shutdown();
        }
    }

    private int port() {
        return connector.port();
    }

    // ------------------------------------------------------------------
    // 基本请求响应
    // ------------------------------------------------------------------

    @Test
    void simpleGetReturnsEchoResponse() throws Exception {
        try (RawClient client = new RawClient(port())) {
            client.send("GET /hello?x=1 HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n");
            Res res = client.readResponse();
            assertThat(res.code).isEqualTo(200);
            assertThat(res.body).contains("OWC Echo: GET /hello?x=1");
            assertThat(res.headers.get("content-type")).contains("text/plain");
            assertThat(res.headers.get("server")).isEqualTo("OWC");
            assertThat(res.headers.get("date")).endsWith("GMT");
            assertThat(Integer.parseInt(res.headers.get("content-length"))).isEqualTo(res.body.getBytes(StandardCharsets.UTF_8).length);
        }
    }

    @Test
    void postBodyIsEchoed() throws Exception {
        try (RawClient client = new RawClient(port())) {
            client.send("POST /echo HTTP/1.1\r\nHost: h\r\nContent-Length: 11\r\nConnection: close\r\n\r\nhello world");
            Res res = client.readResponse();
            assertThat(res.code).isEqualTo(200);
            assertThat(res.body).endsWith("hello world");
        }
    }

    @Test
    void chunkedRequestBodyIsDecoded() throws Exception {
        try (RawClient client = new RawClient(port())) {
            client.send("POST /up HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                    + "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n");
            Res res = client.readResponse();
            assertThat(res.code).isEqualTo(200);
            assertThat(res.body).endsWith("hello world");
        }
    }

    @Test
    void headRequestHasNoBodyButContentLength() throws Exception {
        try (RawClient client = new RawClient(port())) {
            client.send("HEAD /x HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n");
            Res res = client.readResponse();
            assertThat(res.code).isEqualTo(200);
            assertThat(res.headers).containsKey("content-length");
            assertThat(res.body).isEmpty();
        }
    }

    @Test
    void headProtocolErrorResponseHasNoBodyButKeepsContentLength() throws Exception {
        // 2026-12-26 R8 R6-HTTP-11（RFC 9110 §9.3.2）：HEAD + 畸形头错误响应不得发消息体，保留 Content-Length。
        try (RawClient client = new RawClient(port())) {
            client.send("HEAD /x HTTP/1.1\r\nHost: h\r\nBad Header\r\n\r\n");
            client.socket.setSoTimeout(3000);
            String raw = new String(client.in.readAllBytes(), StandardCharsets.ISO_8859_1);
            assertThat(raw).startsWith("HTTP/1.1 400 Bad Request\r\n");
            assertThat(raw).contains("Content-Length: 16\r\n");
            assertThat(raw).contains("Connection: close\r\n");
            int sep = raw.indexOf("\r\n\r\n");
            assertThat(sep).isGreaterThan(0);
            assertThat(raw.substring(sep + 4)).as("HEAD 错误响应不得携带消息体").isEmpty();

            // GET 对照：同样 400 仍带 16 字节消息体
            try (RawClient get = new RawClient(port())) {
                get.send("GET /x HTTP/1.1\r\nHost: h\r\nBad Header\r\n\r\n");
                get.socket.setSoTimeout(3000);
                String getRaw = new String(get.in.readAllBytes(), StandardCharsets.ISO_8859_1);
                assertThat(getRaw).startsWith("HTTP/1.1 400 Bad Request\r\n");
                assertThat(getRaw).endsWith("\r\n\r\n400 Bad Request\n");
            }
        }
    }

    @Test
    void jdkHttpClientRoundTrip() throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port() + "/ping?q=1"))
                .timeout(Duration.ofSeconds(5))
                .header("X-Test", "yes")
                .GET().build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("OWC Echo: GET /ping?q=1");
        assertThat(response.headers().firstValue("server")).contains("OWC");
    }

    // ------------------------------------------------------------------
    // keep-alive
    // ------------------------------------------------------------------

    @Test
    void keepAliveReusesSameConnectionForMultipleRequests() throws Exception {
        try (RawClient client = new RawClient(port())) {
            client.send("GET /one HTTP/1.1\r\nHost: h\r\n\r\n");
            Res first = client.readResponse();
            assertThat(first.code).isEqualTo(200);
            assertThat(first.body).contains("/one");
            assertThat(first.headers.get("connection")).isNull(); // HTTP/1.1 默认保持，无需显式头

            client.send("GET /two HTTP/1.1\r\nHost: h\r\n\r\n");
            Res second = client.readResponse();
            assertThat(second.code).isEqualTo(200);
            assertThat(second.body).contains("/two");

            client.send("GET /three HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n");
            Res third = client.readResponse();
            assertThat(third.code).isEqualTo(200);
            assertThat(third.headers.get("connection")).isEqualTo("close");
            assertThat(client.isEof()).isTrue();
        }
    }

    @Test
    void http10DefaultsToCloseUnlessKeepAliveRequested() throws Exception {
        try (RawClient client = new RawClient(port())) {
            client.send("GET /x HTTP/1.0\r\nHost: h\r\n\r\n");
            Res res = client.readResponse();
            assertThat(res.code).isEqualTo(200);
            assertThat(res.headers.get("connection")).isEqualTo("close");
            assertThat(client.isEof()).isTrue();
        }
        try (RawClient client = new RawClient(port())) {
            client.send("GET /x HTTP/1.0\r\nHost: h\r\nConnection: keep-alive\r\n\r\n");
            Res res = client.readResponse();
            assertThat(res.code).isEqualTo(200);
            assertThat(res.headers.get("connection")).isEqualTo("keep-alive");
            client.send("GET /y HTTP/1.0\r\nHost: h\r\nConnection: keep-alive\r\n\r\n");
            Res res2 = client.readResponse();
            assertThat(res2.code).isEqualTo(200);
            assertThat(res2.body).contains("/y");
        }
    }

    @Test
    void pipelinedRequestsInOneWriteAreBothServed() throws Exception {
        try (RawClient client = new RawClient(port())) {
            client.send("GET /pipe-one HTTP/1.1\r\nHost: h\r\n\r\nGET /pipe-two HTTP/1.1\r\nHost: h\r\n\r\n");
            Res first = client.readResponse();
            Res second = client.readResponse();
            assertThat(first.code).isEqualTo(200);
            assertThat(first.body).contains("/pipe-one");
            assertThat(second.code).isEqualTo(200);
            assertThat(second.body).contains("/pipe-two");

            // 两个响应均正常返回后连接仍可复用
            client.send("GET /pipe-three HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n");
            Res third = client.readResponse();
            assertThat(third.code).isEqualTo(200);
            assertThat(third.body).contains("/pipe-three");
            assertThat(client.isEof()).isTrue();
        }
    }

    @Test
    void threadModelDefaultsMatchDesign() {
        ConnectorConfig defaults = ConnectorConfig.builder().build();
        // 设计（technical-architecture.md §5）：Poller = min(2, CPU) / Connector；超时清扫周期 5s
        assertThat(defaults.pollerThreads())
                .isEqualTo(Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors())));
        assertThat(defaults.sweepIntervalMs()).isEqualTo(5000);
        assertThat(defaults.maxThreads()).isEqualTo(ConnectorConfig.DEFAULT_MAX_THREADS);
        assertThat(defaults.maxQueueSize()).isEqualTo(ConnectorConfig.DEFAULT_MAX_QUEUE_SIZE);
    }

    // ------------------------------------------------------------------
    // 畸形请求 / 安全
    // ------------------------------------------------------------------

    @Test
    void malformedRequestReturns400AndClosesConnection() throws Exception {
        try (RawClient client = new RawClient(port())) {
            client.send("THIS IS NOT HTTP\r\n\r\n");
            Res res = client.readResponse();
            assertThat(res.code).isEqualTo(400);
            assertThat(client.isEof()).isTrue();
        }
    }

    @Test
    void requestSmugglingTeClConflictReturns400AndCloses() throws Exception {
        try (RawClient client = new RawClient(port())) {
            client.send("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n");
            Res res = client.readResponse();
            assertThat(res.code).isEqualTo(400);
            assertThat(client.isEof()).isTrue();
        }
    }

    @Test
    void missingHostReturns400() throws Exception {
        try (RawClient client = new RawClient(port())) {
            client.send("GET / HTTP/1.1\r\nUser-Agent: x\r\n\r\n");
            assertThat(client.readResponse().code).isEqualTo(400);
        }
    }

    @Test
    void oversizedContentLengthReturns413() throws Exception {
        try (RawClient client = new RawClient(port())) {
            client.send("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 20000000\r\n\r\n");
            Res res = client.readResponse();
            assertThat(res.code).isEqualTo(413);
            assertThat(client.isEof()).isTrue();
        }
    }

    @Test
    void oversizedHeaderReturns431() throws Exception {
        try (RawClient client = new RawClient(port())) {
            client.send("GET / HTTP/1.1\r\nHost: h\r\nX-Big: " + "a".repeat(17000) + "\r\n\r\n");
            assertThat(client.readResponse().code).isEqualTo(431);
        }
    }

    @Test
    void pathTraversalReturns400() throws Exception {
        try (RawClient client = new RawClient(port())) {
            client.send("GET /a/../../etc/passwd HTTP/1.1\r\nHost: h\r\n\r\n");
            assertThat(client.readResponse().code).isEqualTo(400);
        }
    }

    @Test
    void unsupportedMethodReturns501() throws Exception {
        try (RawClient client = new RawClient(port())) {
            client.send("FOOBAR / HTTP/1.1\r\nHost: h\r\n\r\n");
            assertThat(client.readResponse().code).isEqualTo(501);
        }
    }

    // ------------------------------------------------------------------
    // 100-continue
    // ------------------------------------------------------------------

    @Test
    void expect100ContinueSendsInterimThenFinalResponse() throws Exception {
        try (RawClient client = new RawClient(port())) {
            client.send("POST /echo HTTP/1.1\r\nHost: h\r\nContent-Length: 5\r\nExpect: 100-continue\r\nConnection: close\r\n\r\n");
            Res interim = client.readResponse();
            assertThat(interim.code).isEqualTo(100);
            client.send("hello");
            Res finalRes = client.readResponse();
            assertThat(finalRes.code).isEqualTo(200);
            assertThat(finalRes.body).endsWith("hello");
        }
    }

    // ------------------------------------------------------------------
    // 并发
    // ------------------------------------------------------------------

    @Test
    void concurrentRequestsAreServed() throws Exception {
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        int threads = 16;
        int perThread = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int id = t;
                tasks.add(() -> {
                    int ok = 0;
                    for (int i = 0; i < perThread; i++) {
                        HttpRequest req = HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + port() + "/c/" + id + "/" + i))
                                .timeout(Duration.ofSeconds(5)).GET().build();
                        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                        if (resp.statusCode() == 200 && resp.body().contains("/c/" + id + "/" + i)) {
                            ok++;
                        }
                    }
                    return ok;
                });
            }
            int total = 0;
            for (Future<Integer> f : pool.invokeAll(tasks)) {
                total += f.get();
            }
            assertThat(total).isEqualTo(threads * perThread);
        } finally {
            pool.shutdownNow();
            client.close();
        }
    }

    // ------------------------------------------------------------------
    // 超时
    // ------------------------------------------------------------------

    @Test
    void keepAliveTimeoutClosesIdleConnection() throws Exception {
        // 重新以较短 keep-alive 超时启动
        connector.stop();
        connector.destroy();
        scheduler.shutdown();
        // R6 F-02 收紧：connectionTimeoutMs 明显大于 keepAliveTimeoutMs，必须按 keepAliveTimeoutMs 回收
        startConnector(ConnectorConfig.builder().keepAliveTimeoutMs(300).connectionTimeoutMs(5000).sweepIntervalMs(50));

        try (RawClient client = new RawClient(port())) {
            client.send("GET /x HTTP/1.1\r\nHost: h\r\n\r\n");
            assertThat(client.readResponse().code).isEqualTo(200);
            client.socket.setSoTimeout(5000);
            long t0 = System.currentTimeMillis();
            int b = client.in.read();
            long elapsed = System.currentTimeMillis() - t0;
            assertThat(b).isEqualTo(-1); // 被 keep-alive 超时关闭
            assertThat(elapsed).as("idle keep-alive closes by keepAliveTimeoutMs=300, not connectionTimeoutMs=5000")
                    .isLessThan(1500);
        }
    }

    @Test
    void headerTimeoutClosesSlowRequest() throws Exception {
        connector.stop();
        connector.destroy();
        scheduler.shutdown();
        startConnector(ConnectorConfig.builder().headerTimeoutMs(300).connectionTimeoutMs(3000).sweepIntervalMs(100));

        try (RawClient client = new RawClient(port())) {
            client.send("GET / HTTP/1.1\r\nHost: h\r\n"); // 头部不完整
            Thread.sleep(1500);
            client.socket.setSoTimeout(3000);
            int b = client.in.read();
            assertThat(b).isEqualTo(-1); // 慢速请求被清扫
        }
    }

    // ------------------------------------------------------------------
    // 测试客户端
    // ------------------------------------------------------------------

    static final class Res {
        final int code;
        final Map<String, String> headers;
        final String body;

        Res(int code, Map<String, String> headers, String body) {
            this.code = code;
            this.headers = headers;
            this.body = body;
        }
    }

    static final class RawClient implements Closeable {
        final Socket socket;
        final BufferedInputStream in;
        final OutputStream out;

        RawClient(int port) throws IOException {
            socket = new Socket();
            socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
            socket.setSoTimeout(5000);
            in = new BufferedInputStream(socket.getInputStream());
            out = socket.getOutputStream();
        }

        void send(String raw) throws IOException {
            out.write(raw.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        }

        Res readResponse() throws IOException {
            String statusLine = readLine();
            if (statusLine == null) {
                return null;
            }
            String[] parts = statusLine.split(" ", 3);
            int code = Integer.parseInt(parts[1]);
            Map<String, String> headers = new LinkedHashMap<>();
            String line;
            while ((line = readLine()) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) {
                    headers.put(line.substring(0, c).trim().toLowerCase(Locale.ROOT),
                            line.substring(c + 1).trim());
                }
            }
            int len = 0;
            String cl = headers.get("content-length");
            if (cl != null) {
                len = Integer.parseInt(cl);
            }
            byte[] body = new byte[len];
            int read = 0;
            while (read < len) {
                int n = in.read(body, read, len - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
            return new Res(code, headers, new String(body, 0, read, StandardCharsets.UTF_8));
        }

        String readLine() throws IOException {
            StringBuilder sb = new StringBuilder();
            int prev = -1;
            while (true) {
                int b = in.read();
                if (b < 0) {
                    return sb.length() == 0 ? null : sb.toString();
                }
                if (b == '\n') {
                    if (prev == '\r') {
                        sb.setLength(sb.length() - 1);
                    }
                    return sb.toString();
                }
                sb.append((char) b);
                prev = b;
            }
        }

        boolean isEof() throws IOException {
            return in.read() == -1;
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
