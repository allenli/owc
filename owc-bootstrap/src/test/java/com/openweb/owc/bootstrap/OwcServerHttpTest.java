package com.openweb.owc.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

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

import com.openweb.owc.connector.ConnectorRequest;
import com.openweb.owc.connector.ConnectorResponse;
import com.openweb.owc.http.HttpStatus;

/**
 * Phase 3 验收：经嵌入式 API 启动带 HTTP 连接器的 OwcServer，验证真实 HTTP 请求。
 */
class OwcServerHttpTest {

    @TempDir
    Path tempDir;

    private OwcServer server;

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            if (server.getState() == com.openweb.owc.core.lifecycle.LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != com.openweb.owc.core.lifecycle.LifecycleState.DESTROYED) {
                server.destroy();
            }
        }
    }

    private HttpClient client() {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    @Test
    void defaultEchoAdapterServesHttp() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0).start();
        assertThat(server.port()).isPositive();
        assertThat(server.connector()).isNotNull();

        HttpClient http = client();
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/hello?name=owc"))
                        .timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("OWC Echo: GET /hello?name=owc");
        assertThat(response.headers().firstValue("server")).contains("OWC");
    }

    @Test
    void postBodyRoundTripsThroughServer() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0).start();
        HttpClient http = client();
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/echo"))
                        .timeout(Duration.ofSeconds(5))
                        .POST(HttpRequest.BodyPublishers.ofString("payload-123"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).endsWith("payload-123");
    }

    @Test
    void customAdapterIsInvoked() throws Exception {
        server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .port(0)
                .adapter((ConnectorRequest request, ConnectorResponse response) -> {
                    response.message().status(HttpStatus.CREATED);
                    response.message().headers().set("Content-Type", "text/plain");
                    response.message().headers().set("X-Path", request.message().path());
                    response.output().write("created".getBytes(StandardCharsets.UTF_8));
                })
                .start();

        HttpClient http = client();
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/widgets/42"))
                        .timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.body()).isEqualTo("created");
        assertThat(response.headers().firstValue("x-path")).contains("/widgets/42");
    }

    @Test
    void portCanComeFromConfigWhenNotExplicit() throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("server.json"), """
                { "connectors": [ { "port": 0, "bind": "127.0.0.1" } ],
                  "limits": { "maxThreads": 16, "maxQueueSize": 8 } }
                """, StandardCharsets.UTF_8);

        server = OwcServerBuilder.create().baseDir(tempDir).start(); // 未显式 port → 使用配置
        assertThat(server.port()).isPositive();

        HttpClient http = client();
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/cfg"))
                        .timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    void explicitPortOverridesConfig() throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("server.json"), """
                { "connectors": [ { "port": 65000, "bind": "127.0.0.1" } ] }
                """, StandardCharsets.UTF_8);

        server = OwcServerBuilder.create().baseDir(tempDir).port(0).start();
        assertThat(server.port()).isNotEqualTo(65000);
        assertThat(server.port()).isPositive();
    }
}
