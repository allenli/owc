package com.openweb.owc.jsp;

import java.util.ArrayList;
import java.util.List;

/**
 * web.xml {@code <jsp-config><jsp-property-group>} 的 URL 作用域 JSP 选项（2026-12-25；2026-12-26 补全）。
 *
 * <p>支持 {@code url-pattern}（多个）、{@code el-ignored}、{@code scripting-invalid}、{@code page-encoding}、
 * {@code trim-directive-whitespaces}、{@code include-prelude}/{@code include-coda}、{@code is-xml}。</p>
 *
 * <p>合并（多个 group 命中同一 JSP，按 web.xml 声明顺序）：布尔项取 OR；{@code page-encoding} 取第一个非空；
 * prelude/coda 按声明顺序累加（prelude 在全页前、coda 在全页后）。</p>
 */
public record JspPropertyGroup(List<String> urlPatterns, boolean elIgnored, boolean scriptingInvalid,
                               String pageEncoding, boolean trimDirectiveWhitespaces,
                               List<String> includePreludes, List<String> includeCodas, boolean isXml,
                               boolean deferredSyntaxAllowedAsLiteral, boolean isXmlSpecified) {

    public JspPropertyGroup {
        urlPatterns = urlPatterns == null ? List.of() : List.copyOf(urlPatterns);
        pageEncoding = pageEncoding == null ? "" : pageEncoding.trim();
        includePreludes = includePreludes == null ? List.of() : List.copyOf(includePreludes);
        includeCodas = includeCodas == null ? List.of() : List.copyOf(includeCodas);
    }

    /** 兼容旧构造（2026-12-25 的四个字段）。 */
    public JspPropertyGroup(List<String> urlPatterns, boolean elIgnored, boolean scriptingInvalid,
                            String pageEncoding) {
        this(urlPatterns, elIgnored, scriptingInvalid, pageEncoding, false, List.of(), List.of(), false, false);
    }

    /** 兼容构造（2026-12-26 的八个字段；deferredSyntaxAllowedAsLiteral 默认 false）。 */
    public JspPropertyGroup(List<String> urlPatterns, boolean elIgnored, boolean scriptingInvalid,
                            String pageEncoding, boolean trimDirectiveWhitespaces,
                            List<String> includePreludes, List<String> includeCodas, boolean isXml) {
        this(urlPatterns, elIgnored, scriptingInvalid, pageEncoding, trimDirectiveWhitespaces,
                includePreludes, includeCodas, isXml, false, isXml);
    }

    /** 兼容构造（2026-12-26 的九个字段；is-xml 视为已显式声明 = isXml）。 */
    public JspPropertyGroup(List<String> urlPatterns, boolean elIgnored, boolean scriptingInvalid,
                            String pageEncoding, boolean trimDirectiveWhitespaces,
                            List<String> includePreludes, List<String> includeCodas, boolean isXml,
                            boolean deferredSyntaxAllowedAsLiteral) {
        this(urlPatterns, elIgnored, scriptingInvalid, pageEncoding, trimDirectiveWhitespaces,
                includePreludes, includeCodas, isXml, deferredSyntaxAllowedAsLiteral, isXml);
    }

    /** 该 group 是否匹配上下文内 JSP 路径（Servlet URL 模式语义：{@code /*}、{@code /p/*}、{@code *.jsp}、精确）。 */
    public boolean matches(String path) {
        if (path == null) {
            return false;
        }
        for (String p : urlPatterns) {
            if (matchesPattern(p, path)) {
                return true;
            }
        }
        return false;
    }

    static boolean matchesPattern(String pattern, String path) {
        if (pattern == null || pattern.isEmpty()) {
            return false;
        }
        if ("/*".equals(pattern) || "/".equals(pattern)) {
            return path.startsWith("/");
        }
        if (pattern.endsWith("/*")) {
            String prefix = pattern.substring(0, pattern.length() - 1); // 含尾 /
            String bare = prefix.substring(0, prefix.length() - 1);
            return path.equals(bare) || path.startsWith(prefix);
        }
        if (pattern.startsWith("*.")) {
            int dot = path.lastIndexOf('.');
            return dot >= 0 && path.substring(dot).equals(pattern.substring(1));
        }
        return pattern.equals(path);
    }

    /**
     * 按 JSP 路径解析出有效选项（JSP 3.1 §JSP.6.2）：
     * <ul>
     *   <li>多个 group 匹配时，{@code el-ignored} / {@code scripting-invalid} / {@code trim-directive-whitespaces} /
     *       {@code deferred-syntax-allowed-as-literal} / {@code is-xml} 取<b>最具体匹配</b>的 group 的值
     *       （exact &gt; 最长路径前缀 &gt; 扩展名 &gt; 默认；不是 OR，否则更具体的 group 无法覆盖）；</li>
     *   <li>{@code page-encoding} 取最具体且声明了非空值的 group；</li>
     *   <li>{@code include-prelude}/{@code include-coda} 累加所有匹配 group（声明顺序）。</li>
     * </ul>
     * {@code *.jspx} 始终按 JSP XML 文档语法处理（无需 web.xml 的 is-xml）。
     */
    public static Resolved resolve(JspOptions base, String jspPath, List<JspPropertyGroup> groups) {
        JspOptions b = base == null ? JspOptions.defaults() : base;
        // JSP 3.1 §JSP.6.2：*.jspx 按 JSP XML 文档语法处理（无需 web.xml 的 is-xml）。
        boolean xml = b.isXml() || (jspPath != null
                && jspPath.toLowerCase(java.util.Locale.ROOT).endsWith(".jspx"));
        String encoding = "";
        List<String> preludes = new ArrayList<>();
        List<String> codas = new ArrayList<>();
        JspPropertyGroup best = null;
        int bestSpec = -1;
        int bestEncodingSpec = -1;
        if (groups != null) {
            for (JspPropertyGroup g : groups) {
                if (g == null) {
                    continue;
                }
                int spec = g.matchSpecificity(jspPath);
                if (spec < 0) {
                    continue;
                }
                if (g.pageEncoding() != null && !g.pageEncoding().isBlank() && spec > bestEncodingSpec) {
                    encoding = g.pageEncoding().trim();
                    bestEncodingSpec = spec;
                }
                for (String p : g.includePreludes()) {
                    if (p != null && !p.isBlank()) {
                        preludes.add(p.trim());
                    }
                }
                for (String c : g.includeCodas()) {
                    if (c != null && !c.isBlank()) {
                        codas.add(c.trim());
                    }
                }
                if (spec >= bestSpec) {
                    best = g;
                    bestSpec = spec;
                }
            }
        }
        boolean elIgnored = b.elIgnored();
        boolean scriptingInvalid = b.scriptingInvalid();
        boolean trim = b.trimDirectiveWhitespaces();
        boolean deferred = b.deferredSyntaxAllowedAsLiteral();
        if (best != null) {
            elIgnored = best.elIgnored();
            scriptingInvalid = best.scriptingInvalid();
            trim = best.trimDirectiveWhitespaces();
            deferred = best.deferredSyntaxAllowedAsLiteral();
            // is-xml 显式声明（含 false）覆盖 .jspx 扩展名的 XML 缺省；未声明时只与扩展名/基础值取 OR。
            xml = best.isXmlSpecified() ? best.isXml() : (xml || best.isXml());
        }
        JspOptions eff = b;
        if (elIgnored != b.elIgnored() || scriptingInvalid != b.scriptingInvalid()
                || trim != b.trimDirectiveWhitespaces() || xml != b.isXml()
                || deferred != b.deferredSyntaxAllowedAsLiteral()) {
            eff = b.toBuilder().elIgnored(elIgnored).scriptingInvalid(scriptingInvalid)
                    .trimDirectiveWhitespaces(trim).isXml(xml).deferredSyntaxAllowedAsLiteral(deferred).build();
        }
        return new Resolved(eff, encoding, List.copyOf(preludes), List.copyOf(codas));
    }

    /**
     * 该 group 对给定 JSP 路径的最具体匹配度（Servlet URL 模式语义）；不匹配 → -1。
     * 排序：exact (10000) &gt; 最长路径前缀 (100 + pattern 长度) &gt; 扩展名 (1) &gt; 默认 (0)。
     */
    public int matchSpecificity(String path) {
        if (path == null) {
            return -1;
        }
        int best = -1;
        for (String p : urlPatterns) {
            if (matchesPattern(p, path)) {
                best = Math.max(best, specificity(p));
            }
        }
        return best;
    }

    static int specificity(String pattern) {
        if (pattern == null || pattern.isEmpty()) {
            return -1;
        }
        if ("/*".equals(pattern) || "/".equals(pattern)) {
            return 0;
        }
        if (pattern.startsWith("*.")) {
            return 1;
        }
        if (pattern.endsWith("/*")) {
            return 100 + pattern.length();
        }
        return 10000;
    }

    /**
     * 按 JSP 路径合并匹配的 property-group（多个匹配：{@code el-ignored}/{@code scripting-invalid} 取 OR）。
     * 兼容入口；新代码用 {@link #resolve(JspOptions, String, List)}。
     */
    public static JspOptions effectiveOptions(JspOptions base, String jspPath, List<JspPropertyGroup> groups) {
        if (base == null || groups == null || groups.isEmpty()) {
            return base;
        }
        return resolve(base, jspPath, groups).options();
    }

    /** 解析结果：有效 options + 页面编码 + prelude/coda（上下文内绝对路径，声明顺序）。 */
    public record Resolved(JspOptions options, String pageEncoding, List<String> preludes,
                           List<String> codas) {
        public Resolved {
            pageEncoding = pageEncoding == null ? "" : pageEncoding;
            preludes = preludes == null ? List.of() : List.copyOf(preludes);
            codas = codas == null ? List.of() : List.copyOf(codas);
        }

        public boolean hasFragments() {
            return !preludes.isEmpty() || !codas.isEmpty();
        }
    }
}
