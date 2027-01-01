package com.openweb.owc.jsp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.openweb.owc.jsp.taglib.AttributeInfo;
import com.openweb.owc.jsp.taglib.FunctionInfo;
import com.openweb.owc.jsp.taglib.TagInfo;
import com.openweb.owc.jsp.taglib.TagLibrary;
import com.openweb.owc.jsp.taglib.TaglibRegistry;
import com.openweb.owc.jsp.taglib.VariableDef;

/**
 * taglib 模式（{@code jsp.taglib.enabled=true}）的 JSP → Java 翻译器。
 *
 * <p>在 0.8.x 子集（模板文本 / 脚本片 / 表达式 / 声明 / page 指令 / include 指令 / EL）之上新增：
 * {@code <%@ taglib prefix uri %>}、自定义标签（{@code <prefix:name ...>}，Tag/BodyTag/SimpleTag 统一由
 * 运行时执行）、TLD EL 函数调用（{@code ${prefix:fn(...)}}）、标准动作
 * {@code <jsp:include>}（含 {@code <jsp:param>}）、{@code <jsp:forward>}、{@code <jsp:useBean>}；
 * 隐式对象增加 {@code pageContext}、输出为 {@code JspWriter}。</p>
 *
 * <p><b>P2 新增</b>：{@code <jsp:setProperty>}/{@code <jsp:getProperty>}（含 {@code <jsp:useBean>} body）、
 * {@code <jsp:attribute>}/{@code <jsp:body>}（普通属性 + fragment 属性）、{@code <jsp:invoke>}/
 * {@code <jsp:doBody>}、{@code <jsp:element>}/{@code <jsp:text>}、{@code <jsp:scriptlet>}/
 * {@code <jsp:expression>}/{@code <jsp:declaration>}；tag 文件（TLD {@code <tag-file>} 与
 * {@code <%@ taglib tagdir=... %>}）：翻译期生成嵌套 {@code SimpleTag} 处理器（属性/类型/fragment/
 * dynamic-attributes/body-content/{@code <jsp:doBody>}/{@code <jsp:invoke>}）；deferred 属性（TLD
 * {@code <deferred-value>}/{@code <deferred-method>}、tag 文件 {@code @attribute deferred=...}）在
 * opt-in {@code jsp.el.deferred.enabled=true} 时由 {@code deferredExpression} 生成真正的延迟
 * {@code ValueExpression}/{@code MethodExpression}（{@code ElEngine.valueExpression/methodExpression}，
 * §18.1）；非 deferred 属性的 {@code ${...}}/{@code #{}} 仍按立即求值（{@link #attributeExpression}）。</p>
 *
 * <p>安全：标签属性按 TLD 元数据校验（未知属性 / 必填 / rtexprvalue）；tag 文件路径限定
 * {@code /WEB-INF/tags/**.tag} 且归一化在 webapp 根内；body 缓冲/EL 长度/tag 文件大小沿用
 * {@link JspOptions} 限额；未知 taglib uri / 未声明前缀 → 翻译期报错。</p>
 */
final class TaglibJspTranslator {

    private static final String RUNTIME = JspCodegen.RUNTIME_PREFIX;
    private static final String EL = JspCodegen.EL_PREFIX;

    private final String jspPath;
    /** 当前正在扫描的源（页面 / include 文件 / tag 文件 / 属性/片段片段）——`compileSnippet` 临时切换。 */
    private String source;
    private final JspTranslator.IncludeResolver resolver;
    private final JspOptions options;
    private final TaglibRegistry registry;

    private final StringBuilder body = new StringBuilder();
    private final StringBuilder declarations = new StringBuilder();
    private final Set<String> imports = new LinkedHashSet<>();
    private final Map<String, TagLibrary> prefixToLib = new LinkedHashMap<>();
    private final Map<String, String> prefixToUri = new LinkedHashMap<>();
    /** 所有被 `<%@ taglib %>`（页面/tag 文件）引用过的 taglib：用于生成 `_OWC_FUNCTIONS` 表。 */
    private final Map<String, TagLibrary> functionLibs = new LinkedHashMap<>();
    /** 已被当作标签动作使用过的前缀（含尚未声明而被当模板文本的 {@code <prefix:name>}）：taglib 指令必须在其之前。 */
    private final Set<String> seenTagPrefixes = new LinkedHashSet<>();
    private final List<String> includeStack = new ArrayList<>();
    private final Deque<StringBuilder> codeStack = new ArrayDeque<>();
    /** tag 文件生成的 SimpleTag 嵌套类源码（放在页面生成类内）。 */
    private final StringBuilder tagFileClasses = new StringBuilder();
    /** 正在生成的 tag 文件调用栈（递归 tag 文件不支持 → 翻译期报错）。 */
    private final Deque<String> tagFileStack = new ArrayDeque<>();
    /**
     * 已生成的 tag 文件处理器类（tagFilePath → 页面类内嵌套类名；2026-12-26 递归支持）。
     * 同一 tag 文件复用一个生成类：自递归/互递归在运行期进行（受 maxTagDepth 深度保护）。
     */
    private final Map<String, String> tagFileClassesByPath = new LinkedHashMap<>();
    /** 当前正在生成的 tag 文件元数据（非 tag 文件上下文为 null）。 */
    private TagFileMeta currentTagFileMeta;
    /** 当前 tag 文件是否为 XML 语法（.tagx 或内容顶层 <jsp:root>）：<jsp:body> 透明处理仅限 XML 源。 */
    private boolean currentTagFileXml;
    private int tagFileSeq;
    /** 每个代码缓冲里已声明的 <jsp:useBean> id（重复 useBean 同 id → 只声明一次，后续改为赋值）。 */
    private final Map<StringBuilder, Set<String>> declaredUseBeans = new java.util.IdentityHashMap<>();
    /** 每个代码缓冲里已声明的方法级标签变量（TLD <variable> / @variable / TEI；后续同名只赋值）。 */
    private final Map<StringBuilder, Set<String>> declaredTagVars = new java.util.IdentityHashMap<>();
    private String contentType = "text/html;charset=UTF-8";
    /** 本页有效编码（响应默认 charset / contentType 补全；JspOptions.pageCharset 由 Servlet 字节探测传入）。 */
    private final String pageCharset;
    /** page 指令 buffer / autoFlush（默认 8KB、autoFlush=true）；生成代码经 pageContext.setBufferConfig 生效。 */
    private int pageBufferSize = 8192;
    private boolean pageAutoFlush = true;
    private boolean sessionEnabled = true;
    private boolean errorPage;
    /** page 指令 errorPage（原始值；相对当前 JSP 解析）与 info。 */
    private String errorPageTarget;
    private String pageInfo;
    /** page 指令 extends：自定义生成类父类（默认 HttpJspBase）。 */
    private String extendsClass;
    /** 当前正在生成的标签体 lambda 深度（>0 时 SKIP_PAGE 需以 SkipPageException 向上传播）。 */
    private int tagBodyLambdaDepth;
    /** XML 语法页面的 tagdependent 原始 body（占位 token → XML 原文）：避免 XML→JSP 转换提前解释 body 内容。 */
    private final Map<String, String> tagDependentRaw = new LinkedHashMap<>();
    private int seq;
    /** JspIdConsumer 的 jsp:id 序号（每个标签动作唯一，翻译期确定）。 */
    private int jspIdSeq;
    /** page 指令校验（与 0.8.x 子集翻译器共用 {@link JspDirectiveValidator} 单一实现）。 */
    private final JspDirectiveValidator directiveValidator = new JspDirectiveValidator();
    /** page 指令的 deferredSyntaxAllowedAsLiteral（null → 取 JspOptions / jsp-property-group）。 */
    private Boolean pageDeferredSyntaxAllowedAsLiteral;
    /** page 指令的 errorOnELNotFound（JSP 3.1；true → 未解析标识符抛 PropertyNotFoundException）。 */
    private boolean pageErrorOnELNotFound;
    /** 当前 tag 文件 {@code <%@ tag deferredSyntaxAllowedAsLiteral %>}（null → tag 文件默认按字面量）。 */
    private Boolean tagFileDeferredSyntaxAllowedAsLiteral;
    /** jsp-property-group（2026-12-25）：el-ignored / scripting-invalid（有效 options 传入）。 */
    private boolean elIgnored;
    private final boolean scriptingInvalid;
    /** 原始页面源（TagLibraryValidator 的 PageData 输入；XML 语法页面为转换前的 XML 文档）。 */
    private String validatorSource = "";
    /** 当前页面是否为 XML 语法（JSP 规范：TagLibraryValidator 仅对 XML 语法 JSP 文档执行）。 */
    private boolean pageIsXml;
    /** P3：生成 Java 行 → JSP 源行映射。 */
    private final JspLineMap.Builder lineMap = JspLineMap.builder();
    /** P3：当前扫描内容的映射文件（页面 / include 片段 / tag 文件）；编译片段（snippet）期间保持外层文件。 */
    private String mappingFile;
    /** P3：>0 表示正在编译属性/片段等 snippet（offset 相对片段 → 不写行标记，由外层标签定位）。 */
    private int snippetDepth;

    private TaglibJspTranslator(String jspPath, String jspSource, JspTranslator.IncludeResolver resolver,
                                JspOptions options, TaglibRegistry registry) {
        this.jspPath = jspPath;
        this.source = jspSource == null ? "" : jspSource;
        this.mappingFile = jspPath;
        this.resolver = resolver;
        this.options = options;
        this.registry = registry;
        this.elIgnored = options != null && options.elIgnored();
        this.scriptingInvalid = options != null && options.scriptingInvalid();
        this.pageCharset = JspCodegen.pageCharset(options);
        // JSP 3.1：默认响应类型为 text/html（标准语法）或 text/xml（JSP 文档），charset 取页面编码；
        // JSP 文档默认输出 text/xml; charset=UTF-8。默认值由 JspCodegen 单点计算。
        this.contentType = JspCodegen.defaultContentType(options != null && options.isXml(), this.pageCharset);
    }

    static JspTranslator.Result translate(String jspPath, String jspSource,
                                          JspTranslator.IncludeResolver resolver,
                                          JspOptions options, TaglibRegistry registry) {
        String src = jspSource == null ? "" : jspSource;
        Map<String, String> tdRaw = new LinkedHashMap<>();
        if (options != null && options.isXml()) {
            // JSP 3.1：XML 语法下 body-content=tagdependent 的 body 必须按原文逐字传给标签处理器，
            // 不能被 XML→JSP 转换把 <jsp:scriptlet>/<jsp:useBean> 等解释成 JSP 元素（TCK tagDependentTest）。
            src = protectXmlTagDependentBodies(src, jspPath, registry, tdRaw);
            // 命名空间 URI 是否解析为 taglib 由既有 TaglibRegistry 判定（单一来源）；未在 taglib map
            // 中的 plain URI 按规范不报错、元素留作模板文本（TCK invalidPlainURITest）。
            src = JspXmlConverter.toJspText(src, jspPath,
                    uri -> registry != null && registry.resolve(uri) != null);
        }
        if (options != null && options.trimDirectiveWhitespaces()) {
            src = JspWhitespaceTrimmer.trim(src);
        }
        TaglibJspTranslator t = new TaglibJspTranslator(jspPath, src, resolver, options, registry);
        t.tagDependentRaw.putAll(tdRaw);
        t.validatorSource = jspSource == null ? "" : jspSource;
        t.pageIsXml = options != null && options.isXml();
        t.includeStack.add(jspPath);
        t.process(0, jspPath, 0, null, null, new int[1]);
        t.runTagLibraryValidators();
        return t.build();
    }

    /**
     * 翻译期执行页面所用 taglib 的 {@code <validator><validator-class>}（{@link TagLibraryValidator}）：
     * {@code validate(uri, prefix, pageData)} 返回非空 {@link ValidationMessage}[] → 翻译期错误（→ 500）。
     */
    private void runTagLibraryValidators() {
        runTagLibraryValidators(prefixToLib, prefixToUri, validatorSource, jspPath, pageIsXml);
    }

    private void runTagLibraryValidators(Map<String, TagLibrary> libs, Map<String, String> uris,
                                         String pageSource, String pagePath, boolean xmlSyntax) {
        // Pages TCK（tagLibraryValidatorAPITest / TranslationFailureTest）要求：标准语法页面同样调用
        // 配置的 TagLibraryValidator，且每个唯一 taglib URI 只调用一次（取第一个 prefix）。
        if (libs.isEmpty()) {
            return;
        }
        ClassLoader cl = registry != null && registry.classLoader() != null ? registry.classLoader()
                : Thread.currentThread().getContextClassLoader();
        if (cl == null) {
            cl = TaglibJspTranslator.class.getClassLoader();
        }
        Map<TagLibrary, String> libToPrefix = new java.util.IdentityHashMap<>();
        for (Map.Entry<String, TagLibrary> e : libs.entrySet()) {
            libToPrefix.putIfAbsent(e.getValue(), e.getKey());
        }
        for (Map.Entry<TagLibrary, String> e : libToPrefix.entrySet()) {
            TagLibrary lib = e.getKey();
            String validatorClass = lib.validatorClass();
            if (validatorClass == null || validatorClass.isBlank()) {
                continue;
            }
            String prefix = e.getValue();
            String uri = lib.uri() == null ? uris.getOrDefault(prefix, prefix) : lib.uri();
            jakarta.servlet.jsp.tagext.TagLibraryValidator validator;
            try {
                Class<?> cls = Class.forName(validatorClass, true, cl);
                Object instance = cls.getDeclaredConstructor().newInstance();
                if (!(instance instanceof jakarta.servlet.jsp.tagext.TagLibraryValidator v)) {
                    throw new IllegalArgumentException("TLD validator-class [" + validatorClass
                            + "] does not extend jakarta.servlet.jsp.tagext.TagLibraryValidator");
                }
                validator = v;
            } catch (IllegalArgumentException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new IllegalArgumentException("Cannot instantiate TagLibraryValidator [" + validatorClass
                        + "] for taglib [" + uri + "]: " + ex, ex);
            }
            try {
                Map<String, Object> init = new LinkedHashMap<>();
                for (Map.Entry<String, String> p : lib.validatorInitParams().entrySet()) {
                    init.put(p.getKey(), p.getValue());
                }
                validator.setInitParameters(init);
                String pageInput = JspXmlView.build(pageSource, pagePath, uris, xmlSyntax,
                        (currentPath, includeFile) -> resolver == null ? null
                                : resolver.resolve(currentPath, includeFile));
                jakarta.servlet.jsp.tagext.PageData pageData = new jakarta.servlet.jsp.tagext.PageData() {
                    @Override
                    public java.io.InputStream getInputStream() {
                        return new java.io.ByteArrayInputStream(
                                pageInput.getBytes(StandardCharsets.UTF_8));
                    }
                };
                // 注意 API 签名：validate(String prefix, String uri, PageData pageData)
                jakarta.servlet.jsp.tagext.ValidationMessage[] messages =
                        validator.validate(prefix, uri, pageData);
                if (messages != null && messages.length > 0) {
                    StringBuilder sb = new StringBuilder();
                    for (jakarta.servlet.jsp.tagext.ValidationMessage m : messages) {
                        if (m == null) {
                            continue;
                        }
                        if (sb.length() > 0) {
                            sb.append("; ");
                        }
                        sb.append(m.getId() == null || m.getId().isEmpty() ? "" : "[" + m.getId() + "] ");
                        sb.append(m.getMessage());
                    }
                    throw new IllegalArgumentException("TagLibraryValidator [" + validatorClass + "] for taglib ["
                            + uri + "] rejected page " + pagePath + ": " + sb);
                }
            } catch (IllegalArgumentException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                throw new IllegalArgumentException("TagLibraryValidator [" + validatorClass + "] for taglib ["
                        + uri + "] failed on page " + pagePath + ": " + ex, ex);
            } finally {
                try {
                    validator.release();
                } catch (RuntimeException ignored) {
                    // best effort
                }
            }
        }
    }

    /**
     * TagLibraryValidator 的 PageData 输入（JSP 3.1：XML view）。
     *
     * <p>XML 语法页面（.jspx / is-xml）直接使用原文。经典语法页面当前构造最小合法 XML view：
     * {@code <jsp:root xmlns:jsp=... xmlns:prefix=uri version="3.1"><jsp:text>原文</jsp:text></jsp:root>}，
     * 使 JSTL TLV 等按 XML 解析的验证器能正常执行而不把原始 JSP 当 XML。**待实现**：完整经典 JSP
     * XML view（jsp:scriptlet/declaration/expression/text/directive.* 与 jsp:id）——见
     * docs/design/pages-3.1-conformance-design.md。</p>
     */
    private static String escapeXmlText(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String escapeXmlAttr(String s) {
        return escapeXmlText(s).replace("\"", "&quot;");
    }

    // ------------------------------------------------------------------

    private StringBuilder current() {
        return codeStack.isEmpty() ? body : codeStack.peek();
    }

    private void emitLiteral(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        JspCodegen.appendLiteralWrite(current(), text);
    }

    private void emitEl(String expr, int jspLine) {
        if (expr.length() > options.maxExpressionLength()) {
            throw new IllegalArgumentException("EL expression too long (" + expr.length() + " > "
                    + options.maxExpressionLength() + ") in " + jspPath);
        }
        current().append("out.print(").append(EL).append("ElEngine.value(\"")
                .append(JspCodegen.escapeJava(expr)).append("\", pageContext, _OWC_FUNCTIONS));");
        if (jspLine > 0) {
            current().append(lineMap.exactSuffix(mappingFile, jspLine));
        }
        current().append('\n');
    }

    // ---------------- P3：行号映射辅助 ----------------

    /** 当前扫描 offset 对应的 JSP 行（snippet 期间返回 0 = 不写标记，由外层标签定位）。 */
    private int mappingLine(int offset) {
        if (snippetDepth > 0) {
            return 0;
        }
        return JspLineMap.Builder.lineAt(source, offset);
    }

    /** 原始脚本代码（scriptlet/声明）：逐行追加行尾标记；snippet 期间保持原样。 */
    private String rawCode(String raw, int firstLine) {
        if (firstLine > 0) {
            return lineMap.annotate(raw, firstLine, mappingFile);
        }
        return raw + "\n";
    }

    /**
     * {@code <%= expr %>} / {@code <jsp:expression>}：生成片段统一由
     * {@link JspCodegen#expressionStatement} 产出（taglib 兼容边界：单行行标记用表达式起始行）。
     */
    private String expressionStatement(String expr, int firstLine) {
        return JspCodegen.expressionStatement(expr, firstLine, lineMap, mappingFile, false);
    }

    /** 把翻译期异常定位到当前扫描 offset（snippet 期间不定位，交外层标签）。 */
    private RuntimeException located(RuntimeException e, int offset) {
        if (snippetDepth > 0) {
            return e;
        }
        return JspTranslationException.locate(e, mappingFile, JspLineMap.Builder.lineAt(source, offset));
    }

    // ------------------------------------------------------------------
    // 顶层扫描：文本 / `<%...%>` / `${...}` / 标签
    // ------------------------------------------------------------------

    /**
     * 处理 {@code [start, ...)}；若 {@code stopName != null} 则到匹配的 {@code </stopPrefix:stopName>} 为止。
     * 返回停止位置（匹配关闭标签的 {@code >} 之后）；{@code closeStart[0]} 记录关闭标签的起始下标。
     */
    private int process(int start, String jspPath, int depth, String stopPrefix, String stopName,
                        int[] closeStart) {
        if (depth > options.maxTagDepth()) {
            throw new IllegalArgumentException("JSP tag/include nesting too deep (" + depth + " > "
                    + options.maxTagDepth() + ") in " + jspPath);
        }
        int i = start;
        int n = source.length();
        StringBuilder text = new StringBuilder();
        while (i < n) {
            char c = source.charAt(i);
            if (c == '<') {
                // JSP 模板文本转义：\<% → <%（须在 <% / </ 判定之前，否则 '<' 被当普通文本消费后
                // 反斜杠无法再与 % 匹配；TCK positiveEscapingTest 模板文本 "Joe said <\%"）。
                if (i + 2 < n && source.charAt(i + 1) == '\\' && source.charAt(i + 2) == '%') {
                    text.append("<%");
                    i += 3;
                    continue;
                }
                if (source.startsWith("<%", i)) {
                    flushText(text);
                    if (source.startsWith("<%--", i)) {
                        int end = source.indexOf("--%>", i + 4);
                        if (end < 0) {
                            // R5：默认 taglib 模式后，未闭合元素也必须携带 JSP 行号（与 legacy 翻译器对齐；
                            // 此前裸 IllegalArgumentException 让 JspCompiler 只能报 jspLine=-1）。
                            throw located(new IllegalArgumentException("Unterminated JSP comment in " + jspPath), i);
                        }
                        i = end + 4;
                        continue;
                    }
                    int close = source.indexOf("%>", i + 2);
                    if (close < 0) {
                        throw located(new IllegalArgumentException("Unterminated JSP tag in " + jspPath), i);
                    }
                    char kind = source.charAt(i + 2);
                    // JSP 转义：脚本元素/表达式内的 %>\ 以 %\> 书写（去反斜杠后交 javac）；仅处理这一种转义。
                    String inner = unescapeScriptlet(source.substring(i + 2, close));
                    if (kind != '@' && scriptingInvalid) {
                        throw located(new IllegalArgumentException("Scripting elements are disallowed by "
                                + "jsp-property-group (scripting-invalid) in " + jspPath), i);
                    }
                    int line = mappingLine(i);
                    if (kind == '@') {
                        try {
                            handleDirective(inner.substring(1), jspPath, depth);
                        } catch (RuntimeException e) {
                            throw located(e, i);
                        }
                    } else if (kind == '!') {
                        declarations.append(rawCode(inner.substring(1), line));
                    } else if (kind == '=') {
                        current().append(expressionStatement(inner.substring(1), line));
                    } else {
                        current().append(rawCode(inner, line));
                    }
                    i = close + 2;
                    continue;
                }
                if (source.startsWith("</", i)) {
                    int p = i + 2;
                    while (p < n && Character.isWhitespace(source.charAt(p))) {
                        p++;
                    }
                    int ns = p;
                    while (p < n && (isNameChar(source.charAt(p)) || source.charAt(p) == ':')) {
                        p++;
                    }
                    String closing = source.substring(ns, p);
                    int gt = source.indexOf('>', p);
                    if (gt < 0) {
                        throw located(new IllegalArgumentException("Unterminated closing tag </" + closing
                                + "> in " + jspPath), i);
                    }
                    if (stopName != null && closing.equals(stopPrefix + ":" + stopName)) {
                        flushText(text);
                        closeStart[0] = i;
                        return gt + 1;
                    }
                    String qprefix = closing.contains(":") ? closing.substring(0, closing.indexOf(':')) : "";
                    if (!qprefix.isEmpty() && (qprefix.equals("jsp") || prefixToLib.containsKey(qprefix))) {
                        throw located(new IllegalArgumentException("Unexpected closing tag </" + closing + "> in "
                                + jspPath), i);
                    }
                    text.append('<');
                    i++;
                    continue;
                }
                int nameEnd = openTagNameEnd(i);
                if (nameEnd > 0) {
                    String qname = source.substring(i + 1, nameEnd);
                    int colon = qname.indexOf(':');
                    String prefix = qname.substring(0, colon);
                    String name = qname.substring(colon + 1);
                    boolean known = prefix.equals("jsp") || prefixToLib.containsKey(prefix);
                    if (!prefix.equals("jsp")) {
                        seenTagPrefixes.add(prefix);
                    }
                    if (known) {
                        flushText(text);
                        int tagLine = mappingLine(i);
                        if (tagLine > 0) {
                            current().append(lineMap.regionMarker(mappingFile, tagLine));
                        }
                        try {
                            i = handleTag(i, nameEnd, prefix, name, jspPath, depth, closeStart);
                        } catch (RuntimeException e) {
                            throw located(e, i);
                        }
                        if (tagLine > 0) {
                            current().append(lineMap.endMarker());
                        }
                        continue;
                    }
                }
                text.append('<');
                i++;
                continue;
            }
            if (!elIgnored && c == '#' && i + 1 < n && source.charAt(i + 1) == '{') {
                if (!deferredSyntaxAllowedAsLiteral()) {
                    throw located(new IllegalArgumentException("Deferred syntax '#{' is not allowed as a literal "
                            + "in template text (deferredSyntaxAllowedAsLiteral=false) in " + jspPath), i);
                }
                text.append(c);
                i++;
                continue;
            }
            if (!elIgnored && c == '$' && i + 1 < n && source.charAt(i + 1) == '{') {
                flushText(text);
                int end = JspCodegen.findClosingBrace(source, i + 2);
                if (end < 0) {
                    text.append(source, i, n);
                    i = n;
                    break;
                }
                emitEl(source.substring(i + 2, end), mappingLine(i));
                i = end + 1;
                continue;
            }
            // JSP 模板文本转义：\<% → <% 与 %\> → %>（避免被当作脚本元素边界）。
            if (c == '<' && i + 2 < n && source.charAt(i + 1) == '\\' && source.charAt(i + 2) == '%') {
                text.append("<%");
                i += 3;
                continue;
            }
            if (c == '%' && i + 2 < n && source.charAt(i + 1) == '\\' && source.charAt(i + 2) == '>') {
                text.append("%>");
                i += 3;
                continue;
            }
            text.append(c);
            i++;
        }
        flushText(text);
        if (stopName != null) {
            throw located(new IllegalArgumentException("Missing closing tag </" + stopPrefix + ":" + stopName
                    + "> in " + jspPath), Math.max(0, n - 1));
        }
        return n;
    }

    private void flushText(StringBuilder text) {
        if (text.length() > 0) {
            emitLiteral(text.toString());
            text.setLength(0);
        }
    }

    /** 若 {@code source[start..]} 是 {@code <prefix:name} 形式（非关闭标签），返回 name 之后的下标；否则 -1。 */
    private int openTagNameEnd(int start) {
        int n = source.length();
        int i = start + 1;
        if (i >= n || !isNameStart(source.charAt(i))) {
            return -1;
        }
        int prefixStart = i;
        while (i < n && isNameChar(source.charAt(i))) {
            i++;
        }
        if (i >= n || source.charAt(i) != ':') {
            return -1;
        }
        String prefix = source.substring(prefixStart, i);
        if (prefix.isEmpty()) {
            return -1;
        }
        i++;
        if (i >= n || !isNameStart(source.charAt(i))) {
            return -1;
        }
        int nameStart = i;
        while (i < n && isNameChar(source.charAt(i))) {
            i++;
        }
        if (i == nameStart) {
            return -1;
        }
        if (i < n) {
            char c = source.charAt(i);
            if (!(Character.isWhitespace(c) || c == '>' || c == '/')) {
                return -1;
            }
        }
        return i;
    }

    private static boolean isNameStart(char c) {
        return Character.isLetter(c) || c == '_';
    }

    private static boolean isNameChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.';
    }

