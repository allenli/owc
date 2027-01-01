package com.openweb.owc.jsp.taglib;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * TLD 解析器（加固 StAX）。
 *
 * <p>安全设计（见 docs/design/jsp-taglib-design.md §10）：</p>
 * <ul>
 *   <li>不解析外部 DTD / 外部实体 / Schema（{@code SUPPORT_DTD=false}、{@code IS_SUPPORTING_EXTERNAL_ENTITIES=false}，
 *       不设置 {@code ACCESS_EXTERNAL_*}）；</li>
 *   <li><b>DTD 型 TLD（JSP 1.2，如 LegacyApp 的 legacy-taglib.tld）兼容处理</b>：只做「安全剥离」——把
 *       不含内部子集的 {@code <!DOCTYPE ...>} 声明去掉后按普通 XML 解析，<b>绝不</b>去取外部 DTD；
 *       含内部子集（可声明实体）或出现 {@code <!ENTITY} → 直接拒绝；</li>
 *   <li>大小/标签数上限（{@code maxTldBytes} / {@code maxTags}）。</li>
 * </ul>
 */
public final class TldParser {

    private static final String[] FORBIDDEN_CLASS_PREFIXES = {
            "com.openweb.owc.", "java.", "javax.", "jakarta.", "sun.", "jdk."
    };

    private final int maxBytes;
    private final int maxTags;

    public TldParser(int maxBytes, int maxTags) {
        this.maxBytes = maxBytes <= 0 ? 2 * 1024 * 1024 : maxBytes;
        this.maxTags = maxTags <= 0 ? 2000 : maxTags;
    }

    /**
     * JSP 7.3.6.2：{@code implicit.tld} 允许的元素（只描述 tagdir 的 taglib 元数据 / validator）。
     * 不得包含 {@code <tag>}/{@code <tag-file>}/{@code <function>}/{@code <listener>} 等。
     */
    public static final Set<String> IMPLICIT_TLD_ELEMENTS = Set.of("taglib", "tlib-version", "short-name",
            "uri", "description", "display-name", "info", "icon", "small-icon", "large-icon", "validator",
            "validator-class", "init-param", "param-name", "param-value");

    /**
     * 校验 tagdir 的 {@code implicit.tld}（JSP 7.3.6.2）：{@code version} 必须 >= 2.0，且只能包含隐式 TLD
     * 允许的元素。这是该校验的<b>唯一</b>共享实现：翻译期 tagdir 解析经
     * {@link TaglibRegistry#readImplicitTld(String, String)} 调用本方法。
     *
     * @param xml     implicit.tld 原文
     * @param tagdir  所属 tagdir（错误信息用）
     * @param jspPath 触发解析的 JSP 路径（错误信息用）
     * @return implicit.tld 根 {@code <taglib>} 的 {@code version}（即 tag 文件 JSP 版本）
     */
    public static String validateImplicitTld(String xml, String tagdir, String jspPath) {
        String s = xml.replaceAll("(?s)<!--.*?-->", "").replaceAll("(?s)<\\?.*?\\?>", "")
                .replaceAll("(?s)<!DOCTYPE.*?>", "");
        int ti = s.indexOf("<taglib");
        String version = null;
        if (ti >= 0) {
            int te = s.indexOf('>', ti);
            String root = te > ti ? s.substring(ti, te) : "";
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("version\\s*=\\s*[\"']([^\"']+)[\"']").matcher(root);
            if (m.find()) {
                version = m.group(1).trim();
            }
        }
        if (version == null || version.isEmpty()) {
            throw new IllegalArgumentException("implicit.tld in tagdir [" + tagdir + "] is missing the taglib "
                    + "version attribute (" + jspPath + ")");
        }
        double v;
        try {
            v = Double.parseDouble(version);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("implicit.tld in tagdir [" + tagdir + "] has invalid version ["
                    + version + "] (" + jspPath + ")");
        }
        if (v < 2.0) {
            throw new IllegalArgumentException("implicit.tld in tagdir [" + tagdir + "] declares JSP version ["
                    + version + "], which is less than the minimum 2.0 (" + jspPath + ")");
        }
        java.util.regex.Matcher em = java.util.regex.Pattern
                .compile("<\\s*/?\\s*([A-Za-z_][A-Za-z0-9_.-]*)").matcher(s);
        while (em.find()) {
            String el = em.group(1);
            if (!IMPLICIT_TLD_ELEMENTS.contains(el)) {
                throw new IllegalArgumentException("implicit.tld in tagdir [" + tagdir
                        + "] contains an element not allowed in an implicit TLD: <" + el + "> (" + jspPath + ")");
            }
        }
        return version;
    }

