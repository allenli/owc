package com.openweb.owc.waf;

import java.io.ByteArrayInputStream;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;

import com.openweb.owc.servlet.RequestData;
import com.openweb.owc.servlet.RequestImpl;

import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * WAF 的只读请求视图（由 {@link RequestImpl} 的 {@link RequestData} 构建；不修改请求）。
 *
 * <p>提供 CRS 规则所需的变量：ARGS / ARGS_GET / ARGS_POST / ARGS_NAMES、REQUEST_URI(_RAW)、
 * REQUEST_FILENAME / REQUEST_BASENAME、QUERY_STRING、REQUEST_METHOD / PROTOCOL / LINE、
 * REQUEST_HEADERS(_NAMES) / REQUEST_HEADERS:name、REQUEST_COOKIES(_NAMES)、REQUEST_BODY(_LENGTH)、
 * REMOTE_ADDR、SERVER_NAME；{@code ARGS_COMBINED_SIZE}（§18.11）；XML 请求体（XPath 1.0 求值，
 * 含 {@code XML:/*} 元素文本 / {@code XML://@*} 属性值，安全解析，§18.10/§18.11）。
 * {@code FILES / FILES_NAMES / FILES_SIZES / FILES_COMBINED_SIZE}（multipart 元数据，§18.12）与
 * {@code REQBODY_PROCESSOR}（按 Content-Type 判定，§18.12）。
 * TX 由 {@link WafEvalState} 持有（规则间共享）。</p>
 */
public final class WafRequestContext {

    /** XML 集合单选择器最多返回的值个数（有界；防超大 XML 展开成海量值拖慢扫描）。 */
    static final int XML_MAX_VALUES = 256;

    /** 一个「变量值」：name 为参数名/头名/Cookie 名（用于日志 matchedVar 与 ARGS_NAMES 等）。 */
    public record Value(String name, String value) {
    }

    private final String requestId;
    private final String method;
    private final String rawPath;
    private final String path;
    private final String query;
    private final String protocol;
    private final String remoteAddr;
    private final String serverName;
    private final String contextPath;
    private final Map<String, List<String>> headers;
    private final Map<String, List<String>> headersLower;
    private final Map<String, String> cookies;
    private final byte[] body;
    private final String bodyText;
    private final int maxArgs;
    /** {@code REQBODY_PROCESSOR}（§18.12）：MULTIPART / URLENCODED / JSON / XML / ""（按 Content-Type）。 */
    private String requestBodyProcessor;
    /** 顶层文件 part 元数据（只读；不含文件内容；由完整 raw body 扫描，不受 maxInspectBodyBytes 截断影响）。 */
    private final List<MultipartMetadata.FilePart> fileParts;
    /** FILES / FILES_NAMES / FILES_SIZES 的变量值视图（值为文件名 / 字段名 / 内容字节数；key = 字段名）。 */
    private final List<Value> files;
    private final List<Value> filesNames;
    private final List<Value> filesSizes;
    /** FILES_COMBINED_SIZE：所有文件 part 内容原始字节数之和（无文件 → 0）。 */
    private final long filesCombinedSize;
    private final List<Value> argsGet;
    private List<Value> argsPost;
    /** {@code ARGS_COMBINED_SIZE} 缓存（-1 = 未计算；懒计算 → 920390 关闭时零开销；§18.11）。 */
    private long argsCombinedSize = -1L;
    /** R9-WAF-04：参数提取因 maxArgs / 单值上限被截断（→ WAF 记 ARGS-TRUNCATED 事件与指标）。 */
    private boolean argsTruncated;
    private final java.util.Set<String> argsTruncatedKinds = new java.util.LinkedHashSet<>();
    /** 请求 Content-Type 是否 XML（application/xml、text/xml、application/soap+xml、*+xml）。 */
    private boolean xmlContentType;
    /** 懒解析的安全 DOM（禁用 DTD/外部实体；解析失败为 null → XML 集合为空，不抛出）。 */
    private Document xmlDocument;
    private boolean xmlParsed;
    /** 解析失败（含 DOCTYPE 被拒/畸形 XML）时的文本回退（只做字符串级去标签 + 标准实体解码，不解析 DTD）。 */
    private boolean xmlFallbackBuilt;
    private List<String> xmlFallbackTexts = Collections.emptyList();
    private List<String> xmlFallbackAttrs = Collections.emptyList();

    private static final Pattern XML_ATTR_RX = Pattern.compile(
            "([A-Za-z_][\\w:.-]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')");
    private static final Pattern XML_TAG_RX = Pattern.compile("(?s)<[^>]*>");
    private static final Pattern XML_COMMENT_RX = Pattern.compile("(?s)<!--.*?-->");
    private static final Pattern XML_PI_RX = Pattern.compile("(?s)<\\?.*?\\?>");
    private static final Pattern XML_DOCTYPE_RX = Pattern.compile(
            "(?s)<!DOCTYPE[^>\\[]*(?:\\[[^\\]]*\\])?[^>]*>");
    private static final Pattern XML_CDATA_RX = Pattern.compile("(?s)<!\\[CDATA\\[(.*?)\\]\\]>");

    // ---- 响应视图（P3 响应侧 WAF；默认空） ----
    private int responseStatus;
    private Map<String, List<String>> responseHeaders = Collections.emptyMap();
    private Map<String, List<String>> responseHeadersLower = Collections.emptyMap();
    private byte[] responseBody = new byte[0];
    private String responseBodyText = "";
    private String responseContentType;

    private WafRequestContext(RequestImpl req, WafConfig cfg) {
        RequestData d = req.data();
        this.requestId = req.getRequestId() == null ? "" : req.getRequestId();
        this.method = d.method() == null ? "GET" : d.method();
        this.rawPath = d.rawRequestPath() == null ? d.requestURI() : d.rawRequestPath();
        this.path = d.requestURI() == null ? "/" : d.requestURI();
        this.query = d.queryString() == null ? "" : d.queryString();
        this.protocol = d.protocol() == null ? "HTTP/1.1" : d.protocol();
        this.remoteAddr = d.remoteAddr() == null ? "" : d.remoteAddr();
        this.serverName = d.serverName() == null ? "localhost" : d.serverName();
        this.contextPath = d.contextPath() == null ? "" : d.contextPath();
        this.headers = d.headers() == null ? Collections.emptyMap() : d.headers();
        Map<String, List<String>> hl = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            hl.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        }
        this.headersLower = hl;
        this.cookies = parseCookies(headers);
        byte[] raw = d.body() == null ? new byte[0] : d.body();
        long cap = cfg.maxInspectBodyBytes();
        int keep = (int) Math.min(raw.length, cap);
        this.body = keep == raw.length ? raw : java.util.Arrays.copyOf(raw, keep);
        this.bodyText = new String(this.body, StandardCharsets.UTF_8);
        this.maxArgs = cfg.maxArgs();
        // §18.12：REQBODY_PROCESSOR 按 Content-Type 判定；FILES* 从**完整** raw body
        // （d.body() 已是全量已物化字节，maxInspectBodyBytes 只截断检查副本 this.body）扫描元数据，
        // 因此大文件的 FILES_SIZES / FILES_COMBINED_SIZE 仍是真实字节数。非 multipart 零成本。
        this.requestBodyProcessor = resolveRequestBodyProcessor();
        MultipartMetadata.ScanResult multipart = "MULTIPART".equals(this.requestBodyProcessor)
                ? MultipartMetadata.scanForm(raw, firstHeader("content-type"), this.maxArgs, this.maxArgs,
                        cfg.maxInspectValueChars(), requestCharset(firstHeader("content-type")))
                : MultipartMetadata.ScanResult.empty();
        this.fileParts = multipart.files();
        List<Value> fv = new ArrayList<>(fileParts.size());
        List<Value> fn = new ArrayList<>(fileParts.size());
        List<Value> fs = new ArrayList<>(fileParts.size());
        long combined = 0L;
        for (MultipartMetadata.FilePart fp : fileParts) {
            fv.add(new Value(fp.fieldName(), fp.fileName()));
            fn.add(new Value(fp.fieldName(), fp.fieldName()));
            fs.add(new Value(fp.fieldName(), String.valueOf(fp.size())));
            combined += fp.size();
        }
        this.files = Collections.unmodifiableList(fv);
        this.filesNames = Collections.unmodifiableList(fn);
        this.filesSizes = Collections.unmodifiableList(fs);
        this.filesCombinedSize = combined;
        List<Value> get = new ArrayList<>();
        parseUrlEncoded(query, get, "GET");
        this.argsGet = Collections.unmodifiableList(get);
        List<Value> post = new ArrayList<>();
        if (isFormContentType()) {
            parseUrlEncoded(bodyText, post, "POST");
        } else if (isJsonContentType()) {
            parseJsonArgs(bodyText, post);
        } else if ("MULTIPART".equals(requestBodyProcessor)) {
            // R9-WAF-01：multipart 文本字段（无 filename 的 part）与容器 getParameter 口径一致进入 ARGS_POST/ARGS；
            // 值有界（≤ maxInspectValueChars）、字段数 ≤ maxArgs；文件 part 仍只进 FILES* 元数据。
            for (MultipartMetadata.TextField tf : multipart.textFields()) {
                if (post.size() >= maxArgs) {
                    markArgsTruncated("POST");
                    break;
                }
                post.add(new Value(tf.fieldName(), tf.value()));
                if (tf.valueTruncated()) {
                    markArgsTruncated("POST");
                }
            }
            if (multipart.textFieldsTruncated()) {
                markArgsTruncated("POST");
            }
        }
        this.argsPost = Collections.unmodifiableList(post);
        this.xmlContentType = isXmlContentType();
    }

    /**
     * 附加响应视图（P3 响应侧 WAF：CRS 950–956 / 钓鱼检测用；由 {@code WafManager.afterResponse} 调用）。
     * 响应体超过 {@code maxBytes} 时截断检查（完整性由 RESPONSE_BODY_LENGTH 反映原始长度）。
     */
    public WafRequestContext attachResponse(int status, Map<String, List<String>> headers, byte[] body,
                                            String contentType, int maxBytes) {
        this.responseStatus = status;
        this.responseHeaders = headers == null ? Collections.emptyMap() : headers;
        Map<String, List<String>> hl = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : this.responseHeaders.entrySet()) {
            hl.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        }
        this.responseHeadersLower = hl;
        byte[] raw = body == null ? new byte[0] : body;
        int cap = Math.max(1024, maxBytes);
        this.responseBody = raw.length <= cap ? raw : java.util.Arrays.copyOf(raw, cap);
        this.responseBodyText = new String(this.responseBody, StandardCharsets.UTF_8);
        this.responseContentType = contentType;
        return this;
    }

    public static WafRequestContext of(RequestImpl req, WafConfig cfg) {
        return new WafRequestContext(req, cfg);
    }

    /** 供单元测试直接构造（GET，query/body 可空）。 */
    public static WafRequestContext forTest(String method, String path, String query, String bodyText,
                                            Map<String, List<String>> headers, String remoteAddr) {
        return forTestBytes(method, path, query,
                bodyText == null ? new byte[0] : bodyText.getBytes(StandardCharsets.UTF_8), headers, remoteAddr);
    }

    /** 供单元测试直接构造（原始 body 字节；二进制/上传 multipart 用）。 */
    public static WafRequestContext forTestBytes(String method, String path, String query, byte[] body,
                                                 Map<String, List<String>> headers, String remoteAddr) {
        return forTestBytes(method, path, query, body, headers, remoteAddr, WafConfig.defaults(null));
    }

    /** 供单元测试直接构造（可指定 WafConfig，如较小的 maxInspectBodyBytes / 自定义 CRS 限额；§18.12）。 */
    public static WafRequestContext forTestBytes(String method, String path, String query, byte[] body,
                                                 Map<String, List<String>> headers, String remoteAddr,
                                                 WafConfig cfg) {
        WafConfig useCfg = cfg == null ? WafConfig.defaults(null) : cfg;
        Map<String, List<String>> hs = new LinkedHashMap<>();
        if (headers != null) {
            hs.putAll(headers);
        }
        if (hs.keySet().stream().noneMatch(k -> k.equalsIgnoreCase("Host"))) {
            hs.put("Host", List.of("localhost"));
        }
        // 与真实 HTTP 请求一致：有 body 且未显式给出 Content-Length/Transfer-Encoding 时补 Content-Length
        // （离线回放/单测夹具的 POST 表单若缺 CL，会被 920180「POST 无 CL/TE」等协议链规则命中）。
        byte[] b = body == null ? new byte[0] : body;
        if (b.length > 0 && hs.keySet().stream().noneMatch(k ->
                k.equalsIgnoreCase("Content-Length") || k.equalsIgnoreCase("Transfer-Encoding"))) {
            hs.put("Content-Length", List.of(String.valueOf(b.length)));
        }
        RequestImpl req = new RequestImpl(RequestData.builder()
                .method(method).requestURI(path).rawRequestPath(path).queryString(query)
                .body(b)
                .headers(hs)
                .remoteAddr(remoteAddr == null ? "127.0.0.1" : remoteAddr)
                .protocol("HTTP/1.1")
                .build(), null, null, null);
        return new WafRequestContext(req, useCfg);
    }

    /**
     * {@code REQBODY_PROCESSOR}（§18.12）：按请求 Content-Type 判定（OWC 无 {@code ctl:requestBodyProcessor}
     * 改写，body 解析器即由 Content-Type 驱动）：
     * {@code multipart/form-data} → {@code MULTIPART}；{@code application/x-www-form-urlencoded} →
     * {@code URLENCODED}；JSON（{@code application/json}、{@code *+json}）→ {@code JSON}；
     * XML（{@code application/xml}、{@code text/xml}、{@code application/soap+xml}、{@code *+xml}）→
     * {@code XML}；其它 / 无 Content-Type → 空串。
     */
    private String resolveRequestBodyProcessor() {
        String ct = firstHeader("content-type");
        if (ct == null || ct.isBlank()) {
            return "";
        }
        String l = ct.trim().toLowerCase(Locale.ROOT);
        if (l.startsWith("multipart/form-data")) {
            return "MULTIPART";
        }
        if (l.startsWith("application/x-www-form-urlencoded")) {
            return "URLENCODED";
        }
        if (isJsonContentType()) {
            return "JSON";
        }
        if (isXmlContentType()) {
            return "XML";
        }
        return "";
    }

    private boolean isFormContentType() {
        String ct = firstHeader("content-type");
        return ct != null && ct.toLowerCase(Locale.ROOT).startsWith("application/x-www-form-urlencoded");
    }

    private boolean isJsonContentType() {
        String ct = firstHeader("content-type");
        if (ct == null) {
            return false;
        }
        String l = ct.toLowerCase(Locale.ROOT);
        return l.startsWith("application/json") || l.contains("+json");
    }

    private boolean isXmlContentType() {
        String ct = firstHeader("content-type");
        if (ct == null) {
            return false;
        }
        String l = ct.toLowerCase(Locale.ROOT);
        int semi = l.indexOf(';');
        if (semi >= 0) {
            l = l.substring(0, semi);
        }
        l = l.trim();
        return l.equals("application/xml") || l.equals("text/xml") || l.equals("application/soap+xml")
                || l.endsWith("+xml");
    }

    /**
     * XML 集合（§18.10/§18.11）：仅当请求 Content-Type 为 XML 且 body 能<strong>安全</strong>解析时非空。
     *
     * <p>安全解析：禁用 DOCTYPE（{@code disallow-doctype-decl}）与外部实体/外部 DTD、XInclude、实体展开；
     * 任何 DOCTYPE/XXE/畸形 XML → 直接解析失败 → 走安全文本回退（不展开实体/DTD；见 {@link #fallbackXmlValues}）。
     * <strong>DTD 仍拒绝</strong>（含内部子集/实体声明；安全优先，XXE/billion-laughs 取舍见 §18.11）。</p>
     *
     * <p>选择器为 XPath 1.0 表达式（JDK/Xalan 求值；CRS 仅用 {@code /*} 与 {@code //@*}）：支持谓词、轴、
     * 属性（如根元素的 {@code @id} 选择器）、{@code text()}、{@code local-name()} 等；多选择器 {@code |} 用
     * {@code \|} 转义后作为单个 selector 交给 XPath union（未转义的 {@code |} 仍是 SecRule 变量分隔符）。
     * 命名空间前缀由规则的 {@code xmlns:prefix=uri} 动作绑定（{@link #xmlValues(String, Map)}）。
     * 元素取 {@code textContent}（含后代文本，与 ModSecurity 的 {@code xmlNodeGetContent} 语义一致），
     * 属性/文本/CDATA 节点取节点值。<strong>仅节点集结果</strong>（与 ModSecurity v2 一致：标量结果如
     * {@code count(...)} 不产生值）。单个选择器最多 {@link #XML_MAX_VALUES} 个值；无选择器/空白视为 {@code /*}。</p>
     */
    public List<Value> xmlValues(String selector) {
        return xmlValues(selector, null);
    }

    /**
     * 带规则 {@code xmlns} 命名空间绑定的 XML XPath 求值（§18.11）。
     *
     * @param namespaces 前缀 → URI（来自当前求值规则的 {@code xmlns:prefix=uri} 动作）；null/空 = 无绑定
     */
    public List<Value> xmlValues(String selector, Map<String, String> namespaces) {
        if (!xmlContentType || body.length == 0) {
            return Collections.emptyList();
        }
        String expr = selector == null || selector.isBlank() ? "/*" : selector.trim();
        Document doc = xmlDocument();
        if (doc == null) {
            // 安全解析失败（DOCTYPE/XXE/畸形 XML）：不放弃检查——退化为「去标签 + 标准实体解码」的文本值
            // 与正则提取的属性值（仅字符串级处理，绝不展开实体/DTD）；避免「加个 DOCTYPE 或破坏闭合」绕过。
            return fallbackXmlValues(expr);
        }
        try {
            if ("/*".equals(expr)) {
                // `XML:/*`：根元素 textContent（ModSecurity XPath 节点内容语义，覆盖跨元素拼接）+ 文档内
                // 各非空文本节点（单独成值）。后者避免「大 XML 中 payload 在 1024 字符值上限之后」的绕过
                // （根 textContent 被单值截断时，叶子文本仍能被逐值检查）；总数有界。
                return rootAndTextValues(doc, expr);
            }
            XPath xp = XPathFactory.newInstance().newXPath();
            if (namespaces != null && !namespaces.isEmpty()) {
                xp.setNamespaceContext(new MapNamespaceContext(namespaces));
            }
            NodeList nodes = (NodeList) xp.evaluate(expr, doc, XPathConstants.NODESET);
            if (nodes == null || nodes.getLength() == 0) {
                return Collections.emptyList();
            }
            List<Value> out = new ArrayList<>();
            for (int i = 0; i < nodes.getLength() && out.size() < XML_MAX_VALUES; i++) {
                Node n = nodes.item(i);
                if (n == null) {
                    continue;
                }
                String text = switch (n.getNodeType()) {
                    case Node.ELEMENT_NODE -> n.getTextContent();
                    case Node.ATTRIBUTE_NODE, Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> n.getNodeValue();
                    default -> null;
                };
                if (text != null && !text.isEmpty()) {
                    // 值的 name 用 XPath 选择器 → 日志/MATCHED_VAR_NAME 显示 XML:/* 或 XML://@*
                    out.add(new Value(expr, text));
                }
            }
            return out;
        } catch (Exception e) {
            // 非法 XPath / 不支持的表达式 → 空（不抛）
            return Collections.emptyList();
        }
    }

    /** 规则 {@code xmlns:prefix=uri} 声明的 XPath 命名空间绑定（前缀 → URI；§18.11）。 */
    private static final class MapNamespaceContext implements javax.xml.namespace.NamespaceContext {
        private final Map<String, String> byPrefix;

        MapNamespaceContext(Map<String, String> namespaces) {
            this.byPrefix = namespaces;
        }

        @Override
        public String getNamespaceURI(String prefix) {
            if (prefix == null) {
                throw new IllegalArgumentException("prefix is null");
            }
            if (XMLConstants.XML_NS_PREFIX.equals(prefix)) {
                return XMLConstants.XML_NS_URI;
            }
            if (XMLConstants.XMLNS_ATTRIBUTE.equals(prefix)) {
                return XMLConstants.XMLNS_ATTRIBUTE_NS_URI;
            }
            String uri = byPrefix.get(prefix);
            return uri == null ? XMLConstants.NULL_NS_URI : uri;
        }

        @Override
        public String getPrefix(String namespaceURI) {
            if (namespaceURI == null) {
                return null;
            }
            for (Map.Entry<String, String> e : byPrefix.entrySet()) {
                if (namespaceURI.equals(e.getValue())) {
                    return e.getKey();
                }
            }
            return null;
        }

        @Override
        public java.util.Iterator<String> getPrefixes(String namespaceURI) {
            List<String> out = new ArrayList<>();
            if (namespaceURI != null) {
                for (Map.Entry<String, String> e : byPrefix.entrySet()) {
                    if (namespaceURI.equals(e.getValue())) {
                        out.add(e.getKey());
                    }
                }
            }
            return out.iterator();
        }
    }

    /** `XML:/*`：根元素 textContent + 所有非空文本节点（去重、有界）。 */
    private static List<Value> rootAndTextValues(Document doc, String label) {
        Node root = doc.getDocumentElement();
        if (root == null) {
            return Collections.emptyList();
        }
        List<Value> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        String all = root.getTextContent();
        if (all != null && !all.isEmpty()) {
            out.add(new Value(label, all));
            seen.add(all);
        }
        // 迭代遍历（防深层嵌套 XML 递归栈溢出）；只取文本/CDATA 节点值，不取属性（属性走 XML://@*）。
        java.util.ArrayDeque<Node> stack = new java.util.ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty() && out.size() < XML_MAX_VALUES) {
            Node n = stack.pop();
            for (Node c = n.getFirstChild(); c != null && out.size() < XML_MAX_VALUES; c = c.getNextSibling()) {
                short t = c.getNodeType();
                if (t == Node.TEXT_NODE || t == Node.CDATA_SECTION_NODE) {
                    String s = c.getNodeValue();
                    if (s != null && !s.isBlank() && seen.add(s)) {
                        out.add(new Value(label, s));
                    }
                } else if (t == Node.ELEMENT_NODE) {
                    stack.push(c);
                }
            }
        }
        return out;
    }

    private synchronized Document xmlDocument() {
        if (xmlParsed) {
            return xmlDocument;
        }
        xmlParsed = true;
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setNamespaceAware(true);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);
            // XXE 防线：禁 DOCTYPE（含实体声明）、禁外部通用/参数实体、禁加载外部 DTD
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            try {
                dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
                dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            } catch (IllegalArgumentException ignored) {
                // 个别 JDK 实现不支持该属性：上面的 feature 已禁用外部实体/DTD
            }
            DocumentBuilder db = dbf.newDocumentBuilder();
            db.setEntityResolver((publicId, systemId) -> {
                throw new SAXException("external entity resolution disabled");
            });
            db.setErrorHandler(new ErrorHandler() {
                @Override
                public void warning(SAXParseException e) {
                }

                @Override
                public void error(SAXParseException e) throws SAXException {
                    throw e;
                }

                @Override
                public void fatalError(SAXParseException e) throws SAXException {
                    throw e;
                }
            });
            xmlDocument = db.parse(new InputSource(new ByteArrayInputStream(body)));
        } catch (Exception e) {
            xmlDocument = null;
        }
        return xmlDocument;
    }

    // ------------------------------------------------------------------ XML 解析失败时的安全文本回退

    private List<Value> fallbackXmlValues(String expr) {
        if (!xmlFallbackBuilt) {
            buildXmlFallback();
            xmlFallbackBuilt = true;
        }
        boolean attrs = expr.indexOf('@') >= 0;
        List<String> src = attrs ? xmlFallbackAttrs : xmlFallbackTexts;
        if (src.isEmpty()) {
            return Collections.emptyList();
        }
        List<Value> out = new ArrayList<>(src.size());
        for (String s : src) {
            out.add(new Value(expr, s));
        }
        return out;
    }

    private void buildXmlFallback() {
        String raw = bodyText;
        if (raw == null || raw.isBlank()) {
            return;
        }
        String cleaned = XML_CDATA_RX.matcher(raw).replaceAll(" $1 ");
        cleaned = XML_COMMENT_RX.matcher(cleaned).replaceAll(" ");
        cleaned = XML_PI_RX.matcher(cleaned).replaceAll(" ");
        cleaned = XML_DOCTYPE_RX.matcher(cleaned).replaceAll(" ");
        // 属性值（正则提取；只做标准实体/数字引用解码，不解析实体声明）——保留属性注入的检查能力
        List<String> attrs = new ArrayList<>();
        Matcher am = XML_ATTR_RX.matcher(cleaned);
        while (am.find() && attrs.size() < XML_MAX_VALUES) {
            String v = am.group(2) != null ? am.group(2) : am.group(3);
            if (v != null && !v.isEmpty()) {
                attrs.add(decodeXmlEntities(v));
            }
        }
        xmlFallbackAttrs = attrs;
        // 文本：去标签 + 标准实体解码（&lt; → < 等）；未知实体（如 &xxe;）原样保留 → 不泄露外部内容
        String text = XML_TAG_RX.matcher(cleaned).replaceAll(" ");
        text = decodeXmlEntities(text).trim();
        List<String> texts = new ArrayList<>();
        if (!text.isBlank()) {
            texts.add(text);
        }
        xmlFallbackTexts = texts;
    }

    /** 仅解码 XML 预定义实体与数字字符引用（单遍；未知命名实体原样保留）。 */
    static String decodeXmlEntities(String s) {
        if (s == null || s.indexOf('&') < 0) {
            return s;
        }
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c != '&') {
                sb.append(c);
                i++;
                continue;
            }
            int semi = s.indexOf(';', i + 1);
            if (semi < 0 || semi - i > 12) {
                sb.append(c);
                i++;
                continue;
            }
            String ent = s.substring(i + 1, semi);
            String rep = switch (ent) {
                case "lt" -> "<";
                case "gt" -> ">";
                case "amp" -> "&";
                case "quot" -> "\"";
                case "apos" -> "'";
                default -> null;
            };
            if (rep == null && ent.startsWith("#")) {
                try {
                    int cp = (ent.startsWith("#x") || ent.startsWith("#X"))
                            ? Integer.parseInt(ent.substring(2), 16) : Integer.parseInt(ent.substring(1));
                    if (cp > 0 && cp <= 0x10FFFF && !(cp >= 0xD800 && cp <= 0xDFFF)) {
                        rep = new String(Character.toChars(cp));
                    }
                } catch (NumberFormatException ignored) {
                    // 非法数字引用 → 原样保留
                }
            }
            if (rep == null) {
                sb.append(c);
                i++;
                continue;
            }
            sb.append(rep);
            i = semi + 1;
        }
        return sb.toString();
    }

    private static Map<String, String> parseCookies(Map<String, List<String>> headers) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (!"cookie".equalsIgnoreCase(e.getKey())) {
                continue;
            }
            for (String line : e.getValue()) {
                if (line == null) {
                    continue;
                }
                for (String part : line.split(";")) {
                    int eq = part.indexOf('=');
                    if (eq <= 0) {
                        continue;
                    }
                    String n = part.substring(0, eq).trim();
                    String v = part.substring(eq + 1).trim();
                    if (!n.isEmpty()) {
                        out.putIfAbsent(n, v);
                    }
                }
            }
        }
        return out;
    }

    private void parseUrlEncoded(String text, List<Value> out, String kind) {
        if (text == null || text.isEmpty()) {
            return;
        }
        for (String part : text.split("&")) {
            if (part.isEmpty()) {
                continue;
            }
            if (out.size() >= maxArgs) {
                markArgsTruncated(kind);
                return;
            }
            int eq = part.indexOf('=');
            String n = eq < 0 ? part : part.substring(0, eq);
            String v = eq < 0 ? "" : part.substring(eq + 1);
            out.add(new Value(urldecode(n), urldecode(v)));
        }
    }

    /** 简化 JSON 字符串值提取（顶层/嵌套的 string 值，最多 maxArgs 个；键名作为参数名）。 */
    private void parseJsonArgs(String text, List<Value> out) {
        if (text == null || text.isBlank()) {
            return;
        }
        int[] pos = {0};
        try {
            parseJsonValue(text, pos, out, null, 0);
        } catch (RuntimeException ignored) {
            // 非合法 JSON → 不提取参数（REQUEST_BODY 仍可被规则检查）
        }
    }

    private void parseJsonValue(String s, int[] pos, List<Value> out, String name, int depth) {
        if (out.size() >= maxArgs) {
            markArgsTruncated("POST");
            return;
        }
        if (depth > 6) {
            return;
        }
        skipWs(s, pos);
        if (pos[0] >= s.length()) {
            return;
        }
        char c = s.charAt(pos[0]);
        if (c == '{') {
            pos[0]++;
            while (pos[0] < s.length()) {
                skipWs(s, pos);
                if (pos[0] < s.length() && s.charAt(pos[0]) == '}') {
                    pos[0]++;
                    return;
                }
                if (s.charAt(pos[0]) != '"') {
                    return;
                }
                String key = readJsonString(s, pos);
                skipWs(s, pos);
                if (pos[0] < s.length() && s.charAt(pos[0]) == ':') {
                    pos[0]++;
                }
                parseJsonValue(s, pos, out, key, depth + 1);
                skipWs(s, pos);
                if (pos[0] < s.length() && s.charAt(pos[0]) == ',') {
                    pos[0]++;
                }
            }
        } else if (c == '[') {
            pos[0]++;
            while (pos[0] < s.length()) {
                skipWs(s, pos);
                if (pos[0] < s.length() && s.charAt(pos[0]) == ']') {
                    pos[0]++;
                    return;
                }
                parseJsonValue(s, pos, out, name, depth + 1);
                skipWs(s, pos);
                if (pos[0] < s.length() && s.charAt(pos[0]) == ',') {
                    pos[0]++;
                }
            }
        } else if (c == '"') {
            String v = readJsonString(s, pos);
            if (out.size() < maxArgs) {
                out.add(new Value(name == null ? "" : name, v));
            }
        } else {
            // number / true / false / null → 跳过字面量
            int start = pos[0];
            while (pos[0] < s.length() && ",}] \t\r\n".indexOf(s.charAt(pos[0])) < 0) {
                pos[0]++;
            }
            if (pos[0] == start) {
                pos[0]++;
            }
        }
    }

    private static void skipWs(String s, int[] pos) {
        while (pos[0] < s.length() && Character.isWhitespace(s.charAt(pos[0]))) {
            pos[0]++;
        }
    }

    /** R9-WAF-04：记录参数截断（GET/POST/JSON/multipart 文本字段）。 */
    private void markArgsTruncated(String kind) {
        this.argsTruncated = true;
        if (kind != null && !kind.isEmpty()) {
            this.argsTruncatedKinds.add(kind);
        }
    }

    /** R9-WAF-04：本请求是否有参数因 waf.maxArgs / maxInspectValueChars 被截断。 */
    public boolean argsTruncated() {
        return argsTruncated;
    }

    public String argsTruncatedKinds() {
        return String.join(",", argsTruncatedKinds);
    }

    /** 请求 charset（Content-Type 的 charset 参数；缺省 UTF-8——与容器 multipart 表单字段解码口径一致）。 */
    private static Charset requestCharset(String contentType) {
        if (contentType != null) {
            String lower = contentType.toLowerCase(Locale.ROOT);
            int idx = lower.indexOf("charset=");
            if (idx >= 0) {
                String cs = contentType.substring(idx + "charset=".length()).trim();
                int semi = cs.indexOf(';');
                if (semi >= 0) {
                    cs = cs.substring(0, semi).trim();
                }
                if (cs.startsWith("\"") && cs.endsWith("\"") && cs.length() > 1) {
                    cs = cs.substring(1, cs.length() - 1);
                }
                try {
                    return Charset.forName(cs);
                } catch (RuntimeException ignored) {
                    // fall through
                }
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static String readJsonString(String s, int[] pos) {
        StringBuilder sb = new StringBuilder();
        pos[0]++; // opening quote
        while (pos[0] < s.length()) {
            char c = s.charAt(pos[0]++);
            if (c == '"') {
                break;
            }
            if (c == '\\' && pos[0] < s.length()) {
                char e = s.charAt(pos[0]++);
                switch (e) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> {
                        if (pos[0] + 4 <= s.length()) {
                            try {
                                sb.append((char) Integer.parseInt(s.substring(pos[0], pos[0] + 4), 16));
                            } catch (NumberFormatException ignored) {
                                // ignore
                            }
                            pos[0] += 4;
                        }
                    }
                    default -> sb.append(e);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String urldecode(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            // 保留原始串（非法 % 编码）；WAF 仍能看到原始字节
            return s;
        }
    }

    // ------------------------------------------------------------------ getters

    public int responseStatus() { return responseStatus; }
    public Map<String, List<String>> responseHeaders() { return responseHeaders; }
    public Map<String, List<String>> responseHeadersLower() { return responseHeadersLower; }
    public byte[] responseBody() { return responseBody; }
    public String responseBodyText() { return responseBodyText; }
    public String responseContentType() { return responseContentType; }

    public String responseFirstHeader(String name) {
        List<String> v = responseHeadersLower.get(name.toLowerCase(Locale.ROOT));
        return v == null || v.isEmpty() ? null : v.get(0);
    }

    public String requestId() { return requestId; }
    public String method() { return method; }
    public String rawPath() { return rawPath; }
    public String path() { return path; }
    public String query() { return query; }
    public String protocol() { return protocol; }
    public String remoteAddr() { return remoteAddr; }
    public String serverName() { return serverName; }
    public String contextPath() { return contextPath; }
    public Map<String, List<String>> headers() { return headers; }
    public Map<String, String> cookies() { return cookies; }
    public byte[] body() { return body; }
    public String bodyText() { return bodyText; }
    public List<Value> argsGet() { return argsGet; }
    public List<Value> argsPost() { return argsPost; }
    public String requestBodyProcessor() { return requestBodyProcessor; }

    /**
     * {@code ctl:requestBodyProcessor=URLENCODED|JSON|XML}（2026-12-26 第五轮）：覆盖请求体处理器并重算
     * {@code ARGS_POST}（URLENCODED / JSON）或启用 XML 集合（XML）。仅由 WAF 引擎在命中 ctl 规则时调用；
     * 未知处理器忽略（parser 已拒绝）。
     */
    public void overrideRequestBodyProcessor(String processor) {
        String p = processor == null ? "" : processor.trim().toUpperCase(Locale.ROOT);
        switch (p) {
            case "URLENCODED" -> {
                List<Value> post = new ArrayList<>();
                parseUrlEncoded(bodyText, post, "POST");
                this.argsPost = Collections.unmodifiableList(post);
                this.xmlContentType = false;
                this.requestBodyProcessor = "URLENCODED";
            }
            case "JSON" -> {
                List<Value> post = new ArrayList<>();
                parseJsonArgs(bodyText, post);
                this.argsPost = Collections.unmodifiableList(post);
                this.xmlContentType = false;
                this.requestBodyProcessor = "JSON";
            }
            case "XML" -> {
                this.argsPost = Collections.emptyList();
                this.xmlContentType = true;
                this.requestBodyProcessor = "XML";
            }
            default -> {
                // 不支持的值：忽略（parser 阶段已限定 URLENCODED|JSON|XML）
            }
        }
        this.argsCombinedSize = -1L;
    }
    public List<MultipartMetadata.FilePart> fileParts() { return fileParts; }
    /** {@code FILES}：key=表单字段名，value=客户端文件名（filename / filename*）。 */
    public List<Value> files() { return files; }
    /** {@code FILES_NAMES}：key=表单字段名，value=表单字段名。 */
    public List<Value> filesNames() { return filesNames; }
    /** {@code FILES_SIZES}：key=表单字段名，value=文件内容原始字节数（不含 boundary 前 CRLF；不截断）。 */
    public List<Value> filesSizes() { return filesSizes; }
    /** {@code FILES_TMPNAMES}：OWC 不落盘上传临时文件（不存文件内容）→ 恒空。 */
    public List<Value> filesTmpNames() { return Collections.emptyList(); }
    /** {@code FILES_COMBINED_SIZE}：所有文件内容原始字节数之和（无文件 → 0）。 */
    public long filesCombinedSize() { return filesCombinedSize; }

    /**
     * {@code ARGS_COMBINED_SIZE}（§18.11）：已收集 {@code ARGS}（query + POST 表单/JSON 字符串参数；不含文件）
     * 的「参数名长度 + 参数值长度」之和（Java 字符数；URL 解码后的值）。无参数 → 0。
     *
     * <p>与 ModSecurity 一致：仅统计参数（文件不计入；FILES 由独立集合 / 920410 处理，2026-12-26 已实现）；JSON 的字符串参数按
     * OWC 的 ARGS 视图计入。懒计算：仅在规则真正读取该变量时求值（920390 关闭时零开销）。</p>
     */
    public long argsCombinedSize() {
        if (argsCombinedSize < 0) {
            long n = 0;
            for (Value v : allArgs()) {
                if (v.name() != null) {
                    n += v.name().length();
                }
                if (v.value() != null) {
                    n += v.value().length();
                }
            }
            argsCombinedSize = n;
        }
        return argsCombinedSize;
    }

    public List<Value> allArgs() {
        if (argsGet.isEmpty()) {
            return argsPost;
        }
        if (argsPost.isEmpty()) {
            return argsGet;
        }
        List<Value> all = new ArrayList<>(argsGet.size() + argsPost.size());
        all.addAll(argsGet);
        all.addAll(argsPost);
        return all;
    }

    public String firstHeader(String name) {
        List<String> v = headersLower.get(name.toLowerCase(Locale.ROOT));
        return v == null || v.isEmpty() ? null : v.get(0);
    }

    public List<String> headerValues(String name) {
        List<String> v = headersLower.get(name.toLowerCase(Locale.ROOT));
        return v == null ? Collections.emptyList() : v;
    }

    /** 原始 request line 的近似：METHOD rawTarget PROTOCOL。 */
    public String requestLine() {
        return method + " " + (query.isEmpty() ? rawPath : rawPath + "?" + query) + " " + protocol;
    }

    public String requestUri() {
        return query.isEmpty() ? path : path + "?" + query;
    }

    public String requestUriRaw() {
        return query.isEmpty() ? rawPath : rawPath + "?" + query;
    }

    public String basename() {
        int i = path.lastIndexOf('/');
        return i >= 0 ? path.substring(i + 1) : path;
    }
}
