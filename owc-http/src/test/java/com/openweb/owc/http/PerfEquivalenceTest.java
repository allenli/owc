package com.openweb.owc.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

/**
 * 2026-12-26 性能优化（Tier 1）的**新旧行为等价性测试**。
 *
 * <p>oracle 为 git 优化前实现的逐字拷贝：{@link LegacyNormalizePath}、{@link LegacyHttp11ResponseWriter}。
 * 目的：证明快路径/重写不改变任何可观察行为（返回值、异常、状态码、字节输出）。</p>
 */
class PerfEquivalenceTest {

    // ------------------------------------------------------------------
    // normalizePath：快路径 vs 旧实现
    // ------------------------------------------------------------------

    @Test
    void normalizePathFastPathMatchesLegacyForCorpus() {
        List<String> corpus = new ArrayList<>(List.of(
                "/", "/a", "/bench/hello", "/a/", "/a/b/c", "/a-b_c.d", "/a.b/c", "/a%20b", "/a%41b",
                "//a", "///a//b/", "/a//b", "/a/./b", "/a/../b", "/a/b/..", "/a/b/.", "/..", "/.", "/a/../..",
                "/%2e%2e/x", "/%2F", "/%2f", "/a%5Cb", "/%00", "/%zz", "/%2", "/a b", "/a\tb", "/a\\b",
                "/中文", "/%E4%B8%AD%E6%96%87", "/%E4%B8", "/%FF", "/%C3%28", "/a/../", "/a/.../b", "/.hidden/x",
                "/a;param", "/a:b", "/a@b", "/~user", "/a?b", "/x/%2e/y", "/a/%2E%2E/b",
                // 非法输入：必须与旧实现同样拒绝（同状态码 + 同消息）
                "", "a", "a/b", "/%00", "/%zz", "/%2", "/a%5Cb", "/%E4%B8", "/%FF", "/%C3%28",
                "/a\u0000b", "/a\u007Fb"));
        for (String in : corpus) {
            String actual = outcome(in, false);
            String expected = outcome(in, true);
            assertThat(actual).as("normalizePath(%s)", escape(in)).isEqualTo(expected);
        }
    }

    @Test
    void normalizePathSimpleAsciiFastPathReturnsInputUnchanged() throws HttpProtocolException {
        // 快路径的条件：纯可打印 ASCII、无 '%'、无 '\\'、无 '.'、无 "//" → 旧实现必然原样返回。
        for (String in : List.of("/", "/a", "/bench/hello", "/a/b/c", "/a-b_c", "/~user", "/a;param", "/a:b", "/a@b")) {
            assertThat(Http11RequestParser.normalizePath(in)).as("input=%s", in).isSameAs(in);
        }
        // 任一快路径条件不满足 → 仍走旧严格路径，结果与旧实现一致（非原串）
        assertThat(Http11RequestParser.normalizePath("//a")).isEqualTo("/a");
        assertThat(Http11RequestParser.normalizePath("/a/./b")).isEqualTo("/a/b");
        assertThat(Http11RequestParser.normalizePath("/a/../b")).isEqualTo("/b");
        assertThat(Http11RequestParser.normalizePath("/a%20b")).isEqualTo("/a b");
    }

    private static String outcome(String in, boolean legacy) {
        try {
            String r = legacy ? LegacyNormalizePath.normalizePath(in) : Http11RequestParser.normalizePath(in);
            return "OK:" + r;
        } catch (HttpProtocolException e) {
            return "EX:" + e.status().code() + ":" + e.getMessage();
        }
    }

    /**
     * 抹去 Date 行再比较：{@link HttpDate} 按秒缓存，新旧两次调用若恰好跨秒，Date 行会不同——
     * 测试避免跨秒偶发失败（2026-12-26 审查 M4）；Date 格式/存在性由 {@code Http11ResponseWriterTest} 覆盖。
     */
    private static String stripDate(byte[] bytes) {
        return new String(bytes, StandardCharsets.ISO_8859_1).replaceAll("Date: [^\\r\\n]*\\r\\n", "Date: <normalized>\\r\\n");
    }

