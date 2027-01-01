package com.openweb.owc.servlet;

/**
 * Servlet URL pattern 的部署兼容归一化 / 规范模式判定 / 分类的唯一来源（P2-5，2026-12-27）。
 *
 * <p><b>职责边界</b>（此前 {@code HostDeployer.normalizeUrlPattern} 与 {@code Mapper} 的
 * exact/prefix/extension 规则、{@code ServletRegistrationImpl.isValidPattern} 各有一套判定）：</p>
 * <ul>
 *   <li><b>部署兼容归一化</b>（{@link #normalizeDeploymentPattern(String)}）：只服务 web.xml 历史遗留的
 *       「不带前导 {@code /} 的 url-pattern」——trim 后，空串 / 已以 {@code /} 开头 / 以 {@code *.} 开头
 *       原样返回，其余补一个前导 {@code /}（TCK compat LeadingSlash：
 *       {@code WithoutLeadingSlashTest} → {@code /WithoutLeadingSlashTest}）。仅部署器
 *       （{@code HostDeployer}）在调用 {@code ServletRegistration.addMapping} / 构建
 *       {@code SecurityConstraint} 前使用；<b>不</b>在 Mapper/路由层再做归一化。</li>
 *   <li><b>规范模式判定</b>（{@link #isCanonicalPattern(String)}）：{@code ServletRegistration.addMapping}
 *       （Servlet 6.0 API）与 {@code FilterRegistration} 的校验，以及 {@code Mapper} 的唯一合法输入；
 *       合法 = {@code ""}（context root）、以 {@code /} 开头、或 {@code *.ext}（长度 &gt; 2 且扩展名中无
 *       {@code /}）。非规范模式（无前导 {@code /} 的 {@code foo}、裸 {@code *}、{@code *.}、{@code *./x} 等）
 *       一律拒绝，<b>不做隐式补 {@code /}</b>（那是部署器的兼容归一化）。</li>
 *   <li><b>分类</b>（{@link #kindOf(String)}）：对规范模式给出 {@code CONTEXT_ROOT ""} /
 *       {@code DEFAULT "/"} / {@code PATH "/*" 或 "/a/*"} / {@code EXTENSION "*.ext"} /
 *       {@code EXACT "/a"}；{@code Mapper} 的匹配优先级与 {@code isExact} 复用该分类，避免各写一套
 *       「是否 exact」判定。</li>
 * </ul>
 *
 * <p>本类只做模式语法判定，不做路由匹配（{@code SecurityConstraint} 的安全约束匹配与 {@code Mapper}
 * 的 servletPath/pathInfo 计算各自的路径语义保持原样，不在本轮合并以免改变 TCK 行为）。</p>
 */
public final class UrlPatternSupport {

    /** 规范 URL 模式类别（Servlet 6.0 §12.2）。 */
    public enum Kind {
        /** {@code ""}：context root（仅 {@code /} 命中）。 */
        CONTEXT_ROOT,
        /** {@code "/"}：默认 servlet。 */
        DEFAULT,
        /** {@code "/*"} 或 {@code "/prefix/*"}：路径前缀。 */
        PATH,
        /** {@code "*.ext"}：扩展名。 */
        EXTENSION,
        /** 其余以 {@code /} 开头的精确路径。 */
        EXACT
    }

    private UrlPatternSupport() {
    }

    /**
     * 部署兼容归一化（web.xml legacy）：trim；空串 / 已以 {@code /} 开头 / 以 {@code *.} 开头原样返回；
     * 其余补一个前导 {@code /}。null → null。
     */
    public static String normalizeDeploymentPattern(String pattern) {
        if (pattern == null) {
            return null;
        }
        String p = pattern.trim();
        if (p.isEmpty() || p.startsWith("/") || p.startsWith("*.")) {
            return p;
        }
        return "/" + p;
    }

    /**
     * 是否规范 URL 模式（{@code ServletRegistration.addMapping} 校验；{@code Mapper} 只接受规范模式）：
     * {@code ""}、以 {@code /} 开头的任意串、或 {@code *.ext}（长度 &gt; 2 且扩展名无 {@code /}）。
     * 注意：无前导 {@code /} 的普通名不合法（部署器兼容归一化后才合法）。
     */
    public static boolean isCanonicalPattern(String pattern) {
        if (pattern == null) {
            return false;
        }
        if (pattern.isEmpty() || pattern.startsWith("/")) {
            return true; // context root / 任一以 '/' 开头的模式（含 "/*"、"/"、"/a/*"）
        }
        return pattern.startsWith("*.") && pattern.length() > 2 && pattern.indexOf('/', 2) < 0;
    }

    /**
     * 规范模式分类；null 或非规范模式 → null。
     */
    public static Kind kindOf(String pattern) {
        if (!isCanonicalPattern(pattern)) {
            return null;
        }
        if (pattern.isEmpty()) {
            return Kind.CONTEXT_ROOT;
        }
        if ("/".equals(pattern)) {
            return Kind.DEFAULT;
        }
        if (pattern.endsWith("/*")) {
            return Kind.PATH;
        }
        if (pattern.startsWith("*.")) {
            return Kind.EXTENSION;
        }
        return Kind.EXACT;
    }
}
