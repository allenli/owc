package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.http.Part;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.servlet.MultipartReader;

/**
 * 2026-12-26 第三轮审查 B-1 回归：WAF 的 {@link MultipartMetadata} 文件集必须与容器 multipart 解析一致
 * （否则 FILES 规则可被边界/Content-Type 变体绕过）。
 */
class WafMultipartMetadataConsistencyTest {

    @TempDir
    Path tempDir;

    private static String meta(List<MultipartMetadata.FilePart> files) {
        StringBuilder sb = new StringBuilder();
        for (MultipartMetadata.FilePart f : files) {
            sb.append(f.fieldName()).append('=').append(f.fileName()).append('#').append(f.size()).append(';');
        }
        return sb.toString();
    }

    private String parserMeta(byte[] body, String contentType) throws Exception {
        MultipartConfigElement cfg = new MultipartConfigElement(tempDir.toString(), -1, -1, 0);
        List<Part> parts = MultipartReader.parse(new ByteArrayInputStream(body), contentType, cfg,
                tempDir.toString(), body.length, null);
        StringBuilder sb = new StringBuilder();
        for (Part p : parts) {
            if (p.getSubmittedFileName() != null && !p.getSubmittedFileName().isEmpty()) {
                sb.append(p.getName()).append('=').append(p.getSubmittedFileName()).append('#')
                        .append(p.getSize()).append(';');
            }
        }
        return sb.toString();
    }

    private static String part(String name, String filename, String content) {
        return "Content-Disposition: form-data; name=\"" + name + "\"; filename=\"" + filename + "\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n" + content + "\r\n";
    }

    @Test
    void boundaryPrefixLineInFileContentDoesNotHideLaterParts() throws Exception {
        String boundary = "BBB";
        // decoy 文件内容含行首 `--BBBh: x`（boundary 前缀 + 非合法 delimiter 字符）→ 旧实现误当 boundary 后 break
        String decoy = "hello\r\n--BBBh: x\r\n\r\nworld";
        String body = "--" + boundary + "\r\n" + part("decoy", "decoy.txt", decoy)
                + "--" + boundary + "\r\n" + part("file", "shell.jsp", "<% evil %>")
                + "--" + boundary + "--\r\n";
        byte[] bytes = body.getBytes(StandardCharsets.ISO_8859_1);
        String ct = "multipart/form-data; boundary=" + boundary;
        List<MultipartMetadata.FilePart> files = MultipartMetadata.scan(bytes, ct, 100);
        assertThat(files).extracting(MultipartMetadata.FilePart::fileName)
                .containsExactly("decoy.txt", "shell.jsp");
        assertThat(meta(files)).as("WAF FILES 与容器 MultipartReader 一致").isEqualTo(parserMeta(bytes, ct));
    }

    @Test
    void contentTypeWithSuffixAfterMultipartFormDataStillScansFiles() throws Exception {
        String boundary = "BBB";
        String body = "--" + boundary + "\r\n" + part("file", "shell.jsp", "<% evil %>")
                + "--" + boundary + "--\r\n";
        byte[] bytes = body.getBytes(StandardCharsets.ISO_8859_1);
        // 容器 RequestImpl.isMultipart 用 startsWith("multipart/form-data") → 会解析；WAF 必须同样判定
        String ct = "multipart/form-datax; boundary=" + boundary;
        assertThat(MultipartMetadata.isMultipartFormData(ct)).isTrue();
        List<MultipartMetadata.FilePart> files = MultipartMetadata.scan(bytes, ct, 100);
        assertThat(files).extracting(MultipartMetadata.FilePart::fileName).containsExactly("shell.jsp");
        assertThat(meta(files)).as("WAF FILES 与容器 MultipartReader 一致（suffix 变体）").isEqualTo(parserMeta(bytes, ct));
    }

    @Test
    void firstBoundaryMustBeAtLineStartForBothWafAndContainer() throws Exception {
        String boundary = "BBB";
        // 2026-12-26 第三轮审查 B-1 残变体：首个 boundary 前多 1 字节（`x--BBB`）→ 容器旧实现仍解析出 shell.jsp，
        // 而 WAF 行首锚定 → FILES 为空 → 绕过。现在容器首个 boundary 也要求行首：WAF 为空 + 容器「boundary not found」。
        String body = "x--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"shell.jsp\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\nhello\r\n--" + boundary + "--\r\n";
        byte[] bytes = body.getBytes(StandardCharsets.ISO_8859_1);
        String ct = "multipart/form-data; boundary=" + boundary;
        assertThat(MultipartMetadata.scan(bytes, ct, 100)).isEmpty();
        // 容器已改为首 boundary 也要求行首：`x--BBB` 不再被当 boundary；它只会匹配到末尾 closing `--BBB--` → 0 part
        assertThat(parserMeta(bytes, ct)).isEmpty();
        // 对照：行首 boundary（加上正常 preamble 以换行结尾）→ 两端都能看到该文件
        String good = "preamble\r\n" + body.substring(1);
        byte[] goodBytes = good.getBytes(StandardCharsets.ISO_8859_1);
        assertThat(MultipartMetadata.scan(goodBytes, ct, 100)).extracting(MultipartMetadata.FilePart::fileName)
                .containsExactly("shell.jsp");
        assertThat(meta(MultipartMetadata.scan(goodBytes, ct, 100))).isEqualTo(parserMeta(goodBytes, ct));
    }

