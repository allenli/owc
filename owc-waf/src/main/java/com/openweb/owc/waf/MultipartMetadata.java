package com.openweb.owc.waf;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * {@code multipart/form-data} 元数据轻量扫描器（§18.12）。
 *
 * <p>WAF 阶段（容器 Valve，先于 Servlet multipart 解析）只需文件 part 的元数据即可填充 CRS 的
 * {@code FILES*} 集合：<strong>只提取</strong> 顶层文件 part 的字段名（{@code Content-Disposition} 的
 * {@code name}）、客户端文件名（{@code filename}/{@code filename*}）与内容原始字节数；<strong>不保存、
 * 不复制、不解码</strong> 文件内容（仅按 boundary 定位内容起止做算术，内存开销与 body 大小无关）。</p>
 *
 * <p>口径（与 libModSecurity v3 {@code request_body_processor/multipart.cc} 对齐，§18.12）：</p>
 * <ul>
 *   <li>只有带<strong>非空</strong> {@code filename}（或 {@code filename*}）的 part 算文件；普通表单字段
 *       （无 filename，或 {@code filename=""}）不计入；缺 {@code name} 的 part 被忽略。</li>
 *   <li>仅扫描<strong>顶层</strong> part；嵌套 {@code multipart/mixed} 不展开（ModSecurity 同样不展开）。</li>
 *   <li>内容长度 = 原始字节数：part 头结束（空行）之后到下一 boundary 行之前，<strong>不含</strong> boundary
 *       前的 CRLF；不做 Content-Transfer-Encoding（base64/QP）解码（libModSecurity v3 也不解码，与 CRS
 *       {@code FILES_SIZES}/{@code FILES_COMBINED_SIZE} 的实测口径一致）。</li>
 *   <li>重复字段名保留多个值（libModSecurity 用 multimap）；越界/畸形 part 停止扫描并返回已收集的元数据，
 *       不抛出（WAF 不因畸形 multipart 失败）。</li>
 *   <li>支持 CRLF 与裸 LF 行结束、preamble/epilogue、带引号/转义 boundary、RFC 5987 {@code filename*}。</li>
 * </ul>
 */
public final class MultipartMetadata {

    /**
     * 一个顶层文件 part 的元数据。
     *
     * @param fieldName 表单字段名（{@code Content-Disposition: name}）→ {@code FILES_NAMES} 的值
     * @param fileName  客户端文件名（{@code filename}，缺省时 {@code filename*} 解码）→ {@code FILES} 的值
     * @param size      内容原始字节数 → {@code FILES_SIZES} 的值
     */
    public record FilePart(String fieldName, String fileName, long size) {
    }

    /**
     * 一个顶层<b>文本</b> part（无 filename 或 filename 为空）的字段名与内容（R9-WAF-01）。
     * 值按请求 charset 解码（默认 UTF-8，与容器 multipart 表单字段口径一致），按 maxValueChars 字符截断。
     */
    public record TextField(String fieldName, String value, boolean valueTruncated) {
    }

    /** 单次扫描结果：文件元数据 + 文本字段（两者共用同一遍 boundary 扫描，不重复解析）。 */
    public record ScanResult(List<FilePart> files, List<TextField> textFields, boolean textFieldsTruncated) {
        public static ScanResult empty() {
            return new ScanResult(Collections.emptyList(), Collections.emptyList(), false);
        }
    }

    private MultipartMetadata() {
    }

    /**
     * Content-Type 是否为 {@code multipart/form-data}（忽略大小写）。
     *
     * <p>2026-12-26 第三轮审查 B-1：与容器判定（{@code RequestImpl.isMultipart} /
     * {@code ContainerAdapter}：{@code contentType.toLowerCase().startsWith("multipart/form-data")}）
     * **完全一致**——否则 {@code multipart/form-datax; boundary=...} 这类容器会解析、而 WAF 认为非 multipart
     * → FILES 为空 → 所有 FILES 规则被绕过。</p>
     */
    public static boolean isMultipartFormData(String contentType) {
        if (contentType == null) {
            return false;
        }
        return contentType.toLowerCase(Locale.ROOT).startsWith("multipart/form-data");
    }

