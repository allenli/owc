package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * R5 T3/T11：{@code server.json} 的 {@code jsp.taglib.enabled} 默认 true、显式 false 仍可关闭，
 * 以及 {@code jsp.el.static-access.enabled} 默认 true / 显式 false 关闭静态 EL 的端到端接线。
 *
 * <p>走完整部署链路：server.json → OwcServer 构建 JspOptions → HostDeployer 注册 JspServlet。</p>
 */
class JspDefaultsConfigIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    private static final String TAG = """
            <%@ tag body-content="scriptless" %>[tag:${1 + 2}]
            """;

    private static final String PAGE = """
            <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="t" tagdir="/WEB-INF/tags" %>tag=<t:hello/>|iMax=[${Integer.MAX_VALUE}]|arith=${1 + 2}
            """;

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

    private String get(String path) throws IOException, InterruptedException {
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        return res.body().trim();
    }

    private String runWithJspConfig(String jspConfigJson) throws Exception {
        Path base = tempDir.resolve("base-" + System.nanoTime());
        Path appBase = base.resolve("apps");
        Path app = appBase.resolve("app");
        Files.createDirectories(app.resolve("WEB-INF/tags"));
        Files.writeString(app.resolve("index.jsp"), PAGE, StandardCharsets.UTF_8);
        Files.writeString(app.resolve("WEB-INF/tags/hello.tag"), TAG, StandardCharsets.UTF_8);
        Path conf = base.resolve("conf").resolve("server.json");
        Files.createDirectories(conf.getParent());
        Files.writeString(conf, "{ \"jsp\": " + jspConfigJson + " }", StandardCharsets.UTF_8);

        server = OwcServerBuilder.create().baseDir(base).configFile(conf).port(0)
                .deploy(appBase).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        return get("/app/index.jsp");
    }

    @Test
    void taglibAndElStaticAccessAreEnabledWithDefaultJspConfig() throws Exception {
        // 空 jsp 配置：不改任何开关 → 两者均默认 true（taglib 自定义标签 + EL 静态访问都生效）。
        String body = runWithJspConfig("{}");
        assertThat(body).contains("tag=[tag:3]").contains("iMax=[2147483647]").contains("arith=3");
    }

    @Test
    void explicitTaglibDisabledStillSelectsLegacyTranslator() throws Exception {
        // 旧配置显式 jsp.taglib.enabled=false → 0.8.x legacy 翻译器：自定义标签不解析，按模板文本保留。
        String body = runWithJspConfig("{ \"taglib\": { \"enabled\": false } }");
        assertThat(body).contains("<t:hello/>").doesNotContain("[tag:3]");
    }

    @Test
    void explicitElStaticAccessDisabledTurnsOffStaticElOnly() throws Exception {
        // taglib 仍默认 true（自定义标签生效），仅 EL 静态访问关闭 → ${Integer.MAX_VALUE} 空串、普通 EL 照常。
        String body = runWithJspConfig("{ \"el\": { \"static-access\": { \"enabled\": false } } }");
        assertThat(body).contains("tag=[tag:3]").contains("iMax=[]").contains("arith=3");
    }

    @Test
    void removedElEngineKeyIsIgnoredAndExpresslyRemainsActive() throws Exception {
        // R5.1：jsp.el.engine 是已删除的无效键（旧配置残留应被忽略）；EL 固定 Expressly，默认行为不受影响。
        String body = runWithJspConfig("{ \"el\": { \"engine\": \"legacy\" } }");
        assertThat(body).contains("tag=[tag:3]").contains("iMax=[2147483647]").contains("arith=3");
    }
}
