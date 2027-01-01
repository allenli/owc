package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.core.config.JsonConfigManager;

/**
 * §18.12 {@code FILES*}（multipart 元数据）+ {@code REQBODY_PROCESSOR} + 解锁的 4 条 skipped chain：
 * 920400（REQBODY_PROCESSOR/Content-Length）、920410（FILES_COMBINED_SIZE）、920240（URLENCODED + 编码校验）、
 * 932180（restricted-upload，FILES 文件名 + MATCHED_VARS 排除）。
 *
 * <p>口径与 ModSecurity v3 一致：FILES=客户端文件名（key=字段名）、FILES_NAMES=字段名、FILES_SIZES=内容原始
 * 字节数、FILES_COMBINED_SIZE=合计；只统计带非空 filename 的顶层 part；大文件 size 取自完整 raw body
 * （不受 maxInspectBodyBytes 截断影响）；不做 CTE 解码。</p>
 */
class WafFilesVariablesTest {

    @TempDir
    Path tempDir;

    private record Part(String name, String filename, byte[] content) {
    }

    private static Part field(String name, String value) {
        return new Part(name, null, value.getBytes(StandardCharsets.UTF_8));
    }

    private static Part file(String name, String filename, String content) {
        return new Part(name, filename, content.getBytes(StandardCharsets.UTF_8));
    }

    private static Part file(String name, String filename, byte[] content) {
        return new Part(name, filename, content);
    }

