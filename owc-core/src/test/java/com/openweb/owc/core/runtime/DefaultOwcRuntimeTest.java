package com.openweb.owc.core.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.openweb.owc.core.config.JsonConfigManager;

class DefaultOwcRuntimeTest {

    @Test
    void runtimeWiresAllServices() throws Exception {
        DefaultOwcRuntime runtime = new DefaultOwcRuntime(
                JsonConfigManager.create(null), 1);
        assertThat(runtime.config()).isNotNull();
        assertThat(runtime.registry()).isNotNull();
        assertThat(runtime.events()).isNotNull();
        assertThat(runtime.scheduler()).isNotNull();
        assertThat(runtime.version().serverInfo()).startsWith("OpenWeb Container/");
        assertThat(runtime.shutdownRequested()).isFalse();
        runtime.scheduler().shutdown();
    }

    @Test
    void shutdownHandlerFiresExactlyOnce() throws Exception {
        DefaultOwcRuntime runtime = new DefaultOwcRuntime(
                JsonConfigManager.create(null), 1);
        AtomicInteger calls = new AtomicInteger();
        runtime.setShutdownHandler(calls::incrementAndGet);
        runtime.requestShutdown("test-1", 0);
        runtime.requestShutdown("test-2", 3);
        assertThat(calls.get()).isEqualTo(1);
        assertThat(runtime.shutdownRequested()).isTrue();
        assertThat(runtime.exitCode()).isZero(); // 首次请求的退出码生效
        runtime.scheduler().shutdown();
    }
}
