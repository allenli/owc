package com.openweb.owc.jsp;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * JSP 源文件字符编码解析（2026-12-26，{@code jsp-property-group}/{@code page-encoding} 生效）。
 *
 * <p>优先级（高 → 低）：</p>
 * <ol>
 *   <li>页面自身的 {@code <%@ page pageEncoding="..." %>} 指令；</li>
 *   <li>页面自身的 {@code <%@ page contentType="...;charset=..." %>} 里的 charset（JSP 规范：pageEncoding 缺省时）；</li>
 *   <li>web.xml {@code <jsp-property-group><page-encoding>}（URL 匹配）；</li>
 *   <li>默认 UTF-8（OWC 基线；规范默认 ISO-8859-1 不采用，见设计文档）。</li>
 * </ol>
 *
 * <p>指令探测只在字节的 ASCII 子集上扫描（{@code <%@ page ... %>} 的指令名与属性名必为 ASCII），
 * 因此可在解码前确定编码。非法编码名抛出带上下文的 {@link IllegalArgumentException}（由 JspServlet
 * 包装为 {@link JspCompilationException} → 500）。</p>
 */
public final class JspEncoding {

    private JspEncoding() {
    }

    /** 在字节中探测页面指令的 pageEncoding；没有则返回 null。 */
    public static String detectPageEncoding(byte[] bytes) {
        Map<String, String> page = pageDirectiveAttributes(bytes);
        String pe = page.get("pageEncoding");
        return pe == null || pe.isBlank() ? null : pe.trim();
    }

    /** 在字节中探测 {@code <%@ page contentType="...;charset=..." %>} 的 charset；没有则返回 null。 */
    public static String detectContentTypeCharset(byte[] bytes) {
        Map<String, String> page = pageDirectiveAttributes(bytes);
        String ct = page.get("contentType");
        if (ct == null) {
            return null;
        }
        int idx = ct.toLowerCase(java.util.Locale.ROOT).indexOf("charset=");
        if (idx < 0) {
            return null;
        }
        String rest = ct.substring(idx + "charset=".length()).trim();
        int semi = rest.indexOf(';');
        if (semi >= 0) {
            rest = rest.substring(0, semi);
        }
        rest = rest.trim();
        if (rest.length() >= 2 && (rest.charAt(0) == '"' || rest.charAt(0) == '\'')) {
            rest = rest.substring(1, rest.length() - 1).trim();
        }
        return rest.isEmpty() ? null : rest;
    }

    /**
     * 解析 JSP 页面应使用的编码。
     *
     * @param groupPageEncoding 匹配的 jsp-property-group 的 page-encoding（可为空）
     * @param jspPath           诊断用路径
     * @throws IllegalArgumentException 编码名非法
     */
    public static Charset resolveCharset(byte[] bytes, String groupPageEncoding, String jspPath) {
        return resolveCharset(bytes, groupPageEncoding, jspPath, false);
    }