    /** 构造标准 CRLF multipart/form-data body（带 filename 的 part 才写 filename 参数）。 */
    private static byte[] mp(String boundary, Part... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Part p : parts) {
            out.writeBytes(("--" + boundary + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            String cd = "Content-Disposition: form-data; name=\"" + p.name() + "\"";
            if (p.filename() != null) {
                cd += "; filename=\"" + p.filename() + "\"";
            }
            out.writeBytes((cd + "\r\n").getBytes(StandardCharsets.UTF_8));
            if (p.filename() != null) {
                out.writeBytes("Content-Type: application/octet-stream\r\n".getBytes(StandardCharsets.ISO_8859_1));
            }
            out.writeBytes("\r\n".getBytes(StandardCharsets.ISO_8859_1));
            out.writeBytes(p.content());
            out.writeBytes("\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
        out.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    private static Map<String, List<String>> headers(String contentType) {
        Map<String, List<String>> h = new LinkedHashMap<>();
        h.put("Host", List.of("example.test"));
        h.put("User-Agent", List.of("WAF-Test/1.0")); // 避免 PL2 的 920320（缺 UA）干扰评分断言
        if (contentType != null) {
            h.put("Content-Type", List.of(contentType));
        }
        return h;
    }

    private static WafRequestContext mpCtx(byte[] body, String boundary) {
        return WafRequestContext.forTestBytes("POST", "/upload", null, body,
                headers("multipart/form-data; boundary=" + boundary), "203.0.113.9");
    }

    private static WafRequestContext mpCtx(byte[] body, String boundary, WafConfig cfg) {
        return WafRequestContext.forTestBytes("POST", "/upload", null, body,
                headers("multipart/form-data; boundary=" + boundary), "203.0.113.9", cfg);
    }

    private WafConfig config(String json) throws Exception {
        Path f = tempDir.resolve("cfg-" + System.nanoTime() + ".json");
        Files.writeString(f, json);
        ConfigNode root = JsonConfigManager.create(f).root();
        return WafConfig.from(root, tempDir);
    }

    private WafEngine engine(WafConfig.CrsOptions crs, int threshold) throws Exception {
        WafRuleSet rs = WafRuleSetLoader.load(WafConfig.defaults(tempDir));
        return new WafEngine(rs, WafExclusions.empty(), 1, threshold, 5000, 1024, -1L, 2, crs);
    }

    private WafEngine defaultEngine(int threshold) throws Exception {
        WafRuleSet rs = WafRuleSetLoader.load(WafConfig.defaults(tempDir));
        return new WafEngine(rs, WafExclusions.empty(), 1, threshold, 5000);
    }

    private static boolean hasRule(WafVerdict v, int id) {
        return v.matches().stream().anyMatch(m -> m.ruleId() == id);
    }

    private static WafMatch match(WafVerdict v, int id) {
        return v.matches().stream().filter(m -> m.ruleId() == id).findFirst().orElseThrow(
                () -> new AssertionError("rule " + id + " not matched: " + v.matches()));
    }

    private static List<String> values(List<WafRequestContext.Value> vs) {
        List<String> out = new ArrayList<>();
        for (WafRequestContext.Value v : vs) {
            out.add(v.value());
        }
        return out;
    }

    private static List<String> names(List<WafRequestContext.Value> vs) {
        List<String> out = new ArrayList<>();
        for (WafRequestContext.Value v : vs) {
            out.add(v.name());
        }
        return out;
    }

    // ================================================================== FILES* 变量视图

    @Test
    void filesCollectionsFromMultipartMetadata() {
        byte[] body = mp("BOUNDARY1",
                field("title", "hello ordinary field"),
                file("upload", "report.txt", "hello"),          // 5 bytes
                file("avatar", "pic.png", "0123456789"),        // 10 bytes
                file("upload", "second.txt", "abc"));           // 3 bytes（重复字段名保留多值）
        WafRequestContext ctx = mpCtx(body, "BOUNDARY1");

        assertThat(ctx.requestBodyProcessor()).isEqualTo("MULTIPART");
        assertThat(ctx.fileParts()).hasSize(3);

        // FILES：key=字段名，value=客户端文件名
        assertThat(names(ctx.files())).containsExactly("upload", "avatar", "upload");
        assertThat(values(ctx.files())).containsExactly("report.txt", "pic.png", "second.txt");
        // FILES_NAMES：表单字段名（普通字段 title 不计入）
        assertThat(values(ctx.filesNames())).containsExactly("upload", "avatar", "upload");
        assertThat(ctx.filesNames()).allMatch(v -> v.name().equals(v.value()));
        // FILES_SIZES：内容原始字节数（不含 part 头与 boundary 前 CRLF；"hello"=5 而非 7）
        assertThat(values(ctx.filesSizes())).containsExactly("5", "10", "3");
        assertThat(ctx.filesCombinedSize()).isEqualTo(18L);
        assertThat(ctx.filesTmpNames()).isEmpty();

        // WafEngine.collect 接线 + 选择器/计数/单值集合
        WafEvalState st = new WafEvalState();
        assertThat(values(WafEngine.collect("FILES", ctx, st))).containsExactly("report.txt", "pic.png", "second.txt");
        assertThat(values(WafEngine.collect("FILES_NAMES", ctx, st))).containsExactly("upload", "avatar", "upload");
        assertThat(values(WafEngine.collect("FILES_SIZES", ctx, st))).containsExactly("5", "10", "3");
        assertThat(values(WafEngine.collect("FILES_COMBINED_SIZE", ctx, st))).containsExactly("18");
        assertThat(values(WafEngine.collect("FILES_TMPNAMES", ctx, st))).isEmpty();
        // 选择器按字段名（key）过滤，含重复字段名全部保留
        assertThat(values(WafEngine.collect("FILES:upload", ctx, st)))
                .containsExactly("report.txt", "second.txt");
        assertThat(values(WafEngine.collect("FILES_SIZES:/^av/", ctx, st))).containsExactly("10");
        // 计数：&COLLECTION
        assertThat(values(WafEngine.collect("&FILES", ctx, st))).containsExactly("3");
        assertThat(values(WafEngine.collect("&FILES_NAMES", ctx, st))).containsExactly("3");
        assertThat(values(WafEngine.collect("&FILES_COMBINED_SIZE", ctx, st))).containsExactly("1");
    }

    @Test
    void nonFilePartsAndNonMultipartRequestsProduceEmptyFiles() {
        // 普通 urlencoded 请求：无 FILES，processor=URLENCODED
        WafRequestContext form = WafRequestContext.forTest("POST", "/echo", null, "a=1&b=2",
                headers("application/x-www-form-urlencoded"), "203.0.113.9");
        assertThat(form.requestBodyProcessor()).isEqualTo("URLENCODED");
        assertThat(form.files()).isEmpty();
        assertThat(form.filesNames()).isEmpty();
        assertThat(form.filesSizes()).isEmpty();
        assertThat(form.filesCombinedSize()).isZero();
        assertThat(values(WafEngine.collect("FILES_COMBINED_SIZE", form, new WafEvalState())))
                .containsExactly("0");
        assertThat(WafEngine.collect("FILES", form, new WafEvalState())).isEmpty();

        // multipart 但只有普通字段（无 filename）→ 不是文件，不计入 FILES*
        byte[] onlyFields = mp("B", field("name", "test"), field("email", "a@b.c"));
        WafRequestContext ctx = mpCtx(onlyFields, "B");
        assertThat(ctx.requestBodyProcessor()).isEqualTo("MULTIPART");
        assertThat(ctx.files()).isEmpty();
        assertThat(ctx.filesCombinedSize()).isZero();

        // filename=""（空）→ 按 ModSecurity 口径是普通表单字段，不计入
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(("--B\r\nContent-Disposition: form-data; name=\"f\"; filename=\"\"\r\n\r\n"
                + "data\r\n--B--\r\n").getBytes(StandardCharsets.ISO_8859_1));
        WafRequestContext emptyName = mpCtx(out.toByteArray(), "B");
        assertThat(emptyName.files()).isEmpty();
        assertThat(emptyName.filesCombinedSize()).isZero();
    }

    @Test
    void multipartEdgeCasesQuotedBoundaryFilenameStarAndLf() {
        // 带引号 boundary
        byte[] quoted = mp("Q-1", file("f", "a.txt", "abc"));
        WafRequestContext c1 = WafRequestContext.forTestBytes("POST", "/upload", null, quoted,
                headers("multipart/form-data; boundary=\"Q-1\""), "203.0.113.9");
        assertThat(values(c1.files())).containsExactly("a.txt");
        assertThat(c1.filesCombinedSize()).isEqualTo(3L);

        // filename*=UTF-8''...（RFC 5987）且无 filename= → 解码为中文文件名
        byte[] star = ("--B\r\nContent-Disposition: form-data; name=\"f\"; "
                + "filename*=UTF-8''%E6%8A%A5%E5%91%8A.txt\r\n\r\nhello\r\n--B--\r\n")
                .getBytes(StandardCharsets.ISO_8859_1);
        WafRequestContext c2 = mpCtx(star, "B");
        assertThat(values(c2.files())).containsExactly("报告.txt");
        assertThat(c2.filesCombinedSize()).isEqualTo(5L);

        // 裸 LF 行结束 + 内容中含 CRLF（内容字节数按原始字节：a\r\nb = 4）
        byte[] lf = ("--B\nContent-Disposition: form-data; name=\"f\"; filename=\"lf.bin\"\n\n"
                + "a\r\nb\n--B--\n").getBytes(StandardCharsets.ISO_8859_1);
        WafRequestContext c3 = mpCtx(lf, "B");
        assertThat(values(c3.files())).containsExactly("lf.bin");
        assertThat(values(c3.filesSizes())).containsExactly("4");

        // 缺 boundary / 非 multipart → 空（不抛）
        WafRequestContext noBoundary = WafRequestContext.forTestBytes("POST", "/upload", null, quoted,
                headers("multipart/form-data"), "203.0.113.9");
        assertThat(noBoundary.files()).isEmpty();
        WafRequestContext notMultipart = WafRequestContext.forTestBytes("POST", "/upload", null, quoted,
                headers("text/plain; boundary=Q-1"), "203.0.113.9");
        assertThat(notMultipart.requestBodyProcessor()).isEmpty();
        assertThat(notMultipart.files()).isEmpty();
    }

    @Test
    void fileSizesUseFullBodyBeyondMaxInspectBodyBytes() throws Exception {
        // maxInspectBodyBytes=1024：检查用 body 被截断，但 FILES_SIZES/FILES_COMBINED_SIZE 仍取完整 raw body
        WafConfig cfg = config("""
                { "waf": { "maxInspectBodyBytes": 1024 } }
                """);
        assertThat(cfg.maxInspectBodyBytes()).isEqualTo(1024L);
        byte[] large = new byte[200_000];
        java.util.Arrays.fill(large, (byte) 'x');
        byte[] body = mp("BIG", file("big", "big.bin", large), file("small", "s.txt", "1234567"));
        assertThat(body.length).isGreaterThan(200_000);

        WafRequestContext ctx = mpCtx(body, "BIG", cfg);
        assertThat(ctx.body()).hasSize(1024); // 检查副本按上限截断
        assertThat(values(ctx.files())).containsExactly("big.bin", "s.txt");
        assertThat(values(ctx.filesSizes())).containsExactly("200000", "7");
        assertThat(ctx.filesCombinedSize()).isEqualTo(200_007L);

        // 920410 用完整 body 的 FILES_COMBINED_SIZE 判定（combinedFileSizes=1000；关闭 maxFileSize 以隔离）
        WafEngine e = engine(new WafConfig.CrsOptions(0, 0, 0, 0, 0, 1000, false, true), 5);
        WafVerdict v = e.evaluate(ctx);
        assertThat(hasRule(v, 920410)).as("combined 200007 > 1000 (full body, not truncated): %s", v.matches())
                .isTrue();
        assertThat(v.blocked()).isTrue();
        assertThat(match(v, 920410).msg()).isEqualTo("Total uploaded files size too large");
    }

    // ================================================================== REQBODY_PROCESSOR

    @Test
    void requestBodyProcessorFromContentType() {
        assertThat(processor("multipart/form-data; boundary=B")).isEqualTo("MULTIPART");
        assertThat(processor("Multipart/Form-Data; boundary=\"B\"")).isEqualTo("MULTIPART");
        assertThat(processor("application/x-www-form-urlencoded")).isEqualTo("URLENCODED");
        assertThat(processor("application/x-www-form-urlencoded; charset=UTF-8")).isEqualTo("URLENCODED");
        assertThat(processor("application/json")).isEqualTo("JSON");
        assertThat(processor("application/json; charset=utf-8")).isEqualTo("JSON");
        assertThat(processor("application/problem+json")).isEqualTo("JSON");
        assertThat(processor("application/xml")).isEqualTo("XML");
        assertThat(processor("text/xml; charset=UTF-8")).isEqualTo("XML");
        assertThat(processor("application/soap+xml")).isEqualTo("XML");
        assertThat(processor("text/plain")).isEmpty();
        assertThat(processor("application/octet-stream")).isEmpty();
        assertThat(processor(null)).isEmpty();

        // 通过 WafEngine.collect：未知/无 Content-Type → 空串值（宏为 ""）
        WafRequestContext plain = WafRequestContext.forTest("GET", "/", null, null,
                Map.of("Host", List.of("example.test")), "203.0.113.9");
        assertThat(values(WafEngine.collect("REQBODY_PROCESSOR", plain, new WafEvalState())))
                .containsExactly("");
    }

    private static String processor(String contentType) {
        WafRequestContext ctx = WafRequestContext.forTest("GET", "/", null, null,
                headers(contentType), "203.0.113.9");
        return ctx.requestBodyProcessor();
    }

    // ================================================================== 解锁的 chain：920410

    @Test
    void rule920410CombinedFileSizeLimit() throws Exception {
        WafEngine e = engine(new WafConfig.CrsOptions(0, 0, 0, 0, 0, 100, false, true), 5);
        // 合计恰好 100（60+40）→ 不命中
        byte[] atLimit = mp("B", file("a", "a.txt", "a".repeat(60)), file("b", "b.txt", "b".repeat(40)));
        WafVerdict ok = e.evaluate(mpCtx(atLimit, "B"));
        assertThat(hasRule(ok, 920410)).as("combined exactly 100 must not hit: %s", ok.matches()).isFalse();
        // 合计 101（60+41）→ 命中 920410（CRITICAL 5 → blocked）
        byte[] over = mp("B", file("a", "a.txt", "a".repeat(60)), file("b", "b.txt", "b".repeat(41)));
        WafVerdict hit = e.evaluate(mpCtx(over, "B"));
        assertThat(hasRule(hit, 920410)).isTrue();
        assertThat(hit.blocked()).isTrue();
        assertThat(hit.score()).isEqualTo(5);
        assertThat(match(hit, 920410).msg()).isEqualTo("Total uploaded files size too large");
        // 普通字段不计入文件合计：60+40 文件 + 500 字节普通字段仍不命中 920410
        byte[] withBigField = mp("B", file("a", "a.txt", "a".repeat(60)), file("b", "b.txt", "b".repeat(40)),
                field("note", "z".repeat(500)));
        assertThat(hasRule(e.evaluate(mpCtx(withBigField, "B")), 920410)).isFalse();
        // 非 multipart（无 FILES）→ 不命中 920410
        WafRequestContext form = WafRequestContext.forTest("POST", "/echo", null, "q=" + "x".repeat(500),
                headers("application/x-www-form-urlencoded"), "203.0.113.9");
        assertThat(hasRule(e.evaluate(form), 920410)).isFalse();

        // combinedFileSizes=0 → 不写 TX → 门控 `&TX:COMBINED_FILE_SIZES @eq 1` 不成立 → 920410 惰性
        WafEngine off = engine(new WafConfig.CrsOptions(0, 0, 0, 0, 0, 0, false, true), 5);
        byte[] huge = mp("B", file("a", "a.txt", "a".repeat(5000)));
        assertThat(hasRule(off.evaluate(mpCtx(huge, "B")), 920410)).isFalse();
    }

    // ================================================================== 解锁的 chain：920400

    @Test
    void rule920400MultipartContentLengthLimit() throws Exception {
        // maxFileSize=300（920400 按 CRS 原语义比较请求 Content-Length，不是真实文件大小）
        WafEngine e = engine(new WafConfig.CrsOptions(0, 0, 0, 0, 300, 0, false, true), 5);
        // 小文件 + 大普通字段 → 整包 CL > 300 → 命中 920400（phase 1，REQBODY_PROCESSOR=MULTIPART）
        byte[] over = mp("B", file("a", "a.txt", "x"), field("note", "z".repeat(500)));
        WafVerdict hit = e.evaluate(mpCtx(over, "B"));
        assertThat(hasRule(hit, 920400)).as("multipart CL %d > 300: %s", over.length, hit.matches()).isTrue();
        assertThat(hit.blocked()).isTrue();
        assertThat(match(hit, 920400).msg()).isEqualTo("Uploaded file size too large");
        // 小 multipart（CL ≤ 300）→ 不命中
        byte[] small = mp("B", file("a", "a.txt", "hello"));
        assertThat(hasRule(e.evaluate(mpCtx(small, "B")), 920400)).isFalse();
        // URLENCODED 请求 CL > 300 → REQBODY_PROCESSOR 不是 MULTIPART → 不命中 920400
        WafRequestContext form = WafRequestContext.forTest("POST", "/echo", null, "q=" + "a".repeat(500),
                headers("application/x-www-form-urlencoded"), "203.0.113.9");
        assertThat(hasRule(e.evaluate(form), 920400)).isFalse();
        // chunked（无 Content-Length 头）→ 无 CL 值 → 不命中 920400
        Map<String, List<String>> chunked = new LinkedHashMap<>();
        chunked.put("Host", List.of("example.test"));
        chunked.put("Content-Type", List.of("multipart/form-data; boundary=B"));
        chunked.put("Transfer-Encoding", List.of("chunked"));
        WafRequestContext chunkedCtx = WafRequestContext.forTestBytes("POST", "/upload", null, over, chunked,
                "203.0.113.9");
        assertThat(hasRule(e.evaluate(chunkedCtx), 920400)).isFalse();

        // maxFileSize=0 → 不写 TX → 920400 惰性（大 multipart 不命中）
        WafEngine off = engine(new WafConfig.CrsOptions(0, 0, 0, 0, 0, 0, false, true), 5);
        assertThat(hasRule(off.evaluate(mpCtx(over, "B")), 920400)).isFalse();

        // 默认配置（maxFileSize=1048576）：小 multipart 不误报
        byte[] normal = mp("B", file("file", "note.txt", "hello owc waf"));
        assertThat(hasRule(defaultEngine(5).evaluate(mpCtx(normal, "B")), 920400)).isFalse();
    }

    // ================================================================== 解锁的 chain：920240

    @Test
    void rule920240UrlEncodingAbuse() throws Exception {
        // 920240 带 paranoia-level/2 标签：CRS 的 `TX:DETECTION_PARANOIA_LEVEL @lt 2 → skipAfter END-REQUEST-920...`
        // 在 PL1 跳过该文件 PL2+ 段，PL2 起才求值（按 CRS 语义）。
        WafRuleSet rs = WafRuleSetLoader.load(WafConfig.defaults(tempDir));
        WafEngine e = new WafEngine(rs, WafExclusions.empty(), 2, 5, 5000);
        WafEngine atPl1 = new WafEngine(rs, WafExclusions.empty(), 1, 5, 5000);
        WafRequestContext bad = WafRequestContext.forTest("POST", "/echo", null, "a=%ZZ",
                headers("application/x-www-form-urlencoded"), "203.0.113.9");
        // PL1：920240 被 skipAfter 跳过（PL2 规则不生效）
        assertThat(hasRule(atPl1.evaluate(bad), 920240)).as("paranoia-level/2 rule skipped at PL1").isFalse();

        // 非法 % 编码 → 920240 命中（WARNING=3；阈值 5 下仅 detected 不 block）
        WafVerdict hit = e.evaluate(bad);
        assertThat(hasRule(hit, 920240)).as("invalid percent encoding: %s", hit.matches()).isTrue();
        assertThat(hit.matched()).isTrue();
        assertThat(hit.score()).isGreaterThanOrEqualTo(3).isLessThan(5);
        assertThat(hit.blocked()).as("WARNING 3 < threshold 5").isFalse();
        assertThat(match(hit, 920240).msg()).isEqualTo("URL Encoding Abuse Attack Attempt");
        // 阈值 3 → block
        WafVerdict blocked = new WafEngine(rs, WafExclusions.empty(), 2, 3, 5000).evaluate(bad);
        assertThat(blocked.blocked()).isTrue();

        // 截断的 %（结尾）同样是非法编码 → 命中
        assertThat(hasRule(e.evaluate(WafRequestContext.forTest("POST", "/echo", null, "a=%2",
                headers("application/x-www-form-urlencoded"), "203.0.113.9")), 920240)).isTrue();
        // 合法编码 / 无 % → 不命中
        assertThat(hasRule(e.evaluate(WafRequestContext.forTest("POST", "/echo", null, "a=%20hello%2Fok",
                headers("application/x-www-form-urlencoded"), "203.0.113.9")), 920240)).isFalse();
        assertThat(hasRule(e.evaluate(WafRequestContext.forTest("POST", "/echo", null, "a=plain",
                headers("application/x-www-form-urlencoded"), "203.0.113.9")), 920240)).isFalse();
        // multipart 请求体里的 %ZZ → REQBODY_PROCESSOR=MULTIPART → 不命中 920240
        byte[] mpBody = mp("B", field("a", "%ZZ"), file("f", "note.txt", "%ZZ"));
        assertThat(hasRule(e.evaluate(mpCtx(mpBody, "B")), 920240)).isFalse();
        // 非 URLENCODED（text/plain）→ 不命中 920240
        assertThat(hasRule(e.evaluate(WafRequestContext.forTest("POST", "/echo", null, "a=%ZZ",
                headers("text/plain"), "203.0.113.9")), 920240)).isFalse();
        // 默认配置（920240 已纳入且默认生效：REQBODY_PROCESSOR 不依赖 TX 门控）
        assertThat(hasRule(blocked, 920240)).isTrue();
    }

    // ================================================================== 解锁的 chain：932180

    @Test
    void rule932180RestrictedUploadFilename() throws Exception {
        WafEngine e = defaultEngine(5);
        // 文件名 .htaccess（restricted-upload.data）→ head FILES 命中 → 子规则 MATCHED_VARS 排除不成立 → 命中
        WafVerdict hit = e.evaluate(mpCtx(mp("B", file("file", ".htaccess", "x")), "B"));
        assertThat(hasRule(hit, 932180)).as("restricted filename via FILES: %s", hit.matches()).isTrue();
        assertThat(hit.blocked()).isTrue();
        assertThat(match(hit, 932180).matchedVar()).isEqualTo("FILES:file");

        // 良性文件名 → 不命中
        assertThat(hasRule(e.evaluate(mpCtx(mp("B", file("file", "note.txt", "hello")), "B")), 932180)).isFalse();
        // 子规则排除（MATCHED_VARS 否定分支）：`\.boto\B` 需后随单词字符（如 my.boto_notes.txt）→ 整条链不命中。
        // 裸 `.boto` 结尾是词边界，\B 不成立 → 仍命中（正则语义与 ModSecurity/PCRE 一致）。
        assertThat(hasRule(e.evaluate(mpCtx(mp("B", file("file", "my.boto_notes.txt", "x")), "B")), 932180))
                .as("my.boto_notes.txt matches \\.boto\\B → child negated regex fails → chain excluded").isFalse();
        assertThat(hasRule(e.evaluate(mpCtx(mp("B", file("file", ".boto", "x")), "B")), 932180))
                .as("bare .boto at end of string is a word boundary → \\B does not match → still flagged").isTrue();
        // 字段名是受限名但 filename 良性 → 932180 只看 FILES（文件名），不看 FILES_NAMES → 不命中
        assertThat(hasRule(e.evaluate(mpCtx(mp("B", file(".htaccess", "note.txt", "hello")), "B")), 932180)).isFalse();
        // 传统 X-Filename 头仍生效（无文件 part 也可命中）
        Map<String, List<String>> h = headers("application/x-www-form-urlencoded");
        h.put("X-Filename", List.of(".htaccess"));
        WafRequestContext hdr = WafRequestContext.forTest("POST", "/upload", null, "a=1", h, "203.0.113.9");
        assertThat(hasRule(e.evaluate(hdr), 932180)).isTrue();
    }

    // ================================================================== %{FILES*} 宏

    @Test
    void filesAndReqbodyProcessorMacros() {
        byte[] body = mp("B", file("up", "a.txt", "hello"), file("av", "b.png", "0123456789"));
        WafRequestContext ctx = mpCtx(body, "B");
        WafEvalState st = new WafEvalState();
        st.setRequestContext(ctx);
        assertThat(st.expand("%{FILES}|%{FILES_NAMES}|%{FILES_SIZES}|%{FILES_COMBINED_SIZE}|%{REQBODY_PROCESSOR}"))
                .isEqualTo("a.txt,b.png|up,av|5,10|15|MULTIPART");
        assertThat(st.expand("%{files_names}")).as("macro names are case-insensitive").isEqualTo("up,av");
        assertThat(st.expand("%{FILES_TMPNAMES}")).isEmpty();

        WafRequestContext form = WafRequestContext.forTest("POST", "/echo", null, "a=1",
                headers("application/x-www-form-urlencoded"), "203.0.113.9");
        WafEvalState st2 = new WafEvalState();
        st2.setRequestContext(form);
        assertThat(st2.expand("%{FILES}|%{FILES_COMBINED_SIZE}|%{REQBODY_PROCESSOR}")).isEqualTo("|0|URLENCODED");

        // 通过规则 setvar 使用宏（macros in setvar values）
        SecRuleParser.Result r = SecRuleParser.parse("files-macro.conf", """
                SecRule REQBODY_PROCESSOR "@streq MULTIPART" "id:990201,phase:2,pass,t:none,setvar:'tx.files_seen=%{FILES_NAMES}|%{FILES}|%{FILES_SIZES}|%{FILES_COMBINED_SIZE}'"
                SecRule TX:files_seen "@streq up,av|a.txt,b.png|5,10|15" "id:990202,phase:2,deny,t:none,msg:'files macro hit'"
                """, null);
        assertThat(r.skipped).isEmpty();
        WafRuleSet rs = new WafRuleSet("custom", "1", "test", "", "", "test", List.of("custom.conf"),
                r.rules, r.skipped, r.warnings, System.currentTimeMillis(), false);
        WafEngine custom = new WafEngine(rs, WafExclusions.empty(), 1, 5, 3000, 1024, -1L, 2);
        WafVerdict v = custom.evaluate(ctx);
        assertThat(hasRule(v, 990202)).as("macro value via setvar: %s", v.matches()).isTrue();
    }

    // ================================================================== 解锁后的计数

    @Test
    void unlockedChainsAreIncludedWithUpdatedCounts() throws Exception {
        WafRuleSet rs = WafRuleSetLoader.load(WafConfig.defaults(tempDir));
        // §18.12：+920400/920410/920240/932180 → included 534→538、skipped 17→13、chain 43→47
        // 第五轮（ctl 子集 + initcol）：+9 → included 538→547、skipped 13→4、chain 47→50
        assertThat(rs.includedCount()).isEqualTo(547);
        assertThat(rs.skippedCount()).isEqualTo(4);
        assertThat(rs.markerCount()).isEqualTo(23);
        assertThat(rs.includedCount() + rs.markerCount()).isEqualTo(570);
        for (int id : new int[] {920400, 920410, 920240, 932180}) {
            assertThat(rs.rules()).as("rule %d included", id).anyMatch(x -> x.id == id && !x.isMarker());
            assertThat(rs.skipped()).as("rule %d not skipped", id).noneMatch(s -> s.id().equals(String.valueOf(id)));
        }
        for (int id : new int[] {901181, 901320, 901340, 901350, 901360, 901370, 901450, 920480, 941010}) {
            assertThat(rs.rules()).as("ctl/initcol rule %d included (第五轮)", id)
                    .anyMatch(x -> x.id == id && !x.isMarker());
        }
        long chains = rs.rules().stream().filter(x -> !x.chainRules.isEmpty()).count();
        assertThat(chains).isEqualTo(50);
        // 剩余 skipped 仅 @detectSQLi/@detectXSS 4 条（按“不引 libinjection”设计保持 skipped）；无 skipped chain
        assertThat(rs.skipped()).extracting(SecRuleParser.Skipped::id)
                .containsExactlyInAnyOrder("941100", "941101", "942100", "942101");
        assertThat(rs.skipped()).noneMatch(s -> s.reason().startsWith("chain"));
    }
}
