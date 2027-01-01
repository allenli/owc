package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.openweb.owc.cli.CliMain;

/**
 * {@code owc-cli waf verify} / {@code waf test} 离线命令完善：
 * verify 汇总（rules/included/skipped/errors/退出码）、test 回放参数（--method/--query/--header/--body/--ua/
 * --cookie/--content-type/--file 原始请求）、动作/分数/命中规则输出、--fail-on-block/--fail-on-match 退出码、
 * server.json 配置生效、--rulesDir 覆盖。
 */
class WafCliIntegrationTest {

    @TempDir
    Path tempDir;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record Run(int code, String out, String err) {
    }

    private Run cli(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = CliMain.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Run(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static JsonNode json(Run r) throws Exception {
        assertThat(r.out()).as("stdout should be JSON; stderr=%s", r.err()).isNotBlank();
        return MAPPER.readTree(r.out());
    }

    private static boolean hasRule(JsonNode matches, int ruleId) {
        for (JsonNode m : matches) {
            if (m.path("ruleId").asInt() == ruleId) {
                return true;
            }
        }
        return false;
    }

    // ================================================================== verify

    @Test
    void verifySummarizesRulesSkippedAndErrors() throws Exception {
        Run base = cli("waf", "verify", "--baseDir", tempDir.toString());
        assertThat(base.code()).isZero();
        JsonNode j = json(base);
        assertThat(j.path("ok").asBoolean()).isTrue();
        assertThat(j.path("name").asText()).isEqualTo("owc-crs");
        assertThat(j.path("version").asText()).isEqualTo("4.25.2");
        assertThat(j.path("builtin").asBoolean()).isTrue();
        assertThat(j.path("included").asInt()).isGreaterThan(300);
        assertThat(j.path("skipped").asInt()).isGreaterThan(0);
        // §18.11：920390 纳入 → included 533 → 534，skipped 18 → 17（chain 8 → 7）
        // §18.12：FILES*/REQBODY_PROCESSOR 解锁 920400/920410/920240/932180 → included 534 → 538，skipped 17 → 13
        // 第五轮 ctl 子集 + initcol：included 538 → 547，skipped 13 → 4（仅 @detectSQLi/@detectXSS）
        assertThat(j.path("included").asInt()).as("included 547（含 920390 + §18.12 4 条 chain + 第五轮 9 条 ctl/initcol）").isEqualTo(547);
        assertThat(j.path("skipped").asInt()).as("skipped 4（@detectSQLi/@detectXSS）").isEqualTo(4);
        assertThat(j.path("markers").asInt()).isGreaterThan(0);
        assertThat(j.path("rules").asInt()).isEqualTo(j.path("included").asInt() + j.path("markers").asInt());
        assertThat(j.path("errorCount").asInt()).isZero();
        assertThat(j.path("errors")).isEmpty();
        // 第五轮后 skipped 仅 @detectSQLi/@detectXSS（无 chain skipped）
        boolean hasDetectReason = false;
        for (java.util.Iterator<String> it = j.path("skippedByReason").fieldNames(); it.hasNext(); ) {
            String reason = it.next();
            if (reason.contains("detectSQLi") || reason.contains("detectXSS")) {
                hasDetectReason = true;
            }
        }
        assertThat(hasDetectReason).as("skippedByReason 应含 @detectSQLi/@detectXSS 原因: %s", j.path("skippedByReason")).isTrue();
        assertThat(j.path("skippedDetail").toString()).contains("942100").contains("941100");
        assertThat(j.path("skippedDetail")).isNotEmpty();
        assertThat(j.path("skippedDetail").get(0).has("id")).isTrue();
        assertThat(j.path("skippedDetail").get(0).has("reason")).isTrue();
        // §18.10：verify 输出 CRS 运行时 TX 默认（参数限额默认 255/100/400 → 920360/920370/920380 生效；
        // 920250 默认关，需 waf.crs.validateUtf8Encoding=true）
        assertThat(j.path("crs").path("maxNumArgs").asInt()).isEqualTo(255);
        assertThat(j.path("crs").path("argNameLength").asInt()).isEqualTo(100);
        assertThat(j.path("crs").path("argLength").asInt()).isEqualTo(400);
        // §18.11：totalArgLength（CRS 示例值 64000）→ 920390 默认生效
        assertThat(j.path("crs").path("totalArgLength").asInt()).isEqualTo(64000);
        // §18.12：文件限额（CRS 示例值 1048576 = 1 MiB）→ 920400/920410 默认生效
        assertThat(j.path("crs").path("maxFileSize").asInt()).isEqualTo(1048576);
        assertThat(j.path("crs").path("combinedFileSizes").asInt()).isEqualTo(1048576);
        assertThat(j.path("crs").path("validateUtf8Encoding").asBoolean()).isFalse();
        assertThat(j.path("crs").path("txDefaults").path("max_num_args").asText()).isEqualTo("255");
        assertThat(j.path("crs").path("txDefaults").path("total_arg_length").asText()).isEqualTo("64000");
        assertThat(j.path("crs").path("txDefaults").path("max_file_size").asText()).isEqualTo("1048576");
        assertThat(j.path("crs").path("txDefaults").path("combined_file_sizes").asText()).isEqualTo("1048576");
        assertThat(j.path("crs").path("txDefaults").path("crs_validate_utf8_encoding").asText()).isEqualTo("0");
        assertThat(j.path("crs").path("activeTxGatedRules").toString())
                .contains("920380").contains("920360").contains("920370").contains("920390")
                .contains("920400").contains("920410")
                .doesNotContain("920250");

        // 自定义规则：坏正则 → errors（verify 失败退出码 1）；不支持算子 → 仅 skipped；合法规则 → included +1
        Path custom = tempDir.resolve("conf/waf/custom");
        Files.createDirectories(custom);
        Files.writeString(custom.resolve("mixed.conf"), """
                SecRule ARGS "@rx (unclosed" "id:990001,phase:2,deny,msg:'bad regex'"
                SecRule ARGS "@unknownOp x" "id:990002,phase:2,deny,msg:'unsupported op'"
                SecRule ARGS:x "@streq hello-custom" "id:990003,phase:2,deny,msg:'custom ok'"
                SecRule ARGS "@rx seed" "id:990004,phase:2,block,chain"
                SecRule ARGS "@rx (broken" "setvar:'tx.x=1'"
                """, StandardCharsets.UTF_8);
        Run bad = cli("waf", "verify", "--baseDir", tempDir.toString());
        assertThat(bad.code()).as("规则集存在解析/编译错误 → verify 退出码 1").isEqualTo(1);
        JsonNode bj = json(bad);
        assertThat(bj.path("ok").asBoolean()).isFalse();
        // 错误：普通规则坏正则 990001 + chain 子规则坏正则 990004（整条链 skipped，归为规则错误）
        assertThat(bj.path("errorCount").asInt()).isEqualTo(2);
        assertThat(bj.path("errors")).hasSize(2);
        assertThat(bj.path("errors").toString()).contains("990001").contains("990004").contains("正则");
        assertThat(bj.path("included").asInt()).isEqualTo(j.path("included").asInt() + 1);
        assertThat(bj.path("skipped").asInt()).isEqualTo(j.path("skipped").asInt() + 3);
        assertThat(bj.path("rules").asInt()).isEqualTo(j.path("rules").asInt() + 1);
        // 不支持算子属于「子集边界」不计 error，只在 skippedDetail 中
        assertThat(bj.path("skippedDetail").toString()).contains("990002").contains("@unknownOp");
        assertThat(bj.path("skippedDetail").toString()).contains("990004").contains("chain 子规则");
    }

    @Test
    void verifySupportsRulesDirOverride() throws Exception {
        int baseline = json(cli("waf", "verify", "--baseDir", tempDir.toString())).path("included").asInt();
        Path alt = tempDir.resolve("alt-waf");
        Files.createDirectories(alt.resolve("custom"));
        Files.writeString(alt.resolve("custom/custom.conf"), """
                SecRule ARGS:x "@streq hello-custom" "id:990501,phase:2,deny,msg:'custom rulesDir rule'"
                """, StandardCharsets.UTF_8);
        Run r = cli("waf", "verify", "--baseDir", tempDir.toString(), "--rulesDir", alt.toString());
        assertThat(r.code()).isZero();
        JsonNode j = json(r);
        assertThat(j.path("rulesDir").asText()).contains("alt-waf");
        assertThat(j.path("included").asInt()).isEqualTo(baseline + 1);
        assertThat(j.path("files").asInt()).isGreaterThan(20);
    }

    // ================================================================== test：参数回放

    @Test
    void testReplaysMethodQueryHeadersUaBodyAndReportsActionScoreMatches() throws Exception {
        Run sqli = cli("waf", "test", "--baseDir", tempDir.toString(),
                "--method", "POST", "--path", "/login", "--query", "from=cli",
                "--header", "X-Test: 1", "--ua", "Mozilla/5.0 test", "--cookie", "sid=abc123",
                "--body", "account=admin' OR '1'='1&password=x");
        assertThat(sqli.code()).isZero();
        JsonNode j = json(sqli);
        assertThat(j.path("matched").asBoolean()).isTrue();
        assertThat(j.path("blocked").asBoolean()).isTrue();
        assertThat(j.path("action").asText()).isEqualTo("block");
        assertThat(j.path("score").asInt()).isGreaterThanOrEqualTo(0);
        assertThat(j.path("anomalyThreshold").asInt()).isEqualTo(5);
        assertThat(j.path("paranoiaLevel").asInt()).isEqualTo(1);
        assertThat(j.path("ruleset").asText()).isEqualTo("owc-crs");
        assertThat(j.path("ruleVersion").asText()).isEqualTo("4.25.2");
        assertThat(j.path("rulesLoaded").asInt()).isGreaterThan(300);
        assertThat(hasRule(j.path("matches"), 980002)).isTrue();

        JsonNode req = j.path("request");
        assertThat(req.path("method").asText()).isEqualTo("POST");
        assertThat(req.path("path").asText()).isEqualTo("/login");
        assertThat(req.path("query").asText()).isEqualTo("from=cli");
        assertThat(req.path("bodyBytes").asInt()).isEqualTo("account=admin' OR '1'='1&password=x".length());
        assertThat(req.path("headers").path("X-Test").get(0).asText()).isEqualTo("1");
        assertThat(req.path("headers").path("User-Agent").get(0).asText()).isEqualTo("Mozilla/5.0 test");
        assertThat(req.path("headers").path("Cookie").get(0).asText()).isEqualTo("sid=abc123");
        // --body 形如 a=b 且未指定 Content-Type → 自动补 form 类型（兼容旧行为）
        assertThat(req.path("headers").path("Content-Type").get(0).asText())
                .isEqualTo("application/x-www-form-urlencoded");

        JsonNode m = null;
        for (JsonNode x : j.path("matches")) {
            if (x.path("ruleId").asInt() == 980002) {
                m = x;
            }
        }
        assertThat(m).isNotNull();
        assertThat(m.path("family").asText()).isEqualTo("OWC");
        assertThat(m.path("matchedVar").asText()).startsWith("ARGS:");
        assertThat(m.path("directDeny").asBoolean()).isTrue();
        assertThat(m.path("tags").toString()).contains("OWC-WAF/SQLI");
    }

    @Test
    void testUaAndCookieOptionsParticipateInDetection() throws Exception {
        Run ua = cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/", "--ua", "sqlmap/1.7");
        assertThat(ua.code()).isZero();
        JsonNode uj = json(ua);
        assertThat(uj.path("matched").asBoolean()).isTrue();
        assertThat(hasRule(uj.path("matches"), 913100)).as("scanner UA rule").isTrue();
        assertThat(uj.path("request").path("headers").path("User-Agent").get(0).asText()).isEqualTo("sqlmap/1.7");

        Run cookie = cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/",
                "--cookie", "sid=1' OR '1'='1");
        JsonNode cj = json(cookie);
        assertThat(cj.path("matched").asBoolean()).isTrue();
        assertThat(cj.path("request").path("headers").path("Cookie").get(0).asText()).isEqualTo("sid=1' OR '1'='1");
        assertThat(cj.path("matches").toString()).contains("REQUEST_HEADERS:Cookie");
        assertThat(hasRule(cj.path("matches"), 980001)).isTrue();
    }

    @Test
    void testJsonBodyWithContentTypeIsParsedIntoArgs() throws Exception {
        Run r = cli("waf", "test", "--baseDir", tempDir.toString(), "--method", "POST", "--path", "/api",
                "--content-type", "application/json", "--body", "{\"q\":\"<script>alert(1)</script>\"}");
        assertThat(r.code()).isZero();
        JsonNode j = json(r);
        assertThat(j.path("matched").asBoolean()).isTrue();
        assertThat(j.path("matches").toString()).contains("ARGS:q");
        assertThat(j.path("request").path("headers").path("Content-Type").get(0).asText())
                .isEqualTo("application/json");
    }

    @Test
    void testBenignRequestIsAllowed() throws Exception {
        Run r = cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/hello", "--query", "q=hello&page=2");
        assertThat(r.code()).isZero();
        JsonNode j = json(r);
        assertThat(j.path("matched").asBoolean()).isFalse();
        assertThat(j.path("blocked").asBoolean()).isFalse();
        assertThat(j.path("action").asText()).isEqualTo("allow");
        assertThat(j.path("score").asInt()).isZero();
        assertThat(j.path("matches")).isEmpty();
    }

    // ================================================================== test：退出码语义

    @Test
    void failOnBlockAndFailOnMatchExitCodes() throws Exception {
        // 命中 deny → --fail-on-block 退出 3；默认仍 0（兼容）
        Run def = cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/search",
                "--query", "id=1' OR '1'='1");
        assertThat(def.code()).isZero();
        assertThat(json(def).path("blocked").asBoolean()).isTrue();

        Run fob = cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/search",
                "--query", "id=1' OR '1'='1", "--fail-on-block");
        assertThat(fob.code()).isEqualTo(3);
        assertThat(json(fob).path("action").asText()).isEqualTo("block");
        Run fom = cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/search",
                "--query", "id=1' OR '1'='1", "--fail-on-match");
        assertThat(fom.code()).isEqualTo(3);

        // 命中但未达阈值（open redirect 980030 WARNING=3 < 5）：action=detect
        Run detect = cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/go",
                "--query", "next=http://evil.example");
        JsonNode dj = json(detect);
        assertThat(dj.path("matched").asBoolean()).isTrue();
        assertThat(dj.path("blocked").asBoolean()).isFalse();
        assertThat(dj.path("action").asText()).isEqualTo("detect");
        assertThat(dj.path("score").asInt()).isEqualTo(3);
        assertThat(detect.code()).isZero();
        assertThat(cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/go",
                "--query", "next=http://evil.example", "--fail-on-block").code()).isZero();
        assertThat(cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/go",
                "--query", "next=http://evil.example", "--fail-on-match").code()).isEqualTo(3);

        // 无命中 → 两个 flag 均 0
        assertThat(cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/hello", "--query", "q=hello",
                "--fail-on-block").code()).isZero();
        assertThat(cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/hello", "--query", "q=hello",
                "--fail-on-match").code()).isZero();
    }

    @Test
    void badOptionsReturnUsageExitCode2() throws Exception {
        Run badHeader = cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/", "--header", "oops");
        assertThat(badHeader.code()).isEqualTo(2);
        assertThat(badHeader.err()).contains("--header must be 'Name: value'");
        assertThat(badHeader.out()).isEmpty();

        Run blankMethod = cli("waf", "test", "--baseDir", tempDir.toString(), "--method", "  ");
        assertThat(blankMethod.code()).isEqualTo(2);
        assertThat(blankMethod.err()).contains("--method");

        Path invalid = tempDir.resolve("bad-request.txt");
        Files.writeString(invalid, "NOT-A-REQUEST-LINE\n", StandardCharsets.UTF_8);
        Run badFile = cli("waf", "test", "--baseDir", tempDir.toString(), "--file", invalid.toString());
        assertThat(badFile.code()).isEqualTo(2);
        assertThat(badFile.err()).contains("invalid request file");

        Run missingFile = cli("waf", "test", "--baseDir", tempDir.toString(),
                "--file", tempDir.resolve("nope.txt").toString());
        assertThat(missingFile.code()).isEqualTo(1);
        assertThat(missingFile.err()).contains("request file not found");
    }

    // ================================================================== test：--file 原始请求回放 + 配置生效

    @Test
    void rawRequestFileReplaySupportsMultiHeadersAndOverrides() throws Exception {
        Path req = tempDir.resolve("request.txt");
        Files.writeString(req, """
                POST /login?from=file HTTP/1.1\r
                Host: example.test\r
                User-Agent: Mozilla/5.0 file-agent\r
                Content-Type: application/x-www-form-urlencoded\r
                Cookie: sid=abc123\r
                X-Trace: t-1\r
                X-Trace: t-2\r
                \r
                account=admin' OR '1'='1&password=x
                """, StandardCharsets.UTF_8);
        Run r = cli("waf", "test", "--baseDir", tempDir.toString(), "--file", req.toString());
        assertThat(r.code()).isZero();
        JsonNode j = json(r);
        assertThat(j.path("matched").asBoolean()).isTrue();
        assertThat(j.path("action").asText()).isEqualTo("block");
        assertThat(j.path("request").path("method").asText()).isEqualTo("POST");
        assertThat(j.path("request").path("path").asText()).isEqualTo("/login");
        assertThat(j.path("request").path("query").asText()).isEqualTo("from=file");
        assertThat(j.path("request").path("headers").path("Host").get(0).asText()).isEqualTo("example.test");
        assertThat(j.path("request").path("headers").path("X-Trace")).hasSize(2);
        assertThat(j.path("request").path("headers").path("User-Agent").get(0).asText())
                .isEqualTo("Mozilla/5.0 file-agent");
        assertThat(hasRule(j.path("matches"), 980002)).isTrue();

        // 显式 --ua / --header / --query / --body 覆盖文件中的对应字段
        Run over = cli("waf", "test", "--baseDir", tempDir.toString(), "--file", req.toString(),
                "--ua", "sqlmap/1.7", "--query", "from=override", "--body", "q=hello", "--header", "X-Extra: yes");
        JsonNode oj = json(over);
        assertThat(oj.path("request").path("headers").path("User-Agent").get(0).asText()).isEqualTo("sqlmap/1.7");
        assertThat(oj.path("request").path("query").asText()).isEqualTo("from=override");
        assertThat(oj.path("request").path("headers").path("X-Extra").get(0).asText()).isEqualTo("yes");
        assertThat(hasRule(oj.path("matches"), 913100)).isTrue();
        assertThat(oj.path("request").path("bodyBytes").asInt()).isEqualTo("q=hello".length());
    }

    @Test
    void testHonorsServerConfigAnomalyThreshold() throws Exception {
        Path conf = tempDir.resolve("conf");
        Files.createDirectories(conf);
        Files.writeString(conf.resolve("server.json"), """
                { "waf": { "enabled": false, "anomalyThreshold": 3, "paranoiaLevel": 1 } }
                """, StandardCharsets.UTF_8);
        // 980030 WARNING=3：默认阈值 5 → detect；server.json threshold=3 → block
        Run r = cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/go",
                "--query", "next=http://evil.example");
        assertThat(r.code()).isZero();
        JsonNode j = json(r);
        assertThat(j.path("anomalyThreshold").asInt()).isEqualTo(3);
        assertThat(j.path("matched").asBoolean()).isTrue();
        assertThat(j.path("blocked").asBoolean()).isTrue();
        assertThat(j.path("action").asText()).isEqualTo("block");
        assertThat(cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/go",
                "--query", "next=http://evil.example", "--fail-on-block").code()).isEqualTo(3);
    }

    @Test
    void rulesDirOverrideAppliesToTest() throws Exception {
        Path alt = tempDir.resolve("alt-waf");
        Files.createDirectories(alt.resolve("custom"));
        Files.writeString(alt.resolve("custom/custom.conf"), """
                SecRule ARGS:x "@streq hello-custom" "id:990501,phase:2,deny,msg:'custom rulesDir rule'"
                """, StandardCharsets.UTF_8);
        Run hit = cli("waf", "test", "--baseDir", tempDir.toString(), "--rulesDir", alt.toString(),
                "--path", "/x", "--query", "x=hello-custom");
        JsonNode hj = json(hit);
        assertThat(hit.code()).isZero();
        assertThat(hj.path("matched").asBoolean()).isTrue();
        assertThat(hasRule(hj.path("matches"), 990501)).isTrue();
        assertThat(hj.path("rulesLoaded").asInt()).isGreaterThan(500);

        Run miss = cli("waf", "test", "--baseDir", tempDir.toString(), "--rulesDir", alt.toString(),
                "--path", "/x", "--query", "x=other");
        assertThat(json(miss).path("matched").asBoolean()).isFalse();
    }

    @Test
    void helpDocumentsEnhancedWafOptions() {
        Run help = cli("help");
        assertThat(help.code()).isZero();
        assertThat(help.out()).contains("--fail-on-block").contains("--fail-on-match")
                .contains("--ua UA").contains("--file request.txt").contains("--ruleset NAME")
                .contains("errors");
    }

    // ================================================================== §18.10 新默认经 waf test 生效

    @Test
    void newDefaultsApplyToWafTestOffline() throws Exception {
        // 920370 值长度限额：401 字符 → block；恰好 400 → allow
        Run longV = cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/x",
                "--query", "q=" + "a".repeat(401));
        JsonNode lj = json(longV);
        assertThat(lj.path("blocked").asBoolean()).isTrue();
        assertThat(hasRule(lj.path("matches"), 920370)).isTrue();
        assertThat(json(cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/x",
                "--query", "q=" + "a".repeat(400))).path("matched").asBoolean()).isFalse();

        // 920390（§18.11）：ARGS_COMBINED_SIZE > total_arg_length（默认 64000）。默认 scanBudgetMs=50 下用
        // 「单参数大值」形态（扫描在预算内）：q=63999 字符 → 1+63999=64000 恰好不命中 920390（920370 值 >400 命中）；
        // q=64000 字符 → 64001 → 920390 命中。
        Run atTotal = cli("waf", "test", "--baseDir", tempDir.toString(), "--method", "POST", "--path", "/x",
                "--body", "q=" + "x".repeat(63_999));
        JsonNode atj = json(atTotal);
        assertThat(atj.path("matched").asBoolean()).isTrue();
        assertThat(hasRule(atj.path("matches"), 920370)).isTrue();
        assertThat(hasRule(atj.path("matches"), 920390)).as("63999+1=64000 → no 920390").isFalse();
        Run total = cli("waf", "test", "--baseDir", tempDir.toString(), "--method", "POST", "--path", "/x",
                "--body", "q=" + "x".repeat(64_000));
        JsonNode tj = json(total);
        assertThat(tj.path("blocked").asBoolean()).as("920390 via waf test: %s", tj.path("matches")).isTrue();
        assertThat(hasRule(tj.path("matches"), 920390)).isTrue();

        // XML 请求体：XML:/* 元素文本解码后的 XSS → 941160 block
        Run xml = cli("waf", "test", "--baseDir", tempDir.toString(), "--method", "POST", "--path", "/api",
                "--content-type", "application/xml",
                "--body", "<root><msg>&lt;script&gt;alert(1)&lt;/script&gt;</msg></root>");
        JsonNode xj = json(xml);
        assertThat(xj.path("blocked").asBoolean()).as("XML request body scanned").isTrue();
        assertThat(hasRule(xj.path("matches"), 941160)).isTrue();
        assertThat(xj.path("matches").toString()).contains("XML:/*");

        // 管理台 API 内置默认 allow：waf test 同样生效（不会因 query 像 SQLi 而报 block）
        Run admin = cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/admin-console/api/config",
                "--query", "q=1' OR '1'='1");
        JsonNode aj = json(admin);
        assertThat(aj.path("matched").asBoolean()).as("builtin allow /admin-console/api/").isFalse();
        assertThat(aj.path("action").asText()).isEqualTo("allow");
        // /waf-demo 路径不受内置 allow 影响
        Run demo = cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/waf-demo/sqli",
                "--query", "id=1' OR '1'='1");
        assertThat(json(demo).path("matched").asBoolean()).isTrue();
    }

    @Test
    void ruleMacrosAndXmlnsXPathAreVisibleInWafTestOutput() throws Exception {
        Path custom = tempDir.resolve("conf/waf/custom");
        Files.createDirectories(custom);
        Files.writeString(custom.resolve("rule-macros.conf"), """
                SecRule ARGS:q "@streq trigger" "id:990701,phase:2,deny,t:none,severity:'CRITICAL',rev:'3',ver:'OWC-TEST/1.2',maturity:'8',accuracy:'9',tag:'alpha',tag:'beta',msg:'rid=%{RULE.id}|sev=%{RULE.severity}|rev=%{RULE.rev}|ver=%{RULE.ver}|mat=%{RULE.maturity}|acc=%{RULE.accuracy}|tags=%{RULE.tags}'"
                SecRule XML:/xq:root/xq:msg "@rx <script" "id:990702,phase:2,deny,t:none,msg:'xmlns xpath hit',xmlns:xq=http://example.test/ns"
                """, StandardCharsets.UTF_8);
        // %{RULE.*} 在 waf test 输出（matches[].msg）中已展开
        Run r = cli("waf", "test", "--baseDir", tempDir.toString(), "--path", "/x", "--query", "q=trigger");
        assertThat(r.code()).isZero();
        JsonNode j = json(r);
        assertThat(j.path("matched").asBoolean()).isTrue();
        assertThat(j.path("rulesLoaded").asInt()).isGreaterThan(500);
        JsonNode meta = null;
        for (JsonNode x : j.path("matches")) {
            if (x.path("ruleId").asInt() == 990701) {
                meta = x;
            }
        }
        assertThat(meta).isNotNull();
        assertThat(meta.path("msg").asText())
                .isEqualTo("rid=990701|sev=2|rev=3|ver=OWC-TEST/1.2|mat=8|acc=9|tags=alpha,beta");
        assertThat(meta.path("severity").asText()).isEqualTo("CRITICAL");

        // xmlns:prefix=uri 绑定 → 命名空间 XPath 选择器在 waf test 中命中
        Run xr = cli("waf", "test", "--baseDir", tempDir.toString(), "--method", "POST", "--path", "/api",
                "--content-type", "application/xml",
                "--body", "<xq:root xmlns:xq=\"http://example.test/ns\"><xq:msg>&lt;script&gt;alert(1)&lt;/script&gt;</xq:msg></xq:root>");
        JsonNode xj = json(xr);
        assertThat(hasRule(xj.path("matches"), 990702))
                .as("xmlns XPath rule via waf test: %s", xj.path("matches")).isTrue();
    }
}
