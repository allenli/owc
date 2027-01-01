package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.jsp.taglib.FunctionInfo;
import com.openweb.owc.jsp.taglib.TagLibrary;
import com.openweb.owc.jsp.taglib.TaglibRegistry;
import com.openweb.owc.jsp.taglib.TldParser;

/**
 * TLD 解析器单元测试：XSD/DTD 兼容、XXE 加固、命名空间限制、函数签名解析、限额。
 */
class TldParserTest {

    private static final String XSD_TLD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version>
              <short-name>mt</short-name>
              <uri>/mytags</uri>
              <tag>
                <name>echo</name>
                <tag-class>owctest.tags.EchoTag</tag-class>
                <body-content>scriptless</body-content>
                <attribute><name>value</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
                <attribute><name>count</name><required>false</required><rtexprvalue>false</rtexprvalue><type>int</type></attribute>
              </tag>
              <function>
                <name>twice</name>
                <function-class>owctest.FnHelper</function-class>
                <function-signature>java.lang.String twice(java.lang.String)</function-signature>
              </function>
            </taglib>
            """;

    private final TldParser parser = new TldParser(1024 * 1024, 100);

    @Test
    void parsesXsdTldWithTagsAttributesFunctions() {
        TagLibrary lib = parser.parseString(XSD_TLD, "test");
        assertThat(lib.uri()).isEqualTo("/mytags");
        assertThat(lib.shortName()).isEqualTo("mt");
        assertThat(lib.tags()).containsKey("echo");
        var echo = lib.tag("echo");
        assertThat(echo.tagClass()).isEqualTo("owctest.tags.EchoTag");
        assertThat(echo.bodyContent()).isEqualTo("scriptless");
        assertThat(echo.attribute("value").required()).isTrue();
        assertThat(echo.attribute("value").rtexprvalue()).isTrue();
        assertThat(echo.attribute("count").rtexprvalue()).isFalse();
        assertThat(echo.attribute("count").type()).isEqualTo("int");
        assertThat(lib.functions()).containsKey("twice");
        FunctionInfo fn = lib.function("twice");
        assertThat(fn.functionClass()).isEqualTo("owctest.FnHelper");
        FunctionInfo.ParsedSignature ps = fn.parse();
        assertThat(ps.returnType()).isEqualTo("java.lang.String");
        assertThat(ps.methodName()).isEqualTo("twice");
        assertThat(ps.parameterTypes()).containsExactly("java.lang.String");
    }

    @Test
    void parsesTldListenerClasses() {
        String tld = """
                <?xml version="1.0" encoding="UTF-8"?>
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <tlib-version>1.0</tlib-version>
                  <short-name>listen</short-name>
                  <uri>/listen</uri>
                  <listener><listener-class>com.example.SessionListener</listener-class></listener>
                  <listener><listener-class>com.example.RequestListener</listener-class></listener>
                  <tag>
                    <name>echo</name>
                    <tag-class>owctest.tags.EchoTag</tag-class>
                    <body-content>empty</body-content>
                  </tag>
                </taglib>
                """;
        TagLibrary lib = parser.parseString(tld, "listener.tld");
        assertThat(lib.listeners()).containsExactly("com.example.SessionListener", "com.example.RequestListener");
    }

    @Test
    void acceptsDtdBasedTldBySafelyStrippingDoctypeWithoutResolvingIt() {
        // JSP 1.2 DTD 型 TLD（如 LegacyApp 的 legacy-taglib.tld）：安全剥离 DOCTYPE，不解析外部 DTD
        String dtd = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE taglib PUBLIC "-//Sun Microsystems, Inc.//DTD JSP Tag Library 1.2//EN"
                                        "http://java.sun.com/dtd/web-jsptaglibrary_1_2.dtd">
                <taglib>
                  <tlib-version>1.0</tlib-version>
                  <short-name>d</short-name>
                  <uri>/dtd-tags</uri>
                  <tag>
                    <name>hello</name>
                    <tag-class>owctest.tags.EchoTag</tag-class>
                    <body-content>empty</body-content>
                  </tag>
                </taglib>
                """;
        TagLibrary lib = parser.parseString(dtd, "dtd-test");
        assertThat(lib.uri()).isEqualTo("/dtd-tags");
        assertThat(lib.tags()).containsKey("hello");
    }

    @Test
    void rejectsDoctypeWithInternalSubset() {
        String xxe = """
                <?xml version="1.0"?>
                <!DOCTYPE taglib [
                  <!ENTITY xxe SYSTEM "file:///etc/passwd">
                ]>
                <taglib><tlib-version>1.0</tlib-version><uri>/x</uri></taglib>
                """;
        assertThatThrownBy(() -> parser.parseString(xxe, "xxe-test"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("internal subset");
    }

    @Test
    void rejectsEntityReferencesInContent() {
        String ent = """
                <?xml version="1.0"?>
                <!DOCTYPE taglib SYSTEM "http://127.0.0.1:1/x.dtd">
                <taglib><tlib-version>1.0</tlib-version><uri>&xxe;</uri>
                  <description>&xxe;</description>
                </taglib>
                """;
        // 无内部子集 → DOCTYPE 被安全剥离；&xxe; 未声明 → XML 解析失败
        assertThatThrownBy(() -> parser.parseString(ent, "entity-test"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsTagClassInContainerNamespace() {
        String tld = """
                <?xml version="1.0"?>
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <tlib-version>1.0</tlib-version><uri>/bad</uri>
                  <tag><name>bad</name><tag-class>com.openweb.owc.jsp.JspOptions</tag-class></tag>
                </taglib>
                """;
        assertThatThrownBy(() -> parser.parseString(tld, "bad-tag"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("forbidden namespace");
    }

    @Test
    void forbidsFunctionClassesInJdkOrContainerNamespaces() {
        FunctionInfo runtime = new FunctionInfo("rt", "java.lang.Runtime", "java.lang.Runtime getRuntime()");
        assertThatThrownBy(() -> runtime.resolveMethod(getClass().getClassLoader()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Forbidden");
        FunctionInfo internal = new FunctionInfo("x", "com.openweb.owc.jsp.JspOptions",
                "java.lang.String text(java.lang.String, java.lang.String)");
        assertThatThrownBy(() -> internal.resolveMethod(getClass().getClassLoader()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Forbidden");
    }

    @Test
    void resolvesFunctionSignatureToPublicStaticMethod() throws Exception {
        FunctionInfo fn = new FunctionInfo("twice", "owctest.FnHelper", "java.lang.String twice(java.lang.String)");
        var m = fn.resolveMethod(getClass().getClassLoader());
        assertThat(m.getName()).isEqualTo("twice");
        assertThat(m.invoke(null, "ab")).isEqualTo("abab");
    }

    @Test
    void rejectsNonStaticFunctionMethod() {
        // 参数类型不匹配 / 非 static → 拒绝
        FunctionInfo bad = new FunctionInfo("nope", "owctest.FnHelper", "java.lang.String nope()");
        assertThatThrownBy(() -> bad.resolveMethod(getClass().getClassLoader()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void enforcesMaxTagsLimit() {
        String tld = """
                <?xml version="1.0"?>
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <tlib-version>1.0</tlib-version><uri>/many</uri>
                  <tag><name>a</name><tag-class>owctest.tags.A</tag-class></tag>
                  <tag><name>b</name><tag-class>owctest.tags.B</tag-class></tag>
                  <tag><name>c</name><tag-class>owctest.tags.C</tag-class></tag>
                </taglib>
                """;
        TldParser small = new TldParser(1024 * 1024, 2);
        assertThatThrownBy(() -> small.parseString(tld, "many"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("too many tags");
    }

    @Test
    void enforcesMaxSizeLimit() {
        TldParser tiny = new TldParser(64, 10);
        assertThatThrownBy(() -> tiny.parseString(XSD_TLD, "big"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("too large");
    }

    @Test
    void rejectsNonTaglibRootAndMalformedXml() {
        assertThatThrownBy(() -> parser.parseString("<web-app><x/></web-app>", "wrong-root"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("root element");
        assertThatThrownBy(() -> parser.parseString("<taglib><uri>/x</uri>", "broken"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid TLD");
    }

    // ------------------------------------------------------------------
    // implicit.tld（JSP 7.3.6.2）：共享校验单一实现（原 TaglibJspTranslator 内联副本已收敛到 TldParser）
    // ------------------------------------------------------------------

    @Test
    void validatesImplicitTldVersionAndAllowedElements() {
        String valid = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!-- <tag><name>ignored</name></tag> in a comment must not be rejected -->
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <tlib-version>1.0</tlib-version>
                  <short-name>implicit</short-name>
                  <validator>
                    <validator-class>com.example.Validator</validator-class>
                    <init-param><param-name>k</param-name><param-value>v</param-value></init-param>
                  </validator>
                </taglib>
                """;
        assertThat(TldParser.validateImplicitTld(valid, "/WEB-INF/tags", "/p.jsp")).isEqualTo("3.0");
        assertThat(TldParser.IMPLICIT_TLD_ELEMENTS)
                .contains("taglib", "tlib-version", "short-name", "validator", "validator-class",
                        "init-param", "param-name", "param-value")
                .doesNotContain("tag", "tag-file", "function", "listener", "attribute", "variable");

        // 缺 version → 翻译期错误（消息保留 tagdir 与触发 JSP 路径）
        assertThatThrownBy(() -> TldParser.validateImplicitTld(
                "<taglib xmlns=\"https://jakarta.ee/xml/ns/jakartaee\"><tlib-version>1.0</tlib-version></taglib>",
                "/WEB-INF/tags/missing", "/p.jsp"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("implicit.tld in tagdir [/WEB-INF/tags/missing]")
                .hasMessageContaining("missing the taglib version attribute")
                .hasMessageContaining("/p.jsp");
        // 非数字 version
        assertThatThrownBy(() -> TldParser.validateImplicitTld(
                "<taglib version=\"2.x\"></taglib>", "/WEB-INF/tags/bad", "/p.jsp"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("has invalid version [2.x]");
        // JSP 版本 < 2.0
        assertThatThrownBy(() -> TldParser.validateImplicitTld(
                "<taglib version=\"1.2\"></taglib>", "/WEB-INF/tags/old", "/p.jsp"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("declares JSP version [1.2]")
                .hasMessageContaining("less than the minimum 2.0");
        // 非法元素：<tag>/<tag-file>/<function>/<listener> 均不允许（含闭合标签）
        for (String element : new String[] {"tag", "tag-file", "function", "listener"}) {
            String xml = "<taglib version=\"2.1\"><tlib-version>1.0</tlib-version><" + element
                    + "></" + element + "></taglib>";
            assertThatThrownBy(() -> TldParser.validateImplicitTld(xml, "/WEB-INF/tags/extra", "/p.jsp"))
                    .as("disallowed <%s>", element)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not allowed in an implicit TLD: <" + element + ">");
        }
    }

    @Test
    void registryReadImplicitTldDelegatesToSharedValidator(@TempDir Path webapp) throws Exception {
        // TaglibRegistry.readImplicitTld 是翻译期 tagdir 读取 implicit.tld 的单一入口；
        // 校验分支与 TldParser.validateImplicitTld 完全一致（本测试直接验证入口的返回值/异常/缺省 null）。
        Path tags = webapp.resolve("WEB-INF/tags");
        Files.createDirectories(tags);
        Files.writeString(tags.resolve("implicit.tld"),
                "<taglib version=\"2.1\"><tlib-version>1.0</tlib-version></taglib>",
                StandardCharsets.UTF_8);
        TaglibRegistry registry = TaglibRegistry.build(webapp, List.of(),
                JspOptions.builder().taglibEnabled(true).build());
        assertThat(registry.readImplicitTld("/WEB-INF/tags", "/p.jsp")).isEqualTo("2.1");
        // 文件缺失 → null（调用方按 JSP 2.0 处理）
        assertThat(registry.readImplicitTld("/WEB-INF/tags/absent", "/p.jsp")).isNull();
        // 缺 version
        Path bad = webapp.resolve("WEB-INF/tags/bad");
        Files.createDirectories(bad);
        Files.writeString(bad.resolve("implicit.tld"),
                "<taglib><tlib-version>1.0</tlib-version></taglib>", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> registry.readImplicitTld("/WEB-INF/tags/bad", "/p.jsp"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing the taglib version attribute");
        // 非法元素
        Path extra = webapp.resolve("WEB-INF/tags/extra");
        Files.createDirectories(extra);
        Files.writeString(extra.resolve("implicit.tld"),
                "<taglib version=\"2.1\"><function></function></taglib>", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> registry.readImplicitTld("/WEB-INF/tags/extra", "/p.jsp"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not allowed in an implicit TLD: <function>");
    }
}