    public TagLibrary parse(Path file) throws IOException {
        // R9-DEPLOY-02：不直接 readAllBytes（巨型 TLD 文件会先把堆打满再被 maxBytes 拒绝）；
        // 经已有的有界 InputStream 路径最多读 maxBytes + 1 字节，超限交给 parseBytes 报错。
        try (InputStream in = Files.newInputStream(file)) {
            return parse(in, file.toString());
        }
    }

    public TagLibrary parseBytes(byte[] bytes, String origin) {
        if (bytes.length > maxBytes) {
            throw new IllegalArgumentException("TLD [" + origin + "] too large: " + bytes.length
                    + " bytes (limit " + maxBytes + ")");
        }
        String xml = decode(bytes);
        return parseString(xml, origin);
    }

    public TagLibrary parse(InputStream in, String origin) throws IOException {
        byte[] bytes = in.readNBytes(maxBytes + 1);
        return parseBytes(bytes, origin);
    }

    public TagLibrary parseString(String xml, String origin) {
        if (xml.length() > maxBytes) {
            throw new IllegalArgumentException("TLD [" + origin + "] too large: " + xml.length()
                    + " chars (limit " + maxBytes + ")");
        }
        String sanitized = stripDoctype(xml, origin);
        if (sanitized.contains("<!ENTITY")) {
            throw new IllegalArgumentException("TLD [" + origin + "] contains <!ENTITY — rejected (XXE hardening)");
        }
        XMLInputFactory factory = secureFactory();
        try (StringReader reader = new StringReader(sanitized)) {
            XMLStreamReader r = factory.createXMLStreamReader(reader);
            try {
                return parseDocument(r, origin);
            } finally {
                r.close();
            }
        } catch (XMLStreamException e) {
            throw new IllegalArgumentException("Invalid TLD [" + origin + "]: " + e.getMessage(), e);
        }
    }

