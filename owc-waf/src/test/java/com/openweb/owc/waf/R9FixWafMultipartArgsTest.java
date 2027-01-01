package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** R9-WAF-01 回归：multipart 文本字段进入 ARGS/ARGS_POST/ARGS_NAMES，文件 part 只进 FILES*，不重复/不冲突。 */
class R9FixWafMultipartArgsTest {

    private static byte[] body(String boundary) {
        return ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"pad\"\r\n\r\n" + "A".repeat(2000) + "\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"q\"\r\n\r\n1' OR '1'='1\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"upload\"; filename=\"x.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\nFILE-DATA\r\n"
                + "--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
    }

    private static WafRequestContext ctx() {
        Map<String, List<String>> h = new LinkedHashMap<>();
        h.put("Host", List.of("localhost"));
        h.put("Content-Type", List.of("multipart/form-data; boundary=BOUND"));
        return WafRequestContext.forTestBytes("POST", "/echo", null, body("BOUND"), h, "127.0.0.1");
    }

    private static boolean has(List<WafRequestContext.Value> vals, String name, String value) {
        return vals.stream().anyMatch(v -> name.equals(v.name()) && value.equals(v.value()));
    }

    @Test
    void multipartTextFieldsPopulateArgsPostAndAllArgs() {
        WafRequestContext c = ctx();
        assertThat(c.requestBodyProcessor()).isEqualTo("MULTIPART");
        assertThat(has(c.argsPost(), "q", "1' OR '1'='1")).as("text field q enters ARGS_POST").isTrue();
        // 单值按 maxInspectValueChars（默认 1024）截断，并标记 argsTruncated（→ ARGS-TRUNCATED）
        assertThat(has(c.argsPost(), "pad", "A".repeat(1024)))
                .as("long text field bounded to maxInspectValueChars").isTrue();
        assertThat(c.argsTruncated()).isTrue();
        assertThat(has(c.allArgs(), "q", "1' OR '1'='1")).isTrue();
        // 文件 part 不进入 argsPost（只进 FILES*）
        assertThat(c.argsPost().stream().noneMatch(v -> "upload".equals(v.name()))).isTrue();
        assertThat(c.files()).hasSize(1);
        assertThat(c.files().get(0).name()).isEqualTo("upload");
        assertThat(c.files().get(0).value()).isEqualTo("x.txt");
        assertThat(c.filesSizes().get(0).value()).isEqualTo("9");
    }

    @Test
    void multipartTextFieldIsVisibleToCrsArgs() {
        // 本用例断言 CRS 规则能看见 multipart 文本字段，不验证 50ms 预算边界；CI runner 较慢时
        // 默认 50ms 会先触发 WafEngine 的扫描预算异常，因此显式放宽预算（其他用例仍覆盖默认/自定义预算）。
        WafConfig cfg = WafConfig.defaults(null).withEnabled(true).withMode(WafMode.BLOCK)
                .withScanBudgetMs(2000L);
        WafManager manager = new WafManager(cfg, null);
        try {
            WafVerdict v = manager.evaluate(ctx());
            assertThat(v.matched()).as("CRS ARGS rules must see multipart text field SQLi").isTrue();
            assertThat(v.blocked()).isTrue();
        } finally {
            manager.close();
        }
    }
}
