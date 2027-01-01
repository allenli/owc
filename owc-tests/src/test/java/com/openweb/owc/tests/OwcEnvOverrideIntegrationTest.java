package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * OWC_ 环境变量直映射的进程级端到端测试：真实子进程（{@code Bootstrap.main}）继承 OWC_* 环境变量，
 * 覆盖 {@code conf/server.json} 中已存在的键，再由 OwcServer/连接器消费。
 *
 * <p>正向：{@code OWC_CONNECTORS_0_PORT} 覆盖监听端口、{@code OWC_SERVER_SHOW_SERVER_INFO} 覆盖
 * server.showServerInfo（Server 响应头变为 OWC/&lt;version&gt;）、运行时变量 OWC_HOME/OWC_TOKEN 被保留忽略；
 * 反向：拼错键 {@code OWC_SERVER_POTR} → 子进程启动失败（非零退出 + startup-failure.log 含变量名）。</p>
 */
class OwcEnvOverrideIntegrationTest {

    @TempDir
    Path tempDir;

    private Process process;

    @AfterEach
    void tearDown() throws Exception {
        if (process != null && process.isAlive()) {
            process.destroy();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private Process startChild(Path base, Map<String, String> env) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder pb = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                "com.openweb.owc.bootstrap.Bootstrap", "--baseDir", base.toString());
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.to(base.resolve("process.log").toFile()));
        pb.environment().putAll(env);
        return pb.start();
    }

    private static String readLog(Path base) {
        try {
            return Files.readString(base.resolve("process.log"), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "<no process.log: " + e + ">";
        }
    }

    private static HttpResponse<String> get(int port) throws Exception {
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(500)).build();
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/"))
                .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void owcEnvOverridesServerJsonInRealProcess() throws Exception {
        Path base = tempDir.resolve("env-ok");
        Path conf = base.resolve("conf");
        Files.createDirectories(conf);
        int filePort = freePort();
        int envPort;
        do {
            envPort = freePort();
        } while (envPort == filePort);
        Files.writeString(conf.resolve("server.json"), """
                {
                  "server": { "name": "env-e2e", "showServerInfo": false, "shutdownGracePeriodSec": 30 },
                  "connectors": [ { "name": "http", "port": %d, "bind": "127.0.0.1", "protocol": "HTTP/1.1" } ],
                  "host": { "autoDeploy": true, "deployCheckIntervalSec": 10, "unpackWars": true },
                  "accessLog": { "enabled": false }
                }
                """.formatted(filePort), StandardCharsets.UTF_8);

        Map<String, String> env = new HashMap<>();
        env.put("OWC_CONNECTORS_0_PORT", Integer.toString(envPort));
        env.put("OWC_SERVER_SHOW_SERVER_INFO", "true");
        env.put("OWC_SERVER_SHUTDOWN_GRACE_PERIOD_SEC", "1");
        env.put("OWC_HOST_UNPACK_WARS", "false");
        // 已有运行时/CLI OWC_* 变量必须被保留忽略，不能导致未知键 fail-fast
        env.put("OWC_HOME", base.toString());
        env.put("OWC_TOKEN", "cli-token");
        env.put("OWC_MGMT_URL", "http://127.0.0.1:9080");
        process = startChild(base, env);

        // 等待环境变量指定的端口可服务（server.json 里的 filePort 不应被使用）
        HttpResponse<String> response = null;
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive()) {
                throw new AssertionError("Child OWC process exited early (exit=" + process.exitValue()
                        + ")\n--- process.log ---\n" + readLog(base));
            }
            try {
                response = get(envPort);
                if (response.statusCode() == 200) {
                    break;
                }
            } catch (ConnectException e) {
                // not listening yet
            } catch (IOException e) {
                // connect timeout/reset while starting
            }
            Thread.sleep(100);
        }
        assertThat(response).as("server on OWC_CONNECTORS_0_PORT=" + envPort + " did not become ready\n"
                + readLog(base)).isNotNull();
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("OWC Echo");
        // server.showServerInfo=false → env 覆盖为 true → Server 头带版本号（OWC/<version>）
        assertThat(response.headers().firstValue("Server")).isPresent();
        assertThat(response.headers().firstValue("Server").get()).startsWith("OWC/");
        // 原 server.json 端口未被监听
        assertThatThrownBy(() -> {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", filePort), 300);
            }
        }).isInstanceOf(IOException.class);

        // SIGTERM → shutdown hook 正常退出（grace=1s）
        process.destroy();
        assertThat(process.waitFor(15, TimeUnit.SECONDS)).as("graceful shutdown\n" + readLog(base)).isTrue();
        // SIGTERM 下 JVM 运行 shutdown hook 后以 143（128+15）退出；0 也接受（若实现显式 exit(0)）
        assertThat(process.exitValue()).isIn(0, 143);
        // 退出后日志可能尚有尾部 flush 延迟（全量并发负载下曾偶发读不到尾部行）：短重试读日志
        String log = readLog(base);
        long logDeadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < logDeadline && !log.contains("stopping: graceful drain")) {
            Thread.sleep(50);
            log = readLog(base);
        }
        assertThat(log).contains("stopping: graceful drain");
    }

    @Test
    void mistypedOwcEnvFailsChildStartupFast() throws Exception {
        Path base = tempDir.resolve("env-bad");
        Path conf = base.resolve("conf");
        Files.createDirectories(conf);
        int port = freePort();
        Files.writeString(conf.resolve("server.json"), """
                {
                  "server": { "name": "env-bad", "showServerInfo": false },
                  "connectors": [ { "name": "http", "port": %d, "bind": "127.0.0.1" } ],
                  "accessLog": { "enabled": false }
                }
                """.formatted(port), StandardCharsets.UTF_8);

        Map<String, String> env = new HashMap<>();
        env.put("OWC_SERVER_POTR", "1");
        env.put("OWC_TOKEN", "cli-token"); // 保留变量不应干扰错误信息
        process = startChild(base, env);
        assertThat(process.waitFor(20, TimeUnit.SECONDS))
                .as("child should fail fast\n" + readLog(base)).isTrue();
        assertThat(process.exitValue()).isNotZero();
        String log = readLog(base);
        assertThat(log).contains("OWC_SERVER_POTR");
        String failureLog = Files.readString(base.resolve("logs").resolve("startup-failure.log"),
                StandardCharsets.UTF_8);
        assertThat(failureLog).contains("OWC_SERVER_POTR");
        assertThat(failureLog).contains("no existing config key matches");
    }
}
