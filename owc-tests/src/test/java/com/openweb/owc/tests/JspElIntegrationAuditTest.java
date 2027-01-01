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
 * EL 5.0 × OWC JSP 集成完整性审计测试（2026-12-26）。
 *
 * <p>EL TCK 350/350 只证明 Expressly 5.0.0（实现级）；本类核对 OWC 自研集成面：
 * 运行时可见性/ExpressionFactory 发现、JspElContext 的 ELResolver/FunctionMapper/VariableMapper、
 * 隐式对象、Bean/Map/List/Array/ResourceBundle/Stream resolver、lambda/赋值/方法调用、
 * TLD {@code <function>}、JSTL deferred {@code c:set} 的 VariableMapper 共享，以及
 * EL 5.0 静态字段/方法访问（{@code StaticFieldELResolver} + {@code ImportHandler}，R4 起启用；
 * 原「按设计禁用」边界已移除，详见 {@code ElStaticAccessTest}）。</p>
 */
class JspElIntegrationAuditTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private Path webappRoot;
    private Path workDir;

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

    /** 运行时/ELContext 接缝：EL API 5.0.1 可见、ExpressionFactory 发现、函数/变量映射器、ELProcessor。 */
    private static final String SEAMS_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" import="jakarta.el.*,org.glassfish.expressly.ExpressionFactoryImpl,owctest.el.ElAuditFixtures.*" %><%@ taglib prefix="au" uri="/audit" %><%
              pageContext.setAttribute("p", "PV");
              ExpressionFactory ef = ExpressionFactory.newInstance();
              pageContext.setAttribute("ef", ef.getClass().getName());
              pageContext.setAttribute("efExpressly", String.valueOf(ef instanceof ExpressionFactoryImpl));
              pageContext.setAttribute("apiVersion", String.valueOf(ExpressionFactory.class.getPackage().getImplementationVersion()));
              pageContext.setAttribute("implVersion", String.valueOf(ExpressionFactoryImpl.class.getPackage().getImplementationVersion()));
              ELContext ctx = pageContext.getELContext();
              pageContext.setAttribute("ctxClass", ctx.getClass().getName());
              pageContext.setAttribute("sameCtx", String.valueOf(ctx == pageContext.getELContext()));
              pageContext.setAttribute("resolver", String.valueOf(ctx.getELResolver() != null));
              pageContext.setAttribute("fn", String.valueOf(ctx.getFunctionMapper().resolveFunction("au", "shout")));
              pageContext.setAttribute("vm", String.valueOf(ctx.getVariableMapper() != null));
              pageContext.setAttribute("ctxPage", String.valueOf(ctx.getContext(jakarta.servlet.jsp.PageContext.class) == pageContext));
              pageContext.setAttribute("ctxJsp", String.valueOf(ctx.getContext(jakarta.servlet.jsp.JspContext.class) == pageContext));
              ValueExpression ve = ef.createValueExpression(ctx, "${p}", Object.class);
              boolean ro = ve.isReadOnly(ctx);
              pageContext.setAttribute("ro", String.valueOf(ro));
              pageContext.setAttribute("roResolved", String.valueOf(ctx.isPropertyResolved()));
              ELProcessor ep = new ELProcessor();
              ep.defineBean("person", new Person("Ep", 1));
              ep.getELManager().importClass("java.lang.Integer");
              Object epBean = ep.eval("person.greet('X')");
              Object epLambda = ep.eval("(x -> x + 1)(41)");
              Object epStatic = ep.eval("Integer.MAX_VALUE");
              pageContext.setAttribute("epBean", String.valueOf(epBean));
              pageContext.setAttribute("epLambda", String.valueOf(epLambda));
              pageContext.setAttribute("epStatic", String.valueOf(epStatic));
            %>ef=${ef}