    private static String unescapeScriptlet(String code) {
        return code == null ? "" : code.replace("%\\>", "%>");
    }

    // ------------------------------------------------------------------
    // 指令
    // ------------------------------------------------------------------

    /** 有效 deferredSyntaxAllowedAsLiteral：tag 文件显式值 > page 指令 > jsp-property-group/options。 */
    private boolean deferredSyntaxAllowedAsLiteral() {
        if (tagFileDeferredSyntaxAllowedAsLiteral != null) {
            return tagFileDeferredSyntaxAllowedAsLiteral;
        }
        if (pageDeferredSyntaxAllowedAsLiteral != null) {
            return pageDeferredSyntaxAllowedAsLiteral;
        }
        return options != null && options.deferredSyntaxAllowedAsLiteral();
    }

    private void handleDirective(String bodyText, String jspPath, int depth) {
        String content = bodyText.trim();
        int split = 0;
        while (split < content.length() && !Character.isWhitespace(content.charAt(split))) {
            split++;
        }
        String name = content.substring(0, split);
        String attrText = split < content.length() ? content.substring(split + 1) : "";
        Map<String, String> attrs = JspDirectiveValidator.parseAttributes(attrText);
        switch (name) {
            case "page" -> {
                if (!tagFileStack.isEmpty()) {
                    throw new IllegalArgumentException("<%@ page %> directive is not allowed in a tag file in "
                            + jspPath);
                }
                directiveValidator.validatePage(attrs, jspPath);
                if (attrs.containsKey("deferredSyntaxAllowedAsLiteral")) {
                    pageDeferredSyntaxAllowedAsLiteral = Boolean.valueOf("true".equalsIgnoreCase(
                            attrs.get("deferredSyntaxAllowedAsLiteral").trim()));
                }
                String ct = attrs.get("contentType");
                if (ct != null && tagFileStack.isEmpty()) {
                    // contentType 未带 charset 时按 JSP 规范补全：标准语法用页面编码，JSP 文档用 ISO-8859-1。
                    contentType = JspEncoding.withDefaultCharset(ct, pageCharset,
                            options != null && options.isXml());
                }
                addImportList(attrs.get("import"));
                String session = attrs.get("session");
                if (session != null && tagFileStack.isEmpty()) {
                    sessionEnabled = !"false".equalsIgnoreCase(session.trim());
                }
                String isErrorPage = attrs.get("isErrorPage");
                if (isErrorPage != null && tagFileStack.isEmpty()) {
                    errorPage = "true".equalsIgnoreCase(isErrorPage.trim());
                }
                String ep = attrs.get("errorPage");
                if (ep != null && tagFileStack.isEmpty()) {
                    errorPageTarget = ep.trim();
                }
                String info = attrs.get("info");
                if (info != null && tagFileStack.isEmpty()) {
                    pageInfo = info;
                }
                String isEl = attrs.get("isELIgnored");
                if (isEl != null && tagFileStack.isEmpty()) {
                    elIgnored = "true".equalsIgnoreCase(isEl.trim());
                }
                String ext = attrs.get("extends");
                if (ext != null && tagFileStack.isEmpty()) {
                    String ec = ext.trim();
                    if (ec.isEmpty() || !ec.matches("[A-Za-z_$][A-Za-z0-9_$.]*")) {
                        throw new IllegalArgumentException("Invalid page directive extends [" + ext + "] in "
                                + jspPath);
                    }
                    extendsClass = ec;
                }
                // JSP 规范 Table JSP.3-1：page 指令的 isELIgnored 覆盖 web.xml jsp-property-group 的 el-ignored。
                String pageElIgnored = attrs.get("isELIgnored");
                if (pageElIgnored != null && tagFileStack.isEmpty()) {
                    elIgnored = "true".equalsIgnoreCase(pageElIgnored.trim());
                }
                String errorOnELNotFound = attrs.get("errorOnELNotFound");
                if (errorOnELNotFound != null && tagFileStack.isEmpty()) {
                    pageErrorOnELNotFound = "true".equalsIgnoreCase(errorOnELNotFound.trim());
                }
                String pageBuffer = attrs.get("buffer");
                if (pageBuffer != null && tagFileStack.isEmpty()) {
                    String bv = pageBuffer.trim().toLowerCase(java.util.Locale.ROOT);
                    if ("none".equals(bv)) {
                        pageBufferSize = 0;
                    } else if (bv.endsWith("kb") && bv.length() > 2) {
                        try {
                            pageBufferSize = Integer.parseInt(bv.substring(0, bv.length() - 2)) * 1024;
                        } catch (NumberFormatException ignored) {
                            // validator 已拒绝非法值
                        }
                    }
                }
                String autoFlushAttr = attrs.get("autoFlush");
                if (autoFlushAttr != null && tagFileStack.isEmpty()) {
                    pageAutoFlush = !"false".equalsIgnoreCase(autoFlushAttr.trim());
                }
            }
            case "include" -> {
                String file = attrs.get("file");
                if (file == null) {
                    return;
                }
                if (resolver == null || depth >= 20 || includeStack.contains(file)) {
                    return;
                }
                try {
                    String included = resolver.resolve(jspPath, file);
                    if (options != null && options.trimDirectiveWhitespaces()) {
                        included = JspWhitespaceTrimmer.trim(included);
                    }
                    includeStack.add(file);
                    String prevSource = source;
                    String prevMappingFile = mappingFile;
                    source = included;
                    // P3：include 片段以自身路径 + 行号参与映射（嵌套 include 相对路径解析也更准确）
                    mappingFile = JspCodegen.resolveIncludePath(jspPath, file);
                    try {
                        process(0, mappingFile, depth + 1, null, null, new int[1]);
                    } finally {
                        source = prevSource;
                        mappingFile = prevMappingFile;
                        includeStack.remove(file);
                    }
                } catch (IOException e) {
                    throw new IllegalArgumentException("JSP include failed: " + file + ": " + e.getMessage(), e);
                }
            }
            case "taglib" -> {
                String prefix = attrs.get("prefix");
                String uri = attrs.get("uri");
                String tagdir = attrs.get("tagdir");
                boolean hasUri = uri != null && !uri.isBlank();
                boolean hasTagdir = tagdir != null && !tagdir.isBlank();
                if (prefix == null || prefix.isBlank() || (!hasUri && !hasTagdir)) {
                    throw new IllegalArgumentException("<%@ taglib %> requires prefix and uri (or tagdir) in " + jspPath);
                }
                if (seenTagPrefixes.contains(prefix.trim())) {
                    throw new IllegalArgumentException("<%@ taglib %> directive for prefix [" + prefix.trim()
                            + "] appears after an action using that prefix in " + jspPath);
                }
                if (hasUri && hasTagdir) {
                    throw new IllegalArgumentException("<%@ taglib %> cannot specify both uri and tagdir in " + jspPath);
                }
                prefix = prefix.trim();
                TagLibrary lib;
                String boundUri;
                if (hasTagdir) {
                    if (registry == null) {
                        throw new IllegalArgumentException("<%@ taglib tagdir=\"" + tagdir
                                + "\" %> requires a webapp TLD registry in " + jspPath);
                    }
                    lib = tagdirLibrary(tagdir.trim(), jspPath);
                    boundUri = "tagdir:" + tagdir.trim();
                } else {
                    uri = uri.trim();
                    lib = registry == null ? null : registry.resolve(uri);
                    boundUri = uri;
                    if (lib == null && registry != null && !uri.startsWith("/") && !uri.contains(":")
                            && !uri.contains("\\") && !uri.contains("\0")) {
                        // JSP 3.1：相对 taglib URI 相对于当前 JSP 所在目录解析（TCK tldImplicitTldJspVersionNotMatchTest
                        // 的 "WEB-INF/tag.tld"、tldResPathRelativeUriTest 的 "../WEB-INF/webxml.tld"）。
                        // 运行期 TagRuntime 只拿到 URI（无当前页路径）→ 绑定解析后的上下文路径。
                        String resolved = resolvePageRelative(jspPath, uri);
                        lib = registry.resolve(resolved);
                        if (lib != null) {
                            boundUri = resolved;
                        }
                    }
                    if (lib == null) {
                        throw new IllegalArgumentException("Taglib uri [" + uri + "] (prefix [" + prefix
                                + "]) not found in webapp TLDs/web.xml/jar META-INF in " + jspPath);
                    }
                }
                prefixToLib.put(prefix, lib);
                prefixToUri.put(prefix, boundUri);
                functionLibs.putIfAbsent(prefix, lib);
            }
            case "tag", "attribute", "variable" -> {
                // tag 文件指令：元数据由 parseTagFileMeta 预先解析；仅允许出现在 tag 文件中。
                if (tagFileStack.isEmpty()) {
                    throw new IllegalArgumentException("<%@ " + name + " %> directive is only allowed in a tag "
                            + "file in " + jspPath);
                }
                // JSP 3.1 tag 指令支持 import（tag 文件生成类的 import；与页面显式 import 共享）。
                if ("tag".equals(name)) {
                    addImportList(attrs.get("import"));
                }
            }
            default -> {
                // 其它指令不在支持范围
            }
        }
    }

    /** 指令 {@code import="a, b"}（可重复出现，已由 parseAttributes 按逗号合并）→ 生成类 import 集合。 */
    private void addImportList(String importList) {
        if (importList == null) {
            return;
        }
        for (String imp : importList.split(",")) {
            String t = imp.trim();
            if (!t.isEmpty()) {
                imports.add(t);
            }
        }
    }

    // ------------------------------------------------------------------
    // 标签（自定义 + 标准动作）
    // ------------------------------------------------------------------

    private record OpenTag(Map<String, String> attrs, boolean selfClosing, int after) {
    }

    /** 从 {@code from}（tag 名之后）解析属性直到 {@code >} / {@code />}。 */
    private OpenTag parseOpenTag(int from) {
        Map<String, String> attrs = new LinkedHashMap<>();
        int i = from;
        int n = source.length();
        while (i < n) {
            while (i < n && Character.isWhitespace(source.charAt(i))) {
                i++;
            }
            if (i >= n) {
                break;
            }
            if (source.charAt(i) == '>') {
                return new OpenTag(attrs, false, i + 1);
            }
            if (source.startsWith("/>", i)) {
                return new OpenTag(attrs, true, i + 2);
            }
            int ns = i;
            while (i < n && (Character.isLetterOrDigit(source.charAt(i)) || source.charAt(i) == '_'
                    || source.charAt(i) == '-' || source.charAt(i) == ':' || source.charAt(i) == '.')) {
                i++;
            }
            if (i == ns) {
                throw new IllegalArgumentException("Malformed tag attribute near pos " + i + " in " + jspPath);
            }
            String attrName = source.substring(ns, i);
            while (i < n && Character.isWhitespace(source.charAt(i))) {
                i++;
            }
            if (i >= n || source.charAt(i) != '=') {
                throw new IllegalArgumentException("Malformed attribute [" + attrName + "] (missing '=') in "
                        + jspPath);
            }
            i++;
            while (i < n && Character.isWhitespace(source.charAt(i))) {
                i++;
            }
            if (i >= n) {
                throw new IllegalArgumentException("Malformed attribute [" + attrName + "] in " + jspPath);
            }
            char q = source.charAt(i);
            if (q == '"' || q == '\'') {
                // JSP 属性值转义：\" \' \\ 分别还原为 " ' \（用于属性值内的 RT 表达式/EL 字符串字面量）。
                StringBuilder val = new StringBuilder();
                int end = i + 1;
                boolean closed = false;
                boolean esc = false;
                for (; end < n; end++) {
                    char ch = source.charAt(end);
                    if (esc) {
                        if (ch == '\\' || ch == '\'' || ch == '"') {
                            val.append(ch);
                        } else {
                            val.append('\\').append(ch);
                        }
                        esc = false;
                    } else if (ch == '\\') {
                        esc = true;
                    } else if (ch == q) {
                        closed = true;
                        break;
                    } else {
                        val.append(ch);
                    }
                }
                if (esc) {
                    val.append('\\');
                }
                if (!closed) {
                    throw new IllegalArgumentException("Unterminated attribute value for [" + attrName + "] in "
                            + jspPath);
                }
                attrs.put(attrName, val.toString());
                i = end + 1;
            } else {
                int end = i;
                while (end < n && !Character.isWhitespace(source.charAt(end)) && source.charAt(end) != '>'
                        && !source.startsWith("/>", end)) {
                    end++;
                }
                attrs.put(attrName, source.substring(i, end));
                i = end;
            }
        }
        throw new IllegalArgumentException("Unterminated tag in " + jspPath);
    }

    private int handleTag(int start, int nameEnd, String prefix, String name, String jspPath, int depth,
                          int[] parentCloseStart) {
        OpenTag open = parseOpenTag(nameEnd);
        if (prefix.equals("jsp")) {
            return handleStandardAction(name, open, jspPath, depth);
        }
        return handleCustomTag(prefix, name, open, jspPath, depth);
    }

    // ---------------- 自定义标签 ----------------

    /** 属性规格（统一 custom Tag 的 AttributeInfo 与 tag 文件 attribute 指令）。 */
    private record AttrSpec(boolean required, boolean rtexprvalue, boolean fragment,
                            boolean deferredValue, boolean deferredMethod,
                            String deferredValueType, String deferredMethodSignature) {
        boolean deferred() {
            return deferredValue || deferredMethod;
        }
    }

    /** `<jsp:attribute>` 的原始内容 + trim（编译延迟到确定 trim 后）。 */
    private record JspAttrBody(String raw, boolean trim) {
    }

    /** 已解析的调用方标签体：`<jsp:attribute>` 列表 + 普通 body / `<jsp:body>`。 */
    private static final class TagBodyParts {
        final Map<String, JspAttrBody> attributes = new LinkedHashMap<>();
        String bodyCode = "";
        String rawBody = "";
        boolean hasBody;
        boolean hasJspBody;
        int end;
    }

    private int handleCustomTag(String prefix, String name, OpenTag open, String jspPath, int depth) {
        TagLibrary lib = prefixToLib.get(prefix);
        String uri = prefixToUri.get(prefix);
        TagInfo info = lib == null ? null : lib.tag(name);
        if (info == null) {
            throw new IllegalArgumentException("Tag <" + prefix + ":" + name + "> is not defined in taglib ["
                    + uri + "] in " + jspPath);
        }
        if (info.isTagFile()) {
            return handleTagFileTag(prefix, name, info, open, jspPath, depth);
        }
        validateExpressionAttributeSetters(info, jspPath);
        TagBodyParts parts = parseTagBody(prefix, name, open, jspPath, depth);

        Map<String, AttrSpec> specs = new LinkedHashMap<>();
        for (AttributeInfo ai : info.attributes().values()) {
            specs.put(ai.name(), new AttrSpec(ai.required(), ai.rtexprvalue(), ai.fragment(),
                    ai.deferredValue(), ai.deferredMethod(), ai.deferredValueType(),
                    ai.deferredMethodSignature()));
        }
        LinkedHashMap<String, String> values = buildAttributeValues(prefix, name, open, parts, specs,
                info.dynamicAttributes(), jspPath, depth);
        // 标签变量（2026-12-26）：TLD <variable> + TagExtraInfo.getVariableInfo / validate
        List<BoundVar> vars = new ArrayList<>(resolveBoundVariables(info.variables(), open, parts, prefix, name,
                jspPath));
        if (info.teiClass() != null) {
            vars.addAll(runTagExtraInfo(info, lib, open, parts, jspPath));
        }

        // fragment 属性：生成局部变量（供 body 内 <jsp:invoke> 的 fragment 作用域帧与 body 包装用）
        List<String> fragNames = new ArrayList<>();
        List<String> fragVars = new ArrayList<>();
        for (Map.Entry<String, String> e : values.entrySet()) {
            AttrSpec spec = specs.get(e.getKey());
            if (spec != null && spec.fragment()) {
                String var = "_owcFrag" + (++seq);
                current().append("jakarta.servlet.jsp.tagext.JspFragment ").append(var).append(" = ")
                        .append(e.getValue()).append(";\n");
                fragNames.add(e.getKey());
                fragVars.add(var);
                e.setValue(var);
            }
        }

        String bodyContent = info.bodyContent();
        String bodyExpr = "null";
        if (!open.selfClosing() && parts.hasBody) {
            switch (bodyContent) {
                case "empty" -> {
                    if (!parts.rawBody.isBlank()) {
                        throw new IllegalArgumentException("Tag <" + prefix + ":" + name
                                + "> has body-content=empty but a body was provided in " + jspPath);
                    }
                    bodyExpr = "null";
                }
                case "tagdependent" -> {
                    if (!parts.rawBody.isEmpty()) {
                        bodyExpr = tagBodyExpr("out.write(\"" + JspCodegen.escapeJava(
                                restoreTagDependent(parts.rawBody)) + "\");\n", fragNames, fragVars);
                    }
                }
                default -> {
                    // 空 body 语义（TCK jspBodyEmptyBodyTest / BodyTagSupportEmptyTagTest）：
                    //  - <jsp:body/> 或 <jsp:body></jsp:body> → 空；
                    //  - 仅 <jsp:attribute>（无 <jsp:body>）→ 空；
                    //  - 自闭合 / 无任何 body 内容 → 空；
                    //  - 纯空白文本 body 是合法 body（非空），须 setBodyContent/doInitBody/doAfterBody。
                    boolean bodyIsEmpty;
                    if (parts.hasJspBody) {
                        bodyIsEmpty = parts.rawBody.isEmpty();
                    } else if (!parts.attributes.isEmpty()) {
                        // 有 <jsp:attribute>：仅当其后没有实际正文（空白/空）才为空；例如
                        // <tag><jsp:attribute ...>F</jsp:attribute>BB</tag> 的 BB 仍是合法 body。
                        bodyIsEmpty = parts.rawBody.isBlank();
                    } else {
                        bodyIsEmpty = parts.rawBody.isEmpty();
                    }
                    if (!bodyIsEmpty) {
                        bodyExpr = tagBodyExpr(variableBodyDecls(vars) + parts.bodyCode, fragNames, fragVars);
                    }
                }
            }
        }

        StringBuilder sb = current();
        sb.append("if (").append(RUNTIME).append("TagRuntime.execute(pageContext, \"")
                .append(JspCodegen.escapeJava(uri)).append("\", \"")
                .append(JspCodegen.escapeJava(name)).append("\", new String[]{");
        appendStringArray(sb, values.keySet());
        sb.append("}, new Object[]{");
        appendExprArray(sb, values.values());
        // JspIdConsumer：每个标签动作在翻译期分配稳定的 jsp:id（同一翻译单元唯一，跨请求稳定）。
        sb.append("}, ").append(bodyExpr).append(", \"jspid_").append(++jspIdSeq).append("\")) { ")
                .append(skipPageSnippet()).append("}\n");
        emitVariableAfterDecls(vars);
        return parts.end;
    }

    private static void appendStringArray(StringBuilder sb, java.util.Collection<String> values) {
        int i = 0;
        for (String v : values) {
            if (i++ > 0) {
                sb.append(", ");
            }
            sb.append('"').append(JspCodegen.escapeJava(v)).append('"');
        }
    }

    private static void appendExprArray(StringBuilder sb, java.util.Collection<String> values) {
        int i = 0;
        for (String v : values) {
            if (i++ > 0) {
                sb.append(", ");
            }
            sb.append(v);
        }
    }

