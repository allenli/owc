package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.container.LoginConfig;
import com.openweb.owc.container.SecurityConstraint;
import com.openweb.owc.core.lifecycle.LifecycleState;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.PushBuilder;

/**
 * R6-B 安全复评（独立）：HTTP/2 服务端推送（{@code PushBuilderImpl} + {@code Http2Handler.pushStream}）
 * 的负向/滥用测试。此前仓库没有任何 PushBuilder 测试覆盖（全仓 grep 为空），本轮补齐：
 * <ul>
 *   <li>正常推送（客户端 SETTINGS_ENABLE_PUSH=1）可达偶数推送流；</li>
 *   <li>push path 中 CRLF（源自请求参数拼进 {@code path()}）→ 被 {@code validateRequestHeaderValue} 拒绝，不发 PUSH_PROMISE；</li>
 *   <li>push 头值 CRLF → 被拒绝，不发 PUSH_PROMISE；</li>
 *   <li>禁止方法（POST）在 {@code PushBuilderImpl.method} 拒绝；</li>
 *   <li>推送目标命中目标 Context 的 {@code <security-constraint>} → 推送流仍走容器管线并被 401（不绕过约束）。</li>
 * </ul>
 * 说明：authority 固定取父请求 Host、{@code host}/{@code content-length}/连接级头被丢弃、仅 GET/HEAD 会实际推送、
 * 非法 header 名（含 ':' 伪头）被丢弃 —— 见 {@code Http2Handler.pushStream} 代码审查（REPORT 攻击面表）。
 */
class R6SecurityHttp2PushTest {

    @TempDir
    Path tempDir;

    private OwcServer server;

