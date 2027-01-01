package com.openweb.owc.management;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 极简 {@code multipart/form-data} 解析（2026-12-25；仅管理面 {@code POST /api/v1/applications} 的 WAR 上传用）。
 *
 * <p>边界：只支持 {@code multipart/form-data}、有界 part 数（≤ 8）、不处理嵌套 multipart / 文件落盘；
 * 由调用方限制整体请求体大小（64 MiB）。</p>
 */
final class MultipartFormData {

    record Part(String name, String filename, byte[] bytes) {
    }

    private static final int MAX_PARTS = 8;

    private MultipartFormData() {
    }

    /** 解析成功返回 parts 列表（无有效边界/非法 → null）。 */
    static List<Part> parse(byte[] body, String contentType) {
        if (body == null || body.length == 0 || contentType == null) {
            return null;
        }
        String boundary = boundaryOf(contentType);
        if (boundary == null || boundary.isEmpty()) {
            return null;
        }
        byte[] delimiter = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        int pos = indexOf(body, delimiter, 0);
        if (pos < 0) {
            return null;
        }
        List<Part> parts = new ArrayList<>();
        pos += delimiter.length;
        while (pos < body.length) {
            // "--" 结尾（--boundary--）
            if (pos + 1 < body.length && body[pos] == '-' && body[pos + 1] == '-') {
                break;
            }
            if (pos + 1 < body.length && body[pos] == '\r' && body[pos + 1] == '\n') {
                pos += 2;
            } else {
                break;
            }
            int headerEnd = indexOf(body, "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1), pos);
            if (headerEnd < 0) {
                return null;
            }
            String headerText = new String(body, pos, headerEnd - pos, StandardCharsets.ISO_8859_1);
            String name = null;
            String filename = null;
            for (String line : headerText.split("\r\n")) {
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String hname = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String hval = line.substring(colon + 1).trim();
                if (hname.equals("content-disposition")) {
                    name = dispositionParam(hval, "name");
                    filename = dispositionParam(hval, "filename");
                }
            }
            int dataStart = headerEnd + 4;
            int next = indexOf(body, ("\r\n--" + boundary).getBytes(StandardCharsets.ISO_8859_1), dataStart);
            if (next < 0) {
                return null;
            }
            byte[] data = new byte[next - dataStart];
            System.arraycopy(body, dataStart, data, 0, data.length);
            parts.add(new Part(name, filename, data));
            if (parts.size() >= MAX_PARTS) {
                break;
            }
            pos = next + 2; // 指向 "--boundary"
        }
        return parts;
    }

    /** 取 {@code filename="..."} 的 basename（去掉路径；无 filename 返回 null）。 */
    static String basename(String filename) {
        if (filename == null) {
            return null;
        }
        String f = filename.trim();
        if (f.isEmpty()) {
            return null;
        }
        int slash = Math.max(f.lastIndexOf('/'), f.lastIndexOf('\\'));
        return slash >= 0 ? f.substring(slash + 1) : f;
    }

    private static String boundaryOf(String contentType) {
        String lower = contentType.toLowerCase(Locale.ROOT);
        int i = lower.indexOf("boundary=");
        if (i < 0) {
            return null;
        }
        String b = contentType.substring(i + "boundary=".length()).trim();
        if (b.startsWith("\"")) {
            int end = b.indexOf('"', 1);
            if (end < 0) {
                return null;
            }
            b = b.substring(1, end);
        } else {
            int semi = b.indexOf(';');
            if (semi >= 0) {
                b = b.substring(0, semi);
            }
            b = b.trim();
        }
        return b.length() > 200 ? null : b;
    }

    /** 从 Content-Disposition 值里取参数（name= / filename=；支持引号）。 */
    private static String dispositionParam(String value, String key) {
        String k = key + "=";
        int i = value.toLowerCase(Locale.ROOT).indexOf(k);
        if (i < 0) {
            return null;
        }
        String rest = value.substring(i + k.length()).trim();
        if (rest.startsWith("\"")) {
            StringBuilder sb = new StringBuilder();
            for (int j = 1; j < rest.length(); j++) {
                char c = rest.charAt(j);
                if (c == '\\' && j + 1 < rest.length()) {
                    sb.append(rest.charAt(++j));
                } else if (c == '"') {
                    break;
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }
        int semi = rest.indexOf(';');
        return (semi >= 0 ? rest.substring(0, semi) : rest).trim();
    }

    private static int indexOf(byte[] haystack, byte[] needle, int from) {
        if (needle.length == 0 || from < 0 || from > haystack.length - needle.length) {
            return -1;
        }
        outer:
        for (int i = from; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