    /**
     * 解析自定义标签/tag 文件调用的 body：开头的 `<jsp:attribute>` 元素（任意个）→ 可选 `<jsp:body>` 或普通 body。
     * `<jsp:attribute>` 的内容先只记录原始文本（待 trim 后编译）；普通 body 直接编译进当前代码缓冲。
     */
    private TagBodyParts parseTagBody(String prefix, String name, OpenTag open, String jspPath, int depth) {
        TagBodyParts parts = new TagBodyParts();
        int n = source.length();
        int i = open.after();
        if (open.selfClosing()) {
            parts.end = i;
            return parts;
        }
        while (true) {
            int j = i;
            while (j < n && Character.isWhitespace(source.charAt(j))) {
                j++;
            }
            if (!isJspActionStart(j, "attribute")) {
                break;
            }
            OpenTag a = parseOpenTag(j + "<jsp:attribute".length());
            String attrName = a.attrs().get("name");
            if (attrName == null || attrName.isBlank()) {
                throw new IllegalArgumentException("<jsp:attribute> requires name in " + jspPath);
            }
            attrName = attrName.trim();
            // JSP 3.1 §JSP.5.7（<jsp:attribute name> 为 QName）：前缀匹配宿主标签的 taglib 前缀时取本地名；
            // 不匹配则保持原名（由后续未知属性/动态属性路径处理，按规范为翻译错误）。
            int qnColon = attrName.indexOf(':');
            if (qnColon > 0 && prefix != null && attrName.substring(0, qnColon).equals(prefix)) {
                attrName = attrName.substring(qnColon + 1);
            }
            String trimAttr = a.attrs().get("trim");
            boolean trim = trimAttr == null || !"false".equalsIgnoreCase(trimAttr.trim());
            String raw;
            if (a.selfClosing()) {
                raw = "";
                i = a.after();
            } else {
                int bodyStart = a.after();
                codeStack.push(new StringBuilder());
                int[] closeStart = new int[1];
                int end;
                try {
                    end = process(bodyStart, jspPath, depth + 1, "jsp", "attribute", closeStart);
                } finally {
                    codeStack.pop();
                }
                raw = source.substring(bodyStart, closeStart[0]);
                i = end;
            }
            if (parts.attributes.containsKey(attrName)) {
                throw new IllegalArgumentException("Duplicate <jsp:attribute name=\"" + attrName + "\"> in "
                        + jspPath);
            }
            parts.attributes.put(attrName, new JspAttrBody(raw, trim));
        }

        int j = i;
        while (j < n && Character.isWhitespace(source.charAt(j))) {
            j++;
        }
        if (isJspActionStart(j, "body")) {
            OpenTag b = parseOpenTag(j + "<jsp:body".length());
            if (!b.attrs().isEmpty()) {
                throw new IllegalArgumentException("<jsp:body> does not accept attributes in " + jspPath);
            }
            if (b.selfClosing()) {
                i = b.after();
            } else {
                int bodyStart = b.after();
                codeStack.push(new StringBuilder());
                int[] closeStart = new int[1];
                int end;
                tagBodyLambdaDepth++;
                try {
                    end = process(bodyStart, jspPath, depth + 1, "jsp", "body", closeStart);
                    parts.bodyCode = codeStack.peek().toString();
                } finally {
                    tagBodyLambdaDepth--;
                    codeStack.pop();
                }
                parts.rawBody = source.substring(bodyStart, closeStart[0]);
                i = end;
            }
            parts.hasJspBody = true;
            int k = i;
            while (k < n && Character.isWhitespace(source.charAt(k))) {
                k++;
            }
            if (!source.startsWith("</", k)) {
                throw new IllegalArgumentException("Expected </" + prefix + ":" + name + "> after </jsp:body> in "
                        + jspPath);
            }
            int gt = source.indexOf('>', k);
            if (gt < 0) {
                throw new IllegalArgumentException("Unterminated closing tag after </jsp:body> in " + jspPath);
            }
            String closing = source.substring(k + 2, gt).trim();
            if (!closing.equals(prefix + ":" + name)) {
                throw new IllegalArgumentException("Expected </" + prefix + ":" + name + "> but found </"
                        + closing + "> in " + jspPath);
            }
            i = gt + 1;
        } else {
            codeStack.push(new StringBuilder());
            int[] closeStart = new int[1];
            int end;
            tagBodyLambdaDepth++;
            try {
                end = process(i, jspPath, depth + 1, prefix, name, closeStart);
                parts.bodyCode = codeStack.peek().toString();
            } finally {
                tagBodyLambdaDepth--;
                codeStack.pop();
            }
            parts.rawBody = source.substring(i, closeStart[0]);
            i = end;
        }
        parts.hasBody = true;
        parts.end = i;
        return parts;
    }

    private boolean isJspActionStart(int i, String action) {
        String open = "<jsp:" + action;
        if (i < 0 || !source.startsWith(open, i)) {
            return false;
        }
        int after = i + open.length();
        if (after >= source.length()) {
            return false;
        }
        char c = source.charAt(after);
        return Character.isWhitespace(c) || c == '>' || c == '/';
    }

