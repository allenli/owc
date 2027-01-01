package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.OutputStream;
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
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.jsp.JspOptions;
import com.openweb.owc.jsp.JspServlet;

/**
 * Phase 9（P1）JSP taglib 端到端测试：TLD/自定义标签/EL 函数/标准动作/JSTL/安全边界。
 *
 * <p>taglib 测试用自定义标签类在 {@code owctest.tags}（test 源码，父加载器可见）；JSTL 3.0.1 真实实现在
 * 测试时拷入临时 webapp 的 WEB-INF/lib（验证 jar 内 META-INF/*.tld 发现与 JSTL 机制）。</p>
 */
class JspTaglibIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private Path webappRoot;
    private Path workDir;

    private static final String MY_TAGS_TLD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version>
              <short-name>mt</short-name>
              <uri>/mytags</uri>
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
                <name>if</name>
                <tag-class>owctest.tags.TestTags$IfTag</tag-class>
                <body-content>scriptless</body-content>
                <attribute><name>test</name><required>true</required><rtexprvalue>true</rtexprvalue><type>boolean</type></attribute>
              </tag>
              <tag>
                <name>repeat</name>
                <tag-class>owctest.tags.TestTags$RepeatTag</tag-class>
                <body-content>scriptless</body-content>
                <attribute><name>count</name><required>true</required><rtexprvalue>true</rtexprvalue><type>int</type></attribute>
              </tag>
              <tag>
                <name>skip</name>
                <tag-class>owctest.tags.TestTags$SkipPageTag</tag-class>
                <body-content>empty</body-content>
              </tag>
              <tag>
                <name>dyn</name>
                <tag-class>owctest.tags.TestTags$DynTag</tag-class>
                <body-content>empty</body-content>
                <dynamic-attributes>true</dynamic-attributes>
              </tag>
              <tag>
                <name>parent</name>
                <tag-class>owctest.tags.TestTags$ParentCheckTag</tag-class>
                <body-content>empty</body-content>
              </tag>
              <function>
                <name>shout</name>
                <function-class>owctest.tags.TestFunctions</function-class>
                <function-signature>java.lang.String shout(java.lang.String)</function-signature>
              </function>
              <function>
                <name>add</name>
                <function-class>owctest.tags.TestFunctions</function-class>
                <function-signature>int add(int, int)</function-signature>
              </function>
              <tag>
                <name>tcf</name>
                <tag-class>owctest.tags.Pages31Tags$TcfTag</tag-class>
                <body-content>JSP</body-content>
                <attribute><name>location</name><required>false</required><rtexprvalue>true</rtexprvalue></attribute>
              </tag>
              <tag>
                <name>thrower</name>
                <tag-class>owctest.tags.Pages31Tags$ThrowTag</tag-class>
                <body-content>empty</body-content>
              </tag>
              <tag>
                <name>probe</name>
                <tag-class>owctest.tags.Pages31Tags$BodyProbeTag</tag-class>
                <body-content>JSP</body-content>
                <attribute><name>x</name><required>false</required><rtexprvalue>true</rtexprvalue></attribute>
              </tag>
              <tag>
                <name>capture</name>
                <tag-class>owctest.tags.Pages31Tags$BodySinkTag</tag-class>
                <body-content>JSP</body-content>
              </tag>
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
            Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
        }
        if (!files.containsKey("WEB-INF/mytags.tld")) {
            Path tld = webappRoot.resolve("WEB-INF/mytags.tld");
            Files.createDirectories(tld.getParent());
            Files.writeString(tld, MY_TAGS_TLD, StandardCharsets.UTF_8);
        }
    }

    private void startServer(JspOptions options) throws Exception {
        server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("base"))
                .port(0)
                .context(ctx -> ctx.addWelcomeFile("index.jsp"))
                .webapp(ctx -> {
                    JspServlet jsp = new JspServlet(webappRoot, workDir, options);
                    ctx.addServlet("jsp", jsp).addMapping("*.jsp");
                    ctx.addServlet("jspx", new JspServlet(webappRoot, workDir, options)).addMapping("*.jspx");
                })
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private JspOptions taglibOptions() {
        return JspOptions.builder().development(true).taglibEnabled(true).build();
    }

    private void start(Map<String, String> files) throws Exception {
        prepare(files);
        startServer(taglibOptions());
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private void copyJarToWebapp(String className) throws Exception {
        Class<?> cls = Class.forName(className);
        Path src = Path.of(cls.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path dst = webappRoot.resolve("WEB-INF/lib").resolve(src.getFileName().toString());
        Files.createDirectories(dst.getParent());
        Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void writeJar(Path jar, Map<String, String> entries) throws IOException {
        Files.createDirectories(jar.getParent());
        try (OutputStream os = Files.newOutputStream(jar); ZipOutputStream zos = new ZipOutputStream(os)) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
    }

    // ------------------------------------------------------------------
    // 自定义标签 + EL 函数 + 方法调用
    // ------------------------------------------------------------------

    @Test
    void rendersCustomTagsElFunctionsMethodCallsAndStandardTagSemantics() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("page.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="mt" uri="/mytags" %>echo=<mt:echo value="hello"/>|fn=${mt:shout('abc')}|m=${param.who.toUpperCase()}|if=<mt:if test="${1 < 2}">YES</mt:if>|no=<mt:if test="${1 > 2}">NO</mt:if>|wrap=<mt:wrap>[${param.who}]</mt:wrap>|rep=<mt:repeat count="${2}">R</mt:repeat>|add=${mt:add(2, 3)}|sc=<mt:if test="${1 == 1}"><% out.print("SC"); %></mt:if>|dyn=<mt:dyn foo="bar" num="${7}"/>|parent=<mt:wrap><mt:parent/></mt:wrap>
                """);
        files.put("skip.jsp", "<%@ taglib prefix=\"mt\" uri=\"/mytags\" %>before<mt:skip/>after");
        start(files);

        HttpResponse<String> res = get("/page.jsp?who=bob");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body())
                .contains("echo=hello|")
                .contains("fn=ABC!|")
                .contains("m=BOB|")
                .contains("if=YES|")
                .contains("no=|")
                .contains("wrap=<b>[bob]</b>|")
                .contains("rep=RR|")
                .contains("add=5|")
                .contains("sc=SC|")
                .contains("dyn=dyn:foo=bar;num=7;|")
                .contains("parent=<b>parent=WrapTag</b>");

        HttpResponse<String> skip = get("/skip.jsp");
        assertThat(skip.statusCode()).isEqualTo(200);
        assertThat(skip.body()).isEqualTo("before");
    }

    // ------------------------------------------------------------------
    // TLD 来自 jar 内 META-INF + web.xml <jsp-config><taglib> 映射
    // ------------------------------------------------------------------

    @Test
    void resolvesTaglibFromJarMetaInfAndWebXmlMappingViaDeployer() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/web.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <jsp-config>
                    <taglib>
                      <taglib-uri>/wxtags</taglib-uri>
                      <taglib-location>/META-INF/mytags.tld</taglib-location>
                    </taglib>
                  </jsp-config>
                </web-app>
                """);
        files.put("mapped.jsp", "<%@ taglib prefix=\"mt\" uri=\"/wxtags\" %><mt:echo value=\"from-jar-via-webxml\"/>");
        files.put("direct.jsp", "<%@ taglib prefix=\"mt\" uri=\"/mytags\" %><mt:echo value=\"from-jar-uri\"/>");

        // 走完整部署链路：.deploy(appBase) → HostDeployer 解析 web.xml <jsp-config> → 自动注册 JspServlet（配置 jspOptions）
        Path baseDir = tempDir.resolve("base");
        Path appBase = baseDir.resolve("apps");
        Path app = appBase.resolve("tagapp");
        for (Map.Entry<String, String> e : files.entrySet()) {
            Path f = app.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue(), StandardCharsets.UTF_8);
        }
        writeJar(app.resolve("WEB-INF/lib/owc-test-tags.jar"), Map.of("META-INF/mytags.tld", MY_TAGS_TLD));
        DeployerConfig cfg = DeployerConfig.builder().scanIntervalMs(100)
                .jspOptions(JspOptions.builder().development(true).taglibEnabled(true).build())
                .build();
        server = OwcServerBuilder.create().baseDir(baseDir).port(0).deploy(appBase).deployerConfig(cfg).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();

        HttpResponse<String> mapped = get("/tagapp/mapped.jsp");
        assertThat(mapped.statusCode()).isEqualTo(200);
        assertThat(mapped.body()).isEqualTo("from-jar-via-webxml");

        HttpResponse<String> direct = get("/tagapp/direct.jsp");
        assertThat(direct.statusCode()).isEqualTo(200);
        assertThat(direct.body()).isEqualTo("from-jar-uri");
    }

    // ------------------------------------------------------------------
    // JSTL 3.x（应用自带 jar）：core/functions/fmt + c:out 默认转义
    // ------------------------------------------------------------------

    @Test
    void jstlCoreFunctionsFmtWorkAndCOutEscapesByDefault() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("jstl.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="c" uri="jakarta.tags.core" %><%@ taglib prefix="fn" uri="jakarta.tags.functions" %><%@ taglib prefix="fmt" uri="jakarta.tags.fmt" %>out=<c:out value="${param.x}"/>|if=<c:if test="${param.x != null}">Y</c:if>|for=<c:forEach var="i" begin="1" end="3">${i}</c:forEach>|fn=${fn:length('abcd')}/${fn:toUpperCase('ab')}|num=<fmt:formatNumber value="1234.5" pattern="0.0"/>
                """);
        files.put("jstl-old.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %><%@ taglib prefix="fn" uri="http://java.sun.com/jsp/jstl/functions" %>old=<c:out value="${param.x}"/>|len=${fn:length('xyz')}
                """);
        prepare(files);
        copyJarToWebapp("jakarta.servlet.jsp.jstl.core.Config");
        copyJarToWebapp("org.apache.taglibs.standard.functions.Functions");
        startServer(taglibOptions());

        HttpResponse<String> res = get("/jstl.jsp?x=%3Cscript%3Ealert(1)%3C/script%3E");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body())
                .contains("out=&lt;script&gt;alert(1)&lt;/script&gt;|")
                .doesNotContain("<script>")
                .contains("if=Y|")
                .contains("for=123|")
                .contains("fn=4/AB|")
                .contains("num=1234.5");

        HttpResponse<String> old = get("/jstl-old.jsp?x=Q");
        assertThat(old.statusCode()).isEqualTo(200);
        assertThat(old.body()).contains("old=Q|len=3");
    }

    // ------------------------------------------------------------------
    // 标准动作：jsp:include（含 jsp:param，相对路径）、jsp:forward、jsp:useBean
    // ------------------------------------------------------------------

    @Test
    void standardActionsIncludeWithParamsForwardAndUseBean() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("frag.jsp", "FRAG(${param.x})");
        files.put("inc.jsp", "A<jsp:include page=\"frag.jsp\"><jsp:param name=\"x\" value=\"9\"/></jsp:include>B");
        files.put("fwd.jsp", "pre<jsp:forward page=\"frag.jsp?x=7\"/>post");
        files.put("bean.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><% request.setAttribute("entity", "hello-bean"); %><jsp:useBean id="entity" type="java.lang.String" scope="request"/>bean=${entity}|<jsp:useBean id="now" class="java.util.Date" scope="page"/>date=${now.time > 0}
                """);
        start(files);

        HttpResponse<String> inc = get("/inc.jsp");
        assertThat(inc.statusCode()).isEqualTo(200);
        assertThat(inc.body()).isEqualTo("AFRAG(9)B");

        HttpResponse<String> fwd = get("/fwd.jsp");
        assertThat(fwd.statusCode()).isEqualTo(200);
        assertThat(fwd.body()).isEqualTo("FRAG(7)");

        HttpResponse<String> bean = get("/bean.jsp");
        assertThat(bean.statusCode()).isEqualTo(200);
        assertThat(bean.body()).contains("bean=hello-bean|date=true");
    }

    @Test
    void jspIncludeInsideBufferedBodyTagWritesIntoBodyContent() throws Exception {
        // BodyTag EVAL_BODY_BUFFERED 期间 pageContext.getOut() 是 BodyContent：<jsp:include> 的输出必须进入
        // 该 BodyContent（可被标签重写/重复写出），不能绕过它直写 response（否则顺序错乱/内容丢失）。
        Map<String, String> files = new LinkedHashMap<>();
        files.put("frag.jsp", "FRAG");
        files.put("bodyinc.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "<%@ taglib prefix=\"mt\" uri=\"/mytags\" %>[<mt:repeat count=\"1\">"
                + "A<jsp:include page=\"/frag.jsp\"/>B</mt:repeat>]");
        files.put("bodyincflush.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "<%@ taglib prefix=\"mt\" uri=\"/mytags\" %>[<mt:repeat count=\"1\">"
                + "A<jsp:include page=\"/frag.jsp\" flush=\"true\"/>B</mt:repeat>]");
        start(files);

        HttpResponse<String> r = get("/bodyinc.jsp");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("[AFRAGB]");

        HttpResponse<String> rf = get("/bodyincflush.jsp");
        assertThat(rf.statusCode()).as(rf.body()).isEqualTo(200);
        assertThat(rf.body()).isEqualTo("[AFRAGB]");
    }

    @Test
    void pageContextIncludeFlushTrueCommitsResponse() throws Exception {
        // R7 回归（TCK pageContextIncludeFlushTrueTest）：top-level PageContext.include(path, true) 后
        // response 必须已提交；后续 res.sendError 应抛 IllegalStateException（而非把 500 写入响应）。
        Map<String, String> files = new LinkedHashMap<>();
        files.put("frag.jsp", "FRAG");
        files.put("flushcommit.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "<% try { pageContext.include(\"/frag.jsp\", true);"
                + " response.sendError(500, \"NOT-FLUSHED\"); }"
                + " catch (IllegalStateException e) { out.print(\"COMMITTED\"); } %>");
        start(files);

        HttpResponse<String> r = get("/flushcommit.jsp");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).as(r.body()).contains("FRAG").contains("COMMITTED");
    }

    @Test
    void elFindAttributeAndRemoveAttributeAfterSessionInvalidateAreTolerated() throws Exception {
        // 页面内 session.invalidate() 之后：findAttribute（${appVar}/${undefinedVar}）必须跳过失效会话继续
        // 查 application / 按未解析处理；removeAttribute(name) 也不能因失效会话抛 IllegalStateException。
        Map<String, String> files = new LinkedHashMap<>();
        files.put("inval.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "<% application.setAttribute(\"appVar\", \"APP\"); session.invalidate();"
                + " pageContext.removeAttribute(\"nope\"); %>[${appVar}][${undefinedVar}]");
        start(files);

        HttpResponse<String> r = get("/inval.jsp");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("[APP][]");
    }

    @Test
    void tagFileAtEndVariableNotSetRemovesCallerPageAttribute() throws Exception {
        // JSP 3.1 §JSP.7.1.3 tag→page 同步：AT_BEGIN/AT_END 变量 T 在 tag 文件内不存在时，若调用页
        // page scope 存在同名 P，必须在标签结束时移除 P（即使 tag 文件从未触碰过变量）。
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags/untouched.tag",
                "<%@ tag body-content=\"empty\" %><%@ variable name-given=\"x\" scope=\"AT_END\" %>NOP");
        files.put("atend.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "<%@ taglib prefix=\"t\" tagdir=\"/WEB-INF/tags\" %>"
                + "<% pageContext.setAttribute(\"x\", \"OLD\"); %>[<t:untouched/>]x=<%= pageContext.getAttribute(\"x\") %>");
        start(files);

        HttpResponse<String> r = get("/atend.jsp");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("[NOP]x=null");
    }

    @Test
    void tagFileSetAttributeNullRemovesOnlyPageScope() throws Exception {
        // JSP 3.1 JspContext.setAttribute(name, null) 等价于 removeAttribute(name, PAGE_SCOPE)；
        // tag 文件不能连调用页共享的 request/session 同名属性一起移除。
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags/clearpage.tag",
                "<%@ tag body-content=\"empty\" %><% jspContext.setAttribute(\"x\", null); %>");
        files.put("clear.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "<%@ taglib prefix=\"t\" tagdir=\"/WEB-INF/tags\" %>"
                + "<% request.setAttribute(\"x\", \"REQ\"); session.setAttribute(\"x\", \"SES\"); %>"
                + "[<t:clearpage/>]req=<%= request.getAttribute(\"x\") %>|ses=<%= session.getAttribute(\"x\") %>");
        start(files);

        HttpResponse<String> r = get("/clear.jsp");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("[]req=REQ|ses=SES");
    }

    // ------------------------------------------------------------------
    // 安全：XXE / 穿越 / 远程 URI / 禁止命名空间 / 未声明属性 / 必填缺失
    // ------------------------------------------------------------------

    @Test
    void rejectsXxeTraversalRemoteUriForbiddenNamespacesAndBadAttributes() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/xxe.tld", """
                <?xml version="1.0"?>
                <!DOCTYPE taglib [
                  <!ENTITY xxe SYSTEM "file:///etc/passwd">
                ]>
                <taglib><tlib-version>1.0</tlib-version><uri>/xxe</uri>
                  <tag><name>t</name><tag-class>owctest.tags.TestTags$EchoTag</tag-class></tag>
                </taglib>
                """);
        files.put("WEB-INF/badtag.tld", """
                <?xml version="1.0"?>
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <tlib-version>1.0</tlib-version><uri>/badtag</uri>
                  <tag><name>t</name><tag-class>com.openweb.owc.jsp.JspOptions</tag-class></tag>
                </taglib>
                """);
        files.put("WEB-INF/badfn.tld", """
                <?xml version="1.0"?>
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <tlib-version>1.0</tlib-version><uri>/badfn</uri>
                  <function><name>getRuntime</name><function-class>java.lang.Runtime</function-class>
                    <function-signature>java.lang.Runtime getRuntime()</function-signature></function>
                </taglib>
                """);
        files.put("WEB-INF/web.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <jsp-config>
                    <taglib>
                      <taglib-uri>/evil</taglib-uri>
                      <taglib-location>/../secret.tld</taglib-location>
                    </taglib>
                  </jsp-config>
                </web-app>
                """);
        files.put("xxe.jsp", "<%@ taglib prefix=\"x\" uri=\"/xxe\" %><x:t value=\"1\"/>");
        files.put("remote.jsp", "<%@ taglib prefix=\"r\" uri=\"http://127.0.0.1:9/remote.tld\" %>R");
        files.put("evil.jsp", "<%@ taglib prefix=\"e\" uri=\"/evil\" %>E");
        files.put("badtag.jsp", "<%@ taglib prefix=\"b\" uri=\"/badtag\" %><b:t/>");
        files.put("badfn.jsp", "<%@ taglib prefix=\"bf\" uri=\"/badfn\" %>${bf:getRuntime()}");
        files.put("unknownattr.jsp", "<%@ taglib prefix=\"mt\" uri=\"/mytags\" %><mt:echo value=\"x\" bogus=\"y\"/>");
        files.put("missingattr.jsp", "<%@ taglib prefix=\"mt\" uri=\"/mytags\" %><mt:echo/>");
        files.put("unknowntag.jsp", "<%@ taglib prefix=\"mt\" uri=\"/mytags\" %><mt:nope/>");
        start(files);

        for (String p : new String[] {"/xxe.jsp", "/remote.jsp", "/evil.jsp", "/badtag.jsp", "/badfn.jsp",
                "/unknownattr.jsp", "/missingattr.jsp", "/unknowntag.jsp"}) {
            HttpResponse<String> r = get(p);
            assertThat(r.statusCode()).as("path " + p).isEqualTo(500);
            assertThat(r.body()).as("path " + p + " must not leak /etc/passwd").doesNotContain("root:");
        }
    }

    // ------------------------------------------------------------------
    // 限额：body 缓冲上限（max-body-bytes）→ 500
    // ------------------------------------------------------------------

    @Test
    void enforcesMaxBodyBytesLimit() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        // 用 BodyTag（mt:repeat → EVAL_BODY_BUFFERED，缓冲受 max-body-bytes 限额）；SimpleTag body 是直写 out 不缓冲
        files.put("bigbody.jsp", "<%@ taglib prefix=\"mt\" uri=\"/mytags\" %><mt:repeat count=\"1\">"
                + "X".repeat(200) + "</mt:repeat>");
        prepare(files);
        startServer(JspOptions.builder().development(true).taglibEnabled(true).maxBodyBytes(64).build());

        HttpResponse<String> r = get("/bigbody.jsp");
        assertThat(r.statusCode()).isEqualTo(500);
    }

    // ------------------------------------------------------------------
    // 兼容：taglib.enabled 默认 true（R5 起）；显式 false 保持 0.8.x 行为（taglib 指令忽略、标签当文本）
    // ------------------------------------------------------------------

    @Test
    void taglibDisabledKeepsLegacyBehavior() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("legacy.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="mt" uri="/mytags" %><mt:if test="${1 < 2}">YES</mt:if>
                """);
        prepare(files);
        startServer(JspOptions.builder().development(true).taglibEnabled(false).build());

        HttpResponse<String> r = get("/legacy.jsp");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("<mt:if test=\"true\">YES</mt:if>");
    }

    @Test
    void taglibEnabledByDefaultRendersCustomTagsFunctionsAndStaticEl() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("default.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="mt" uri="/mytags" %>echo=<mt:echo value="on-by-default"/>|fn=${mt:shout('abc')}|iMax=${Integer.MAX_VALUE}
                """);
        prepare(files);
        // R5：不显式调用 taglibEnabled(...) → 默认 true（TLD/自定义标签/EL 函数/静态 EL 均生效）。
        assertThat(JspOptions.defaults().taglibEnabled()).isTrue();
        startServer(JspOptions.builder().development(true).build());

        HttpResponse<String> r = get("/default.jsp");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("echo=on-by-default|fn=ABC!|iMax=2147483647");
    }

    // ------------------------------------------------------------------
    // 翻译错误细节：未声明前缀的标签当作文本（规范外兼容）不报错，避免破坏普通文本
    // ------------------------------------------------------------------

    @Test
    void unknownTaglibUriFailsAtTranslation() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("bad.jsp", "<%@ taglib prefix=\"zz\" uri=\"/no-such-taglib\" %>x");
        start(files);
        assertThat(get("/bad.jsp").statusCode()).isEqualTo(500);
    }

    // ------------------------------------------------------------------
    // Pages 3.1 R3 回归：TryCatchFinally 生命周期 / 纯空白 body / XML tagdependent / 相对 URI / JAR TLD /
    // TLD <listener> / null fragment
    // ------------------------------------------------------------------

    @Test
    void tryCatchFinallyAndWhitespaceOnlyBodyTagSemantics() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("tcf.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="mt" uri="/mytags" %><% try { %><mt:tcf location="attribute"/><% } catch (Throwable t) { } %><mt:tcf location="doStartTag"/><mt:tcf location="doEndTag"/><mt:tcf location="doInitBody">
                </mt:tcf><mt:tcf location="doAfterBody">
                </mt:tcf><mt:tcf location="body"><mt:thrower/></mt:tcf>c=${tcfCatch}|f=${tcfFinally}
                """);
        files.put("probe.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="mt" uri="/mytags" %><mt:probe/>=${probe}|<mt:probe></mt:probe>=${probe}|<mt:probe>
                </mt:probe>=${probe}|<mt:probe><jsp:attribute name="x">v</jsp:attribute></mt:probe>=${probe}|<mt:probe><jsp:body/></mt:probe>=${probe}|<mt:probe><jsp:body></jsp:body></mt:probe>=${probe}
                """);
        start(files);

        HttpResponse<String> tcf = get("/tcf.jsp");
        assertThat(tcf.statusCode()).isEqualTo(200);
        // doStartTag/doEndTag/doInitBody/doAfterBody/body 均 doCatch + doFinally；setter 阶段（attribute）两者都不调用
        assertThat(tcf.body()).contains(
                "c=[doStartTag, doEndTag, doInitBody, doAfterBody, body]|f=[doStartTag, doEndTag, doInitBody, doAfterBody, body]");

        HttpResponse<String> probe = get("/probe.jsp");
        assertThat(probe.statusCode()).isEqualTo(200);
        // 空标签（自闭合 / 空体）不调用 setBodyContent/doInitBody/doAfterBody；纯空白 body 必须调用
        assertThat(probe.body()).contains("=[doStartTag, doEndTag]|=[doStartTag, doEndTag]|")
                .contains("=[doStartTag, setBodyContent, doInitBody, doAfterBody, doEndTag]");
        // 仅 <jsp:attribute>、<jsp:body/>、<jsp:body></jsp:body> 均为空 body（TCK jspBodyEmptyBodyTest）
        assertThat(probe.body()).contains("|=[doStartTag, doEndTag]|=[doStartTag, doEndTag]|=[doStartTag, doEndTag]");
    }

    @Test
    void bufferedBodyReadInDoEndTagIsNotLeakedToPage() throws Exception {
        // LegacyApp 8.5.7.2 适配（2026-12-28）：Struts <s:include><s:param>…</s:param></s:include> 等
        // BodyTag 在 doEndTag 才通过 getBodyContent().getString() 读取 body 作参数；JSP 3.1/Jasper
        // 语义下 EVAL_BODY_BUFFERED 的 body 只能由标签自行 writeOut，未写回不得自动输出到页面。
        // 此前 OWC 在 doEndTag 前“未消费兜底 writeOut”，把 s:param 的值（project/baseInfo/entityId）
        // 漏到页面；本用例锁定修复。
        Map<String, String> files = new LinkedHashMap<>();
        files.put("capture.jsp", """
                <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="mt" uri="/mytags" %>[<mt:capture>SECRET</mt:capture>]cap=${capturedBody}[]<mt:capture>${param.who}</mt:capture>who=${capturedBody}
                """);
        start(files);

        HttpResponse<String> r = get("/capture.jsp?who=Alice");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("[]cap=SECRET[]who=Alice\n");
    }

    @Test
    void xmlTagDependentBodyIsPassedVerbatim() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tagdep.tld", """
                <?xml version="1.0" encoding="UTF-8"?>
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <tlib-version>1.0</tlib-version><short-name>tagdep</short-name><uri>/tagdep</uri>
                  <tag>
                    <name>echo</name>
                    <tag-class>owctest.tags.Pages31Tags$TagdepEchoTag</tag-class>
                    <body-content>tagdependent</body-content>
                    <attribute><name>value</name><required>false</required><rtexprvalue>true</rtexprvalue></attribute>
                  </tag>
                </taglib>
                """);
        files.put("tdep.jspx", """
                <?xml version="1.0"?>
                <html xmlns:jsp="http://java.sun.com/JSP/Page" xmlns:td="/tagdep"><jsp:output omit-xml-declaration="yes"/><td:echo value="${2 * 3}"><jsp:scriptlet>out.println("BODY");</jsp:scriptlet>${1+1}<jsp:useBean id="d" class="java.util.Date"/></td:echo>|<td:echo><jsp:attribute name="value">${2 * 3}</jsp:attribute><jsp:body>B-${1+1}<jsp:scriptlet>out.println("B2");</jsp:scriptlet></jsp:body></td:echo></html>
                """);
        start(files);

        HttpResponse<String> r = get("/tdep.jspx");
        assertThat(r.statusCode()).isEqualTo(200);
        // tagdependent body 原文逐字传递：<jsp:scriptlet>/<jsp:useBean> 不执行、EL 不求值；attribute 正常求值
        assertThat(r.body()).contains("<jsp:scriptlet>out.println(\"BODY\");</jsp:scriptlet>")
                .contains("${1+1}").contains("<jsp:useBean id=\"d\" class=\"java.util.Date\"/>")
                .contains("|ATTR=6")
                .contains("B-${1+1}<jsp:scriptlet>out.println(\"B2\");</jsp:scriptlet>");
        assertThat(r.body()).doesNotContain("<%");
    }

    @Test
    void relativeTaglibUriJarTldAndNullFragmentSemantics() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        String relTld = """
                <?xml version="1.0" encoding="UTF-8"?>
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <tlib-version>1.0</tlib-version><short-name>rel</short-name><uri>/reltags</uri>
                  <tag>
                    <name>echo</name>
                    <tag-class>owctest.tags.TestTags$EchoTag</tag-class>
                    <body-content>empty</body-content>
                    <attribute><name>value</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
                  </tag>
                </taglib>
                """;
        files.put("WEB-INF/rel.tld", relTld);
        files.put("sub/rel.jsp", "<%@ taglib prefix=\"r\" uri=\"../WEB-INF/rel.tld\" %><r:echo value=\"rel\"/>");
        files.put("rootrel.jsp", "<%@ taglib prefix=\"r\" uri=\"WEB-INF/rel.tld\" %><r:echo value=\"root\"/>");
        files.put("j11.jsp", "<%@ taglib prefix=\"j\" uri=\"/WEB-INF/lib/j11taglib.jar\" %><j:echo value=\"j11\"/>");
        files.put("WEB-INF/tags/fragnull.tag",
                "<%@ attribute name=\"frag\" fragment=\"true\" %>BEGIN<jsp:invoke fragment=\"frag\"/>END");
        files.put("fragnull.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %><%@ taglib prefix=\"t\" tagdir=\"/WEB-INF/tags\" %><t:fragnull/>");
        // <jsp:invoke> 在 JSP 页面（非 tag 文件）中是翻译期错误（TCK jspInvokeUsageContextTest）
        files.put("badinvoke.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %><jsp:invoke fragment=\"nonexisting\"/>");
        prepare(files);
        // JSP 1.1 兼容：uri 直接指向 WEB-INF/lib 的 JAR → 读取 META-INF/taglib.tld（无 <uri>）
        writeJar(webappRoot.resolve("WEB-INF/lib/j11taglib.jar"),
                Map.of("META-INF/taglib.tld", relTld.replace("<uri>/reltags</uri>", "")));
        startServer(taglibOptions());

        assertThat(get("/sub/rel.jsp").statusCode()).isEqualTo(200);
        assertThat(get("/sub/rel.jsp").body()).isEqualTo("rel");
        assertThat(get("/rootrel.jsp").body()).isEqualTo("root");
        HttpResponse<String> j11 = get("/j11.jsp");
        assertThat(j11.statusCode()).isEqualTo(200);
        assertThat(j11.body()).isEqualTo("j11");
        // fragment 属性未提供 → <jsp:invoke> 视为不产生输出的 fragment（不再 500）
        HttpResponse<String> fn = get("/fragnull.jsp");
        assertThat(fn.statusCode()).isEqualTo(200);
        assertThat(fn.body().trim()).isEqualTo("BEGINEND");
        assertThat(get("/badinvoke.jsp").statusCode()).isEqualTo(500);
    }

    @Test
    void tldListenerIsRegisteredAsHttpSessionListener() throws Exception {
        Path baseDir = tempDir.resolve("base");
        Path appBase = baseDir.resolve("apps");
        Path app = appBase.resolve("listenapp");
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/listen.tld", """
                <?xml version="1.0" encoding="UTF-8"?>
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <tlib-version>1.0</tlib-version><short-name>listen</short-name><uri>/listentags</uri>
                  <listener><listener-class>owctest.tags.Pages31Tags$TldSessionListener</listener-class></listener>
                  <tag>
                    <name>echo</name>
                    <tag-class>owctest.tags.TestTags$EchoTag</tag-class>
                    <body-content>empty</body-content>
                    <attribute><name>value</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
                  </tag>
                </taglib>
                """);
        files.put("l.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>${sessionScope['tld.session.created']}");
        for (Map.Entry<String, String> e : files.entrySet()) {
            Path f = app.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue(), StandardCharsets.UTF_8);
        }
        DeployerConfig cfg = DeployerConfig.builder().scanIntervalMs(100)
                .jspOptions(JspOptions.builder().development(true).taglibEnabled(true).build()).build();
        server = OwcServerBuilder.create().baseDir(baseDir).port(0).deploy(appBase).deployerConfig(cfg).start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();

        HttpResponse<String> r = get("/listenapp/l.jsp");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("session created by TLD listener");
    }
}
