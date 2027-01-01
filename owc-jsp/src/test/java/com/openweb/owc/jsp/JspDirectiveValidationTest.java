package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.jsp.taglib.TaglibRegistry;
import com.openweb.owc.jsp.taglib.TldCache;

/**
 * Pages 3.1 TCK 负向翻译校验：page 指令重复/非法值、useBean 重复 id、session=false、
 * tag 文件指令约束（重复/互斥/name-from-attribute/动态属性）、deferred syntax 配置。
 */
class JspDirectiveValidationTest {

    @TempDir
    Path tempDir;

    private Path root;
    private TaglibRegistry registry;

    private static final String DEFER_TLD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version>
              <short-name>defer</short-name>
              <uri>http://example.test/defer</uri>
              <tag>
                <name>defer</name>
                <tag-class>owctest.tags.PrecompileEchoTag</tag-class>
                <body-content>empty</body-content>
                <attribute><name>lit</name><required>false</required><rtexprvalue>true</rtexprvalue></attribute>
                <attribute><name>expr</name><required>false</required>
                  <deferred-value><type>java.lang.String</type></deferred-value></attribute>
                <attribute><name>exprrt</name><required>false</required><rtexprvalue>true</rtexprvalue>
                  <deferred-value><type>java.lang.String</type></deferred-value></attribute>
              </tag>
              <tag>
                <name>deferm</name>
                <tag-class>owctest.tags.PrecompileEchoTag</tag-class>
                <body-content>empty</body-content>
                <attribute><name>dm</name><required>false</required>
                  <deferred-method><method-signature>java.lang.String name()</method-signature></deferred-method></attribute>
              </tag>
            </taglib>
            """;

    @BeforeEach
    void setUp() throws IOException {
        TldCache.clear();
        root = tempDir.resolve("webapp");
        Files.createDirectories(root);
        write("WEB-INF/defer.tld", DEFER_TLD);
        Files.createDirectories(root.resolve("WEB-INF/tags"));
        write("WEB-INF/tags/implicit.tld", "<taglib xmlns=\"https://jakarta.ee/xml/ns/jakartaee\" version=\"2.1\">"
                + "<tlib-version>1.0</tlib-version><short-name>tags</short-name></taglib>");
        registry = TaglibRegistry.build(root, List.of(), JspOptions.builder().taglibEnabled(true).build(),
                getClass().getClassLoader());
    }

    @AfterEach
    void tearDown() {
        TldCache.clear();
    }

    private void write(String rel, String content) throws IOException {
        Path f = root.resolve(rel);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content, StandardCharsets.UTF_8);
    }

    private JspTranslator.Result translate(String jsp) {
        return translate("/t.jsp", jsp, JspOptions.builder().taglibEnabled(true).build());
    }

    private JspTranslator.Result translate(String path, String jsp, JspOptions options) {
        JspTranslator.IncludeResolver resolver = (current, file) -> {
            String target = file.startsWith("/") ? file
                    : current.substring(0, current.lastIndexOf('/') + 1) + file;
            return Files.readString(root.resolve(target.substring(1)), StandardCharsets.UTF_8);
        };
        return JspTranslator.translate(path, jsp, resolver, options, registry);
    }

    private void assertTranslationError(String jsp, String... messageParts) {
        assertThatThrownBy(() -> translate(jsp))
                .isInstanceOf(IllegalArgumentException.class)
                .satisfies(e -> {
                    for (String part : messageParts) {
                        assertThat(e.getMessage()).contains(part);
                    }
                });
    }

    // ---------------------------------------------------------------- page 指令

    @Test
    void duplicatePageDirectiveAttributeWithDifferentValuesFails() {
        assertTranslationError("<%@ page contentType=\"text/plain\" contentType=\"text/html\" %>x",
                "Duplicate", "contentType");
        assertTranslationError("<%@ page buffer=\"12kb\" %>\n<%@ page buffer=\"8kb\" %>x",
                "Duplicate", "buffer");
        assertTranslationError("<%@ page isELIgnored=\"true\" %>\n<%@ page isELIgnored=\"false\" %>x",
                "Duplicate", "isELIgnored");
        assertTranslationError("<%@ page session=\"true\" %>\n<%@ page session=\"false\" %>x",
                "Duplicate", "session");
    }

    @Test
    void duplicatePageDirectiveAttributeWithSameValueIsAllowed() {
        JspTranslator.Result r = translate("<%@ page session=\"true\" %>\n<%@ page session=\"true\" %>ok");
        assertThat(r.javaSource()).contains("request.getSession(true)");
    }

    @Test
    void repeatedImportAttributesAreMerged() {
        JspTranslator.Result r = translate(
                "<%@ page import=\"java.util.Properties\" import=\"java.util.Hashtable\" %>ok");
        assertThat(r.javaSource()).contains("import java.util.Properties;")
                .contains("import java.util.Hashtable;");
    }

    @Test
    void multiplePageEncodingFails() {
        assertTranslationError("<%@ page pageEncoding=\"UTF-8\" %>\n<%@ page pageEncoding=\"ISO-8859-15\" %>x",
                "Duplicate", "pageEncoding");
        assertTranslationError("<%@ page pageEncoding=\"UTF-8\" pageEncoding=\"ISO-8859-15\" %>x",
                "Duplicate directive attribute", "pageEncoding");
    }

    @Test
    void invalidBufferValuesAndAutoFlushCombinationFail() {
        assertTranslationError("<%@ page buffer=\"23k\" %>x", "Invalid page directive buffer");
        assertTranslationError("<%@ page autoFlush=\"false\" %>\n<%@ page buffer=\"none\" %>x",
                "buffer", "autoFlush");
        assertTranslationError("<%@ page buffer=\"none\" autoFlush=\"false\" %>x", "buffer", "autoFlush");
        // 合法组合
        JspTranslator.Result ok = translate("<%@ page buffer=\"8kb\" autoFlush=\"false\" %>x");
        assertThat(ok.javaSource()).contains("x");
    }

    @Test
    void invalidPageDirectiveValueOrUnknownAttributeFails() {
        assertTranslationError("<%@ page language=\"c\" %>x", "language");
        assertTranslationError("<%@ page bogusAttr=\"1\" %>x", "Unknown page directive attribute");
        assertTranslationError("<%@ page isELIgnored=\"maybe\" %>x", "isELIgnored");
    }

    @Test
    void duplicateUseBeanIdFails() {
        assertTranslationError("""
                <jsp:useBean id="myBean" scope="page" class="java.util.ArrayList" />
                <jsp:useBean id="myBean" scope="page" class="java.util.ArrayList" />
                """, "Duplicate <jsp:useBean id=\"myBean\">");
    }

    @Test
    void sessionFalseHidesImplicitSessionVariableAndRejectsSessionScopeBean() {
        JspTranslator.Result r = translate("<%@ page session=\"false\" %>ok");
        assertThat(r.sessionEnabled()).isFalse();
        assertThat(r.javaSource()).doesNotContain("HttpSession session =");
        assertThat(r.javaSource()).contains("request.getSession(false)");
        assertTranslationError("<%@ page session=\"false\" %>\n<jsp:useBean id=\"b\" scope=\"session\" "
                + "class=\"java.util.ArrayList\" />", "session");
    }

    // ---------------------------------------------------------------- tag 文件指令

    private void tagFile(String name, String content) throws IOException {
        write("WEB-INF/tags/" + name + ".tag", content);
    }

    private String callTag(String tag) {
        return "<%@ taglib tagdir=\"/WEB-INF/tags\" prefix=\"t\" %>\n<t:" + tag + " />";
    }

    @Test
    void tagFileDuplicateAttributeNameFails() throws IOException {
        tagFile("dupAttr", "<%@ attribute name=\"x\" %>\n<%@ attribute name=\"x\" %>tag");
        assertTranslationError(callTag("dupAttr"), "Duplicate attribute", "x");
    }

    @Test
    void tagFileFragmentTypeAndRtexprConstraintsFail() throws IOException {
        tagFile("fragType", "<%@ attribute name=\"x\" type=\"java.lang.Integer\" fragment=\"true\" %>tag");
        assertTranslationError(callTag("fragType"), "fragment", "type");
        tagFile("fragRt", "<%@ attribute name=\"x\" rtexprvalue=\"false\" fragment=\"true\" %>tag");
        assertTranslationError(callTag("fragRt"), "fragment", "rtexprvalue");
        tagFile("primType", "<%@ attribute name=\"x\" type=\"double\" %>tag");
        assertTranslationError(callTag("primType"), "type");
    }

    @Test
    void tagFileAttributeVariableConflictsFail() throws IOException {
        tagFile("attrVar", "<%@ attribute name=\"x\" %>\n<%@ variable name-given=\"x\" %>tag");
        assertTranslationError(callTag("attrVar"), "name-given", "conflicts");
        tagFile("attrDyn", "<%@ attribute name=\"x\" %>\n<%@ tag dynamic-attributes=\"x\" %>tag");
        assertTranslationError(callTag("attrDyn"), "conflicts", "dynamic-attributes");
        tagFile("aliasAttr", "<%@ attribute name=\"result\" rtexprvalue=\"false\" %>\n"
                + "<%@ attribute name=\"var\" required=\"true\" rtexprvalue=\"false\" %>\n"
                + "<%@ variable alias=\"result\" name-from-attribute=\"var\" %>tag");
        assertTranslationError(callTag("aliasAttr"), "alias", "conflicts");
        tagFile("aliasGiven", "<%@ variable alias=\"result\" name-given=\"y\" %>tag");
        assertTranslationError(callTag("aliasGiven"), "alias");
    }

    @Test
    void tagFileNameFromAttributeRequirementsFail() throws IOException {
        tagFile("nfaMissing", "<%@ attribute name=\"abc\" %>\n"
                + "<%@ variable alias=\"result\" name-from-attribute=\"var\" %>tag");
        assertTranslationError(callTag("nfaMissing"), "undeclared attribute", "var");
        tagFile("nfaNotRequired", "<%@ attribute name=\"var\" required=\"false\" rtexprvalue=\"false\" %>\n"
                + "<%@ variable alias=\"result\" name-from-attribute=\"var\" %>tag");
        assertTranslationError(callTag("nfaNotRequired"), "not required");
        tagFile("nfaNotString", "<%@ attribute name=\"var\" type=\"java.lang.Integer\" required=\"true\" "
                + "rtexprvalue=\"false\" %>\n<%@ variable alias=\"result\" name-from-attribute=\"var\" %>tag");
        assertTranslationError(callTag("nfaNotString"), "java.lang.String");
        tagFile("nfaRtexpr", "<%@ attribute name=\"var\" required=\"true\" rtexprvalue=\"true\" %>\n"
                + "<%@ variable alias=\"result\" name-from-attribute=\"var\" %>tag");
        assertTranslationError(callTag("nfaRtexpr"), "rtexprvalue");
    }

    @Test
    void tagFileDuplicateVariableDeclarationsFail() throws IOException {
        tagFile("dupGiven", "<%@ variable name-given=\"x\" %>\n<%@ variable name-given=\"x\" %>tag");
        assertTranslationError(callTag("dupGiven"), "Duplicate <%@ variable name-given");
        tagFile("dupFrom", "<%@ attribute name=\"var\" required=\"true\" rtexprvalue=\"false\" %>\n"
                + "<%@ variable alias=\"a\" name-from-attribute=\"var\" %>\n"
                + "<%@ variable alias=\"b\" name-from-attribute=\"var\" %>tag");
        assertTranslationError(callTag("dupFrom"), "Duplicate <%@ variable name-from-attribute");
        tagFile("givenDyn", "<%@ tag dynamic-attributes=\"x\" %>\n<%@ variable name-given=\"x\" %>tag");
        assertTranslationError(callTag("givenDyn"), "dynamic-attributes");
    }

    @Test
    void tagFileTagDirectiveConstraintsFail() throws IOException {
        tagFile("badBody", "<%@ tag body-content=\"bogus\" %>tag");
        assertTranslationError(callTag("badBody"), "Invalid body-content");
        tagFile("unknownAttr", "<%@ tag id=\"x\" lang=\"java\" body=\"empty\" %>tag");
        assertTranslationError(callTag("unknownAttr"), "Unrecognized <%@ tag %> attribute");
        tagFile("dupBody", "<%@ tag body-content=\"tagdependent\" %>\n<%@ tag body-content=\"empty\" %>tag");
        assertTranslationError(callTag("dupBody"), "Duplicate <%@ tag %> attribute", "body-content");
        tagFile("dupIcon", "<%@ tag small-icon=\"/a.png\" %>\n<%@ tag small-icon=\"/b.png\" %>tag");
        assertTranslationError(callTag("dupIcon"), "small-icon");
        tagFile("dupSame", "<%@ tag body-content=\"empty\" small-icon=\"/a.png\" %>\n"
                + "<%@ tag body-content=\"empty\" small-icon=\"/a.png\" %>tag");
        JspTranslator.Result ok = translate(callTag("dupSame"));
        assertThat(ok.javaSource()).contains("_OWC_TagFile_");
    }

    @Test
    void tagFilePageDirectiveIsRejectedButTagDirectiveInJspToo() throws IOException {
        tagFile("pageInTag", "<%@ page language=\"java\" %>tag");
        assertTranslationError(callTag("pageInTag"), "page", "not allowed in a tag file");
        assertTranslationError("<%@ tag language=\"java\" %>page", "<%@ tag %>", "only allowed in a tag file");
        assertTranslationError("<%@ attribute name=\"op1\" %>page", "<%@ attribute %>",
                "only allowed in a tag file");
        assertTranslationError("<%@ variable name-given=\"op1\" %>page", "<%@ variable %>",
                "only allowed in a tag file");
    }

    @Test
    void tagFileDeferredAttributeConstraintsFail() throws IOException {
        tagFile("bothDeferred", "<%@ attribute name=\"x\" deferredValue=\"true\" deferredMethod=\"true\" %>tag");
        assertTranslationError(callTag("bothDeferred"), "both deferredValue and deferredMethod");
        tagFile("dvtFalse", "<%@ attribute name=\"x\" deferredValue=\"false\" deferredValueType=\"java.lang.String\" %>tag");
        assertTranslationError(callTag("dvtFalse"), "deferredValueType");
        tagFile("dmsFalse", "<%@ attribute name=\"x\" deferredMethod=\"false\" deferredMethodSignature=\"void noop()\" %>tag");
        assertTranslationError(callTag("dmsFalse"), "deferredMethodSignature");
        // deferredValueType / deferredMethodSignature 单独出现视为 deferred（JSP 2.1+；版本检查见 implicit.tld）
        tagFile("dvtOnly", "<%@ attribute name=\"x\" deferredValueType=\"java.lang.String\" %>tag");
        JspTranslator.Result ok = translate(callTag("dvtOnly"));
        assertThat(ok.javaSource()).isNotBlank();
    }

    @Test
    void tagFileStaticIncludeSharesDirectiveValidationUnit() throws IOException {
        write("WEB-INF/tags/frag.tagf", "<%@ attribute name=\"x\" %>\n");
        tagFile("incDup", "<%@ include file=\"frag.tagf\" %>\n<%@ attribute name=\"x\" %>tag");
        assertTranslationError(callTag("incDup"), "Duplicate attribute", "x");
        write("WEB-INF/tags/frag2.tagf", "<%@ page language=\"java\" %>\n");
        tagFile("incPage", "<%@ include file=\"frag2.tagf\" %>tag");
        assertTranslationError(callTag("incPage"), "page", "not allowed in a tag file");
        write("WEB-INF/tags/fragVar.tagf", "<%@ variable name-given=\"x\" %>\n");
        tagFile("incAttrVar", "<%@ include file=\"fragVar.tagf\" %>\n<%@ attribute name=\"x\" %>tag");
        assertTranslationError(callTag("incAttrVar"), "conflicts");
    }

    // ---------------------------------------------------------------- deferred syntax

    @Test
    void templateTextDeferredSyntaxIsErrorByDefaultAndLiteralWhenAllowed() {
        assertTranslationError("before #{expr} after", "Deferred syntax", "template text");
        JspTranslator.Result allowed = translate("<%@ page deferredSyntaxAllowedAsLiteral=\"true\" %>"
                + "before #{expr} after");
        assertThat(allowed.javaSource()).contains("#{expr}");
        // 配置 / jsp-property-group 传入 options 时同样生效
        JspTranslator.Result viaOptions = translate("/t.jsp", "before #{expr} after",
                JspOptions.builder().taglibEnabled(true).deferredSyntaxAllowedAsLiteral(true).build());
        assertThat(viaOptions.javaSource()).contains("#{expr}");
    }

    @Test
    void nonDeferredAttributeWithPoundSyntaxIsErrorUnlessAllowed() {
        assertTranslationError("<%@ taglib prefix=\"d\" uri=\"http://example.test/defer\" %>"
                + "<d:defer lit=\"#{expr}\" />", "deferred syntax", "lit");
        JspTranslator.Result allowed = translate("<%@ page deferredSyntaxAllowedAsLiteral=\"true\" %>"
                + "<%@ taglib prefix=\"d\" uri=\"http://example.test/defer\" %>"
                + "<d:defer lit=\"#{expr}\" />");
        assertThat(allowed.javaSource()).contains("#{expr}");
        // 声明为 deferred-value 的属性允许 #{...}（即使 deferred 引擎关闭也按既有立即求值路径处理）
        JspTranslator.Result deferred = translate("<%@ taglib prefix=\"d\" uri=\"http://example.test/defer\" %>"
                + "<d:defer expr=\"#{expr}\" />");
        assertThat(deferred.javaSource()).isNotBlank();
    }

    @Test
    void deferredSyntaxAllowedAsLiteralAppliesToMixedAttributeText() {
        // 非 deferred 属性里同时出现 `${...}` 与 `#{...}`：deferredSyntaxAllowedAsLiteral=true 时
        // `#{...}` 仍是字面量（与模板文本 / <jsp:attribute> 一致），只有 `${...}` 求值。
        JspTranslator.Result r = translate("<%@ page deferredSyntaxAllowedAsLiteral=\"true\" %>"
                + "<%@ taglib prefix=\"d\" uri=\"http://example.test/defer\" %>"
                + "<d:defer lit=\"A ${expr} #{notEl}\" />");
        assertThat(r.javaSource())
                .contains("ElEngine.value(\"expr\"")
                // `#{` 与其余文本按字面量拼接（相邻字符串常量）；关键是不得把 notEl 当 EL 标识符求值
                .contains("\" #{\" + \"notEl}\"")
                .doesNotContain("ElEngine.value(\"notEl\"");
        // 纯 `#{...}` 仍按字面量（原有行为，勿回归）
        JspTranslator.Result pure = translate("<%@ page deferredSyntaxAllowedAsLiteral=\"true\" %>"
                + "<%@ taglib prefix=\"d\" uri=\"http://example.test/defer\" %>"
                + "<d:defer lit=\"#{notEl}\" />");
        assertThat(pure.javaSource()).contains("#{notEl}").doesNotContain("ElEngine.value(\"notEl\"");
    }

    @Test
    void deferredMethodAttributeRejectsRequestTimeAndImmediateExpressions() {
        // JSP 3.1：deferred-method 只能是 String literal 或 #{...}；`<%= %>` 与 `${...}` 都是翻译错误。
        String head = "<%@ taglib prefix=\"d\" uri=\"http://example.test/defer\" %>";
        assertThatThrownBy(() -> translate(head + "<d:deferm dm=\"<%= 1 + 2 %>\" />"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deferred-method")
                .hasMessageContaining("requires a #{...} or literal value");
        assertThatThrownBy(() -> translate(head + "<d:deferm dm=\"${'x'}\" />"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deferred-method");
        // 字面量与 #{} 仍合法
        assertThat(translate(head + "<d:deferm dm=\"hello\" />").javaSource()).contains("methodExpression");
        assertThat(translate(head + "<d:deferm dm=\"#{'x'}\" />").javaSource()).contains("methodExpression");
    }

    @Test
    void deferredValueAttributeWithRtexprvalueAcceptsImmediateExpressions() {
        // JSP 3.1 Table JSP.8-1「Dynamic Attribute or Deferred Expression」：TLD 同时声明
        // rtexprvalue=true + <deferred-value>（JSTL 1.2 c.tld 的 c:set value / c:forEach items /
        // c:forTokens items）时，${...} 是合法的请求期表达式：立即求值，对象按 setter 参数类型传入。
        // rtexprvalue=false 的 deferred-value 属性仍只接受 #{} 或字面量（TCK negativeELDeferredValueValueTest）。
        String head = "<%@ taglib prefix=\"d\" uri=\"http://example.test/defer\" %>";
        JspTranslator.Result pure = translate(head + "<d:defer exprrt=\"${expr}\" />");
        assertThat(pure.javaSource()).contains("ElEngine.evaluate(\"expr\"");
        JspTranslator.Result mixed = translate(head + "<d:defer exprrt=\"pre-${expr}-post\" />");
        assertThat(mixed.javaSource()).contains("ElEngine.value(\"expr\"");
        JspTranslator.Result scriptlet = translate(head + "<d:defer exprrt=\"<%= 1 + 2 %>\" />");
        assertThat(scriptlet.javaSource()).contains("1 + 2");
        // `#{}` 仍生成 ValueExpression（deferred 语义不变）
        assertThat(translate(head + "<d:defer exprrt=\"#{expr}\" />").javaSource())
                .contains("ElEngine.valueExpression(\"#{expr}\"");
        // rtexprvalue=false（此处省略 <rtexprvalue>，按 TLD 缺省 false）仍拒绝 ${...} / <%= %> / 混合文本
        assertThatThrownBy(() -> translate(head + "<d:defer expr=\"${expr}\" />"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deferred-value attribute [expr] requires a #{...} or literal value");
        assertThatThrownBy(() -> translate(head + "<d:defer expr=\"<%= 1 + 2 %>\" />"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deferred-value attribute [expr]");
        // 字面量仍合法
        assertThat(translate(head + "<d:defer expr=\"literal\" />").javaSource())
                .contains("ElEngine.constantValueExpression(\"literal\"");
    }

    @Test
    void implicitTldVersionAndContentAreValidated() throws IOException {
        write("WEB-INF/tags/bad/implicit.tld", "<taglib xmlns=\"https://jakarta.ee/xml/ns/jakartaee\" version=\"1.2\">"
                + "<tlib-version>1.0</tlib-version><short-name>bad</short-name></taglib>");
        write("WEB-INF/tags/bad/a.tag", "tag");
        assertTranslationError("<%@ taglib tagdir=\"/WEB-INF/tags/bad\" prefix=\"t\" %><t:a />",
                "implicit.tld", "less than the minimum 2.0");
        write("WEB-INF/tags/extra/implicit.tld", "<taglib xmlns=\"https://jakarta.ee/xml/ns/jakartaee\" version=\"2.1\">"
                + "<tlib-version>1.0</tlib-version><short-name>extra</short-name>"
                + "<tag><name>foo</name><tag-class>owctest.tags.PrecompileEchoTag</tag-class>"
                + "<body-content>empty</body-content></tag></taglib>");
        write("WEB-INF/tags/extra/a.tag", "tag");
        assertTranslationError("<%@ taglib tagdir=\"/WEB-INF/tags/extra\" prefix=\"t\" %><t:a />",
                "implicit.tld", "not allowed in an implicit TLD", "tag");
    }

    @Test
    void jsp20TagFileTreatsPoundAsLiteralAndRejectsDeferredAttributes() throws IOException {
        write("WEB-INF/tags/t20/implicit.tld", "<taglib xmlns=\"https://jakarta.ee/xml/ns/jakartaee\" version=\"2.0\">"
                + "<tlib-version>1.0</tlib-version><short-name>tags20</short-name></taglib>");
        write("WEB-INF/tags/t20/lit.tag", "The use of #{expr} here is literal");
        JspTranslator.Result r = translate("<%@ taglib tagdir=\"/WEB-INF/tags/t20\" prefix=\"t\" %><t:lit />");
        assertThat(r.javaSource()).contains("#{expr}");
        write("WEB-INF/tags/t20/deferred.tag", "<%@ attribute name=\"x\" deferredValue=\"true\" %>tag");
        assertTranslationError("<%@ taglib tagdir=\"/WEB-INF/tags/t20\" prefix=\"t\" %><t:deferred x=\"#{foo}\" />",
                "deferredValue", "2.1");
        // implicit.tld 缺省（无文件）→ 按 2.0 处理，同样按字面量
        Files.createDirectories(root.resolve("WEB-INF/tags/noimp"));
        write("WEB-INF/tags/noimp/lit.tag", "Text #{expr} literal");
        JspTranslator.Result r2 = translate("<%@ taglib tagdir=\"/WEB-INF/tags/noimp\" prefix=\"t\" %><t:lit />");
        assertThat(r2.javaSource()).contains("#{expr}");
    }

    @Test
    void tagFileDeferredSyntaxFollowsExplicitTagDirective() throws IOException {
        tagFile("deferredFalse", "<%@ tag deferredSyntaxAllowedAsLiteral=\"false\" %>\ntext #{expr}");
        assertTranslationError(callTag("deferredFalse"), "Deferred syntax", "template text");
        tagFile("deferredTrue", "<%@ tag deferredSyntaxAllowedAsLiteral=\"true\" %>\ntext #{expr}");
        JspTranslator.Result ok = translate(callTag("deferredTrue"));
        assertThat(ok.javaSource()).contains("#{expr}");
    }

    @Test
    void implicitTldMissingOrInvalidVersionAndInvalidElementsAreRejectedBySharedValidator() throws IOException {
        // N6：implicit.tld 校验已收敛到 TldParser.validateImplicitTld（TaglibJspTranslator 经
        // TaglibRegistry.readImplicitTld 调用共享入口）；以下错误消息与收敛前保持一致。
        write("WEB-INF/tags/missingver/implicit.tld",
                "<taglib xmlns=\"https://jakarta.ee/xml/ns/jakartaee\">"
                        + "<tlib-version>1.0</tlib-version></taglib>");
        write("WEB-INF/tags/missingver/a.tag", "tag");
        assertTranslationError("<%@ taglib tagdir=\"/WEB-INF/tags/missingver\" prefix=\"t\" %><t:a />",
                "implicit.tld in tagdir [/WEB-INF/tags/missingver]",
                "missing the taglib version attribute", "/t.jsp");

        write("WEB-INF/tags/badver/implicit.tld",
                "<taglib xmlns=\"https://jakarta.ee/xml/ns/jakartaee\" version=\"abc\">"
                        + "<tlib-version>1.0</tlib-version></taglib>");
        write("WEB-INF/tags/badver/a.tag", "tag");
        assertTranslationError("<%@ taglib tagdir=\"/WEB-INF/tags/badver\" prefix=\"t\" %><t:a />",
                "implicit.tld in tagdir [/WEB-INF/tags/badver]", "has invalid version [abc]");

        write("WEB-INF/tags/badfn/implicit.tld",
                "<taglib xmlns=\"https://jakarta.ee/xml/ns/jakartaee\" version=\"3.0\">"
                        + "<tlib-version>1.0</tlib-version><function><name>f</name>"
                        + "<function-class>owctest.FnHelper</function-class>"
                        + "<function-signature>java.lang.String f()</function-signature></function></taglib>");
        write("WEB-INF/tags/badfn/a.tag", "tag");
        assertTranslationError("<%@ taglib tagdir=\"/WEB-INF/tags/badfn\" prefix=\"t\" %><t:a />",
                "implicit.tld in tagdir [/WEB-INF/tags/badfn]",
                "not allowed in an implicit TLD: <function>");
    }
}
