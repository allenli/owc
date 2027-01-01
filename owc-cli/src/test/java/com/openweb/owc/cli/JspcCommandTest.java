package com.openweb.owc.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.jsp.JspPrecompiledIndex;

/**
 * JSP P3：{@code owc jspc} CLI 测试（直接调用 {@link CliMain#run}，不经 dist/冒烟）——
 * 成功预编译/产物、编译失败 JSP 行号、--validate-only 不写文件、用法错误退出码、web.xml property-group、
 * 默认 taglib / --no-taglib、--include、--classpath、默认输出目录。
 */
class JspcCommandTest {

    @TempDir
    Path tempDir;

    private record Run(int code, String out, String err) {
    }

    private Run run(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = CliMain.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Run(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private Path webapp(String name, Map<String, String> files) throws Exception {
        Path root = tempDir.resolve(name);
        Files.createDirectories(root);
        for (Map.Entry<String, String> e : files.entrySet()) {
            Path f = root.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue(), StandardCharsets.UTF_8);
        }
        return root;
    }

    private static Map<String, String> validFiles() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("hello.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>\nHello ${1 + 2}\n");
        files.put("WEB-INF/tags/box.tag", "<b><jsp:doBody/></b>\n");
        files.put("tagpage.jsp", "<%@ taglib prefix=\"t\" tagdir=\"/WEB-INF/tags\" %>\n<t:box>IN</t:box>\n");
        files.put("frag.jspf", "FRAG\n");
        return files;
    }

    // ------------------------------------------------------------------

    @Test
    void jspcCompilesWebappAndWritesArtifacts() throws Exception {
        Path root = webapp("w-ok", validFiles());
        Path out = tempDir.resolve("out-ok");

        Run run = run("jspc", "--webapp", root.toString(), "--out", out.toString());

        assertThat(run.code()).isZero();
        assertThat(run.err()).isEmpty();
        assertThat(run.out()).contains("[OK] /hello.jsp").contains("[OK] /tagpage.jsp")
                .contains("precompile compiled=2 failed=0")
                .contains("fragments=1").contains("tagFiles=1")
                .contains("out=" + out);
        assertThat(out.resolve("META-INF/owc-jsp/manifest.properties")).isRegularFile();
        JspPrecompiledIndex index = JspPrecompiledIndex.load(out);
        assertThat(index.size()).isEqualTo(2);
        assertThat(index.lookup("/hello.jsp")).isNotNull();
        assertThat(index.lookup("/tagpage.jsp")).isNotNull();
        assertThat(out.resolve(index.lookup("/hello.jsp").lineMapResource())).isRegularFile();
        assertThat(out.resolve("com/openweb/owc/jsp/generated/"
                + index.lookup("/hello.jsp").className() + ".class")).isRegularFile();
    }

    @Test
    void jspcReportsCompileErrorsWithJspLineAndExitCode1() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("good.jsp", "OK ${1 + 1}");
        files.put("bad.jsp", "line1\nline2\n<%\n    int broken = ;\n%>\n");
        Path root = webapp("w-bad", files);
        Path out = tempDir.resolve("out-bad");

        Run run = run("jspc", "--webapp", root.toString(), "--out", out.toString());

