package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WAF 性能基线（2026-12-25 性能审计后的回归约束；阈值宽松以容忍 CI 抖动，实测值见输出与设计 §18.7）。
 *
 * <p>覆盖：加载 547 条规则（含 chain 规则）、小 GET、典型表单（20 参数×60 字符）、大表单（40 参数×8KB）、
 * 120KB 单字段（值上限 1024 截断）、响应侧 20KB / 256KB HTML。并断言正则安全审查无 CRS 误杀。</p>
 */
class WafPerformanceTest {

    /**
     * 绝对耗时阈值容差（R9-TEST-08）：默认 ×3，用于共享 CI runner / 负载机抖动；
     * 功能断言（匹配结果、规则计数、softTimeoutCount）不受影响。可用 -Dowc.perf.tolerance=5 进一步放大。
     */
    private static final double PERF_TOLERANCE =
            Double.parseDouble(System.getProperty("owc.perf.tolerance", "3.0"));

    @TempDir
    Path tempDir;

    private static WafRequestContext ctx(String method, String path, String query, String body) {
        Map<String, List<String>> h = new LinkedHashMap<>();
        h.put("Host", List.of("example.test"));
        if (body != null) {
            h.put("Content-Type", List.of("application/x-www-form-urlencoded"));
        }
        return WafRequestContext.forTest(method, path, query, body, h, "203.0.113.9");
    }

