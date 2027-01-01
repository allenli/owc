package com.openweb.owc.jsp;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * JSP 引擎配置（owc-jsp）。
 *
 * <p>由 {@code server.json} 的 {@code jsp.*} 段读取（owc-bootstrap 接线），也可编程方式传给
 * {@link JspServlet}。R5 起 {@code jsp.taglib.enabled} 默认 <b>true</b>：TLD/自定义标签/
 * EL 函数/JSTL 机制（应用自带 JSTL 实现）默认启用，不再是预览开关；旧配置显式写
 * {@code jsp.taglib.enabled=false} 仍可回到 0.8.x 的 legacy 翻译器（标签当文本）。</p>
 *
 * <p><b>EL 安全模型（受信模板模型，非完整沙箱）：</b>EL 5.0 静态字段/方法访问与
 * {@code ImportHandler} 默认启用（{@code jsp.el.static-access.enabled=true}，保持 EL 5.0 /
 * Pages 3.1 TCK 语义）；模板作者与 JSP 源处于同一信任域。不可信模板可用
 * {@code jsp.el.static-access.enabled=false} 关闭静态字段/方法解析与 ImportHandler 解析
 * （{@code ${Integer.MAX_VALUE}} 等按未解析 → 空串/NotFound 语义），但 JSP 仍能执行 scriptlet
 * 与任意 Java 代码，<b>不是</b>完整沙箱。静态访问也不引入自研反射路径，仅走 EL 规范
 * {@code StaticFieldELResolver}+{@code ImportHandler}。</p>
 *
 * <p><b>EL 引擎（R5.1 收口）：</b>EL 求值引擎固定为 Expressly 5.0.0；原先声明但未接线的
 * {@code jsp.el.engine} 配置键已删除（它从未被翻译器/运行时读取；不要再用它做回退）。
 * 显式 {@code jsp.taglib.enabled=false} 的 0.8.x legacy 翻译器仍使用
 * {@code ElRuntime}/{@code ElEvaluator}（JSP EL 子集，legacy-only；不是 EL 5.0、非默认路径、
 * 非 EL TCK 来源）；完整 EL 语义由 {@code ElEngine} → Expressly 提供。</p>
 */
public final class JspOptions {

    public static final int DEFAULT_MAX_TLD_BYTES = 2 * 1024 * 1024;
    public static final int DEFAULT_MAX_TAGS = 2000;
    public static final int DEFAULT_MAX_TAG_DEPTH = 64;
    public static final int DEFAULT_MAX_BODY_BYTES = 8 * 1024 * 1024;
    public static final int DEFAULT_MAX_EXPRESSION_LENGTH = 4096;

    private final boolean taglibEnabled;
    private final boolean development;
    private final int maxTldBytes;
    private final int maxTags;
    private final int maxTagDepth;
    private final int maxBodyBytes;
    private final int maxExpressionLength;
    private final Map<String, String> uriAliases;
    /** 真 deferred（2026-12-25，{@code jsp.el.deferred.enabled}，默认 true = 规范 TLD deferred 语义；可显式 false 关闭）：deferred-value/method → ValueExpression/MethodExpression。 */
    private final boolean deferredEnabled;
    /** jsp-property-group（2026-12-25）：{@code el-ignored}（true → 模板文本/属性中的 EL 按字面量）。 */
    private final boolean elIgnored;
    /** jsp-property-group（2026-12-25）：{@code scripting-invalid}（true → scriptlet/expression/declaration 报错）。 */
    private final boolean scriptingInvalid;
    /** jsp-property-group（2026-12-26）：{@code trim-directive-whitespaces}（整行仅指令/脚本 → 删行）。 */
    private final boolean trimDirectiveWhitespaces;
    /** jsp-property-group（2026-12-26）：{@code is-xml}（JSP XML 文档语法；.tagx 同用）。 */
    private final boolean isXml;
    /** jsp-property-group（2026-12-27）：{@code deferred-syntax-allowed-as-literal}（默认 false → #{ 为 deferred 语法）。 */
    private final boolean deferredSyntaxAllowedAsLiteral;
    /**
     * {@code jsp.el.static-access.enabled}（默认 <b>true</b>）：EL 5.0 静态字段/方法访问与
     * {@code ImportHandler} 解析开关。false → 不加入 {@code StaticFieldELResolver}/{@code ImportELResolver}，
     * 静态访问按未解析（空串/NotFound）处理；普通 bean/作用域/map/list/函数/表达式不受影响。
     * 受信模板模型下的纵深防御选项，非完整沙箱。
     */
    private final boolean staticAccessEnabled;
    /**
     * 单页有效编码（由 JspServlet/JspPrecompiler 在读取页面字节后经 {@code JspEncoding.resolveCharset} 求出，
     * 经 {@code toBuilder().pageCharset(...)} 传入本页的翻译）：决定默认响应 Content-Type 的 charset
     * 以及 contentType 未带 charset 时的补全（JSP 3.1 §JSP.4.2/JSP.4.3）。直接翻译（无 Servlet 字节探测）时
     * 缺省 UTF-8（保持 0.8.x 行为）。
     */
    private final String pageCharset;

