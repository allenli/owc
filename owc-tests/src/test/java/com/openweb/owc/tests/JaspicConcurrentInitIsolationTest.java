package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import owctest.web.jaspic.ConcurrentIsolationSam;

/**
 * R7-SR3-01 正式并发回归（原临时探针）：{@code ServerAuthModule} 实例共享、{@code initialize} 把
 * handler/requestPolicy 保存到字段。两个并发请求（不同 user × N 轮，SAM 内 CyclicBarrier 加宽窗口）：
 * <ul>
 *   <li>每个响应必须拿到<b>自己的</b> Principal（username == 请求参数），不得跨用户串 handler；</li>
 *   <li>公共/受保护并发时，每个请求的 requestPolicy.isMandatory 与 MessageInfo map mandatory 都必须
 *       与自己的资源一致（不得被另一上下文的 initialize 覆盖）；</li>
 *   <li>initialize 按 ServerAuthContext 只执行一次（公共=1；公共+受保护=2），不是每请求一次。</li>
 * </ul>
 */
class JaspicConcurrentInitIsolationTest extends JaspicTestBase {

    private static final int ROUNDS = 5;

    @BeforeEach
    void deployApp() throws Exception {
        ConcurrentIsolationSam.reset();
        deploy("jaspic-concurrent", "owctest.web.jaspic.ConcurrentIsolationListener", "");
    }

    @Test
    void concurrentRequestsKeepTheirOwnInitializeStoredHandlerAndPrincipal() throws Exception {
        for (int i = 0; i < ROUNDS; i++) {
            String alice = "alice" + i;
            String bob = "bob" + i;
            CompletableFuture<HttpResponse<String>> fa = getAsync("/public/servlet?user=" + alice);
            CompletableFuture<HttpResponse<String>> fb = getAsync("/public/servlet?user=" + bob);
            HttpResponse<String> ra = fa.get();
            HttpResponse<String> rb = fb.get();
            assertThat(ra.statusCode()).as("alice round " + i).isEqualTo(200);
            assertThat(rb.statusCode()).as("bob round " + i).isEqualTo(200);
            assertThat(username(ra.body())).as("alice round " + i + " principal").isEqualTo(alice);
            assertThat(username(rb.body())).as("bob round " + i + " principal").isEqualTo(bob);
            assertThat(ConcurrentIsolationSam.MAP_BY_USER.get(alice)).isFalse();
            assertThat(ConcurrentIsolationSam.MAP_BY_USER.get(bob)).isFalse();
        }
        // 公共资源只有一个 ServerAuthContext（mandatory=false）：initialize 只发生一次（含部署探活）。
        assertThat(ConcurrentIsolationSam.INIT_COUNT.get()).as("initialize once per ServerAuthContext")
                .isEqualTo(1);
        assertThat(ConcurrentIsolationSam.INIT_POLICIES).containsExactly(false);
    }

    @Test
    void concurrentPublicAndProtectedRequestsKeepTheirOwnPolicyAndPrincipal() throws Exception {
        for (int i = 0; i < ROUNDS; i++) {
            String alice = "alice" + i;
            String bob = "bob" + i;
            // 公共 alice（无角色）；受保护 bob（role=architect 满足 /protected/* 的 auth-constraint）。
            CompletableFuture<HttpResponse<String>> fa = getAsync("/public/servlet?user=" + alice);
            CompletableFuture<HttpResponse<String>> fb = getAsync(
                    "/protected/servlet?user=" + bob + "&role=architect");
            HttpResponse<String> ra = fa.get();
            HttpResponse<String> rb = fb.get();
            assertThat(ra.statusCode()).as("public alice round " + i).isEqualTo(200);
            assertThat(rb.statusCode()).as("protected bob round " + i).isEqualTo(200);
            assertThat(ra.body()).contains("This is a public servlet");
            assertThat(rb.body()).contains("This is a protected servlet");
            assertThat(username(ra.body())).as("public alice round " + i + " principal").isEqualTo(alice);
            assertThat(username(rb.body())).as("protected bob round " + i + " principal").isEqualTo(bob);
            // 每个请求的 initialize 期 policy 与 map mandatory 都必须与自己的资源一致。
            assertThat(ConcurrentIsolationSam.MAP_BY_USER.get(alice)).isFalse();
            assertThat(ConcurrentIsolationSam.POLICY_BY_USER.get(alice)).as("public alice policy").isFalse();
            assertThat(ConcurrentIsolationSam.MAP_BY_USER.get(bob)).isTrue();
            assertThat(ConcurrentIsolationSam.POLICY_BY_USER.get(bob)).as("protected bob policy").isTrue();
        }
        // 两个 ServerAuthContext（mandatory=false / true），各 initialize 一次；部署探活先建 false，再建 true。
        assertThat(ConcurrentIsolationSam.INIT_COUNT.get()).as("initialize once per ServerAuthContext")
                .isEqualTo(2);
        assertThat(ConcurrentIsolationSam.INIT_POLICIES).containsExactly(false, true);
    }

    private CompletableFuture<HttpResponse<String>> getAsync(String withinApp) {
        return http.sendAsync(HttpRequest.newBuilder(uri(path(withinApp)))
                        .timeout(Duration.ofSeconds(20)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String username(String body) {
        for (String line : body.split("\n")) {
            if (line.startsWith("web username:")) {
                return line.substring("web username:".length()).trim();
            }
        }
        return "<missing web username>";
    }
}