    private static InputStream chunked(byte[] body, int chunk) {
        return new InputStream() {
            private int pos;

            @Override
            public int read() {
                return pos < body.length ? body[pos++] & 0xff : -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (pos >= body.length) {
                    return -1;
                }
                int n = Math.min(Math.min(chunk, len), body.length - pos);
                System.arraycopy(body, pos, b, off, n);
                pos += n;
                return n;
            }
        };
    }

    private String parserMetaChunked(byte[] body, String contentType, int chunk) throws Exception {
        MultipartConfigElement cfg = new MultipartConfigElement(tempDir.toString(), -1, -1, 0);
        List<Part> parts = MultipartReader.parse(chunked(body, chunk), contentType, cfg,
                tempDir.toString(), body.length, null);
        StringBuilder sb = new StringBuilder();
        for (Part p : parts) {
            if (p.getSubmittedFileName() != null && !p.getSubmittedFileName().isEmpty()) {
                sb.append(p.getName()).append('=').append(p.getSubmittedFileName()).append('#')
                        .append(p.getSize()).append(';');
            }
        }
        return sb.toString();
    }

    @Test
    void chunkedInputKeepsLookaheadBytesForInvalidBoundaryCandidates() throws Exception {
        // 2026-12-26 第三轮审查 R-2：decoy 内容含行首 `--BBBh: x`（无效 boundary 候选，后缀跨读块边界）→
        // lookahead 判无效时不得丢字节；分块（1/16/1024）路径的 part 内容/尺寸必须与整包 WAF 一致。
        String boundary = "BBB";
        String decoy = "hello\r\n--BBBh: x\r\n\r\nworld";
        String body = "--" + boundary + "\r\n" + part("decoy", "decoy.txt", decoy)
                + "--" + boundary + "\r\n" + part("file", "shell.jsp", "<% evil %>")
                + "--" + boundary + "--\r\n";
        byte[] bytes = body.getBytes(StandardCharsets.ISO_8859_1);
        String ct = "multipart/form-data; boundary=" + boundary;
        String wafMeta = meta(MultipartMetadata.scan(bytes, ct, 100));
        assertThat(wafMeta).isEqualTo("decoy=decoy.txt#25;file=shell.jsp#10;");
        for (int chunk : new int[] {1, 16, 1024}) {
            assertThat(parserMetaChunked(bytes, ct, chunk))
                    .as("分块 %d 字节：容器 part 尺寸/文件名须与整包 WAF FILES 一致", chunk)
                    .isEqualTo(wafMeta);
        }
        // 单 part 内容 `a\r\n--BBBX\r\nb`：逐字节喂入也不得截断/报 header terminator not found
        String content = "a\r\n--BBBX\r\nb";
        String body2 = "--" + boundary + "\r\n" + part("f", "a.txt", content) + "--" + boundary + "--\r\n";
        byte[] bytes2 = body2.getBytes(StandardCharsets.ISO_8859_1);
        assertThat(meta(MultipartMetadata.scan(bytes2, ct, 100))).isEqualTo("f=a.txt#" + content.length() + ";");
        assertThat(parserMetaChunked(bytes2, ct, 1)).isEqualTo("f=a.txt#" + content.length() + ";");
        MultipartConfigElement cfg = new MultipartConfigElement(tempDir.toString(), -1, -1, 0);
        List<Part> parts = MultipartReader.parse(chunked(bytes2, 1), ct, cfg, tempDir.toString(),
                bytes2.length, null);
        assertThat(parts).hasSize(1);
        try (InputStream in = parts.get(0).getInputStream()) {
            assertThat(new String(in.readAllBytes(), StandardCharsets.ISO_8859_1)).isEqualTo(content);
        }
    }

    @Test
    void regularMultipartFilesMatchContainerParser() throws Exception {
        String boundary = "----owcConsistency";
        String body = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"title\"\r\n\r\nhello\r\n"
                + "--" + boundary + "\r\n" + part("file", "a.txt", "alpha")
                + "--" + boundary + "\r\n" + part("file", "b.bin", "bravo-bravo")
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"empty\"; filename=\"\"\r\n\r\n\r\n"
                + "--" + boundary + "--\r\n";
        byte[] bytes = body.getBytes(StandardCharsets.ISO_8859_1);
        String ct = "multipart/form-data; boundary=" + boundary;
        List<MultipartMetadata.FilePart> files = MultipartMetadata.scan(bytes, ct, 100);
        assertThat(files).extracting(MultipartMetadata.FilePart::fileName).containsExactly("a.txt", "b.bin");
        assertThat(meta(files)).isEqualTo(parserMeta(bytes, ct));
    }
}