    private JspOptions(Builder b) {
        this.taglibEnabled = b.taglibEnabled;
        this.development = b.development;
        this.maxTldBytes = b.maxTldBytes;
        this.maxTags = b.maxTags;
        this.maxTagDepth = b.maxTagDepth;
        this.maxBodyBytes = b.maxBodyBytes;
        this.maxExpressionLength = b.maxExpressionLength;
        this.uriAliases = Collections.unmodifiableMap(new LinkedHashMap<>(b.uriAliases));
        this.deferredEnabled = b.deferredEnabled;
        this.elIgnored = b.elIgnored;
        this.scriptingInvalid = b.scriptingInvalid;
        this.trimDirectiveWhitespaces = b.trimDirectiveWhitespaces;
        this.isXml = b.isXml;
        this.deferredSyntaxAllowedAsLiteral = b.deferredSyntaxAllowedAsLiteral;
        this.staticAccessEnabled = b.staticAccessEnabled;
        this.pageCharset = b.pageCharset == null || b.pageCharset.isBlank() ? "UTF-8" : b.pageCharset.trim();
    }

    public static JspOptions defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * {@code jsp.taglib.enabled}：TLD/自定义标签/EL 函数/JSTL 机制（应用自带 JSTL 实现）总开关。
     * 默认 <b>true</b>（R5 起；不再是预览开关）；显式 false 保留 0.8.x legacy 翻译器。
     */
    public boolean taglibEnabled() {
        return taglibEnabled;
    }

    /** {@code jsp.development}：源文件/TLD 变化自动重编译。默认 false。 */
    public boolean development() {
        return development;
    }

    public int maxTldBytes() {
        return maxTldBytes;
    }

    public int maxTags() {
        return maxTags;
    }

    public int maxTagDepth() {
        return maxTagDepth;
    }

    public int maxBodyBytes() {
        return maxBodyBytes;
    }

    public int maxExpressionLength() {
        return maxExpressionLength;
    }

    public Map<String, String> uriAliases() {
        return uriAliases;
    }

    /** {@code jsp.el.deferred.enabled}：真 deferred（ValueExpression/MethodExpression）开关；默认 true（可显式 false 关闭）。 */
    public boolean deferredEnabled() {
        return deferredEnabled;
    }

    /** jsp-property-group 的 {@code el-ignored}（按 URL 匹配后由 JspServlet 覆盖进有效 options）。 */
    public boolean elIgnored() {
        return elIgnored;
    }

    /** jsp-property-group 的 {@code scripting-invalid}。 */
    public boolean scriptingInvalid() {
        return scriptingInvalid;
    }

    /** jsp-property-group 的 {@code trim-directive-whitespaces}：仅含指令/脚本/注释的行整行删除。 */
    public boolean trimDirectiveWhitespaces() {
        return trimDirectiveWhitespaces;
    }

    /** jsp-property-group 的 {@code is-xml}（JSP XML 文档语法）；.tagx 转换同样走 XML 语法。 */
    public boolean isXml() {
        return isXml;
    }

    /** jsp-property-group 的 {@code deferred-syntax-allowed-as-literal}：默认 false（{@code #{...}} 是 deferred 语法）。 */
    public boolean deferredSyntaxAllowedAsLiteral() {
        return deferredSyntaxAllowedAsLiteral;
    }

    /**
     * {@code jsp.el.static-access.enabled}：EL 5.0 静态字段/方法 + ImportHandler 解析开关，默认 <b>true</b>。
     * 显式 false → 静态访问按未解析（空串/NotFound），普通 EL 不受影响；受信模板模型下的可选加固，非完整沙箱。
     */
    public boolean staticAccessEnabled() {
        return staticAccessEnabled;
    }

    /** 本页有效字符编码名（响应默认 charset 与 contentType 补全用；缺省 UTF-8）。 */
    public String pageCharset() {
        return pageCharset;
    }

