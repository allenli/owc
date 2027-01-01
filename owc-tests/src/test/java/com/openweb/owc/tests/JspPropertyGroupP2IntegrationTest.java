package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.jsp.JspOptions;

/**
 * jsp-property-group 补全（2026-12-26）端到端测试：
 * <ul>
 *   <li>{@code page-encoding} 真正生效（组编码 / pageEncoding 指令优先 / contentType charset 优先 / 非法编码 500 /
 *       tag 文件自身 pageEncoding）；</li>
 *   <li>{@code trim-directive-whitespaces}（P1 旧 translator 与 taglib 模式；多行指令、注释、混合行、空白行）；</li>
 *   <li>{@code include-prelude} / {@code include-coda}（多个、声明顺序、多 group 合并、缺失/相对路径 → 500）；</li>
 *   <li>{@code is-xml}（{@code <jsp:root>} XML 语法页面：taglib 模式 + label 旧 translator；非法 XML → 500）。</li>
 * </ul>
 */
class JspPropertyGroupP2IntegrationTest {

    private static final String WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
              <jsp-config>
                <jsp-property-group>
                  <url-pattern>/enc/*</url-pattern>
                  <page-encoding>GBK</page-encoding>
                </jsp-property-group>
                <jsp-property-group>
                  <url-pattern>/latin/*</url-pattern>
                  <page-encoding>ISO-8859-1</page-encoding>
                </jsp-property-group>
                <jsp-property-group>
                  <url-pattern>/badenc/*</url-pattern>
                  <page-encoding>NO-SUCH-ENCODING-XYZ</page-encoding>
                </jsp-property-group>
                <jsp-property-group>
                  <url-pattern>/trim/*</url-pattern>
                  <trim-directive-whitespaces>true</trim-directive-whitespaces>
                </jsp-property-group>
                <jsp-property-group>
                  <url-pattern>/pre/*</url-pattern>
                  <include-prelude>/WEB-INF/frag/pre1.jspf</include-prelude>
                  <include-prelude>/WEB-INF/frag/pre2.jspf</include-prelude>
                  <include-coda>/WEB-INF/frag/coda1.jspf</include-coda>
                </jsp-property-group>
                <jsp-property-group>
                  <url-pattern>/prebad/*</url-pattern>
                  <include-prelude>/WEB-INF/frag/missing.jspf</include-prelude>
                </jsp-property-group>
                <jsp-property-group>
                  <url-pattern>/prebad2/*</url-pattern>
                  <include-coda>relative/coda.jspf</include-coda>
                </jsp-property-group>
                <jsp-property-group>
                  <url-pattern>/multi/*</url-pattern>
                  <include-prelude>/WEB-INF/frag/pre2.jspf</include-prelude>
                </jsp-property-group>
                <jsp-property-group>
                  <url-pattern>/multi/*</url-pattern>
                  <include-coda>/WEB-INF/frag/coda2.jspf</include-coda>
                  <include-prelude>/WEB-INF/frag/pre3.jspf</include-prelude>
                </jsp-property-group>
                <jsp-property-group>
                  <url-pattern>/xml/*</url-pattern>
                  <is-xml>true</is-xml>
                </jsp-property-group>
                <jsp-property-group>
                  <url-pattern>/merge/*</url-pattern>
                  <trim-directive-whitespaces>true</trim-directive-whitespaces>
                </jsp-property-group>
                <jsp-property-group>
                  <url-pattern>/merge/*</url-pattern>
                  <el-ignored>true</el-ignored>
                  <trim-directive-whitespaces>true</trim-directive-whitespaces>
                </jsp-property-group>
              </jsp-config>
            </web-app>
            """;

    private static final String XML_TLD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version>
              <short-name>xt</short-name>
              <uri>urn:test:xml</uri>
              <tag>
                <name>echo</name>
                <tag-class>owctest.tags.TestTags$EchoTag</tag-class>
                <body-content>empty</body-content>
                <attribute><name>value</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
              </tag>
            </taglib>
            """;

    private static final String GBK_TAG_TLD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version>
              <short-name>gbk</short-name>
              <uri>/gbktags</uri>
              <tag-file><name>gbk</name><path>/WEB-INF/tags/gbktag.tag</path></tag-file>
            </taglib>
            """;

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                server.destroy();
            }
        }
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] enc(String s, String charset) {
        return s.getBytes(Charset.forName(charset));
    }

    private void writeApp(String appName, Map<String, byte[]> files) throws IOException {
        Path app = tempDir.resolve("base").resolve("apps").resolve(appName);
        Files.createDirectories(app.resolve("WEB-INF"));
        // web.xml 由 deployer 统一写入；此处仅写业务文件（编码按调用方 byte[]）
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            if ("WEB-INF/web.xml".equals(e.getKey())) {
                continue;
            }
            Path f = app.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.write(f, e.getValue());
        }
        Files.writeString(app.resolve("WEB-INF/web.xml"), WEB_XML, StandardCharsets.UTF_8);
    }

    private void startServer(JspOptions jspOptions, String... appNames) throws Exception {
        Path baseDir = tempDir.resolve("base");
        Path apps = baseDir.resolve("apps");
        Files.createDirectories(apps);
        for (String appName : appNames) {
            Files.createDirectories(apps.resolve(appName));
        }
        server = OwcServerBuilder.create().baseDir(baseDir).port(0)
                .deploy(apps)
                .deployerConfig(DeployerConfig.builder().scanIntervalMs(100).jspOptions(jspOptions).build())
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private String text(HttpResponse<String> res) {
        assertThat(res.statusCode()).as("status for body: " + res.body()).isEqualTo(200);
        return res.body();
    }

    private void awaitDeployed(String path) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (get(path).statusCode() != 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("app not deployed in time: " + path);
    }

    private static JspOptions taglibOptions() {
        return JspOptions.builder().development(true).taglibEnabled(true).build();
    }

    // ------------------------------------------------------------------
    // A1: page-encoding
    // ------------------------------------------------------------------

    private static Map<String, byte[]> encodingFiles() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("enc/gbk.jsp", enc("中文:${1+1}", "GBK"));
        files.put("enc/override.jsp", utf8(
                "<%@ page pageEncoding=\"UTF-8\" contentType=\"text/plain;charset=UTF-8\" %>UTF8中文"));
        files.put("enc/ct.jsp", utf8(
                "<%@ page contentType=\"text/plain;charset=UTF-8\" %>CT中文"));
        files.put("latin/latin1.jsp", enc("<%@ page contentType=\"text/plain\" %>café:${1+1}", "ISO-8859-1"));
        files.put("badenc/page.jsp", utf8("never"));
        // tag 文件自身 pageEncoding（独立于页面的 property-group）
        files.put("WEB-INF/tags/gbktag.tag", enc(
                "<%@ tag body-content=\"empty\" pageEncoding=\"GBK\" %>GBK标签:${1+1}", "GBK"));
        files.put("WEB-INF/gbktags.tld", utf8(GBK_TAG_TLD));
        // 页面自身 UTF-8（放在 GBK 组之外，避免 page-encoding 冲突；tag 文件自身 pageEncoding=GBK 独立生效）
        files.put("tagpage.jsp", utf8(
                "<%@ page pageEncoding=\"UTF-8\" contentType=\"text/plain;charset=UTF-8\" %>"
                        + "<%@ taglib prefix=\"g\" uri=\"/gbktags\" %><g:gbk/>"));
        return files;
    }

    @Test
    void pageEncodingFromPropertyGroupDirectivesAndTagFiles() throws Exception {
        writeApp("encapp", encodingFiles());
        startServer(taglibOptions(), "encapp");
        awaitDeployed("/encapp/enc/gbk.jsp");

        // 组 page-encoding=GBK：页面字节按 GBK 解码；默认 contentType 为 UTF-8 → 中文正确输出
        assertThat(text(get("/encapp/enc/gbk.jsp"))).isEqualTo("中文:2");
        // pageEncoding 指令与 jsp-property-group 的 page-encoding 冲突 → 翻译期错误 500（TCK
        // configuration/encoding#jspConfigurationDifferentEncodingTest）；指令不得静默覆盖组编码。
        assertThat(get("/encapp/enc/override.jsp").statusCode()).isEqualTo(500);
        // contentType charset 亦优先于组编码
        assertThat(text(get("/encapp/enc/ct.jsp"))).isEqualTo("CT中文");
        // ISO-8859-1 组编码 + 无 charset 的 contentType：响应按 ISO-8859-1 输出
        HttpResponse<byte[]> latin = getBytes("/encapp/latin/latin1.jsp");
        assertThat(latin.statusCode()).isEqualTo(200);
        assertThat(new String(latin.body(), StandardCharsets.ISO_8859_1)).isEqualTo("café:2");
        // tag 文件自身 pageEncoding=GBK（tag 文件字节为 GBK）
        assertThat(text(get("/encapp/tagpage.jsp"))).isEqualTo("GBK标签:2");
        // 非法 page-encoding → 明确错误 → 500
        assertThat(get("/encapp/badenc/page.jsp").statusCode()).isEqualTo(500);
    }

    // ------------------------------------------------------------------
    // A2: trim-directive-whitespaces
    // ------------------------------------------------------------------

    private static Map<String, byte[]> trimFiles() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("trim/a.jsp", utf8("""
                A
                <%@ page contentType="text/plain;charset=UTF-8" %>
                B
                <% out.print("S"); %>
                C
                <%-- comment --%>
                D"""));
        files.put("trim/multi.jsp", utf8("""
                X
                <%@ page
                 contentType="text/plain;charset=UTF-8" %>
                Y"""));
        files.put("trim/mixed.jsp", utf8(
                "<%@ page contentType=\"text/plain;charset=UTF-8\" %>T\nZ"));
        files.put("trim/blank.jsp", utf8("A\n\nB"));
        files.put("plain/keep.jsp", utf8(
                "<%@ page contentType=\"text/plain;charset=UTF-8\" %>A\n<% out.print(\"S\"); %>\nB"));
        // 与 /merge/* 两个匹配 group：trim OR + el-ignored OR
        files.put("merge/m.jsp", utf8("""
                <%@ page contentType="text/plain;charset=UTF-8" %>
                <%@ page import="java.util.ArrayList" %>
                V=${1+1}
                <% out.print("M"); %>"""));
        return files;
    }

    @Test
    void trimDirectiveWhitespacesInTaglibTranslator() throws Exception {
        writeApp("trimapp", trimFiles());
        startServer(taglibOptions(), "trimapp");
        awaitDeployed("/trimapp/trim/a.jsp");

        // 指令/脚本/注释独占行被整行删除；元素仍执行；文本行保留
        assertThat(text(get("/trimapp/trim/a.jsp"))).isEqualTo("A\nB\nSC\nD");
        // 跨行指令：其占据的各行都被删除
        assertThat(text(get("/trimapp/trim/multi.jsp"))).isEqualTo("X\nY");
        // 指令与文本同一行：保留
        assertThat(text(get("/trimapp/trim/mixed.jsp"))).isEqualTo("T\nZ");
        // 纯空白行（不含 JSP 元素）保留
        assertThat(text(get("/trimapp/trim/blank.jsp"))).isEqualTo("A\n\nB");
        // 未匹配 trim 的页面：脚本行空白保留
        assertThat(text(get("/trimapp/plain/keep.jsp"))).isEqualTo("A\nS\nB");
        // 多个 group 合并：trim OR（第二个 group 也开）、el-ignored OR（${1+1} 字面量）
        assertThat(text(get("/trimapp/merge/m.jsp"))).isEqualTo("V=${1+1}\nM");
    }

    @Test
    void trimDirectiveWhitespacesInLegacyTranslator() throws Exception {
        writeApp("trimlegacy", trimFiles());
        startServer(JspOptions.builder().development(true).taglibEnabled(false).build(), "trimlegacy");
        awaitDeployed("/trimlegacy/trim/a.jsp");

        assertThat(text(get("/trimlegacy/trim/a.jsp"))).isEqualTo("A\nB\nSC\nD");
        assertThat(text(get("/trimlegacy/trim/multi.jsp"))).isEqualTo("X\nY");
        assertThat(text(get("/trimlegacy/trim/mixed.jsp"))).isEqualTo("T\nZ");
        assertThat(text(get("/trimlegacy/plain/keep.jsp"))).isEqualTo("A\nS\nB");
    }

    // ------------------------------------------------------------------
    // A3: include-prelude / include-coda
    // ------------------------------------------------------------------

    private static Map<String, byte[]> preludeFiles() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("WEB-INF/frag/pre1.jspf", utf8(
                "<%@ page import=\"java.util.ArrayList\" %>PRE1(${param.x}<% out.print(\":S\"); %>)|"));
        files.put("WEB-INF/frag/pre2.jspf", utf8("PRE2:${1+1}|"));
        files.put("WEB-INF/frag/pre3.jspf", utf8("PRE3|"));
        files.put("WEB-INF/frag/coda1.jspf", utf8("|CODA1(<%= 40 + 2 %>)"));
        files.put("WEB-INF/frag/coda2.jspf", utf8("|CODA2"));
        files.put("pre/page.jsp", utf8(
                "<%@ page contentType=\"text/plain;charset=UTF-8\" %>BODY:${param.x}"));
        files.put("multi/page.jsp", utf8("M:${1+1}"));
        files.put("prebad/page.jsp", utf8("X"));
        files.put("prebad2/page.jsp", utf8("X"));
        return files;
    }

    @Test
    void includePreludeAndCodaAreStaticallyIncludedInOrder() throws Exception {
        writeApp("preapp", preludeFiles());
        startServer(taglibOptions(), "preapp");
        awaitDeployed("/preapp/pre/page.jsp");

        // prelude（声明顺序）→ 页面 → coda；prelude 中 page import / scriptlet / EL 均生效
        assertThat(text(get("/preapp/pre/page.jsp?x=Q")))
                .isEqualTo("PRE1(Q:S)|PRE2:2|BODY:Q|CODA1(42)");
        // 多个匹配 group：prelude 按声明顺序累加（group1 的 pre2 → group2 的 pre3），coda 累积
        assertThat(text(get("/preapp/multi/page.jsp"))).isEqualTo("PRE2:2|PRE3|M:2|CODA2");
        // 缺失 prelude → 500
        assertThat(get("/preapp/prebad/page.jsp").statusCode()).isEqualTo(500);
        // 非上下文绝对路径的 coda → 500
        assertThat(get("/preapp/prebad2/page.jsp").statusCode()).isEqualTo(500);
    }

    @Test
    void includePreludeAndCodaWorkInLegacyTranslator() throws Exception {
        writeApp("prelegacy", preludeFiles());
        startServer(JspOptions.builder().development(true).taglibEnabled(false).build(), "prelegacy");
        awaitDeployed("/prelegacy/pre/page.jsp");

        assertThat(text(get("/prelegacy/pre/page.jsp?x=Q")))
                .isEqualTo("PRE1(Q:S)|PRE2:2|BODY:Q|CODA1(42)");
        assertThat(text(get("/prelegacy/multi/page.jsp"))).isEqualTo("PRE2:2|PRE3|M:2|CODA2");
    }

    // ------------------------------------------------------------------
    // A4: is-xml
    // ------------------------------------------------------------------

    private static final String XML_PAGE = """
            <?xml version="1.0" encoding="UTF-8"?>
            <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" xmlns:x="urn:test:xml" version="3.1">
              <jsp:directive.page contentType="text/plain;charset=UTF-8"/>
              <jsp:text>X:${1+1}:</jsp:text>
              <x:echo value="${param.x}"/>
              <jsp:element name="b"><jsp:text>bold</jsp:text></jsp:element>
              <jsp:scriptlet>out.print("S");</jsp:scriptlet>
            </jsp:root>
            """;

    private static Map<String, byte[]> xmlFiles() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("WEB-INF/xmltags.tld", utf8(XML_TLD));
        files.put("fragx.jsp", utf8("FRAGX:${param.y}"));
        files.put("xml/page.jsp", utf8(XML_PAGE));
        files.put("xml/actions.jsp", utf8("""
                <?xml version="1.0" encoding="UTF-8"?>
                <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" version="3.1">
                  <jsp:directive.page contentType="text/plain;charset=UTF-8"/>
                  <jsp:element name="i"><jsp:attribute name="data-v">${param.x}</jsp:attribute><jsp:text>v</jsp:text></jsp:element>
                  <jsp:include page="/fragx.jsp"><jsp:param name="y" value="XML"/></jsp:include>
                </jsp:root>
                """));
        files.put("xml/cond.jsp", utf8("""
                <?xml version="1.0" encoding="UTF-8"?>
                <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" xmlns:x="urn:test:xml" version="3.1">
                  <jsp:directive.page contentType="text/plain;charset=UTF-8"/>
                  <x:echo value="${param.x == 'Q' ? 'yes' : 'no'}"/>
                </jsp:root>
                """));
        files.put("xml/notxml.jsp", utf8("this is not xml <"));
        files.put("xml/simple.jsp", utf8("""
                <?xml version="1.0" encoding="UTF-8"?>
                <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" version="3.1">
                  <jsp:directive.page contentType="text/plain;charset=UTF-8"/>
                  <jsp:text>LEGACY:${1+1}</jsp:text>
                  <jsp:expression>20 + 22</jsp:expression>
                </jsp:root>
                """));
        return files;
    }

    @Test
    void isXmlPagesUseJspRootXmlSyntax() throws Exception {
        writeApp("xmlapp", xmlFiles());
        startServer(taglibOptions(), "xmlapp");
        awaitDeployed("/xmlapp/xml/page.jsp");

        assertThat(text(get("/xmlapp/xml/page.jsp?x=Q"))).isEqualTo("X:2:Q<b>bold</b>S");
        // XML 语法下的标准动作 + 嵌套 jsp:param + jsp:element/jsp:attribute
        assertThat(text(get("/xmlapp/xml/actions.jsp?x=Q"))).isEqualTo("<i data-v=\"Q\">v</i>FRAGX:XML");
        // XML 属性中的 EL（含比较/三元）；XML 实体在解析后原样进入标准语法
        assertThat(text(get("/xmlapp/xml/cond.jsp?x=Q"))).isEqualTo("yes");
        // 非法 XML → 500
        assertThat(get("/xmlapp/xml/notxml.jsp").statusCode()).isEqualTo(500);
    }

    @Test
    void isXmlPagesWorkInLegacyTranslator() throws Exception {
        writeApp("xmllegacy", xmlFiles());
        startServer(JspOptions.builder().development(true).taglibEnabled(false).build(), "xmllegacy");
        awaitDeployed("/xmllegacy/xml/simple.jsp");

        assertThat(text(get("/xmllegacy/xml/simple.jsp"))).isEqualTo("LEGACY:242");
        assertThat(get("/xmllegacy/xml/notxml.jsp").statusCode()).isEqualTo(500);
    }
}
