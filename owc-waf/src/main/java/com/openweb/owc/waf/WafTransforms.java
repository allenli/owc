package com.openweb.owc.waf;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * WAF 变换（ModSecurity/CRS 变换子集，OWC 自研实现）。
 *
 * <p>支持：none、lowercase、uppercase、urlDecode、urlDecodeUni、htmlEntityDecode、jsDecode、cssDecode、
 * removeNulls、compressWhitespace、removeWhitespace、removeComments、replaceComments、removeCommentsChar、
 * normalizePath、normalizePathWin、trim、escapeSeqDecode、hexDecode、base64Decode、hexEncode、sha1、length、
 * cmdLine、utf8toUnicode。未知变换在解析期即被拒绝（规则 skipped，不静默）。</p>
 */
public final class WafTransforms {

    private WafTransforms() {
    }

    /** 支持的变换名集合（解析期白名单）。 */
    public static final java.util.Set<String> SUPPORTED = java.util.Set.of(
            "none", "lowercase", "uppercase", "urlDecode", "urlDecodeUni", "htmlEntityDecode", "jsDecode",
            "cssDecode", "removeNulls", "compressWhitespace", "removeWhitespace", "removeComments",
            "replaceComments", "removeCommentsChar", "normalizePath", "normalizePathWin", "trim",
            "escapeSeqDecode", "hexDecode", "base64Decode", "hexEncode", "sha1", "length", "cmdLine",
            "utf8toUnicode");

    public static String applyAll(List<String> names, String value) {
        String v = value == null ? "" : value;
        for (String n : names) {
            v = apply(n, v);
        }
        return v;
    }