    /**
     * 解析 JSP 页面应使用的编码（{@code isXml=true} 时按 JSP XML 语法探测 {@code <jsp:directive.page>}
     * 与 XML 声明）。
     *
     * <p>JSP 3.1 编码规则（单一来源，供 JspServlet/JspPrecompiler/标签文件共用）：</p>
     * <ul>
     *   <li>BOM 存在时以 BOM 为准；与 pageEncoding 指令 / jsp-property-group page-encoding / XML 声明
     *       不一致 → 翻译期错误（JSP:SPEC:318、JSP:SPEC:249.7）；</li>
     *   <li>标准语法：pageEncoding 指令 → contentType charset → jsp-property-group page-encoding →
     *       规范默认 ISO-8859-1；pageEncoding 与 group page-encoding 不一致 → 翻译期错误；</li>
     *   <li>XML 语法：XML 声明 → jsp:directive.page pageEncoding → contentType charset → group →
     *       XML 默认 UTF-8；XML 声明与 pageEncoding / group 不一致 → 翻译期错误。</li>
     * </ul>
     */
    public static Charset resolveCharset(byte[] bytes, String groupPageEncoding, String jspPath, boolean isXml) {
        String group = groupPageEncoding == null || groupPageEncoding.isBlank() ? null : groupPageEncoding.trim();
        Charset groupCs = group == null ? null : lookup(group, "jsp-property-group <page-encoding> for " + jspPath);
        Charset bom = detectBomCharset(bytes);
        if (isXml) {
            Map<String, String> xmlPage = xmlPageDirectiveAttributes(bytes);
            String xmlPeRaw = xmlPage.get("pageEncoding");
            String xmlPe = xmlPeRaw == null || xmlPeRaw.isBlank() ? null : xmlPeRaw.trim();
            String xmlCt = xmlPage.get("contentType");
            String ctCharset = contentTypeCharset(xmlCt);
            String decl = detectXmlDeclarationEncoding(bytes);
            Charset peCs = xmlPe == null ? null : lookup(xmlPe, "jsp:directive.page pageEncoding of " + jspPath);
            Charset ctCs = ctCharset == null ? null
                    : lookup(ctCharset, "jsp:directive.page contentType charset of " + jspPath);
            Charset declCs = decl == null ? null : lookup(decl, "XML declaration encoding of " + jspPath);
            if (bom != null) {
                requireConsistent(bom, declCs, "XML declaration encoding", jspPath);
                requireConsistent(bom, peCs, "jsp:directive.page pageEncoding", jspPath);
                requireConsistent(bom, groupCs, "jsp-property-group <page-encoding>", jspPath);
                return bom;
            }
            if (declCs != null) {
                requireConsistent(declCs, peCs, "jsp:directive.page pageEncoding", jspPath);
                requireConsistent(declCs, groupCs, "jsp-property-group <page-encoding>", jspPath);
                return declCs;
            }
            if (peCs != null) {
                requireConsistent(peCs, groupCs, "jsp-property-group <page-encoding>", jspPath);
                return peCs;
            }
            // XML 1.0 Appendix F（无 BOM、XML 声明无 encoding、pageEncoding 未声明）：按首字节
            // 自动探测 UTF-16BE/LE（TCK i18nXmlPageResponseEncodingTest 请求 7：UTF-16LE 无 BOM、
            // 仅 contentType 属性）；XML 自动探测优先于 contentType charset 对页面源编码的推导。
            Charset auto = detectXmlAutoCharset(bytes);
            if (auto != null) {
                return auto;
            }
            if (ctCs != null) {
                return ctCs;
            }
            if (groupCs != null) {
                return groupCs;
            }
            return StandardCharsets.UTF_8;
        }
        Map<String, String> page = pageDirectiveAttributes(bytes);
        String peRaw = page.get("pageEncoding");
        String pe = peRaw == null || peRaw.isBlank() ? null : peRaw.trim();
        String ctCharset = contentTypeCharset(page.get("contentType"));
        Charset peCs = pe == null ? null : lookup(pe, "pageEncoding directive of " + jspPath);
        Charset ctCs = ctCharset == null ? null : lookup(ctCharset, "contentType charset of " + jspPath);
        if (bom != null) {
            requireConsistent(bom, peCs, "pageEncoding directive", jspPath);
            requireConsistent(bom, groupCs, "jsp-property-group <page-encoding>", jspPath);
            return bom;
        }
        if (peCs != null) {
            requireConsistent(peCs, groupCs, "jsp-property-group <page-encoding>", jspPath);
            return peCs;
        }
        if (ctCs != null) {
            return ctCs;
        }
        if (groupCs != null) {
            return groupCs;
        }
        // JSP 3.1 JSP.4.2：未声明编码时默认 ISO-8859-1。
        return StandardCharsets.ISO_8859_1;
    }

    /** 两个编码是否等价：BOM 的 UTF-16BE/LE 与声明 {@code UTF-16} 视为一致。 */
    private static boolean sameEncoding(Charset a, Charset b) {
        if (a == null || b == null) {
            return true;
        }
        if (a.equals(b)) {
            return true;
        }
        boolean a16 = a.equals(StandardCharsets.UTF_16BE) || a.equals(StandardCharsets.UTF_16LE);
        boolean b16 = b.equals(StandardCharsets.UTF_16BE) || b.equals(StandardCharsets.UTF_16LE);
        return (a16 && b.equals(StandardCharsets.UTF_16)) || (b16 && a.equals(StandardCharsets.UTF_16));
    }