    /**
     * 从 Content-Type（或 Content-Disposition）中取参数值；支持带引号的值与反斜杠转义。未找到 → null。
     */
    public static String parameter(String headerValue, String paramName) {
        if (headerValue == null || paramName == null) {
            return null;
        }
        int i = headerValue.indexOf(';');
        while (i >= 0 && i < headerValue.length()) {
            int j = i + 1;
            while (j < headerValue.length() && Character.isWhitespace(headerValue.charAt(j))) {
                j++;
            }
            int eq = headerValue.indexOf('=', j);
            if (eq < 0) {
                return null;
            }
            String name = headerValue.substring(j, eq).trim();
            int v = eq + 1;
            while (v < headerValue.length() && Character.isWhitespace(headerValue.charAt(v))) {
                v++;
            }
            String value;
            int next;
            if (v < headerValue.length() && headerValue.charAt(v) == '"') {
                StringBuilder sb = new StringBuilder();
                int k = v + 1;
                while (k < headerValue.length()) {
                    char c = headerValue.charAt(k);
                    if (c == '\\' && k + 1 < headerValue.length()) {
                        sb.append(headerValue.charAt(k + 1));
                        k += 2;
                        continue;
                    }
                    if (c == '"') {
                        k++;
                        break;
                    }
                    sb.append(c);
                    k++;
                }
                value = sb.toString();
                next = headerValue.indexOf(';', k);
            } else {
                next = headerValue.indexOf(';', v);
                if (next < 0) {
                    next = headerValue.length();
                }
                value = headerValue.substring(v, next).trim();
            }
            if (name.equalsIgnoreCase(paramName)) {
                return value;
            }
            i = next;
        }
        return null;
    }

    /**
     * 扫描 body 的顶层 multipart part 元数据（不复制文件内容）。
     *
     * @param body        完整请求 body（不受 {@code waf.maxInspectBodyBytes} 截断影响）
     * @param contentType 请求 Content-Type
     * @param maxFiles    最多收集的文件 part 数（&lt;=0 → 1000）；超出即停止（有界）
     * @return 文件 part 元数据（按出现顺序；非 multipart / 无 boundary / 无文件 → 空列表）
     */
    public static List<FilePart> scan(byte[] body, String contentType, int maxFiles) {
        return scanForm(body, contentType, maxFiles, 0, 0, StandardCharsets.UTF_8).files();
    }

    /**
     * R9-WAF-01：单遍扫描顶层 part，同时收集文件元数据（FILES*）与文本字段（ARGS_POST，供 CRS 942/941/932/933/930）。
     *
     * <p>文本字段口径：无 {@code filename} 或 {@code filename=""} 的 part（与容器 {@code getParameter} 的多部分
     * 表单字段一致；保守起见对 filename="" 也按文本扫描）。只保留字段名 + 有界值（≤ {@code maxValueChars} 字符；
     * 读取字节 ≤ maxValueChars*4，避免大字段内存放大），不复制文件内容。越界/畸形 part 容忍并返回已收集结果。</p>
     *
     * @param maxFiles     最多收集的文件 part 数（&lt;=0 → 1000）
     * @param maxFields    最多收集的文本字段数（&lt;=0 → 不收集文本字段）
     * @param maxValueChars 文本字段值最大字符数（&lt;=0 → 1024）
     * @param charset      文本字段解码 charset（null → UTF-8）
     */
    public static ScanResult scanForm(byte[] body, String contentType, int maxFiles, int maxFields,
                                      int maxValueChars, Charset charset) {
        if (body == null || body.length == 0 || !isMultipartFormData(contentType)) {
            return ScanResult.empty();
        }
        String boundary = parameter(contentType, "boundary");
        if (boundary == null || boundary.isEmpty()) {
            return ScanResult.empty();
        }
        byte[] delim = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        int fileLimit = maxFiles <= 0 ? 1000 : maxFiles;
        int fieldLimit = Math.max(0, maxFields);
        int valueCap = maxValueChars <= 0 ? 1024 : maxValueChars;
        Charset cs = charset == null ? StandardCharsets.UTF_8 : charset;
        List<FilePart> files = new ArrayList<>();
        List<TextField> fields = new ArrayList<>();
        boolean fieldsTruncated = false;
        int pos = findBoundary(body, delim, 0);
        while (pos >= 0) {
            int after = pos + delim.length;
            if (after + 1 < body.length && body[after] == '-' && body[after + 1] == '-') {
                break; // closing delimiter (--boundary--)
            }
            int headersStart = skipLineEnd(body, after);
            if (headersStart < 0) {
                pos = findBoundary(body, delim, after + 1);
                continue;
            }
            int headerEnd = findHeaderEnd(body, headersStart);
            if (headerEnd < 0) {
                break;
            }
            boolean crlf = body[headerEnd] == '\r';
            int contentStart = headerEnd + (crlf ? 4 : 2);
            int next = findBoundary(body, delim, contentStart);
            int contentEnd;
            if (next < 0) {
                contentEnd = body.length; // malformed / truncated: count what is present
            } else {
                contentEnd = next;
                if (contentEnd > contentStart && body[contentEnd - 1] == '\n') {
                    contentEnd--;
                    if (contentEnd > contentStart && body[contentEnd - 1] == '\r') {
                        contentEnd--;
                    }
                }
            }
            String[] headers = headerLines(body, headersStart, headerEnd);
            FilePart fp = filePart(headers, Math.max(0L, (long) contentEnd - contentStart));
            if (fp != null) {
                if (files.size() < fileLimit) {
                    files.add(fp);
                }
            } else if (fieldLimit > 0) {
                String disposition = header(headers, "content-disposition");
                String field = disposition == null ? null : parameter(disposition, "name");
                if (field != null && !field.isEmpty()) {
                    if (fields.size() >= fieldLimit) {
                        fieldsTruncated = true;
                    } else {
                        int len = Math.max(0, contentEnd - contentStart);
                        int byteLimit = (int) Math.min((long) len, (long) valueCap * 4L);
                        String value = new String(body, contentStart, byteLimit, cs);
                        boolean cut = byteLimit < len;
                        if (value.length() > valueCap) {
                            value = value.substring(0, valueCap);
                            cut = true;
                        }
                        fields.add(new TextField(field, value, cut));
                        if (cut) {
                            fieldsTruncated = true;
                        }
                    }
                }
            }
            if (fieldLimit <= 0 && files.size() >= fileLimit) {
                break;
            }
            pos = next;
        }
        return new ScanResult(Collections.unmodifiableList(files), Collections.unmodifiableList(fields),
                fieldsTruncated);
    }

