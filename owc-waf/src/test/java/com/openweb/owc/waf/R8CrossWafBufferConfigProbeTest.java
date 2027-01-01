package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.core.config.JsonConfigManager;

/**
 * R8-C1 probe: waf.response.maxBufferedBytes defaults / clamp / config-vs-sysprop vs docs
 * ("max(1MiB, 2*maxInspectBodyBytes)", clamp [maxInspectBodyBytes, 64MiB]).
 */
class R8CrossWafBufferConfigProbeTest {

    @TempDir
    Path tempDir;

    private ConfigNode node(String json) throws Exception {
        Path f = tempDir.resolve("cfg-" + System.nanoTime() + ".json");
        Files.writeString(f, json);
        return JsonConfigManager.create(f).root();
    }

    private WafFeatureConfig.Response resp(String json) throws Exception {
        return WafFeatureConfig.from(node(json).child("waf"), tempDir).response;
    }

    @Test
    void defaultsAndClamp() throws Exception {
        WafFeatureConfig.Response d = resp("{}");
        System.out.println("[R8-CFG] defaults: maxInspect=" + d.maxInspectBodyBytes + " maxBuffered="
                + d.maxBufferedBytes);
        assertThat(d.maxInspectBodyBytes).isEqualTo(65536);
        assertThat(d.maxBufferedBytes).isEqualTo(1024 * 1024);

        assertThat(resp("{\"waf\":{\"response\":{\"maxBufferedBytes\":2097152}}}").maxBufferedBytes)
                .isEqualTo(2 * 1024 * 1024);
        System.out.println("[R8-CFG] config 100MiB -> "
                + resp("{\"waf\":{\"response\":{\"maxBufferedBytes\":104857600}}}").maxBufferedBytes);
        assertThat(resp("{\"waf\":{\"response\":{\"maxBufferedBytes\":104857600}}}").maxBufferedBytes)
                .isEqualTo(64 * 1024 * 1024);
        // below maxInspect -> clamped up to maxInspect
        System.out.println("[R8-CFG] config 1024 -> "
                + resp("{\"waf\":{\"response\":{\"maxBufferedBytes\":1024}}}").maxBufferedBytes);
        assertThat(resp("{\"waf\":{\"response\":{\"maxBufferedBytes\":1024}}}").maxBufferedBytes)
                .isEqualTo(65536);
    }

    @Test
    void largeMaxInspectIsClampedSoHardCapAlwaysHolds() throws Exception {
        // R8-CROSS-03 修复：maxInspectBodyBytes 也钳制到 [1024, 64MiB]，maxBuffered 硬上限恒 ≤64MiB。
        WafFeatureConfig.Response r = resp(
                "{\"waf\":{\"response\":{\"maxInspectBodyBytes\":104857600,\"maxBufferedBytes\":1048576}}}");
        System.out.println("[R8-CFG] maxInspect=100MiB -> maxInspect=" + r.maxInspectBodyBytes
                + " maxBuffered=" + r.maxBufferedBytes);
        assertThat(r.maxInspectBodyBytes).isEqualTo(64 * 1024 * 1024);
        assertThat(r.maxBufferedBytes).isEqualTo(64 * 1024 * 1024);
        assertThat(r.maxBufferedBytes).isLessThanOrEqualTo(64 * 1024 * 1024);

        // 默认公式与文档一致：max(1MiB, 2*maxInspectBodyBytes)（并受 64MiB 硬上限约束）
        WafFeatureConfig.Response ten = resp(
                "{\"waf\":{\"response\":{\"maxInspectBodyBytes\":10485760}}}");
        assertThat(ten.maxInspectBodyBytes).isEqualTo(10 * 1024 * 1024);
        assertThat(ten.maxBufferedBytes).as("default = max(1MiB, 2*10MiB) = 20MiB")
                .isEqualTo(20 * 1024 * 1024);
        WafFeatureConfig.Response forty = resp(
                "{\"waf\":{\"response\":{\"maxInspectBodyBytes\":41943040}}}");
        assertThat(forty.maxBufferedBytes).as("default capped at 64MiB hard cap")
                .isEqualTo(64 * 1024 * 1024);
        // config 100MiB 仍受 64MiB 硬上限约束
        assertThat(resp("{\"waf\":{\"response\":{\"maxBufferedBytes\":104857600}}}").maxBufferedBytes)
                .isEqualTo(64 * 1024 * 1024);
    }

    @Test
    void syspropOverrideAndPrecedence() throws Exception {
        String old = System.getProperty("owc.waf.response.maxBufferedBytes");
        try {
            System.setProperty("owc.waf.response.maxBufferedBytes", "3145728");
            WafFeatureConfig.Response fromProp = resp("{}");
            System.out.println("[R8-CFG] sysprop 3MiB -> " + fromProp.maxBufferedBytes);
            assertThat(fromProp.maxBufferedBytes).isEqualTo(3 * 1024 * 1024);
            WafFeatureConfig.Response fromCfg = resp("{\"waf\":{\"response\":{\"maxBufferedBytes\":2097152}}}");
            System.out.println("[R8-CFG] config 2MiB + sysprop 3MiB -> " + fromCfg.maxBufferedBytes
                    + " (config wins)");
            assertThat(fromCfg.maxBufferedBytes).isEqualTo(2 * 1024 * 1024);
        } finally {
            if (old == null) {
                System.clearProperty("owc.waf.response.maxBufferedBytes");
            } else {
                System.setProperty("owc.waf.response.maxBufferedBytes", old);
            }
        }
    }
}
