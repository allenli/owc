package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.openweb.owc.jsp.taglib.AttributeInfo;
import com.openweb.owc.jsp.taglib.TagInfo;
import com.openweb.owc.jsp.taglib.TagLibrary;
import com.openweb.owc.jsp.taglib.TldParser;

/**
 * TLD {@code <tag-file>} 解析单元测试（P2）。
 */
class TldTagFileTest {

    private final TldParser parser = new TldParser(1024 * 1024, 100);

    @Test
    void parsesTagFileElementsAlongsideClassTags() {
        String tld = """
                <?xml version="1.0" encoding="UTF-8"?>
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <tlib-version>1.0</tlib-version>
                  <uri>/mixed</uri>
                  <tag>
                    <name>echo</name>
                    <tag-class>owctest.tags.TestTags$EchoTag</tag-class>
                    <body-content>scriptless</body-content>
                  </tag>
                  <tag-file>
                    <name>box</name>
                    <path>/WEB-INF/tags/box.tag</path>
                  </tag-file>
                  <tag-file>
                    <name>sub/box</name>
                    <path>/WEB-INF/tags/sub/box.tag</path>
                  </tag-file>
                </taglib>
                """;
        TagLibrary lib = parser.parseString(tld, "mixed");
        assertThat(lib.uri()).isEqualTo("/mixed");
        assertThat(lib.tags()).containsKeys("echo", "box", "sub/box");

        TagInfo echo = lib.tag("echo");
        assertThat(echo.isTagFile()).isFalse();
        assertThat(echo.tagClass()).isEqualTo("owctest.tags.TestTags$EchoTag");

        TagInfo box = lib.tag("box");
        assertThat(box.isTagFile()).isTrue();
        assertThat(box.tagFile()).isEqualTo("/WEB-INF/tags/box.tag");
        assertThat(box.tagClass()).isNull();
        assertThat(box.bodyContent()).isEqualTo("scriptless");
        assertThat(box.attributes()).isEmpty();

        assertThat(lib.tag("sub/box").tagFile()).isEqualTo("/WEB-INF/tags/sub/box.tag");
    }

    @Test
    void rejectsTagFilePathTraversalOrOutsideWebInfTags() {
        String traversal = """
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <uri>/x</uri>
                  <tag-file><name>t</name><path>/WEB-INF/tags/../secret.tag</path></tag-file>
                </taglib>
                """;
        assertThatThrownBy(() -> parser.parseString(traversal, "traversal"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be an absolute /WEB-INF/tags/**.tag path");

        String outside = """
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <uri>/x</uri>
                  <tag-file><name>t</name><path>/WEB-INF/other/x.tag</path></tag-file>
                </taglib>
                """;
        assertThatThrownBy(() -> parser.parseString(outside, "outside"))
                .isInstanceOf(IllegalArgumentException.class);

        String nonTag = """
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <uri>/x</uri>
                  <tag-file><name>t</name><path>/WEB-INF/tags/x.jsp</path></tag-file>
                </taglib>
                """;
        assertThatThrownBy(() -> parser.parseString(nonTag, "non-tag"))
                .isInstanceOf(IllegalArgumentException.class);

        String missingPath = """
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <uri>/x</uri>
                  <tag-file><name>t</name></tag-file>
                </taglib>
                """;
        assertThatThrownBy(() -> parser.parseString(missingPath, "missing-path"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("<path>");
    }

    @Test
    void tagInfoWithoutTagFileKeepsBackwardCompatibleConstructor() {
        TagInfo info = new TagInfo("echo", "owctest.tags.TestTags$EchoTag", "scriptless", false,
                Map.of("value", new AttributeInfo("value", true, true, "java.lang.String", false)));
        assertThat(info.tagClass()).isEqualTo("owctest.tags.TestTags$EchoTag");
        assertThat(info.tagFile()).isNull();
        assertThat(info.isTagFile()).isFalse();
        assertThat(info.attribute("value").required()).isTrue();
    }
}
