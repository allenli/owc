package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.jsp.JspLineMap.SourcePos;
import com.openweb.owc.jsp.taglib.TaglibMapping;

/**
 * JSP P3 预编译器（{@link JspPrecompiler}）单元测试：发现/分类、默认 taglib、TLD 自定义标签、
 * property-group、编译错误 JSP 行号、validate-only、产物/清单/行号 sidecar。
 */
class JspPrecompilerTest {

    @TempDir
    Path tempDir;

    private static final String ECHO_TLD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version>
              <short-name>pre</short-name>
              <uri>/pretags</uri>
              <tag>
                <name>echo</name>
                <tag-class>owctest.tags.PrecompileEchoTag</tag-class>
                <body-content>empty</body-content>
                <attribute><name>value</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
              </tag>
            </taglib>
            """;

    private Path webapp(Map<String, String> files) throws Exception {
        Path root = tempDir.resolve("webapp");
        Files.createDirectories(root);
        for (Map.Entry<String, String> e : files.entrySet()) {
            Path file = root.resolve(e.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, e.getValue(), StandardCharsets.UTF_8);
        }
        return root;
    }

    @Test
    void precompilesValidPagesWritesArtifactsAndDiscoversFragmentsAndTagFiles() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("hello.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>\nHello ${1 + 2}\n");
        files.put("sub/greet.jsp", "Hi <%= \"x\" %>\n");
        files.put("WEB-INF/tags/box.tag", "<div><jsp:doBody/></div>\n");
        files.put("tagpage.jsp", "<%@ taglib prefix=\"t\" tagdir=\"/WEB-INF/tags\" %>\n<t:box>IN</t:box>\n");
        files.put("frag.jspf", "FRAG(${param.x})\n");
        files.put("WEB-INF/lib/readme.txt", "not a tld\n");
        Path root = webapp(files);

        JspPrecompiler.Report report = JspPrecompiler.builder().webappRoot(root).run();

        assertThat(report.ok()).isTrue();
        assertThat(report.compiled()).isEqualTo(3);
        assertThat(report.failed()).isZero();
        assertThat(report.outcomes()).extracting(JspPrecompiler.Outcome::jspPath)
                .containsExactly("/hello.jsp", "/sub/greet.jsp", "/tagpage.jsp");
        assertThat(report.fragments()).containsExactly("/frag.jspf");
        assertThat(report.tagFiles()).containsExactly("/WEB-INF/tags/box.tag");
        assertThat(report.skipped()).isEqualTo(2);

        Path out = root.resolve("WEB-INF").resolve("classes");
        assertThat(out.resolve("META-INF/owc-jsp/manifest.properties")).isRegularFile();
        for (JspPrecompiler.Outcome o : report.outcomes()) {
            assertThat(o.ok()).isTrue();
            assertThat(o.classFile()).isNotNull();
            assertThat(out.resolve(o.classFile())).isRegularFile();
            assertThat(out.resolve("META-INF/owc-jsp/src/" + o.className() + ".java")).isRegularFile();
            assertThat(out.resolve("META-INF/owc-jsp/line-maps/" + o.className() + ".properties"))
                    .isRegularFile();
        }

        JspPrecompiledIndex index = JspPrecompiledIndex.load(out);
        assertThat(index.size()).isEqualTo(3);
        assertThat(index.lookup("/hello.jsp")).isNotNull();
        assertThat(index.lookup("/missing.jsp")).isNull();
        // JSP 3.1：无 contentType 时默认 text/html + 页面编码（未声明 → ISO-8859-1）。
        assertThat(index.lookup("/tagpage.jsp").contentType()).isEqualTo("text/html;charset=ISO-8859-1");
        JspLineMap map = index.lineMap(index.lookup("/hello.jsp"));
        assertThat(map.mappings().values()).contains(new SourcePos("/hello.jsp", 2));
    }

    @Test
    void precompilesTaglibPageUsingTldCustomTagByDefault() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/pretags.tld", ECHO_TLD);
        files.put("echo.jsp", "<%@ taglib prefix=\"pre\" uri=\"/pretags\" %>"
                + "x=<pre:echo value=\"${param.v}\"/>");
        Path root = webapp(files);

        JspPrecompiler.Report report = JspPrecompiler.builder().webappRoot(root).run();
        assertThat(report.ok()).as("report warnings=%s outcome=%s", report.warnings(), report.outcomes())
                .isTrue();
        assertThat(report.compiled()).isEqualTo(1);
        assertThat(report.outcomes().get(0).className()).startsWith("Jsp_");

        // 关闭 taglib：旧 translator 把 <pre:echo .../> 当模板文本（不展开标签），预编译仍成功但产物不同
        Path noTagOut = tempDir.resolve("out-notaglib");
        JspPrecompiler.Report noTaglib = JspPrecompiler.builder().webappRoot(root)
                .outDir(noTagOut)
                .options(JspOptions.builder().taglibEnabled(false).build())
                .run();
        assertThat(noTaglib.ok()).isTrue();
        Path out = root.resolve("WEB-INF").resolve("classes");
        String taglibJava = Files.readString(out.resolve("META-INF/owc-jsp/src/"
                + index(out).lookup("/echo.jsp").className() + ".java"), StandardCharsets.UTF_8);
        String plainJava = Files.readString(noTagOut.resolve("META-INF/owc-jsp/src/"
                + index(noTagOut).lookup("/echo.jsp").className() + ".java"), StandardCharsets.UTF_8);
        assertThat(taglibJava).contains("TagRuntime.execute");
        assertThat(plainJava).doesNotContain("TagRuntime.execute");
    }

    private static JspPrecompiledIndex index(Path out) {
        return JspPrecompiledIndex.load(out);
    }

    @Test
    void reportsCompileErrorWithJspLineAndCompilesOthers() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("good.jsp", "OK ${1 + 1}");
        files.put("bad.jsp", "line1\nline2\n<%\n    int broken = ;\n%>\nline6\n");
        Path root = webapp(files);

        JspPrecompiler.Report report = JspPrecompiler.builder().webappRoot(root).run();
        assertThat(report.ok()).isFalse();
        assertThat(report.compiled()).isEqualTo(1);
        assertThat(report.failed()).isEqualTo(1);
        JspPrecompiler.Outcome bad = report.outcomes().stream()
                .filter(o -> o.jspPath().equals("/bad.jsp")).findFirst().orElseThrow();
        assertThat(bad.ok()).isFalse();
        assertThat(bad.errorFile()).isEqualTo("/bad.jsp");
        assertThat(bad.errorLine()).isEqualTo(4);
        assertThat(bad.errorLocation()).isEqualTo("/bad.jsp:4");
        assertThat(bad.message()).contains("/bad.jsp:4");
        // 失败页面不产出 class/清单记录；成功页面照常写入
        Path out = root.resolve("WEB-INF").resolve("classes");
        JspPrecompiledIndex index = JspPrecompiledIndex.load(out);
        assertThat(index.lookup("/good.jsp")).isNotNull();
        assertThat(index.lookup("/bad.jsp")).isNull();
    }

    @Test
    void validateOnlyWritesNothing() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("ok.jsp", "OK ${1 + 1}");
        files.put("bad.jsp", "l1\n<% int x = ; %>\n");
        Path root = webapp(files);
        Path out = tempDir.resolve("out-validate");
        Path before = root.resolve("WEB-INF/classes");
        assertThat(before).doesNotExist();

        JspPrecompiler.Report report = JspPrecompiler.builder().webappRoot(root).outDir(out)
                .validateOnly(true).run();
        assertThat(report.validateOnly()).isTrue();
        assertThat(report.compiled()).isEqualTo(1);
        assertThat(report.failed()).isEqualTo(1);
        assertThat(out).doesNotExist();
        assertThat(before).doesNotExist();
        assertThat(Files.exists(root.resolve("META-INF"))).isFalse();

        // 再验证成功场景：仍不写任何文件
        Files.delete(root.resolve("bad.jsp"));
        JspPrecompiler.Report okOnly = JspPrecompiler.builder().webappRoot(root).outDir(out)
                .validateOnly(true).run();
        assertThat(okOnly.ok()).isTrue();
        assertThat(okOnly.compiled()).isEqualTo(1);
        assertThat(out).doesNotExist();
    }

    @Test
    void propertyGroupsApplyScriptingInvalidAndPageEncoding() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/web.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <jsp-config>
                    <jsp-property-group>
                      <url-pattern>/no-script/*</url-pattern>
                      <scripting-invalid>true</scripting-invalid>
                    </jsp-property-group>
                  </jsp-config>
                </web-app>
                """);
        files.put("no-script/a.jsp", "ok\n<%\n int x = 1;\n%>\n");
        files.put("script-ok.jsp", "<% int x = 1; %>ok");
        Path root = webapp(files);

        // 单元层：解析 web.xml 的 jsp-property-group 由 CLI 负责；此处直接构造 group 验证预编译器应用
        List<JspPropertyGroup> groups = List.of(new JspPropertyGroup(List.of("/no-script/*"), false,
                true, "", false, List.of(), List.of(), false));
        JspPrecompiler.Report report = JspPrecompiler.builder().webappRoot(root)
                .propertyGroups(groups).validateOnly(true).run();
        assertThat(report.ok()).isFalse();
        JspPrecompiler.Outcome bad = report.outcomes().stream()
                .filter(o -> o.jspPath().equals("/no-script/a.jsp")).findFirst().orElseThrow();
        assertThat(bad.errorFile()).isEqualTo("/no-script/a.jsp");
        assertThat(bad.errorLine()).isEqualTo(2);
        assertThat(bad.message()).contains("scripting-invalid");
        assertThat(report.outcomes().stream().filter(o -> o.jspPath().equals("/script-ok.jsp"))
                .findFirst().orElseThrow().ok()).isTrue();
    }

    @Test
    void includePatternsSelectFragmentsForStandaloneCompilation() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("a.jsp", "A");
        files.put("frag.jspf", "FRAG ${1 + 1}");
        Path root = webapp(files);

        JspPrecompiler.Report defaults = JspPrecompiler.builder().webappRoot(root)
                .validateOnly(true).run();
        assertThat(defaults.compiled()).isEqualTo(1);
        assertThat(defaults.fragments()).containsExactly("/frag.jspf");

        JspPrecompiler.Report onlyFrag = JspPrecompiler.builder().webappRoot(root)
                .includePatterns(List.of("**/*.jspf")).validateOnly(true).run();
        assertThat(onlyFrag.compiled()).isEqualTo(1);
        assertThat(onlyFrag.outcomes().get(0).jspPath()).isEqualTo("/frag.jspf");
        assertThat(onlyFrag.fragments()).isEmpty();
    }

    @Test
    void taglibMappingsFromWebXmlAreHonoured() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags.tld", ECHO_TLD.replace("/pretags", "/unused-uri"));
        files.put("page.jsp", "<%@ taglib prefix=\"pre\" uri=\"/mapped-uri\" %>"
                + "<pre:echo value=\"v\"/>");
        Path root = webapp(files);
        List<TaglibMapping> mappings = List.of(new TaglibMapping("/mapped-uri", "/WEB-INF/tags.tld"));

        JspPrecompiler.Report report = JspPrecompiler.builder().webappRoot(root)
                .taglibMappings(mappings).validateOnly(true).run();
        assertThat(report.ok()).as("warnings=%s outcomes=%s", report.warnings(), report.outcomes())
                .isTrue();
        assertThat(report.compiled()).isEqualTo(1);
    }

    @Test
    void precompiledIndexRoundTripsLineMap() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("m.jsp", "line1\nline2\n<%\n    int value = 1;\n%>\n${value}\n");
        Path root = webapp(files);
        Path out = tempDir.resolve("out-map");
        JspPrecompiler.Report report = JspPrecompiler.builder().webappRoot(root).outDir(out).run();
        assertThat(report.ok()).isTrue();

        JspPrecompiledIndex index = JspPrecompiledIndex.load(out);
        JspPrecompiledIndex.Entry entry = index.lookup("/m.jsp");
        assertThat(entry).isNotNull();
        JspLineMap map = index.lineMap(entry);
        assertThat(map.mappings().values()).contains(new SourcePos("/m.jsp", 4));
        // 生成类真能经 webapp 类加载器加载（写入 out 的 class 文件）
        ClassLoader cl = new java.net.URLClassLoader(new java.net.URL[] { out.toUri().toURL() },
                JspPrecompiler.class.getClassLoader());
        Class<?> cls = Class.forName("com.openweb.owc.jsp.generated." + entry.className(), true, cl);
        assertThat(HttpJspBase.class.isAssignableFrom(cls)).isTrue();
        ((java.net.URLClassLoader) cl).close();
    }

    @Test
    void globPatternMatchesZeroOrMoreDirectories() {
        assertThat(JspPrecompiler.globPattern("**/*.jsp").matcher("a.jsp").matches()).isTrue();
        assertThat(JspPrecompiler.globPattern("**/*.jsp").matcher("x/y/a.jsp").matches()).isTrue();
        assertThat(JspPrecompiler.globPattern("**/*.jsp").matcher("x/a.jspf").matches()).isFalse();
        assertThat(JspPrecompiler.globPattern("admin/**").matcher("admin/x/y.jsp").matches()).isTrue();
        assertThat(JspPrecompiler.globPattern("*.jspf").matcher("a.jspf").matches()).isTrue();
        assertThat(JspPrecompiler.globPattern("*.jspf").matcher("d/a.jspf").matches()).isFalse();
    }
}