    /** 编码声明不一致 → 翻译期错误（JSP:SPEC:318 / JSP:SPEC:249.7）。 */
    private static void requireConsistent(Charset base, Charset declared, String what, String jspPath) {
        if (declared != null && !sameEncoding(base, declared)) {
            throw new IllegalArgumentException("Encoding mismatch in " + jspPath + ": " + what + " ["
                    + declared.name() + "] does not match [" + base.name() + "]");
        }
    }

    /** BOM 指示的编码（UTF-8 / UTF-16BE / UTF-16LE）；无 BOM → null。 */
    public static Charset detectBomCharset(byte[] bytes) {
        if (bytes == null || bytes.length < 2) {
            return null;
        }
        int b0 = bytes[0] & 0xff;
        int b1 = bytes[1] & 0xff;
        if (b0 == 0xEF && b1 == 0xBB && bytes.length >= 3 && (bytes[2] & 0xff) == 0xBF) {
            return StandardCharsets.UTF_8;
        }
        if (b0 == 0xFE && b1 == 0xFF) {
            return StandardCharsets.UTF_16BE;
        }
        if (b0 == 0xFF && b1 == 0xFE) {
            return StandardCharsets.UTF_16LE;
        }
        return null;
    }

    /**
     * XML 1.0 Appendix F 首字节自动探测（无 BOM 情形）：{@code 00 3C 00 ??} → UTF-16BE，
     * {@code 3C 00 ?? 00} → UTF-16LE（{@code <?xml} 或其它 {@code <} 起始的文档）。
     */
    public static Charset detectXmlAutoCharset(byte[] bytes) {
        if (bytes == null || bytes.length < 4) {
            return null;
        }
        int b0 = bytes[0] & 0xff;
        int b1 = bytes[1] & 0xff;
        int b2 = bytes[2] & 0xff;
        int b3 = bytes[3] & 0xff;
        if (b0 == 0x00 && b1 == 0x3C && b2 == 0x00 && b3 != 0x00) {
            return StandardCharsets.UTF_16BE;
        }
        if (b0 == 0x3C && b1 == 0x00 && b2 != 0x00 && b3 == 0x00) {
            return StandardCharsets.UTF_16LE;
        }
        return null;
    }

    /** tag 文件（.{@code tag}/{@code .tagx}）编码：BOM → pageEncoding 指令 → XML 声明 → UTF-8。 */
    public static Charset resolveTagFileCharset(byte[] bytes, String tagFilePath) {
        // tag 文件的编码声明在 <%@ tag pageEncoding="..." %>（也容忍 <%@ page pageEncoding>）
        String declared = directiveAttributes(bytes, true).get("pageEncoding");
        if (declared != null && declared.isBlank()) {
            declared = null;
        }
        if (declared == null) {
            Map<String, String> xmlPage = xmlPageDirectiveAttributes(bytes);
            String xmlPe = xmlPage.get("pageEncoding");
            if (xmlPe != null && !xmlPe.isBlank()) {
                declared = xmlPe.trim();
            }
        }
        Charset declaredCs = declared == null ? null : lookup(declared, "tag file " + tagFilePath);
        Charset bom = detectBomCharset(bytes);
        if (bom != null) {
            // BOM 与 tag pageEncoding 指令不一致 → 翻译期错误（JSP:SPEC:318 / i18nBomErrorReportingTest3）。
            requireConsistent(bom, declaredCs, "tag file pageEncoding", tagFilePath);
            return bom;
        }
        if (declaredCs != null) {
            return declaredCs;
        }
        String decl = detectXmlDeclarationEncoding(bytes);
        if (decl != null) {
            return lookup(decl, "tag file " + tagFilePath);
        }
        return StandardCharsets.UTF_8;
    }

    /** XML 声明里的 {@code encoding="..."}（无则 null）。 */
    public static String detectXmlDeclarationEncoding(byte[] bytes) {
        String s = asciiScan(bytes);
        if (!s.startsWith("<?xml")) {
            return null;
        }
        int end = s.indexOf("?>");
        if (end < 0) {
            return null;
        }
        String decl = s.substring(0, end);
        int idx = decl.indexOf("encoding");
        if (idx < 0) {
            return null;
        }
        int eq = decl.indexOf('=', idx + 8);
        if (eq < 0) {
            return null;
        }
        int i = eq + 1;
        while (i < decl.length() && Character.isWhitespace(decl.charAt(i))) {
            i++;
        }
        if (i >= decl.length()) {
            return null;
        }
        char q = decl.charAt(i);
        if (q != '"' && q != '\'') {
            return null;
        }
        int close = decl.indexOf(q, i + 1);
        if (close < 0) {
            return null;
        }
        String enc = decl.substring(i + 1, close).trim();
        return enc.isEmpty() ? null : enc;
    }

