package com.openweb.owc.jsp;

import java.io.StringReader;
import java.io.StringWriter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/**
 * JSP XML 语法（{@code is-xml=true} 的 {@code .jsp}、{@code .jspx} 与 {@code .tagx}）→ 等效 JSP 标准语法文本
 * （2026-12-26）。转换后的文本交给现有 {@link TaglibJspTranslator}/{@link JspTranslator} 翻译，不另建翻译器。
 *
 * <p>支持子集：</p>
 * <ul>
 *   <li>{@code <jsp:root>}（必需；JSP 命名空间 {@code http://java.sun.com/JSP/Page}）；根上的非 jsp 命名空间
 *       声明 → {@code <%@ taglib %>}（{@code urn:jsptagdir:} → {@code tagdir}）；</li>
 *   <li>{@code <jsp:directive.page|include|tag|attribute|variable|taglib>} → 对应标准指令；</li>
 *   <li>{@code <jsp:text>}、{@code <jsp:scriptlet>}/{@code <jsp:expression>}/{@code <jsp:declaration>}；</li>
 *   <li>标准动作（{@code jsp:useBean}/{@code jsp:include}/{@code jsp:attribute}/{@code jsp:body}/
 *       {@code jsp:doBody}/{@code jsp:invoke}/{@code jsp:element} 等）→ 标准语法标签，递归转换子节点；</li>
 *   <li>自定义标签（非 JSP 命名空间元素）→ {@code <prefix:local ...>}（前缀保持根声明）；</li>
 *   <li>无命名空间元素 → 模板文本标记（原样输出，如 HTML）；</li>
 *   <li>{@code jsp:text} 之外仅含空白的文本节点被丢弃（XML 格式化空白不是模板文本）；
 *       非空白文本按模板文本保留（比规范宽松：规范要求模板文本必须在 jsp:text 内）；</li>
 *   <li>{@code <jsp:output>} 忽略（不生成 XML 声明；文档注明边界）。</li>
 * </ul>
 *
 * <p>安全：DOM 解析禁用 DOCTYPE（防 XXE/实体扩展）、外部实体与 XInclude。</p>
 */
public final class JspXmlConverter {

    private static final String JSP_NS = "http://java.sun.com/JSP/Page";
    private static final String TAGDIR_URN = "urn:jsptagdir:";
    private static final String TLD_URN = "urn:jsptld:";

    private JspXmlConverter() {
    }

    public static String toJspText(String xml, String origin) {
        return toJspText(xml, origin, null);
    }

