package com.openweb.owc.waf;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 上传/木马（webshell）检测（OWC-DESIGN-009 §6.F，P2 实现）。
 *
 * <p>仅对 {@code waf.upload.paths} 命中且为 {@code multipart/form-data} 的请求生效；解析 raw body（≤ 请求体检查上限）
 * 的 part filename/content，执行四层检测：</p>
 * <ol>
 *   <li>扩展名：黑名单（web 可执行/脚本/库）或 {@code allowExtensions} 白名单模式；含双扩展名（a.jsp.jpg）；</li>
 *   <li>文件名异常：路径分隔符、{@code ..}、控制字符、尾随点/空格、超长；</li>
 *   <li>内容嗅探（contentSniff）：声明 image/* 但魔数不符；图片/文档中出现 {@code <script}/{@code <?php}/{@code <%}；</li>
 *   <li>webshell 启发式（webshellHeuristics）：脚本反射/执行特征串（保守模式）。</li>
 * </ol>
 * <p>不做落盘/隔离/重命名（应用职责）；不接外部 AV（零外部实现约束）。</p>
 */
public final class UploadInspector {

    public record Finding(String fileName, String code, String message) {
    }

    private static final List<Pattern> WEBSHELL = List.of(
            Pattern.compile("(?is)Runtime\\s*\\.\\s*getRuntime\\s*\\(\\s*\\)"),
            Pattern.compile("(?is)ProcessBuilder\\s*\\("),
            Pattern.compile("(?is)getRuntime\\s*\\(\\s*\\)\\s*\\.\\s*exec"),
            Pattern.compile("(?is)\\b(?:eval|assert)\\s*\\(\\s*\\$"),
            Pattern.compile("(?is)\\b(?:base64_decode|shell_exec|passthru|system|popen|proc_open)\\s*\\("),
            Pattern.compile("(?is)<?php\\b"),
            Pattern.compile("(?is)<%\\s*(?:@|!|\\s|=)"),
            Pattern.compile("(?is)<%\\s*(?:Runtime|ProcessBuilder|exec|eval)"),
            Pattern.compile("(?is)Request\\.(?:Form|QueryString)\\b"),
            Pattern.compile("(?is)\\bWScript\\.Shell\\b"),
            Pattern.compile("(?is)\\bcmd\\.exe\\b|\\bpowershell(?:\\.exe)?\\b")
    );

    private final WafFeatureConfig.Upload cfg;
    private final List<Pattern> paths = new ArrayList<>();

    public UploadInspector(WafFeatureConfig.Upload cfg) {
        this.cfg = cfg;
        for (String p : cfg.paths) {
            try {
                paths.add(Pattern.compile(p));
            } catch (PatternSyntaxException ignored) {
                // ignore invalid path pattern
            }
        }
    }

    public boolean pathMatches(String path) {
        for (Pattern p : paths) {
            if (p.matcher(path).find()) {
                return true;
            }
        }
        return false;
    }

    /** 检测上传请求；返回 findings（空 = 未命中）。 */
    public List<Finding> inspect(WafRequestContext ctx) {
        if (paths.isEmpty() || !pathMatches(ctx.path())) {
            return List.of();
        }
        String ct = ctx.firstHeader("content-type");
        if (ct == null || !ct.toLowerCase(Locale.ROOT).startsWith("multipart/form-data")) {
            return List.of();
        }
        String boundary = boundaryOf(ct);
        if (boundary == null) {
            return List.of();
        }
        List<Finding> out = new ArrayList<>();
        String raw = new String(ctx.body(), StandardCharsets.ISO_8859_1);
        String delim = "--" + boundary;
        int idx = raw.indexOf(delim);
        int part = 0;
        while (idx >= 0) {
            int start = idx + delim.length();
            if (raw.startsWith("--", start)) {
                break;
            }
            if (raw.startsWith("\r\n", start)) {
                start += 2;
            }
            int next = raw.indexOf("\r\n" + delim, start);
            int end = next >= 0 ? next : raw.length();
            String chunk = raw.substring(start, Math.min(end, raw.length()));
            int headerEnd = chunk.indexOf("\r\n\r\n");
            if (headerEnd >= 0) {
                String headers = chunk.substring(0, headerEnd);
                byte[] content = chunk.substring(headerEnd + 4).getBytes(StandardCharsets.ISO_8859_1);
                String filename = filenameOf(headers);
                if (filename != null && !filename.isEmpty()) {
                    String partType = partContentType(headers);
                    inspectPart(filename, partType, content, out);
                    part++;
                }
            }
            if (next < 0) {
                break;
            }
            idx = raw.indexOf(delim, end + 2);
        }
        return out;
    }

