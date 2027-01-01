package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.jsp.taglib.TagLibrary;
import com.openweb.owc.jsp.taglib.TaglibMapping;
import com.openweb.owc.jsp.taglib.TaglibRegistry;
import com.openweb.owc.jsp.taglib.TldCache;

/**
 * JSP P3：TLD 解析缓存 + {@link JspServlet#warmup()} 预扫（首请求前构建 TLD 注册表）单元测试。
 */
class TldCacheTest {

    @TempDir
    Path tempDir;

    private static final String TLD_TEMPLATE = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version>
              <short-name>%s</short-name>
              <uri>%s</uri>
              <tag>
                <name>echo</name>
                <tag-class>owctest.tags.PrecompileEchoTag</tag-class>
                <body-content>empty</body-content>
              </tag>
            </taglib>
            """;

    @BeforeEach
    void reset() {
        TldCache.clear();
    }

    @AfterEach
    void cleanup() {
        TldCache.clear();
    }

    private Path webapp(Map<String, String> files) throws IOException {
        Path root = tempDir.resolve("webapp");
        Files.createDirectories(root);
        for (Map.Entry<String, String> e : files.entrySet()) {
            Path f = root.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue(), StandardCharsets.UTF_8);
        }
        return root;
    }

    private static JspOptions taglibOptions() {
        return JspOptions.builder().taglibEnabled(true).build();
    }

    @Test
    void secondRegistryBuildHitsCacheAndSharesParsedLibrary() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/pretags.tld", TLD_TEMPLATE.formatted("pre", "/pretags"));
        Path root = webapp(files);

        TldCache.clear();
        TaglibRegistry first = TaglibRegistry.build(root, java.util.List.of(), taglibOptions());
        TldCache.Stats afterFirst = TldCache.stats();
        assertThat(afterFirst.misses()).isGreaterThanOrEqualTo(1);
        assertThat(afterFirst.hits()).isZero();

        TaglibRegistry second = TaglibRegistry.build(root, java.util.List.of(), taglibOptions());
        TldCache.Stats afterSecond = TldCache.stats();
        assertThat(afterSecond.hits()).isEqualTo(afterFirst.hits() + 1);
        assertThat(afterSecond.misses()).isEqualTo(afterFirst.misses());
        TagLibrary a = first.resolve("/pretags");
        TagLibrary b = second.resolve("/pretags");
        assertThat(a).isNotNull();
        assertThat(b).isSameAs(a);
        assertThat(a.tag("echo")).isNotNull();
    }

    @Test
    void changedTldFingerprintInvalidatesCachedEntry() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/pretags.tld", TLD_TEMPLATE.formatted("pre", "/pretags"));
        Path root = webapp(files);
        Path tld = root.resolve("WEB-INF/pretags.tld");

        TaglibRegistry first = TaglibRegistry.build(root, java.util.List.of(), taglibOptions());
        assertThat(first.resolve("/pretags")).isNotNull();
        long missesBefore = TldCache.stats().misses();

        // 改内容 + 改 mtime/size → 指纹变化 → 重新解析（development 重建注册表时拿到新 TLD）
        String changed = TLD_TEMPLATE.formatted("pre2", "/pretags2");
        Files.writeString(tld, changed, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(tld, FileTime.fromMillis(System.currentTimeMillis() + 5000));
        TldCache.clear();
        TaglibRegistry second = TaglibRegistry.build(root, java.util.List.of(), taglibOptions());
        assertThat(TldCache.stats().misses()).isGreaterThanOrEqualTo(1);
        assertThat(second.resolve("/pretags2")).isNotNull();
        assertThat(second.resolve("/pretags")).isNull();
        assertThat(missesBefore).isGreaterThan(0);
    }

    @Test
    void tldsInsideJarsAreAlsoCached() throws Exception {
        Path root = tempDir.resolve("webapp-jar");
        Files.createDirectories(root.resolve("WEB-INF/lib"));
        Path jar = root.resolve("WEB-INF/lib/tags.jar");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(jar))) {
            zos.putNextEntry(new ZipEntry("META-INF/pretags.tld"));
            zos.write(TLD_TEMPLATE.formatted("pre", "/jartags").getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        TldCache.clear();
        TaglibRegistry first = TaglibRegistry.build(root, java.util.List.of(), taglibOptions());
        assertThat(first.resolve("/jartags")).isNotNull();
        long hitsAfterFirst = TldCache.stats().hits();

        TaglibRegistry second = TaglibRegistry.build(root, java.util.List.of(), taglibOptions());
        assertThat(TldCache.stats().hits()).isGreaterThan(hitsAfterFirst);
        assertThat(second.resolve("/jartags")).isSameAs(first.resolve("/jartags"));
    }

    @Test
    void directTldPathResolutionUsesCache() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/pretags.tld", TLD_TEMPLATE.formatted("pre", "/pretags"));
        Path root = webapp(files);
        TaglibRegistry reg = TaglibRegistry.build(root, java.util.List.of(), taglibOptions());
        long hitsBefore = TldCache.stats().hits();
        // 以 / 开头的 TLD 文件路径（惰性解析）也走 TldCache；第二次命中
        TagLibrary a = reg.resolve("/WEB-INF/pretags.tld");
        TagLibrary b = reg.resolve("/WEB-INF/pretags.tld");
        assertThat(a).isNotNull();
        assertThat(b).isSameAs(a);
        assertThat(TldCache.stats().hits()).isGreaterThanOrEqualTo(hitsBefore + 1);
    }

    @Test
    void warmupBuildsTldRegistryBeforeFirstRequest() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/pretags.tld", TLD_TEMPLATE.formatted("pre", "/pretags"));
        files.put("page.jsp", "hi");
        Path root = webapp(files);
        JspServlet servlet = new JspServlet(root, tempDir.resolve("work"), taglibOptions());
        assertThat(servlet.runtimeReady()).isFalse();

        servlet.warmup();

        assertThat(servlet.runtimeReady()).isTrue();
        assertThat(servlet.taglibRegistry()).isNotNull();
        assertThat(servlet.taglibRegistry().resolve("/pretags")).isNotNull();
        assertThat(servlet.cachedCount()).isZero(); // warmup 只预扫 TLD/初始化运行时，不预编译页面

        // 幂等：再次 warmup 不重复扫描（TLD 缓存命中）
        long hitsBefore = TldCache.stats().hits();
        servlet.warmup();
        assertThat(servlet.runtimeReady()).isTrue();
        assertThat(TldCache.stats().hits()).isEqualTo(hitsBefore);
    }

    @Test
    void taglibMappingsAreHonouredAtRegistryBuild() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("WEB-INF/mapped.tld", TLD_TEMPLATE.formatted("pre", "/unused"));
        Path root = webapp(files);
        TaglibRegistry reg = TaglibRegistry.build(root,
                java.util.List.of(new TaglibMapping("/mapped", "/WEB-INF/mapped.tld")), taglibOptions());
        assertThat(reg.resolve("/mapped")).isNotNull();
    }
}
