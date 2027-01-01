package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.core.config.JsonConfigManager;

class UploadInspectorTest {

    @TempDir
    Path tempDir;

    private UploadInspector inspector(String uploadJson, Path dir) throws Exception {
        Path f = dir.resolve("cfg-" + System.nanoTime() + ".json");
        Files.writeString(f, "{\"waf\": {\"upload\": " + uploadJson + "}}");
        ConfigNode root = JsonConfigManager.create(f).root();
        return new UploadInspector(WafFeatureConfig.from(root.child("waf"), dir).upload);
    }

    private static byte[] multipart(String boundary, String filename, String contentType, byte[] content) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        String pre = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + filename
                + "\"\r\nContent-Type: " + contentType + "\r\n\r\n";
        bos.writeBytes(pre.getBytes(StandardCharsets.ISO_8859_1));
        bos.writeBytes(content);
        bos.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.ISO_8859_1));
        return bos.toByteArray();
    }

    private static WafRequestContext ctx(String path, String boundary, byte[] body) {
        Map<String, List<String>> h = new LinkedHashMap<>();
        h.put("Host", List.of("example.test"));
        h.put("Content-Type", List.of("multipart/form-data; boundary=" + boundary));
        return WafRequestContext.forTestBytes("POST", path, null, body, h, "1.2.3.4");
    }

    private static final byte[] PNG = new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3, 4};

    @Test
    void maliciousExtensionBlocked() throws Exception {
        UploadInspector in = inspector("{\"enabled\": true, \"paths\": [\"/upload\"]}", tempDir);
        byte[] body = multipart("B1", "shell.jsp", "application/octet-stream", "x".getBytes());
        List<UploadInspector.Finding> fs = in.inspect(ctx("/upload", "B1", body));
        assertThat(fs).isNotEmpty();
        assertThat(fs.get(0).code()).isEqualTo("UPLOAD-EXT");
    }

    @Test
    void doubleExtensionBlocked() throws Exception {
        UploadInspector in = inspector("{\"enabled\": true, \"paths\": [\"/upload\"]}", tempDir);
        byte[] body = multipart("B2", "pic.jsp.jpg", "image/jpeg", PNG);
        List<UploadInspector.Finding> fs = in.inspect(ctx("/upload", "B2", body));
        assertThat(fs).isNotEmpty();
        assertThat(fs.get(0).code()).isEqualTo("UPLOAD-EXT");
    }

    @Test
    void normalPngAndTxtPass() throws Exception {
        UploadInspector in = inspector("{\"enabled\": true, \"paths\": [\"/upload\"]}", tempDir);
        assertThat(in.inspect(ctx("/upload", "B3", multipart("B3", "logo.png", "image/png", PNG)))).isEmpty();
        assertThat(in.inspect(ctx("/upload", "B4", multipart("B4", "note.txt", "text/plain", "hello".getBytes())))).isEmpty();
    }

    @Test
    void mimeMismatchAndEmbeddedScriptDetected() throws Exception {
        UploadInspector in = inspector("{\"enabled\": true, \"paths\": [\"/upload\"]}", tempDir);
        byte[] fake = "<html><script>alert(1)</script></html>".getBytes();
        List<UploadInspector.Finding> fs = in.inspect(ctx("/upload", "B5", multipart("B5", "photo.png", "image/png", fake)));
        assertThat(fs).isNotEmpty();
        assertThat(fs.get(0).code()).isEqualTo("UPLOAD-MIME");
        // 真 PNG 魔数但尾部含脚本
        byte[] pngScript = new byte[PNG.length + 30];
        System.arraycopy(PNG, 0, pngScript, 0, PNG.length);
        System.arraycopy("<script>alert(1)</script>".getBytes(), 0, pngScript, PNG.length, 25);
        List<UploadInspector.Finding> fs2 = in.inspect(ctx("/upload", "B6", multipart("B6", "photo.png", "image/png", pngScript)));
        assertThat(fs2).isNotEmpty();
        assertThat(fs2.get(0).code()).isEqualTo("UPLOAD-EMBEDDED-SCRIPT");
    }

    @Test
    void webshellHeuristicDetected() throws Exception {
        UploadInspector in = inspector("{\"enabled\": true, \"paths\": [\"/upload\"]}", tempDir);
        String shell = "<?php @eval($_POST['cmd']); ?> Runtime.getRuntime().exec(cmd);";
        List<UploadInspector.Finding> fs = in.inspect(ctx("/upload", "B7",
                multipart("B7", "avatar.txt", "text/plain", shell.getBytes())));
        assertThat(fs).isNotEmpty();
        assertThat(fs.get(0).code()).isEqualTo("UPLOAD-WEBSHELL");
    }

    @Test
    void filenameTraversalDetected() throws Exception {
        UploadInspector in = inspector("{\"enabled\": true, \"paths\": [\"/upload\"]}", tempDir);
        List<UploadInspector.Finding> fs = in.inspect(ctx("/upload", "B8",
                multipart("B8", "..\\evil.txt", "text/plain", "x".getBytes())));
        assertThat(fs).isNotEmpty();
        assertThat(fs.get(0).code()).isEqualTo("UPLOAD-NAME");
    }

    @Test
    void allowExtensionsWhitelistMode() throws Exception {
        UploadInspector in = inspector("{\"enabled\": true, \"paths\": [\"/upload\"], \"allowExtensions\": [\".png\", \".txt\"]}", tempDir);
        assertThat(in.inspect(ctx("/upload", "B9", multipart("B9", "a.pdf", "application/pdf", "%PDF-1.4".getBytes())))).isNotEmpty();
        assertThat(in.inspect(ctx("/upload", "B10", multipart("B10", "a.png", "image/png", PNG)))).isEmpty();
    }

    @Test
    void pathNotConfiguredIsIgnored() throws Exception {
        UploadInspector in = inspector("{\"enabled\": true, \"paths\": [\"/upload\"]}", tempDir);
        assertThat(in.inspect(ctx("/other", "B11", multipart("B11", "x.jsp", "text/plain", "x".getBytes())))).isEmpty();
    }
}
