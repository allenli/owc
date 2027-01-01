package com.openweb.owc.deployer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WarExtractorTest {

    @TempDir
    Path tempDir;

    static Path zip(Path zipFile, Map<String, String> entries) throws IOException {
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zipFile))) {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return zipFile;
    }

    @Test
    void extractsNormalWar() throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("WEB-INF/web.xml", "<web-app/>");
        entries.put("WEB-INF/classes/demo/Hello.txt", "hello-class");
        entries.put("static/index.html", "<h1>hi</h1>");
        entries.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n");
        Path war = zip(tempDir.resolve("demo.war"), entries);

        Path dest = tempDir.resolve("expanded");
        Path root = new WarExtractor().extract(war, dest);

        assertThat(root).isEqualTo(dest.toAbsolutePath().normalize());
        assertThat(Files.readString(root.resolve("WEB-INF/web.xml"))).isEqualTo("<web-app/>");
        assertThat(Files.readString(root.resolve("WEB-INF/classes/demo/Hello.txt"))).isEqualTo("hello-class");
        assertThat(Files.readString(root.resolve("static/index.html"))).isEqualTo("<h1>hi</h1>");
    }

    @Test
    void rejectsZipSlipTraversalEntries() throws Exception {
        Path war = zip(tempDir.resolve("evil.war"), Map.of("../evil.txt", "pwned"));
        Path dest = tempDir.resolve("out");

        assertThatThrownBy(() -> new WarExtractor().extract(war, dest))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("path traversal");
        assertThat(tempDir.resolve("evil.txt")).doesNotExist();
        assertThat(dest).doesNotExist();
    }

    @Test
    void rejectsNestedTraversalEntries() throws Exception {
        Path war = zip(tempDir.resolve("evil2.war"), Map.of("WEB-INF/../../escape.txt", "pwned"));
        assertThatThrownBy(() -> new WarExtractor().extract(war, tempDir.resolve("out2")))
                .isInstanceOf(DeployException.class);
        assertThat(tempDir.resolve("escape.txt")).doesNotExist();
    }

    @Test
    void rejectsAbsoluteEntryPaths() throws Exception {
        Path war = zip(tempDir.resolve("abs.war"), Map.of("/tmp/owc-evil-abs.txt", "pwned"));
        assertThatThrownBy(() -> new WarExtractor().extract(war, tempDir.resolve("out3")))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("absolute");
        assertThat(Path.of("/tmp/owc-evil-abs.txt")).doesNotExist();
    }

    @Test
    void rejectsBackslashTraversalEntries() throws Exception {
        Path war = zip(tempDir.resolve("bs.war"), Map.of("..\\evil-bs.txt", "pwned"));
        assertThatThrownBy(() -> new WarExtractor().extract(war, tempDir.resolve("out4")))
                .isInstanceOf(DeployException.class);
        assertThat(tempDir.resolve("evil-bs.txt")).doesNotExist();
    }

    @Test
    void rejectsTooManyEntries() throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("a.txt", "1");
        entries.put("b.txt", "2");
        entries.put("c.txt", "3");
        Path war = zip(tempDir.resolve("many.war"), entries);

        assertThatThrownBy(() -> new WarExtractor(1_000_000, 2).extract(war, tempDir.resolve("out5")))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("too many entries");
        assertThat(tempDir.resolve("out5")).doesNotExist();
    }

    @Test
    void rejectsExtractionExceedingSizeLimit() throws Exception {
        Path war = zip(tempDir.resolve("big.war"), Map.of("big.txt", "x".repeat(200)));
        assertThatThrownBy(() -> new WarExtractor(100, 100).extract(war, tempDir.resolve("out6")))
                .isInstanceOf(DeployException.class)
                .hasMessageContaining("size exceeds limit");
        assertThat(tempDir.resolve("out6")).doesNotExist();
    }

    @Test
    void clearsPreviousExpansionOnReExtract() throws Exception {
        Path war = zip(tempDir.resolve("re.war"), Map.of("new.txt", "new"));
        Path dest = tempDir.resolve("out7");
        Files.createDirectories(dest);
        Files.writeString(dest.resolve("stale.txt"), "stale");

        new WarExtractor().extract(war, dest);

        assertThat(dest.resolve("stale.txt")).doesNotExist();
        assertThat(dest.resolve("new.txt")).exists();
    }
}