    private static String form(int args, int valueLen) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args; i++) {
            if (i > 0) {
                sb.append('&');
            }
            sb.append("field").append(i).append('=').append("x".repeat(Math.max(1, valueLen - 8))).append(i);
        }
        return sb.toString();
    }

    private static String html(int chars) {
        StringBuilder sb = new StringBuilder("<html><head><title>科研创新服务平台</title></head><body><div class=\"main\">");
        while (sb.length() < chars) {
            sb.append("<div class=\"row\"><span>项目名称：科研项目数据</span><a href=\"/business/detail?id=123\">查看详情</a></div>");
        }
        return sb.append("</div></body></html>").toString();
    }

    /** 暖机后测 avg（ms）。 */
    private static double bench(Runnable r, int warm, int iters) {
        for (int i = 0; i < warm; i++) {
            r.run();
        }
        long sum = 0;
        for (int i = 0; i < iters; i++) {
            long t0 = System.nanoTime();
            r.run();
            sum += System.nanoTime() - t0;
        }
        return sum / 1e6 / iters;
    }

    @Test
    void warmEvaluationLatencyIsBounded() throws Exception {
        WafRuleSet rs = WafRuleSetLoader.load(WafConfig.defaults(tempDir));
        // chain 规则实现后：included 491 → 533（+42 条 CRS chain 规则）；skipped 60 → 18
        // §18.11 920390 纳入：included 533 → 534（+1 chain）；skipped 18 → 17
        // §18.12 FILES*/REQBODY_PROCESSOR 解锁 4 条 chain：included 534 → 538；skipped 17 → 13
        // 第五轮 ctl 子集 + initcol：included 538 → 547；skipped 13 → 4（仅 @detectSQLi/@detectXSS）
        assertThat(rs.includedCount()).isEqualTo(547);
        assertThat(rs.skippedCount()).isEqualTo(4);
        assertThat(rs.skipped()).noneMatch(s -> s.reason().startsWith("正则安全审查未通过"));

        WafEngine engine = new WafEngine(rs, WafExclusions.empty(), 1, 5, 500);
        WafRequestContext small = ctx("GET", "/userAction!to_login.action", null, null);
        WafRequestContext search = ctx("GET", "/business/homePageAction!to_homePage.action",
                "fromMenu=true&ck=6FKQOLDJI2OIN2U4CL7UIRYJJ7XRRTKP", null);
        WafRequestContext typical = ctx("POST", "/business/zXProjectAction!to_add.action",
                "ck=6FKQOLDJI2OIN2U4CL7UIRYJJ7XRRTKP", form(20, 60));
        WafRequestContext big40 = ctx("POST", "/business/zXProjectAction!to_add.action",
                "ck=6FKQOLDJI2OIN2U4CL7UIRYJJ7XRRTKP", form(40, 200));
        WafRequestContext big100 = ctx("POST", "/business/zXProjectAction!to_add.action",
                "ck=6FKQOLDJI2OIN2U4CL7UIRYJJ7XRRTKP", form(100, 300));
        WafRequestContext body120k = ctx("POST", "/serv/save", "ck=abcdefghijklmnopqrstuvwxyz012345",
                "content=" + java.net.URLEncoder.encode("a".repeat(120_000), StandardCharsets.UTF_8));
        WafRequestContext sqli = ctx("GET", "/search", "id=1%27%20OR%20%271%27%3D%271", null);
        WafRequestContext xss = ctx("GET", "/greet", "q=%3Cscript%3Ealert(1)%3C/script%3E", null);

        double avgSmall = bench(() -> engine.evaluate(small), 20, 100);
        double avgSearch = bench(() -> engine.evaluate(search), 20, 100);
        double avgTypical = bench(() -> engine.evaluate(typical), 20, 100);
        double avgBig40 = bench(() -> engine.evaluate(big40), 10, 50);
        double avgBig100 = bench(() -> engine.evaluate(big100), 5, 20);
        double avg120k = bench(() -> engine.evaluate(body120k), 2, 5);
        assertThat(engine.evaluate(sqli).matched()).isTrue();
        assertThat(engine.evaluate(xss).matched()).isTrue();

        // 响应侧（values cap 不作用于响应体；由 response.maxInspectBodyBytes 限制）
        WafRequestContext rc = ctx("GET", "/business/homePageAction!to_homePage.action", "fromMenu=true", null);
        byte[] h20 = html(20_000).getBytes(StandardCharsets.UTF_8);
        byte[] h256 = html(256_000).getBytes(StandardCharsets.UTF_8);
        int respCap = WafConfig.defaults(tempDir).features().response.maxInspectBodyBytes; // 默认 65536（有界扫描）
        double avgResp20 = bench(() -> {
            rc.attachResponse(200, Map.of("Content-Type", List.of("text/html;charset=UTF-8")), h20,
                    "text/html;charset=UTF-8", respCap);
            engine.evaluateResponse(rc);
        }, 10, 50);
        double avgResp256 = bench(() -> {
            rc.attachResponse(200, Map.of("Content-Type", List.of("text/html;charset=UTF-8")), h256,
                    "text/html;charset=UTF-8", respCap);
            engine.evaluateResponse(rc);
        }, 3, 10);

        System.out.printf("WAF perf: smallGET=%.2fms searchGET=%.2fms typicalForm(20x60)=%.2fms "
                        + "bigForm(40x200)=%.2fms bigForm(100x300)=%.2fms body120k=%.2fms "
                        + "respHTML20k=%.2fms respHTML256k(cap%d)=%.2fms%n",
                avgSmall, avgSearch, avgTypical, avgBig40, avgBig100, avg120k, avgResp20, respCap, avgResp256);

        assertThat(avgSmall).isLessThan(5.0 * PERF_TOLERANCE);
        assertThat(avgSearch).isLessThan(5.0 * PERF_TOLERANCE);
        assertThat(avgTypical).isLessThan(20.0 * PERF_TOLERANCE);
        assertThat(avgBig40).isLessThan(50.0 * PERF_TOLERANCE);
        assertThat(avgBig100).isLessThan(120.0 * PERF_TOLERANCE);
        assertThat(avg120k).isLessThan(50.0 * PERF_TOLERANCE);
        assertThat(avgResp20).isLessThan(20.0 * PERF_TOLERANCE);
        assertThat(avgResp256).isLessThan(45.0 * PERF_TOLERANCE); // 256KB HTML 仅扫前 64KB（默认上限）→ ~18ms；调大上限成本线性增长
        // 大表单使慢规则触发软时间片（值循环级），整请求不失败
        assertThat(engine.softTimeoutCount()).isGreaterThan(0);
    }
}