    /** 旧 JSTL URI → JSTL 3.x URI 的默认别名（仅当目标库已注册时生效）。 */
    public static Map<String, String> defaultUriAliases() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("http://java.sun.com/jsp/jstl/core", "jakarta.tags.core");
        m.put("http://java.sun.com/jsp/jstl/fmt", "jakarta.tags.fmt");
        m.put("http://java.sun.com/jsp/jstl/functions", "jakarta.tags.functions");
        return m;
    }

    public Builder toBuilder() {
        return builder().taglibEnabled(taglibEnabled).development(development)
                .maxTldBytes(maxTldBytes).maxTags(maxTags).maxTagDepth(maxTagDepth)
                .maxBodyBytes(maxBodyBytes).maxExpressionLength(maxExpressionLength)
                .uriAliases(uriAliases).deferredEnabled(deferredEnabled)
                .elIgnored(elIgnored).scriptingInvalid(scriptingInvalid)
                .trimDirectiveWhitespaces(trimDirectiveWhitespaces).isXml(isXml)
                .deferredSyntaxAllowedAsLiteral(deferredSyntaxAllowedAsLiteral)
                .staticAccessEnabled(staticAccessEnabled).pageCharset(pageCharset);
    }

    public static final class Builder {
        private boolean taglibEnabled = true;
        private boolean development = false;
        private int maxTldBytes = DEFAULT_MAX_TLD_BYTES;
        private int maxTags = DEFAULT_MAX_TAGS;
        private int maxTagDepth = DEFAULT_MAX_TAG_DEPTH;
        private int maxBodyBytes = DEFAULT_MAX_BODY_BYTES;
        private int maxExpressionLength = DEFAULT_MAX_EXPRESSION_LENGTH;
        private Map<String, String> uriAliases = defaultUriAliases();
        private boolean deferredEnabled = true;
        private boolean elIgnored;
        private boolean scriptingInvalid;
        private boolean trimDirectiveWhitespaces;
        private boolean deferredSyntaxAllowedAsLiteral;
        private boolean isXml;
        private boolean staticAccessEnabled = true;
        private String pageCharset = "UTF-8";

        public Builder taglibEnabled(boolean taglibEnabled) {
            this.taglibEnabled = taglibEnabled;
            return this;
        }

        public Builder development(boolean development) {
            this.development = development;
            return this;
        }

        public Builder maxTldBytes(int maxTldBytes) {
            this.maxTldBytes = maxTldBytes;
            return this;
        }

        public Builder maxTags(int maxTags) {
            this.maxTags = maxTags;
            return this;
        }

        public Builder maxTagDepth(int maxTagDepth) {
            this.maxTagDepth = maxTagDepth;
            return this;
        }

        public Builder maxBodyBytes(int maxBodyBytes) {
            this.maxBodyBytes = maxBodyBytes;
            return this;
        }

        public Builder maxExpressionLength(int maxExpressionLength) {
            this.maxExpressionLength = maxExpressionLength;
            return this;
        }

        public Builder uriAliases(Map<String, String> uriAliases) {
            this.uriAliases = uriAliases == null ? Map.of() : uriAliases;
            return this;
        }

        public Builder deferredEnabled(boolean deferredEnabled) {
            this.deferredEnabled = deferredEnabled;
            return this;
        }

        public Builder elIgnored(boolean elIgnored) {
            this.elIgnored = elIgnored;
            return this;
        }

        public Builder scriptingInvalid(boolean scriptingInvalid) {
            this.scriptingInvalid = scriptingInvalid;
            return this;
        }

        public Builder trimDirectiveWhitespaces(boolean trimDirectiveWhitespaces) {
            this.trimDirectiveWhitespaces = trimDirectiveWhitespaces;
            return this;
        }

        public Builder isXml(boolean isXml) {
            this.isXml = isXml;
            return this;
        }

        public Builder deferredSyntaxAllowedAsLiteral(boolean deferredSyntaxAllowedAsLiteral) {
            this.deferredSyntaxAllowedAsLiteral = deferredSyntaxAllowedAsLiteral;
            return this;
        }

        public Builder staticAccessEnabled(boolean staticAccessEnabled) {
            this.staticAccessEnabled = staticAccessEnabled;
            return this;
        }

        public Builder pageCharset(String pageCharset) {
            this.pageCharset = pageCharset;
            return this;
        }

        public JspOptions build() {
            return new JspOptions(this);
        }
    }
}
