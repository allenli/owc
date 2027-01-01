package com.openweb.owc.container;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import jakarta.servlet.http.MappingMatch;

import com.openweb.owc.servlet.ApplicationContextImpl;
import com.openweb.owc.servlet.UrlPatternSupport;

/**
 * 集中式路由组件：Host → Context → Wrapper 映射。
 *
 * <p>Servlet 6.0 映射规则优先级：context-root("") → exact → 最长 path-prefix("/*") →
 * extension("*.x") → welcome 文件 → default("/")；无匹配 → NOT_FOUND（wrapper == null）。</p>
 */
public final class Mapper {

    private record ContextEntry(String hostName, String contextPath, Context context) {
    }

    private record WrapperEntry(String pattern, Wrapper wrapper) {
    }

    /**
     * JSP property-group URL 模式（2026-12-27）：与 servlet 映射按同一特异性规则竞争路由；
     * 仅对 JSP 页面（.jsp/.jspx）生效，且不影响非 JSP 静态资源。平手时 property-group 优先
     * （JSP 3.1 §JSP.6.2 / TCK identicalMappingTest）。
     */
    private record JspGroupEntry(String pattern, int specificity, Wrapper wrapper) {
    }

    private final Map<String, Host> hosts = new LinkedHashMap<>();
    private String defaultHostName;
    private final List<ContextEntry> contexts = new ArrayList<>();
    private final Map<String, List<WrapperEntry>> wrappers = new HashMap<>();
    private final Map<String, List<JspGroupEntry>> jspGroupWrappers = new HashMap<>();

    public synchronized void addHost(String hostName, Host host) {
        hosts.put(lower(hostName), host);
        if (defaultHostName == null) {
            defaultHostName = hostName;
        }
    }

    public synchronized void setDefaultHost(String hostName) {
        this.defaultHostName = hostName;
    }

    public synchronized Host defaultHost() {
        Host host = hosts.get(lower(defaultHostName));
        if (host == null && !hosts.isEmpty()) {
            host = hosts.values().iterator().next();
        }
        return host;
    }

    public synchronized void addContext(String hostName, String contextPath, Context context) {
        String cp = contextPath == null ? "" : contextPath;
        contexts.add(new ContextEntry(lower(hostName), cp, context));
    }

    public synchronized void addWrapper(String hostName, String contextPath, String pattern, Wrapper wrapper) {
        // P2-5：Mapper 只接受规范 URL 模式（""、"/..."、"*.ext"）；部署兼容归一化（补前导 '/'）只由
        // HostDeployer → UrlPatternSupport.normalizeDeploymentPattern 在部署期完成，路由层不再兜底。
        if (!UrlPatternSupport.isCanonicalPattern(pattern)) {
            throw new IllegalArgumentException("Mapper accepts canonical URL patterns only: " + pattern);
        }
        String key = wrapperKey(hostName, contextPath);
        wrappers.computeIfAbsent(key, k -> new ArrayList<>()).add(new WrapperEntry(pattern, wrapper));
    }

    /**
     * 登记 JSP property-group 的 URL 模式 → JSP Wrapper（2026-12-27）。路由时该模式与 servlet 映射按
     * Servlet URL 模式特异性比较：更具体（或相同）的 property-group 模式使请求由 JSP Servlet 处理
     * （JSP 3.1 §JSP.6.2；TCK configuration/general identical/moreSpecific/mostSpecificMappingTest）。
     */
    public synchronized void addJspPropertyGroupMapping(String hostName, String contextPath, String pattern,
                                                       Wrapper wrapper) {
        if (pattern == null || pattern.isBlank() || wrapper == null) {
            return;
        }
        String key = wrapperKey(hostName, contextPath);
        List<JspGroupEntry> list = jspGroupWrappers.computeIfAbsent(key, k -> new ArrayList<>());
        for (JspGroupEntry e : list) {
            if (e.pattern().equals(pattern) && e.wrapper() == wrapper) {
                return;
            }
        }
        list.add(new JspGroupEntry(pattern, jspPatternSpecificity(pattern), wrapper));
    }

    /** 移除某 Context 及其全部 Wrapper 映射（卸载/重部署）。 */
    public synchronized void removeContext(String hostName, String contextPath) {
        String cp = contextPath == null ? "" : contextPath;
        String h = lower(hostName);
        contexts.removeIf(e -> e.hostName().equals(h) && e.contextPath().equals(cp));
        wrappers.remove(wrapperKey(hostName, cp));
        jspGroupWrappers.remove(wrapperKey(hostName, cp));
    }

