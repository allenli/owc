package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.deployer.DeploymentState;
import com.openweb.owc.deployer.DeploymentStatus;
import com.openweb.owc.servlet.ApplicationContextImpl;

/**
 * R6 审查回归 M13：{@code <session-timeout>0/-1} = 永不过期（部署不得失败）、
 * {@code setSessionTimeout} 规范语义（0/负 = never、freeze 后 ISE）、
 * {@code <cookie-config>} name/secure/http-only/path 接入。2026-12-26。
 */
class R6FixSecuritySessionConfigTest {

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

    private void writeApp(Path base, String name, String webXml) throws Exception {
        Path app = base.resolve("apps").resolve(name);
        Files.createDirectories(app.resolve("WEB-INF"));
        Files.writeString(app.resolve("WEB-INF").resolve("web.xml"), webXml, StandardCharsets.UTF_8);
    }

    private void startDeploy(Path base) throws Exception {
        server = OwcServerBuilder.create().baseDir(base).port(0)
                .deploy(base.resolve("apps"))
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20)).GET();
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private DeploymentStatus awaitStatus(String contextPath) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        DeploymentStatus st = null;
        while (System.currentTimeMillis() < deadline) {
            st = server.deployer().status(contextPath);
            if (st != null && st.state() != DeploymentState.DEPLOYING) {
                return st;
            }
            Thread.sleep(100);
        }
        return st;
    }

    @Test
    void sessionTimeoutZeroDeploysAsNeverExpireAndCookieConfigApplies() throws Exception {
        Path base = tempDir.resolve("t0-base");
        writeApp(base, "t0", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>s</servlet-name><servlet-class>owctest.web.R6FixSecuritySessionServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>s</servlet-name><url-pattern>/s</url-pattern></servlet-mapping>
                  <session-config>
                    <session-timeout>0</session-timeout>
                    <cookie-config>
                      <name>CUSTOMID</name>
                      <secure>true</secure>
                      <http-only>false</http-only>
                      <path>/t0</path>
                    </cookie-config>
                  </session-config>
                </web-app>
                """);
        startDeploy(base);
        DeploymentStatus st = awaitStatus("/t0");
        assertThat(st).isNotNull();
        assertThat(st.state()).as("<session-timeout>0</session-timeout> must deploy (never time out)")
                .isEqualTo(DeploymentState.RUNNING);
        assertThat(st.message()).isEmpty();

        HttpResponse<String> r = get("/t0/s");
        assertThat(r.statusCode()).isEqualTo(200);
        List<String> cookies = r.headers().allValues("set-cookie");
        assertThat(cookies).as("cookie-config name applied").anyMatch(c -> c.startsWith("CUSTOMID="));
        assertThat(cookies).noneMatch(c -> c.startsWith("JSESSIONID="));
        String cookie = cookies.stream().filter(c -> c.startsWith("CUSTOMID=")).findFirst().orElseThrow();
        assertThat(cookie).as("cookie-config secure=true").contains("; Secure");
        assertThat(cookie).as("cookie-config http-only=false").doesNotContain("HttpOnly");
        assertThat(cookie).as("cookie-config path applied").contains("Path=/t0");
        assertThat(r.body()).as("<session-timeout>0</session-timeout> → session never expires")
                .contains("maxInactive=0");
        String id = r.body().substring(r.body().indexOf("id=") + 3);
        assertThat(id).isNotEmpty();

        // 0 超时 = 永不过期：等待超过 1s 后旧会话仍然有效
        Thread.sleep(1_150L);
        HttpResponse<String> again = get("/t0/s", "Cookie", "CUSTOMID=" + id);
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(again.body()).contains("maxInactive=0").contains("id=" + id);
    }

    @Test
    void negativeSessionTimeoutAlsoDeploysAsNeverExpire() throws Exception {
        Path base = tempDir.resolve("tneg-base");
        writeApp(base, "tneg", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <servlet><servlet-name>s</servlet-name><servlet-class>owctest.web.R6FixSecuritySessionServlet</servlet-class></servlet>
                  <servlet-mapping><servlet-name>s</servlet-name><url-pattern>/s</url-pattern></servlet-mapping>
                  <session-config><session-timeout>-1</session-timeout></session-config>
                </web-app>
                """);
        startDeploy(base);
        DeploymentStatus st = awaitStatus("/tneg");
        assertThat(st).isNotNull();
        assertThat(st.state()).as("<session-timeout>-1</session-timeout> must deploy (0 or less = never)")
                .isEqualTo(DeploymentState.RUNNING);
        HttpResponse<String> r = get("/tneg/s");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("maxInactive=0");
        // 未声明 cookie-config → 默认 JSESSIONID（HttpOnly），无 Secure（HTTP）
        List<String> cookies = r.headers().allValues("set-cookie");
        assertThat(cookies).anyMatch(c -> c.startsWith("JSESSIONID="));
        assertThat(cookies).anyMatch(c -> c.contains("HttpOnly"));
        assertThat(cookies).noneMatch(c -> c.toLowerCase().contains("; secure"));
    }

    @Test
    void setSessionTimeoutHonoursSpecBeforeAndAfterFreeze() {
        ApplicationContextImpl sc = new ApplicationContextImpl("");
        sc.setSessionTimeout(0);
        assertThat(sc.getSessionTimeout()).as("0 = never time out").isZero();
        sc.setSessionTimeout(-1);
        assertThat(sc.getSessionTimeout()).as("0 or less = never time out").isEqualTo(-1);
        sc.setSessionTimeout(45);
        assertThat(sc.getSessionTimeout()).isEqualTo(45);

        sc.freeze();
        assertThatThrownBy(() -> sc.setSessionTimeout(60))
                .as("setSessionTimeout after ServletContext initialisation must throw ISE")
                .isInstanceOf(IllegalStateException.class);
        assertThat(sc.getSessionTimeout()).as("rejected post-freeze call must not change value").isEqualTo(45);

        ApplicationContextImpl sc0 = new ApplicationContextImpl("");
        sc0.setSessionTimeout(0);
        sc0.freeze();
        assertThat(sc0.getSessionTimeout()).isZero();
    }
}
