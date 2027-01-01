package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.jsp.JspOptions;
import com.openweb.owc.jsp.JspPropertyGroup;
import com.openweb.owc.jsp.JspServlet;

import owctest.tags.P2ExtraTags;

/**
 * JSP P2 第二批（2026-12-26）端到端测试：
 * <ul>
 *   <li>{@code <jsp:include>/<jsp:forward>} 的 {@code <jsp:attribute name="page">} 形式；</li>
 *   <li>经典 Tag body 内的 {@code <jsp:doBody>}（tag 文件调用经典 BodyTag）与经典 Tag 体内 {@code <jsp:invoke>}；</li>
 *   <li>tag 文件 {@code @attribute} deferredValue/deferredMethod；</li>
 *   <li>递归 tag 文件（自递归/互递归 + maxTagDepth 运行期保护）；</li>
 *   <li>TLD {@code <variable>} 与 tag 文件 {@code <%@ variable %>}（AT_BEGIN/NESTED/AT_END、name-from-attribute、
 *       declare、variable-class）；</li>
 *   <li>jar 内 {@code /META-INF/tags} 的 tag 文件；</li>
 *   <li>TagExtraInfo（validate/getVariableInfo）与 TagLibraryValidator（仅 XML 语法页面）；</li>
 *   <li>{@code .tagx} / {@code <jsp:root>} XML 语法 tag 文件（TLD tag-file 与 tagdir）。</li>
 * </ul>
 */
