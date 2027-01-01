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
 * R4：EL 5.0 静态字段/方法访问 + ImportHandler × OWC JSP 集成回归。
 *
 * <p>覆盖（EL 5.0 / Jakarta Pages 3.1 语义，对齐 Tomcat 10.1 的 JSP EL 集成）：</p>
 * <ul>
 *   <li>java.lang 默认导入的静态字段/方法：{@code ${Integer.MAX_VALUE}}、{@code ${Long.MAX_VALUE}}、
 *       {@code ${Boolean.TRUE}}、{@code ${Integer.parseInt('42')}}、{@code ${Math.max(2, 3)}}；</li>
 *   <li>{@code <%@ page import %>}（类 / 通配包 / static 导入）→ {@code ImportHandler} → EL 静态访问；</li>
 *   <li>运行期 {@code ELContext.getImportHandler().importClass/importPackage} 仍可追加；</li>
 *   <li>JSP 3.1 隐含包 / interface 类名（如 {@code ${AsyncContext.ASYNC_CONTEXT_PATH}}）不 500（JSP:SPEC:35）；</li>
 *   <li>deferred 表达式（JSTL {@code c:set value="#{Integer.MAX_VALUE}"}、{@code ElEngine.valueExpression}）；</li>
 *   <li>tag 文件 {@code <%@ tag import %>}；</li>
 *   <li>{@code errorOnELNotFound} + 未定义标识符/原有 EL 行为回归；</li>
 *   <li>R5：{@code jsp.el.static-access.enabled=false} 关闭静态字段/方法 + ImportHandler 解析
 *       （静态访问按未解析 → 空串/NotFound；普通 EL/函数/bean/作用域/集合不受影响）。</li>
 * </ul>
 */
class ElStaticAccessTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private Path webappRoot;
    private Path workDir;

    /** java.lang 默认导入（EL 规范 ImportHandler 构造器）：静态字段/方法。 */
    private static final String DEFAULT_IMPORT_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" %>iMax=${Integer.MAX_VALUE}|lMax=${Long.MAX_VALUE}|bTrue=${Boolean.TRUE}|parse=${Integer.parseInt('42')}|max=${Math.max(2, 3)}|lmin=${Long.min(10, 3)}
            """;

    /** {@code <%@ page import %>}：类（含 fixture 静态字段/方法）、包、static 字段/方法 → EL。 */
    private static final String PAGE_IMPORT_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" import="owctest.el.ElAuditFixtures, java.time.Instant" %>greet=${ElAuditFixtures.GREETING}|shout=${ElAuditFixtures.shout('abc')}|epoch=${Instant.EPOCH}|iMax=${Integer.MAX_VALUE}
            """;

    /** static import：字段（${GREETING}/${PI}）与无前缀静态方法（${max(2, 7)}）。 */
    private static final String STATIC_IMPORT_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" import="static owctest.el.ElAuditFixtures.GREETING, static java.lang.Math.PI, static java.lang.Math.max" %>greet=${GREETING}|pi=${PI}|max=${max(2, 7)}
            """;

    /** 通配包 import：{@code java.util.*} → ImportHandler.importPackage → ${Collections...}。 */
    private static final String WILDCARD_IMPORT_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" import="java.util.*" %>coll=${Collections.emptyList().size()}|iMax=${Integer.MAX_VALUE}
            """;

    /** 运行期经 ELContext.getImportHandler() 追加 import（scriptlet 先于模板 EL 执行）。 */
    private static final String RUNTIME_IMPORT_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" %><% pageContext.getELContext().getImportHandler().importClass("owctest.el.ElAuditFixtures"); %>greet=${ElAuditFixtures.GREETING}|shout=${ElAuditFixtures.shout('run')}
            """;

    /** JSP 3.1 隐含包 / import 接口类：不抛 500（Tomcat 对齐：无法解析为静态访问目标的类名 → null/空串）。 */
    private static final String INTERFACE_IMPORT_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" import="java.util.List" %>implicit=[${AsyncContext.ASYNC_CONTEXT_PATH}|${PageContext.PAGE}|${HttpServletRequest.BASIC_AUTH}]|interface=[${List}]|iMax=[${Integer.MAX_VALUE}]
            """;

    /** errorOnELNotFound=true：静态访问仍正常；未定义标识符 → 500（交给 NotFoundResolver）。 */
    private static final String ERROR_ON_NOT_FOUND_OK_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" errorOnELNotFound="true" %>iMax=${Integer.MAX_VALUE}|parse=${Integer.parseInt('42')}
            """;

    private static final String ERROR_ON_NOT_FOUND_BAD_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" errorOnELNotFound="true" %>x=${undefinedIdentifier}
            """;

    /** deferred：JSTL c:set value="#{Integer.MAX_VALUE}"（VariableMapper）+ ElEngine ValueExpression。 */
    private static final String DEFERRED_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" import="jakarta.el.*,com.openweb.owc.jsp.el.*" %><%@ taglib prefix="c" uri="jakarta.tags.core" %><c:set var="maxv" value="#{Integer.MAX_VALUE}"/><%
              ValueExpression ve = ElEngine.valueExpression("#{Integer.parseInt('42') + 1}", pageContext, JspFunctions.EMPTY, Object.class);
              Object veValue = ve.getValue(pageContext.getELContext());
              pageContext.setAttribute("vev", String.valueOf(veValue));
            %>cset=${maxv}|ve=${vev}
            """;

    /** 原有 EL 语义回归（作用域变量/bean/列表/stream/未定义变量为空串/赋值）。 */
    private static final String ORIGINAL_EL_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" import="java.util.*,owctest.el.ElAuditFixtures.*" %><%
              pageContext.setAttribute("person", new Person("Ada", 37));
              pageContext.setAttribute("list", List.of("x", "y"));
              pageContext.setAttribute("num", 2);
            %>p=${person.name}|g=${person.greet('Hi')}|l=${list[1]}|e=${empty undefinedVar}|u=[${undefinedVar}]|a=${1 + 2}|s=${[1,2,3].stream().map(x -> x * 2).toList()}|n=${num = num + 1}|${num}
            """;

    /** tag 文件 {@code <%@ tag import %>}：tag 文件内 EL 静态访问调用页 import 的类。 */
    private static final String TAG_FILE = """
            <%@ tag body-content="scriptless" import="owctest.el.ElAuditFixtures" %>[tag:${ElAuditFixtures.GREETING}:${ElAuditFixtures.shout('tag')}]
            """;

    private static final String TAG_PAGE_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="st" tagdir="/WEB-INF/tags" %>page=${Integer.MAX_VALUE}|<st:staticTag/>
            """;

    /** R5：静态访问/导入类解析关闭时的页面（EL 函数仍来自 TLD，普通 EL 不受影响）。 */
    private static final String STATIC_OFF_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" import="java.util.*,owctest.el.ElAuditFixtures.*,java.time.Instant" %><%@ taglib prefix="au" uri="/audit" %><%
              pageContext.setAttribute("person", new Person("Ada", 37));
              pageContext.setAttribute("list", List.of("x", "y"));
              pageContext.setAttribute("map", Map.of("k", "v"));
              pageContext.setAttribute("num", 2);
            %>iMax=[${Integer.MAX_VALUE}]|parse=[${Integer.parseInt('42')}]|max=[${Math.max(2, 3)}]|long=[${Long.MAX_VALUE}]|greet=[${ElAuditFixtures.GREETING}]|epoch=[${Instant.EPOCH}]|bean=${person.name}|list=${list[1]}|map=${map.k}|arith=${1 + 2}|scope=${num}|fn=${au:shout('abc')}|empty=${empty undefinedVar}|assign=${num = num + 1}|${num}
            """;

    /** 关闭静态访问 + errorOnELNotFound=true：静态类名按既有 NotFound 语义 → 500。 */
    private static final String STATIC_OFF_ENOK_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" errorOnELNotFound="true" %>iMax=${Integer.MAX_VALUE}
            """;

    private static final String AUDIT_TLD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version>
              <short-name>au</short-name>
              <uri>/audit</uri>
              <function>
                <name>shout</name>
                <function-class>owctest.el.ElAuditFixtures</function-class>
                <function-signature>java.lang.String shout(java.lang.String)</function-signature>
              </function>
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

    private void start(Map<String, String> files, JspOptions options) throws Exception {
        webappRoot = tempDir.resolve("webapp");
        workDir = tempDir.resolve("work");
        Files.createDirectories(webappRoot);
        for (Map.Entry<String, String> e : files.entrySet()) {
            Path f = webappRoot.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue(), StandardCharsets.UTF_8);
        }
        // JSTL 3.0 实现由应用自带（test scope 夹具）；用于 deferred c:set + VariableMapper 端到端验证。
        copyJarToWebapp("jakarta.servlet.jsp.jstl.core.Config");
        copyJarToWebapp("org.apache.taglibs.standard.functions.Functions");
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

    private static JspOptions options(boolean deferred) {
        return options(deferred, true);
    }

    private static JspOptions options(boolean deferred, boolean staticAccess) {
        return JspOptions.builder().development(true).taglibEnabled(true)
                .deferredEnabled(deferred).staticAccessEnabled(staticAccess).build();
    }

    private void copyJarToWebapp(String className) throws Exception {
        Class<?> cls = Class.forName(className);
        Path src = Path.of(cls.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path dst = webappRoot.resolve("WEB-INF/lib").resolve(src.getFileName().toString());
        Files.createDirectories(dst.getParent());
        Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    // ------------------------------------------------------------------

    @Test
    void defaultJavaLangStaticFieldsAndMethodsWorkInJspEl() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("default.jsp", DEFAULT_IMPORT_JSP);
        start(files, options(false));

        HttpResponse<String> res = get("/default.jsp");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        assertThat(res.body().trim()).isEqualTo(
                "iMax=2147483647|lMax=9223372036854775807|bTrue=true|parse=42|max=3|lmin=3");
    }

    @Test
    void pageImportsAreAvailableToElStaticAccess() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("pageimport.jsp", PAGE_IMPORT_JSP);
        files.put("staticimport.jsp", STATIC_IMPORT_JSP);
        files.put("wildcard.jsp", WILDCARD_IMPORT_JSP);
        files.put("runtimeimport.jsp", RUNTIME_IMPORT_JSP);
        start(files, options(false));

        HttpResponse<String> page = get("/pageimport.jsp");
        assertThat(page.statusCode()).as(page.body()).isEqualTo(200);
        assertThat(page.body().trim()).isEqualTo(
                "greet=hello-static|shout=ABC!|epoch=1970-01-01T00:00:00Z|iMax=2147483647");

        HttpResponse<String> stat = get("/staticimport.jsp");
        assertThat(stat.statusCode()).as(stat.body()).isEqualTo(200);
        assertThat(stat.body().trim()).isEqualTo("greet=hello-static|pi=3.141592653589793|max=7");

        HttpResponse<String> wildcard = get("/wildcard.jsp");
        assertThat(wildcard.statusCode()).as(wildcard.body()).isEqualTo(200);
        assertThat(wildcard.body().trim()).isEqualTo("coll=0|iMax=2147483647");

        HttpResponse<String> runtime = get("/runtimeimport.jsp");
        assertThat(runtime.statusCode()).as(runtime.body()).isEqualTo(200);
        assertThat(runtime.body().trim()).isEqualTo("greet=hello-static|shout=RUN!");
    }

    @Test
    void implicitPackagesAndInterfaceImportsDoNotBreakElAndImportsResolveBeforeNotFound() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("implicit.jsp", INTERFACE_IMPORT_JSP);
        files.put("enok.jsp", ERROR_ON_NOT_FOUND_OK_JSP);
        files.put("enbad.jsp", ERROR_ON_NOT_FOUND_BAD_JSP);
        start(files, options(false));

        // JSP:SPEC:35（implicitImportTest）：jakarta.servlet.* / jsp.* / http.* 的接口名不解析 → 空串，不 500。
        HttpResponse<String> implicit = get("/implicit.jsp");
        assertThat(implicit.statusCode()).as(implicit.body()).isEqualTo(200);
        assertThat(implicit.body().trim()).isEqualTo("implicit=[||]|interface=[]|iMax=[2147483647]");

        // errorOnELNotFound=true：ImportResolver 先于 NotFoundResolver，静态访问照常；未定义标识符仍 500。
        HttpResponse<String> ok = get("/enok.jsp");
        assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
        assertThat(ok.body().trim()).isEqualTo("iMax=2147483647|parse=42");

        HttpResponse<String> bad = get("/enbad.jsp");
        assertThat(bad.statusCode()).as(bad.body()).isEqualTo(500);
    }

    @Test
    void deferredAndTemplateExpressionsSupportStaticAccess() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("deferred.jsp", DEFERRED_JSP);
        start(files, options(true));

        HttpResponse<String> res = get("/deferred.jsp");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        assertThat(res.body().trim()).isEqualTo("cset=2147483647|ve=43");
    }

    @Test
    void tagFileImportsAreAvailableToElStaticAccess() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags/staticTag.tag", TAG_FILE);
        files.put("tagpage.jsp", TAG_PAGE_JSP);
        start(files, options(false));

        HttpResponse<String> res = get("/tagpage.jsp");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        assertThat(res.body().trim()).isEqualTo("page=2147483647|[tag:hello-static:TAG!]");
    }

    // ------------------------------------------------------------------
    // R5：jsp.el.static-access.enabled=false（受信模板模型下的可选加固，非完整沙箱）
    // ------------------------------------------------------------------

    @Test
    void staticAccessCanBeDisabledWithoutBreakingRegularElBeansFunctionsOrExpressions() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/audit.tld", AUDIT_TLD);
        files.put("off.jsp", STATIC_OFF_JSP);
        files.put("off-enok.jsp", STATIC_OFF_ENOK_JSP);
        start(files, options(false, false));

        // 静态字段/方法、page import 的类、java.lang 默认导入 → 未解析（空串），不 500。
        HttpResponse<String> off = get("/off.jsp");
        assertThat(off.statusCode()).as(off.body()).isEqualTo(200);
        assertThat(off.body().trim()).isEqualTo(
                "iMax=[]|parse=[]|max=[]|long=[]|greet=[]|epoch=[]"
                        + "|bean=Ada|list=y|map=v|arith=3|scope=2|fn=ABC!|empty=true|assign=3|3");

        // 关闭静态访问后仍按既有 NotFound 语义：errorOnELNotFound=true → 未解析标识符 500。
        HttpResponse<String> enok = get("/off-enok.jsp");
        assertThat(enok.statusCode()).as(enok.body()).isEqualTo(500);
    }

    @Test
    void staticAccessIsEnabledByDefaultAndCanBeLeftUnset() throws Exception {
        // 不显式调用 staticAccessEnabled(...)：默认 true，保持 EL 5.0 静态访问 / Pages TCK 语义。
        Map<String, String> files = new LinkedHashMap<>();
        files.put("default.jsp", DEFAULT_IMPORT_JSP);
        start(files, JspOptions.builder().development(true).taglibEnabled(true).build());

        HttpResponse<String> res = get("/default.jsp");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        assertThat(res.body().trim()).isEqualTo(
                "iMax=2147483647|lMax=9223372036854775807|bTrue=true|parse=42|max=3|lmin=3");
        assertThat(JspOptions.defaults().staticAccessEnabled()).isTrue();
    }

    @Test
    void existingElBehaviorIsUnchangedByStaticAccessSupport() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("original.jsp", ORIGINAL_EL_JSP);
        start(files, options(false));

        HttpResponse<String> res = get("/original.jsp");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        assertThat(res.body().trim()).isEqualTo(
                "p=Ada|g=hi Hi from Ada|l=y|e=true|u=[]|a=3|s=[2, 4, 6]|n=3|3");
    }
}