    /**
     * 静态 include / prelude / coda 片段的编码：片段自身若声明 pageEncoding 则以其为准，否则沿用宿主页面编码。
     */
    public static Charset resolveFragmentCharset(byte[] bytes, Charset pageCharset, String fragmentPath) {
        Charset bom = detectBomCharset(bytes);
        if (bom != null) {
            return bom;
        }
        String declared = detectPageEncoding(bytes);
        if (declared != null) {
            return lookup(declared, "pageEncoding directive of included fragment " + fragmentPath);
        }
        String xmlDecl = detectXmlDeclarationEncoding(bytes);
        if (xmlDecl != null) {
            return lookup(xmlDecl, "XML declaration encoding of included fragment " + fragmentPath);
        }
        return pageCharset == null ? StandardCharsets.UTF_8 : pageCharset;
    }

    /**
     * 为 {@code <%@ page contentType="...">} 补默认 charset（JSP 3.1 §JSP.4.2/JSP.4.3）：
     * 已声明 charset 原样保留；未声明时标准语法补页面编码，JSP 文档补 ISO-8859-1。
     */
    public static String withDefaultCharset(String contentType, String pageCharset, boolean xml) {
        String ct = contentType == null ? "" : contentType.trim();
        if (ct.isEmpty()) {
            ct = xml ? "text/xml" : "text/html";
        }
        if (ct.toLowerCase(java.util.Locale.ROOT).contains("charset=")) {
            return ct;
        }
        if (xml) {
            return ct + "; charset=ISO-8859-1";
        }
        return ct + ";charset=" + (pageCharset == null || pageCharset.isBlank() ? "UTF-8" : pageCharset);
    }

    /** 按 charset 解码字节（替换非法序列，与 Files.readString 行为一致）；开头 BOM 不进入 JSP 源。 */
    public static String decode(byte[] bytes, Charset charset) {
        Charset cs = charset == null ? StandardCharsets.UTF_8 : charset;
        byte[] body = bytes == null ? new byte[0] : bytes;
        int off = 0;
        Charset bom = detectBomCharset(body);
        if (bom != null) {
            off = bom.equals(StandardCharsets.UTF_8) ? 3 : 2;
        }
        return new String(body, off, body.length - off, cs);
    }

    /**
     * 供指令/XML 声明探测的 ASCII 投影（HTTP 字节级扫描）：BOM 为 UTF-16BE/LE 时取高/低字节列，
     * UTF-8 BOM 跳过；无 BOM 的 UTF-16（XML 自动探测 {@code 00 3C 00 3F} / {@code 3C 00 3F 00}）同样投影。
     * 因此指令名/属性名（ASCII）在任意受支持页面编码下都可被发现。
     */
    private static String asciiScan(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        Charset bom = detectBomCharset(bytes);
        boolean be = bom == StandardCharsets.UTF_16BE;
        boolean le = bom == StandardCharsets.UTF_16LE;
        int off = 0;
        if (bom == StandardCharsets.UTF_8) {
            off = 3;
        } else if (be || le) {
            off = 2;
        } else if (bytes.length >= 4 && bytes[0] == 0 && bytes[2] == 0) {
            be = true;
        } else if (bytes.length >= 4 && bytes[1] == 0 && bytes[3] == 0) {
            le = true;
        }
        if (be || le) {
            int n = Math.max(0, (bytes.length - off) / 2);
            byte[] out = new byte[n];
            for (int i = 0; i < n; i++) {
                out[i] = bytes[off + 2 * i + (be ? 1 : 0)];
            }
            return new String(out, StandardCharsets.ISO_8859_1);
        }
        // EBCDIC（IBM500/IBM871/IBM037/...）：EBCDIC 的 "<?" 为 0x4C 0x6F（"<%" 为 0x4C 0x6C）。
        // 用 IBM500 投影出 ASCII 指令/XML 声明文本以便探测 pageEncoding / encoding="..."；探测到的
        // 具体代码页（如 IBM871）再由 lookup 决定实际解码 charset（TCK i18nXmlPageResponseEncodingTest）。
        if (bytes.length - off >= 2 && (bytes[off] & 0xff) == 0x4C
                && ((bytes[off + 1] & 0xff) == 0x6F || (bytes[off + 1] & 0xff) == 0x6C)) {
            try {
                String ebcdic = new String(bytes, off, bytes.length - off, Charset.forName("IBM500"));
                if (ebcdic.startsWith("<?xml") || ebcdic.startsWith("<%")) {
                    return ebcdic;
                }
            } catch (RuntimeException ignored) {
                // 非 EBCDIC/投影失败 → 继续按单字节 ASCII 投影
            }
        }
        return new String(bytes, off, bytes.length - off, StandardCharsets.ISO_8859_1);
    }