    /** 主请求：按 query 参数调用 PushBuilder；p=path，h=X-Custom 头值，m=method。 */
    public static class PushServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            PushBuilder pb = req.newPushBuilder();
            if (pb == null) {
                resp.getWriter().write("NO_PUSH_BUILDER");
                return;
            }
            String m = req.getParameter("m");
            if (m != null) {
                try {
                    pb.method(m);
                } catch (IllegalArgumentException e) {
                    resp.getWriter().write("METHOD_REJECTED");
                    return;
                }
            }
            String p = req.getParameter("p");
            pb.path(p == null ? "/pushed" : p);
            String h = req.getParameter("h");
            if (h != null) {
                pb.setHeader("X-Custom", h);
            }
            String te = req.getParameter("te");
            if (te != null) {
                pb.setHeader("te", te);
            }
            pb.push();
            resp.getWriter().write("MAIN-OK");
        }
    }

    public static class PushedServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("PUSHED-CONTENT:" + req.getRequestURI()
                    + "|X-Custom=" + req.getHeader("X-Custom")
                    + "|X-Injected=" + req.getHeader("X-Injected")
                    + "|TE=" + req.getHeader("Te"));
        }
    }

    /** 回显 PushBuilder 是否复制了请求的 Authorization 头（未认证请求不得复制）。 */
    public static class AuthProbeServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            PushBuilder pb = req.newPushBuilder();
            resp.getWriter().write("AUTH=" + (pb == null ? "NO_PB" : String.valueOf(pb.getHeader("Authorization"))));
        }
    }

    /** SR4-02：父请求先推 1 个（目标 /slow-pushed 阻塞保活），等其处理中再推第 2 个（达限额应被拒）。 */
    static volatile java.util.concurrent.CountDownLatch PUSH_STARTED = new java.util.concurrent.CountDownLatch(1);
    static volatile java.util.concurrent.CountDownLatch PUSH_RELEASE = new java.util.concurrent.CountDownLatch(1);

    public static class SlowPushedServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            PUSH_STARTED.countDown();
            try {
                PUSH_RELEASE.await(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("SLOW-PUSHED");
        }
    }

    public static class MultiPushServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            PushBuilder pb = req.newPushBuilder();
            if (pb == null) {
                resp.getWriter().write("NO_PUSH_BUILDER");
                return;
            }
            pb.path("/slow-pushed");
            pb.push();
            try {
                PUSH_STARTED.await(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            // 此时首个推送流仍打开（SlowPushedServlet 阻塞中）；限额=1 时该次 push 必须被拒。
            pb.path("/pushed");
            pb.push();
            PUSH_RELEASE.countDown();
            resp.getWriter().write("MAIN-OK");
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

    private void start() throws Exception {
        PUSH_STARTED = new java.util.concurrent.CountDownLatch(1);
        PUSH_RELEASE = new java.util.concurrent.CountDownLatch(1);
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp("", ctx -> {
                    ctx.addServlet("push", PushServlet.class).addMapping("/push");
                    ctx.addServlet("pushed", PushedServlet.class).addMapping("/pushed");
                    ctx.addServlet("secretpushed", PushedServlet.class).addMapping("/secret-pushed");
                    ctx.addServlet("authprobe", AuthProbeServlet.class).addMapping("/authprobe");
                    ctx.addServlet("slowpushed", SlowPushedServlet.class).addMapping("/slow-pushed");
                    ctx.addServlet("multipush", MultiPushServlet.class).addMapping("/multipush");
                })
                .context(ctx -> {
                    // 目标路径 /secret-pushed 受 BASIC + admin 约束；父请求 /push 不受约束。
                    ctx.addSecurityConstraint(new SecurityConstraint(List.of("/secret-pushed"), Set.of(), Set.of(),
                            true, Set.of("admin"), SecurityConstraint.TransportGuarantee.NONE));
                    ctx.setLoginConfig(new LoginConfig("BASIC", "R6B", null, null));
                })
                .start();
    }

    /** 客户端声明 ENABLE_PUSH=1（H2TestClient 默认发送 0；追加 SETTINGS 覆盖为 1）。 */
    private H2TestClient clientWithPushEnabled() throws IOException {
        H2TestClient client = new H2TestClient(server.port());
        client.connectPriorKnowledge(0x2, 1);
        return client;
    }

    /** 客户端声明 ENABLE_PUSH=1 + SETTINGS_MAX_CONCURRENT_STREAMS=peerLimit。 */
    private H2TestClient clientWithPushEnabledAndPeerLimit(int peerLimit) throws IOException {
        H2TestClient client = new H2TestClient(server.port());
        client.connectPriorKnowledge(0x2, 1, 0x3, peerLimit);
        return client;
    }

    @Test
    void validPushIsDeliveredOnEvenStream() throws Exception {
        start();
        try (H2TestClient client = clientWithPushEnabled()) {
            client.sendGet(1, "/push?p=/pushed");
            H2TestClient.Response main = client.await(1);
            assertThat(main.status).isEqualTo(200);
            assertThat(main.bodyText()).isEqualTo("MAIN-OK");
            H2TestClient.Response pushed = client.await(2);
            assertThat(pushed.status).isEqualTo(200);
            assertThat(pushed.bodyText()).contains("PUSHED-CONTENT:/pushed");
            assertThat(client.pushPromises()).isGreaterThanOrEqualTo(1);
        }
    }

    @Test
    void pushPathWithCrlfFromRequestParameterIsRejectedNoPushPromise() throws Exception {
        start();
        try (H2TestClient client = clientWithPushEnabled()) {
            // 请求参数解码后：/pushed\r\nX-Injected: 1 → 拼进 path() → 伪头值含 CRLF
            client.sendGet(1, "/push?p=%2Fpushed%0D%0AX-Injected%3A%201");
            H2TestClient.Response main = client.await(1);
            assertThat(main.status).isEqualTo(200);
            assertThat(client.pushPromises()).as("CRLF path must not produce PUSH_PROMISE").isZero();
        }
    }

    @Test
    void pushHeaderValueWithCrlfIsDroppedAndNotInjectedIntoPushedRequest() throws Exception {
        start();
        try (H2TestClient client = clientWithPushEnabled()) {
            // h 解码后 = "ok\r\nX-Injected: 1" → Http2Handler.pushStream 对每个头值 validateRequestHeaderValue，
            // 非法值被丢弃（整条头不编码），但其余合法头仍推送。
            client.sendGet(1, "/push?p=%2Fpushed&h=ok%0D%0AX-Injected%3A%201");
            H2TestClient.Response main = client.await(1);
            assertThat(main.status).isEqualTo(200);
            assertThat(client.pushPromises()).isEqualTo(1);
            H2TestClient.Response pushed = client.await(2);
            assertThat(pushed.status).isEqualTo(200);
            assertThat(pushed.bodyText())
                    .as("CRLF header value must be dropped; no injected header on pushed request")
                    .contains("X-Custom=null", "X-Injected=null");
        }
    }

    @Test
    void unauthenticatedAuthorizationHeaderIsNotCopiedIntoPushBuilder() throws Exception {
        start();
        try (H2TestClient client = clientWithPushEnabled()) {
            // 未认证端点收到客户端自带 Authorization（例如 BASIC 凭据但无约束）→ PushBuilder 初始化必须
            // 排除 Authorization（Servlet PushBuilder Javadoc），不得复制进 builder/推送请求。
            client.sendGet(1, "/authprobe", java.util.Map.of("Authorization", "Basic dXNlcjpwYXNz"));
            H2TestClient.Response main = client.await(1);
            assertThat(main.status).isEqualTo(200);
            assertThat(main.bodyText()).isEqualTo("AUTH=null");
        }
    }

    @Test
    void forbiddenPushMethodIsRejectedByPushBuilder() throws Exception {
        start();
        try (H2TestClient client = clientWithPushEnabled()) {
            client.sendGet(1, "/push?p=%2Fpushed&m=POST");
            H2TestClient.Response main = client.await(1);
            assertThat(main.bodyText()).isEqualTo("METHOD_REJECTED");
            assertThat(client.pushPromises()).as("POST push must not produce PUSH_PROMISE").isZero();
        }
    }

    @Test
    void pushHeaderTeWithNonTrailersValueIsDroppedFromPushPromise() throws Exception {
        start();
        try (H2TestClient client = clientWithPushEnabled()) {
            // RFC 9113 §8.2.2：PUSH_PROMISE 的 TE 只允许 "trailers"；应用 setHeader("te","gzip") 必须被丢弃。
            client.sendGet(1, "/push?p=/pushed&te=gzip");
            H2TestClient.Response main = client.await(1);
            assertThat(main.status).isEqualTo(200);
            assertThat(client.pushPromises()).isEqualTo(1);
            H2TestClient.Response pushed = client.await(2);
            assertThat(pushed.status).isEqualTo(200);
            assertThat(pushed.bodyText()).as("te:gzip must not be forwarded to pushed request").contains("|TE=null");
            assertThat(client.pushPromiseHeaders(2)).as("PUSH_PROMISE must not contain te:gzip").doesNotContainKey("te");
        }
    }

    @Test
    void pushHeaderTeTrailersIsPreservedInPushPromise() throws Exception {
        start();
        try (H2TestClient client = clientWithPushEnabled()) {
            client.sendGet(1, "/push?p=/pushed&te=trailers");
            H2TestClient.Response main = client.await(1);
            assertThat(main.status).isEqualTo(200);
            H2TestClient.Response pushed = client.await(2);
            assertThat(pushed.status).isEqualTo(200);
            assertThat(pushed.bodyText()).contains("|TE=trailers");
            assertThat(client.pushPromiseHeaders(2).get("te")).containsExactly("trailers");
        }
    }

    @Test
    void zeroPeerMaxConcurrentStreamsPreventsPush() throws Exception {
        start();
        try (H2TestClient client = clientWithPushEnabledAndPeerLimit(0)) {
            // RFC 9113 §8.4.2：对端 SETTINGS_MAX_CONCURRENT_STREAMS=0 时不得打开推送响应流。
            client.sendGet(1, "/push?p=/pushed");
            H2TestClient.Response main = client.await(1);
            assertThat(main.status).isEqualTo(200);
            assertThat(main.bodyText()).isEqualTo("MAIN-OK");
            assertThat(client.pushPromises()).as("maxConcurrentStreams=0 must suppress PUSH_PROMISE").isZero();
            assertThat(client.response(2)).as("no pushed stream must be created").isNull();
        }
    }

    @Test
    void peerMaxConcurrentStreamsLimitsConcurrentPushAndAllowsAfterRelease() throws Exception {
        start();
        try (H2TestClient client = clientWithPushEnabledAndPeerLimit(1)) {
            client.sendGet(1, "/multipush");
            H2TestClient.Response main = client.await(1);
            assertThat(main.status).isEqualTo(200);
            assertThat(main.bodyText()).isEqualTo("MAIN-OK");
            H2TestClient.Response first = client.await(2);
            assertThat(first.status).isEqualTo(200);
            assertThat(first.bodyText()).isEqualTo("SLOW-PUSHED");
            assertThat(client.pushPromises()).as("only the first push fits the peer limit of 1").isEqualTo(1);
            assertThat(client.response(4)).as("second concurrent push must not open stream 4").isNull();
            // 释放后（流 2 已完成）同一连接可再推：第二个被拒的 push 不消耗流号 → 新推送仍为偶数流 4。
            client.sendGet(3, "/push?p=/pushed");
            H2TestClient.Response main2 = client.await(3);
            assertThat(main2.status).isEqualTo(200);
            assertThat(main2.bodyText()).isEqualTo("MAIN-OK");
            H2TestClient.Response second = client.await(4);
            assertThat(second.status).isEqualTo(200);
            assertThat(second.bodyText()).contains("PUSHED-CONTENT:/pushed");
            assertThat(client.pushPromises()).isEqualTo(2);
        }
    }

    @Test
    void pushedStreamStillEnforcesTargetUrlSecurityConstraint() throws Exception {
        start();
        try (H2TestClient client = clientWithPushEnabled()) {
            client.sendGet(1, "/push?p=/secret-pushed");
            H2TestClient.Response main = client.await(1);
            assertThat(main.status).isEqualTo(200);
            H2TestClient.Response pushed = client.await(2);
            assertThat(pushed.status).as("pushed stream to a constrained path must be challenged").isEqualTo(401);
            assertThat(pushed.bodyText()).doesNotContain("PUSHED-CONTENT");
        }
    }
}