    private static String header(String[] headers, String name) {
        for (String h : headers) {
            int colon = h.indexOf(':');
            if (colon > 0 && h.substring(0, colon).trim().equalsIgnoreCase(name)) {
                return h.substring(colon + 1).trim();
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ 内部扫描辅助

    /**
     * 从 from 起找 boundary 分隔符：必须位于行首（index 0 或前一字节为 {@code \n}）且是**完整 delimiter**；
     * 找不到 → -1。
     *
     * <p>2026-12-26 第三轮审查 B-1：不能只做前缀匹配——内容行 {@code --<boundary>X} 不是分隔符，
     * 旧实现把它当 boundary 后 {@code skipLineEnd} 失败 → {@code break}，后续 part 全部丢失（WAF FILES 为空而
     * 容器照常解析出文件 → FILES 规则绕过）。这里要求 delimiter 后为结束标记 {@code --}、可选 LWS + 行结束
     * （CRLF/LF），或 body 恰好在 boundary 行结束；否则继续向后搜。</p>
     */
    private static int findBoundary(byte[] b, byte[] delim, int from) {
        int last = b.length - delim.length;
        for (int i = Math.max(0, from); i <= last; i++) {
            if (i > 0 && b[i - 1] != '\n') {
                continue;
            }
            if (matchesAt(b, i, delim) && validDelimiterEnd(b, i + delim.length)) {
                return i;
            }
        }
        return -1;
    }

    /** delimiter 之后必须是 {@code --}（结束）或可选 LWS + CRLF/LF/EOF；排除 {@code --boundaryX} 内容行。 */
    private static boolean validDelimiterEnd(byte[] b, int after) {
        if (after + 1 < b.length && b[after] == '-' && b[after + 1] == '-') {
            return true;
        }
        int i = after;
        while (i < b.length && (b[i] == ' ' || b[i] == '\t')) {
            i++;
        }
        if (i >= b.length) {
            return true; // body 恰好在 boundary 行结束
        }
        if (b[i] == '\r') {
            return i + 1 >= b.length || b[i + 1] == '\n';
        }
        return b[i] == '\n';
    }

    private static boolean matchesAt(byte[] b, int at, byte[] pat) {
        for (int k = 0; k < pat.length; k++) {
            if (b[at + k] != pat[k]) {
                return false;
            }
        }
        return true;
    }

    /** 跳过分隔符后的可选空白 + 行结束（CRLF 或 LF）；返回下一行起点，畸形 → -1。 */
    private static int skipLineEnd(byte[] b, int from) {
        int i = from;
        while (i < b.length && (b[i] == ' ' || b[i] == '\t')) {
            i++;
        }
        if (i < b.length && b[i] == '\r') {
            i++;
        }
        if (i >= b.length) {
            return i; // body 恰好在 boundary 行结束
        }
        return b[i] == '\n' ? i + 1 : -1;
    }

    /** 找 part 头结束空行（{@code \r\n\r\n} 或 {@code \n\n}）；返回空行首字节下标，找不到 → -1。 */
    private static int findHeaderEnd(byte[] b, int from) {
        for (int i = from; i + 1 < b.length; i++) {
            if (b[i] == '\r' && b[i + 1] == '\n') {
                if (i + 3 < b.length && b[i + 2] == '\r' && b[i + 3] == '\n') {
                    return i;
                }
            } else if (b[i] == '\n' && b[i + 1] == '\n') {
                return i;
            }
        }
        return -1;
    }

    /** part 头区 → 行列表（支持折叠续行；解码：合法 UTF-8 用 UTF-8，否则回退 ISO-8859-1 保留原始字节）。 */
    private static String[] headerLines(byte[] b, int from, int end) {
        List<String> lines = new ArrayList<>();
        int i = from;
        while (i < end) {
            int nl = i;
            while (nl < end && b[nl] != '\n') {
                nl++;
            }
            int lineEnd = nl;
            if (lineEnd > i && b[lineEnd - 1] == '\r') {
                lineEnd--;
            }
            String line = decodeHeaderText(b, i, lineEnd - i);
            if ((line.startsWith(" ") || line.startsWith("\t")) && !lines.isEmpty()) {
                int last = lines.size() - 1;
                lines.set(last, lines.get(last) + " " + line.trim());
            } else if (!line.isEmpty()) {
                lines.add(line);
            }
            i = nl + 1;
        }
        return lines.toArray(new String[0]);
    }

    private static FilePart filePart(String[] headers, long size) {
        String disposition = null;
        for (String h : headers) {
            int colon = h.indexOf(':');
            if (colon > 0 && h.substring(0, colon).trim().equalsIgnoreCase("content-disposition")) {
                disposition = h.substring(colon + 1).trim();
                break;
            }
        }
        if (disposition == null) {
            return null;
        }
        String field = parameter(disposition, "name");
        if (field == null || field.isEmpty()) {
            return null;
        }
        String filename = parameter(disposition, "filename");
        if (filename == null || filename.isEmpty()) {
            String ext = parameter(disposition, "filename*");
            filename = ext == null || ext.isEmpty() ? "" : decodeExtendedValue(ext);
        }
        if (filename.isEmpty()) {
            return null; // 无 filename（或 filename=""）→ 普通表单字段，不计入 FILES
        }
        return new FilePart(field, filename, size);
    }

    /** RFC 5987 扩展参数值：{@code charset'language'percent-encoded}（缺 charset → UTF-8）。 */
    private static String decodeExtendedValue(String raw) {
        String s = raw;
        String charset = "UTF-8";
        int q1 = s.indexOf('\'');
        if (q1 >= 0) {
            int q2 = s.indexOf('\'', q1 + 1);
            if (q2 > q1) {
                String cs = s.substring(0, q1).trim();
                if (!cs.isEmpty()) {
                    charset = cs;
                }
                s = s.substring(q2 + 1);
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                int hi = hex(s.charAt(i + 1));
                int lo = hex(s.charAt(i + 2));
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            byte[] cb = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            out.write(cb, 0, cb.length);
        }
        byte[] bytes = out.toByteArray();
        try {
            return new String(bytes, Charset.forName(charset));
        } catch (RuntimeException e) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static int hex(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    /** part 头解码：合法 UTF-8 用 UTF-8；非法 UTF-8 回退 ISO-8859-1（保留字节语义，不抛异常）。 */
    private static String decodeHeaderText(byte[] b, int off, int len) {
        if (len <= 0) {
            return "";
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(b, off, len)).toString();
        } catch (CharacterCodingException e) {
            return new String(b, off, len, StandardCharsets.ISO_8859_1);
        }
    }
}