    private static String escape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c >= 0x7F) {
                sb.append(String.format("\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Http11ResponseWriter：重写 vs 旧实现（逐字节一致）
    // ------------------------------------------------------------------

    @Test
    void responseWriterMatchesLegacyForMatrix() {
        for (HttpVersion v : new HttpVersion[] {HttpVersion.HTTP_1_0, HttpVersion.HTTP_1_1}) {
            for (boolean keepAlive : new boolean[] {true, false}) {
                for (String server : new String[] {"OWC", "", null}) {
                    for (boolean head : new boolean[] {false, true}) {
                        for (boolean chunked : new boolean[] {false, true}) {
                            for (Supplier<HttpResponseMessage> c : responseCases()) {
                                HttpResponseMessage m = c.get();
                                byte[] actual = Http11ResponseWriter.serialize(m, v, keepAlive, server, head, chunked);
                                byte[] expected = LegacyHttp11ResponseWriter.serialize(m, v, keepAlive, server, head, chunked);
                                assertThat(stripDate(actual)).as("v=%s ka=%s server=%s head=%s chunked=%s body=%s",
                                        v, keepAlive, server, head, chunked, m.statusCode()).isEqualTo(stripDate(expected));
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    void serializeFileHeadersMatchesLegacy() {
        for (HttpVersion v : new HttpVersion[] {HttpVersion.HTTP_1_0, HttpVersion.HTTP_1_1}) {
            for (boolean keepAlive : new boolean[] {true, false}) {
                for (String server : new String[] {"OWC", "", null}) {
                    for (Supplier<HttpResponseMessage> c : responseCases()) {
                        HttpResponseMessage m = c.get();
                        byte[] actual = Http11ResponseWriter.serializeFileHeaders(m, v, keepAlive, server);
                        byte[] expected = LegacyHttp11ResponseWriter.serializeFileHeaders(m, v, keepAlive, server);
                        assertThat(stripDate(actual)).as("file headers v=%s ka=%s server=%s body=%s", v, keepAlive, server, m.statusCode())
                                .isEqualTo(stripDate(expected));
                    }
                }
            }
        }
    }

    @Test
    void invalidHeadersThrowSameExceptionAsLegacy() {
        for (String badValue : List.of("a\rb", "a\nb", "a\u0000b", "\n")) {
            HttpResponseMessage m = new HttpResponseMessage();
            m.headers().set("X-Bad", "ok");
            m.headers().add("X-Bad", badValue); // 第二个值非法（保留第一个合法值：旧/新都应在第二个值处抛）
            String a = writerException(m, true);
            String b = writerException(m, false);
            assertThat(a).as("bad value %s", escape(badValue)).isEqualTo(b);
            assertThat(a).contains("Illegal character in response header [X-Bad]");
        }
        for (String badName : List.of("Bad Name", "Bad:Name", "Bad\u00e9Name", "Bad\u007fName")) {
            HttpResponseMessage m = new HttpResponseMessage();
            m.headers().set(badName, "v");
            String a = writerException(m, true);
            String b = writerException(m, false);
            assertThat(a).as("bad name %s", escape(badName)).isEqualTo(b);
            assertThat(a).contains("Illegal response header name");
        }
    }

    @Test
    void nullValueHeaderValidationIsStrictForNewWriterAndLegacyBehaviorRecorded() {
        // N7（2026-12-26 严格化）：旧实现 value==null 时提前 return（不校验 name）→ 新实现仍校验 name。
        // 合法 name + null 值：新旧输出一致（逐值 append "null"）。
        HttpResponseMessage ok = msg(200, "OK");
        ok.headers().add("X-Ok", null);
        ok.headers().add("X-Ok", "1");
        ok.body("x".getBytes(StandardCharsets.ISO_8859_1));
        byte[] actual = Http11ResponseWriter.serialize(ok, HttpVersion.HTTP_1_1, true, "OWC");
        byte[] expected = LegacyHttp11ResponseWriter.serialize(ok, HttpVersion.HTTP_1_1, true, "OWC");
        assertThat(stripDate(actual)).isEqualTo(stripDate(expected));
        assertThat(new String(actual, StandardCharsets.ISO_8859_1)).contains("X-Ok: null\r\n");

        // 全 null 多值头 + 合法 name：两实现输出一致
        HttpResponseMessage m5 = msg(200, "OK");
        m5.headers().add("X-Null-All", null);
        m5.headers().add("X-Null-All", null);
        assertThat(stripDate(Http11ResponseWriter.serialize(m5, HttpVersion.HTTP_1_1, true, "OWC")))
                .isEqualTo(stripDate(LegacyHttp11ResponseWriter.serialize(m5, HttpVersion.HTTP_1_1, true, "OWC")));

        // 非法 name + null 值：旧 oracle 不抛（写 "Bad Name: null" —— 旧漏洞，记录在案）；新实现严格校验 name → 抛 IAE
        HttpResponseMessage bad = msg(200, "OK");
        bad.headers().add("Bad Name", null);
        bad.headers().add("X-Ok", "1");
        String legacyOut = new String(LegacyHttp11ResponseWriter.serialize(bad, HttpVersion.HTTP_1_1, true, "OWC"),
                StandardCharsets.ISO_8859_1);
        assertThat(legacyOut).as("旧 oracle 行为记录：value==null 时跳过 name 校验").contains("Bad Name: null\r\n");
        assertThat(writerException(bad, false)).contains("Illegal response header name [Bad Name]");

        // 非法 name + [null, "v"]：旧/新都抛同消息
        HttpResponseMessage m2 = msg(200, "OK");
        m2.headers().add("Bad Name", null);
        m2.headers().add("Bad Name", "v");
        assertThat(writerException(m2, false)).isEqualTo(writerException(m2, true))
                .contains("Illegal response header name [Bad Name]");

        // serializeFileHeaders：同样——合法 name + null 值一致；非法 name + null 值旧不抛 / 新抛
        HttpResponseMessage fok = msg(200, "OK");
        fok.headers().add("X-Ok", null);
        assertThat(stripDate(Http11ResponseWriter.serializeFileHeaders(fok, HttpVersion.HTTP_1_1, true, "OWC")))
                .isEqualTo(stripDate(LegacyHttp11ResponseWriter.serializeFileHeaders(fok, HttpVersion.HTTP_1_1, true, "OWC")));
        HttpResponseMessage m3 = msg(200, "OK");
        m3.headers().add("Bad Name", null);
        assertThat(fileHeadersException(m3, false)).contains("Illegal response header name [Bad Name]");
        assertThat(fileHeadersException(m3, true)).isEqualTo("NO_EXCEPTION");
        HttpResponseMessage m4 = msg(200, "OK");
        m4.headers().add("Bad Name", null);
        m4.headers().add("Bad Name", "v");
        assertThat(fileHeadersException(m4, false)).isEqualTo(fileHeadersException(m4, true))
                .contains("Illegal response header name [Bad Name]");
    }

    @Test
    void rejectsEmptyHeaderNameAndInjectedReasonOrServer() {
        // 空 name：旧实现 char 循环不执行 → 被接受；N7 严格化拒绝
        HttpResponseMessage empty = msg(200, "OK");
        empty.headers().add("", "v");
        assertThat(writerException(empty, false)).contains("Illegal response header name []");

        // reason-phrase 注入（CR/LF/NUL）→ IAE（serialize + serializeFileHeaders）；正常自定义 reason 可用
        for (String badReason : List.of("OK\r\nX-Injected: 1", "OK\nX: y", "OK\0x")) {
            HttpResponseMessage r = msg(200, "OK");
            r.status(200, badReason);
            assertThat(writerException(r, false)).as("reason %s", escape(badReason))
                    .contains("Illegal character in response reason phrase");
            assertThat(fileHeadersException(r, false)).contains("Illegal character in response reason phrase");
        }
        HttpResponseMessage okReason = msg(200, "OK");
        okReason.status(200, "All Good");
        assertThat(writerException(okReason, false)).isEqualTo("NO_EXCEPTION");
        assertThat(new String(Http11ResponseWriter.serialize(okReason, HttpVersion.HTTP_1_1, true, "OWC"),
                StandardCharsets.ISO_8859_1)).startsWith("HTTP/1.1 200 All Good\r\n");

        // Server 头注入（来自配置的 serverHeader）→ IAE；正常值 / 空值行为保持
        for (String badServer : List.of("OWC\r\nX: y", "OWC\nX: y", "OWC\0x")) {
            HttpResponseMessage sm = msg(200, "OK");
            assertThat(serverException(sm, badServer, false)).as("server %s", escape(badServer))
                    .contains("Illegal character in Server header");
            assertThat(serverException(sm, badServer, true)).contains("Illegal character in Server header");
        }
        HttpResponseMessage m = msg(200, "OK");
        assertThat(new String(Http11ResponseWriter.serialize(m, HttpVersion.HTTP_1_1, true, "OWC/0.8.4"),
                StandardCharsets.ISO_8859_1)).contains("Server: OWC/0.8.4\r\n");

        // 双非法组合「非法 name + [null, 非法 value]」：旧实现跳过 null 值的 name 校验 → 先报 value 异常；
        // 新实现先校验首值（null）的 name → 报 name 异常。两者均拒绝，仅异常消息不同（记录在案）。
        HttpResponseMessage both = msg(200, "OK");
        both.headers().add("Bad Name", null);
        both.headers().add("Bad Name", "bad\nvalue");
        assertThat(writerException(both, false)).contains("Illegal response header name [Bad Name]");
        assertThat(writerException(both, true)).contains("Illegal character in response header [Bad Name]");
        assertThat(new String(Http11ResponseWriter.serialize(m, HttpVersion.HTTP_1_1, true, ""),
                StandardCharsets.ISO_8859_1)).doesNotContain("Server:");
    }

    @Test
    void rejectsOtherControlCharactersInHeaderValueReasonAndServer() {
        // N7 残留面（2026-12-26 第二轮）：除 CR/LF/NUL 外的控制字符（0x00–0x08 / 0x0B–0x1F / 0x7F）也拒绝；
        // HTAB(0x09) / SP / VCHAR / obs-text 合法。旧 legacy oracle 仅拒 CR/LF/NUL（记录旧行为）。
        for (String bad : List.of("a\u0001b", "a\u0007b", "a\u001fb", "a\u007fb", "a\u000bb", "a\u000cb")) {
            HttpResponseMessage m = msg(200, "OK");
            m.headers().set("X-Ctl", bad);
            assertThat(writerException(m, false)).as("ctl value %s", escape(bad))
                    .contains("Illegal character in response header [X-Ctl]");
            assertThat(writerException(m, true)).as("legacy allows ctl %s", escape(bad)).isEqualTo("NO_EXCEPTION");
            assertThat(fileHeadersException(m, false)).contains("Illegal character in response header [X-Ctl]");
        }
        // 允许 HTAB 与 obs-text/Latin-1（与旧 oracle 输出一致）
        HttpResponseMessage ok = msg(200, "OK");
        ok.headers().set("X-Allowed", "a\tb\u00e9");
        assertThat(writerException(ok, false)).isEqualTo("NO_EXCEPTION");
        assertThat(stripDate(Http11ResponseWriter.serialize(ok, HttpVersion.HTTP_1_1, true, "OWC")))
                .isEqualTo(stripDate(LegacyHttp11ResponseWriter.serialize(ok, HttpVersion.HTTP_1_1, true, "OWC")));

        // reason-phrase 其它 CTL → IAE；HTAB 允许
        for (String badReason : List.of("OK\u0001", "OK\u007f", "OK\u000b")) {
            HttpResponseMessage r = msg(200, "OK");
            r.status(200, badReason);
            assertThat(writerException(r, false)).as("reason ctl %s", escape(badReason))
                    .contains("Illegal character in response reason phrase");
            assertThat(fileHeadersException(r, false)).contains("Illegal character in response reason phrase");
        }
        HttpResponseMessage tabReason = msg(200, "OK");
        tabReason.status(200, "All\tGood");
        assertThat(writerException(tabReason, false)).isEqualTo("NO_EXCEPTION");

        // Server 头其它 CTL → IAE
        for (String badServer : List.of("OWC\u0001", "OWC\u007f", "OWC\u001f")) {
            HttpResponseMessage m = msg(200, "OK");
            assertThat(serverException(m, badServer, false)).as("server ctl %s", escape(badServer))
                    .contains("Illegal character in Server header");
            assertThat(serverException(m, badServer, true)).contains("Illegal character in Server header");
        }
    }

    private static String serverException(HttpResponseMessage m, String serverHeader, boolean fileHeaders) {
        try {
            if (fileHeaders) {
                Http11ResponseWriter.serializeFileHeaders(m, HttpVersion.HTTP_1_1, true, serverHeader);
            } else {
                Http11ResponseWriter.serialize(m, HttpVersion.HTTP_1_1, true, serverHeader, false, false);
            }
            return "NO_EXCEPTION";
        } catch (IllegalArgumentException e) {
            return e.getClass().getName() + ":" + e.getMessage();
        }
    }

    private static String fileHeadersException(HttpResponseMessage m, boolean legacy) {
        try {
            if (legacy) {
                LegacyHttp11ResponseWriter.serializeFileHeaders(m, HttpVersion.HTTP_1_1, true, "OWC");
            } else {
                Http11ResponseWriter.serializeFileHeaders(m, HttpVersion.HTTP_1_1, true, "OWC");
            }
            return "NO_EXCEPTION";
        } catch (IllegalArgumentException e) {
            return e.getClass().getName() + ":" + e.getMessage();
        }
    }

    private static String writerException(HttpResponseMessage m, boolean legacy) {
        try {
            if (legacy) {
                LegacyHttp11ResponseWriter.serialize(m, HttpVersion.HTTP_1_1, true, "OWC");
            } else {
                Http11ResponseWriter.serialize(m, HttpVersion.HTTP_1_1, true, "OWC");
            }
            return "NO_EXCEPTION";
        } catch (IllegalArgumentException e) {
            return e.getClass().getName() + ":" + e.getMessage();
        }
    }

    private static List<Supplier<HttpResponseMessage>> responseCases() {
        List<Supplier<HttpResponseMessage>> cases = new ArrayList<>();

        // 基本 200 + 单头
        cases.add(() -> {
            HttpResponseMessage m = msg(200, "OK");
            m.headers().set("Content-Type", "text/plain; charset=utf-8");
            m.body("hello".getBytes(StandardCharsets.ISO_8859_1));
            return m;
        });
        // 多值头 + 多自定义头 + Set-Cookie 多行
        cases.add(() -> {
            HttpResponseMessage m = msg(200, "OK");
            m.headers().set("Content-Type", "text/plain");
            m.headers().add("X-Test", "a");
            m.headers().add("X-Test", "b");
            m.headers().add("Set-Cookie", "a=1; Path=/");
            m.headers().add("Set-Cookie", "b=2; HttpOnly");
            m.headers().add("X-Mixed-Case", "Value");
            m.headers().add("x-another", "v");
            m.body("x".getBytes(StandardCharsets.ISO_8859_1));
            return m;
        });
        // 受统一管理的头（应被忽略/覆盖；不得重复输出）——含声称的 Content-Length
        cases.add(() -> {
            HttpResponseMessage m = msg(200, "OK");
            m.headers().set("Content-Length", "999");
            m.headers().set("Connection", "keep-alive");
            m.headers().set("Date", "Thu, 01 Jan 1970 00:00:00 GMT");
            m.headers().set("Server", "FakeServer");
            m.headers().set("Transfer-Encoding", "chunked");
            m.headers().set("X-Real", "1");
            m.body("abc".getBytes(StandardCharsets.ISO_8859_1));
            return m;
        });
        // 空 body
        cases.add(() -> {
            HttpResponseMessage m = msg(200, "OK");
            m.headers().set("Content-Type", "text/plain");
            m.body(new byte[0]);
            return m;
        });
        // 204 / 304 / 100（无体状态）
        cases.add(() -> {
            HttpResponseMessage m = msg(204, "No Content");
            m.body("ignored".getBytes(StandardCharsets.ISO_8859_1));
            return m;
        });
        cases.add(() -> {
            HttpResponseMessage m = msg(304, "Not Modified");
            m.headers().set("ETag", "\"abc\"");
            return m;
        });
        cases.add(() -> {
            HttpResponseMessage m = msg(100, "Continue");
            return m;
        });
        // HEAD 场景：响应头的 Content-Length 应被采用（而非 body 长度）
        cases.add(() -> {
            HttpResponseMessage m = msg(200, "OK");
            m.headers().set("Content-Length", "42");
            m.headers().set("Content-Type", "text/plain");
            m.body("hello".getBytes(StandardCharsets.ISO_8859_1));
            return m;
        });
        // 非 Latin-1 字符 / null value（其它 CTL 已于 2026-12-26 第二轮严格化 → 见 rejectsOtherControlCharacters 测试，不在等价矩阵）
        cases.add(() -> {
            HttpResponseMessage m = msg(200, "OK");
            m.headers().set("X-Latin1", "caf\u00e9");
            m.headers().set("X-CJK", "中文");
            m.headers().add("X-Null", null);
            m.headers().set("Content-Type", "text/plain");
            m.body("ok".getBytes(StandardCharsets.ISO_8859_1));
            return m;
        });
        // errorResponse 产物
        cases.add(() -> Http11ResponseWriter.errorResponse(HttpStatus.NOT_FOUND));
        cases.add(() -> Http11ResponseWriter.errorResponse(HttpStatus.INTERNAL_SERVER_ERROR));
        // 文件体（serialize 委托 serializeFileHeaders；serializeFileHeaders 直接比较）
        cases.add(() -> {
            HttpResponseMessage m = msg(200, "OK");
            m.headers().set("Content-Type", "application/octet-stream");
            m.headers().set("Accept-Ranges", "bytes");
            m.fileBody(Path.of("/tmp/owc-equiv-nonexistent.bin"), 7, 12345);
            return m;
        });
        return cases;
    }

    private static HttpResponseMessage msg(int code, String reason) {
        HttpResponseMessage m = new HttpResponseMessage();
        m.status(code, reason);
        return m;
    }

    // ------------------------------------------------------------------
    // 查找表等价性（HttpMethod / HttpVersion / HttpStatus）
    // ------------------------------------------------------------------

    @Test
    void lookupTablesMatchLegacyLinearScan() {
        // HttpMethod：所有枚举名（区分大小写）+ 小写/未知/null
        for (HttpMethod m : HttpMethod.values()) {
            assertThat(HttpMethod.fromName(m.name())).isSameAs(m);
        }
        for (String s : List.of("get", "Get", "FOO", "", "HEAD ", "CONNECTS")) {
            assertThat(HttpMethod.fromName(s)).isNull();
        }
        assertThat(HttpMethod.fromName(null)).isNull();

        // HttpVersion：与旧实现（遍历 values()，跳过 HTTP_2，text 精确相等）逐项对比
        for (String t : List.of("HTTP/1.0", "HTTP/1.1", "HTTP/2.0", "HTTP/2", "http/1.1", "", "HTTP/1.2", "HTTP/1.1 ")) {
            HttpVersion expected = legacyVersion(t);
            assertThat(HttpVersion.fromText(t)).as("fromText(%s)", escape(t)).isSameAs(expected);
        }
        assertThat(HttpVersion.fromText(null)).isNull();

        // HttpStatus：与旧实现（线性扫描）逐项对比（含未知/越界/负数）
        for (int code : new int[] {-1, 0, 99, 100, 101, 200, 204, 206, 301, 304, 400, 404, 413, 418, 426,
                429, 431, 500, 503, 505, 599, 600, 999, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            HttpStatus expected = legacyStatus(code);
            assertThat(HttpStatus.fromCode(code)).as("fromCode(%d)", code).isSameAs(expected);
        }
        // 枚举自身 code 都能找回同一实例
        for (HttpStatus st : HttpStatus.values()) {
            assertThat(HttpStatus.fromCode(st.code())).isSameAs(st);
        }
    }

    private static HttpVersion legacyVersion(String token) {
        for (HttpVersion v : HttpVersion.values()) {
            if (v != HttpVersion.HTTP_2 && v.text().equals(token)) {
                return v;
            }
        }
        return null;
    }

    private static HttpStatus legacyStatus(int code) {
        for (HttpStatus s : HttpStatus.values()) {
            if (s.code() == code) {
                return s;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // HttpHeaders 快路径 normalize 与旧 toLowerCase(Locale.ROOT) 方言等价
    // ------------------------------------------------------------------

    @Test
    void headerFastNormalizeMatchesLegacy() {
        for (String name : List.of("Host", "host", "Content-Type", "CONTENT-TYPE", "X-Custom-Header",
                "x-custom-header", "X-\u00c4-Name", "\u00c4", "\u00e4", "Empty", "", "A1-b2", "user-agent")) {
            String key = name.toLowerCase(Locale.ROOT);
            HttpHeaders h = new HttpHeaders();
            h.add(name, "v1");
            assertThat(h.get(key)).as("get(key) name=%s", escape(name)).isEqualTo("v1");
            assertThat(h.get(name)).isEqualTo("v1");
            assertThat(h.contains(key)).isTrue();
            assertThat(h.contains(name)).isTrue();
            assertThat(h.values(key)).containsExactly("v1");
            assertThat(h.values(name)).containsExactly("v1");
            assertThat(h.names()).containsExactly(name);
            // 同一头不同大小写 → 合并到同一 Entry（保留首次原文）
            h.add(key.toUpperCase(Locale.ROOT), "v2");
            assertThat(h.names()).containsExactly(name);
            assertThat(h.values(key)).containsExactly("v1", "v2");
            assertThat(h.size()).isEqualTo(1);
        }
    }

    @Test
    void headerViewsAndEntryTraversalSemanticsUnchanged() {
        HttpHeaders h = new HttpHeaders();
        h.set("Content-Type", "text/plain");
        h.add("X-Test", "a");
        h.add("X-Test", "b");

        List<String> names = new ArrayList<>();
        for (HttpHeaders.Entry e : h.entries()) {
            names.add(e.name);
            assertThat(e.key).isEqualTo(e.name.toLowerCase(Locale.ROOT));
        }
        assertThat(names).isEqualTo(h.names());

        List<String> view = h.values("x-test");
        assertThatThrownBy(() -> view.add("x")).isInstanceOf(UnsupportedOperationException.class);
        // 旧实现返回的 unmodifiableList 包装的是同一底层 list：set/add 后旧视图也能看到变化
        h.set("X-Test", "c");
        assertThat(view).containsExactly("c");
        h.add("X-Test", "d");
        assertThat(view).containsExactly("c", "d");

        assertThat(h.get("missing")).isNull();
        assertThat(h.values("missing")).isEmpty();
        assertThat(h.contains("missing")).isFalse();
        h.remove("content-type");
        assertThat(h.contains("Content-Type")).isFalse();
        h.clear();
        assertThat(h.size()).isZero();
        assertThat(h.names()).isEmpty();
    }

    @Test
    void forEachHeaderMatchesNamesPlusValuesAndPreservesFirstCasing() {
        HttpHeaders h = new HttpHeaders();
        h.add("Host", "a");
        h.add("X-Test", "1");
        h.add("x-test", "2");
        h.set("Content-Type", "text/plain");
        List<String> viaForEach = new ArrayList<>();
        h.forEachHeader((n, v) -> viaForEach.add(n + "=" + v));
        List<String> viaNames = new ArrayList<>();
        for (String n : h.names()) {
            for (String v : h.values(n)) {
                viaNames.add(n + "=" + v);
            }
        }
        assertThat(viaForEach).isEqualTo(viaNames);
        assertThat(viaForEach).containsExactly("Host=a", "X-Test=1", "X-Test=2", "Content-Type=text/plain");
    }
}