    /**
     * @param taglibUriResolvable 命名空间 URI 是否解析为 taglib；null → 全部按 taglib 处理（兼容旧行为）。
     *   非 null 且返回 false 的 URI 是「plain URI」（JSP 3.1 §JSP.6.2.2）：不生成 taglib 指令，
     *   其元素保持模板文本（TCK invalidPlainURITest：未在 taglib map 中的 plain URI 不产生翻译错误）。
     */
    public static String toJspText(String xml, String origin, Predicate<String> taglibUriResolvable) {
        if (xml == null || xml.isBlank()) {
            throw new IllegalArgumentException("Empty JSP XML document [" + origin + "]");
        }
        // 与 injectRootIncludes 共用同一安全 DOM 解析配置（禁用 DOCTYPE/外部实体/XInclude）。
        Document doc = parseDocument(xml, origin);
        Element root = doc.getDocumentElement();
        if (root == null) {
            throw new IllegalArgumentException("JSP XML document [" + origin + "] has no root element");
        }
        // JSP 3.1 §JSP.6.2：JSP 文档的根元素可以是 <jsp:root>，也可以是任意元素（如 <html> / <root> /
        // <hello>）。后者只是模板元素，不是语法错误；只有 jsp:root 才使用 jsp:root 的默认 omit 语义。
        boolean rootIsJspRoot = JSP_NS.equals(root.getNamespaceURI()) && "root".equals(localName(root));
        // JSP 3.1 §JSP.6.2：jsp:root 只能作为 JSP 文档的根元素；出现在非根位置 → 翻译期错误（TCK negativeJspRootTest）。
        if (!rootIsJspRoot && containsJspRoot(root)) {
            throw new IllegalArgumentException("<jsp:root> must be the root element of a JSP document ["
                    + origin + "]");
        }
        // JSP 3.1 §JSP.6.2.1：jsp:root 的 version 属性必填，且必须是受支持的 JSP 版本。
        if (rootIsJspRoot) {
            String version = root.getAttribute("version");
            if (version == null || version.isBlank()) {
                throw new IllegalArgumentException("<jsp:root> requires a version attribute in [" + origin + "]");
            }
            String v = version.trim();
            switch (v) {
                case "1.2", "2.0", "2.1", "2.2", "2.3", "3.0", "3.1" -> {
                    // valid
                }
                default -> throw new IllegalArgumentException("Invalid <jsp:root> version [" + v
                        + "] in [" + origin + "]");
            }
        }
        OutputState output = parseJspOutput(root, origin, rootIsJspRoot);
        StringBuilder out = new StringBuilder(xml.length() + 128);
        // <jsp:output>（XML 输出声明）：omit-xml-declaration / doctype-*。
        if (!output.omit) {
            out.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        }
        if (output.doctypeRoot != null) {
            out.append("<!DOCTYPE ").append(output.doctypeRoot);
            if (output.doctypePublic != null && !output.doctypePublic.isBlank()) {
                out.append(" PUBLIC \"").append(output.doctypePublic).append("\" \"")
                        .append(output.doctypeSystem).append("\"");
            } else {
                out.append(" SYSTEM \"").append(output.doctypeSystem).append("\"");
            }
            out.append(">\n");
        }
        // 任意元素上的非 jsp 命名空间声明 → taglib 指令（保持前缀；XML 允许 xmlns 声明在任意元素上）
        Map<String, String> nsPrefixes = new LinkedHashMap<>();
        collectNamespaces(root, nsPrefixes);
        for (Map.Entry<String, String> e : nsPrefixes.entrySet()) {
            String prefix = e.getKey();
            String uri = e.getValue().trim();
            if (uri.startsWith(TAGDIR_URN)) {
                String dir = uri.substring(TAGDIR_URN.length());
                out.append("<%@ taglib prefix=\"").append(prefix).append("\" tagdir=\"").append(dir)
                        .append("\" %>");
            } else if (uri.startsWith(TLD_URN)) {
                String loc = uri.substring(TLD_URN.length());
                out.append("<%@ taglib prefix=\"").append(prefix).append("\" uri=\"").append(loc)
                        .append("\" %>");
            } else if (taglibUriResolvable != null && !taglibUriResolvable.test(uri)) {
                // plain URI（不在 taglib map）：不生成 taglib 指令；元素由现有扫描器按未知前缀模板文本输出。
                continue;
            } else {
                out.append("<%@ taglib prefix=\"").append(prefix).append("\" uri=\"").append(uri)
                        .append("\" %>");
            }
        }
        String rootPageEncoding = rootIsJspRoot ? root.getAttribute("pageEncoding") : "";
        if (rootPageEncoding != null && !rootPageEncoding.isBlank()) {
            out.append("<%@ page pageEncoding=\"").append(escapeAttr(rootPageEncoding)).append("\" %>");
        }
        if (rootIsJspRoot) {
            convertChildren(root, out, false, origin);
        } else {
            convertElement(root, out, origin);
        }
        return out.toString();
    }