class JspP2Batch2IntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private Path webappRoot;
    private Path workDir;

    private static final String EXTRA_TLD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version>
              <short-name>extra</short-name>
              <uri>/extra</uri>
              <tag>
                <name>repeat</name>
                <tag-class>owctest.tags.TestTags$RepeatTag</tag-class>
                <body-content>scriptless</body-content>
                <attribute><name>count</name><required>true</required><rtexprvalue>true</rtexprvalue><type>int</type></attribute>
              </tag>
              <tag>
                <name>cfragbody</name>
                <tag-class>owctest.tags.P2ExtraTags$ClassicBodyFragTag</tag-class>
                <body-content>scriptless</body-content>
                <attribute><name>frag</name><required>false</required><rtexprvalue>true</rtexprvalue><fragment>true</fragment></attribute>
              </tag>
              <tag>
                <name>setvar</name>
                <tag-class>owctest.tags.P2ExtraTags$VarTag</tag-class>
                <body-content>scriptless</body-content>
                <attribute><name>name</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
                <attribute><name>value</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
                <attribute><name>scope</name><required>false</required><rtexprvalue>true</rtexprvalue></attribute>
                <variable>
                  <name-from-attribute>name</name-from-attribute>
                  <alias>v</alias>
                  <variable-class>java.lang.String</variable-class>
                  <declare>true</declare>
                  <scope>AT_END</scope>
                </variable>
              </tag>
              <tag>
                <name>setfix</name>
                <tag-class>owctest.tags.P2ExtraTags$VarTag</tag-class>
                <body-content>scriptless</body-content>
                <attribute><name>name</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
                <attribute><name>value</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
                <variable>
                  <name-given>fixedVar</name-given>
                  <scope>AT_BEGIN</scope>
                </variable>
              </tag>
              <tag>
                <name>setnested</name>
                <tag-class>owctest.tags.P2ExtraTags$VarTag</tag-class>
                <body-content>scriptless</body-content>
                <attribute><name>name</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
                <attribute><name>value</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
                <variable>
                  <name-given>nestedVar</name-given>
                  <scope>NESTED</scope>
                </variable>
              </tag>
              <tag>
                <name>setobj</name>
                <tag-class>owctest.tags.P2ExtraTags$VarTag</tag-class>
                <body-content>scriptless</body-content>
                <attribute><name>name</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
                <attribute><name>value</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
                <variable>
                  <name-given>cs</name-given>
                  <variable-class>java.lang.CharSequence</variable-class>
                  <scope>AT_END</scope>
                </variable>
              </tag>
              <tag>
                <name>setnodecl</name>
                <tag-class>owctest.tags.P2ExtraTags$VarTag</tag-class>
                <body-content>scriptless</body-content>
                <attribute><name>name</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
                <attribute><name>value</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
                <variable>
                  <name-given>pre</name-given>
                  <declare>false</declare>
                  <scope>AT_END</scope>
                </variable>
              </tag>
              <tag>
                <name>tei</name>
                <tag-class>owctest.tags.P2ExtraTags$TeiVarTag</tag-class>
                <tei-class>owctest.tags.P2ExtraTags$VarTei</tei-class>
                <body-content>scriptless</body-content>
                <attribute><name>label</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
              </tag>
              <tag-file><name>wrap</name><path>/WEB-INF/tags/wrap.tag</path></tag-file>
              <tag-file><name>vf1</name><path>/WEB-INF/tags/vf1.tag</path></tag-file>
              <tag-file><name>vf2</name><path>/WEB-INF/tags/vf2.tag</path></tag-file>
              <tag-file><name>vf3</name><path>/WEB-INF/tags/vf3.tag</path></tag-file>
              <tag-file><name>vf4</name><path>/WEB-INF/tags/vf4.tag</path></tag-file>
              <tag-file><name>vf5</name><path>/WEB-INF/tags/vf5.tag</path></tag-file>
              <tag-file><name>vf6</name><path>/WEB-INF/tags/vf6.tag</path></tag-file>
              <tag-file><name>dvaltag</name><path>/WEB-INF/tags/dvaltag.tag</path></tag-file>
              <tag-file><name>dmeth</name><path>/WEB-INF/tags/dmeth.tag</path></tag-file>
              <tag-file><name>deep</name><path>/WEB-INF/tags/deep.tag</path></tag-file>
              <tag-file><name>even</name><path>/WEB-INF/tags/even.tag</path></tag-file>
              <tag-file><name>odd</name><path>/WEB-INF/tags/odd.tag</path></tag-file>
              <tag-file><name>xt</name><path>/WEB-INF/tags/xtag.tagx</path></tag-file>
            </taglib>
            """;

    private static final String VALID_TLD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version>
              <short-name>valid</short-name>
              <uri>urn:test:valid</uri>
              <validator>
                <validator-class>owctest.tags.P2ExtraTags$ForbidBadValidator</validator-class>
                <init-param><param-name>forbidden</param-name><param-value>BAD</param-value></init-param>
              </validator>
              <tag>
                <name>noop</name>
                <tag-class>owctest.tags.TestTags$EchoTag</tag-class>
                <body-content>empty</body-content>
                <attribute><name>value</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
              </tag>
            </taglib>
            """;

    private static final String JAR_TLD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version>
              <short-name>jartags</short-name>
              <uri>/jartags</uri>
              <tag-file><name>jarred</name><path>/META-INF/tags/jarred.tag</path></tag-file>
              <tag-file><name>xmljar</name><path>/META-INF/tags/sub/xmljar.tagx</path></tag-file>
            </taglib>
            """;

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

    // ------------------------------------------------------------------

    private void prepare(Map<String, String> files) throws IOException {
        webappRoot = tempDir.resolve("webapp");
        workDir = tempDir.resolve("work");
        Files.createDirectories(webappRoot);
        for (Map.Entry<String, String> entry : files.entrySet()) {
            Path file = webappRoot.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            String content = entry.getValue();
            if (entry.getKey().endsWith(".tag") || entry.getKey().endsWith(".tagx")) {
                content = content.stripTrailing();
            }
            Files.writeString(file, content, StandardCharsets.UTF_8);
        }
        if (!files.containsKey("WEB-INF/extra.tld")) {
            Path tld = webappRoot.resolve("WEB-INF/extra.tld");
            Files.createDirectories(tld.getParent());
            Files.writeString(tld, EXTRA_TLD, StandardCharsets.UTF_8);
        }
    }

    private void start(Map<String, String> files) throws Exception {
        start(files, List.of(), JspOptions.builder().development(true).taglibEnabled(true).build());
    }

    private void start(Map<String, String> files, List<JspPropertyGroup> groups, JspOptions options)
            throws Exception {
        prepare(files);
        // 递归/条件 tag 文件用 JSTL c:if；真实 JSTL 3.0 jar（core/functions）
        copyJarToWebapp("jakarta.servlet.jsp.jstl.core.Config");
        copyJarToWebapp("org.apache.taglibs.standard.functions.Functions");
        server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("base"))
                .port(0)
                .context(ctx -> ctx.addWelcomeFile("index.jsp"))
                .webapp(ctx -> {
                    JspServlet jsp = new JspServlet(webappRoot, workDir, options);
                    if (groups != null && !groups.isEmpty()) {
                        jsp.propertyGroups(groups);
                    }
                    ctx.addServlet("jsp", jsp).addMapping("*.jsp");
                })
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private String text(HttpResponse<String> res) {
        assertThat(res.statusCode()).as("status for body: " + res.body()).isEqualTo(200);
        return res.body().strip();
    }

    private void copyJarToWebapp(String className) throws Exception {
        Class<?> cls = Class.forName(className);
        Path src = Path.of(cls.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path dst = webappRoot.resolve("WEB-INF/lib").resolve(src.getFileName().toString());
        Files.createDirectories(dst.getParent());
        Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
    }

    private void writeJar(String jarName, Map<String, String> entries) throws IOException {
        Path dst = webappRoot.resolve("WEB-INF/lib").resolve(jarName);
        Files.createDirectories(dst.getParent());
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(dst))) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                jos.putNextEntry(new JarEntry(e.getKey()));
                jos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                jos.closeEntry();
            }
        }
    }

    // ------------------------------------------------------------------
    // B1: <jsp:include>/<jsp:forward> with <jsp:attribute name="page">
    // ------------------------------------------------------------------

    @Test
    void jspIncludeAndForwardAcceptPageFromJspAttribute() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("fragA.jsp", "A:${param.pA}");
        files.put("fragB.jsp", "B:${param.x}");
        files.put("fragC.jsp", "C:");
        files.put("fragD.jsp", "D:");
        files.put("fragE.jsp", "E:${param.x}");
        files.put("fragF.jsp", "F:${param.x}");
        // 注意：不把 jsp:param 放在动态/属性形式之前断言同一请求参数（既有 dispatch 会泄漏 include 参数，
        // 见设计文档 §19「既有缺陷」）；各 include 用不同目标/参数名以隔离该既有行为。
        files.put("incattr.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><% pageContext.setAttribute("dynPage", "/fragB.jsp"); %><jsp:include page="/fragA.jsp"><jsp:param name="pA" value="A"/></jsp:include>|<jsp:include><jsp:attribute name="page">${dynPage}</jsp:attribute></jsp:include>|<jsp:include><jsp:attribute name="page">  /fragC.jsp  </jsp:attribute></jsp:include>|<jsp:include><jsp:attribute name="page">/fragD.jsp</jsp:attribute></jsp:include>|<jsp:include page="/fragE.jsp"><jsp:param name="x" value="E"/></jsp:include>
                """);
        files.put("fwdattr.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><jsp:forward><jsp:attribute name="page">/fragF.jsp</jsp:attribute><jsp:param name="x" value="F"/></jsp:forward>AFTER
                """);
        files.put("incbad.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><jsp:include><jsp:attribute name="name">x</jsp:attribute></jsp:include>
                """);
        files.put("incboth.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><jsp:include page="/frag.jsp"><jsp:attribute name="page">/frag.jsp</jsp:attribute></jsp:include>
                """);
        start(files);

        String body = text(get("/incattr.jsp"));
        assertThat(body).isEqualTo("A:A|B:|C:|D:|E:E");
        assertThat(text(get("/fwdattr.jsp"))).isEqualTo("F:F");
        assertThat(get("/incbad.jsp").statusCode()).isEqualTo(500);
        assertThat(get("/incboth.jsp").statusCode()).isEqualTo(500);
    }

    // ------------------------------------------------------------------
    // B2: <jsp:doBody> inside classic Tag body + <jsp:invoke> in classic tag body
    // ------------------------------------------------------------------

    @Test
    void jspDoBodyWorksInClassicTagBodyAndJspInvokeFindsFragmentInClassicTagBody() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags/wrap.tag", """
                <%@ tag body-content="scriptless" %><%@ taglib prefix="p2x" uri="/extra" %><p2x:repeat count="2"><jsp:doBody/></p2x:repeat>
                """);
        files.put("dobodyclassic.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2x" uri="/extra" %><p2x:wrap>B-${param.x}</p2x:wrap>|<p2x:wrap><jsp:body>J-${param.x}</jsp:body></p2x:wrap>|<p2x:cfragbody frag="F-${param.x}">B:<jsp:invoke fragment="frag"/></p2x:cfragbody>|<p2x:cfragbody>PLAIN</p2x:cfragbody>
                """);
        start(files);

        assertThat(text(get("/dobodyclassic.jsp?x=Q"))).isEqualTo("B-QB-Q|J-QJ-Q|B:F-Q|PLAIN");
    }

    // ------------------------------------------------------------------
    // B3: tag file @attribute deferredValue / deferredMethod
    // ------------------------------------------------------------------

    private static JspOptions deferredOptions() {
        return JspOptions.builder().development(true).taglibEnabled(true).deferredEnabled(true).build();
    }

    private static Map<String, String> tagFileDeferredFiles() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags/dvaltag.tag", """
                <%@ tag body-content="empty" %><%@ attribute name="value" required="true" deferredValue="true" deferredValueType="java.lang.String" %>dv=[${value}]:len=${value.length()}
                """);
        files.put("WEB-INF/tags/dmeth.tag", """
                <%@ tag body-content="empty" %><%@ attribute name="greet" required="true" deferredMethod="true" deferredMethodSignature="java.lang.String hello(java.lang.String)" %><%= ((jakarta.el.MethodExpression) pageContext.getAttribute("greet")).invoke(pageContext.getELContext(), new Object[]{"Bob"}) %>
                """);
        files.put("tagfiledeferred.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2x" uri="/extra" %><% pageContext.setAttribute("greeter", new owctest.tags.P2Tags.Greeter(), PageContext.REQUEST_SCOPE); %><p2x:dvaltag value="#{param.n}"/>|<p2x:dmeth greet="#{greeter.hello}"/>
                """);
        return files;
    }

    @Test
    void tagFileDeferredValueAndMethodAttributesReceiveExpressions() throws Exception {
        start(tagFileDeferredFiles(), List.of(), deferredOptions());
        assertThat(text(get("/tagfiledeferred.jsp?n=Ada")))
                .isEqualTo("dv=[Ada]:len=3|hi Bob");
    }

    @Test
    void tagFileDeferredDisabledExplicitlyFailsWith500() throws Exception {
        start(tagFileDeferredFiles(), List.of(),
                JspOptions.builder().development(true).taglibEnabled(true).deferredEnabled(false).build());
        assertThat(get("/tagfiledeferred.jsp?n=Ada").statusCode()).isEqualTo(500);
    }

    // ------------------------------------------------------------------
    // B4: recursive tag files (self + mutual) with maxTagDepth guard
    // ------------------------------------------------------------------

    @Test
    void recursiveTagFilesRenderFiniteTreesAndExceededDepthFails() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags/deep.tag", """
                <%@ tag body-content="scriptless" %><%@ attribute name="n" required="true" type="java.lang.Integer" %><%@ taglib prefix="c" uri="jakarta.tags.core" %>${n}<c:if test="${n > 0}">[<p2x:deep n="${n - 1}"/>]</c:if>
                """);
        files.put("WEB-INF/tags/even.tag", """
                <%@ tag body-content="scriptless" %><%@ attribute name="n" required="true" type="java.lang.Integer" %><%@ taglib prefix="c" uri="jakarta.tags.core" %>E${n}<c:if test="${n > 0}"><p2x:odd n="${n - 1}"/></c:if>
                """);
        files.put("WEB-INF/tags/odd.tag", """
                <%@ tag body-content="scriptless" %><%@ attribute name="n" required="true" type="java.lang.Integer" %><%@ taglib prefix="c" uri="jakarta.tags.core" %>O${n}<c:if test="${n > 0}"><p2x:even n="${n - 1}"/></c:if>
                """);
        files.put("deepok.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2x" uri="/extra" %><p2x:deep n="3"/>
                """);
        files.put("mutual.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2x" uri="/extra" %><p2x:even n="2"/>
                """);
        files.put("deepbad.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2x" uri="/extra" %><p2x:deep n="200"/>
                """);
        start(files);

        assertThat(text(get("/deepok.jsp"))).isEqualTo("3[2[1[0]]]");
        assertThat(text(get("/mutual.jsp"))).isEqualTo("E2O1E0");
        assertThat(get("/deepbad.jsp").statusCode()).isEqualTo(500);
    }

    // ------------------------------------------------------------------
    // B5: TLD <variable> + tag file <%@ variable %>
    // ------------------------------------------------------------------

    @Test
    void tldVariablesExposeScriptingVariablesWithScopeAndNamingOptions() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("vartld.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2x" uri="/extra" %><p2x:setvar name="dyn" value="D"/><%= v %>|${dyn}|<p2x:setfix name="fixedVar" value="F"><%= fixedVar %></p2x:setfix>|<%= fixedVar %>|<p2x:setnested name="nestedVar" value="N"><%= nestedVar %></p2x:setnested>|${nestedVar}|<p2x:setobj name="cs" value="hello"/><%= cs.length() %>|<% String pre = "PRE"; %><p2x:setnodecl name="pre" value="NEW"/><%= pre %>
                """);
        start(files);

        assertThat(text(get("/vartld.jsp"))).isEqualTo("D|D|F|F|N|N|5|NEW");
    }

    @Test
    void tagFileVariablesExposeCallerVariables() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags/vf1.tag", """
                <%@ tag body-content="empty" %><%@ attribute name="name" required="true" %><%@ variable name-given="tfVar" scope="AT_END" %><% pageContext.setAttribute("tfVar", "TF-" + pageContext.getAttribute("name")); %>
                """);
        files.put("WEB-INF/tags/vf2.tag", """
                <%@ tag body-content="scriptless" %><%@ variable name-given="tfBegin" scope="AT_BEGIN" %><% pageContext.setAttribute("tfBegin", "BEGIN"); %>[<jsp:doBody/>]
                """);
        files.put("WEB-INF/tags/vf3.tag", """
                <%@ tag body-content="scriptless" %><%@ variable name-given="tfNested" scope="NESTED" %><% pageContext.setAttribute("tfNested", "NEST"); %><jsp:doBody/>
                """);
        files.put("WEB-INF/tags/vf4.tag", """
                <%@ tag body-content="empty" %><%@ attribute name="var" required="true" rtexprvalue="false" %><%@ variable name-from-attribute="var" alias="aliasTf" scope="AT_BEGIN" %><% pageContext.setAttribute(String.valueOf(pageContext.getAttribute("var")), "V4"); %>
                """);
        files.put("WEB-INF/tags/vf5.tag", """
                <%@ tag body-content="empty" %><%@ variable name-given="preTf" declare="false" scope="AT_END" %><% pageContext.setAttribute("preTf", "NEW"); %>
                """);
        // AT_END：body 内应看到调用页原值（tag 文件内设置不提前同步）；tag 结束后调用页取 tag 文件最终值
        // （TCK syncAtEndTest：1|1|2|4）。
        files.put("WEB-INF/tags/vf6.tag", """
                <%@ tag body-content="scriptless" %><%@ variable name-given="atEndVar" scope="AT_END" %><% pageContext.setAttribute("atEndVar", "TAG"); %>[<jsp:doBody/>]${atEndVar}
                """);
        files.put("tagfilevars.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2x" uri="/extra" %><p2x:vf1 name="A"/><%= tfVar %>:${tfVar}|<p2x:vf2><%= tfBegin %></p2x:vf2>|<%= tfBegin %>|<p2x:vf3><%= tfNested %></p2x:vf3>|${tfNested}|<p2x:vf4 var="dynTf"/><%= aliasTf %>|<% String preTf = "pre"; %><p2x:vf5/><%= preTf %>|<% pageContext.setAttribute("atEndVar", "CALLER"); %>${atEndVar}<p2x:vf6>${atEndVar}</p2x:vf6>${atEndVar}
                """);
        start(files);

        assertThat(text(get("/tagfilevars.jsp")))
                // NESTED：调用页原值在 tag 结束后恢复（原先不存在 → 空），与 TCK syncNested 一致
                .isEqualTo("TF-A:TF-A|[BEGIN]|BEGIN|NEST||V4|NEW|CALLER[CALLER]TAGTAG");
    }

    // ------------------------------------------------------------------
    // B6/B8: jar /META-INF/tags + .tagx (jar, TLD tag-file, tagdir)
    // ------------------------------------------------------------------

    @Test
    void jarMetaInfTagsAndTagxTagFilesAreLoaded() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags/xtag.tagx", """
                <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" version="3.1"><jsp:directive.tag body-content="scriptless"/><jsp:directive.attribute name="who" required="true"/><jsp:text>XT:${who}:</jsp:text><jsp:doBody/></jsp:root>
                """);
        files.put("WEB-INF/tags/xdir/x.tagx", """
                <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" version="3.1"><jsp:directive.tag body-content="scriptless"/><jsp:directive.attribute name="who" required="true"/><jsp:text>XDIR:${who}:</jsp:text><jsp:doBody/></jsp:root>
                """);
        files.put("jartags.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="j" uri="/jartags" %><j:jarred who="J">B</j:jarred>|<j:xmljar who="X"/>
                """);
        files.put("xtagpage.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2x" uri="/extra" %><p2x:xt who="Z">BB</p2x:xt>
                """);
        files.put("tagdirx.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="d" tagdir="/WEB-INF/tags/xdir" %><d:x who="W">CC</d:x>
                """);
        prepare(files);
        copyJarToWebapp("jakarta.servlet.jsp.jstl.core.Config");
        copyJarToWebapp("org.apache.taglibs.standard.functions.Functions");
        Map<String, String> jarEntries = new LinkedHashMap<>();
        jarEntries.put("META-INF/jartags.tld", JAR_TLD);
        jarEntries.put("META-INF/tags/jarred.tag",
                "<%@ tag body-content=\"scriptless\" %><%@ attribute name=\"who\" required=\"true\" %>"
                        + "JAR:${who}:<jsp:doBody/>");
        jarEntries.put("META-INF/tags/sub/xmljar.tagx", """
                <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" version="3.1"><jsp:directive.tag body-content="empty"/><jsp:directive.attribute name="who" required="true"/><jsp:text>JARX:${who}</jsp:text></jsp:root>
                """);
        writeJar("jartags.jar", jarEntries);
        server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("base"))
                .port(0)
                .webapp(ctx -> {
                    JspServlet jsp = new JspServlet(webappRoot, workDir,
                            JspOptions.builder().development(true).taglibEnabled(true).build());
                    ctx.addServlet("jsp", jsp).addMapping("*.jsp");
                })
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();

        assertThat(text(get("/jartags.jsp"))).isEqualTo("JAR:J:B|JARX:X");
        assertThat(text(get("/xtagpage.jsp"))).isEqualTo("XT:Z:BB");
        assertThat(text(get("/tagdirx.jsp"))).isEqualTo("XDIR:W:CC");
    }

    // ------------------------------------------------------------------
    // B7: TagExtraInfo + TagLibraryValidator
    // ------------------------------------------------------------------

    @Test
    void tagExtraInfoValidatesTagAndDeclaresVariables() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("tei.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2x" uri="/extra" %><p2x:tei label="L"><%= teiBegin %></p2x:tei>|<%= teiVar %>
                """);
        files.put("teibad.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2x" uri="/extra" %><p2x:tei label="bad"/>
                """);
        start(files);

        assertThat(text(get("/tei.jsp"))).isEqualTo("B:L|E:L");
        assertThat(get("/teibad.jsp").statusCode()).isEqualTo(500);
    }

    @Test
    void tagLibraryValidatorRunsForXmlPagesAndRejectsForbiddenContent() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/valid.tld", VALID_TLD);
        files.put("xmlval/good.jsp", """
                <?xml version="1.0" encoding="UTF-8"?>
                <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" xmlns:v="urn:test:valid" version="3.1">
                  <jsp:directive.page contentType="text/plain;charset=UTF-8"/>
                  <jsp:text>OK:</jsp:text><v:noop value="${param.x}"/>
                </jsp:root>
                """);
        files.put("xmlval/bad.jsp", """
                <?xml version="1.0" encoding="UTF-8"?>
                <jsp:root xmlns:jsp="http://java.sun.com/JSP/Page" xmlns:v="urn:test:valid" version="3.1">
                  <jsp:directive.page contentType="text/plain;charset=UTF-8"/>
                  <jsp:text>BAD:</jsp:text><v:noop value="${param.x}"/>
                </jsp:root>
                """);
        files.put("xmlval/broken.jsp", "this is not xml <");
        List<JspPropertyGroup> groups = List.of(new JspPropertyGroup(List.of("/xmlval/*"), false, false, "",
                false, List.of(), List.of(), true));
        start(files, groups, JspOptions.builder().development(true).taglibEnabled(true).build());

        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && get("/xmlval/good.jsp").statusCode() == 404) {
            Thread.sleep(100);
        }
        assertThat(text(get("/xmlval/good.jsp?x=Y"))).isEqualTo("OK:Y");
        assertThat(P2ExtraTags.ForbidBadValidator.lastForbidden).isEqualTo("BAD");
        assertThat(get("/xmlval/bad.jsp?x=Y").statusCode()).isEqualTo(500);
        assertThat(get("/xmlval/broken.jsp").statusCode()).isEqualTo(500);
    }
}
