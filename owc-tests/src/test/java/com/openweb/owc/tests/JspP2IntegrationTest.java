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
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.jsp.JspOptions;
import com.openweb.owc.jsp.JspServlet;

/**
 * JSP P2 端到端测试：标准动作（useBean/setProperty/getProperty、jsp:attribute/jsp:body 片段属性、
 * jsp:invoke/jsp:doBody、jsp:element/jsp:text、scriptlet 动作）+ tag 文件（.tag，TLD tag-file 与 tagdir）
 * + {@code #{}} 立即 EL 求值。
 */
class JspP2IntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private Path webappRoot;
    private Path workDir;

    private static final String P2_TLD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version>
              <short-name>p2</short-name>
              <uri>/p2tags</uri>
              <tag>
                <name>echo</name>
                <tag-class>owctest.tags.TestTags$EchoTag</tag-class>
                <body-content>scriptless</body-content>
                <attribute><name>value</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
              </tag>
              <tag>
                <name>wrap</name>
                <tag-class>owctest.tags.TestTags$WrapTag</tag-class>
                <body-content>scriptless</body-content>
              </tag>
              <tag>
                <name>frag</name>
                <tag-class>owctest.tags.P2Tags$FragEchoTag</tag-class>
                <body-content>empty</body-content>
                <attribute><name>frag</name><required>true</required><rtexprvalue>true</rtexprvalue><fragment>true</fragment></attribute>
              </tag>
              <tag>
                <name>fragbody</name>
                <tag-class>owctest.tags.P2Tags$FragBodyTag</tag-class>
                <body-content>scriptless</body-content>
                <attribute><name>frag</name><required>false</required><rtexprvalue>true</rtexprvalue><fragment>true</fragment></attribute>
              </tag>
              <tag>
                <name>withfrag</name>
                <tag-class>owctest.tags.P2Tags$WithFragTag</tag-class>
                <body-content>scriptless</body-content>
                <attribute><name>frag</name><required>false</required><rtexprvalue>true</rtexprvalue><fragment>true</fragment></attribute>
              </tag>
              <tag>
                <name>cfrag</name>
                <tag-class>owctest.tags.P2Tags$ClassicFragTag</tag-class>
                <body-content>empty</body-content>
                <attribute><name>frag</name><required>true</required><rtexprvalue>true</rtexprvalue><fragment>true</fragment></attribute>
              </tag>
              <tag>
                <name>num</name>
                <tag-class>owctest.tags.P2Tags$NumberTag</tag-class>
                <body-content>empty</body-content>
                <attribute><name>n</name><required>true</required><rtexprvalue>true</rtexprvalue><type>int</type></attribute>
                <attribute><name>label</name><required>false</required><rtexprvalue>true</rtexprvalue></attribute>
              </tag>
              <tag>
                <name>dval</name>
                <tag-class>owctest.tags.P2Tags$DeferredValueTag</tag-class>
                <body-content>empty</body-content>
                <attribute>
                  <name>value</name><required>true</required><rtexprvalue>false</rtexprvalue>
                  <deferred-value><type>java.lang.String</type></deferred-value>
                </attribute>
              </tag>
              <tag>
                <name>dvalrt</name>
                <tag-class>owctest.tags.P2Tags$DeferredOrImmediateTag</tag-class>
                <body-content>empty</body-content>
                <attribute>
                  <name>value</name><required>true</required><rtexprvalue>true</rtexprvalue>
                  <deferred-value><type>java.lang.Object</type></deferred-value>
                </attribute>
              </tag>
              <tag>
                <name>dmeth</name>
                <tag-class>owctest.tags.P2Tags$DeferredMethodTag</tag-class>
                <body-content>empty</body-content>
                <attribute>
                  <name>hello</name><required>true</required><rtexprvalue>true</rtexprvalue>
                  <deferred-method><method-signature>java.lang.String hello(java.lang.String)</method-signature></deferred-method>
                </attribute>
                <attribute>
                  <name>name</name><required>false</required><rtexprvalue>true</rtexprvalue>
                  <deferred-value><type>java.lang.String</type></deferred-value>
                </attribute>
              </tag>
              <tag-file><name>box</name><path>/WEB-INF/tags/box.tag</path></tag-file>
              <tag-file><name>greet</name><path>/WEB-INF/tags/greet.tag</path></tag-file>
              <tag-file><name>fragtag</name><path>/WEB-INF/tags/fragtag.tag</path></tag-file>
              <tag-file><name>fragvar</name><path>/WEB-INF/tags/fragvar.tag</path></tag-file>
              <tag-file><name>empty</name><path>/WEB-INF/tags/empty.tag</path></tag-file>
              <tag-file><name>tagdep</name><path>/WEB-INF/tags/tagdep.tag</path></tag-file>
              <tag-file><name>typed</name><path>/WEB-INF/tags/typed.tag</path></tag-file>
              <tag-file><name>dyn</name><path>/WEB-INF/tags/dyn.tag</path></tag-file>
              <tag-file><name>nested</name><path>/WEB-INF/tags/nested.tag</path></tag-file>
              <tag-file><name>jstl</name><path>/WEB-INF/tags/jstl.tag</path></tag-file>
              <tag-file><name>bodyvar</name><path>/WEB-INF/tags/bodyvar.tag</path></tag-file>
              <tag-file><name>rec</name><path>/WEB-INF/tags/rec.tag</path></tag-file>
            </taglib>
            """;

    private static final String BAD_TAGFILE_TLD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version>
              <uri>/badtags</uri>
              <tag-file><name>ghost</name><path>/WEB-INF/tags/ghost.tag</path></tag-file>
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
            if (entry.getKey().endsWith(".tag")) {
                // 测试夹具的 tag 文件用 text block 书写；去掉尾随换行，避免断言里出现无关空行
                content = content.stripTrailing();
            }
            Files.writeString(file, content, StandardCharsets.UTF_8);
        }
        if (!files.containsKey("WEB-INF/p2tags.tld")) {
            Path tld = webappRoot.resolve("WEB-INF/p2tags.tld");
            Files.createDirectories(tld.getParent());
            Files.writeString(tld, P2_TLD, StandardCharsets.UTF_8);
        }
    }

    private void start(Map<String, String> files) throws Exception {
        prepare(files);
        startServer();
    }

    private void startServer() throws Exception {
        startServer(JspOptions.builder().development(true).taglibEnabled(true).build());
    }

    private void startServer(JspOptions options) throws Exception {
        server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("base"))
                .port(0)
                .context(ctx -> ctx.addWelcomeFile("index.jsp"))
                .webapp(ctx -> {
                    JspServlet jsp = new JspServlet(webappRoot, workDir, options);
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

    // ------------------------------------------------------------------
    // 1) <jsp:useBean> / <jsp:setProperty> / <jsp:getProperty>
    // ------------------------------------------------------------------

    @Test
    void setAndGetPropertySupportValueElAttrsParamsTypesAndNull() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("props.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><jsp:useBean id="person" class="owctest.beans.PersonBean" scope="page"/><jsp:setProperty name="person" property="name" value="Ada"/><jsp:setProperty name="person" property="age" value="${20 + 2}"/><jsp:setProperty name="person" property="active" value="true"/><jsp:setProperty name="person" property="score" param="s"/><jsp:setProperty name="person" property="note" value="<%= String.valueOf('n') + 1 %>"/><jsp:setProperty name="person" property="grade" value="A"/><jsp:setProperty name="person" property="id" value="12345678901"/>name=<jsp:getProperty name="person" property="name"/>|age=<jsp:getProperty name="person" property="age"/>|active=<jsp:getProperty name="person" property="active"/>|score=<jsp:getProperty name="person" property="score"/>|note=<jsp:getProperty name="person" property="note"/>|grade=<jsp:getProperty name="person" property="grade"/>|id=<jsp:getProperty name="person" property="id"/>|display=<jsp:getProperty name="person" property="display"/>|null=<jsp:getProperty name="person" property="nullValue"/>|el=${person.name}/${person.age}
                """);
        files.put("wild.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><jsp:useBean id="person" class="owctest.beans.PersonBean"/><jsp:setProperty name="person" property="*"/>name=<jsp:getProperty name="person" property="name"/>|age=<jsp:getProperty name="person" property="age"/>|active=<jsp:getProperty name="person" property="active"/>|score=<jsp:getProperty name="person" property="score"/>
                """);
        files.put("paramdefault.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><jsp:useBean id="person" class="owctest.beans.PersonBean"/><jsp:setProperty name="person" property="name"/><jsp:setProperty name="person" property="age" param="years"/><jsp:setProperty name="person" property="note" param="absent"/><jsp:getProperty name="person" property="name"/>|<jsp:getProperty name="person" property="age"/>|<jsp:getProperty name="person" property="note"/>
                """);
        files.put("nullvalue.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><jsp:useBean id="person" class="owctest.beans.PersonBean"/><jsp:setProperty name="person" property="name" value="${missing}"/>[<jsp:getProperty name="person" property="name"/>]
                """);
        start(files);

        assertThat(text(get("/props.jsp?s=3.5"))).isEqualTo(
                "name=Ada|age=22|active=true|score=3.5|note=n1|grade=A|id=12345678901|display=Ada:22|null=null|el=Ada/22");
        assertThat(text(get("/wild.jsp?name=Bob&age=30&active=true&score=1.5&ignored=zz")))
                .isEqualTo("name=Bob|age=30|active=true|score=1.5");
        assertThat(text(get("/paramdefault.jsp?name=Default&years=44"))).isEqualTo("Default|44|null");
        // JSP/EL：<jsp:setProperty value="${missing}"> 按 setter 参数类型 String 求值（Tomcat
        // JspRuntimeLibrary.handleSetPropertyExpression → proprietaryEvaluate(expr, String.class)），
        // null 强转为 ""；<jsp:getProperty> 输出空串（显式 setName(null) 才输出 "null"）。
        // Tomcat 9.0.125 实测 `[]`；2026-12-28 对齐（此前 OWC 因未做 null→String EL 强转得到 "null"）。
        assertThat(text(get("/nullvalue.jsp"))).isEqualTo("[]");
    }

    @Test
    void useBeanBodyRunsOnlyOnCreationAndSupportsSetPropertyInside() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("bodybean.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><jsp:useBean id="person" class="owctest.beans.PersonBean" scope="request"><jsp:setProperty name="person" property="name" value="Body"/><jsp:setProperty name="person" property="age" param="a"/></jsp:useBean>name=<jsp:getProperty name="person" property="name"/>|age=<jsp:getProperty name="person" property="age"/>|req=${requestScope.person.name}
                """);
        files.put("bodybean2.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><jsp:useBean id="person" class="owctest.beans.PersonBean" scope="request"><jsp:setProperty name="person" property="name" value="First"/></jsp:useBean><jsp:useBean id="person" class="owctest.beans.PersonBean" scope="request"><jsp:setProperty name="person" property="name" value="Second"/></jsp:useBean><jsp:getProperty name="person" property="name"/>
                """);
        start(files);

        assertThat(text(get("/bodybean.jsp?a=44"))).isEqualTo("name=Body|age=44|req=Body");
        // JSP 3.1：同一翻译单元内重复的 jsp:useBean id 是翻译错误（不能以旧行为“第二个 body 不执行”继续）。
        assertThat(get("/bodybean2.jsp").statusCode()).as("JSP 3.1: duplicate jsp:useBean id is a translation error").isEqualTo(500);
    }

    @Test
    void setGetPropertyErrorsBecome500() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("nobean.jsp", "<jsp:setProperty name=\"missing\" property=\"x\" value=\"1\"/>");
        files.put("badconv.jsp", "<%@ taglib prefix=\"p2\" uri=\"/p2tags\" %><jsp:useBean id=\"person\" class=\"owctest.beans.PersonBean\"/><jsp:setProperty name=\"person\" property=\"age\" value=\"abc\"/>");
        files.put("badget.jsp", "<%@ taglib prefix=\"p2\" uri=\"/p2tags\" %><jsp:useBean id=\"person\" class=\"owctest.beans.PersonBean\"/><jsp:getProperty name=\"person\" property=\"nope\"/>");
        files.put("readonlyset.jsp", "<jsp:useBean id=\"person\" class=\"owctest.beans.PersonBean\"/><jsp:setProperty name=\"person\" property=\"display\" value=\"x\"/>");
        files.put("badparam.jsp", "<jsp:useBean id=\"person\" class=\"owctest.beans.PersonBean\"/><jsp:setProperty name=\"person\" property=\"age\" param=\"p\"/>");
        start(files);

        for (String p : new String[] {"/nobean.jsp", "/badconv.jsp", "/badget.jsp", "/readonlyset.jsp"}) {
            assertThat(get(p).statusCode()).as("path " + p).isEqualTo(500);
        }
        assertThat(get("/badparam.jsp?p=notint").statusCode()).isEqualTo(500);
    }

    // ------------------------------------------------------------------
    // 2) <jsp:attribute> / <jsp:body> / fragment 属性 / <jsp:invoke>
    // ------------------------------------------------------------------

    @Test
    void jspAttributeAndJspBodySetNormalAndFragmentAttributes() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("attrs.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %>[<p2:echo><jsp:attribute name="value">  hi ${param.x}  </jsp:attribute></p2:echo>][<p2:echo><jsp:attribute name="value" trim="false">  hi ${param.x}  </jsp:attribute></p2:echo>][<p2:echo><jsp:attribute name="value">${param.x}</jsp:attribute></p2:echo>][<p2:num><jsp:attribute name="n">${2 + 3}</jsp:attribute><jsp:attribute name="label">v-${param.x}</jsp:attribute></p2:num>][<p2:num n="2"><jsp:attribute name="label">L</jsp:attribute></p2:num>]
                """);
        files.put("frag.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %><p2:frag><jsp:attribute name="frag">F-${param.x}</jsp:attribute></p2:frag>|<p2:frag frag="G-${param.x}"/>|<p2:cfrag><jsp:attribute name="frag">C-${param.x}</jsp:attribute></p2:cfrag>|<p2:fragbody><jsp:attribute name="frag">F-${param.x}</jsp:attribute><jsp:body>B-${param.x}</jsp:body></p2:fragbody>|<p2:fragbody><jsp:attribute name="frag">F</jsp:attribute>BB</p2:fragbody>
                """);
        files.put("invokeinbody.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %><p2:withfrag><jsp:attribute name="frag">INV-${param.x}</jsp:attribute>BODY:<jsp:invoke fragment="frag"/></p2:withfrag>|<p2:withfrag frag="INL-${param.x}">B2:<jsp:invoke fragment="frag"/></p2:withfrag>
                """);
        start(files);

        assertThat(text(get("/attrs.jsp?x=bob")))
                .isEqualTo("[hi bob][  hi bob  ][bob][v-bob=10][L=4]");
        assertThat(text(get("/frag.jsp?x=bob")))
                .isEqualTo("<f>F-bob</f>|<f>G-bob</f>|C-bob|(F-bob|B-bob)|(F|BB)");
        assertThat(text(get("/invokeinbody.jsp?x=bob"))).isEqualTo("[BODY:INV-bob]|[B2:INL-bob]");
    }

    // ------------------------------------------------------------------
    // 3) tag 文件（.tag）：TLD <tag-file>、属性、doBody、invoke、body-content
    // ------------------------------------------------------------------

    @Test
    void tagFileDeclaredAttrDoBodyFragmentInvokeAndBodyVar() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags/box.tag", """
                <%@ tag body-content="scriptless" %><%@ attribute name="title" required="true" %><%@ attribute name="count" required="false" type="java.lang.Integer" %><div title="${title}" data-count="${count}">[${pageContext.getAttribute('title')}]<jsp:doBody/></div>
                """);
        files.put("WEB-INF/tags/fragtag.tag", """
                <%@ tag body-content="scriptless" %><%@ attribute name="frag" required="true" fragment="true" %><%@ attribute name="label" required="false" %>[${label}:<jsp:invoke fragment="frag"/>]
                """);
        files.put("WEB-INF/tags/fragvar.tag", """
                <%@ tag body-content="empty" %><%@ attribute name="frag" required="true" fragment="true" %><jsp:invoke fragment="frag" var="v" output="false"/>v=${v};<jsp:invoke fragment="frag" varReader="r" output="false"/>r=${r != null};<jsp:invoke fragment="frag" var="both" output="true"/>both=${both};<jsp:invoke fragment="frag" var="rv" scope="request" output="false"/>rq=${requestScope.rv}
                """);
        files.put("WEB-INF/tags/bodyvar.tag", """
                <%@ tag body-content="scriptless" %><jsp:doBody var="body" scope="request" output="false"/><jsp:doBody varReader="rd" output="false"/>tv=${body};rd=${rd != null}
                """);
        files.put("tagfrag.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %><p2:fragtag label="L"><jsp:attribute name="frag">F-${param.x}</jsp:attribute></p2:fragtag>|<p2:fragvar><jsp:attribute name="frag">Z-${param.x}</jsp:attribute></p2:fragvar>
                """);
        files.put("tagbody.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %><p2:box title="T" count="${2}">[B-${param.x}:${1 + 1}]</p2:box>|<p2:bodyvar>IN-${param.x}</p2:bodyvar>|after=${requestScope.body}
                """);
        start(files);

        assertThat(text(get("/tagfrag.jsp?x=bob")))
                .isEqualTo("[L:F-bob]|v=Z-bob;r=true;Z-bobboth=Z-bob;rq=Z-bob");
        assertThat(text(get("/tagbody.jsp?x=bob")))
                .isEqualTo("<div title=\"T\" data-count=\"2\">[T][B-bob:2]</div>|tv=IN-bob;rd=true|after=IN-bob");
    }

    @Test
    void tagFileTypedDynamicNestedTagdepAndEmptyBodyContent() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags/greet.tag", """
                <%@ tag body-content="scriptless" %><%@ attribute name="who" required="true" %>Hello, ${who}!<jsp:doBody/>
                """);
        files.put("WEB-INF/tags/typed.tag", """
                <%@ tag body-content="empty" %><%@ attribute name="n" required="true" type="java.lang.Integer" %><%@ attribute name="flag" required="false" type="java.lang.String" %>n=${n + 1};flag=${flag};nattr=${pageContext.getAttribute('n')}
                """);
        files.put("WEB-INF/tags/dyn.tag", """
                <%@ tag body-content="empty" dynamic-attributes="true" %>dyn:${dynamicAttributes.foo}/${dynamicAttributes['data-x']}/${dynamicAttributes.num + 1}
                """);
        files.put("WEB-INF/tags/nested.tag", """
                <%@ tag body-content="scriptless" %><%@ attribute name="x" required="true" %><%@ taglib prefix="p2" uri="/p2tags" %><p2:greet who="${x}"/>|<jsp:doBody/>
                """);
        files.put("WEB-INF/tags/empty.tag", """
                <%@ tag body-content="empty" %><%@ attribute name="label" required="true" %>EMPTY[${label}]
                """);
        files.put("WEB-INF/tags/tagdep.tag", """
                <%@ tag body-content="tagdependent" %>RAW(<jsp:doBody/>)
                """);
        files.put("tagfileattrs.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %><p2:greet who="N">B</p2:greet>|<p2:typed n="${3}" flag="true"/>|<p2:typed n="5"/>|<p2:typed><jsp:attribute name="n">${4}</jsp:attribute></p2:typed>|<p2:dyn foo="bar" data-x="${param.x}" num="${2}"/>|<p2:nested x="N">B-${param.x}</p2:nested>
                """);
        files.put("tagdep.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %><p2:tagdep>${param.x}<b>${1+1}</b></p2:tagdep>
                """);
        files.put("emptyok.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %><p2:empty label="L"/>
                """);
        files.put("emptybody.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %><p2:empty label="L">boom</p2:empty>
                """);
        files.put("missingreq.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %><p2:greet/>
                """);
        files.put("missingreqbox.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %><p2:box>B</p2:box>
                """);
        files.put("badtype.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %><p2:typed n="notint"/>
                """);
        files.put("bogusattr.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %><p2:empty label="L" bogus="x"/>
                """);
        start(files);

        assertThat(text(get("/tagfileattrs.jsp?x=9")))
                .isEqualTo("Hello, N!B|n=4;flag=true;nattr=3|n=6;flag=;nattr=5|n=5;flag=;nattr=4|dyn:bar/9/3|Hello, N!|B-9");
        assertThat(text(get("/tagdep.jsp?x=Q"))).isEqualTo("RAW(${param.x}<b>${1+1}</b>)");
        assertThat(text(get("/emptyok.jsp"))).isEqualTo("EMPTY[L]");
        for (String p : new String[] {"/emptybody.jsp", "/missingreq.jsp", "/missingreqbox.jsp", "/badtype.jsp",
                "/bogusattr.jsp"}) {
            assertThat(get(p).statusCode()).as("path " + p).isEqualTo(500);
        }
    }

    @Test
    void tagFileWithJstlAndTagdirDiscovery() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags/jstl.tag", """
                <%@ tag body-content="scriptless" %><%@ taglib prefix="c" uri="jakarta.tags.core" %><%@ taglib prefix="fn" uri="jakarta.tags.functions" %><%@ attribute name="mode" required="true" %><c:if test="${mode eq 'on'}">ON:${fn:length('abcd')}</c:if><c:out value="${param.x}"/><jsp:doBody/>
                """);
        files.put("WEB-INF/tags/lib/hello.tag", """
                <%@ tag body-content="scriptless" %><%@ attribute name="name" required="true" %>[lib:${name}:<jsp:doBody/>]
                """);
        files.put("jstlpage.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %><p2:jstl mode="on">B-${param.x}</p2:jstl>|<p2:jstl mode="off">C</p2:jstl>
                """);
        files.put("tagdir.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="d" tagdir="/WEB-INF/tags/lib" %><d:hello name="N">B-${param.x}</d:hello>
                """);
        prepare(files);
        copyJarToWebapp("jakarta.servlet.jsp.jstl.core.Config");
        copyJarToWebapp("org.apache.taglibs.standard.functions.Functions");
        startServer();

        assertThat(text(get("/jstlpage.jsp?x=Q"))).isEqualTo("ON:4QB-Q|QC");
        assertThat(text(get("/tagdir.jsp?x=Q"))).isEqualTo("[lib:N:B-Q]");
    }

    // ------------------------------------------------------------------
    // 4) <jsp:element> / <jsp:text> / scriptlet 动作
    // ------------------------------------------------------------------

    @Test
    void jspElementJspTextAndScriptletActions() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("elem.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><jsp:element name="div"><jsp:attribute name="class">box</jsp:attribute><jsp:attribute name="data-x">${param.x}</jsp:attribute>Hi <b>${param.x}</b></jsp:element>|<jsp:element name="${param.tag}">T</jsp:element>|<jsp:element name="p"><jsp:attribute name="title">${param.q}</jsp:attribute></jsp:element>|<jsp:element name="br"/>|<jsp:element name="section"><jsp:attribute name="id">s1</jsp:attribute><jsp:body>Inside-${param.x}</jsp:body></jsp:element>
                """);
        files.put("text.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><jsp:text><b>${param.x}</b> &amp; literal &lt;x&gt; ${1 + 2}</jsp:text>|<jsp:text>${1 + 2}</jsp:text>
                """);
        files.put("script.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><jsp:scriptlet>String s = "S";</jsp:scriptlet><jsp:expression>s + "!"</jsp:expression>-<jsp:declaration>private int _twice(int x) { return x * 2; }</jsp:declaration><%= _twice(4) %>
                """);
        start(files);

        assertThat(text(get("/elem.jsp?x=bob&tag=span&q=a%26b%22%3Cc%3E")))
                .isEqualTo("<div class=\"box\" data-x=\"bob\">Hi <b>bob</b></div>|<span>T</span>|"
                        + "<p title=\"a&amp;b&quot;&lt;c&gt;\"></p>|<br></br>|<section id=\"s1\">Inside-bob</section>");
        assertThat(text(get("/text.jsp?x=bob")))
                .isEqualTo("<b>bob</b> &amp; literal &lt;x&gt; 3|3");
        assertThat(text(get("/script.jsp"))).isEqualTo("S!-8");
    }

    // ------------------------------------------------------------------
    // 5) #{ } deferred 语法：按 EL 立即求值（非真正延迟 ValueExpression）
    // ------------------------------------------------------------------

    @Test
    void hashExpressionsAreEvaluatedAsElInTemplateAttributesFragmentsAndText() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("hash.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %>t=${1 + 2}|attr=<p2:echo value="${param.x}"/>|ja=<p2:echo><jsp:attribute name="value">${param.x}</jsp:attribute></p2:echo>|frag=<p2:frag><jsp:attribute name="frag">H-${param.x}</jsp:attribute></p2:frag>|text=<jsp:text>${2 * 3}</jsp:text>
                """);
        start(files);
        assertThat(text(get("/hash.jsp?x=bob")))
                .isEqualTo("t=3|attr=bob|ja=bob|frag=<f>H-bob</f>|text=6");
    }

    // ------------------------------------------------------------------
    // 附带修复：taglib 模式下 <%@ include %> 指令真正内联被包含文件（此前错误地重复扫描当前页）
    // ------------------------------------------------------------------

    @Test
    void includeDirectiveInTaglibModeInlinesIncludedSource() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("frag.jspf", "INCLUDED(${param.x})");
        files.put("incdir.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %>A<%@ include file="frag.jspf" %>B
                """);
        start(files);
        assertThat(text(get("/incdir.jsp?x=7"))).isEqualTo("AINCLUDED(7)B");
    }

    // ------------------------------------------------------------------
    // 6) 边界/错误：doBody 位置、缺失 fragment、递归 tag 文件、tagdir 穿越、缺失 tag 文件
    // ------------------------------------------------------------------

    @Test
    void p2BoundariesFailWith500AndNoSilentWrongOutput() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags/rec.tag", """
                <%@ tag body-content="scriptless" %><%@ taglib prefix="p2" uri="/p2tags" %><p2:rec/>
                """);
        files.put("WEB-INF/badtags.tld", BAD_TAGFILE_TLD);
        files.put("dobodyoutside.jsp", "<jsp:doBody/>");
        files.put("invokemissing.jsp", "<jsp:invoke fragment=\"nope\"/>");
        files.put("straybody.jsp", "<jsp:body>x</jsp:body>");
        files.put("lateattr.jsp", "<%@ taglib prefix=\"p2\" uri=\"/p2tags\" %><p2:echo value=\"a\">x<jsp:attribute name=\"value\">y</jsp:attribute></p2:echo>");
        files.put("recursive.jsp", "<%@ taglib prefix=\"p2\" uri=\"/p2tags\" %><p2:rec/>");
        files.put("tagdirbad.jsp", "<%@ taglib prefix=\"d\" tagdir=\"/WEB-INF/../etc\" %>x");
        files.put("ghost.jsp", "<%@ taglib prefix=\"g\" uri=\"/badtags\" %><g:ghost/>");
        files.put("bogusaction.jsp", "<jsp:bogus/>");
        start(files);

        for (String p : new String[] {"/dobodyoutside.jsp", "/invokemissing.jsp", "/straybody.jsp",
                "/lateattr.jsp", "/recursive.jsp", "/tagdirbad.jsp", "/ghost.jsp", "/bogusaction.jsp"}) {
            assertThat(get(p).statusCode()).as("path " + p).isEqualTo(500);
        }
    }

    // ------------------------------------------------------------------
    // 真 deferred（2026-12-25）：ValueExpression / MethodExpression + deferred-* TLD
    // ------------------------------------------------------------------

    private static JspOptions deferredOptions() {
        return JspOptions.builder().development(true).taglibEnabled(true).deferredEnabled(true).build();
    }

    private static String deferredJsp() {
        return """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %><% pageContext.setAttribute("greeter", new owctest.tags.P2Tags.Greeter()); %><p2:dval value="#{param.n}" /><p2:dval value="literal" /><p2:dmeth hello="#{greeter.hello}" name="#{param.n}" />
                """;
    }

    @Test
    void deferredValueAndMethodExpressionsArePassedToTags() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("deferred.jsp", deferredJsp());
        prepare(files);
        startServer(deferredOptions());

        HttpResponse<String> res = get("/deferred.jsp?n=Ada");
        String body = text(res);
        // deferred-value #{...} → ValueExpression（expectedType=String），getValue 得 Ada
        assertThat(body).contains("dv=[Ada]|type=String");
        // deferred-value 字面量 → 常量 ValueExpression
        assertThat(body).contains("dv=[literal]|type=String");
        // deferred-value 属性（rtexprvalue=false）使用 ${...} 立即求值表达式 → 翻译错误
        // （TCK negativeELDeferredValueValueTest）；rtexprvalue=true 的 Dynamic Attribute or Deferred
        // Expression 见 dynamicAttributeOrDeferredExpressionAcceptsImmediateAndDeferred。
        // deferred-method #{greeter.hello} → MethodExpression：invoke(ELContext, ["Ada"]) → "hi Ada"
        assertThat(body).contains("dm=[hi Ada]|name=[Ada]");
    }

    @Test
    void dynamicAttributeOrDeferredExpressionAcceptsImmediateAndDeferred() throws Exception {
        // JSP 3.1 §2.3.5（Table JSP.8-1）：TLD 同时声明 rtexprvalue=true + deferred-value 时，
        // ${...} / <%= %> 立即求值并按 Object 传给 setter，`#{...}` 仍传 ValueExpression。
        // JSTL 1.2 c.tld 的 c:set value / c:forEach items / c:forTokens items 即此形态。
        Map<String, String> files = new LinkedHashMap<>();
        files.put("dynamic.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="p2" uri="/p2tags" %><p2:dvalrt value="${param.n}" /><p2:dvalrt value="#{param.n}" /><p2:dvalrt value="literal" /><p2:dvalrt value="pre-${param.n}-post" />
                """);
        prepare(files);
        startServer(deferredOptions());

        HttpResponse<String> res = get("/dynamic.jsp?n=Ada");
        assertThat(res.statusCode()).isEqualTo(200);
        String body = text(res);
        assertThat(body).contains("dvr=[Ada]|kind=Immediate|type=String");
        assertThat(body).contains("dvr=[Ada]|kind=Deferred|type=Object");
        assertThat(body).contains("dvr=[literal]|kind=Deferred|type=Object");
        assertThat(body).contains("dvr=[pre-Ada-post]|kind=Immediate|type=String");
    }

    @Test
    void deferredCanBeDisabledExplicitly() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("deferred.jsp", deferredJsp());
        prepare(files);
        // 显式关闭 deferred（deferredEnabled=false；taglib 开启）→ #{} 立即求值（String）→ 无法喂给
        // ValueExpression setter → 500（配置开关仍可回退；默认已按规范启用）
        startServer(JspOptions.builder().development(true).taglibEnabled(true).deferredEnabled(false).build());
        HttpResponse<String> res = get("/deferred.jsp?n=Ada");
        assertThat(res.statusCode()).isEqualTo(500);
    }
}