    private static Charset lookup(String name, String where) {
        try {
            return Charset.forName(name);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid page-encoding [" + name + "] (" + where + "): "
                    + e.getMessage(), e);
        }
    }

    private static String contentTypeCharset(String ct) {
        if (ct == null) {
            return null;
        }
        int idx = ct.toLowerCase(java.util.Locale.ROOT).indexOf("charset=");
        if (idx < 0) {
            return null;
        }
        String rest = ct.substring(idx + "charset=".length()).trim();
        int semi = rest.indexOf(';');
        if (semi >= 0) {
            rest = rest.substring(0, semi);
        }
        rest = rest.trim();
        if (rest.length() >= 2 && (rest.charAt(0) == '"' || rest.charAt(0) == '\'')) {
            rest = rest.substring(1, rest.length() - 1).trim();
        }
        return rest.isEmpty() ? null : rest;
    }

    /**
     * JSP XML 语法（is-xml / .tagx）：探测 {@code <jsp:directive.page .../>} 的属性
     * （pageEncoding / contentType）。只在 ASCII 字节上扫描（属性名/值编码名为 ASCII）；忽略注释/CDATA 粗略处理。
     */
    static Map<String, String> xmlPageDirectiveAttributes(byte[] bytes) {
        Map<String, String> attrs = new LinkedHashMap<>();
        String s = asciiScan(bytes);
        for (String directive : new String[] {"<jsp:directive.page", "<jsp:directive.tag"}) {
            int i = 0;
            while (true) {
                int open = s.indexOf(directive, i);
                if (open < 0) {
                    break;
                }
                int after = open + directive.length();
                if (after < s.length() && !Character.isWhitespace(s.charAt(after)) && s.charAt(after) != '>'
                        && s.charAt(after) != '/') {
                    i = after;
                    continue;
                }
                int end = s.indexOf('>', after);
                if (end < 0) {
                    break;
                }
                String tag = s.substring(after, end);
                if (tag.endsWith("/")) {
                    tag = tag.substring(0, tag.length() - 1);
                }
                for (Map.Entry<String, String> e : parseXmlAttributes(tag).entrySet()) {
                    attrs.putIfAbsent(e.getKey(), e.getValue());
                }
                i = end + 1;
            }
        }
        return attrs;
    }

    /** 解析 XML 元素属性（name="value"/name='value'），做最小实体解码（&quot; &apos; &amp; &lt; &gt;）。 */
    static Map<String, String> parseXmlAttributes(String text) {
        Map<String, String> map = new LinkedHashMap<>();
        int i = 0;
        int n = text.length();
        while (i < n) {
            while (i < n && Character.isWhitespace(text.charAt(i))) {
                i++;
            }
            int ns = i;
            while (i < n && (Character.isLetterOrDigit(text.charAt(i)) || text.charAt(i) == '_'
                    || text.charAt(i) == '-' || text.charAt(i) == ':' || text.charAt(i) == '.')) {
                i++;
            }
            if (i == ns) {
                i++;
                continue;
            }
            String name = text.substring(ns, i);
            while (i < n && Character.isWhitespace(text.charAt(i))) {
                i++;
            }
            if (i >= n || text.charAt(i) != '=') {
                continue;
            }
            i++;
            while (i < n && Character.isWhitespace(text.charAt(i))) {
                i++;
            }
            if (i >= n) {
                break;
            }
            char q = text.charAt(i);
            if (q != '"' && q != '\'') {
                continue;
            }
            int close = text.indexOf(q, i + 1);
            if (close < 0) {
                break;
            }
            String value = text.substring(i + 1, close);
            value = value.replace("&quot;", "\"").replace("&apos;", "'")
                    .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
            map.put(name, value);
            i = close + 1;
        }
        return map;
    }

    // ------------------------------------------------------------------
    // 指令探测（字节级，ASCII）
    // ------------------------------------------------------------------

    /**
     * 扫描 {@code <%@ page ... %>} 指令属性（只取第一个 page 指令里出现的同名属性）。
     * 跳过 JSP 注释 {@code <%-- --%>} 与普通脚本/表达式（{@code <%} 非 {@code <%@}）。
     * 只做 ASCII 解码（ISO-8859-1 1:1 映射字节），因此对任意页面编码都可用。
     */
    static Map<String, String> pageDirectiveAttributes(byte[] bytes) {
        return directiveAttributes(bytes, false);
    }

    /**
     * 扫描 {@code <%@ page ... %>}（{@code includeTag=true} 时也含 {@code <%@ tag ... %>}）指令属性。
     * 只做 ASCII 解码（ISO-8859-1 1:1 映射字节），因此对任意页面编码都可用。
     */
    static Map<String, String> directiveAttributes(byte[] bytes, boolean includeTag) {
        Map<String, String> attrs = new LinkedHashMap<>();
        String s = asciiScan(bytes);
        int i = 0;
        int n = s.length();
        while (i < n) {
            int open = s.indexOf("<%", i);
            if (open < 0) {
                break;
            }
            if (s.startsWith("<%--", open)) {
                int end = s.indexOf("--%>", open + 4);
                if (end < 0) {
                    break;
                }
                i = end + 4;
                continue;
            }
            int close = s.indexOf("%>", open + 2);
            if (close < 0) {
                break;
            }
            if (open + 2 < n && s.charAt(open + 2) == '@') {
                String inner = s.substring(open + 3, close).trim();
                int split = 0;
                while (split < inner.length() && !Character.isWhitespace(inner.charAt(split))) {
                    split++;
                }
                String name = inner.substring(0, split);
                if ("page".equals(name) || (includeTag && "tag".equals(name))) {
                    String rest = split < inner.length() ? inner.substring(split + 1) : "";
                    for (Map.Entry<String, String> e : parseDirectiveAttributes(rest).entrySet()) {
                        attrs.putIfAbsent(e.getKey(), e.getValue());
                    }
                }
            }
            i = close + 2;
        }
        return attrs;
    }

    /** 仅解析指令属性（name="value" / name='value' / name=value）——与翻译器属性语法一致，独立实现避免耦合。 */
    static Map<String, String> parseDirectiveAttributes(String attrs) {
        Map<String, String> map = new LinkedHashMap<>();
        int i = 0;
        int n = attrs.length();
        while (i < n) {
            while (i < n && (Character.isWhitespace(attrs.charAt(i)) || attrs.charAt(i) == ',')) {
                i++;
            }
            int nameStart = i;
            while (i < n && (Character.isLetterOrDigit(attrs.charAt(i)) || attrs.charAt(i) == '_'
                    || attrs.charAt(i) == '-')) {
                i++;
            }
            if (i == nameStart) {
                i++;
                continue;
            }
            String name = attrs.substring(nameStart, i);
            while (i < n && Character.isWhitespace(attrs.charAt(i))) {
                i++;
            }
            if (i >= n || attrs.charAt(i) != '=') {
                continue;
            }
            i++;
            while (i < n && Character.isWhitespace(attrs.charAt(i))) {
                i++;
            }
            if (i >= n) {
                break;
            }
            char quote = attrs.charAt(i);
            if (quote == '"' || quote == '\'') {
                int end = attrs.indexOf(quote, i + 1);
                if (end < 0) {
                    end = n;
                }
                map.put(name, attrs.substring(i + 1, end));
                i = end + 1;
            } else {
                int end = i;
                while (end < n && !Character.isWhitespace(attrs.charAt(end))) {
                    end++;
                }
                map.put(name, attrs.substring(i, end));
                i = end;
            }
        }
        return map;
    }
}