efExpressly=${efExpressly}
apiVersion=${apiVersion}
implVersion=${implVersion}
ctxClass=${ctxClass}
sameCtx=${sameCtx}
resolver=${resolver}
fn=${fn}
vm=${vm}
ctxPage=${ctxPage}
ctxJsp=${ctxJsp}
ro=${ro}
roResolved=${roResolved}
epBean=${epBean}
epLambda=${epLambda}
epStatic=${epStatic}
fnExpr=${au:shout('abc')}
""";

    /** 隐式对象 + 标准 resolver 链 + EL 5.0 语言特性。 */
    private static final String LANG_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" import="java.util.*,owctest.el.ElAuditFixtures.*" %><%
              pageContext.setAttribute("p", "PV");
              request.setAttribute("r", "RV");
              session.setAttribute("s", "SV");
              application.setAttribute("a", "AV");
              pageContext.setAttribute("person", new Person("Ada", 37));
              pageContext.setAttribute("bundle", new AuditBundle());
              pageContext.setAttribute("list", List.of("x", "y"));
              pageContext.setAttribute("arr", new String[] {"a1", "a2"});
              pageContext.setAttribute("map", Map.of("k", "v"));
              pageContext.setAttribute("num", 2);
            %>implicit=${pageContext != null}|${pageScope.p}|${requestScope.r}|${sessionScope.s}|${applicationScope.a}
param=${param.q}|${paramValues.q[0]}|${header['X-Test']}|${headerValues['X-Test'][0]}|${cookie.c.value}|${initParam.ip}
bean=${person.name}|${person.age}|${person.greet('Hi')}
coll=${map.k}|${list[1]}|${arr[1]}
bundle=${bundle.greeting}
stream=${[1,2,3].stream().map(x -> x * 2).toList()}
arrStream=${arr.stream().map(x -> x.toUpperCase()).toList()}
lambda=${(x -> x + 1)(41)}
ternary=${param.q == 'QV' ? 'yes' : 'no'}
empty=${empty undefinedVar}
assign=${num = num + 1}|${num}
""";

    /** JSTL {@code <c:set value="#{...}"/>} 经 VariableMapper 绑定，后续模板 ${bound} 必须可见。 */
    private static final String CSET_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" %><%@ taglib prefix="c" uri="jakarta.tags.core" %><c:set var="bound" value="#{2 + 3}"/>cset=${bound}|${empty bound}|${bound + 1}
            """;

    /** 直接操作 ELContext 的 VariableMapper + ElEngine 延迟表达式，验证解析/求值共享同一上下文。 */
    private static final String ALIAS_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" import="jakarta.el.*,com.openweb.owc.jsp.el.*" %><%
              ELContext ctx = pageContext.getELContext();
              ctx.getVariableMapper().setVariable("alias", ExpressionFactory.newInstance().createValueExpression("fromVM", Object.class));
              ValueExpression dv = ElEngine.valueExpression("#{alias}", pageContext, JspFunctions.EMPTY, Object.class);
              Object aliasVal = dv.getValue(ctx);
              pageContext.setAttribute("dvAlias", String.valueOf(aliasVal));
            %>alias=${alias}|alias2=${alias.toUpperCase()}|dv=${dvAlias}
            """;

    /** 静态字段/方法：R4 起 OWC JSP 的 ELContext 与 ELProcessor/StandardELContext 一致支持（EL 5.0）。 */
    private static final String STATIC_JSP = """
            <%@ page contentType="text/plain;charset=UTF-8" import="jakarta.el.*" %><%
              ELProcessor ep = new ELProcessor();
              Object epStatic = ep.eval("Integer.MAX_VALUE");
              Object epBool = ep.eval("Boolean.TRUE");
              Object epMethod = ep.eval("Math.max(2, 3)");
              pageContext.setAttribute("epStatic", String.valueOf(epStatic));
              pageContext.setAttribute("epBool", String.valueOf(epBool));
              pageContext.setAttribute("epMethod", String.valueOf(epMethod));
              pageContext.setAttribute("importInteger", String.valueOf(pageContext.getELContext().getImportHandler().resolveClass("Integer") != null));
            %>jspStatic=[${Integer.MAX_VALUE}]|jspBool=[${Boolean.TRUE}]|jspMethod=[${Math.max(2, 3)}]|jspParse=[${Integer.parseInt('42')}]|jspLong=[${Long.MAX_VALUE}]|epStatic=${epStatic}|epBool=${epBool}|epMethod=${epMethod}|importInteger=${importInteger}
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
        // JSTL 3.0 实现由应用自带（test scope 夹具）；用于 c:set deferred + VariableMapper 端到端验证。
        copyJarToWebapp("jakarta.servlet.jsp.jstl.core.Config");
        copyJarToWebapp("org.apache.taglibs.standard.functions.Functions");
        server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("base"))
                .port(0)
                .context(ctx -> ctx.addWelcomeFile("index.jsp"))
                .webapp(ctx -> {
                    ctx.setInitParameter("ip", "127.0.0.1");
                    JspServlet jsp = new JspServlet(webappRoot, workDir, options);
                    ctx.addServlet("jsp", jsp).addMapping("*.jsp");
                })
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private static JspOptions options(boolean deferred) {
        return JspOptions.builder().development(true).taglibEnabled(true).deferredEnabled(deferred).build();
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
                .header("X-Test", "HV").header("Cookie", "c=CV")
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    // ------------------------------------------------------------------
    // 1) 运行时可见性 / ExpressionFactory 发现 / ELContext 接缝 / FunctionMapper
    // ------------------------------------------------------------------

    @Test
    void elRuntimeAndJspElContextExposeStandardSeams() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/audit.tld", AUDIT_TLD);
        files.put("seams.jsp", SEAMS_JSP);
        start(files, options(false));

        HttpResponse<String> res = get("/seams.jsp");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        String body = res.body();
        // jakarta.el-api 5.0.1 + Expressly 5.0.0 在容器父加载器可见；webapp 可直接 import/Class.forName。
        assertThat(body).contains("ef=com.sun.el.ExpressionFactoryImpl");
        assertThat(body).contains("efExpressly=true");
        assertThat(body).contains("apiVersion=5.0.1");
        assertThat(body).contains("implVersion=5.0.0");
        // JspElContext 暴露完整 ELContext 接缝（resolver / function mapper / variable mapper / context map）。
        assertThat(body).contains("ctxClass=com.openweb.owc.jsp.el.JspElContext");
        assertThat(body).contains("sameCtx=true");
        assertThat(body).contains("resolver=true");
        assertThat(body).contains("fn=public static java.lang.String owctest.el.ElAuditFixtures.shout(java.lang.String)");
        assertThat(body).contains("vm=true");
        assertThat(body).contains("ctxPage=true");
        assertThat(body).contains("ctxJsp=true");
        // addExpression: 顶层变量 isReadOnly 必须 resolved（此前 PropertyNotFoundException）。
        assertThat(body).contains("ro=false");
        assertThat(body).contains("roResolved=true");
        // TLD <function> → FunctionMapper → 模板调用。
        assertThat(body).contains("fnExpr=ABC!");
        // ELProcessor / ELManager / StandardELContext 在 webapp 内可用（实现级 EL 5.0：bean/lambda/static）。
        assertThat(body).contains("epBean=hi X from Ep");
        assertThat(body).contains("epLambda=42");
        assertThat(body).contains("epStatic=2147483647");
    }

    // ------------------------------------------------------------------
    // 2) 隐式对象 + 标准 resolver（Bean/Map/List/Array/ResourceBundle/Stream）+ EL 5.0 语言特性
    // ------------------------------------------------------------------

    @Test
    void implicitObjectsStandardResolversAndEl5LanguageFeaturesWorkThroughJsp() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("lang.jsp", LANG_JSP);
        start(files, options(false));

        HttpResponse<String> res = get("/lang.jsp?q=QV");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        String body = res.body();
        // JSP 规范 11 个隐式对象（pageContext + 4 scope + param/paramValues + header/headerValues + cookie + initParam）。
        assertThat(body).contains("implicit=true|PV|RV|SV|AV");
        assertThat(body).contains("param=QV|QV|HV|HV|CV|127.0.0.1");
        // BeanELResolver / MapELResolver / ListELResolver / ArrayELResolver。
        assertThat(body).contains("bean=Ada|37|hi Hi from Ada");
        assertThat(body).contains("coll=v|y|a2");
        // 2026-12-26 审计补齐：ResourceBundleELResolver（此前 ${bundle.greeting} → 500 PropertyNotFound）。
        assertThat(body).contains("bundle=hello-from-bundle");
        // 集合/数组 Stream 操作（StreamELResolver；此前数组 .stream() → Method not found）。
        assertThat(body).contains("stream=[2, 4, 6]");
        assertThat(body).contains("arrStream=[A1, A2]");
        // lambda / 三元 / empty / 赋值语句。
        assertThat(body).contains("lambda=42");
        assertThat(body).contains("ternary=yes");
        assertThat(body).contains("empty=true");
        assertThat(body).contains("assign=3|3");
    }

    // ------------------------------------------------------------------
    // 3) JSTL deferred c:set → VariableMapper → 模板 ${...} 共享同一 ELContext
    // ------------------------------------------------------------------

    @Test
    void jstlDeferredCSetAndVariableMapperAreVisibleToTemplateEl() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("cset.jsp", CSET_JSP);
        files.put("alias.jsp", ALIAS_JSP);
        start(files, options(true));

        HttpResponse<String> cset = get("/cset.jsp");
        assertThat(cset.statusCode()).as(cset.body()).isEqualTo(200);
        // deferred=true：c:set 收到 ValueExpression，按 JSTL 规范写入 VariableMapper（不写 page 属性）；
        // 模板 ${bound} 必须复用同一 ELContext 才能看到变量（此前为 "" / empty=true）。
        assertThat(cset.body().trim()).isEqualTo("cset=5|false|6");

        HttpResponse<String> alias = get("/alias.jsp");
        assertThat(alias.statusCode()).as(alias.body()).isEqualTo(200);
        // 直接写 VariableMapper 后，模板 ${alias} 与 ElEngine.valueExpression("#{alias}") 都应解析为 fromVM。
        assertThat(alias.body().trim()).isEqualTo("alias=fromVM|alias2=FROMVM|dv=fromVM");
    }

    // ------------------------------------------------------------------
    // 4) EL 5.0 静态字段/方法访问：OWC JSP 集成层与 StandardELContext/ELProcessor 语义一致（R4）
    // ------------------------------------------------------------------

    @Test
    void staticFieldAndMethodAccessWorksInJspElAsInElProcessor() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("static.jsp", STATIC_JSP);
        start(files, options(false));

        HttpResponse<String> res = get("/static.jsp");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        String body = res.body();
        // R4：ScopedAttributeResolver 未命中不再吞掉标识符 → ImportELResolver（java.lang 默认 import）
        // 返回 ELClass → StaticFieldELResolver 解析 public static 字段/方法（EL 5.0 / Tomcat 语义）。
        assertThat(body).contains("jspStatic=[2147483647]|jspBool=[true]|jspMethod=[3]|jspParse=[42]|jspLong=[9223372036854775807]");
        assertThat(body).contains("epStatic=2147483647");
        assertThat(body).contains("epBool=true");
        assertThat(body).contains("epMethod=3");
        // ELContext 默认 ImportHandler 已导入 java.lang.*。
        assertThat(body).contains("importInteger=true");
    }
}