    /**
     * 把 JSP 文档的 {@code include-prelude}/{@code include-coda} 片段作为根元素的隐式静态包含内容注入。
     *
     * <p>片段可用与页面不同的语法（JSP 3.1 §JSP.1.10.4；TCK jspConfigurationIncludes3Test：XML 页面 +
     * 经典语法 .jspf prelude/coda）。经典片段的 {@code <%-- --%>}/脚本不能被 XML 解析器直接读取，
     * 因此先安全解析 XML 文档，再把片段原文作为根元素首/尾文本节点，序列化回 XML 字符串；随后
     * {@link #toJspText} 把这些文本节点原样交给现有经典 JSP 扫描器（指令/脚本/注释/模板文本同一来源）。
     * prelude 依次位于根元素最前、coda 依次位于最后（与经典 include 的文档顺序一致）。</p>
     */
    public static String injectRootIncludes(String xml, List<String> preludes, List<String> codas,
                                            String origin) {
        boolean hasPre = preludes != null && !preludes.isEmpty();
        boolean hasCoda = codas != null && !codas.isEmpty();
        if (!hasPre && !hasCoda) {
            return xml;
        }
        Document doc = parseDocument(xml, origin);
        Element root = doc.getDocumentElement();
        if (root == null) {
            throw new IllegalArgumentException("JSP XML document [" + origin + "] has no root element");
        }
        if (hasPre) {
            for (int k = preludes.size() - 1; k >= 0; k--) {
                String text = preludes.get(k);
                if (text != null && !text.isEmpty()) {
                    root.insertBefore(doc.createTextNode(text), root.getFirstChild());
                }
            }
        }
        if (hasCoda) {
            for (String text : codas) {
                if (text != null && !text.isEmpty()) {
                    root.appendChild(doc.createTextNode(text));
                }
            }
        }
        try {
            TransformerFactory tf = TransformerFactory.newInstance();
            try {
                tf.setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true);
            } catch (Exception ignored) {
                // 某些 TransformerFactory 不支持该 feature；继续
            }
            Transformer transformer = tf.newTransformer();
            transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
            StringWriter sw = new StringWriter();
            transformer.transform(new DOMSource(doc), new StreamResult(sw));
            return sw.toString();
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid JSP XML document [" + origin + "]: " + e.getMessage(), e);
        }
    }

    /** 安全 DOM 解析（禁用 DOCTYPE/外部实体/XInclude），供 toJspText / injectRootIncludes 共用。 */
    private static Document parseDocument(String xml, String origin) {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            DocumentBuilder b = f.newDocumentBuilder();
            b.setErrorHandler(null);
            return b.parse(new InputSource(new StringReader(xml)));
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid JSP XML document [" + origin + "]: " + e.getMessage(), e);
        }
    }

    /** 根元素的后代中是否出现 {@code <jsp:root>}（非根位置 → 翻译错误）。 */
    private static boolean containsJspRoot(Element parent) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n instanceof Element e) {
                if (JSP_NS.equals(e.getNamespaceURI()) && "root".equals(localName(e))) {
                    return true;
                }
                if (containsJspRoot(e)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final class OutputState {
        boolean omit;
        boolean sawOutput;
        String doctypeRoot;
        String doctypePublic;
        String doctypeSystem;
    }

    /**
     * 收集并校验 JSP 文档中的 {@code <jsp:output>}（JSP 3.1 §JSP.7.5）：
     * 至多一个；body 必须为空；{@code omit-xml-declaration} 仅 true/false/yes/no；
     * doctype-system 必须与 doctype-root-element 同时出现，doctype-public 不能单独出现。
     * 默认：根为 jsp:root 时不输出 XML 声明，否则输出。
     */
    private static OutputState parseJspOutput(Element root, String origin, boolean rootIsJspRoot) {
        OutputState st = new OutputState();
        st.omit = rootIsJspRoot;
        scanJspOutput(root, st, origin);
        // tag 文件（.tagx）没有 <jsp:output> 时默认不输出 XML 声明（声明只属于页面输出；
        // 有 <jsp:output> 时按 JSP 3.1 的 tag 文件默认语义 = 生成声明）。
        if (origin != null && origin.toLowerCase(java.util.Locale.ROOT).endsWith(".tagx") && !st.sawOutput) {
            st.omit = true;
        }
        return st;
    }

    private static void scanJspOutput(Element parent, OutputState st, String origin) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() != Node.ELEMENT_NODE) {
                continue;
            }
            Element el = (Element) n;
            if (JSP_NS.equals(el.getNamespaceURI()) && "output".equals(localName(el))) {
                if (st.sawOutput) {
                    throw new IllegalArgumentException("JSP XML document [" + origin
                            + "] has more than one <jsp:output>");
                }
                st.sawOutput = true;
                if (!el.getTextContent().isBlank()) {
                    throw new IllegalArgumentException("JSP XML document [" + origin
                            + "]: <jsp:output> must have an empty body");
                }
                String omit = attr(el, "omit-xml-declaration");
                if (omit != null) {
                    String v = omit.trim();
                    if ("true".equalsIgnoreCase(v) || "yes".equalsIgnoreCase(v)) {
                        st.omit = true;
                    } else if ("false".equalsIgnoreCase(v) || "no".equalsIgnoreCase(v)) {
                        st.omit = false;
                    } else {
                        throw new IllegalArgumentException("JSP XML document [" + origin
                                + "]: invalid omit-xml-declaration value [" + omit + "]");
                    }
                }
                String r = attr(el, "doctype-root-element");
                String pub = attr(el, "doctype-public");
                String sys = attr(el, "doctype-system");
                if (r != null || pub != null || sys != null) {
                    if (sys == null || sys.isBlank()) {
                        throw new IllegalArgumentException("JSP XML document [" + origin
                                + "]: doctype-system is required when doctype attributes are present");
                    }
                    if (r == null || r.isBlank()) {
                        throw new IllegalArgumentException("JSP XML document [" + origin
                                + "]: doctype-root-element is required when doctype-system is present");
                    }
                    st.doctypeRoot = r.trim();
                    st.doctypePublic = pub == null ? null : pub.trim();
                    st.doctypeSystem = sys.trim();
                }
            } else {
                scanJspOutput(el, st, origin);
            }
        }
    }

    private static String attr(Element el, String name) {
        return el.hasAttribute(name) ? el.getAttribute(name) : null;
    }

    /**
     * 内容探测：JSP 文档也可由顶层 {@code <jsp:root>} 识别（不限于 {@code .jspx} 扩展名）。
     * 跳过 BOM/空白/XML 声明/注释后，若根元素是 {@code <jsp:root}，返回 true。
     */
    public static boolean looksLikeXmlDocument(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return false;
        }
        // 按 BOM / XML 1.0 Appendix F 首字节自动探测解码，使 UTF-16（有/无 BOM）的 .jsp 也能按
        // 顶层 <jsp:root> 内容识别为 XML 语法（此前 UTF-16 直接返回 false → 按标准语法误译）。
        java.nio.charset.Charset bom = JspEncoding.detectBomCharset(bytes);
        int off = 0;
        java.nio.charset.Charset probeCharset;
        if (bom == java.nio.charset.StandardCharsets.UTF_8) {
            off = 3;
            probeCharset = java.nio.charset.StandardCharsets.UTF_8;
        } else if (bom == java.nio.charset.StandardCharsets.UTF_16BE
                || bom == java.nio.charset.StandardCharsets.UTF_16LE) {
            off = 2;
            probeCharset = bom;
        } else {
            java.nio.charset.Charset auto = JspEncoding.detectXmlAutoCharset(bytes);
            probeCharset = auto != null ? auto : java.nio.charset.StandardCharsets.ISO_8859_1;
        }
        String s = new String(bytes, off, bytes.length - off, probeCharset);
        int i = 0;
        while (i < s.length()) {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
            if (s.startsWith("<?", i)) {
                int end = s.indexOf("?>", i + 2);
                if (end < 0) {
                    return false;
                }
                i = end + 2;
            } else if (s.startsWith("<!--", i)) {
                int end = s.indexOf("-->", i + 4);
                if (end < 0) {
                    return false;
                }
                i = end + 3;
            } else {
                break;
            }
        }
        return s.startsWith("<jsp:root", i)
                && (i + 9 >= s.length() || Character.isWhitespace(s.charAt(i + 9))
                        || s.charAt(i + 9) == '>' || s.charAt(i + 9) == '/');
    }

    private static String localName(Element el) {
        return el.getLocalName() != null ? el.getLocalName() : el.getNodeName();
    }

    /** 收集文档中任意元素上的非 JSP 命名空间声明（前缀 → URI，首次声明优先）。 */
    private static void collectNamespaces(Element el, Map<String, String> out) {
        NamedNodeMap attrs = el.getAttributes();
        for (int i = 0; i < attrs.getLength(); i++) {
            Attr a = (Attr) attrs.item(i);
            String name = a.getName();
            if (!name.startsWith("xmlns:")) {
                continue;
            }
            String prefix = name.substring("xmlns:".length());
            String uri = a.getValue();
            // JSP 命名空间可以绑定到任意前缀（如 <abc:root xmlns:abc=...>）；它不是 taglib。
            if ("jsp".equals(prefix) || JSP_NS.equals(uri) || uri == null || uri.isBlank()) {
                continue;
            }
            out.putIfAbsent(prefix, uri);
        }
        NodeList children = el.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE) {
                collectNamespaces((Element) n, out);
            }
        }
    }

    private static void convertChildren(Node parent, StringBuilder out, boolean rawText, String origin) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            switch (n.getNodeType()) {
                case Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> {
                    String t = n.getNodeValue();
                    if (t == null || t.isEmpty()) {
                        break;
                    }
                    if (rawText) {
                        out.append(t);
                    } else if (!t.isBlank()) {
                        out.append(t);
                    }
                }
                case Node.ELEMENT_NODE -> convertElement((Element) n, out, origin);
                case Node.COMMENT_NODE, Node.PROCESSING_INSTRUCTION_NODE -> {
                    // 丢弃
                }
                default -> {
                    // ignore
                }
            }
        }
    }

    private static void convertElement(Element el, StringBuilder out, String origin) {
        String ns = el.getNamespaceURI();
        String local = localName(el);
        if (JSP_NS.equals(ns)) {
            switch (local) {
                case "root" -> convertChildren(el, out, false, origin);
                case "text" -> {
                    // JSP 3.1 §JSP.7.6：jsp:text 体只能包含模板文本（XML 文本/CDATA），
                    // 不得含元素子节点（脚本元素/标准动作/自定义动作 → 翻译期错误；TCK jspTextBodyRestrictionsTest）。
                    NodeList textKids = el.getChildNodes();
                    for (int k = 0; k < textKids.getLength(); k++) {
                        if (textKids.item(k).getNodeType() == Node.ELEMENT_NODE) {
                            throw new IllegalArgumentException("<jsp:text> body may only contain template text "
                                    + "(scripting elements / actions are not allowed) in [" + origin + "]");
                        }
                    }
                    out.append(el.getTextContent());
                }
                case "scriptlet" -> out.append("<% ").append(el.getTextContent()).append(" %>");
                case "expression" -> out.append("<%= ").append(el.getTextContent()).append(" %>");
                case "declaration" -> out.append("<%! ").append(el.getTextContent()).append(" %>");
                case "directive.page" -> emitDirective("page", el, out);
                case "directive.include" -> emitDirective("include", el, out);
                case "directive.tag" -> emitDirective("tag", el, out);
                case "directive.attribute" -> emitDirective("attribute", el, out);
                case "directive.variable" -> emitDirective("variable", el, out);
                case "directive.taglib" -> emitDirective("taglib", el, out);
                case "output" -> {
                    // <jsp:output>（XML 输出声明）：忽略（不生成 XML 声明）；文档记录边界
                }
                default -> emitStandardAction(el, local, out, origin);
            }
        } else if (ns == null) {
            // 无命名空间元素 → 模板文本标记（原样输出）
            out.append('<').append(el.getTagName());
            NamedNodeMap attrs = el.getAttributes();
            for (int i = 0; i < attrs.getLength(); i++) {
                Attr a = (Attr) attrs.item(i);
                if (a.getName().equals("xmlns") || a.getName().startsWith("xmlns:")) {
                    continue; // 命名空间声明不是输出属性
                }
                appendAttr(out, a.getName(), a.getValue());
            }
            if (el.getChildNodes().getLength() == 0) {
                out.append("/>");
            } else {
                out.append('>');
                // XML 文档里的纯空白是格式缩进，不是模板文本（模板文本应放在 <jsp:text> 中）。
                convertChildren(el, out, false, origin);
                out.append("</").append(el.getTagName()).append('>');
            }
        } else {
            // 自定义标签 / JSTL：前缀保持（根 xmlns 已转为 taglib 指令）
            String prefix = el.getPrefix();
            if (prefix == null || prefix.isBlank()) {
                throw new IllegalArgumentException("JSP XML document [" + origin + "] element <" + local
                        + "> in namespace [" + ns + "] has no prefix (cannot map to a taglib)");
            }
            out.append('<').append(prefix).append(':').append(local);
            appendAttributes(el, out);
            if (el.getChildNodes().getLength() == 0) {
                out.append("/>");
            } else {
                out.append('>');
                convertChildren(el, out, false, origin);
                out.append("</").append(prefix).append(':').append(local).append('>');
            }
        }
    }

    private static void emitStandardAction(Element el, String local, StringBuilder out, String origin) {
        if ("root".equals(local) || local.isEmpty()) {
            throw new IllegalArgumentException("JSP XML document [" + origin + "] has unsupported element <jsp:"
                    + local + ">");
        }
        out.append("<jsp:").append(local);
        appendAttributes(el, out);
        if (el.getChildNodes().getLength() == 0) {
            out.append("/>");
        } else {
            out.append('>');
            convertChildren(el, out, false, origin);
            out.append("</jsp:").append(local).append('>');
        }
    }

    private static void emitDirective(String name, Element el, StringBuilder out) {
        out.append("<%@ ").append(name);
        NamedNodeMap attrs = el.getAttributes();
        for (int i = 0; i < attrs.getLength(); i++) {
            Attr a = (Attr) attrs.item(i);
            if (a.getName().startsWith("xmlns")) {
                continue;
            }
            appendAttr(out, a.getName(), a.getValue());
        }
        out.append(" %>");
    }

    /** 序列化标准动作/自定义标签的属性：跳过命名空间声明；带命名空间前缀的普通属性保留原前缀。 */
    private static void appendAttributes(Element el, StringBuilder out) {
        NamedNodeMap attrs = el.getAttributes();
        for (int i = 0; i < attrs.getLength(); i++) {
            Attr a = (Attr) attrs.item(i);
            String name = a.getName();
            if (name.startsWith("xmlns")) {
                continue;
            }
            appendAttr(out, name, a.getValue());
        }
    }

    /**
     * 标准 JSP 语法的属性没有 XML 实体解码：直接输出 XML 解析后的原始值（不能再转义 &lt;/&gt;/&amp;，否则 EL /
     * 文本会原样多出实体）。仅按值选择引号；同时含单双引号的值拒绝（无法无损表示）。
     */
    private static void appendAttr(StringBuilder out, String name, String value) {
        String v = value == null ? "" : value;
        // JSP XML 语法的请求时属性值写法：name='%= expr %' → 标准语法的 name="<%= expr %>"。
        String vt = v.trim();
        if (vt.startsWith("%=") && vt.endsWith("%") && vt.length() >= 3) {
            v = "<%= " + vt.substring(2, vt.length() - 1).trim() + " %>";
        }
        out.append(' ').append(name).append('=');
        if (v.indexOf('"') < 0) {
            out.append('"').append(v).append('"');
        } else if (v.indexOf('\'') < 0) {
            out.append('\'').append(v).append('\'');
        } else {
            throw new IllegalArgumentException("JSP XML attribute [" + name + "] contains both single and double "
                    + "quotes; cannot convert to standard JSP syntax without loss");
        }
    }

    private static String escapeAttr(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