    private void inspectPart(String filename, String partType, byte[] content, List<Finding> out) {
        String lower = filename.toLowerCase(Locale.ROOT);
        // 1) 扩展名（含双扩展名：检查所有 .xxx 段）
        boolean blockedExt = false;
        String hitExt = null;
        for (int i = 0; i < lower.length(); i++) {
            if (lower.charAt(i) != '.') {
                continue;
            }
            int j = i + 1;
            while (j < lower.length() && (Character.isLetterOrDigit(lower.charAt(j)) || lower.charAt(j) == '_')) {
                j++;
            }
            String ext = lower.substring(i, j);
            if (!cfg.allowExtensions.isEmpty()) {
                if (i == lower.lastIndexOf('.') && !cfg.allowExtensions.contains(ext)) {
                    blockedExt = true;
                    hitExt = ext;
                }
            } else if (cfg.blockExtensions.contains(ext)) {
                blockedExt = true;
                hitExt = ext;
            }
        }
        if (cfg.allowExtensions.isEmpty() && !blockedExt && !lower.contains(".")) {
            // 无扩展名不因黑名单判为可执行；继续其它检查
        }
        if (blockedExt) {
            out.add(new Finding(filename, "UPLOAD-EXT", "上传文件扩展名不允许: " + hitExt));
            return; // 扩展名已判定，无需继续（避免重复）
        }
        // 2) 文件名异常
        if (lower.contains("/") || lower.contains("\\") || lower.contains("..")
                || lower.endsWith(".") || lower.endsWith(" ") || filename.length() > 255) {
            out.add(new Finding(filename, "UPLOAD-NAME", "上传文件名异常（路径分隔符/..／尾随点空格/超长）: " + filename));
            return;
        }
        for (int i = 0; i < filename.length(); i++) {
            if (filename.charAt(i) < 0x20 || filename.charAt(i) == 0x7f) {
                out.add(new Finding(filename, "UPLOAD-NAME", "上传文件名含控制字符"));
                return;
            }
        }
        // 3) 内容嗅探
        if (cfg.contentSniff) {
            String declared = partType == null ? "" : partType.toLowerCase(Locale.ROOT);
            String sniff = sniff(content);
            if (declared.startsWith("image/") && !sniff.startsWith("image/")) {
                out.add(new Finding(filename, "UPLOAD-MIME", "声明 " + declared + " 但内容魔数为 " + sniff + "（MIME 不符）"));
                return;
            }
            String text = new String(content, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
            boolean declaredImage = declared.startsWith("image/");
            boolean imageExt = lower.matches(".*\\.(png|jpg|jpeg|gif|bmp|webp|ico|svg)$");
            if ((declaredImage || imageExt) && (text.contains("<script") || text.contains("<?php")
                    || text.contains("<%") || text.contains("javascript:"))) {
                out.add(new Finding(filename, "UPLOAD-EMBEDDED-SCRIPT", "图片内容中含脚本特征（<script>/<?php/<% 等）"));
                return;
            }
        }
        // 4) webshell 启发式
        if (cfg.webshellHeuristics) {
            String text = new String(content, StandardCharsets.ISO_8859_1);
            for (Pattern p : WEBSHELL) {
                if (p.matcher(text).find()) {
                    out.add(new Finding(filename, "UPLOAD-WEBSHELL",
                            "上传内容命中 webshell 启发式特征（" + p.pattern() + "）"));
                    return;
                }
            }
        }
    }

    /** 魔数嗅探（返回粗分类 image/png 等；未知 application/octet-stream）。 */
    static String sniff(byte[] c) {
        if (c == null || c.length < 2) {
            return "application/octet-stream";
        }
        if (c.length >= 8 && (c[0] & 0xff) == 0x89 && c[1] == 'P' && c[2] == 'N' && c[3] == 'G') {
            return "image/png";
        }
        if ((c[0] & 0xff) == 0xFF && (c[1] & 0xff) == 0xD8 && (c[2] & 0xff) == 0xFF) {
            return "image/jpeg";
        }
        if (c.length >= 6 && (c[0] == 'G' && c[1] == 'I' && c[2] == 'F')) {
            return "image/gif";
        }
        if (c.length >= 2 && c[0] == 'B' && c[1] == 'M') {
            return "image/bmp";
        }
        if (c.length >= 12 && c[0] == 'R' && c[1] == 'I' && c[2] == 'F' && c[3] == 'F') {
            return "image/webp";
        }
        if (c.length >= 5 && c[0] == '%' && c[1] == 'P' && c[2] == 'D' && c[3] == 'F') {
            return "application/pdf";
        }
        if (c.length >= 4 && c[0] == 'P' && c[1] == 'K' && (c[2] == 3 || c[2] == 5)) {
            return "application/zip";
        }
        if (c.length >= 2 && (c[0] & 0xff) == 0x1F && (c[1] & 0xff) == 0x8B) {
            return "application/gzip";
        }
        if (c.length >= 2 && c[0] == 'M' && c[1] == 'Z') {
            return "application/x-dosexec";
        }
        if (c.length >= 4 && (c[0] & 0xff) == 0x7F && c[1] == 'E' && c[2] == 'L' && c[3] == 'F') {
            return "application/x-elf";
        }
        if (c.length >= 4 && (c[0] & 0xff) == 0xCA && (c[1] & 0xff) == 0xFE && (c[2] & 0xff) == 0xBA
                && (c[3] & 0xff) == 0xBE) {
            return "application/java-vm";
        }
        return "application/octet-stream";
    }

    private static String boundaryOf(String ct) {
        for (String seg : ct.split(";")) {
            String s = seg.trim();
            if (s.toLowerCase(Locale.ROOT).startsWith("boundary=")) {
                String b = s.substring("boundary=".length()).trim();
                if (b.length() >= 2 && b.startsWith("\"") && b.endsWith("\"")) {
                    b = b.substring(1, b.length() - 1);
                }
                return b.isEmpty() ? null : b;
            }
        }
        return null;
    }

    private static String filenameOf(String headers) {
        for (String line : headers.split("\r\n")) {
            if (line.toLowerCase(Locale.ROOT).startsWith("content-disposition:")) {
                int i = line.toLowerCase(Locale.ROOT).indexOf("filename=");
                if (i < 0) {
                    return null;
                }
                String v = line.substring(i + "filename=".length()).trim();
                if (v.startsWith("\"")) {
                    int end = v.indexOf('"', 1);
                    v = end > 0 ? v.substring(1, end) : v.substring(1);
                } else {
                    int semi = v.indexOf(';');
                    if (semi >= 0) {
                        v = v.substring(0, semi);
                    }
                }
                return v.trim();
            }
        }
        return null;
    }

    private static String partContentType(String headers) {
        for (String line : headers.split("\r\n")) {
            if (line.toLowerCase(Locale.ROOT).startsWith("content-type:")) {
                return line.substring("content-type:".length()).trim();
            }
        }
        return null;
    }
}