        assertThat(run.code()).isEqualTo(1);
        assertThat(run.err()).contains("[FAIL] /bad.jsp:4").contains("/bad.jsp:4: illegal start of expression");
        assertThat(run.out()).contains("[OK] /good.jsp").contains("compiled=1 failed=1");
        JspPrecompiledIndex index = JspPrecompiledIndex.load(out);
        assertThat(index.lookup("/good.jsp")).isNotNull();
        assertThat(index.lookup("/bad.jsp")).isNull();
    }

    @Test
    void validateOnlyWritesNoFilesAndReportsFailures() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("ok.jsp", "OK ${1 + 1}");
        files.put("bad.jsp", "l1\n<% int x = ; %>\n");
        Path root = webapp("w-validate", files);
        Path out = tempDir.resolve("out-validate");

        Run bad = run("jspc", "--webapp", root.toString(), "--out", out.toString(), "--validate-only");
        assertThat(bad.code()).isEqualTo(1);
        assertThat(bad.err()).contains("/bad.jsp:2");
        assertThat(bad.out()).contains("validate-only").contains("no files written");
        assertThat(out).doesNotExist();
        assertThat(root.resolve("WEB-INF/classes")).doesNotExist();

        Files.delete(root.resolve("bad.jsp"));
        Run ok = run("jspc", "--webapp", root.toString(), "--out", out.toString(), "--validate-only");
        assertThat(ok.code()).isZero();
        assertThat(ok.out()).contains("compiled=1 failed=0").contains("no files written");
        assertThat(out).doesNotExist();
        assertThat(root.resolve("WEB-INF/classes")).doesNotExist();
    }

    @Test
    void usageErrorsReturnExitCode2() throws Exception {
        Path root = webapp("w-usage", Map.of("ok.jsp", "OK"));
        Path notDir = tempDir.resolve("not-a-dir.txt");
        Files.writeString(notDir, "x");

        assertThat(run("jspc").code()).isEqualTo(2);
        assertThat(run("jspc").err()).contains("--webapp DIR is required");

        Run unknown = run("jspc", "--webapp", root.toString(), "--bogus", "x");
        assertThat(unknown.code()).isEqualTo(2);
        assertThat(unknown.err()).contains("unknown option '--bogus'");

        Run missingDir = run("jspc", "--webapp", tempDir.resolve("nope").toString());
        assertThat(missingDir.code()).isEqualTo(2);
        assertThat(missingDir.err()).contains("not a directory");

        Run outIsFile = run("jspc", "--webapp", root.toString(), "--out", notDir.toString());
        assertThat(outIsFile.code()).isEqualTo(2);
        assertThat(outIsFile.err()).contains("--out is not a directory");

        Run badClasspath = run("jspc", "--webapp", root.toString(), "--classpath",
                tempDir.resolve("nope.jar").toString());
        assertThat(badClasspath.code()).isEqualTo(2);
        assertThat(badClasspath.err()).contains("--classpath entry does not exist");

        Run missingWebxml = run("jspc", "--webapp", root.toString(), "--webxml",
                tempDir.resolve("no-web.xml").toString());
        assertThat(missingWebxml.code()).isEqualTo(2);
        assertThat(missingWebxml.err()).contains("--webxml is not a regular file");

        Run help = run("jspc", "--help");
        assertThat(help.code()).isZero();
        assertThat(help.out()).contains("owc jspc --webapp DIR").contains("--validate-only");
    }

    @Test
    void defaultOutDirIsWebInfClassesAndDiscoverySkipsIt() throws Exception {
        Path root = webapp("w-default", Map.of("a.jsp", "A ${1 + 1}"));
        Run first = run("jspc", "--webapp", root.toString());
        assertThat(first.code()).isZero();
        Path out = root.resolve("WEB-INF/classes");
        assertThat(out.resolve("META-INF/owc-jsp/manifest.properties")).isRegularFile();
        assertThat(first.out()).contains("compiled=1");

        // 再次运行：不把 WEB-INF/classes 下产物（manifest/源）当作 JSP 源；结果稳定
        Run second = run("jspc", "--webapp", root.toString());
        assertThat(second.code()).isZero();
        assertThat(second.out()).contains("compiled=1 failed=0");
    }

    @Test
    void webXmlPropertyGroupsAndTaglibMappingsAreApplied() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/tags/box.tag", "<b><jsp:doBody/></b>\n");
        files.put("WEB-INF/mytags.tld", """
                <?xml version="1.0" encoding="UTF-8"?>
                <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
                  <tlib-version>1.0</tlib-version>
                  <short-name>mt</short-name>
                  <tag-file><name>box</name><path>/WEB-INF/tags/box.tag</path></tag-file>
                </taglib>
                """);
        files.put("WEB-INF/web.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                  <jsp-config>
                    <taglib>
                      <taglib-uri>/mapped-tags</taglib-uri>
                      <taglib-location>/WEB-INF/mytags.tld</taglib-location>
                    </taglib>
                    <jsp-property-group>
                      <url-pattern>/strict/*</url-pattern>
                      <scripting-invalid>true</scripting-invalid>
                    </jsp-property-group>
                  </jsp-config>
                </web-app>
                """);
        files.put("mapped.jsp", "<%@ taglib prefix=\"m\" uri=\"/mapped-tags\" %>\n<m:box>OK</m:box>\n");
        files.put("strict/bad.jsp", "ok\n<%\n int x = 1;\n%>\n");
        files.put("free/good.jsp", "<% int x = 1; %>ok\n");
        Path root = webapp("w-webxml", files);
        Path out = tempDir.resolve("out-webxml");

        Run run = run("jspc", "--webapp", root.toString(), "--out", out.toString());

        assertThat(run.code()).isEqualTo(1);
        assertThat(run.out()).contains("[OK] /mapped.jsp").contains("[OK] /free/good.jsp");
        assertThat(run.err()).contains("[FAIL] /strict/bad.jsp")
                .contains("/strict/bad.jsp:2")
                .contains("scripting-invalid");
        assertThat(run.out()).contains("compiled=2 failed=1");
    }

    @Test
    void noTaglibDisablesTaglibModeAndIncludeSelectsTargets() throws Exception {
        Path root = webapp("w-notaglib", validFiles());
        Path outOn = tempDir.resolve("out-taglib-on");
        Path outOff = tempDir.resolve("out-taglib-off");

        Run on = run("jspc", "--webapp", root.toString(), "--out", outOn.toString());
        assertThat(on.code()).isZero();
        JspPrecompiledIndex idxOn = JspPrecompiledIndex.load(outOn);
        String javaOn = Files.readString(outOn.resolve("META-INF/owc-jsp/src/"
                + idxOn.lookup("/tagpage.jsp").className() + ".java"), StandardCharsets.UTF_8);
        assertThat(javaOn).contains("TagRuntime.executeTagFile");

        Run off = run("jspc", "--webapp", root.toString(), "--out", outOff.toString(), "--no-taglib");
        assertThat(off.code()).isZero();
        JspPrecompiledIndex idxOff = JspPrecompiledIndex.load(outOff);
        String javaOff = Files.readString(outOff.resolve("META-INF/owc-jsp/src/"
                + idxOff.lookup("/tagpage.jsp").className() + ".java"), StandardCharsets.UTF_8);
        assertThat(javaOff).doesNotContain("TagRuntime.executeTagFile");

        // --include 选择 .jspf 作为独立编译目标；--classpath 接受存在的目录
        Path cp = tempDir.resolve("extra-cp");
        Files.createDirectories(cp);
        Run include = run("jspc", "--webapp", root.toString(), "--include", "**/*.jspf",
                "--classpath", cp.toString(), "--validate-only");
        assertThat(include.code()).isZero();
        assertThat(include.out()).contains("[OK] /frag.jspf").contains("compiled=1 failed=0");
    }

    @Test
    void jspcHelpIsListedInCliHelp() {
        Run help = run("help");
        assertThat(help.code()).isZero();
        assertThat(help.out()).contains("jspc --webapp DIR");
    }
}
