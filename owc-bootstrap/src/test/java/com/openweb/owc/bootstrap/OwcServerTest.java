package com.openweb.owc.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.core.lifecycle.LifecycleException;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * Phase 2 验收核心：嵌入式启动、生命周期、事件、目录与配置。
 */
class OwcServerTest {

    @TempDir
    Path tempDir;

    @Test
    void embeddedStartStopLifecycle() throws Exception {
        OwcServer server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .port(0)
                .build();
        server.init();
        assertThat(server.getState()).isEqualTo(LifecycleState.INITIALIZED);
        server.start();
        assertThat(server.getState()).isEqualTo(LifecycleState.STARTED);
        server.stop();
        assertThat(server.getState()).isEqualTo(LifecycleState.STOPPED);
        server.destroy();
        assertThat(server.getState()).isEqualTo(LifecycleState.DESTROYED);
    }

    @Test
    void fluentOneShotStart() throws Exception {
        OwcServer server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .port(0)
                .start();
        assertThat(server.getState()).isEqualTo(LifecycleState.STARTED);
        server.stop();
        server.destroy();
    }

    @Test
    void createsBaseDirectories() throws Exception {
        OwcServer server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("nested"))
                .port(0)
                .start();
        assertThat(Files.isDirectory(server.baseDir().resolve("logs"))).isTrue();
        assertThat(Files.isDirectory(server.baseDir().resolve("apps"))).isTrue();
        assertThat(Files.isDirectory(server.baseDir().resolve("work"))).isTrue();
        assertThat(Files.isDirectory(server.baseDir().resolve("temp"))).isTrue();
        server.stop();
        server.destroy();
    }

    @Test
    void publishesStartedAndStoppedEvents() throws Exception {
        OwcServer server = OwcServerBuilder.create().baseDir(tempDir).port(0).build();
        CopyOnWriteArrayList<String> topics = new CopyOnWriteArrayList<>();
        server.init();
        server.runtime().events().subscribe(OwcServer.TOPIC_SERVER_STARTED,
                event -> topics.add(event.topic()));
        server.runtime().events().subscribe(OwcServer.TOPIC_SERVER_STOPPED,
                event -> topics.add(event.topic()));
        server.start();
        server.stop();
        assertThat(topics).containsExactly(OwcServer.TOPIC_SERVER_STARTED, OwcServer.TOPIC_SERVER_STOPPED);
        server.destroy();
    }

    @Test
    void readsConfigurationAndDefaults() throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("server.json"), """
                { "limits": { "maxThreads": 123 }, "server": { "development": true } }
                """, StandardCharsets.UTF_8);
        OwcServer server = OwcServerBuilder.create().baseDir(tempDir).port(0).start();
        assertThat(server.runtime().config().root().number("limits.maxThreads", 0)).isEqualTo(123);
        assertThat(server.runtime().config().root().flag("server.development", false)).isTrue();
        server.stop();
        server.destroy();
    }

    @Test
    void developmentModeEnablesDebugLoggingAndRestoresOnDestroy() throws Exception {
        ch.qos.logback.classic.Logger root =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ch.qos.logback.classic.Level before = root.getLevel();
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("server.json"), "{ \"server\": { \"development\": true } }",
                StandardCharsets.UTF_8);
        OwcServer server = OwcServerBuilder.create().baseDir(tempDir).port(0).start();
        try {
            assertThat(server.development()).isTrue();
            assertThat(root.getLevel()).isEqualTo(ch.qos.logback.classic.Level.DEBUG);
        } finally {
            server.stop();
            server.destroy();
        }
        assertThat(root.getLevel()).isEqualTo(before);
    }

    @Test
    void invalidConfigFailsInitAndMarksFailed() throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("server.json"), "{ broken json", StandardCharsets.UTF_8);
        OwcServer server = OwcServerBuilder.create().baseDir(tempDir).port(0).build();
        assertThatThrownBy(server::init)
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("OwcServer");
        assertThat(server.getState()).isEqualTo(LifecycleState.FAILED);
    }

    @Test
    void duplicateStartIsRejected() throws Exception {
        OwcServer server = OwcServerBuilder.create().baseDir(tempDir).port(0).start();
        assertThatThrownBy(server::start)
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("already STARTED");
        server.stop();
        server.destroy();
    }

    @Test
    void builderValidatesArguments() {
        assertThatThrownBy(() -> OwcServerBuilder.create().port(-1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OwcServerBuilder.create().port(70000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OwcServerBuilder.create().schedulerThreads(0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