    public static String apply(String name, String value) {
        String v = value == null ? "" : value;
        return switch (name) {
            case "none" -> v;
            case "utf8toUnicode" -> utf8ToUnicode(v);
            case "lowercase" -> v.toLowerCase(Locale.ROOT);
            case "uppercase" -> v.toUpperCase(Locale.ROOT);
            case "urlDecode" -> urlDecode(v, false);
            case "urlDecodeUni" -> urlDecode(v, true);
            case "htmlEntityDecode" -> htmlEntityDecode(v);
            case "jsDecode" -> jsDecode(v);
            case "cssDecode" -> cssDecode(v);
            case "removeNulls" -> v.replace("\u0000", "");
            case "compressWhitespace" -> v.replaceAll("[\\s\\u00a0]+", " ").trim();
            case "removeWhitespace" -> v.replaceAll("[\\s\\u00a0]+", "");
            case "replaceComments" -> v.replaceAll("(?s)/\\*.*?\\*/", " ");
            case "removeComments" -> v.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?s)<!--.*?-->", "");
            case "removeCommentsChar" -> v.replace("/*", "").replace("*/", "").replace("--", "");
            case "normalizePath" -> normalizePath(v, false);
            case "normalizePathWin" -> normalizePath(v, true);
            case "trim" -> v.trim();
            case "escapeSeqDecode" -> escapeSeqDecode(v);
            case "hexDecode" -> hexDecode(v);
            case "base64Decode" -> base64Decode(v);
            case "hexEncode" -> hexEncode(v);
            case "sha1" -> sha1(v);
            case "length" -> String.valueOf(v.length());
            case "cmdLine" -> v.replace("\"", "").replace("'", "").replace("\\", "").replace("^", "")
                    .replace("$", "").replace("(", "").replace(")", "");
            default -> v;
        };
    }

    /**
     * ModSecurity {@code t:utf8toUnicode}：把非 ASCII 字符转成 {@code %uXXXX}（小写十六进制；>U+FFFF 用 6 位）；
     * ASCII 与字面量 {@code %} 原样保留（与 ModSecurity 行为一致：不转义既有 %）。
     */
    static String utf8ToUnicode(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                out.append(c);
                continue;
            }
            int cp;
            if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                cp = Character.toCodePoint(c, s.charAt(i + 1));
                i++;
            } else {
                cp = c;
            }
            if (cp <= 0xFFFF) {
                out.append(String.format("%%u%04x", cp));
            } else {
                out.append(String.format("%%u%06x", cp));
            }
        }
        return out.toString();
    }

    private static int hex(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    private static String urlDecode(String s, boolean uni) {
        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '%' && uni && i + 5 < n && (s.charAt(i + 1) == 'u' || s.charAt(i + 1) == 'U')) {
                int h1 = hex(s.charAt(i + 2)), h2 = hex(s.charAt(i + 3)), h3 = hex(s.charAt(i + 4)), h4 = hex(s.charAt(i + 5));
                if (h1 >= 0 && h2 >= 0 && h3 >= 0 && h4 >= 0) {
                    out.append((char) ((h1 << 12) | (h2 << 8) | (h3 << 4) | h4));
                    i += 6;
                    continue;
                }
            }
            if (c == '%' && i + 2 < n) {
                int h1 = hex(s.charAt(i + 1)), h2 = hex(s.charAt(i + 2));
                if (h1 >= 0 && h2 >= 0) {
                    // 收集连续 %XX 字节再按 UTF-8 解码
                    java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                    while (i + 2 < n && s.charAt(i) == '%') {
                        int a = hex(s.charAt(i + 1)), b = hex(s.charAt(i + 2));
                        if (a < 0 || b < 0) break;
                        bytes.write((a << 4) | b);
                        i += 3;
                    }
                    out.append(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
                    continue;
                }
            }
            if (c == '+' && uni) {
                out.append(' ');
                i++;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static String htmlEntityDecode(String s) {
        if (s.indexOf('&') < 0) return s;
        String v = s.replaceAll("(?i)&lt;", "<").replaceAll("(?i)&gt;", ">").replaceAll("(?i)&quot;", "\"")
                .replaceAll("(?i)&apos;", "'").replaceAll("(?i)&nbsp;", " ").replaceAll("(?i)&amp;", "&");
        v = java.util.regex.Pattern.compile("&#x([0-9a-fA-F]+);").matcher(v).replaceAll(m -> {
            try {
                return java.util.regex.Matcher.quoteReplacement(
                        new String(Character.toChars(Integer.parseInt(m.group(1), 16))));
            } catch (Exception e) {
                return java.util.regex.Matcher.quoteReplacement(m.group(0));
            }
        });
        v = java.util.regex.Pattern.compile("&#([0-9]+);").matcher(v).replaceAll(m -> {
            try {
                return java.util.regex.Matcher.quoteReplacement(
                        new String(Character.toChars(Integer.parseInt(m.group(1)))));
            } catch (Exception e) {
                return java.util.regex.Matcher.quoteReplacement(m.group(0));
            }
        });
        return v;
    }

    private static String jsDecode(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                out.append(c);
                continue;
            }
            char e = s.charAt(++i);
            switch (e) {
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case 't' -> out.append('\t');
                case 'b' -> out.append('\b');
                case 'f' -> out.append('\f');
                case 'v' -> out.append('\u000b');
                case '0' -> out.append('\u0000');
                case 'x' -> {
                    if (i + 2 < s.length() && hex(s.charAt(i + 1)) >= 0 && hex(s.charAt(i + 2)) >= 0) {
                        out.append((char) ((hex(s.charAt(i + 1)) << 4) | hex(s.charAt(i + 2))));
                        i += 2;
                    } else {
                        out.append('x');
                    }
                }
                case 'u' -> {
                    if (i + 4 < s.length() && hex(s.charAt(i + 1)) >= 0 && hex(s.charAt(i + 2)) >= 0
                            && hex(s.charAt(i + 3)) >= 0 && hex(s.charAt(i + 4)) >= 0) {
                        out.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                        i += 4;
                    } else {
                        out.append('u');
                    }
                }
                default -> out.append(e);
            }
        }
        return out.toString();
    }

    private static String cssDecode(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                int j = i + 1;
                int val = 0;
                int digits = 0;
                while (j < s.length() && digits < 6 && hex(s.charAt(j)) >= 0) {
                    val = (val << 4) | hex(s.charAt(j));
                    j++;
                    digits++;
                }
                if (digits > 0) {
                    if (j < s.length() && Character.isWhitespace(s.charAt(j))) j++;
                    if (val > 0 && val <= 0x10FFFF) {
                        out.append(new String(Character.toChars(val)));
                    }
                    i = j;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static String normalizePath(String s, boolean win) {
        String v = s.replace('\\', '/');
        if (win) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^[a-zA-Z]:/").matcher(v);
            if (m.find()) v = v.substring(m.end() - 1);
        }
        String[] segs = v.split("/", -1);
        List<String> out = new ArrayList<>();
        for (String seg : segs) {
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) {
                if (!out.isEmpty()) out.remove(out.size() - 1);
                continue;
            }
            out.add(seg);
        }
        String joined = String.join("/", out);
        if (v.startsWith("/")) joined = "/" + joined;
        if (v.endsWith("/") && !joined.endsWith("/")) joined = joined + "/";
        return joined;
    }

    private static String escapeSeqDecode(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                out.append(c);
                continue;
            }
            char e = s.charAt(++i);
            switch (e) {
                case 'a' -> out.append('\u0007');
                case 'b' -> out.append('\b');
                case 'f' -> out.append('\f');
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case 't' -> out.append('\t');
                case 'v' -> out.append('\u000b');
                default -> out.append(e);
            }
        }
        return out.toString();
    }

    private static String hexDecode(String s) {
        if (s.isEmpty() || (s.length() & 1) != 0) return s;
        for (int i = 0; i < s.length(); i++) {
            if (hex(s.charAt(i)) < 0) return s;
        }
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) ((hex(s.charAt(2 * i)) << 4) | hex(s.charAt(2 * i + 1)));
        }
        return new String(b, StandardCharsets.UTF_8);
    }

    private static String base64Decode(String s) {
        try {
            byte[] b = Base64.getDecoder().decode(s.trim());
            return new String(b, StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            return s;
        }
    }

    private static String hexEncode(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    private static String sha1(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format("%02x", x & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return s;
        }
    }
}