    private static String decode(byte[] bytes) {
        // TLD 常见 UTF-8（XML 声明可能写 UTF-8 / GBK 等）；按 BOM/声明识别 UTF-16，其余按 UTF-8（容错替换）
        if (bytes.length >= 2) {
            int b0 = bytes[0] & 0xff;
            int b1 = bytes[1] & 0xff;
            if (b0 == 0xFE && b1 == 0xFF) {
                return new String(bytes, StandardCharsets.UTF_16BE);
            }
            if (b0 == 0xFF && b1 == 0xFE) {
                return new String(bytes, StandardCharsets.UTF_16LE);
            }
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static XMLInputFactory secureFactory() {
        XMLInputFactory f = XMLInputFactory.newInstance();
        f.setProperty(XMLInputFactory.SUPPORT_DTD, Boolean.FALSE);
        f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, Boolean.FALSE);
        f.setProperty(XMLInputFactory.IS_COALESCING, Boolean.TRUE);
        try {
            f.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, Boolean.FALSE);
        } catch (RuntimeException ignored) {
            // 某些实现不支持该属性
        }
        try {
            f.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, Boolean.TRUE);
        } catch (RuntimeException ignored) {
            // ignore
        }
        return f;
    }

    /**
     * 安全剥离 {@code <!DOCTYPE ...>}：仅允许无内部子集的声明（外部 DTD 不解析、不拉取）。
     * 含内部子集（{@code [...]}）→ 拒绝（可能声明实体）。
     */
    static String stripDoctype(String xml, String origin) {
        int idx = xml.indexOf("<!DOCTYPE");
        if (idx < 0) {
            return xml;
        }
        int i = idx + "<!DOCTYPE".length();
        int n = xml.length();
        boolean inQuote = false;
        char quote = 0;
        int bracket = 0;
        while (i < n) {
            char c = xml.charAt(i);
            if (inQuote) {
                if (c == quote) {
                    inQuote = false;
                }
            } else if (c == '"' || c == '\'') {
                inQuote = true;
                quote = c;
            } else if (c == '[') {
                bracket++;
            } else if (c == ']') {
                bracket--;
            } else if (c == '>' && bracket == 0) {
                break;
            }
            i++;
        }
        if (i >= n) {
            throw new IllegalArgumentException("TLD [" + origin + "] has an unterminated DOCTYPE declaration");
        }
        if (bracket != 0 || xml.substring(idx, i).indexOf('[') >= 0) {
            throw new IllegalArgumentException("TLD [" + origin + "] DOCTYPE has an internal subset — rejected "
                    + "(entity expansion / XXE hardening)");
        }
        return xml.substring(0, idx) + xml.substring(i + 1);
    }

    // ------------------------------------------------------------------

    private TagLibrary parseDocument(XMLStreamReader r, String origin) throws XMLStreamException {
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                break;
            }
        }
        if (!"taglib".equals(r.getLocalName())) {
            throw new IllegalArgumentException("TLD [" + origin + "] root element is <" + r.getLocalName()
                    + ">, expected <taglib>");
        }
        String uri = null;
        String shortName = null;
        String version = null;
        String tldVersion = r.getAttributeValue(null, "version");
        String description = null;
        String validatorClass = null;
        Map<String, String> validatorInitParams = new LinkedHashMap<>();
        Map<String, TagInfo> tags = new LinkedHashMap<>();
        Map<String, FunctionInfo> functions = new LinkedHashMap<>();
        List<String> listeners = new ArrayList<>();
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "tlib-version" -> version = readText(r);
                    case "short-name" -> shortName = readText(r);
                    case "uri" -> uri = readText(r);
                    case "description", "info" -> description = readText(r);
                    case "display-name" -> { /* TagLibraryInfo 无 getDisplayName(); 忽略 */ }
                    case "listener" -> {
                        // Servlet 6.0 §4.4 / JSP TLD <listener><listener-class>：注册但视为非声明式监听器。
                        String lc = null;
                        while (r.hasNext()) {
                            int le = r.next();
                            if (le == XMLStreamConstants.START_ELEMENT
                                    && "listener-class".equals(r.getLocalName())) {
                                lc = readText(r);
                            } else if (le == XMLStreamConstants.END_ELEMENT
                                    && "listener".equals(r.getLocalName())) {
                                break;
                            }
                        }
                        if (lc != null && !lc.isBlank()) {
                            listeners.add(lc.trim());
                        }
                    }
                    case "tag" -> {
                        TagInfo t = parseTag(r, origin);
                        if (t != null && t.name() != null && !t.name().isEmpty()) {
                            if (tags.size() >= maxTags) {
                                throw new IllegalArgumentException("TLD [" + origin + "] has too many tags (limit "
                                        + maxTags + ")");
                            }
                            tags.put(t.name(), t);
                        }
                    }
                    case "function" -> {
                        FunctionInfo fn = parseFunction(r, origin);
                        if (fn != null && fn.name() != null && !fn.name().isEmpty()) {
                            if (functions.size() >= maxTags) {
                                throw new IllegalArgumentException("TLD [" + origin + "] has too many functions "
                                        + "(limit " + maxTags + ")");
                            }
                            functions.put(fn.name(), fn);
                        }
                    }
                    case "tag-file" -> {
                        TagInfo t = parseTagFile(r, origin);
                        if (tags.size() >= maxTags) {
                            throw new IllegalArgumentException("TLD [" + origin + "] has too many tags (limit "
                                    + maxTags + ")");
                        }
                        tags.put(t.name(), t);
                    }
                    case "validator" -> {
                        String vc = null;
                        Map<String, String> params = new LinkedHashMap<>();
                        while (r.hasNext()) {
                            int e = r.next();
                            if (e == XMLStreamConstants.START_ELEMENT) {
                                switch (r.getLocalName()) {
                                    case "validator-class" -> vc = readText(r);
                                    case "init-param" -> {
                                        String pn = null;
                                        String pv = null;
                                        while (r.hasNext()) {
                                            int pe = r.next();
                                            if (pe == XMLStreamConstants.START_ELEMENT) {
                                                switch (r.getLocalName()) {
                                                    case "param-name" -> pn = readText(r);
                                                    case "param-value" -> pv = readText(r);
                                                    default -> skip(r);
                                                }
                                            } else if (pe == XMLStreamConstants.END_ELEMENT
                                                    && "init-param".equals(r.getLocalName())) {
                                                break;
                                            }
                                        }
                                        if (pn != null && !pn.isBlank()) {
                                            params.put(pn.trim(), pv == null ? "" : pv);
                                        }
                                    }
                                    default -> skip(r);
                                }
                            } else if (e == XMLStreamConstants.END_ELEMENT && "validator".equals(r.getLocalName())) {
                                break;
                            }
                        }
                        if (vc != null && !vc.isBlank()) {
                            checkClassNamespace(vc.trim(), origin, "validator-class");
                            validatorClass = vc.trim();
                            validatorInitParams = params;
                        }
                    }
                    default -> skip(r); // description, display-name, icon…
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "taglib".equals(r.getLocalName())) {
                break;
            }
        }
        return new TagLibrary(uri, shortName, version, origin, tags, functions, validatorClass,
                validatorInitParams, description, tldVersion).withListeners(listeners);
    }

    private TagInfo parseTag(XMLStreamReader r, String origin) throws XMLStreamException {
        String name = null;
        String tagClass = null;
        String teiClass = null;
        String bodyContent = null;
        boolean dynamicAttributes = false;
        String displayName = null;
        String infoString = null;
        String smallIcon = null;
        String largeIcon = null;
        Map<String, AttributeInfo> attrs = new LinkedHashMap<>();
        java.util.List<VariableDef> variables = new java.util.ArrayList<>();
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "name" -> name = readText(r);
                    // 兼容真实 TLD 的非标准别名（Tomcat TldRuleSet 同样接受）：tagclass / bodycontent / teiclass
                    case "tag-class", "tagclass" -> tagClass = readText(r);
                    case "body-content", "bodycontent" -> bodyContent = readText(r);
                    case "teiclass", "tei-class" -> teiClass = readText(r);
                    case "variable" -> {
                        VariableDef v = parseVariable(r);
                        if (v != null) {
                            variables.add(v);
                        }
                    }
                    case "dynamic-attributes" -> dynamicAttributes = "true".equalsIgnoreCase(readText(r));
                    case "description", "info" -> infoString = readText(r);
                    case "display-name" -> displayName = readText(r);
                    case "icon" -> {
                        String[] icons = readIcon(r);
                        if (icons[0] != null) {
                            smallIcon = icons[0];
                        }
                        if (icons[1] != null) {
                            largeIcon = icons[1];
                        }
                    }
                    case "attribute" -> {
                        AttributeInfo a = parseAttribute(r);
                        if (a != null && a.name() != null && !a.name().isEmpty()) {
                            attrs.put(a.name(), a);
                        }
                    }
                    default -> skip(r); // deferred-value…
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "tag".equals(r.getLocalName())) {
                break;
            }
        }
        if (name == null || tagClass == null || tagClass.isBlank()) {
            throw new IllegalArgumentException("TLD [" + origin + "] has a <tag> without <name>/<tag-class>");
        }
        // 安全：tag 类不得指向容器内部/JDK 命名空间（防 TLD 借 parent-first 类加载触达容器实现类）
        for (String forbidden : FORBIDDEN_CLASS_PREFIXES) {
            if (tagClass.startsWith(forbidden)) {
                throw new IllegalArgumentException("TLD [" + origin + "] tag [" + name + "] tag-class ["
                        + tagClass + "] is in a forbidden namespace (" + forbidden + ")");
            }
        }
        if (teiClass != null && !teiClass.isBlank()) {
            checkClassNamespace(teiClass.trim(), origin, "tei-class");
            teiClass = teiClass.trim();
        } else {
            teiClass = null;
        }
        return new TagInfo(name, tagClass, null, bodyContent, dynamicAttributes, attrs, teiClass, variables,
                displayName, infoString, smallIcon, largeIcon);
    }

    /** 解析 {@code <icon><small-icon>}/{@code <large-icon>}，返回 {small, large}。 */
    private static String[] readIcon(XMLStreamReader r) throws XMLStreamException {
        String small = null;
        String large = null;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "small-icon" -> small = readText(r);
                    case "large-icon" -> large = readText(r);
                    default -> skip(r);
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "icon".equals(r.getLocalName())) {
                break;
            }
        }
        return new String[] {small, large};
    }

    /** {@code <variable>}: name-given / name-from-attribute / variable-class / declare / scope（2026-12-26）。 */
    private VariableDef parseVariable(XMLStreamReader r) throws XMLStreamException {
        String nameGiven = null;
        String nameFromAttribute = null;
        String alias = null;
        String variableClass = null;
        Boolean declare = null;
        String scope = null;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "name-given" -> nameGiven = readText(r);
                    case "name-from-attribute" -> nameFromAttribute = readText(r);
                    case "alias" -> alias = readText(r);
                    case "variable-class" -> variableClass = readText(r);
                    case "declare" -> {
                        String dv = readText(r);
                        declare = "true".equalsIgnoreCase(dv) || "yes".equalsIgnoreCase(dv);
                    }
                    case "scope" -> scope = readText(r);
                    default -> skip(r);
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "variable".equals(r.getLocalName())) {
                break;
            }
        }
        boolean hasGiven = nameGiven != null && !nameGiven.isBlank();
        boolean hasFrom = nameFromAttribute != null && !nameFromAttribute.isBlank();
        if (hasGiven == hasFrom) {
            throw new IllegalArgumentException(
                    "TLD <variable> requires exactly one of <name-given> or <name-from-attribute>");
        }
        // 注意：JSP 3.1 TCK 的 tagvarinfo.tld 在 <name-from-attribute> 上未给 <alias>（仍由 TEI 校验
        // 属性/变量名）——只有给出 alias 时才作为调用页面变量名，未给时 alias 为 null（仅暴露 TagVariableInfo）。
        return new VariableDef(hasGiven ? nameGiven.trim() : null,
                hasFrom ? nameFromAttribute.trim() : null, alias == null ? null : alias.trim(),
                variableClass, declare == null || declare, scope);
    }

    /** 安全：TEI / validator 类不得指向容器内部/JDK 命名空间（与 tag-class 相同的限制）。 */
    private static void checkClassNamespace(String cls, String origin, String what) {
        // TEI / validator 需要允许 jakarta.*（如 JSTL 自带的 jakarta.servlet.jsp.jstl.tlv.* 验证器）；
        // 仅禁止容器内部与 JDK 运行时命名空间。
        String[] forbiddenPrefixes = {"com.openweb.owc.", "java.", "sun.", "jdk."};
        for (String forbidden : forbiddenPrefixes) {
            if (cls.startsWith(forbidden)) {
                throw new IllegalArgumentException("TLD [" + origin + "] " + what + " [" + cls
                        + "] is in a forbidden namespace (" + forbidden + ")");
            }
        }
    }

    /**
     * 解析 {@code <tag-file>}（JSP 2.0+）：{@code <name>} + {@code <path>}（{@code /WEB-INF/tags/*.tag}）。
     * tag 文件的属性/body-content 声明在 {@code .tag} 文件内的 {@code <%@ attribute %>}/{@code <%@ tag %>} 指令中，
     * 因此这里返回的 {@link TagInfo} 的 {@code tagClass} 为 null、{@code tagFile} 为路径（翻译期再读 tag 文件）。
     */
    private TagInfo parseTagFile(XMLStreamReader r, String origin) throws XMLStreamException {
        String name = null;
        String path = null;
        String bodyContent = null;
        boolean dynamicAttributes = false;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "name" -> name = readText(r);
                    case "path" -> path = readText(r);
                    case "body-content", "bodycontent" -> bodyContent = readText(r);
                    case "dynamic-attributes" -> dynamicAttributes = "true".equalsIgnoreCase(readText(r));
                    case "attribute" -> {
                        // 规范上 tag-file 的 attribute 写在 .tag 里；容忍 TLD 里重复声明（翻译期以 .tag 为准）
                        parseAttribute(r);
                    }
                    default -> skip(r);
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "tag-file".equals(r.getLocalName())) {
                break;
            }
        }
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("TLD [" + origin + "] has a <tag-file> without <name>");
        }
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("TLD [" + origin + "] tag-file [" + name + "] is missing <path>");
        }
        String p = path.trim();
        boolean webappTags = p.startsWith("/WEB-INF/tags/");
        boolean jarTags = p.startsWith("/META-INF/tags/");
        String lower = p.toLowerCase(java.util.Locale.ROOT);
        boolean extOk = lower.endsWith(".tag") || lower.endsWith(".tagx");
        boolean traversal = p.contains("..") || p.contains("\\") || p.contains("\0");
        if (webappTags && (!extOk || traversal)) {
            throw new IllegalArgumentException("TLD [" + origin + "] tag-file [" + name + "] path [" + p
                    + "] must be an absolute /WEB-INF/tags/**.tag path without traversal");
        }
        if (!webappTags && (!jarTags || !extOk || traversal)) {
            throw new IllegalArgumentException("TLD [" + origin + "] tag-file [" + name + "] path [" + p
                    + "] must be an absolute /WEB-INF/tags/**.tag[x] or /META-INF/tags/**.tag[x] path "
                    + "without traversal");
        }
        return new TagInfo(name.trim(), null, p, bodyContent, dynamicAttributes, Map.of());
    }

    private AttributeInfo parseAttribute(XMLStreamReader r) throws XMLStreamException {
        String name = null;
        boolean required = false;
        // JSP 规范：TLD <rtexprvalue> 缺省为 false（JSP.8.4.1 / TLD XSD 默认）；tag 文件的 attribute 指令缺省才是 true。
        boolean rtexprvalue = false;
        boolean typeSpecified = false;
        String type = "java.lang.String";
        boolean fragment = false;
        boolean deferredValue = false;
        String deferredValueType = "java.lang.Object";
        boolean deferredMethod = false;
        String deferredMethodSignature = "";
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "name" -> name = readText(r);
                    case "required" -> required = "true".equalsIgnoreCase(readText(r));
                    case "rtexprvalue" -> rtexprvalue = "true".equalsIgnoreCase(readText(r));
                    case "type" -> {
                        type = readText(r);
                        typeSpecified = true;
                    }
                    case "fragment" -> fragment = "true".equalsIgnoreCase(readText(r));
                    case "deferred-value" -> {
                        deferredValue = true;
                        String t = readDeferredValueType(r);
                        if (t != null && !t.isBlank()) {
                            deferredValueType = t.trim();
                        }
                    }
                    case "deferred-method" -> {
                        deferredMethod = true;
                        String sig = readDeferredMethodSignature(r);
                        if (sig != null && !sig.isBlank()) {
                            deferredMethodSignature = sig.trim();
                        }
                    }
                    default -> skip(r);
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "attribute".equals(r.getLocalName())) {
                break;
            }
        }
        if (name == null) {
            return null;
        }
        return new AttributeInfo(name, required, rtexprvalue, type, fragment,
                deferredValue, deferredValueType, deferredMethod, deferredMethodSignature, typeSpecified);
    }

    /** {@code <deferred-value><type>java.lang.String</type></deferred-value>}。 */
    private static String readDeferredValueType(XMLStreamReader r) throws XMLStreamException {
        String type = null;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                if ("type".equals(r.getLocalName())) {
                    type = readText(r);
                } else {
                    skip(r);
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "deferred-value".equals(r.getLocalName())) {
                break;
            }
        }
        return type;
    }

    /** {@code <deferred-method><method-signature>java.lang.String m()</method-signature></deferred-method>}。 */
    private static String readDeferredMethodSignature(XMLStreamReader r) throws XMLStreamException {
        String sig = null;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                if ("method-signature".equals(r.getLocalName())) {
                    sig = readText(r);
                } else {
                    skip(r);
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "deferred-method".equals(r.getLocalName())) {
                break;
            }
        }
        return sig;
    }

    private FunctionInfo parseFunction(XMLStreamReader r, String origin) throws XMLStreamException {
        String name = null;
        String functionClass = null;
        String signature = null;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "name" -> name = readText(r);
                    case "function-class" -> functionClass = readText(r);
                    case "function-signature" -> signature = readText(r);
                    default -> skip(r);
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "function".equals(r.getLocalName())) {
                break;
            }
        }
        if (name == null || functionClass == null || signature == null) {
            throw new IllegalArgumentException("TLD [" + origin + "] has a <function> without "
                    + "<name>/<function-class>/<function-signature>");
        }
        // 语法校验（类加载/方法解析在首次使用时做，TCCL/WebappClassLoader 此时可用）
        FunctionInfo fn = new FunctionInfo(name, functionClass, signature);
        fn.parse();
        return fn;
    }

    private static String readText(XMLStreamReader r) throws XMLStreamException {
        StringBuilder sb = new StringBuilder();
        int depth = 1;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.CHARACTERS || ev == XMLStreamConstants.CDATA) {
                sb.append(r.getText());
            } else if (ev == XMLStreamConstants.START_ELEMENT) {
                depth++;
            } else if (ev == XMLStreamConstants.END_ELEMENT) {
                depth--;
                if (depth == 0) {
                    break;
                }
            }
        }
        return sb.toString().trim();
    }

    private static void skip(XMLStreamReader r) throws XMLStreamException {
        int depth = 1;
        while (r.hasNext() && depth > 0) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                depth++;
            } else if (ev == XMLStreamConstants.END_ELEMENT) {
                depth--;
            }
        }
    }
}