    /**
     * 校验并生成调用方属性值表达式（普通属性 + `<jsp:attribute>`）。
     * 普通属性：字面量 / `${}` / `#{ }` / `<%= %>`（按 rtexprvalue）；fragment 属性 → JspFragment。
     * `<jsp:attribute>`：fragment → JspFragment；普通 → 纯 EL 取原始值，否则捕获输出字符串（trim 后）。
     */
    private LinkedHashMap<String, String> buildAttributeValues(String prefix, String name, OpenTag open,
                                                               TagBodyParts parts, Map<String, AttrSpec> specs,
                                                               boolean dynamicAttributes, String jspPath,
                                                               int depth) {
        LinkedHashMap<String, String> values = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : open.attrs().entrySet()) {
            String attrName = e.getKey();
            String raw = e.getValue();
            AttrSpec spec = specs.get(attrName);
            if (spec == null) {
                if (!dynamicAttributes) {
                    throw new IllegalArgumentException("Unknown attribute [" + attrName + "] for tag <" + prefix
                            + ":" + name + "> in " + jspPath);
                }
                checkDeferredAttributeSyntax(raw, false, "dynamic attribute [" + attrName + "] of tag <" + prefix
                        + ":" + name + ">", jspPath);
                values.put(attrName, attributeExpression(raw, true, jspPath, attrName));
            } else if (spec.fragment()) {
                values.put(attrName, fragmentFromContent(raw, false, jspPath, attrName, depth));
            } else if (spec.deferred() && options.deferredEnabled()) {
                values.put(attrName, deferredExpression(raw, spec, jspPath, attrName));
            } else {
                checkDeferredAttributeSyntax(raw, spec.deferred(), "attribute [" + attrName + "] of tag <" + prefix
                        + ":" + name + ">", jspPath);
                values.put(attrName, attributeExpression(raw, spec.rtexprvalue() || spec.deferred(), jspPath,
                        attrName));
            }
        }
        for (Map.Entry<String, JspAttrBody> e : parts.attributes.entrySet()) {
            String attrName = e.getKey();
            JspAttrBody body = e.getValue();
            if (open.attrs().containsKey(attrName)) {
                throw new IllegalArgumentException("Attribute [" + attrName + "] of tag <" + prefix + ":" + name
                        + "> is specified both as a normal attribute and with <jsp:attribute> in " + jspPath);
            }
            AttrSpec spec = specs.get(attrName);
            if (spec == null) {
                if (!dynamicAttributes) {
                    throw new IllegalArgumentException("Unknown attribute [" + attrName + "] for tag <" + prefix
                            + ":" + name + "> in " + jspPath);
                }
                checkDeferredAttributeSyntax(body.raw(), false, "<jsp:attribute name=\"" + attrName
                        + "\"> of tag <" + prefix + ":" + name + ">", jspPath);
                values.put(attrName, jspAttributeValueExpr(body.raw(), body.trim(), jspPath, attrName, depth, true));
            } else if (spec.fragment()) {
                // JSP 3.1 §JSP.7.5：fragment 属性的 <jsp:attribute> 体不得包含脚本元素（TCK
                // jspAttributeFragmentNonScriptingBodyTest）。
                String fragRaw = body.raw().replaceAll("<%--.*?--%>", "");
                if (fragRaw.contains("<%")) {
                    throw new IllegalArgumentException("<jsp:attribute name=\"" + attrName + "\"> for a fragment "
                            + "attribute must not contain scripting elements in " + jspPath);
                }
                if (body.raw().contains("<jsp:scriptlet") || body.raw().contains("<jsp:expression")
                        || body.raw().contains("<jsp:declaration")) {
                    throw new IllegalArgumentException("<jsp:attribute name=\"" + attrName + "\"> for a fragment "
                            + "attribute must not contain scripting elements in " + jspPath);
                }
                values.put(attrName, fragmentFromContent(body.raw(), body.trim(), jspPath, attrName, depth));
            } else if (spec.deferred() && options.deferredEnabled()) {
                String content = body.trim() ? body.raw().strip() : body.raw();
                values.put(attrName, deferredExpression(content, spec, jspPath, attrName));
            } else {
                checkDeferredAttributeSyntax(body.raw(), spec.deferred(), "<jsp:attribute name=\"" + attrName
                        + "\"> of tag <" + prefix + ":" + name + ">", jspPath);
                values.put(attrName, jspAttributeValueExpr(body.raw(), body.trim(), jspPath, attrName, depth,
                        spec.rtexprvalue() || spec.deferred()));
            }
        }
        for (Map.Entry<String, AttrSpec> e : specs.entrySet()) {
            if (e.getValue().required() && !values.containsKey(e.getKey())) {
                throw new IllegalArgumentException("Required attribute [" + e.getKey() + "] missing for tag <"
                        + prefix + ":" + name + "> in " + jspPath);
            }
        }
        return values;
    }

    /** 非 deferred 属性中的 {@code #{...}}：选项 true → 字面量；false → 翻译错误（el-ignored 不检查）。 */
    private void checkDeferredAttributeSyntax(String raw, boolean deferred, String what, String jspPath) {
        if (elIgnored || deferred || raw == null || !raw.contains("#{") || deferredSyntaxAllowedAsLiteral()) {
            return;
        }
        throw new IllegalArgumentException("Use of deferred syntax '#{' is not allowed in " + what
                + " (not a deferred attribute; deferredSyntaxAllowedAsLiteral=false) in " + jspPath);
    }

    /**
     * `<jsp:attribute>` 普通属性 → 原始 EL 值（纯 EL）或捕获输出字符串（trim 后）。
     * 声明了 {@code rtexprvalue=false} 时按字面量处理（EL 不求值，与普通属性语义一致）。
     */
    private String jspAttributeValueExpr(String raw, boolean trim, String jspPath, String attrName, int depth,
                                         boolean allowExpression) {
        String content = trim ? raw.strip() : raw;
        String trimmed = content.trim();
        if (!elIgnored && trimmed.contains("#{") && deferredSyntaxAllowedAsLiteral()
                && !trimmed.contains("${") && !trimmed.contains("<%=")) {
            return "\"" + JspCodegen.escapeJava(trimmed) + "\"";
        }
        if (elIgnored) {
            // el-ignored：<jsp:attribute> 内容按字面量（EL 不求值）
            return "\"" + JspCodegen.escapeJava(trimmed) + "\"";
        }
        if (!allowExpression) {
            return "\"" + JspCodegen.escapeJava(trimmed) + "\"";
        }
        if (isPureEl(trimmed)) {
            return elExpression(trimmed, jspPath);
        }
        if (trimmed.isEmpty()) {
            return "\"\"";
        }
        String code = compileSnippet(content, jspPath, depth);
        return RUNTIME + "TagRuntime.capture(pageContext, new " + RUNTIME + "TagBody() { public void invoke("
                + "jakarta.servlet.jsp.JspWriter out) throws java.lang.Exception {\n" + code + "} })";
    }

    /** 属性/ `<jsp:attribute>` 内容 → JspFragment（延迟到 invoke 时求值）。 */
    private String fragmentFromContent(String raw, boolean trim, String jspPath, String attrName, int depth) {
        String content = trim ? raw.strip() : raw;
        return fragmentFromCode(compileSnippet(content, jspPath, depth), List.of(), List.of());
    }

    private String fragmentFromRawText(String text) {
        return RUNTIME + "JspFragmentImpl.of(pageContext, new " + RUNTIME + "TagBody() { public void invoke("
                + "jakarta.servlet.jsp.JspWriter out) throws java.lang.Exception { out.write(\""
                + JspCodegen.escapeJava(text) + "\"); } })";
    }

    private String fragmentFromCode(String code, List<String> fragNames, List<String> fragVars) {
        return RUNTIME + "JspFragmentImpl.of(pageContext, new " + RUNTIME + "TagBody() { public void invoke("
                + "jakarta.servlet.jsp.JspWriter out) throws java.lang.Exception {\n"
                + fragmentScopedBody(code, fragNames, fragVars) + "} })";
    }

    private String fragmentScopedBody(String code, List<String> fragNames, List<String> fragVars) {
        if (fragNames.isEmpty()) {
            return code;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("pageContext.pushFragments(new String[]{");
        appendQuotedList(sb, fragNames);
        sb.append("}, new jakarta.servlet.jsp.tagext.JspFragment[]{");
        sb.append(String.join(", ", fragVars));
        sb.append("});\ntry {\n").append(code).append("} finally { pageContext.popFragments(); }\n");
        return sb.toString();
    }

    private static void appendQuotedList(StringBuilder sb, List<String> values) {
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append('"').append(JspCodegen.escapeJava(values.get(i))).append('"');
        }
    }

    private String tagBodyExpr(String bodyCode, List<String> fragNames, List<String> fragVars) {
        return "new " + RUNTIME + "TagBody() { public void invoke(jakarta.servlet.jsp.JspWriter out) "
                + "throws java.lang.Exception {\n" + fragmentScopedBody(bodyCode, fragNames, fragVars) + "} }";
    }

    /** 把一段独立的 JSP 源（`<jsp:attribute>` 内容等）编译成当前上下文中的 Java 语句。 */
    private String compileSnippet(String snippet, String jspPath, int depth) {
        if (depth > options.maxTagDepth()) {
            throw new IllegalArgumentException("JSP tag/include nesting too deep (" + depth + " > "
                    + options.maxTagDepth() + ") in " + jspPath);
        }
        StringBuilder target = new StringBuilder();
        String prevSource = this.source;
        codeStack.push(target);
        snippetDepth++;
        try {
            this.source = snippet;
            process(0, jspPath, depth, null, null, new int[1]);
        } finally {
            snippetDepth--;
            codeStack.pop();
            this.source = prevSource;
        }
        return target.toString();
    }

    private static boolean isPureEl(String trimmed) {
        if (trimmed == null || trimmed.length() < 3) {
            return false;
        }
        if (!(trimmed.startsWith("${") || trimmed.startsWith("#{")) || !trimmed.endsWith("}")) {
            return false;
        }
        return JspCodegen.findClosingBrace(trimmed, 2) == trimmed.length() - 1;
    }

    /** 整值恰为单个 {@code <%= expr %>}（无前后混合文本）。 */
    private static boolean isPureScriptExpression(String trimmed) {
        return trimmed != null && trimmed.startsWith("<%=") && trimmed.endsWith("%>")
                && trimmed.indexOf("<%=", 3) < 0;
    }

    /** 纯 EL（`${...}` / `#{...}`）→ 求值原始对象表达式。 */
    private String elExpression(String trimmed, String jspPath) {
        String inner = trimmed.substring(2, trimmed.length() - 1);
        if (inner.length() > options.maxExpressionLength()) {
            throw new IllegalArgumentException("EL expression too long (" + inner.length() + " > "
                    + options.maxExpressionLength() + ") in " + jspPath);
        }
        return EL + "ElEngine.evaluate(\"" + JspCodegen.escapeJava(inner) + "\", pageContext, _OWC_FUNCTIONS)";
    }

    /**
     * 属性值 → Java 表达式（Object/String）——用于<b>非 deferred</b> 属性，以及 deferred 未启用（或非
     * deferred-value/method）的属性。整值为单个 `${...}` / `#{...}` → 原始对象（{@code ElEngine.evaluate}，
     * 即 {@code #{} 在此路径按立即求值）；混合文本 → 字符串拼接；支持 {@code <%= %>}（rtexprvalue=true 时）。
     *
     * <p>deferred 属性（{@code jsp.el.deferred.enabled=true}）不经过本方法：由
     * {@link #deferredExpression} 生成 {@code ElEngine.valueExpression/methodExpression} 延迟表达式
     * （§18.1）；开关关闭时回落为本方法的立即求值。</p>
     */
    private String attributeExpression(String raw, boolean allowExpression, String jspPath, String attrName) {
        if (raw == null) {
            return "null";
        }
        if (!elIgnored && raw.contains("#{") && deferredSyntaxAllowedAsLiteral()
                && !raw.contains("${") && !raw.contains("<%=")) {
            // deferred-syntax-allowed-as-literal=true： #{...} 是普通字符串字面量（不要求 rtexprvalue）
            return "\"" + JspCodegen.escapeJava(raw) + "\"";
        }
        if (elIgnored) {
            return elIgnoredAttributeExpression(raw, allowExpression, jspPath, attrName);
        }
        boolean hasEl = raw.contains("${") || raw.contains("#{");
        boolean hasExpr = raw.contains("<%=");
        if (!hasEl && !hasExpr) {
            return "\"" + JspCodegen.escapeJava(raw) + "\"";
        }
        if (!allowExpression) {
            throw new IllegalArgumentException("Attribute [" + attrName + "] has rtexprvalue=false but value "
                    + "contains an expression in " + jspPath);
        }
        String trimmed = raw.trim();
        if (isPureEl(trimmed) && !(deferredSyntaxAllowedAsLiteral() && trimmed.startsWith("#{"))) {
            // deferred-syntax-allowed-as-literal=true 时，非 deferred 属性里的 `#{...}` 是字面量；
            // 即使内部字符串含 `${` 也不能当 EL 求值。
            return elExpression(trimmed, jspPath);
        }
        // 整值为单个 <%= expr %>：按请求期表达式原样求值（保持对象类型，不做字符串拼接）。
        if (isPureScriptExpression(trimmed)) {
            return "(" + trimmed.substring(3, trimmed.length() - 2) + ")";
        }
        // 整值为单个 <%= expr %>：保留原始对象类型（如 <jsp:setProperty value="<%= pageContext %>"/>；
        // JSP 规范 rtexprvalue 属性得到表达式求值结果对象，而非字符串拼接结果）。
        if (trimmed.startsWith("<%=") && trimmed.endsWith("%>") && trimmed.indexOf("%>") == trimmed.length() - 2) {
            return "(" + trimmed.substring(3, trimmed.length() - 2) + ")";
        }
        // 纯 <%= expr %>：保留表达式的原始类型（例如 <jsp:setProperty value="<%= byte[] %>"> 需传 byte[]，
        // 不能字符串拼接）；只有与文本/EL 混合时才拼接。
        if (trimmed.startsWith("<%=") && trimmed.endsWith("%>")
                && trimmed.indexOf("<%=", 3) < 0 && trimmed.indexOf("%>") == trimmed.length() - 2) {
            return "(" + trimmed.substring(3, trimmed.length() - 2) + ")";
        }
        // 混合文本：拼接
        StringBuilder sb = new StringBuilder("(\"\"");
        int i = 0;
        int n = raw.length();
        while (i < n) {
            int el = raw.indexOf("${", i);
            int hashEl = raw.indexOf("#{", i);
            int ex = raw.indexOf("<%=", i);
            // deferred-syntax-allowed-as-literal=true：混合属性文本中的 `#{...}` 仍是字面量（与模板文本/
            // `<jsp:attribute>` 处理一致），只有 `${...}` / `<%= %>` 才求值。否则 `A ${x} #{y}` 会把
            // `#{y}` 当 EL 立即求值（JSP 3.1：该开关下 `#{` 在非 deferred 属性中按字面量）。
            boolean hashLiteral = deferredSyntaxAllowedAsLiteral() && hashEl >= 0
                    && (el < 0 || hashEl < el) && (ex < 0 || hashEl < ex);
            if (hashLiteral) {
                sb.append(" + \"").append(JspCodegen.escapeJava(raw.substring(i, hashEl + 2))).append('"');
                i = hashEl + 2;
                continue;
            }
            int next = -1;
            boolean isEl = false;
            if (el >= 0 && (ex < 0 || el < ex)) {
                next = el;
                isEl = true;
            } else if (hashEl >= 0 && (ex < 0 || hashEl < ex)) {
                next = hashEl;
                isEl = true;
            } else if (ex >= 0) {
                next = ex;
                isEl = false;
            }
            if (next < 0) {
                sb.append(" + \"").append(JspCodegen.escapeJava(raw.substring(i))).append('"');
                break;
            }
            if (next > i) {
                sb.append(" + \"").append(JspCodegen.escapeJava(raw.substring(i, next))).append('"');
            }
            if (isEl) {
                int end = JspCodegen.findClosingBrace(raw, next + 2);
                if (end < 0) {
                    throw new IllegalArgumentException("Unterminated EL in attribute [" + attrName + "] in " + jspPath);
                }
                String inner = raw.substring(next + 2, end);
                sb.append(" + ").append(EL).append("ElEngine.value(\"")
                        .append(JspCodegen.escapeJava(inner)).append("\", pageContext, _OWC_FUNCTIONS)");
                i = end + 1;
            } else {
                int end = raw.indexOf("%>", next + 3);
                if (end < 0) {
                    throw new IllegalArgumentException("Unterminated <%= %> in attribute [" + attrName + "] in "
                            + jspPath);
                }
                sb.append(" + (").append(raw, next + 3, end).append(')');
                i = end + 2;
            }
        }
        sb.append(')');
        return sb.toString();
    }

    /** el-ignored：EL 语法（${...}/#{...}）按字面量；仅 {@code <%= %>} 仍按表达式（rtexprvalue=true 时）。 */
    private String elIgnoredAttributeExpression(String raw, boolean allowExpression, String jspPath,
                                               String attrName) {
        if (!raw.contains("<%=")) {
            return "\"" + JspCodegen.escapeJava(raw) + "\"";
        }
        if (!allowExpression) {
            throw new IllegalArgumentException("Attribute [" + attrName + "] has rtexprvalue=false but value "
                    + "contains an expression in " + jspPath);
        }
        String trimmed = raw.trim();
        if (isPureScriptExpression(trimmed)) {
            return "(" + trimmed.substring(3, trimmed.length() - 2) + ")";
        }
        String pureTrim = raw.trim();
        if (pureTrim.startsWith("<%=") && pureTrim.endsWith("%>")
                && pureTrim.indexOf("<%=", 3) < 0 && pureTrim.indexOf("%>") == pureTrim.length() - 2) {
            return "(" + pureTrim.substring(3, pureTrim.length() - 2) + ")";
        }
        StringBuilder sb = new StringBuilder("(\"\"");
        int i = 0;
        int n = raw.length();
        while (i < n) {
            int ex = raw.indexOf("<%=", i);
            if (ex < 0) {
                sb.append(" + \"").append(JspCodegen.escapeJava(raw.substring(i))).append('"');
                break;
            }
            if (ex > i) {
                sb.append(" + \"").append(JspCodegen.escapeJava(raw.substring(i, ex))).append('"');
            }
            int end = raw.indexOf("%>", ex + 3);
            if (end < 0) {
                throw new IllegalArgumentException("Unterminated <%= %> in attribute [" + attrName + "] in "
                        + jspPath);
            }
            sb.append(" + (").append(raw, ex + 3, end).append(')');
            i = end + 2;
        }
        sb.append(')');
        return sb.toString();
    }

    // ---------------- 真 deferred（2026-12-25） ----------------

    /**
     * deferred-value / deferred-method 属性 → 生成创建 {@code ValueExpression}/{@code MethodExpression} 的请求期代码。
     * <ul>
     *   <li>{@code deferred-value} + {@code #{...}} → {@code ElEngine.valueExpression(...)}（不立即求值）；</li>
     *   <li>{@code deferred-value} + {@code ${...}} / 字面量 / 混合文本 → 立即求值后包装为常量 ValueExpression（JSP 语义）；</li>
     *   <li>{@code deferred-method} + {@code #{...}} → {@code ElEngine.methodExpression(...)}（按 method-signature 的返回/参数类型）。</li>
     * </ul>
     */
    private String deferredExpression(String raw, AttrSpec spec, String jspPath, String attrName) {
        String trimmed = raw == null ? "" : raw.trim();
        if (spec.deferredMethod()) {
            String[] sig = parseDeferredMethodSignature(spec.deferredMethodSignature(), jspPath, attrName);
            if (trimmed.startsWith("#{") && JspCodegen.findClosingBrace(trimmed, 2) == trimmed.length() - 1) {
                return EL + "ElEngine.methodExpression(\"" + JspCodegen.escapeJava(trimmed)
                        + "\", pageContext, _OWC_FUNCTIONS, " + sig[0] + ", " + sig[1] + ")";
            }
            // ${...}（立即求值）/ <%= %>（请求时表达式）用于 deferred-method → 翻译错误
            //（JSP 3.1 §JSP.7.1.5：值只能是 String literal 或 #{...}；TCK negativeELDeferredMethodValue）。
            // 注意 deferred-value 分支此前已拒绝 <%= %>，deferred-method 曾漏检 → 被当字面量字符串。
            if (trimmed.contains("${") || trimmed.contains("#{") || trimmed.contains("<%=")) {
                throw new IllegalArgumentException("deferred-method attribute [" + attrName
                        + "] requires a #{...} or literal value in " + jspPath);
            }
            // 字面量 method expression（TCK LiteralExprAsMethodExpr / ELDeferredMethodStringLiteral）：
            // 翻译期校验返回类型（void / 不可强转 → 翻译错误），运行期由 Expressly 字面量 MethodExpression 返回强转值。
            validateDeferredMethodLiteral(trimmed, deferredMethodReturnType(spec.deferredMethodSignature(),
                    jspPath, attrName), attrName, jspPath);
            return EL + "ElEngine.methodExpression(\"" + JspCodegen.escapeJava(trimmed)
                    + "\", pageContext, _OWC_FUNCTIONS, " + sig[0] + ", " + sig[1] + ")";
        }
        String expected = spec.deferredValueType() == null || spec.deferredValueType().isBlank()
                ? "java.lang.Object" : spec.deferredValueType().trim();
        if (!isValidTypeName(expected)) {
            throw new IllegalArgumentException("Invalid deferred-value type [" + expected
                    + "] for attribute [" + attrName + "] in " + jspPath);
        }
        if (trimmed.startsWith("#{") && JspCodegen.findClosingBrace(trimmed, 2) == trimmed.length() - 1) {
            return EL + "ElEngine.valueExpression(\"" + JspCodegen.escapeJava(trimmed)
                    + "\", pageContext, _OWC_FUNCTIONS, " + expected + ".class)";
        }
        // 2026-12-28（LegacyApp 8.5.7.2 适配）：JSP 3.1 Table JSP.8-1「Dynamic Attribute or Deferred Expression」——
        // TLD 同时声明 rtexprvalue=true + <deferred-value>（典型：JSTL 1.2 c.tld 的 c:set value / c:forEach items /
        // c:forTokens items）时，${...} / <%= %> / 混合文本是合法的请求期表达式：立即求值并按对象传给 setter
        // （JSTL SetTag.setValue(Object) / ForEachTag.setItems(Object) 等；attributeExpression 保留纯 EL 的对象类型）。
        // 仅 rtexprvalue=false 的 deferred-value 属性才只接受 #{} 或字面量（TCK negativeELDeferredValueValueTest）。
        if (spec.rtexprvalue() && (trimmed.contains("${") || trimmed.contains("#{") || trimmed.contains("<%="))) {
            return attributeExpression(raw, true, jspPath, attrName);
        }
        // JSP 3.1：rtexprvalue=false 的 deferred-value 属性只接受 #{} 或字面量；`${...}` 立即求值表达式 /
        // `<%= %>` / 混合文本是翻译错误（TCK negativeELDeferredValueValueTest）。
        if (trimmed.contains("${") || trimmed.contains("#{") || trimmed.contains("<%=")) {
            throw new IllegalArgumentException("deferred-value attribute [" + attrName
                    + "] requires a #{...} or literal value in " + jspPath);
        }
        return EL + "ElEngine.constantValueExpression(" + attributeExpression(raw, true, jspPath, attrName)
                + ", " + expected + ".class)";
    }

    /** 取 method-signature 的返回类型名（如 {@code java.lang.String} / {@code void} / {@code int}）。 */
    private String deferredMethodReturnType(String sig, String jspPath, String attrName) {
        String s = sig == null ? "" : sig.trim();
        int open = s.indexOf('(');
        int sp = open > 0 ? s.substring(0, open).trim().lastIndexOf(' ') : -1;
        if (open <= 0 || sp <= 0) {
            throw new IllegalArgumentException("deferred-method attribute [" + attrName
                    + "] requires <method-signature> like 'java.lang.String m(java.lang.String)' in " + jspPath);
        }
        return s.substring(0, sp).trim();
    }

    /**
     * 字面量 deferred-method 的翻译期校验：void 返回类型 → 翻译错误；字面量不能按 EL 规则强转到
     * 返回类型 → 翻译错误（TCK eLDeferredMethodStringLiteralErrorTest1/2）。未知类型交运行期。
     */
    private void validateDeferredMethodLiteral(String literal, String retType, String attrName, String jspPath) {
        if ("void".equals(retType) || "java.lang.Void".equals(retType)) {
            throw new IllegalArgumentException("deferred-method literal attribute [" + attrName
                    + "] cannot return void in " + jspPath);
        }
        Class<?> rt = switch (retType) {
            case "java.lang.String" -> String.class;
            case "java.lang.Object" -> Object.class;
            case "boolean", "java.lang.Boolean" -> Boolean.class;
            case "byte", "java.lang.Byte" -> Byte.class;
            case "short", "java.lang.Short" -> Short.class;
            case "int", "java.lang.Integer" -> Integer.class;
            case "long", "java.lang.Long" -> Long.class;
            case "float", "java.lang.Float" -> Float.class;
            case "double", "java.lang.Double" -> Double.class;
            case "char", "java.lang.Character" -> Character.class;
            case "java.math.BigInteger" -> java.math.BigInteger.class;
            case "java.math.BigDecimal" -> java.math.BigDecimal.class;
            default -> null;
        };
        if (rt == null) {
            return;
        }
        try {
            com.openweb.owc.jsp.runtime.TagRuntime.coerce(literal, rt, attrName);
        } catch (Exception e) {
            throw new IllegalArgumentException("deferred-method literal [" + literal + "] for attribute ["
                    + attrName + "] cannot be coerced to " + retType + " in " + jspPath, e);
        }
    }

    /**
     * 解析 TLD {@code <deferred-method><method-signature>} / tag 文件的 method-signature：
     * {@code java.lang.String m(java.lang.String)} → {@code ["java.lang.String.class", "new Class<?>[]{java.lang.String.class}"]}。
     */
    private String[] parseDeferredMethodSignature(String sig, String jspPath, String attrName) {
        String s = sig == null ? "" : sig.trim();
        int open = s.indexOf('(');
        int close = s.lastIndexOf(')');
        if (open <= 0 || close < open) {
            throw new IllegalArgumentException("deferred-method attribute [" + attrName
                    + "] requires <method-signature> like 'java.lang.String m(java.lang.String)' in " + jspPath);
        }
        String head = s.substring(0, open).trim();
        int sp = head.lastIndexOf(' ');
        if (sp <= 0) {
            throw new IllegalArgumentException("deferred-method attribute [" + attrName
                    + "] has invalid method-signature [" + s + "] in " + jspPath);
        }
        String ret = head.substring(0, sp).trim();
        if (!isValidTypeName(ret)) {
            throw new IllegalArgumentException("deferred-method attribute [" + attrName
                    + "] has invalid return type [" + ret + "] in " + jspPath);
        }
        String params = s.substring(open + 1, close).trim();
        String[] paramArr = params.isEmpty() ? new String[0] : params.split(",");
        StringBuilder ps = new StringBuilder("new Class<?>[]{");
        for (int i = 0; i < paramArr.length; i++) {
            String pt = paramArr[i].trim();
            if (!isValidTypeName(pt)) {
                throw new IllegalArgumentException("deferred-method attribute [" + attrName
                        + "] has invalid parameter type [" + pt + "] in " + jspPath);
            }
            if (i > 0) {
                ps.append(", ");
            }
            ps.append(typeClassLiteral(pt));
        }
        ps.append('}');
        return new String[] {typeClassLiteral(ret), ps.toString()};
    }

    private static String typeClassLiteral(String type) {
        return "void".equals(type) ? "void.class" : type + ".class";
    }

    // ---------------- 标准动作 ----------------

    private int handleStandardAction(String name, OpenTag open, String jspPath, int depth) {
        return switch (name) {
            case "include" -> handleInclude(open, jspPath, false, depth);
            case "forward" -> handleInclude(open, jspPath, true, depth);
            case "useBean" -> handleUseBean(open, jspPath, depth);
            case "setProperty" -> handleSetProperty(open, jspPath);
            case "getProperty" -> handleGetProperty(open, jspPath);
            case "invoke" -> handleInvoke(open, jspPath);
            case "doBody" -> handleDoBody(open, jspPath);
            case "element" -> handleElement(open, jspPath, depth);
            case "text" -> handleText(open, jspPath);
            case "scriptlet" -> handleScriptletLike(open, jspPath, "scriptlet");
            case "expression" -> handleScriptletLike(open, jspPath, "expression");
            case "declaration" -> handleScriptletLike(open, jspPath, "declaration");
            // JSP 3.1：标准语法 JSP 也可使用 jsp:directive.page / jsp:directive.include 标准动作。
            case "directive.page" -> handleDirectiveAction("page", open, jspPath, depth);
            case "directive.include" -> handleDirectiveAction("include", open, jspPath, depth);
            case "attribute" -> throw new IllegalArgumentException("<jsp:attribute> is only allowed at the beginning "
                    + "of a custom tag body in " + jspPath);
            case "body" -> {
                // <jsp:root> 下可直接使用 <jsp:body>（JSP 3.1 §JSP.6.2.1）；作为透明容器处理。
                // 仅限 XML 语法文档：标准语法 JSP 中游离的 <jsp:body> 仍是翻译错误（保留既有负向行为）。
                if (!pageIsXml && !currentTagFileXml) {
                    throw new IllegalArgumentException("<jsp:body> is only allowed inside a custom tag body / "
                            + "<jsp:element> in " + jspPath);
                }
                if (open.selfClosing()) {
                    yield open.after();
                }
                yield process(open.after(), jspPath, depth + 1, "jsp", "body", new int[1]);
            }
            case "param" -> throw new IllegalArgumentException("<jsp:param> is only allowed inside "
                    + "<jsp:include>/<jsp:forward> in " + jspPath);
            // Jakarta Pages 3.1 §JSP.7.7：jsp:plugin 及其配套 jsp:params/jsp:fallback（Pages 3.1 仍为规范动作）。
            case "plugin" -> handlePlugin(open, jspPath, depth);
            case "params", "fallback" -> throw new IllegalArgumentException("<jsp:" + name
                    + "> is only allowed inside <jsp:plugin> in " + jspPath);
            default -> throw new IllegalArgumentException("JSP standard action <jsp:" + name
                    + "> is not supported in " + jspPath);
        };
    }

    /**
     * JSP 3.1 JSP:SPEC:291：TLD 属性声明 {@code <rtexprvalue>true</rtexprvalue>} 但<b>未声明 {@code <type>}</b>
     * 时，该属性为动态/表达式属性——容器按原始值（String 字面量或 EL 结果 Object）传给 setter，setter 参数
     * 必须能接收 {@code String}/{@code Object}（即 {@code Object} 或 {@code String} 等超类型），不能是
     * primitive/包装类型（TCK el/jsp#dynamicAttributeSetterMethodTest：setNum(int) → 500）。
     * 仅当 TLD 未声明 type 时检查；显式声明 type 的属性由运行期按声明类型转换。
     */
    private void validateExpressionAttributeSetters(TagInfo info, String jspPath) {
        if (info == null || info.tagClass() == null || info.tagClass().isBlank()) {
            return;
        }
        Class<?> cls;
        try {
            ClassLoader cl = registry != null && registry.classLoader() != null
                    ? registry.classLoader() : Thread.currentThread().getContextClassLoader();
            if (cl == null) {
                cl = getClass().getClassLoader();
            }
            cls = Class.forName(info.tagClass(), false, cl);
        } catch (Throwable notLoadable) {
            return; // 类不可加载时由运行期报告（保持既有行为）
        }
        if (!jakarta.servlet.jsp.tagext.SimpleTag.class.isAssignableFrom(cls)) {
            // JSP:SPEC:291 的 setter 约束针对 SimpleTag 的表达式/动态属性；classic Tag（如 JSTL 3.0 的
            // c:out#setEscapeXml(boolean)，TLD 未写 <type>）不在此校验范围内。
            return;
        }
        for (AttributeInfo ai : info.attributes().values()) {
            if (!ai.rtexprvalue() || ai.typeSpecified() || ai.fragment() || ai.deferred()) {
                continue;
            }
            String setter = "set" + Character.toUpperCase(ai.name().charAt(0)) + ai.name().substring(1);
            java.lang.reflect.Method found = null;
            for (java.lang.reflect.Method m : cls.getMethods()) {
                if (m.getName().equals(setter) && m.getParameterCount() == 1) {
                    found = m;
                    break;
                }
            }
            if (found == null) {
                continue;
            }
            Class<?> param = found.getParameterTypes()[0];
            if (!param.isAssignableFrom(String.class)) {
                throw new IllegalArgumentException("Attribute [" + ai.name() + "] of tag <" + info.name()
                        + "> accepts request-time expressions without a declared TLD <type>, so its setter ["
                        + setter + "(" + param.getSimpleName() + ")] must accept java.lang.Object or "
                        + "java.lang.String in " + jspPath);
            }
        }
    }

    /** {@code <jsp:plugin>} 的合法属性（JSP 3.1 §JSP.7.7；title 在 3.1 已 removed，保留兼容解析）。 */
    private static final Set<String> PLUGIN_ATTRS = Set.of("type", "code", "codebase", "align", "archive",
            "height", "hspace", "jreversion", "name", "vspace", "width", "nspluginurl", "iepluginurl", "title");

    /**
     * 处理 {@code <jsp:plugin>} 标准动作（JSP 3.1 §JSP.7.7）：
     * <ul>
     *   <li>解析并校验 plugin 属性（含 {@code <jsp:attribute>} 形式）；仅 {@code height}/{@code width}
     *       允许 RT/EL 表达式，其它属性出现 {@code <%= %>}/{@code ${}}/{@code #{}} → 翻译期错误
     *       （JSP:SPEC:167.15.1 / TCK jspPluginDynamicAttributesTest）；</li>
     *   <li>{@code type} 只能是 {@code applet}/{@code bean}（缺省 applet）；{@code code}/{@code codebase} 必填；</li>
     *   <li>校验 {@code <jsp:params>}/{@code <jsp:fallback>} 只出现在 plugin 体内（含 {@code <jsp:body>} 包装）；</li>
     *   <li>输出：JSP 规范对 plugin 生成的 HTML 标记是 implementation-dependent；Pages TCK 的
     *       JspPluginValidator 明确禁止响应中出现 {@code <object>}/{@code <embed>} 标记（也禁止把属性值
     *       原样回显），因此本实现解析/校验后不输出 plugin HTML（页面其余模板文本照常输出）。</li>
     * </ul>
     */
    private int handlePlugin(OpenTag open, String jspPath, int depth) {
        Map<String, String> attrs = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : open.attrs().entrySet()) {
            attrs.put(e.getKey(), e.getValue());
        }
        int next = open.after();
        if (!open.selfClosing()) {
            int close = source.indexOf("</jsp:plugin>", open.after());
            if (close < 0) {
                throw new IllegalArgumentException("Missing </jsp:plugin> in " + jspPath);
            }
            String body = source.substring(open.after(), close);
            // <jsp:attribute name="...">value</jsp:attribute>（JSP:SPEC:167.20）
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("<jsp:attribute\\s+name\\s*=\\s*([\"'])(.*?)\\1\\s*>(.*?)</jsp:attribute>",
                            java.util.regex.Pattern.DOTALL)
                    .matcher(body);
            while (m.find()) {
                String an = m.group(2).trim();
                String av = m.group(3).trim();
                if (!PLUGIN_ATTRS.contains(an)) {
                    throw new IllegalArgumentException("Unknown <jsp:plugin> attribute [" + an + "] in " + jspPath);
                }
                attrs.put(an, av);
            }
            // 体内只允许 jsp:params / jsp:fallback / jsp:body / jsp:attribute（以及 jsp:param 于 params 中）。
            String stripped = body.replaceAll("(?s)<jsp:attribute\\s+name\\s*=\\s*([\"']).*?\\1\\s*>.*?</jsp:attribute>", "");
            validatePluginBody(stripped, jspPath);
            next = close + "</jsp:plugin>".length();
        }
        for (String an : attrs.keySet()) {
            if (!PLUGIN_ATTRS.contains(an)) {
                throw new IllegalArgumentException("Unknown <jsp:plugin> attribute [" + an + "] in " + jspPath);
            }
        }
        for (Map.Entry<String, String> e : attrs.entrySet()) {
            boolean allowsExpression = "height".equals(e.getKey()) || "width".equals(e.getKey());
            String raw = e.getValue() == null ? "" : e.getValue();
            if (!allowsExpression && (raw.contains("<%") || raw.contains("${") || raw.contains("#{"))) {
                throw new IllegalArgumentException("<jsp:plugin> attribute [" + e.getKey()
                        + "] does not accept request-time or EL expressions in " + jspPath);
            }
        }
        String type = attrs.get("type");
        if (type != null && !type.isBlank()) {
            String t = type.trim();
            if (!"applet".equals(t) && !"bean".equals(t)) {
                throw new IllegalArgumentException("Invalid <jsp:plugin> type [" + t
                        + "]: expected 'applet' or 'bean' in " + jspPath);
            }
        }
        String code = attrs.get("code");
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("<jsp:plugin> requires the 'code' attribute in " + jspPath);
        }
        String codebase = attrs.get("codebase");
        if (codebase == null || codebase.isBlank()) {
            throw new IllegalArgumentException("<jsp:plugin> requires the 'codebase' attribute in " + jspPath);
        }
        return next;
    }

    /**
     * 校验 plugin 体内标准/自定义动作上下文：仅允许 jsp:params / jsp:fallback / jsp:body；jsp:param 只能出现在
     * jsp:params 内（JSP 3.1 §JSP.7.1.2 / TCK jspParamUsageContextTest3：jsp:param 直接嵌套在 jsp:plugin 下 → 错误）。
     */
    private void validatePluginBody(String body, String jspPath) {
        java.util.List<int[]> paramsRanges = new java.util.ArrayList<>();
        int p = 0;
        while (true) {
            int o = body.indexOf("<jsp:params", p);
            if (o < 0) {
                break;
            }
            int gt = body.indexOf('>', o);
            if (gt < 0) {
                break;
            }
            String openTag = body.substring(o, gt);
            int end;
            if (openTag.endsWith("/")) {
                end = gt;
            } else {
                int close = body.indexOf("</jsp:params>", gt);
                end = close < 0 ? body.length() : close + "</jsp:params>".length();
            }
            paramsRanges.add(new int[] {o, end});
            p = gt + 1;
        }
        int i = 0;
        while (true) {
            int open = body.indexOf("<jsp:", i);
            if (open < 0) {
                break;
            }
            int nameEnd = open + 5;
            while (nameEnd < body.length()
                    && (Character.isLetterOrDigit(body.charAt(nameEnd)) || body.charAt(nameEnd) == '.')) {
                nameEnd++;
            }
            String n = body.substring(open + 5, nameEnd);
            if (!Set.of("params", "fallback", "body", "param").contains(n)) {
                throw new IllegalArgumentException("<jsp:plugin> body does not allow <jsp:" + n + "> in "
                        + jspPath);
            }
            if ("param".equals(n)) {
                boolean insideParams = false;
                for (int[] r : paramsRanges) {
                    if (open > r[0] && open < r[1]) {
                        insideParams = true;
                        break;
                    }
                }
                if (!insideParams) {
                    throw new IllegalArgumentException("<jsp:param> is only allowed inside <jsp:params> "
                            + "(inside <jsp:plugin>) in " + jspPath);
                }
            }
            i = nameEnd;
        }
    }

    /** 把 {@code <jsp:directive.page|include .../>} 标准动作转为等价指令处理。 */
    private int handleDirectiveAction(String directive, OpenTag open, String jspPath, int depth) {
        StringBuilder args = new StringBuilder(directive);
        for (Map.Entry<String, String> e : open.attrs().entrySet()) {
            args.append(' ').append(e.getKey()).append("=\"")
                    .append(e.getValue().replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        handleDirective(args.toString(), jspPath, depth);
        int end = open.after();
        if (!open.selfClosing()) {
            String close = "</jsp:directive." + directive + ">";
            int idx = source.indexOf(close, end);
            if (idx < 0) {
                throw new IllegalArgumentException("Unterminated <jsp:directive." + directive + "> in " + jspPath);
            }
            end = idx + close.length();
        }
        return end;
    }

    /**
     * {@code <jsp:include page="...">[<jsp:param .../>]</jsp:include>} / {@code <jsp:forward page="...">...}.
     * {@code jsp:param} 以查询串附加到 page（OWC 的 RequestDispatcher 会把 wrapper 解包，故不采用 request 包装）。
     *
     * <p>2026-12-26：支持 {@code page} 属性用 {@code <jsp:attribute name="page">...</jsp:attribute>} 提供
     * （动态 / 捕获输出 / trim；规范中 page 为必填请求时属性）。</p>
     */
    private int handleInclude(OpenTag open, String jspPath, boolean forward, int depth) {
        String action = forward ? "forward" : "include";
        String page = open.attrs().get("page");
        String includeFlushRaw = open.attrs().get("flush");
        // JSP 规范：<jsp:include> 的 flush 属性默认 false（pageContext.include(String) 默认 true 是 API 语义）。
        boolean includeFlush = !forward && includeFlushRaw != null && "true".equalsIgnoreCase(includeFlushRaw.trim());
        String pageAttributeExpr = null;
        List<String[]> params = new ArrayList<>();
        int next = open.after();
        if (!open.selfClosing()) {
            int n = source.length();
            int i = next;
            boolean done = false;
            while (!done) {
                while (i < n && Character.isWhitespace(source.charAt(i))) {
                    i++;
                }
                if (isJspActionStart(i, "attribute")) {
                    OpenTag a = parseOpenTag(i + "<jsp:attribute".length());
                    String an = a.attrs().get("name");
                    if (an == null || !"page".equals(an.trim())) {
                        throw new IllegalArgumentException("<jsp:" + action + "> only accepts "
                                + "<jsp:attribute name=\"page\"> (unexpected name [" + an + "]) in " + jspPath);
                    }
                    if (page != null || pageAttributeExpr != null) {
                        throw new IllegalArgumentException("<jsp:" + action + "> page is specified more than "
                                + "once in " + jspPath);
                    }
                    String raw;
                    if (a.selfClosing()) {
                        raw = "";
                        i = a.after();
                    } else {
                        int bodyStart = a.after();
                        codeStack.push(new StringBuilder());
                        int[] closeStart = new int[1];
                        int end;
                        try {
                            end = process(bodyStart, jspPath, depth + 1, "jsp", "attribute", closeStart);
                        } finally {
                            codeStack.pop();
                        }
                        raw = source.substring(bodyStart, closeStart[0]);
                        i = end;
                    }
                    String trimAttr = a.attrs().get("trim");
                    boolean trim = trimAttr == null || !"false".equalsIgnoreCase(trimAttr.trim());
                    pageAttributeExpr = "String.valueOf(" + jspAttributeValueExpr(raw, trim, jspPath,
                            "page", depth, true) + ")";
                    continue;
                }
                if (source.startsWith("<jsp:param", i)) {
                    int nameEnd = i + "<jsp:param".length();
                    OpenTag p = parseOpenTag(nameEnd);
                    String pn = p.attrs().get("name");
                    String pv = p.attrs().get("value");
                    i = p.after();
                    if (!p.selfClosing()) {
                        int close = source.indexOf("</jsp:param>", i);
                        if (close < 0) {
                            throw new IllegalArgumentException("Unterminated <jsp:param> in " + jspPath);
                        }
                        if (pn == null || pv == null) {
                            // <jsp:param> 的 name/value 可用 <jsp:attribute> 指定（值可 trim；此处取文本）。
                            int pos = i;
                            while (pos < close) {
                                int at = source.indexOf("<jsp:attribute", pos);
                                if (at < 0 || at >= close) {
                                    break;
                                }
                                OpenTag a = parseOpenTag(at + "<jsp:attribute".length());
                                String an = a.attrs().get("name");
                                if (a.selfClosing()) {
                                    pos = a.after();
                                    if ("name".equals(an)) {
                                        pn = "";
                                    } else if ("value".equals(an)) {
                                        pv = "";
                                    }
                                    continue;
                                }
                                int ae = source.indexOf("</jsp:attribute>", a.after());
                                if (ae < 0 || ae > close) {
                                    throw new IllegalArgumentException("Unterminated <jsp:attribute> in <jsp:param> in "
                                            + jspPath);
                                }
                                String rawVal = source.substring(a.after(), ae);
                                String trimAttr = a.attrs().get("trim");
                                boolean trim = trimAttr == null || !"false".equalsIgnoreCase(trimAttr.trim());
                                if ("name".equals(an)) {
                                    pn = trim ? rawVal.trim() : rawVal;
                                } else if ("value".equals(an)) {
                                    pv = trim ? rawVal.trim() : rawVal;
                                }
                                pos = ae + "</jsp:attribute>".length();
                            }
                        }
                        i = close + "</jsp:param>".length();
                    }
                    if (pn == null) {
                        throw new IllegalArgumentException("<jsp:param> requires name in " + jspPath);
                    }
                    // JSP:SPEC:166.7 / 166.1：name 与 value 均必填；name 只能是静态值（不得为 EL 或
                    // 请求时表达式——TCK JspParamNameElValuesTest / JspParamNameRtValuesTest）。
                    if (pn.contains("${") || pn.contains("#{") || pn.contains("<%")) {
                        throw new IllegalArgumentException("<jsp:param> name must be a static value "
                                + "(EL/request-time expressions are not allowed) in " + jspPath);
                    }
                    if (pv == null) {
                        throw new IllegalArgumentException("<jsp:param> requires value in " + jspPath);
                    }
                    params.add(new String[] {pn, pv == null ? "" : pv});
                    continue;
                }
                if (source.startsWith("</", i)) {
                    int gt = source.indexOf('>', i);
                    if (gt < 0) {
                        throw new IllegalArgumentException("Unterminated </jsp:" + action + "> in " + jspPath);
                    }
                    String tag = source.substring(i, gt + 1).replaceAll("\\s+", "");
                    String closing = "</jsp:" + action + ">";
                    if (tag.equals(closing)) {
                        next = gt + 1;
                        done = true;
                        continue;
                    }
                    throw new IllegalArgumentException("Unexpected tag " + tag + " in <jsp:" + action
                            + "> body in " + jspPath);
                }
                throw new IllegalArgumentException("Only <jsp:param> is allowed in <jsp:" + action
                        + "> body in " + jspPath);
            }
        }
        if (page == null && pageAttributeExpr == null) {
            throw new IllegalArgumentException("<jsp:" + action
                    + "> requires page attribute (or <jsp:attribute name=\"page\">) in " + jspPath);
        }
        String var = "_owcPath" + (++seq);
        String pageExpr = page != null ? attrAsStringExpr(page, jspPath, "page") : pageAttributeExpr;
        current().append("String ").append(var).append(" = ").append(pageExpr)
                .append(";\n");
        for (String[] p : params) {
            String encodedName = java.net.URLEncoder.encode(p[0], StandardCharsets.UTF_8);
            String valueExpr = attributeExpression(p[1], true, jspPath, "jsp:param value");
            current().append(var).append(" = ").append(var).append(" + (").append(var)
                    .append(".indexOf('?') >= 0 ? \"&\" : \"?\") + \"").append(encodedName).append("=\" + ")
                    .append("java.net.URLEncoder.encode(String.valueOf(").append(valueExpr)
                    .append("), java.nio.charset.StandardCharsets.UTF_8);\n");
        }
        if (forward) {
            if (currentTagFileMeta != null || tagBodyLambdaDepth > 0) {
                // tag 文件 / 标签体 lambda 内的 jsp:forward：forward 返回后必须抛出 SkipPageException
                // 终止当前单元并向上传播（doTag 只声明 JspException/IOException → ServletException 包装）。
                current().append("try { pageContext.forward(").append(var)
                        .append("); } catch (jakarta.servlet.ServletException _owcFwd) { throw new "
                                + "jakarta.servlet.jsp.JspException(_owcFwd.getMessage(), _owcFwd); }\n")
                        .append("if (true) { throw new jakarta.servlet.jsp.SkipPageException(); }\n");
            } else {
                // 用 if (true) 包住 return：既终止页面剩余处理，又避免 javac "unreachable statement"
                current().append("pageContext.forward(").append(var).append(");\nif (true) "
                        + "{ try { out.flush(); } catch (java.io.IOException _owcFlush) { } return; }\n");
            }
        } else {
            current().append("pageContext.include(").append(var).append(", ")
                    .append(includeFlush).append(");\n");
        }
        return next;
    }

    /** page 属性和 jsp:param value：字符串化表达式。 */
    private String attrAsStringExpr(String raw, String jspPath, String attrName) {
        String trimmed = raw.trim();
        if (!trimmed.contains("${") && !trimmed.contains("#{") && !trimmed.contains("<%=")) {
            return "\"" + JspCodegen.escapeJava(raw) + "\"";
        }
        if (isPureEl(trimmed)) {
            String inner = trimmed.substring(2, trimmed.length() - 1);
            return EL + "ElEngine.value(\"" + JspCodegen.escapeJava(inner) + "\", pageContext, _OWC_FUNCTIONS)";
        }
        // 混合：复用 attributeExpression 的字符串拼接
        String expr = attributeExpression(raw, true, jspPath, attrName);
        return "String.valueOf(" + expr + ")";
    }

    /** 消费一个成对的关闭标签（`</prefix:name>`），返回其后的下标。 */
    private int consumeClosing(String prefix, String localName, int from, String jspPath) {
        int n = source.length();
        int i = from;
        while (i < n && Character.isWhitespace(source.charAt(i))) {
            i++;
        }
        if (!source.startsWith("</", i)) {
            throw new IllegalArgumentException("Expected </" + prefix + ":" + localName + "> in " + jspPath);
        }
        int gt = source.indexOf('>', i);
        if (gt < 0) {
            throw new IllegalArgumentException("Unterminated </" + prefix + ":" + localName + "> in " + jspPath);
        }
        String closing = source.substring(i + 2, gt).trim();
        if (!closing.equals(prefix + ":" + localName)) {
            throw new IllegalArgumentException("Expected </" + prefix + ":" + localName + "> but found </"
                    + closing + "> in " + jspPath);
        }
        return gt + 1;
    }

    /** var / varReader 属性：缺省 → {@code null}；字面量 → 字符串；EL → 字符串表达式。 */
    private String attrNameExpr(String raw, String jspPath, String attrName) {
        if (raw == null || raw.isBlank()) {
            return "null";
        }
        String t = raw.trim();
        if (!t.contains("${") && !t.contains("#{") && !t.contains("<%=")) {
            return "\"" + JspCodegen.escapeJava(t) + "\"";
        }
        return attrAsStringExpr(raw, jspPath, attrName);
    }

    private String scopeExpr(Map<String, String> attrs, String jspPath) {
        String raw = attrs.get("scope");
        if (raw == null || raw.isBlank()) {
            return "jakarta.servlet.jsp.PageContext.PAGE_SCOPE";
        }
        return RUNTIME + "TagRuntime.scope(" + attrAsStringExpr(raw, jspPath, "scope") + ")";
    }

    private String booleanAttrExpr(String raw, String jspPath, String attrName) {
        String t = raw.trim();
        if (t.equalsIgnoreCase("true")) {
            return "true";
        }
        if (t.equalsIgnoreCase("false")) {
            return "false";
        }
        return "java.lang.Boolean.parseBoolean(String.valueOf("
                + attributeExpression(raw, true, jspPath, attrName) + "))";
    }

    /** output 属性：显式给值则求值；否则 Tomcat 语义——有 var/varReader 时默认 false，否则 true。 */
    private String outputExpr(Map<String, String> attrs, String jspPath, String varRaw, String varReaderRaw) {
        String raw = attrs.get("output");
        if (raw != null) {
            return booleanAttrExpr(raw, jspPath, "output");
        }
        return (varRaw == null || varRaw.isBlank()) && (varReaderRaw == null || varReaderRaw.isBlank())
                ? "true" : "false";
    }

    // ---------------- jsp:useBean / setProperty / getProperty ----------------

    /** {@code <jsp:useBean id="..." [class="..."] [type="..."] [scope="page|request|session|application"]>body</jsp:useBean>}. */
    private int handleUseBean(OpenTag open, String jspPath, int depth) {
        String id = open.attrs().get("id");
        String cls = open.attrs().get("class");
        String type = open.attrs().get("type");
        String beanName = open.attrs().get("beanName");
        String scope = open.attrs().getOrDefault("scope", "page");
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("<jsp:useBean> requires id in " + jspPath);
        }
        if (cls == null && type == null && (beanName == null || beanName.isBlank())) {
            throw new IllegalArgumentException("<jsp:useBean id=\"" + id + "\"> requires class, beanName or "
                    + "type in " + jspPath);
        }
        String varType = type != null && !type.isBlank() ? type.trim()
                : cls != null && !cls.isBlank() ? cls.trim() : "java.lang.Object";
        if ("session".equals(scope.trim()) && !sessionEnabled) {
            throw new IllegalArgumentException("<jsp:useBean scope=\"session\"> is not allowed when the page "
                    + "declares session=\"false\" in " + jspPath);
        }
        String scopeConst = switch (scope.trim()) {
            case "page" -> "jakarta.servlet.jsp.PageContext.PAGE_SCOPE";
            case "request" -> "jakarta.servlet.jsp.PageContext.REQUEST_SCOPE";
            case "session" -> "jakarta.servlet.jsp.PageContext.SESSION_SCOPE";
            case "application" -> "jakarta.servlet.jsp.PageContext.APPLICATION_SCOPE";
            default -> throw new IllegalArgumentException("Invalid <jsp:useBean> scope [" + scope + "] in " + jspPath);
        };
        // body：仅在 bean 被新建（class 指定且作用域内不存在）时执行（JSP 规范）；首尾空白裁掉避免输出无意义换行
        String bodyCode = "";
        int next = open.after();
        if (!open.selfClosing()) {
            int[] closeStart = new int[1];
            codeStack.push(new StringBuilder());
            try {
                next = process(open.after(), jspPath, depth + 1, "jsp", "useBean", closeStart);
            } finally {
                codeStack.pop();
            }
            String rawBody = source.substring(open.after(), closeStart[0]);
            String trimmedBody = rawBody.strip();
            if (!trimmedBody.isEmpty()) {
                bodyCode = compileSnippet(trimmedBody, jspPath, depth + 1);
            }
        }
        StringBuilder sb = current();
        Set<String> declared = declaredUseBeans.computeIfAbsent(sb, k -> new LinkedHashSet<>());
        if (!declared.add(id)) {
            throw new IllegalArgumentException("Duplicate <jsp:useBean id=\"" + id + "\"> in " + jspPath);
        }
        sb.append(varType).append(' ').append(id).append(" = (").append(varType)
                .append(") pageContext.getAttribute(\"").append(JspCodegen.escapeJava(id)).append("\", ")
                .append(scopeConst).append(");\n");
        if (cls != null && !cls.isBlank()) {
            sb.append("if (").append(id).append(" == null) { ").append(id).append(" = new ").append(cls.trim())
                    .append("(); pageContext.setAttribute(\"").append(JspCodegen.escapeJava(id)).append("\", ")
                    .append(id).append(", ").append(scopeConst).append(");\n");
            sb.append(bodyCode);
            sb.append("}\n");
        } else if (beanName != null && !beanName.isBlank()) {
            // beanName 是请求期表达式（可为类名、<%= expr %> 或 *.ser 序列化资源名）——用 Beans.instantiate 解析。
            String bnExpr = attributeExpression(beanName, true, jspPath, "jsp:useBean beanName");
            sb.append("if (").append(id).append(" == null) { ").append(id).append(" = (").append(varType)
                    .append(") ").append(RUNTIME).append("BeanRuntime.instantiateBean(pageContext, ")
                    .append(bnExpr).append("); pageContext.setAttribute(\"")
                    .append(JspCodegen.escapeJava(id)).append("\", ").append(id).append(", ")
                    .append(scopeConst).append(");\n");
            sb.append(bodyCode);
            sb.append("}\n");
        } else {
            // 仅 type（无 class / beanName）：作用域内不存在时按规范抛 InstantiationException。
            sb.append("if (").append(id).append(" == null) { throw new java.lang.InstantiationException(")
                    .append("\"Cannot instantiate bean [").append(JspCodegen.escapeJava(id))
                    .append("]: class and beanName not specified\"); }\n");
        }
        return next;
    }

    /** {@code <jsp:setProperty name="bean" property="x|*" [param="p"] [value="..."]/>}. */
    private int handleSetProperty(OpenTag open, String jspPath) {
        Map<String, String> attrs = open.attrs();
        String bean = attrs.get("name");
        String property = attrs.get("property");
        String param = attrs.get("param");
        String value = attrs.get("value");
        if (bean == null || bean.isBlank()) {
            throw new IllegalArgumentException("<jsp:setProperty> requires name in " + jspPath);
        }
        if (property == null || property.isBlank()) {
            throw new IllegalArgumentException("<jsp:setProperty> requires property in " + jspPath);
        }
        int next = open.selfClosing() ? open.after()
                : consumeClosing("jsp", "setProperty", open.after(), jspPath);
        String b = "\"" + JspCodegen.escapeJava(bean.trim()) + "\"";
        String p = "\"" + JspCodegen.escapeJava(property.trim()) + "\"";
        if ("*".equals(property.trim())) {
            if (param != null || value != null) {
                throw new IllegalArgumentException("<jsp:setProperty property=\"*\"> cannot be combined with "
                        + "param/value in " + jspPath);
            }
            current().append(RUNTIME).append("BeanRuntime.setPropertyAll(pageContext, ").append(b).append(");\n");
        } else if (value != null) {
            if (param != null) {
                throw new IllegalArgumentException("<jsp:setProperty> cannot specify both param and value in "
                        + jspPath);
            }
            String valExpr = attributeExpression(value, true, jspPath, "jsp:setProperty value");
            current().append(RUNTIME).append("BeanRuntime.setPropertyValue(pageContext, ").append(b)
                    .append(", ").append(p).append(", ").append(valExpr).append(");\n");
        } else {
            // param 省略 → 用属性名作为请求参数名（JSP 规范）
            String paramExpr = param == null || param.isBlank() ? "null"
                    : "\"" + JspCodegen.escapeJava(param.trim()) + "\"";
            current().append(RUNTIME).append("BeanRuntime.setPropertyFromParam(pageContext, ").append(b)
                    .append(", ").append(p).append(", ").append(paramExpr).append(");\n");
        }
        return next;
    }

    /** {@code <jsp:getProperty name="bean" property="x"/>}：输出 getter 值（null → 空串）。 */
    private int handleGetProperty(OpenTag open, String jspPath) {
        Map<String, String> attrs = open.attrs();
        String bean = attrs.get("name");
        String property = attrs.get("property");
        if (bean == null || bean.isBlank()) {
            throw new IllegalArgumentException("<jsp:getProperty> requires name in " + jspPath);
        }
        if (property == null || property.isBlank()) {
            throw new IllegalArgumentException("<jsp:getProperty> requires property in " + jspPath);
        }
        int next = open.selfClosing() ? open.after()
                : consumeClosing("jsp", "getProperty", open.after(), jspPath);
        current().append("out.print(").append(RUNTIME).append("BeanRuntime.getPropertyString(pageContext, \"")
                .append(JspCodegen.escapeJava(bean.trim())).append("\", \"")
                .append(JspCodegen.escapeJava(property.trim())).append("\"));\n");
        return next;
    }

    // ---------------- jsp:invoke / jsp:doBody ----------------

    /**
     * 解析标准动作（jsp:invoke / jsp:doBody）的 {@code <jsp:attribute name="...">} 子元素：
     * 把其文本内容（trim 默认 true）并入属性表，返回动作结束后的下标。普通属性与 jsp:attribute
     * 重复 → 翻译错误；非 jsp:attribute 的 body 内容 → 翻译错误。
     */
    private int parseActionAttrChildren(OpenTag open, Map<String, String> attrs, String action, String jspPath) {
        int i = open.after();
        if (open.selfClosing()) {
            return i;
        }
        int n = source.length();
        while (true) {
            int j = i;
            while (j < n && Character.isWhitespace(source.charAt(j))) {
                j++;
            }
            if (j >= n) {
                throw new IllegalArgumentException("Unterminated <jsp:" + action + "> in " + jspPath);
            }
            if (isJspActionStart(j, "attribute")) {
                OpenTag a = parseOpenTag(j + "<jsp:attribute".length());
                String an = a.attrs().get("name");
                if (an == null || an.isBlank()) {
                    throw new IllegalArgumentException("<jsp:attribute> requires name in " + jspPath);
                }
                an = an.trim();
                String trimAttr = a.attrs().get("trim");
                boolean trim = trimAttr == null || !"false".equalsIgnoreCase(trimAttr.trim());
                String raw;
                if (a.selfClosing()) {
                    raw = "";
                    i = a.after();
                } else {
                    int close = source.indexOf("</jsp:attribute>", a.after());
                    if (close < 0) {
                        throw new IllegalArgumentException("Unterminated <jsp:attribute> in " + jspPath);
                    }
                    raw = source.substring(a.after(), close);
                    i = close + "</jsp:attribute>".length();
                }
                if (attrs.containsKey(an)) {
                    throw new IllegalArgumentException("<jsp:" + action + "> attribute [" + an
                            + "] is specified more than once in " + jspPath);
                }
                attrs.put(an, trim ? raw.strip() : raw);
                continue;
            }
            if (source.startsWith("</", j)) {
                int gt = source.indexOf('>', j);
                if (gt < 0) {
                    throw new IllegalArgumentException("Unterminated </jsp:" + action + "> in " + jspPath);
                }
                String closing = source.substring(j + 2, gt).trim();
                if (!closing.equals("jsp:" + action)) {
                    throw new IllegalArgumentException("Expected </jsp:" + action + "> but found </" + closing
                            + "> in " + jspPath);
                }
                return gt + 1;
            }
            throw new IllegalArgumentException("Only <jsp:attribute> is allowed inside <jsp:" + action
                    + "> in " + jspPath);
        }
    }

    /** {@code <jsp:invoke fragment="x" [var] [varReader] [scope] [output]/ >}. */
    private int handleInvoke(OpenTag open, String jspPath) {
        // JSP 3.1 §JSP.5.9：<jsp:invoke> 在 tag 文件与经典标签体内有效；在 JSP 页面/JSP 文档的
        // 顶层（非 tag 文件、非标签体）是翻译期错误（TCK jspInvokeUsageContextTest1/2；原先依赖
        // 运行期 "Fragment not available" 抛 500 只是巧合，null fragment 按规范改为空输出后必须翻译期拒绝）。
        if (currentTagFileMeta == null && tagBodyLambdaDepth == 0) {
            throw new IllegalArgumentException("<jsp:invoke> is only allowed inside a tag file or tag body in "
                    + jspPath);
        }
        Map<String, String> attrs = new LinkedHashMap<>(open.attrs());
        int next = parseActionAttrChildren(open, attrs, "invoke", jspPath);
        String fragmentRaw = attrs.get("fragment");
        if (fragmentRaw == null || fragmentRaw.isBlank()) {
            throw new IllegalArgumentException("<jsp:invoke> requires fragment in " + jspPath);
        }
        String varRaw = attrs.get("var");
        String varReaderRaw = attrs.get("varReader");
        if (varRaw != null && !varRaw.isBlank() && varReaderRaw != null && !varReaderRaw.isBlank()) {
            throw new IllegalArgumentException("<jsp:invoke> cannot specify both var and varReader in " + jspPath);
        }
        if (attrs.containsKey("scope") && (varRaw == null || varRaw.isBlank())
                && (varReaderRaw == null || varReaderRaw.isBlank())) {
            throw new IllegalArgumentException("<jsp:invoke scope> requires var or varReader in " + jspPath);
        }
        String fragExpr = attrAsStringExpr(fragmentRaw, jspPath, "fragment");
        String varExpr = attrNameExpr(varRaw, jspPath, "var");
        String varReaderExpr = attrNameExpr(varReaderRaw, jspPath, "varReader");
        String scope = scopeExpr(attrs, jspPath);
        String output = outputExpr(attrs, jspPath, varRaw, varReaderRaw);
        if (currentTagFileMeta != null) {
            current().append(RUNTIME).append("TagRuntime.invokeFragment(pageContext, _fragments.get(")
                    .append(fragExpr).append("), ").append(fragExpr).append(", ").append(varExpr)
                    .append(", ").append(varReaderExpr).append(", ").append(scope).append(", ").append(output)
                    .append(");\n");
        } else {
            current().append(RUNTIME).append("TagRuntime.invokeNamed(pageContext, ").append(fragExpr)
                    .append(", ").append(varExpr).append(", ").append(varReaderExpr).append(", ").append(scope)
                    .append(", ").append(output).append(");\n");
        }
        return next;
    }

    /** {@code <jsp:doBody [var] [varReader] [scope] [output]/>}（仅 tag 文件内）。 */
    private int handleDoBody(OpenTag open, String jspPath) {
        if (currentTagFileMeta == null) {
            throw new IllegalArgumentException("<jsp:doBody> is only allowed inside a tag file in " + jspPath);
        }
        Map<String, String> attrs = new LinkedHashMap<>(open.attrs());
        int next = parseActionAttrChildren(open, attrs, "doBody", jspPath);
        String varRaw = attrs.get("var");
        String varReaderRaw = attrs.get("varReader");
        if (varRaw != null && !varRaw.isBlank() && varReaderRaw != null && !varReaderRaw.isBlank()) {
            throw new IllegalArgumentException("<jsp:doBody> cannot specify both var and varReader in " + jspPath);
        }
        if (attrs.containsKey("scope") && (varRaw == null || varRaw.isBlank())
                && (varReaderRaw == null || varReaderRaw.isBlank())) {
            throw new IllegalArgumentException("<jsp:doBody scope> requires var or varReader in " + jspPath);
        }
        String varExpr = attrNameExpr(varRaw, jspPath, "var");
        String varReaderExpr = attrNameExpr(varReaderRaw, jspPath, "varReader");
        String scope = scopeExpr(attrs, jspPath);
        String output = outputExpr(attrs, jspPath, varRaw, varReaderRaw);
        current().append(RUNTIME).append("TagRuntime.invokeBody(pageContext, _owcBody, ").append(varExpr)
                .append(", ").append(varReaderExpr).append(", ").append(scope).append(", ").append(output)
                .append(");\n");
        return next;
    }

    // ---------------- jsp:element / jsp:text / scriptlet 动作 ----------------

    /** {@code <jsp:element name="...">[<jsp:attribute name="a">v</jsp:attribute>]body</jsp:element>}。 */
    private int handleElement(OpenTag open, String jspPath, int depth) {
        String nameRaw = open.attrs().get("name");
        if (nameRaw == null) {
            throw new IllegalArgumentException("<jsp:element> requires name in " + jspPath);
        }
        for (String k : open.attrs().keySet()) {
            if (!k.equals("name")) {
                throw new IllegalArgumentException("<jsp:element> only accepts the name attribute (use "
                        + "<jsp:attribute name=\"...\"> for element attributes); unexpected [" + k + "] in " + jspPath);
            }
        }
        TagBodyParts parts = parseTagBody("jsp", "element", open, jspPath, depth);
        String nameVar = "_owcEl" + (++seq);
        StringBuilder sb = current();
        sb.append("String ").append(nameVar).append(" = ")
                .append(attrAsStringExpr(nameRaw, jspPath, "name")).append(";\n");
        sb.append("out.write(\"<\"); out.write(").append(nameVar).append(");\n");
        for (Map.Entry<String, JspAttrBody> e : parts.attributes.entrySet()) {
            String an = e.getKey();
            String av = jspAttributeValueExpr(e.getValue().raw(), e.getValue().trim(), jspPath,
                    "jsp:attribute " + an, depth, true);
            sb.append("out.write(\" ").append(JspCodegen.escapeJava(an)).append("=\\\"\");\n");
            sb.append("out.write(").append(RUNTIME).append("TagRuntime.escapeXmlAttr(").append(RUNTIME)
                    .append("TagRuntime.stringValue(").append(av).append(")));\n");
            sb.append("out.write(\"\\\"\");\n");
        }
        sb.append("out.write(\">\");\n");
        sb.append(parts.bodyCode);
        sb.append("out.write(\"</\"); out.write(").append(nameVar).append("); out.write(\">\");\n");
        return parts.end;
    }

    /** {@code <jsp:text>模板文本（EL 求值；不含脚本/动作）</jsp:text>}。 */
    private int handleText(OpenTag open, String jspPath) {
        if (!open.attrs().isEmpty()) {
            throw new IllegalArgumentException("<jsp:text> does not accept attributes in " + jspPath);
        }
        if (open.selfClosing()) {
            return open.after();
        }
        int close = source.indexOf("</jsp:text>", open.after());
        if (close < 0) {
            throw new IllegalArgumentException("Missing </jsp:text> in " + jspPath);
        }
        String raw = source.substring(open.after(), close);
        if (raw.contains("<%")) {
            throw new IllegalArgumentException("<jsp:text> body may only contain template text "
                    + "(scripting elements are not allowed) in " + jspPath);
        }
        // JSP 3.1 §JSP.7.6：jsp:text 体只能包含模板文本，不能包含 JSP 标准动作/自定义动作
        // （TCK jspTextBodyRestrictionsTest：<jsp:element> 等 → 翻译期错误）。
        if (raw.contains("<jsp:")) {
            throw new IllegalArgumentException("<jsp:text> body may only contain template text "
                    + "(custom actions / standard actions are not allowed) in " + jspPath);
        }
        int i = 0;
        int n = raw.length();
        StringBuilder text = new StringBuilder();
        while (i < n) {
            char c = raw.charAt(i);
            if (!elIgnored && c == '#' && i + 1 < n && raw.charAt(i + 1) == '{') {
                if (!deferredSyntaxAllowedAsLiteral()) {
                    throw new IllegalArgumentException("Deferred syntax '#{' is not allowed as a literal in "
                            + "<jsp:text> (deferredSyntaxAllowedAsLiteral=false) in " + jspPath);
                }
                text.append(c);
                i++;
            } else if (!elIgnored && c == '$' && i + 1 < n && raw.charAt(i + 1) == '{') {
                int end = JspCodegen.findClosingBrace(raw, i + 2);
                if (end < 0) {
                    text.append(raw, i, n);
                    break;
                }
                emitLiteral(text.toString());
                text.setLength(0);
                emitEl(raw.substring(i + 2, end), mappingLine(open.after() + i));
                i = end + 1;
            } else {
                text.append(c);
                i++;
            }
        }
        emitLiteral(text.toString());
        return close + "</jsp:text>".length();
    }

    /** {@code <jsp:scriptlet>} / {@code <jsp:expression>} / {@code <jsp:declaration>} → 对应脚本元素。 */
    private int handleScriptletLike(OpenTag open, String jspPath, String kind) {
        if (scriptingInvalid) {
            throw new IllegalArgumentException("<jsp:" + kind + "> is disallowed by jsp-property-group "
                    + "(scripting-invalid) in " + jspPath);
        }
        if (!open.attrs().isEmpty()) {
            throw new IllegalArgumentException("<jsp:" + kind + "> does not accept attributes in " + jspPath);
        }
        String raw;
        int next;
        if (open.selfClosing()) {
            raw = "";
            next = open.after();
        } else {
            String closing = "</jsp:" + kind + ">";
            int close = source.indexOf(closing, open.after());
            if (close < 0) {
                throw new IllegalArgumentException("Missing " + closing + " in " + jspPath);
            }
            raw = unescapeScriptlet(source.substring(open.after(), close));
            next = close + closing.length();
        }
        int firstLine = mappingLine(open.after());
        switch (kind) {
            case "scriptlet" -> current().append(rawCode(raw, firstLine));
            case "expression" -> current().append(expressionStatement(raw, firstLine));
            case "declaration" -> declarations.append(rawCode(raw, firstLine));
            default -> {
                // unreachable
            }
        }
        return next;
    }

    // ---------------- tag 文件（.tag）----------------

    private record TagFileAttr(String name, boolean required, boolean rtexprvalue, boolean fragment,
                               String type, boolean deferredValue, boolean deferredMethod,
                               String deferredValueType, String deferredMethodSignature) {
    }

    private record TagFileMeta(String path, String bodyContent, boolean dynamicAttributes, String dynamicMapName,
                               Map<String, TagFileAttr> attributes, List<VariableDef> variables,
                               Map<String, String> tagAttrs, boolean jsp21) {
    }

    /** TLD {@code <tag-file>} 或 tagdir 发现的 tag 文件标签调用：翻译期生成嵌套 SimpleTag 处理器并内联调用。 */
    private int handleTagFileTag(String prefix, String name, TagInfo info, OpenTag open, String jspPath,
                                 int depth) {
        String tagFilePath = info.tagFile();
        if (registry == null) {
            throw new IllegalArgumentException("Tag <" + prefix + ":" + name + "> uses tag file [" + tagFilePath
                    + "] but no webapp TLD registry is available in " + jspPath);
        }
        String content;
        TagFileMeta meta;
        boolean xmlTagFile;
        try {
            content = registry.readTagFile(tagFilePath);
            xmlTagFile = isXmlTagFile(tagFilePath, content);
            if (xmlTagFile) {
                content = JspXmlConverter.toJspText(content, tagFilePath,
                        uri -> registry != null && registry.resolve(uri) != null);
            }
            TagLibrary tagFileLib = prefixToLib.get(prefix);
            boolean tagFileJsp21 = tagFileLib == null || supportsDeferredSyntax(tagFileLib.tldVersion());
            meta = parseTagFileMeta(content, tagFilePath, tagFileJsp21);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Cannot use tag file [" + tagFilePath + "] for tag <" + prefix
                    + ":" + name + "> in " + jspPath + ": " + e.getMessage(), e);
        }
        TagBodyParts parts = parseTagBody(prefix, name, open, jspPath, depth);
        Map<String, AttrSpec> specs = new LinkedHashMap<>();
        for (TagFileAttr a : meta.attributes().values()) {
            specs.put(a.name(), new AttrSpec(a.required(), a.rtexprvalue(), a.fragment(),
                    a.deferredValue(), a.deferredMethod(), a.deferredValueType(),
                    a.deferredMethodSignature()));
        }
        if (meta.dynamicAttributes()) {
            // JSP 3.1 §JSP.7.1.4：带命名空间前缀的动态属性不进入动态属性 map（TCK dynamicAttributesNoUri）
            open.attrs().keySet().removeIf(k -> k != null && k.indexOf(':') >= 0);
        }
        LinkedHashMap<String, String> values = buildAttributeValues(prefix, name, open, parts, specs,
                meta.dynamicAttributes(), jspPath, depth);
        List<BoundVar> vars = resolveBoundVariables(meta.variables(), open,
                parts, prefix, name, jspPath);
        List<String> tfVarInternal = new ArrayList<>();
        List<String> tfVarCaller = new ArrayList<>();
        List<Integer> tfVarScopes = new ArrayList<>();
        for (int vi = 0; vi < meta.variables().size(); vi++) {
            VariableDef d = meta.variables().get(vi);
            if (vi >= vars.size()) {
                break;
            }
            // name-from-attribute：tag 文件内名称 = alias，调用页 page 属性名 = 属性字面量值（BoundVar.attrName）；
            // name-given：tag 文件内 / 调用页均为 name-given。
            tfVarInternal.add(d.fromAttribute() ? d.alias() : d.nameGiven());
            tfVarCaller.add(vars.get(vi).attrName());
            tfVarScopes.add(vars.get(vi).scope());
        }

        List<String> fragNames = new ArrayList<>();
        List<String> fragVars = new ArrayList<>();
        for (Map.Entry<String, String> e : values.entrySet()) {
            AttrSpec spec = specs.get(e.getKey());
            if (spec != null && spec.fragment()) {
                String var = "_owcFrag" + (++seq);
                current().append("jakarta.servlet.jsp.tagext.JspFragment ").append(var).append(" = ")
                        .append(e.getValue()).append(";\n");
                fragNames.add(e.getKey());
                fragVars.add(var);
                e.setValue(var);
            }
        }

        String bodyExpr = "null";
        if (!open.selfClosing()) {
            switch (meta.bodyContent()) {
                case "empty" -> {
                    if (!parts.rawBody.isBlank()) {
                        throw new IllegalArgumentException("Tag <" + prefix + ":" + name + "> (tag file "
                                + tagFilePath + ") has body-content=empty but a body was provided in " + jspPath);
                    }
                }
                case "tagdependent" -> {
                    if (!parts.rawBody.isEmpty()) {
                        bodyExpr = fragmentFromRawText(restoreTagDependent(parts.rawBody));
                    }
                }
                default -> {
                    // 同经典标签：仅 <jsp:attribute> / 空 <jsp:body> / 纯空白等价于空 body。
                    if ((parts.hasJspBody || !parts.bodyCode.isEmpty()) && !parts.rawBody.isBlank()) {
                        bodyExpr = fragmentFromCode(variableBodyDecls(vars) + parts.bodyCode, fragNames,
                                fragVars);
                    }
                }
            }
        }

        String className = tagFileClassesByPath.get(tagFilePath);
        if (className == null) {
            className = "_OWC_TagFile_" + (++tagFileSeq);
            // 先登记再生成：tag 文件体内再次引用自身时复用同一个生成类（运行期递归，而非翻译期展开）
            tagFileClassesByPath.put(tagFilePath, className);
            tagFileClasses.append(generateTagFileClass(className, meta, content, tagFilePath, jspPath, depth,
                    xmlTagFile));
        }
        StringBuilder sb = current();
        // 变量同步（AT_BEGIN / NESTED / AT_END）由 TagFilePageContext（独立 page scope 包装器）负责：
        // tag 文件内始终看到干净的 page scope，调用页 page 属性（body 内 EL 读取）必须保留。
        sb.append("if (").append(RUNTIME).append("TagRuntime.executeTagFile(pageContext, new ")
                .append(className).append("(), new String[]{");
        appendStringArray(sb, values.keySet());
        sb.append("}, new Object[]{");
        appendExprArray(sb, values.values());
        sb.append("}, ").append(bodyExpr).append(", new String[]{");
        appendStringArray(sb, tfVarInternal);
        sb.append("}, new String[]{");
        appendStringArray(sb, tfVarCaller);
        sb.append("}, new int[]{");
        for (int vi = 0; vi < tfVarScopes.size(); vi++) {
            if (vi > 0) {
                sb.append(", ");
            }
            sb.append(tfVarScopes.get(vi));
        }
        sb.append("})) { ").append(skipPageSnippet()).append("}\n");
        emitVariableAfterDecls(vars);
        return parts.end;
    }

    /** 把 tagdependent body 中的 XML 原文占位 token 还原（非 XML 页面 / 非 tagdependent 时原样返回）。 */
    private String restoreTagDependent(String raw) {
        if (raw == null || tagDependentRaw.isEmpty()) {
            return raw;
        }
        String s = raw;
        for (Map.Entry<String, String> e : tagDependentRaw.entrySet()) {
            if (s.contains(e.getKey())) {
                s = s.replace(e.getKey(), e.getValue());
            }
        }
        return s;
    }

    /**
     * XML 语法页面：把 body-content=tagdependent 的自定义标签 body 替换为占位 token，原文暂存到 {@code raw}；
     * 标签体含 {@code <jsp:attribute>}/{@code <jsp:body>} 时只保护 {@code <jsp:body>} 的内部原文。
     * 其余 XML 内容保持原样，交给 {@link JspXmlConverter}。
     */
    private static String protectXmlTagDependentBodies(String xml, String origin, TaglibRegistry registry,
                                                       Map<String, String> raw) {
        if (registry == null || xml == null || xml.indexOf(':') < 0) {
            return xml;
        }
        Map<String, TagLibrary> prefixLib = new LinkedHashMap<>();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("xmlns:([A-Za-z_][\\w.-]*)\\s*=\\s*[\"']([^\"']*)[\"']").matcher(xml);
        while (m.find()) {
            String prefix = m.group(1);
            String uri = m.group(2).trim();
            if (prefixLib.containsKey(prefix) || uri.isEmpty() || uri.startsWith("urn:jsptagdir:")) {
                continue;
            }
            try {
                TagLibrary lib = registry.resolve(uri);
                if (lib != null) {
                    prefixLib.put(prefix, lib);
                }
            } catch (RuntimeException ignored) {
                // 非 taglib 命名空间 / 解析失败：保持原样
            }
        }
        if (prefixLib.isEmpty()) {
            return xml;
        }
        StringBuilder out = new StringBuilder(xml.length() + 32);
        int i = 0;
        int n = xml.length();
        int seq = 0;
        while (i < n) {
            int lt = xml.indexOf('<', i);
            if (lt < 0) {
                out.append(xml, i, n);
                break;
            }
            if (xml.startsWith("<!--", lt)) {
                int e = xml.indexOf("-->", lt + 4);
                e = e < 0 ? n : e + 3;
                out.append(xml, i, e);
                i = e;
                continue;
            }
            if (xml.startsWith("<![CDATA[", lt)) {
                int e = xml.indexOf("]]>", lt + 9);
                e = e < 0 ? n : e + 3;
                out.append(xml, i, e);
                i = e;
                continue;
            }
            if (xml.startsWith("<?", lt)) {
                int e = xml.indexOf("?>", lt + 2);
                e = e < 0 ? n : e + 2;
                out.append(xml, i, e);
                i = e;
                continue;
            }
            if (lt + 1 >= n || xml.charAt(lt + 1) == '/') {
                int e = findXmlTagEnd(xml, lt + 1);
                e = e < 0 ? n : e + 1;
                out.append(xml, i, e);
                i = e;
                continue;
            }
            int j = lt + 1;
            while (j < n && (Character.isLetterOrDigit(xml.charAt(j)) || xml.charAt(j) == ':'
                    || xml.charAt(j) == '_' || xml.charAt(j) == '-' || xml.charAt(j) == '.')) {
                j++;
            }
            String qname = xml.substring(lt + 1, j);
            int colon = qname.indexOf(':');
            TagInfo info = null;
            if (colon > 0) {
                TagLibrary lib = prefixLib.get(qname.substring(0, colon));
                if (lib != null) {
                    info = lib.tag(qname.substring(colon + 1));
                }
            }
            if (info != null && "tagdependent".equals(info.bodyContent())) {
                int gt = findXmlTagEnd(xml, j);
                if (gt < 0) {
                    out.append(xml, i, n);
                    break;
                }
                boolean selfClosing = gt > lt && xml.charAt(gt - 1) == '/';
                out.append(xml, i, gt + 1);
                if (selfClosing) {
                    i = gt + 1;
                    continue;
                }
                int closeStart = findMatchingXmlClose(xml, gt + 1, qname);
                if (closeStart < 0) {
                    i = gt + 1;
                    continue;
                }
                String inner = xml.substring(gt + 1, closeStart);
                String token = "__OWC_TAGDEP_RAW_" + seq + "__";
                while (xml.contains(token)) {
                    token = "_" + token;
                }
                String body = extractJspBodyContent(inner);
                if (body != null) {
                    // 含 <jsp:body>：属性/包装转换照常，只保护 <jsp:body> 内部原文。
                    int bs = inner.indexOf("<jsp:body");
                    int bo = findXmlTagEnd(inner, bs + 9);
                    int bc = inner.indexOf("</jsp:body>", bo + 1);
                    String before = inner.substring(0, bo + 1);
                    String after = inner.substring(bc);
                    // body 是 inner 中 <jsp:body> 的内部原文
                    String rawBody = inner.substring(bo + 1, bc);
                    raw.put(token, rawBody);
                    out.append(before).append(token).append(after);
                } else {
                    raw.put(token, inner);
                    out.append(token);
                }
                out.append("</").append(qname).append('>');
                i = closeStart + qname.length() + 3;
                seq++;
                continue;
            }
            int gt = findXmlTagEnd(xml, j);
            if (gt < 0) {
                out.append(xml, i, n);
                break;
            }
            out.append(xml, i, gt + 1);
            i = gt + 1;
        }
        return out.toString();
    }

    /** inner 顶层是否包含 {@code <jsp:body>}；有则返回其内部原文，否则 null。 */
    private static String extractJspBodyContent(String inner) {
        int bs = inner.indexOf("<jsp:body");
        if (bs < 0) {
            return null;
        }
        int after = bs + 9;
        if (after < inner.length() && Character.isLetterOrDigit(inner.charAt(after))) {
            return null;
        }
        int bo = findXmlTagEnd(inner, after);
        if (bo < 0 || inner.charAt(bo - 1) == '/') {
            return "";
        }
        int bc = inner.indexOf("</jsp:body>", bo + 1);
        return bc < 0 ? "" : inner.substring(bo + 1, bc);
    }

    private static int findXmlTagEnd(String s, int from) {
        int n = s.length();
        char quote = 0;
        for (int i = from; i < n; i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return i;
            }
        }
        return -1;
    }

    private static boolean isXmlNameBoundary(String s, int at) {
        return at >= s.length() || Character.isWhitespace(s.charAt(at)) || s.charAt(at) == '>'
                || s.charAt(at) == '/';
    }

    private static int findMatchingXmlClose(String xml, int from, String qname) {
        int depth = 1;
        int pos = from;
        String open = "<" + qname;
        String close = "</" + qname;
        while (pos < xml.length()) {
            int no = xml.indexOf(open, pos);
            int nc = xml.indexOf(close, pos);
            if (nc < 0) {
                return -1;
            }
            if (no >= 0 && no < nc && isXmlNameBoundary(xml, no + open.length())) {
                int gt = findXmlTagEnd(xml, no + open.length());
                if (gt < 0) {
                    return -1;
                }
                if (xml.charAt(gt - 1) != '/') {
                    depth++;
                }
                pos = gt + 1;
            } else {
                if (isXmlNameBoundary(xml, nc + close.length())) {
                    depth--;
                    if (depth == 0) {
                        return nc;
                    }
                }
                pos = nc + close.length();
            }
        }
        return -1;
    }

    /** tag 文件是否是 XML 语法（{@code .tagx} 或内容以 {@code <jsp:root>} 开头）。 */
    private static boolean isXmlTagFile(String tagFilePath, String content) {
        if (tagFilePath != null && tagFilePath.toLowerCase(java.util.Locale.ROOT).endsWith(".tagx")) {
            return true;
        }
        String t = content == null ? "" : content.stripLeading();
        return t.startsWith("<jsp:root") || t.startsWith("<?xml") && t.contains("<jsp:root");
    }

    /**
     * 解析 tag 文件指令：{@code <%@ tag body-content=... dynamic-attributes=... %>}、
     * {@code <%@ attribute name=... required=... fragment=... rtexprvalue=... type=... %>}。
     */
    /** tag 文件指令解析状态（跨指令 / 跨 include 聚合，用于重复与互斥校验）。 */
    private static final class TagFileState {
        final String mainPath;
        String bodyContent = "scriptless";
        boolean dynamicAttributes;
        String dynamicMapName = "dynamicAttributes";
        final Map<String, TagFileAttr> attrs = new LinkedHashMap<>();
        final List<VariableDef> variables = new ArrayList<>();
        final Map<String, String> tagAttrs = new LinkedHashMap<>();
        boolean jsp21 = true;

        TagFileState(String mainPath) {
            this.mainPath = mainPath;
        }
    }

    private static final Set<String> TAG_DIRECTIVE_ATTRS = Set.of("body-content", "dynamic-attributes",
            "display-name", "description", "small-icon", "large-icon", "example", "language", "import",
            "isELIgnored", "pageEncoding", "trimDirectiveWhitespaces", "deferredSyntaxAllowedAsLiteral",
            "errorOnELNotFound");

    private static final Set<String> ATTRIBUTE_DIRECTIVE_ATTRS = Set.of("name", "required", "rtexprvalue",
            "type", "fragment", "deferredValue", "deferredMethod", "deferredValueType",
            "deferredMethodSignature", "description");

    private static final Set<String> VARIABLE_DIRECTIVE_ATTRS = Set.of("name-given", "name-from-attribute",
            "alias", "variable-class", "declare", "scope", "description");

    /**
     * 解析 tag 文件指令：{@code <%@ tag body-content=... dynamic-attributes=... %>}、
     * {@code <%@ attribute name=... required=... fragment=... rtexprvalue=... type=... %>}、
     * {@code <%@ variable ... %>}。静态 include 的 {@code .tagf} 也参与同一翻译单元（同一批指令约束）。
     */
    private TagFileMeta parseTagFileMeta(String content, String tagFilePath) {
        return parseTagFileMeta(content, tagFilePath, true);
    }

    private TagFileMeta parseTagFileMeta(String content, String tagFilePath, boolean jsp21) {
        TagFileState st = new TagFileState(tagFilePath);
        st.jsp21 = jsp21;
        scanTagFileDirectives(content, tagFilePath, 0, st);
        for (VariableDef v : st.variables) {
            if (v.fromAttribute()) {
                String an = v.nameFromAttribute();
                TagFileAttr a = st.attrs.get(an);
                if (a == null) {
                    throw new IllegalArgumentException("<%@ variable name-from-attribute=\"" + an
                            + "\" %> refers to an undeclared attribute in tag file [" + tagFilePath + "]");
                }
                if (!a.required()) {
                    throw new IllegalArgumentException("<%@ variable name-from-attribute=\"" + an
                            + "\" %> refers to an attribute that is not required in tag file [" + tagFilePath
                            + "]");
                }
                if (!"java.lang.String".equals(a.type())) {
                    throw new IllegalArgumentException("<%@ variable name-from-attribute=\"" + an
                            + "\" %> refers to an attribute of type [" + a.type()
                            + "]; the type must be java.lang.String in tag file [" + tagFilePath + "]");
                }
                if (a.rtexprvalue()) {
                    throw new IllegalArgumentException("<%@ variable name-from-attribute=\"" + an
                            + "\" %> refers to an attribute with rtexprvalue=true in tag file [" + tagFilePath
                            + "]");
                }
            } else {
                String given = v.nameGiven();
                if (given != null && st.attrs.containsKey(given)) {
                    throw new IllegalArgumentException("<%@ variable name-given=\"" + given
                            + "\" %> conflicts with an attribute of the same name in tag file [" + tagFilePath
                            + "]");
                }
                if (given != null && given.equals(st.dynamicMapName)) {
                    throw new IllegalArgumentException("<%@ variable name-given=\"" + given
                            + "\" %> conflicts with dynamic-attributes name in tag file [" + tagFilePath + "]");
                }
            }
            if (v.alias() != null && st.attrs.containsKey(v.alias())) {
                throw new IllegalArgumentException("<%@ variable alias=\"" + v.alias()
                        + "\" %> conflicts with an attribute of the same name in tag file [" + tagFilePath + "]");
            }
        }
        for (String an : st.attrs.keySet()) {
            if (an.equals(st.dynamicMapName)) {
                throw new IllegalArgumentException("<%@ attribute name=\"" + an
                        + "\" %> conflicts with dynamic-attributes name in tag file [" + tagFilePath + "]");
            }
        }
        return new TagFileMeta(tagFilePath, st.bodyContent, st.dynamicAttributes, st.dynamicMapName, st.attrs,
                st.variables, st.tagAttrs, jsp21);
    }

    /** 扫描 tag 文件（及静态 include 的 .tagf）中的指令并逐个校验。 */
    private void scanTagFileDirectives(String content, String currentPath, int depth, TagFileState st) {
        if (depth > 10) {
            throw new IllegalArgumentException("Tag file include nesting too deep in [" + currentPath + "]");
        }
        int i = 0;
        int n = content.length();
        while (i < n) {
            int open = content.indexOf("<%", i);
            if (open < 0) {
                break;
            }
            if (content.startsWith("<%--", open)) {
                int end = content.indexOf("--%>", open + 4);
                if (end < 0) {
                    throw new IllegalArgumentException("Unterminated JSP comment in tag file [" + currentPath
                            + "]");
                }
                i = end + 4;
                continue;
            }
            int close = content.indexOf("%>", open + 2);
            if (close < 0) {
                throw new IllegalArgumentException("Unterminated JSP tag in tag file [" + currentPath + "]");
            }
            if (open + 2 < content.length() && content.charAt(open + 2) == '@') {
                String directive = content.substring(open + 3, close).trim();
                int split = 0;
                while (split < directive.length() && !Character.isWhitespace(directive.charAt(split))) {
                    split++;
                }
                String dname = directive.substring(0, split);
                Map<String, String> da = JspDirectiveValidator.parseAttributes(split < directive.length()
                        ? directive.substring(split + 1) : "");
                switch (dname) {
                    case "tag" -> applyTagDirective(da, currentPath, st);
                    case "attribute" -> applyAttributeDirective(da, currentPath, st);
                    case "variable" -> applyVariableDirective(da, currentPath, st);
                    case "include" -> {
                        String file = da.get("file");
                        if (file != null && !file.isBlank() && resolver != null && depth < 10) {
                            String nextPath = JspCodegen.resolveIncludePath(currentPath, file);
                            try {
                                String included = resolver.resolve(currentPath, file);
                                scanTagFileDirectives(included, nextPath, depth + 1, st);
                            } catch (IOException e) {
                                throw new IllegalArgumentException("Tag file include failed: " + file + ": "
                                        + e.getMessage(), e);
                            }
                        }
                    }
                    case "page" -> throw new IllegalArgumentException("<%@ page %> directive is not allowed in a "
                            + "tag file [" + currentPath + "]");
                    case "taglib" -> {
                        // 指令本身由代码生成阶段处理
                    }
                    default -> {
                        // JSP 规范未定义的指令：忽略（与 taglib 模式既有行为一致）
                    }
                }
            }
            i = close + 2;
        }
    }

    private void applyTagDirective(Map<String, String> da, String tagFilePath, TagFileState st) {
        for (String k : da.keySet()) {
            if (!TAG_DIRECTIVE_ATTRS.contains(k)) {
                throw new IllegalArgumentException("Unrecognized <%@ tag %> attribute [" + k
                        + "] in tag file [" + tagFilePath + "]");
            }
        }
        for (Map.Entry<String, String> e : da.entrySet()) {
            String k = e.getKey();
            String v = e.getValue() == null ? "" : e.getValue().trim();
            if ("import".equals(k)) {
                String prev = st.tagAttrs.get("import");
                st.tagAttrs.put("import", prev == null || prev.isEmpty() ? v : prev + "," + v);
            } else {
                String prev = st.tagAttrs.get(k);
                if (prev != null && !prev.equals(v)) {
                    throw new IllegalArgumentException("Duplicate <%@ tag %> attribute [" + k
                            + "] with conflicting values ('" + prev + "' vs '" + v + "') in tag file ["
                            + tagFilePath + "]");
                }
                st.tagAttrs.put(k, v);
            }
        }
        String bc = st.tagAttrs.get("body-content");
        if (bc != null && !bc.isBlank()) {
            String v = bc.trim();
            // tag 文件的 <%@ tag body-content %> 只允许 empty / scriptless / tagdependent（JSP 仅适用于 TLD 经典标签）
            if (!v.equals("empty") && !v.equals("scriptless") && !v.equals("tagdependent")) {
                throw new IllegalArgumentException("Invalid body-content [" + v
                        + "] in <%@ tag %> of tag file [" + tagFilePath + "]");
            }
            st.bodyContent = v;
        }
        String dyn = st.tagAttrs.get("dynamic-attributes");
        if (dyn != null && !dyn.isBlank()) {
            String v = dyn.trim();
            if ("true".equalsIgnoreCase(v)) {
                st.dynamicAttributes = true;
                st.dynamicMapName = "dynamicAttributes";
            } else if ("false".equalsIgnoreCase(v)) {
                st.dynamicAttributes = false;
            } else if (isJavaIdentifier(v)) {
                st.dynamicAttributes = true;
                st.dynamicMapName = v;
            } else {
                throw new IllegalArgumentException("Invalid dynamic-attributes [" + v
                        + "] in <%@ tag %> of tag file [" + tagFilePath + "]");
            }
        }
        String language = st.tagAttrs.get("language");
        if (language != null && !language.isBlank() && !"java".equals(language.trim())) {
            throw new IllegalArgumentException("Invalid language [" + language + "] in <%@ tag %> of tag file ["
                    + tagFilePath + "]: only 'java' is supported");
        }
        for (String boolAttr : new String[] {"isELIgnored", "trimDirectiveWhitespaces",
                "deferredSyntaxAllowedAsLiteral", "errorOnELNotFound"}) {
            String raw = st.tagAttrs.get(boolAttr);
            if (raw != null && !raw.isBlank()) {
                String v = raw.trim().toLowerCase(java.util.Locale.ROOT);
                if (!"true".equals(v) && !"false".equals(v)) {
                    throw new IllegalArgumentException("Invalid " + boolAttr + " [" + raw
                            + "] in <%@ tag %> of tag file [" + tagFilePath + "]");
                }
            }
        }
    }

    private void applyAttributeDirective(Map<String, String> da, String tagFilePath, TagFileState st) {
        for (String k : da.keySet()) {
            if (!ATTRIBUTE_DIRECTIVE_ATTRS.contains(k)) {
                throw new IllegalArgumentException("Unrecognized <%@ attribute %> attribute [" + k
                        + "] in tag file [" + tagFilePath + "]");
            }
        }
        String an = da.get("name");
        if (an == null || an.isBlank()) {
            throw new IllegalArgumentException("<%@ attribute %> requires name in tag file [" + tagFilePath + "]");
        }
        an = an.trim();
        if (!isJavaIdentifier(an)) {
            throw new IllegalArgumentException("Invalid attribute name [" + an + "] in tag file [" + tagFilePath
                    + "]");
        }
        if (st.attrs.containsKey(an)) {
            throw new IllegalArgumentException("Duplicate attribute [" + an + "] in tag file [" + tagFilePath
                    + "]");
        }
        for (String boolAttr : new String[] {"required", "rtexprvalue", "fragment", "deferredValue",
                "deferredMethod"}) {
            String raw = da.get(boolAttr);
            if (raw != null && !raw.isBlank()) {
                String v = raw.trim().toLowerCase(java.util.Locale.ROOT);
                if (!"true".equals(v) && !"false".equals(v)) {
                    throw new IllegalArgumentException("Invalid " + boolAttr + " [" + raw
                            + "] in <%@ attribute name=\"" + an + "\" %> of tag file [" + tagFilePath + "]");
                }
            }
        }
        boolean required = "true".equalsIgnoreCase(trimOrEmpty(da.get("required")));
        boolean fragment = "true".equalsIgnoreCase(trimOrEmpty(da.get("fragment")));
        String rt = da.get("rtexprvalue");
        boolean rtexprvalue = rt == null || rt.isBlank() || !"false".equalsIgnoreCase(rt.trim());
        String type = da.get("type");
        boolean typeSpecified = type != null && !type.isBlank();
        type = typeSpecified ? type.trim() : "java.lang.String";
        String dvRaw = da.get("deferredValue");
        String dmRaw = da.get("deferredMethod");
        String dvtRaw = da.get("deferredValueType");
        String dmsRaw = da.get("deferredMethodSignature");
        boolean dvtSpecified = dvtRaw != null && !dvtRaw.isBlank();
        boolean dmsSpecified = dmsRaw != null && !dmsRaw.isBlank();
        if ((dvRaw != null && "false".equalsIgnoreCase(dvRaw.trim())) && dvtSpecified) {
            throw new IllegalArgumentException("<%@ attribute name=\"" + an + "\" deferredValue=\"false\" %> "
                    + "cannot specify deferredValueType in tag file [" + tagFilePath + "]");
        }
        if ((dmRaw != null && "false".equalsIgnoreCase(dmRaw.trim())) && dmsSpecified) {
            throw new IllegalArgumentException("<%@ attribute name=\"" + an + "\" deferredMethod=\"false\" %> "
                    + "cannot specify deferredMethodSignature in tag file [" + tagFilePath + "]");
        }
        boolean dv = (dvRaw != null && "true".equalsIgnoreCase(dvRaw.trim())) || dvtSpecified;
        boolean dm = (dmRaw != null && "true".equalsIgnoreCase(dmRaw.trim())) || dmsSpecified;
        String dvt = dvtSpecified ? dvtRaw.trim() : "java.lang.Object";
        String dms = dmsRaw == null ? "" : dmsRaw.trim();
        if ((dv || dm) && !st.jsp21) {
            throw new IllegalArgumentException("<%@ attribute name=\"" + an
                    + "\" %> uses deferredValue/deferredMethod, which requires a tag file JSP version of 2.1 "
                    + "or greater, in [" + tagFilePath + "]");
        }
        if (dv && dm) {
            throw new IllegalArgumentException("<%@ attribute name=\"" + an
                    + "\" %> cannot declare both deferredValue and deferredMethod in tag file [" + tagFilePath
                    + "]");
        }
        if (fragment && (dv || dm)) {
            throw new IllegalArgumentException("<%@ attribute name=\"" + an
                    + "\" %> cannot combine fragment with deferredValue/deferredMethod in tag file ["
                    + tagFilePath + "]");
        }
        if (fragment && typeSpecified) {
            throw new IllegalArgumentException("<%@ attribute name=\"" + an
                    + "\" fragment=\"true\" %> cannot specify type in tag file [" + tagFilePath + "]");
        }
        if (fragment && rt != null && "false".equalsIgnoreCase(rt.trim())) {
            throw new IllegalArgumentException("<%@ attribute name=\"" + an
                    + "\" fragment=\"true\" %> cannot set rtexprvalue=\"false\" in tag file [" + tagFilePath
                    + "]");
        }
        if (dv && !isValidTypeName(dvt)) {
            throw new IllegalArgumentException("Invalid deferredValueType [" + dvt + "] in tag file ["
                    + tagFilePath + "]");
        }
        if (dm) {
            if (dms.isEmpty()) {
                dms = "java.lang.Object method()";
            }
            parseDeferredMethodSignature(dms, tagFilePath, an);
        }
        if (fragment) {
            type = "jakarta.servlet.jsp.tagext.JspFragment";
        } else if (isPrimitiveTypeName(type) || !isValidTypeName(type)) {
            throw new IllegalArgumentException("Invalid attribute type [" + type + "] in tag file [" + tagFilePath
                    + "]: type must be a non-primitive Java class name");
        }
        st.attrs.put(an, new TagFileAttr(an, required, rtexprvalue, fragment, type, dv, dm, dvt, dms));
    }

    private void applyVariableDirective(Map<String, String> da, String tagFilePath, TagFileState st) {
        for (String k : da.keySet()) {
            if (!VARIABLE_DIRECTIVE_ATTRS.contains(k)) {
                throw new IllegalArgumentException("Unrecognized <%@ variable %> attribute [" + k
                        + "] in tag file [" + tagFilePath + "]");
            }
        }
        String nameGiven = da.get("name-given");
        String nameFrom = da.get("name-from-attribute");
        String alias = da.get("alias");
        String vclass = da.get("variable-class");
        boolean declare = !"false".equalsIgnoreCase(trimOrEmpty(da.get("declare")));
        String scope = da.get("scope");
        scope = scope == null || scope.isBlank() ? VariableDef.NESTED : scope.trim();
        if (!scope.equals(VariableDef.AT_BEGIN) && !scope.equals(VariableDef.NESTED)
                && !scope.equals(VariableDef.AT_END)) {
            throw new IllegalArgumentException("Invalid <%@ variable %> scope [" + scope + "] in tag file ["
                    + tagFilePath + "]");
        }
        boolean hasGiven = nameGiven != null && !nameGiven.isBlank();
        boolean hasFrom = nameFrom != null && !nameFrom.isBlank();
        if (hasGiven == hasFrom) {
            throw new IllegalArgumentException("<%@ variable %> requires exactly one of name-given or "
                    + "name-from-attribute in tag file [" + tagFilePath + "]");
        }
        if (hasFrom && (alias == null || alias.isBlank())) {
            throw new IllegalArgumentException("<%@ variable name-from-attribute=\"" + nameFrom.trim()
                    + "\" %> requires alias in tag file [" + tagFilePath + "]");
        }
        if (hasGiven && alias != null && !alias.isBlank()) {
            throw new IllegalArgumentException("<%@ variable name-given=\"" + nameGiven.trim()
                    + "\" %> cannot specify alias in tag file [" + tagFilePath + "]");
        }
        if (vclass == null || vclass.isBlank()) {
            vclass = "java.lang.String";
        } else {
            vclass = vclass.trim();
        }
        if (!isValidTypeName(vclass) || isPrimitiveTypeName(vclass)) {
            throw new IllegalArgumentException("Invalid <%@ variable %> variable-class [" + vclass
                    + "] in tag file [" + tagFilePath + "]");
        }
        String aliasName = alias == null || alias.isBlank() ? null : alias.trim();
        if (aliasName != null && !isJavaIdentifier(aliasName)) {
            throw new IllegalArgumentException("Invalid <%@ variable %> alias [" + aliasName + "] in tag file ["
                    + tagFilePath + "]");
        }
        if (hasGiven) {
            String given = nameGiven.trim();
            if (!isJavaIdentifier(given)) {
                throw new IllegalArgumentException("Invalid <%@ variable %> name-given [" + given
                        + "] in tag file [" + tagFilePath + "]");
            }
            for (VariableDef existing : st.variables) {
                if (existing.nameGiven() != null && existing.nameGiven().equals(given)) {
                    throw new IllegalArgumentException("Duplicate <%@ variable name-given=\"" + given
                            + "\" %> in tag file [" + tagFilePath + "]");
                }
            }
        }
        if (hasFrom) {
            String from = nameFrom.trim();
            for (VariableDef existing : st.variables) {
                if (from.equals(existing.nameFromAttribute())) {
                    throw new IllegalArgumentException("Duplicate <%@ variable name-from-attribute=\"" + from
                            + "\" %> in tag file [" + tagFilePath + "]");
                }
            }
        }
        st.variables.add(new VariableDef(hasGiven ? nameGiven.trim() : null, hasFrom ? nameFrom.trim() : null,
                aliasName, vclass, declare, scope));
    }

    /** 生成 tag 文件对应的嵌套静态 SimpleTag 类源码（属性 setter / fragment / dynamic attrs / doTag）。 */
    private String generateTagFileClass(String className, TagFileMeta meta, String content, String tagFilePath,
                                        String jspPath, int depth, boolean xmlTagFile) {
        String prevSource = this.source;
        String prevMappingFile = this.mappingFile;
        boolean prevTagFileXml = this.currentTagFileXml;
        Map<String, TagLibrary> prevLib = new LinkedHashMap<>(prefixToLib);
        Map<String, String> prevUri = new LinkedHashMap<>(prefixToUri);
        TagFileMeta prevMeta = currentTagFileMeta;
        Boolean prevTagDeferred = this.tagFileDeferredSyntaxAllowedAsLiteral;
        // tag 文件的前缀作用域独立：外层页面/前一个 tag 文件用过同前缀，不应使本 tag 文件的
        // 合法 <%@ taglib %> 被误判为“晚于同前缀 action”。（seenTagPrefixes 仅用于同文件顺序校验）
        Set<String> prevSeenTagPrefixes = new LinkedHashSet<>(seenTagPrefixes);
        seenTagPrefixes.clear();
        StringBuilder doTag = new StringBuilder();
        this.source = content;
        this.currentTagFileMeta = meta;
        this.currentTagFileXml = xmlTagFile;
        this.mappingFile = tagFilePath;
        String tagDeferred = meta.tagAttrs().get("deferredSyntaxAllowedAsLiteral");
        if (tagDeferred != null && !tagDeferred.isBlank()) {
            this.tagFileDeferredSyntaxAllowedAsLiteral = Boolean.valueOf("true".equalsIgnoreCase(tagDeferred.trim()));
        } else if (!meta.jsp21()) {
            // JSP 2.0 tag 文件：没有 deferred 语法，#{ 一律按字面量
            this.tagFileDeferredSyntaxAllowedAsLiteral = Boolean.TRUE;
        } else {
            this.tagFileDeferredSyntaxAllowedAsLiteral = null;
        }
        tagFileStack.push(tagFilePath);
        codeStack.push(doTag);
        // tag 文件的 <%! %> 声明（字段/方法）属于生成的 SimpleTag 处理器类（实例成员），不能混入调用页类。
        int tagDeclStart = declarations.length();
        try {
            // P3：tag 文件内容以 tag 文件路径 + 行号参与映射；样板行（属性绑定等）近似到 tag 文件第 1 行
            doTag.append(lineMap.regionMarker(tagFilePath, 1));
            process(0, tagFilePath, depth + 1, null, null, new int[1]);
            if (doTag.length() == 0 || doTag.charAt(doTag.length() - 1) != '\n') {
                doTag.append('\n');
            }
            doTag.append(lineMap.endMarker());
            // tag 文件所用 taglib 的 TagLibraryValidator 在 tag 文件翻译期以 tag 文件 XML view 调用。
            Map<String, TagLibrary> tagFileLibs = new LinkedHashMap<>();
            for (Map.Entry<String, TagLibrary> e : prefixToLib.entrySet()) {
                TagLibrary inherited = prevLib.get(e.getKey());
                if (inherited != e.getValue()) {
                    tagFileLibs.put(e.getKey(), e.getValue());
                }
            }
            if (!tagFileLibs.isEmpty()) {
                runTagLibraryValidators(tagFileLibs, prefixToUri, content, tagFilePath, xmlTagFile);
            }
        } finally {
            codeStack.pop();
            tagFileStack.pop();
            this.source = prevSource;
            this.mappingFile = prevMappingFile;
            this.currentTagFileXml = prevTagFileXml;
            this.currentTagFileMeta = prevMeta;
            this.tagFileDeferredSyntaxAllowedAsLiteral = prevTagDeferred;
            seenTagPrefixes.clear();
            seenTagPrefixes.addAll(prevSeenTagPrefixes);
            prefixToLib.clear();
            prefixToLib.putAll(prevLib);
            prefixToUri.clear();
            prefixToUri.putAll(prevUri);
        }

        String tagDecls = declarations.substring(tagDeclStart);
        declarations.setLength(tagDeclStart);
        List<TagFileEmitter.Attribute> attributes = new ArrayList<>();
        for (TagFileAttr a : meta.attributes().values()) {
            attributes.add(new TagFileEmitter.Attribute(a.name(), a.type(), a.fragment(), a.deferredValue(),
                    a.deferredMethod()));
        }
        // JSP 3.1：tag 指令 errorOnELNotFound="true" → tag 文件体中的未解析标识符抛 PropertyNotFoundException。
        boolean tagErrorOnELNotFound = "true".equalsIgnoreCase(meta.tagAttrs().get("errorOnELNotFound"));
        // 嵌套 SimpleTag 类样板（类头/字段/setter/doTag 隐式对象/page scope/try-finally/行标记）由共享
        // TagFileEmitter 单点生成；本方法只保留 tag 文件特有策略（指令/扫描/validator/声明切分/doTag 体）。
        return TagFileEmitter.emit(new TagFileEmitter.TagFileModel(className, tagFilePath, tagDecls, attributes,
                meta.dynamicAttributes(), meta.dynamicMapName(), tagErrorOnELNotFound, doTag.toString()), lineMap);
    }

    // ---------------- 标签变量：TLD <variable> / @variable / TEI（2026-12-26） ----------------

    /** 解析后的标签变量：page scope 属性名（attrName）+ 页面中的 Java 脚本变量名（varName）。 */
    private record BoundVar(String attrName, String varName, String className, boolean declare, int scope) {
    }

    /**
     * TLD {@code <variable>} / tag 文件 {@code <%@ variable %>} → {@link BoundVar}。
     * {@code name-from-attribute} 取标签属性（或 {@code <jsp:attribute>}）的字面量值作为 page scope 属性名；
     * 非字面量（含 EL / 表达式）→ 翻译期报错（规范要求该属性为字面量）。
     */
    private List<BoundVar> resolveBoundVariables(List<VariableDef> defs, OpenTag open, TagBodyParts parts,
                                                 String prefix, String name, String jspPath) {
        if (defs == null || defs.isEmpty()) {
            return List.of();
        }
        List<BoundVar> out = new ArrayList<>();
        for (VariableDef d : defs) {
            String attrName;
            String varName;
            if (d.fromAttribute()) {
                String raw = literalAttributeRaw(open, parts, d.nameFromAttribute());
                if (raw == null) {
                    throw new IllegalArgumentException("<variable name-from-attribute=\"" + d.nameFromAttribute()
                            + "\"> requires attribute [" + d.nameFromAttribute() + "] on <" + prefix + ":"
                            + name + "> in " + jspPath);
                }
                String lit = raw.trim();
                if (lit.isEmpty() || lit.contains("${") || lit.contains("#{") || lit.contains("<%")) {
                    throw new IllegalArgumentException("<variable name-from-attribute=\"" + d.nameFromAttribute()
                            + "\"> requires a literal (non-empty, no EL/expression) attribute value on <"
                            + prefix + ":" + name + "> in " + jspPath);
                }
                attrName = lit;
                if (d.alias() == null || d.alias().isBlank()) {
                    // TLD 未给 <alias>：仅作为 TagVariableInfo 暴露给 TEI，不声明页面脚本变量（JSP 3.1 TCK
                    // tagvarinfo.tld 即此形态）。
                    continue;
                }
                varName = d.alias().trim();
            } else {
                attrName = d.nameGiven();
                varName = d.alias() == null || d.alias().isBlank() ? d.nameGiven() : d.alias().trim();
            }
            if (!isJavaIdentifier(varName)) {
                throw new IllegalArgumentException("Invalid <variable> alias/name [" + varName + "] for <" + prefix
                        + ":" + name + "> in " + jspPath);
            }
            String cls = d.variableClass();
            if (!isValidTypeName(cls) || isPrimitiveTypeName(cls)) {
                throw new IllegalArgumentException("Invalid <variable> variable-class [" + cls + "] for <" + prefix
                        + ":" + name + "> in " + jspPath);
            }
            int scope;
            switch (d.scope()) {
                case VariableDef.AT_BEGIN -> scope = jakarta.servlet.jsp.tagext.VariableInfo.AT_BEGIN;
                case VariableDef.NESTED -> scope = jakarta.servlet.jsp.tagext.VariableInfo.NESTED;
                case VariableDef.AT_END -> scope = jakarta.servlet.jsp.tagext.VariableInfo.AT_END;
                default -> throw new IllegalArgumentException("Invalid <variable> scope [" + d.scope() + "] for <"
                        + prefix + ":" + name + "> in " + jspPath);
            }
            out.add(new BoundVar(attrName, varName, cls, d.declare(), scope));
        }
        return out;
    }

    private String literalAttributeRaw(OpenTag open, TagBodyParts parts, String attrName) {
        if (open.attrs().containsKey(attrName)) {
            return open.attrs().get(attrName);
        }
        JspAttrBody b = parts.attributes.get(attrName);
        if (b != null) {
            return b.trim() ? b.raw().strip() : b.raw();
        }
        return null;
    }

    /** AT_BEGIN / NESTED 变量在标签体（调用方 body 的 lambda 作用域）开头的声明/读取。 */
    private String variableBodyDecls(List<BoundVar> vars) {
        if (vars == null || vars.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (BoundVar v : vars) {
            if (v.scope() == jakarta.servlet.jsp.tagext.VariableInfo.AT_BEGIN
                    || v.scope() == jakarta.servlet.jsp.tagext.VariableInfo.NESTED) {
                String read = "(" + v.className() + ") pageContext.getAttribute(\""
                        + JspCodegen.escapeJava(v.attrName())
                        + "\", jakarta.servlet.jsp.PageContext.PAGE_SCOPE)";
                if (v.declare()) {
                    sb.append(v.className()).append(' ').append(v.varName()).append(" = ").append(read)
                            .append(";\n");
                } else {
                    sb.append(v.varName()).append(" = ").append(read).append(";\n");
                }
            }
        }
        return sb.toString();
    }

    /** AT_BEGIN / AT_END 变量在标签调用之后的声明/同步（同方法内同名变量只在首次声明，后续赋值）。 */
    private void emitVariableAfterDecls(List<BoundVar> vars) {
        if (vars == null || vars.isEmpty()) {
            return;
        }
        StringBuilder sb = current();
        Set<String> declared = declaredTagVars.computeIfAbsent(sb, k -> new LinkedHashSet<>());
        for (BoundVar v : vars) {
            if (v.scope() != jakarta.servlet.jsp.tagext.VariableInfo.AT_BEGIN
                    && v.scope() != jakarta.servlet.jsp.tagext.VariableInfo.AT_END) {
                continue;
            }
            String read = "(" + v.className() + ") pageContext.getAttribute(\""
                    + JspCodegen.escapeJava(v.attrName())
                    + "\", jakarta.servlet.jsp.PageContext.PAGE_SCOPE)";
            if (v.declare() && declared.add(v.varName())) {
                sb.append(v.className()).append(' ').append(v.varName()).append(" = ").append(read).append(";\n");
            } else {
                sb.append(v.varName()).append(" = ").append(read).append(";\n");
            }
        }
    }

    /**
     * 翻译期执行 TLD {@code <tei-class>} 的 {@link jakarta.servlet.jsp.tagext.TagExtraInfo}：
     * {@code validate(TagData)} 非空 → 翻译期错误（→ 500）；{@code getVariableInfo(TagData)} → 标签变量。
     * TagData 值：字面量属性为字符串；含 EL/表达式、fragment、deferred 属性为 {@code REQUEST_TIME_VALUE}。
     * TEI 通过 {@code getTagInfo().getTagLibrary()} 看到的是由内部 TLD 模型构造的完整
     * {@code TagInfo}/{@code TagLibraryInfo}/{@code TagFileInfo}/{@code FunctionInfo} 视图。
     */
    private List<BoundVar> runTagExtraInfo(TagInfo info, TagLibrary lib, OpenTag open, TagBodyParts parts,
                                           String jspPath) {
        String teiClass = info.teiClass();
        ClassLoader cl = teiClassLoader();
        jakarta.servlet.jsp.tagext.TagExtraInfo tei;
        try {
            Class<?> cls = Class.forName(teiClass, true, cl);
            Object instance = cls.getDeclaredConstructor().newInstance();
            if (!(instance instanceof jakarta.servlet.jsp.tagext.TagExtraInfo t)) {
                throw new IllegalArgumentException("TLD tei-class [" + teiClass + "] of tag [" + info.name()
                        + "] does not extend jakarta.servlet.jsp.tagext.TagExtraInfo");
            }
            tei = t;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Cannot instantiate TagExtraInfo [" + teiClass + "] for tag <"
                    + info.name() + "> in " + jspPath + ": " + e, e);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : open.attrs().entrySet()) {
            AttributeInfo ai = info.attribute(e.getKey());
            boolean requestTime = (ai != null && (ai.fragment() || ai.deferred()))
                    || e.getValue().contains("${") || e.getValue().contains("#{") || e.getValue().contains("<%");
            data.put(e.getKey(), requestTime ? jakarta.servlet.jsp.tagext.TagData.REQUEST_TIME_VALUE
                    : e.getValue());
        }
        for (Map.Entry<String, JspAttrBody> e : parts.attributes.entrySet()) {
            AttributeInfo ai = info.attribute(e.getKey());
            String raw = e.getValue().raw();
            boolean requestTime = (ai != null && (ai.fragment() || ai.deferred()))
                    || raw.contains("${") || raw.contains("#{") || raw.contains("<%");
            data.put(e.getKey(), requestTime ? jakarta.servlet.jsp.tagext.TagData.REQUEST_TIME_VALUE
                    : raw.trim());
        }
        Object[][] pairs = new Object[data.size()][];
        int idx = 0;
        for (Map.Entry<String, Object> e : data.entrySet()) {
            pairs[idx++] = new Object[] {e.getKey(), e.getValue()};
        }
        jakarta.servlet.jsp.tagext.TagData tagData = new jakarta.servlet.jsp.tagext.TagData(pairs);

        String prefix = "";
        for (Map.Entry<String, TagLibrary> e : prefixToLib.entrySet()) {
            if (e.getValue() == lib) {
                prefix = e.getKey();
                break;
            }
        }
        OwcTagLibraryInfo tagLibraryInfo = new OwcTagLibraryInfo(prefix, lib);
        jakarta.servlet.jsp.tagext.TagInfo jakartaTagInfo = toJakartaTagInfo(info, tagLibraryInfo, tei);
        if (tei.getTagInfo() != jakartaTagInfo) {
            // TagInfo 构造器应已通过 setTagInfo 绑定；显式兜底（失败说明 API 行为异常）
            throw new IllegalArgumentException("TagExtraInfo [" + teiClass + "] was not bound to TagInfo for tag <"
                    + info.name() + "> in " + jspPath);
        }
        jakarta.servlet.jsp.tagext.ValidationMessage[] messages;
        try {
            messages = tei.validate(tagData);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("TagExtraInfo [" + teiClass + "] validate() failed for tag <"
                    + info.name() + "> in " + jspPath + ": " + e, e);
        }
        if (messages != null && messages.length > 0) {
            StringBuilder sb = new StringBuilder();
            for (jakarta.servlet.jsp.tagext.ValidationMessage m : messages) {
                if (m == null) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append("; ");
                }
                sb.append(m.getId() == null || m.getId().isEmpty() ? "" : "[" + m.getId() + "] ");
                sb.append(m.getMessage());
            }
            throw new IllegalArgumentException("TagExtraInfo [" + teiClass + "] rejected tag <" + info.name()
                    + "> in " + jspPath + ": " + sb);
        }
        jakarta.servlet.jsp.tagext.VariableInfo[] vis;
        try {
            vis = tei.getVariableInfo(tagData);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("TagExtraInfo [" + teiClass + "] getVariableInfo() failed for tag <"
                    + info.name() + "> in " + jspPath + ": " + e, e);
        }
        List<BoundVar> out = new ArrayList<>();
        if (vis != null) {
            for (jakarta.servlet.jsp.tagext.VariableInfo v : vis) {
                if (v == null) {
                    continue;
                }
                if (!isJavaIdentifier(v.getVarName())) {
                    throw new IllegalArgumentException("TagExtraInfo [" + teiClass + "] declared invalid variable "
                            + "name [" + v.getVarName() + "] in " + jspPath);
                }
                String cls = v.getClassName();
                if (cls == null || !isValidTypeName(cls) || isPrimitiveTypeName(cls)) {
                    throw new IllegalArgumentException("TagExtraInfo [" + teiClass + "] declared invalid variable "
                            + "class [" + cls + "] for [" + v.getVarName() + "] in " + jspPath);
                }
                out.add(new BoundVar(v.getVarName(), v.getVarName(), cls, v.getDeclare(), v.getScope()));
            }
        }
        return out;
    }

    private ClassLoader teiClassLoader() {
        ClassLoader cl = registry != null && registry.classLoader() != null ? registry.classLoader()
                : Thread.currentThread().getContextClassLoader();
        return cl != null ? cl : TaglibJspTranslator.class.getClassLoader();
    }

    /** 内部 {@link AttributeInfo} → {@code jakarta.servlet.jsp.tagext.TagAttributeInfo}（fragment/deferred 类型按规范固定）。 */
    private static jakarta.servlet.jsp.tagext.TagAttributeInfo toJakartaAttributeInfo(AttributeInfo ai,
                                                                                    boolean fragment, boolean dv,
                                                                                    boolean dm, String type,
                                                                                    String dvt, String dms) {
        String t = type;
        boolean requestTime = ai.rtexprvalue();
        if (fragment) {
            t = "jakarta.servlet.jsp.tagext.JspFragment";
            requestTime = true;
        } else if (dv) {
            t = "jakarta.el.ValueExpression";
        } else if (dm) {
            t = "jakarta.el.MethodExpression";
        }
        return new jakarta.servlet.jsp.tagext.TagAttributeInfo(ai.name(), ai.required(), t, requestTime, fragment,
                null, dv, dm, dv ? (dvt == null ? "java.lang.Object" : dvt) : null,
                dm ? (dms == null || dms.isBlank() ? "java.lang.Object method()" : dms) : null);
    }

    private static int scopeConst(String scope) {
        if (scope == null) {
            return jakarta.servlet.jsp.tagext.VariableInfo.AT_BEGIN;
        }
        return switch (scope.trim()) {
            case "NESTED" -> jakarta.servlet.jsp.tagext.VariableInfo.NESTED;
            case "AT_END" -> jakarta.servlet.jsp.tagext.VariableInfo.AT_END;
            default -> jakarta.servlet.jsp.tagext.VariableInfo.AT_BEGIN;
        };
    }

    /** 内部 {@link TagInfo} → jakarta {@code TagInfo}；{@code teiInstance} 为 null 时按 TLD tei-class 新建。 */
    private jakarta.servlet.jsp.tagext.TagInfo toJakartaTagInfo(TagInfo ti, OwcTagLibraryInfo owner,
                                                               jakarta.servlet.jsp.tagext.TagExtraInfo teiInstance) {
        jakarta.servlet.jsp.tagext.TagExtraInfo tei = teiInstance;
        if (tei == null && ti.teiClass() != null) {
            try {
                Class<?> c = Class.forName(ti.teiClass(), true, teiClassLoader());
                Object o = c.getDeclaredConstructor().newInstance();
                if (o instanceof jakarta.servlet.jsp.tagext.TagExtraInfo t) {
                    tei = t;
                }
            } catch (Throwable ignored) {
                // 组件库中其它标签的 TEI 加载失败不影响当前 TEI 的 TagInfo 视图
            }
        }
        List<AttributeInfo> ais = new ArrayList<>(ti.attributes().values());
        jakarta.servlet.jsp.tagext.TagAttributeInfo[] jattrs =
                new jakarta.servlet.jsp.tagext.TagAttributeInfo[ais.size()];
        for (int i = 0; i < ais.size(); i++) {
            AttributeInfo ai = ais.get(i);
            jattrs[i] = toJakartaAttributeInfo(ai, ai.fragment(), ai.deferredValue(), ai.deferredMethod(),
                    ai.type(), ai.deferredValueType(), ai.deferredMethodSignature());
        }
        List<VariableDef> vds = ti.variables();
        jakarta.servlet.jsp.tagext.TagVariableInfo[] tvars =
                new jakarta.servlet.jsp.tagext.TagVariableInfo[vds.size()];
        for (int i = 0; i < vds.size(); i++) {
            VariableDef v = vds.get(i);
            tvars[i] = new jakarta.servlet.jsp.tagext.TagVariableInfo(v.nameGiven(), v.nameFromAttribute(),
                    v.variableClass(), v.declare(), scopeConst(v.scope()));
        }
        return new jakarta.servlet.jsp.tagext.TagInfo(ti.name(), ti.tagClass(), ti.bodyContent(), ti.infoString(),
                owner, tei, jattrs, ti.displayName(), ti.smallIcon(), ti.largeIcon(), tvars,
                ti.dynamicAttributes());
    }

    /** tag 文件标签的 TagInfo 视图：从 .tag 的 {@code <%@ tag %>}/{@code <%@ attribute %>} 指令解析元数据。 */
    private jakarta.servlet.jsp.tagext.TagInfo tagFileToJakartaTagInfo(TagInfo ti, OwcTagLibraryInfo owner) {
        TagFileMeta meta = null;
        try {
            if (registry != null) {
                String content = registry.readTagFile(ti.tagFile());
                if (content != null) {
                    if (isXmlTagFile(ti.tagFile(), content)) {
                        content = JspXmlConverter.toJspText(content, ti.tagFile(),
                                uri -> registry != null && registry.resolve(uri) != null);
                    }
                    meta = parseTagFileMeta(content, ti.tagFile());
                }
            }
        } catch (RuntimeException ignored) {
            // 元数据不可用时降级为最小视图（tag 文件在真正调用时才会报错）
        }
        if (meta == null) {
            return new jakarta.servlet.jsp.tagext.TagInfo(ti.name(), null, ti.bodyContent(), null, owner, null,
                    new jakarta.servlet.jsp.tagext.TagAttributeInfo[0], ti.name(), null, null,
                    new jakarta.servlet.jsp.tagext.TagVariableInfo[0], false);
        }
        List<TagFileAttr> tas = new ArrayList<>(meta.attributes().values());
        jakarta.servlet.jsp.tagext.TagAttributeInfo[] jattrs =
                new jakarta.servlet.jsp.tagext.TagAttributeInfo[tas.size()];
        for (int i = 0; i < tas.size(); i++) {
            TagFileAttr a = tas.get(i);
            jattrs[i] = new jakarta.servlet.jsp.tagext.TagAttributeInfo(a.name(), a.required(), a.type(),
                    a.rtexprvalue(), a.fragment(), null, a.deferredValue(), a.deferredMethod(),
                    a.deferredValue() ? a.deferredValueType() : null,
                    a.deferredMethod() ? (a.deferredMethodSignature().isBlank() ? "java.lang.Object method()"
                            : a.deferredMethodSignature()) : null);
        }
        List<VariableDef> vds = meta.variables();
        jakarta.servlet.jsp.tagext.TagVariableInfo[] tvars =
                new jakarta.servlet.jsp.tagext.TagVariableInfo[vds.size()];
        for (int i = 0; i < vds.size(); i++) {
            VariableDef v = vds.get(i);
            tvars[i] = new jakarta.servlet.jsp.tagext.TagVariableInfo(v.nameGiven(), v.nameFromAttribute(),
                    v.variableClass(), v.declare(), scopeConst(v.scope()));
        }
        Map<String, String> ta = meta.tagAttrs();
        return new jakarta.servlet.jsp.tagext.TagInfo(ti.name(), null, meta.bodyContent(), ta.get("description"),
                owner, null, jattrs, ta.get("display-name"), ta.get("small-icon"), ta.get("large-icon"), tvars,
                meta.dynamicAttributes());
    }

    /**
     * 内部 TLD 模型 → {@link jakarta.servlet.jsp.tagext.TagLibraryInfo} 视图（供 TEI 的
     * {@code getTagInfo().getTagLibrary()} 使用）；{@code getTagLibraryInfos()} 返回当前翻译单元内所有 taglib。
     */
    private final class OwcTagLibraryInfo extends jakarta.servlet.jsp.tagext.TagLibraryInfo {
        private final TagLibrary lib;

        OwcTagLibraryInfo(String prefix, TagLibrary lib) {
            super(prefix, lib.uri() == null ? prefixToUri.getOrDefault(prefix, "") : lib.uri());
            this.lib = lib;
            this.tlibversion = lib.version();
            this.jspversion = lib.tldVersion();
            this.shortname = lib.shortName();
            this.urn = lib.uri();
            this.info = lib.description();
            List<jakarta.servlet.jsp.tagext.TagInfo> tagInfos = new ArrayList<>();
            List<jakarta.servlet.jsp.tagext.TagFileInfo> fileInfos = new ArrayList<>();
            for (TagInfo ti : lib.tags().values()) {
                if (ti.isTagFile()) {
                    fileInfos.add(new jakarta.servlet.jsp.tagext.TagFileInfo(ti.name(), ti.tagFile(),
                            tagFileToJakartaTagInfo(ti, this)));
                } else {
                    tagInfos.add(toJakartaTagInfo(ti, this, null));
                }
            }
            this.tags = tagInfos.toArray(new jakarta.servlet.jsp.tagext.TagInfo[0]);
            this.tagFiles = fileInfos.toArray(new jakarta.servlet.jsp.tagext.TagFileInfo[0]);
            List<jakarta.servlet.jsp.tagext.FunctionInfo> fnInfos = new ArrayList<>();
            for (FunctionInfo fn : lib.functions().values()) {
                fnInfos.add(new jakarta.servlet.jsp.tagext.FunctionInfo(fn.name(), fn.functionClass(),
                        fn.functionSignature()));
            }
            this.functions = fnInfos.toArray(new jakarta.servlet.jsp.tagext.FunctionInfo[0]);
        }

        @Override
        public jakarta.servlet.jsp.tagext.TagLibraryInfo[] getTagLibraryInfos() {
            List<jakarta.servlet.jsp.tagext.TagLibraryInfo> all = new ArrayList<>();
            Set<TagLibrary> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (Map.Entry<String, TagLibrary> e : prefixToLib.entrySet()) {
                if (seen.add(e.getValue())) {
                    all.add(e.getValue() == lib ? this : new OwcTagLibraryInfo(e.getKey(), e.getValue()));
                }
            }
            if (all.isEmpty()) {
                all.add(this);
            }
            return all.toArray(new jakarta.servlet.jsp.tagext.TagLibraryInfo[0]);
        }
    }

    private static boolean isPrimitiveTypeName(String type) {
        return switch (type) {
            case "int", "long", "short", "byte", "boolean", "float", "double", "char", "void" -> true;
            default -> false;
        };
    }

    /** 由 tagdir 目录下的 {@code *.tagx} / {@code *.tag} 文件构造临时 TagLibrary（机制 B）。 */
    private TagLibrary tagdirLibrary(String tagdir, String jspPath) {
        List<String> files;
        try {
            files = registry.listTagFiles(tagdir);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Cannot use tagdir [" + tagdir + "] in " + jspPath + ": "
                    + e.getMessage(), e);
        }
        String jspVersion = "2.0";
        if (registry != null) {
            // implicit.tld 的读取/校验单一入口（校验实现在 TldParser.validateImplicitTld）：
            // 文件缺失返回 null → 按 JSP 2.0；存在但非法 → IllegalArgumentException 由本方法传播。
            String implicitVersion = registry.readImplicitTld(tagdir, jspPath);
            if (implicitVersion != null) {
                jspVersion = implicitVersion;
            }
        }
        Map<String, TagInfo> tags = new LinkedHashMap<>();
        for (String file : files) {
            int slash = file.lastIndexOf('/');
            String fileName = slash < 0 ? file : file.substring(slash + 1);
            String lower = fileName.toLowerCase(java.util.Locale.ROOT);
            String tagName = lower.endsWith(".tagx") ? fileName.substring(0, fileName.length() - 5)
                    : fileName.substring(0, fileName.length() - 4);
            tags.put(tagName, new TagInfo(tagName, null, file, null, false, Map.of()));
        }
        return new TagLibrary("tagdir:" + tagdir, null, null, "tagdir:" + tagdir, tags, Map.of(), null, Map.of(),
                null, jspVersion);
    }

    /** 该 JSP 版本号是否支持 deferred 语法（>= 2.1）；无法解析视为支持。 */
    private static boolean supportsDeferredSyntax(String version) {
        if (version == null || version.isBlank()) {
            return true;
        }
        try {
            return Double.parseDouble(version.trim()) >= 2.1;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    private static String trimOrEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    private static boolean isJavaIdentifier(String s) {
        if (s == null || s.isEmpty() || !Character.isJavaIdentifierStart(s.charAt(0))) {
            return false;
        }
        for (int i = 1; i < s.length(); i++) {
            if (!Character.isJavaIdentifierPart(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidTypeName(String type) {
        if (type == null || type.isEmpty()) {
            return false;
        }
        int i = 0;
        int n = type.length();
        while (i < n) {
            if (!Character.isJavaIdentifierStart(type.charAt(i))) {
                return false;
            }
            i++;
            while (i < n && Character.isJavaIdentifierPart(type.charAt(i))) {
                i++;
            }
            if (i < n) {
                if (type.charAt(i) != '.') {
                    return false;
                }
                i++;
                if (i >= n) {
                    return false;
                }
            }
        }
        return true;
    }

    // ------------------------------------------------------------------

    private JspTranslator.Result build() {
        // 类头 / 隐式 import / 页面字段 / _jspService 骨架统一由 JspCodegen 生成（与 legacy 模式同源）；
        // 本类只负责 taglib 语法策略：page info、EL 函数表、tag 文件嵌套类、pageContext 配置与 body。
        String className = JspCodegen.pageClassName(jspPath);
        StringBuilder src = new StringBuilder(4096);
        JspCodegen.appendPageHeader(src, className, extendsClass, imports, declarations);
        if (pageInfo != null) {
            src.append("    @Override public String getServletInfo() { return \"")
                    .append(JspCodegen.escapeJava(pageInfo)).append("\"; }\n");
        }
        // EL 函数表（TLD <function> → public static 方法）
        src.append("    private static final ").append(EL).append("JspFunctions _OWC_FUNCTIONS = ")
                .append(EL).append("JspFunctions.of(");
        boolean first = true;
        for (Map.Entry<String, TagLibrary> e : functionLibs.entrySet()) {
            String prefix = e.getKey();
            for (FunctionInfo fn : e.getValue().functions().values()) {
                if (!first) {
                    src.append(", ");
                }
                first = false;
                String spec = prefix + ":" + fn.name() + "=" + fn.functionClass() + "#" + fn.functionSignature();
                src.append('"').append(JspCodegen.escapeJava(spec)).append('"');
            }
        }
        src.append(");\n");
        // tag 文件生成的 SimpleTag 嵌套类（放在页面生成类内；可用 _OWC_FUNCTIONS）
        src.append(tagFileClasses);
        // pageContext 配置（在 PageContextImpl.create 之后、setJspPath 之前注入共享骨架）
        StringBuilder pageContextSetup = new StringBuilder();
        pageContextSetup.append("        pageContext.setFunctions(_OWC_FUNCTIONS);\n");
        if (!imports.isEmpty()) {
            // EL 5.0 ImportHandler：页面/tag 文件 import 的类（含 static import）可用于 EL 静态字段/方法，
            // 如 <%@ page import="java.util.Date" %> 后 ${Date...}；与生成的 Java import 同源（翻译期确定）。
            pageContextSetup.append("        pageContext.setElImports(new String[]{");
            appendStringArray(pageContextSetup, imports);
            pageContextSetup.append("});\n");
        }
        if (pageBufferSize != 8192 || !pageAutoFlush) {
            pageContextSetup.append("        pageContext.setBufferConfig(").append(pageBufferSize).append(", ")
                    .append(pageAutoFlush).append(");\n");
        }
        if (pageErrorOnELNotFound) {
            pageContextSetup.append("        pageContext.setErrorOnELNotFound(true);\n");
        }
        if (errorPageTarget != null && !errorPageTarget.isBlank()) {
            pageContextSetup.append("        pageContext.setErrorPage(\"")
                    .append(JspCodegen.escapeJava(resolvePageRelative(jspPath, errorPageTarget)))
                    .append("\");\n");
        }
        // BodyTag / 迭代标签的标签体以匿名 TagBody 内部类执行：页面脚本局部变量若在标签体内被赋值
        // 或在外部被重复赋值后于标签体内读取，会被内部类捕获而违反 effectively-final 约束。
        // 仅当检测到这种跨标签体边界的变量时启用新 codegen：在 _jspService 的 try 内建立 per-request
        // 局部持有类 _OwcPageLocals，把这些变量提升为持有对象字段并重写声明/引用；无此类变量时
        // PageLocalHoister 原样返回 body，生成代码不变。持有类包装由 JspCodegen.wrapHoistedLocals 单点
        // 生成（tag 文件 doTag 经 TagFileEmitter 使用同一包装，仅持有类名/缩进按上下文参数化）；
        // 共享服务骨架仍由 JspCodegen.appendService 单点生成。
        PageLocalHoister.Result pageLocals = PageLocalHoister.hoist(body.toString());
        String serviceBody = JspCodegen.wrapHoistedLocals(pageLocals, "_OwcPageLocals", "            ");
        JspCodegen.appendService(src, JspCodegen.ServiceLayout.taglib(sessionEnabled), contentType, jspPath,
                sessionEnabled, errorPage, pageContextSetup, serviceBody);
        String java = src.toString();
        return new JspTranslator.Result(className, java, contentType, sessionEnabled, lineMap.parse(java));
    }

    /**
     * 标签/动作返回 SKIP_PAGE（或 tag 文件内 jsp:forward 后）：页面内直接结束，tag 文件内抛 SkipPageException。
     * 片段本身由 {@link JspCodegen#skipPageStatement} 单点生成；此处只判定当前是否处于 tag 文件 / 标签体 lambda。
     */
    private String skipPageSnippet() {
        return JspCodegen.skipPageStatement(currentTagFileMeta != null || tagBodyLambdaDepth > 0);
    }

    /** page 指令相对路径（errorPage）→ 以 / 开头的上下文内路径（相对当前 JSP 目录）。 */
    private static String resolvePageRelative(String jspPath, String target) {
        String t = target == null ? "" : target.trim();
        if (t.startsWith("/")) {
            return t;
        }
        int slash = jspPath.lastIndexOf('/');
        String dir = slash < 0 ? "/" : jspPath.substring(0, slash + 1);
        try {
            String resolved = java.nio.file.Path.of(dir + t).normalize().toString().replace('\\', '/');
            return resolved.startsWith("/") ? resolved : "/" + resolved;
        } catch (RuntimeException e) {
            return dir + t;
        }
    }
}
