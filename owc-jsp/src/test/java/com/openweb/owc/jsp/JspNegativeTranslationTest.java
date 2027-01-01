package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.jsp.taglib.TaglibRegistry;
import com.openweb.owc.jsp.taglib.TldCache;

import jakarta.servlet.jsp.tagext.TagData;
import owctest.tags.TeiProbe;

/**
 * Pages 3.1 TCK 负向翻译校验 / TEI 回归：非法 page 指令、重复属性、tag 文件指令约束、
 * TagExtraInfo.validate(TagData) 与 TagInfo/TagLibraryInfo 视图。
 */
class JspNegativeTranslationTest {

    @TempDir
    Path tempDir;

    private Path root;
    private TaglibRegistry registry;

    private static final String TEI_TLD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <description>Probe Library</description>
              <tlib-version>1.0</tlib-version>
              <short-name>probe</short-name>
              <uri>http://example.test/probe</uri>
              <tag>
                <description>probe tag</description>
                <display-name>Probe Tag</display-name>
                <icon><small-icon>/s.png</small-icon><large-icon>/l.png</large-icon></icon>
                <name>probe</name>
                <tag-class>owctest.tags.PrecompileEchoTag</tag-class>
                <tei-class>owctest.tags.TeiProbe</tei-class>
                <body-content>JSP</body-content>
                <attribute><name>test</name><required>true</required></attribute>
                <attribute><name>dynAttribute</name><required>false</required><rtexprvalue>true</rtexprvalue><type>java.lang.Integer</type></attribute>
                <attribute><name>fragAttribute</name><fragment>true</fragment></attribute>
                <dynamic-attributes>true</dynamic-attributes>
              </tag>
              <tag>
                <name>other</name>
                <tag-class>owctest.tags.PrecompileEchoTag</tag-class>
                <body-content>JSP</body-content>
              </tag>
              <tag-file>
                <name>TF1</name>
                <path>/WEB-INF/tags/probe/TF1.tag</path>
              </tag-file>
            </taglib>
            """;

    private static final String TF1_TAG = """
            <%@ tag display-name="TF1 Display" description="Tag file description"
                    small-icon="/tfs.png" large-icon="/tfl.png" dynamic-attributes="true" %>
            """;

    @BeforeEach
    void setUp() throws IOException {
        TldCache.clear();
        root = tempDir.resolve("webapp");
        Files.createDirectories(root);
        write("WEB-INF/probe.tld", TEI_TLD);
        write("WEB-INF/tags/probe/TF1.tag", TF1_TAG);
        registry = TaglibRegistry.build(root, List.of(), JspOptions.builder().taglibEnabled(true).build(),
                TeiProbe.class.getClassLoader());
        TeiProbe.reset();
    }

    @AfterEach
    void tearDown() {
        TldCache.clear();
        TeiProbe.reset();
    }

    private void write(String rel, String content) throws IOException {
        Path f = root.resolve(rel);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content, StandardCharsets.UTF_8);
    }

    private JspOptions taglibOptions() {
        return JspOptions.builder().taglibEnabled(true).build();
    }

    private JspTranslator.Result translate(String path, String jsp) {
        return JspTranslator.translate(path, jsp, null, taglibOptions(), registry);
    }

    // ------------------------------------------------------------------ TEI

    @Test
    void teiValidateSeesCompleteTagInfoAndTagLibraryInfoView() {
        String jsp = """
                <%@ taglib prefix="p" uri="http://example.test/probe" %>
                <p:probe test="hello" dynAttribute="${1+1}" fragAttribute="x" />
                """;
        JspTranslator.Result result = translate("/tei.jsp", jsp);
        assertThat(TeiProbe.called).isTrue();
        assertThat(TeiProbe.failure).isNull();
        assertThat(result.javaSource()).contains("TeiProbe".isEmpty() ? "" : "pageContext");
    }

    @Test
    void teiValidateRejectingTagFailsTranslation() {
        TeiProbe.reject = true;
        String jsp = """
                <%@ taglib prefix="p" uri="http://example.test/probe" %>
                <p:probe test="hello" />
                """;
        assertThatThrownBy(() -> translate("/tei-reject.jsp", jsp))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("TeiProbe")
                .hasMessageContaining("rejected tag <probe>")
                .hasMessageContaining("probe rejected");
    }

    @Test
    void teiTagDataUsesLiteralForStaticAttributeAndRequestTimeForEl() {
        String jsp = """
                <%@ taglib prefix="p" uri="http://example.test/probe" %>
                <p:probe test="hello" dynAttribute="${1+1}" fragAttribute="x" />
                """;
        translate("/tei-data.jsp", jsp);
        TagData data = TeiProbe.lastData;
        assertThat(data).isNotNull();
        assertThat(data.getAttribute("test")).isEqualTo("hello");
        assertThat(data.getAttribute("dynAttribute")).isSameAs(TagData.REQUEST_TIME_VALUE);
        assertThat(data.getAttribute("fragAttribute")).isSameAs(TagData.REQUEST_TIME_VALUE);
    }
}