    private static String wrapperKey(String hostName, String contextPath) {
        return lower(hostName) + "|" + (contextPath == null ? "" : contextPath);
    }

    private Host resolveHost(String hostName) {
        Host host = hostName == null ? null : hosts.get(lower(hostName));
        if (host == null) {
            host = defaultHost();
        }
        return host;
    }

    /**
     * 路由一个请求路径。
     *
     * @param hostName Host 头中的主机名（可为 null → 默认主机）
     * @param uri      规范化后的请求路径（如 "/app/hello/x"）
     */
    public synchronized MappingResult map(String hostName, String uri) {
        String path = (uri == null || uri.isEmpty()) ? "/" : uri;
        Host host = resolveHost(hostName);
        if (host == null) {
            return new MappingResult(null, null, null, "", path, null, "", "", MappingMatch.DEFAULT, false);
        }
        String hName = lower(host.name());

        // 1. Context：最长前缀匹配（"" 匹配全部）
        ContextEntry best = null;
        for (ContextEntry entry : contexts) {
            if (!entry.hostName().equals(hName)) {
                continue;
            }
            String cp = entry.contextPath();
            boolean matches = cp.isEmpty() || path.equals(cp) || path.startsWith(cp + "/");
            if (matches && (best == null || cp.length() > best.contextPath().length())) {
                best = entry;
            }
        }
        if (best == null) {
            return new MappingResult(host, null, null, "", path, null, "", "", MappingMatch.DEFAULT, false);
        }
        String contextPath = best.contextPath();
        String pathWithin = path.substring(contextPath.length());
        if (pathWithin.isEmpty()) {
            pathWithin = "/";
        }
        Context context = best.context();

        // 2. Wrapper：exact / 最长 prefix / extension；JSP property-group 模式参与同一特异性比较
        MappingResult matched = matchNonDefault(host, context, contextPath, pathWithin);
        MappingResult jspOverride = matchJspPropertyGroup(host, context, contextPath, pathWithin);
        if (jspOverride != null && (matched == null
                || resultSpecificity(jspOverride) >= resultSpecificity(matched))) {
            return jspOverride;
        }
        if (matched != null) {
            return matched;
        }

        // 3. Welcome 文件（仅目录请求：以 "/" 结尾）
        if (pathWithin.endsWith("/")) {
            WrapperEntry defaultEntry = null;
            for (WrapperEntry entry : entries(host, contextPath)) {
                if ("/".equals(entry.pattern())) {
                    defaultEntry = entry;
                    break;
                }
            }
            for (String welcome : context.welcomeFiles()) {
                if (welcome == null || welcome.isEmpty()) {
                    continue;
                }
                String candidate = pathWithin + welcome;
                // 候选 welcome 必须真实存在才参与映射（Tomcat 语义）：否则不存在的 index.jsp 会被 "*.jsp"
                // 扩展映射"抢先"命中 → JspServlet 404，遮住真实存在的 index.html 等静态欢迎页。
                // 三态：1=存在，0=不存在（跳过），-1=未知（无 docBase：按旧行为匹配，但不做默认 Servlet 回退）。
                int state = welcomeResourceState(context, candidate);
                MappingResult w = matchNonDefault(host, context, contextPath, candidate);
                if (state == 0) {
                    // 候选资源不存在：仍允许 exact/prefix 的 servlet 映射欢迎（如 web.xml
                    // <welcome-file>full</welcome-file> → /full servlet），但**不允许 extension 映射**
                    // （*.jsp 等）抢先命中不存在的文件——否则会 404 掉后面真实存在的 index.html。
                    if (w != null && w.mappingMatch() != MappingMatch.EXTENSION) {
                        return new MappingResult(host, context, w.wrapper(), contextPath, w.servletPath(),
                                w.pathInfo(), w.pattern(), w.matchValue(), w.mappingMatch(), true);
                    }
                    continue;
                }
                if (w != null) {
                    return new MappingResult(host, context, w.wrapper(), contextPath, w.servletPath(),
                            w.pathInfo(), w.pattern(), w.matchValue(), w.mappingMatch(), true);
                }
                // 确认存在但无 exact/prefix/extension 映射 → 交给默认 Servlet（静态 welcome，如 index.html）
                if (state == 1 && defaultEntry != null) {
                    return new MappingResult(host, context, defaultEntry.wrapper(), contextPath, candidate, null,
                            "/", "", MappingMatch.DEFAULT, true);
                }
            }
        }

        // 4. Default wrapper ("/")
        for (WrapperEntry entry : entries(host, contextPath)) {
            if ("/".equals(entry.pattern())) {
                return new MappingResult(host, context, entry.wrapper(), contextPath, pathWithin, null,
                        "/", "", MappingMatch.DEFAULT, false);
            }
        }

        // 5. 无匹配
        return new MappingResult(host, context, null, contextPath, pathWithin, null, "",
                "", MappingMatch.DEFAULT, false);
    }

    /**
     * welcome 候选资源在 webapp docBase 中的存在性（Tomcat 的 welcome 解析同样先看资源是否存在）：
     * 1=存在；0=不存在（跳过该候选）；-1=未知（无 docBase/嵌入场景 → 按旧行为，仅按映射匹配）。
     */
    private static int welcomeResourceState(Context context, String candidate) {
        try {
            ApplicationContextImpl sc = context.servletContext();
            java.nio.file.Path docBase = sc == null ? null : sc.docBase();
            if (docBase == null) {
                return -1;
            }
            String rel = candidate.startsWith("/") ? candidate.substring(1) : candidate;
            java.nio.file.Path file = docBase.resolve(rel).normalize();
            if (!file.startsWith(docBase)) {
                return 0;
            }
            return java.nio.file.Files.isRegularFile(file) ? 1 : 0;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private MappingResult matchNonDefault(Host host, Context context, String contextPath, String pathWithin) {
        List<WrapperEntry> es = entries(host, contextPath);

        // exact + context-root
        for (WrapperEntry entry : es) {
            String pattern = entry.pattern();
            if (pattern.isEmpty() && pathWithin.equals("/")) {
                return new MappingResult(host, context, entry.wrapper(), contextPath, "", "/", "",
                        "", MappingMatch.CONTEXT_ROOT, false);
            }
            if (isExact(pattern) && pattern.equals(pathWithin)) {
                // HttpServletMapping#getMatchValue：exact 映射的匹配值去前导 '/'（/TestServlet → TestServlet）。
                String exactMatchValue = pattern.startsWith("/") ? pattern.substring(1) : pattern;
                return new MappingResult(host, context, entry.wrapper(), contextPath, pathWithin, null,
                        pattern, exactMatchValue, MappingMatch.EXACT, false);
            }
        }

        // 最长 path prefix（pattern 以 "/*" 结尾）
        WrapperEntry bestPrefixEntry = null;
        String bestPrefix = null;
        for (WrapperEntry entry : es) {
            String pattern = entry.pattern();
            if (!pattern.endsWith("/*")) {
                continue;
            }
            String prefix = pattern.substring(0, pattern.length() - 2);
            boolean matches = prefix.isEmpty() || pathWithin.equals(prefix) || pathWithin.startsWith(prefix + "/");
            if (matches && (bestPrefixEntry == null || prefix.length() > bestPrefix.length())) {
                bestPrefixEntry = entry;
                bestPrefix = prefix;
            }
        }
        if (bestPrefixEntry != null) {
            String servletPath = bestPrefix;
            String pathInfo;
            if (bestPrefix.isEmpty()) {
                pathInfo = pathWithin;
            } else if (pathWithin.equals(bestPrefix)) {
                pathInfo = null;
            } else {
                pathInfo = pathWithin.substring(bestPrefix.length());
            }
            return new MappingResult(host, context, bestPrefixEntry.wrapper(), contextPath, servletPath,
                    pathInfo, bestPrefixEntry.pattern(), bestPrefix, MappingMatch.PATH, false);
        }

        // extension（pattern 以 "*." 开头）
        for (WrapperEntry entry : es) {
            String pattern = entry.pattern();
            if (!pattern.startsWith("*.")) {
                continue;
            }
            String extension = pattern.substring(1); // ".jsp"
            if (pathWithin.endsWith(extension) && pathWithin.length() > extension.length()) {
                // Extension 映射的 matchValue 是去掉扩展名后的最后一段路径（/a.ts + *.ts → a）。
                int lastSlash = pathWithin.lastIndexOf('/');
                String filename = pathWithin.substring(lastSlash + 1);
                String extMatchValue = filename.length() > extension.length()
                        ? filename.substring(0, filename.length() - extension.length()) : "";
                return new MappingResult(host, context, entry.wrapper(), contextPath, pathWithin, null,
                        pattern, extMatchValue, MappingMatch.EXTENSION, false);
            }
        }
        return null;
    }

    private List<WrapperEntry> entries(Host host, String contextPath) {
        return wrappers.getOrDefault(wrapperKey(host.name(), contextPath), List.of());
    }

    /** property-group 路由结果（仅 .jsp/.jspx 路径）；无匹配 → null。 */
    private MappingResult matchJspPropertyGroup(Host host, Context context, String contextPath,
                                                String pathWithin) {
        String lowerPath = pathWithin.toLowerCase(Locale.ROOT);
        if (!lowerPath.endsWith(".jsp") && !lowerPath.endsWith(".jspx")) {
            return null;
        }
        List<JspGroupEntry> es = jspGroupWrappers.get(wrapperKey(host.name(), contextPath));
        if (es == null || es.isEmpty()) {
            return null;
        }
        JspGroupEntry best = null;
        for (JspGroupEntry e : es) {
            if (!jspPatternMatches(e.pattern(), pathWithin)) {
                continue;
            }
            if (best == null || e.specificity() >= best.specificity()) {
                best = e;
            }
        }
        if (best == null) {
            return null;
        }
        String pattern = best.pattern();
        MappingMatch match;
        String servletPath;
        String pathInfo;
        String matchValue;
        if (pattern.startsWith("*.")) {
            match = MappingMatch.EXTENSION;
            servletPath = pathWithin;
            pathInfo = null;
            int lastSlash = pathWithin.lastIndexOf('/');
            String filename = pathWithin.substring(lastSlash + 1);
            String ext = pattern.substring(1);
            matchValue = filename.length() > ext.length()
                    ? filename.substring(0, filename.length() - ext.length()) : "";
        } else if (pattern.endsWith("/*")) {
            match = MappingMatch.PATH;
            String prefix = pattern.substring(0, pattern.length() - 2);
            servletPath = prefix;
            if (prefix.isEmpty()) {
                pathInfo = pathWithin;
            } else if (pathWithin.equals(prefix)) {
                pathInfo = null;
            } else {
                pathInfo = pathWithin.substring(prefix.length());
            }
            matchValue = prefix;
        } else {
            match = MappingMatch.EXACT;
            servletPath = pathWithin;
            pathInfo = null;
            matchValue = pattern.startsWith("/") ? pattern.substring(1) : pattern;
        }
        return new MappingResult(host, context, best.wrapper(), contextPath, servletPath, pathInfo,
                pattern, matchValue, match, false);
    }

    private static boolean jspPatternMatches(String pattern, String path) {
        if (pattern == null || pattern.isEmpty()) {
            return false;
        }
        if ("/*".equals(pattern) || "/".equals(pattern)) {
            return path.startsWith("/");
        }
        if (pattern.endsWith("/*")) {
            String prefix = pattern.substring(0, pattern.length() - 2);
            return prefix.isEmpty() || path.equals(prefix) || path.startsWith(prefix + "/");
        }
        if (pattern.startsWith("*.")) {
            return path.endsWith(pattern.substring(1)) && path.length() > pattern.length() - 1;
        }
        return pattern.equals(path);
    }

    /** 与 JspPropertyGroup.specificity 一致：exact (10000) > 最长路径前缀 (100+len) > 扩展名 (1) > 默认 (0)。 */
    private static int jspPatternSpecificity(String pattern) {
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

    private static int resultSpecificity(MappingResult m) {
        if (m == null || m.pattern() == null) {
            return -1;
        }
        if (m.mappingMatch() == MappingMatch.EXACT || m.mappingMatch() == MappingMatch.CONTEXT_ROOT) {
            return 10000;
        }
        if (m.mappingMatch() == MappingMatch.PATH) {
            return 100 + m.pattern().length();
        }
        if (m.mappingMatch() == MappingMatch.EXTENSION) {
            return 1;
        }
        return 0;
    }

    private static boolean isExact(String pattern) {
        return UrlPatternSupport.kindOf(pattern) == UrlPatternSupport.Kind.EXACT;
    }

    private static String lower(String s) {
        if (s == null) {
            return "";
        }
        // 2026-12-26 性能优化：已全为 ASCII 小写（无 A-Z、无 >127）时直接返回原串（与 toLowerCase(ROOT) 相同）
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'A' && c <= 'Z') || c >= 0x80) {
                return s.toLowerCase(Locale.ROOT);
            }
        }
        return s;
    }
}
