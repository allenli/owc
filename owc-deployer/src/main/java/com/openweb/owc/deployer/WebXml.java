package com.openweb.owc.deployer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.MultipartConfigElement;

/**
 * web.xml / web-fragment.xml 的部署描述模型（只表达部署所需结构，不求完整 XSD 校验）。
 */
public final class WebXml {

    /** servlet 定义。 */
    public static final class ServletDef {
        private String name;
        private String className;
        /** {@code <jsp-file>}：无 servlet-class 时映射到 JSP servlet（Servlet 6.0 §13.2）。 */
        private String jspFile;
        private final Map<String, String> initParams = new LinkedHashMap<>();
        private int loadOnStartup = -1;
        private boolean asyncSupported;
        private final Set<String> mappings = new LinkedHashSet<>();
        private final Map<String, String> roleRefs = new LinkedHashMap<>();
        private String runAsRole;
        private MultipartConfigElement multipartConfig;

        public MultipartConfigElement getMultipartConfig() {
            return multipartConfig;
        }

        /** {@code <security-role-ref>}：role-name → role-link（2026-12-25）。 */
        public Map<String, String> getRoleRefs() {
            return roleRefs;
        }

        public void addRoleRef(String roleName, String roleLink) {
            if (roleName != null && !roleName.isBlank()) {
                roleRefs.put(roleName.trim(), roleLink == null ? "" : roleLink.trim());
            }
        }

        /** {@code <run-as><role-name>}（2026-12-26）：Servlet 运行身份角色；null → 不启用。 */
        public String getRunAsRole() {
            return runAsRole;
        }

        public void setRunAsRole(String runAsRole) {
            this.runAsRole = runAsRole == null || runAsRole.isBlank() ? null : runAsRole.trim();
        }

        public void setMultipartConfig(MultipartConfigElement multipartConfig) {
            this.multipartConfig = multipartConfig;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getClassName() {
            return className;
        }

        public void setClassName(String className) {
            this.className = className;
        }

        public String getJspFile() {
            return jspFile;
        }

        public void setJspFile(String jspFile) {
            this.jspFile = jspFile == null || jspFile.isBlank() ? null : jspFile.trim();
        }

        public Map<String, String> getInitParams() {
            return initParams;
        }

        public void addInitParam(String name, String value) {
            // 同一描述符内同名 init-param：首次声明优先（Servlet 6.0 §8.2.3；TCK fragment#initParamTest）。
            initParams.putIfAbsent(name, value);
        }

        public int getLoadOnStartup() {
            return loadOnStartup;
        }

        public void setLoadOnStartup(int loadOnStartup) {
            this.loadOnStartup = loadOnStartup;
        }

        public boolean isAsyncSupported() {
            return asyncSupported;
        }

        public void setAsyncSupported(boolean asyncSupported) {
            this.asyncSupported = asyncSupported;
        }

        public Set<String> getMappings() {
            return mappings;
        }

        public void addMapping(String pattern) {
            mappings.add(pattern);
        }
    }

    /** filter 定义（url-pattern 与 servlet-name 两种映射）。 */
    public static final class FilterDef {
        public record UrlMapping(String pattern, EnumSet<DispatcherType> dispatchers) {
        }

        public record NameMapping(String servletName, EnumSet<DispatcherType> dispatchers) {
        }

        private String name;
        private String className;
        private final Map<String, String> initParams = new LinkedHashMap<>();
        private boolean asyncSupported;
        private final List<UrlMapping> urlMappings = new ArrayList<>();
        private final List<NameMapping> nameMappings = new ArrayList<>();

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getClassName() {
            return className;
        }

        public void setClassName(String className) {
            this.className = className;
        }

        public Map<String, String> getInitParams() {
            return initParams;
        }

        public void addInitParam(String name, String value) {
            // 同一描述符内同名 init-param：首次声明优先（Servlet 6.0 §8.2.3；TCK fragment#initParamTest）。
            initParams.putIfAbsent(name, value);
        }

        public boolean isAsyncSupported() {
            return asyncSupported;
        }

        public void setAsyncSupported(boolean asyncSupported) {
            this.asyncSupported = asyncSupported;
        }

        public List<UrlMapping> getUrlMappings() {
            return urlMappings;
        }

        public List<NameMapping> getNameMappings() {
            return nameMappings;
        }

        public void addUrlMapping(String pattern, EnumSet<DispatcherType> dispatchers) {
            urlMappings.add(new UrlMapping(pattern, dispatchers));
        }

        public void addNameMapping(String servletName, EnumSet<DispatcherType> dispatchers) {
            nameMappings.add(new NameMapping(servletName, dispatchers));
        }
    }

    /** 错误页定义（错误码或异常类型二选一）。 */
    public static final class ErrorPageDef {
        private Integer errorCode;
        private String exceptionType;
        private String location;

        public Integer getErrorCode() {
            return errorCode;
        }

        public void setErrorCode(Integer errorCode) {
            this.errorCode = errorCode;
        }

        public String getExceptionType() {
            return exceptionType;
        }

        public void setExceptionType(String exceptionType) {
            this.exceptionType = exceptionType;
        }

        public String getLocation() {
            return location;
        }

        public void setLocation(String location) {
            this.location = location;
        }
    }

    /** web.xml {@code <jsp-config><taglib>} 映射项（taglib-uri → taglib-location）。 */
    public record JspTaglib(String uri, String location) {
    }

    /** web.xml {@code <jsp-config><jsp-property-group>} 定义（2026-12-25）。 */
    public static final class JspPropertyGroupDef {
        private final List<String> urlPatterns = new ArrayList<>();
        private boolean elIgnored;
        private boolean scriptingInvalid;
        private String pageEncoding = "";
        private boolean trimDirectiveWhitespaces;
        private final List<String> includePreludes = new ArrayList<>();
        private final List<String> includeCodas = new ArrayList<>();
        private boolean isXml;
        private boolean xmlSpecified;
        private boolean deferredSyntaxAllowedAsLiteral;

        public List<String> getUrlPatterns() {
            return urlPatterns;
        }

        public void addUrlPattern(String pattern) {
            if (pattern != null && !pattern.isBlank()) {
                urlPatterns.add(pattern.trim());
            }
        }

        public boolean isElIgnored() {
            return elIgnored;
        }

        public void setElIgnored(boolean elIgnored) {
            this.elIgnored = elIgnored;
        }

        public boolean isScriptingInvalid() {
            return scriptingInvalid;
        }

        public void setScriptingInvalid(boolean scriptingInvalid) {
            this.scriptingInvalid = scriptingInvalid;
        }

        public String getPageEncoding() {
            return pageEncoding;
        }

        public void setPageEncoding(String pageEncoding) {
            this.pageEncoding = pageEncoding == null ? "" : pageEncoding.trim();
        }

        public boolean isTrimDirectiveWhitespaces() {
            return trimDirectiveWhitespaces;
        }

        public void setTrimDirectiveWhitespaces(boolean trimDirectiveWhitespaces) {
            this.trimDirectiveWhitespaces = trimDirectiveWhitespaces;
        }

        public boolean isDeferredSyntaxAllowedAsLiteral() {
            return deferredSyntaxAllowedAsLiteral;
        }

        public void setDeferredSyntaxAllowedAsLiteral(boolean deferredSyntaxAllowedAsLiteral) {
            this.deferredSyntaxAllowedAsLiteral = deferredSyntaxAllowedAsLiteral;
        }

        public List<String> getIncludePreludes() {
            return includePreludes;
        }

        public void addIncludePrelude(String path) {
            if (path != null && !path.isBlank()) {
                includePreludes.add(path.trim());
            }
        }

        public List<String> getIncludeCodas() {
            return includeCodas;
        }

        public void addIncludeCoda(String path) {
            if (path != null && !path.isBlank()) {
                includeCodas.add(path.trim());
            }
        }

        public boolean isXml() {
            return isXml;
        }

        public void setXml(boolean isXml) {
            this.isXml = isXml;
            this.xmlSpecified = true;
        }

        /** 是否在 web.xml 中显式声明了 {@code <is-xml>}（区分 false 与未声明；.jspx 缺省为 XML）。 */
        public boolean isXmlSpecified() {
            return xmlSpecified;
        }
    }

    /** web.xml {@code <security-constraint>} 定义（OWC-DESIGN-014，2026-12-25）。 */
    public static final class SecurityConstraintDef {
        private final List<String> urlPatterns = new ArrayList<>();
        private final List<String> httpMethods = new ArrayList<>();
        private final List<String> httpMethodOmissions = new ArrayList<>();
        private final List<String> roles = new ArrayList<>();
        private boolean authConstrained;
        private String transportGuarantee = "NONE";

        public List<String> getUrlPatterns() {
            return urlPatterns;
        }

        public void addUrlPattern(String pattern) {
            if (pattern != null && !pattern.isEmpty()) {
                urlPatterns.add(pattern.trim());
            }
        }

        public List<String> getHttpMethods() {
            return httpMethods;
        }

        public void addHttpMethod(String method) {
            if (method != null && !method.isEmpty()) {
                httpMethods.add(method.trim());
            }
        }

        public List<String> getHttpMethodOmissions() {
            return httpMethodOmissions;
        }

        public void addHttpMethodOmission(String method) {
            if (method != null && !method.isEmpty()) {
                httpMethodOmissions.add(method.trim());
            }
        }

        public List<String> getRoles() {
            return roles;
        }

        public void addRole(String role) {
            if (role != null && !role.isEmpty()) {
                roles.add(role.trim());
            }
        }

        public boolean isAuthConstrained() {
            return authConstrained;
        }

        public void setAuthConstrained(boolean authConstrained) {
            this.authConstrained = authConstrained;
        }

        public String getTransportGuarantee() {
            return transportGuarantee;
        }

        public void setTransportGuarantee(String transportGuarantee) {
            if (transportGuarantee != null && !transportGuarantee.trim().isEmpty()) {
                this.transportGuarantee = transportGuarantee.trim();
            }
        }
    }

    /** web.xml {@code <login-config>} 定义（auth-method + realm-name + FORM 的 form-login-config）。 */
    public static final class LoginConfigDef {
        private String authMethod = "";
        private String realmName = "";
        private String formLoginPage = "";
        private String formErrorPage = "";

        public String getAuthMethod() {
            return authMethod;
        }

        public void setAuthMethod(String authMethod) {
            this.authMethod = authMethod == null ? "" : authMethod.trim();
        }

        public String getRealmName() {
            return realmName;
        }

        public void setRealmName(String realmName) {
            this.realmName = realmName == null ? "" : realmName.trim();
        }

        public String getFormLoginPage() {
            return formLoginPage;
        }

        public void setFormLoginPage(String formLoginPage) {
            this.formLoginPage = formLoginPage == null ? "" : formLoginPage.trim();
        }

        public String getFormErrorPage() {
            return formErrorPage;
        }

        public void setFormErrorPage(String formErrorPage) {
            this.formErrorPage = formErrorPage == null ? "" : formErrorPage.trim();
        }
    }

    /**
     * web.xml {@code <session-config><cookie-config>} 定义（2026-12-26 R6 审查 M13）：
     * name / domain / path / comment / http-only / secure / max-age。
     */
    public static final class CookieConfigDef {
        private String name;
        private String domain;
        private String path;
        private String comment;
        private Boolean httpOnly;
        private Boolean secure;
        private Integer maxAge;

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getDomain() {
            return domain;
        }

        public void setDomain(String domain) {
            this.domain = domain;
        }

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public String getComment() {
            return comment;
        }

        public void setComment(String comment) {
            this.comment = comment;
        }

        public Boolean getHttpOnly() {
            return httpOnly;
        }

        public void setHttpOnly(Boolean httpOnly) {
            this.httpOnly = httpOnly;
        }

        public Boolean getSecure() {
            return secure;
        }

        public void setSecure(Boolean secure) {
            this.secure = secure;
        }

        public Integer getMaxAge() {
            return maxAge;
        }

        public void setMaxAge(Integer maxAge) {
            this.maxAge = maxAge;
        }
    }

    private String displayName = "";
    /** 主 web.xml 根元素的 {@code version}（如 "5.0"；null = 未声明 → 容器默认 6.0）。 */
    private String version;
    /** {@code <default-context-path>}（Servlet 6.0；null = 未声明 → 按 WAR/目录名）。 */
    private String defaultContextPath;
    /** {@code <mime-mapping>}：扩展名 → MIME 类型（主 web.xml 优先）。 */
    private final Map<String, String> mimeMappings = new LinkedHashMap<>();
    /** 部署期计算：absolute-ordering 排除的片段 JAR（其内注解不扫描；不参与描述符合并）。 */
    private final List<Path> annotationExcludedJars = new ArrayList<>();
    private boolean metadataComplete;
    // ---- web-fragment 标识 / <ordering> / <absolute-ordering>（Servlet 6.0 §8.2.3） ----
    private boolean fragment;
    private String fragmentName;
    private final List<String> beforeNames = new ArrayList<>();
    private final List<String> afterNames = new ArrayList<>();
    private boolean beforeOthers;
    private boolean afterOthers;
    private boolean absoluteOrderingPresent;
    private final List<String> absoluteOrdering = new ArrayList<>();
    /** absolute-ordering 中 <others/> 的哨兵（保留它出现的位置）。 */
    public static final String ABSOLUTE_OTHERS = "<others>";
    private final Map<String, String> contextParams = new LinkedHashMap<>();
    private final List<String> listeners = new ArrayList<>();
    private final Map<String, ServletDef> servlets = new LinkedHashMap<>();
    private final Map<String, FilterDef> filters = new LinkedHashMap<>();
    private final List<String> welcomeFiles = new ArrayList<>();
    private final List<ErrorPageDef> errorPages = new ArrayList<>();
    private final List<JspTaglib> jspTaglibs = new ArrayList<>();
    private final List<JspPropertyGroupDef> jspPropertyGroups = new ArrayList<>();
    private Integer sessionTimeoutMinutes;
    /** {@code <request-character-encoding>}（Servlet 4.0+；R8 S-20；null = 未声明）。 */
    private String requestCharacterEncoding;
    /** {@code <response-character-encoding>}（Servlet 4.0+；R8 S-20；null = 未声明）。 */
    private String responseCharacterEncoding;
    /** {@code <session-config><cookie-config>}（2026-12-26 R6 审查 M13；null = 未声明，沿用默认值）。 */
    private CookieConfigDef cookieConfig;
    /** {@code <deny-uncovered-http-methods/>}（2026-12-26 R6 审查 M3）。 */
    private boolean denyUncoveredHttpMethods;
    private final List<SecurityConstraintDef> securityConstraints = new ArrayList<>();
    private LoginConfigDef loginConfig;
    private final List<String> securityRoles = new ArrayList<>();

    public List<SecurityConstraintDef> getSecurityConstraints() {
        return securityConstraints;
    }

    public void addSecurityConstraint(SecurityConstraintDef def) {
        if (def != null) {
            securityConstraints.add(def);
        }
    }

    public LoginConfigDef getLoginConfig() {
        return loginConfig;
    }

    public void setLoginConfig(LoginConfigDef loginConfig) {
        this.loginConfig = loginConfig;
    }

    public List<String> getSecurityRoles() {
        return securityRoles;
    }

    public void addSecurityRole(String role) {
        if (role != null && !role.isEmpty() && !securityRoles.contains(role)) {
            securityRoles.add(role);
        }
    }

    /**
     * Servlet 2.3 及更早（JSP 1.2 语义）的部署描述符：{@code isELIgnored} 缺省值为 true
     * （JSP 3.1 Table JSP.3-1：web.xml 版本 &lt; 2.4 → EL 缺省被忽略）。
     */
    private boolean legacyJsp12;

    public boolean isLegacyJsp12() {
        return legacyJsp12;
    }

    public void setLegacyJsp12(boolean legacyJsp12) {
        this.legacyJsp12 = legacyJsp12;
    }

    /** {@code <jsp-config><taglib>} 映射（按声明顺序；由 JspServlet 的 TldScanner 使用）。 */
    public List<JspTaglib> getJspTaglibs() {
        return jspTaglibs;
    }

    public void addJspTaglib(String uri, String location) {
        if (uri != null && !uri.isEmpty() && location != null && !location.isEmpty()) {
            jspTaglibs.add(new JspTaglib(uri, location));
        }
    }

    /** {@code <jsp-config><jsp-property-group>}（2026-12-25；由 JspServlet 按 JSP 路径匹配）。 */
    public List<JspPropertyGroupDef> getJspPropertyGroups() {
        return jspPropertyGroups;
    }

    public void addJspPropertyGroup(JspPropertyGroupDef def) {
        if (def != null && !def.getUrlPatterns().isEmpty()) {
            jspPropertyGroups.add(def);
        }
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        if (displayName != null && !displayName.isEmpty()) {
            this.displayName = displayName;
        }
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        if (version != null && !version.isBlank()) {
            this.version = version.trim();
        }
    }

    public String getDefaultContextPath() {
        return defaultContextPath;
    }

    public void setDefaultContextPath(String defaultContextPath) {
        if (defaultContextPath != null && !defaultContextPath.isBlank()) {
            this.defaultContextPath = defaultContextPath.trim();
        }
    }

    public Map<String, String> getMimeMappings() {
        return mimeMappings;
    }

    public void addMimeMapping(String extension, String mimeType) {
        if (extension != null && !extension.isBlank() && mimeType != null && !mimeType.isBlank()) {
            String ext = extension.trim();
            while (ext.startsWith(".")) {
                ext = ext.substring(1);
            }
            if (!ext.isEmpty()) {
                mimeMappings.put(ext, mimeType.trim());
            }
        }
    }

    public List<Path> getAnnotationExcludedJars() {
        return annotationExcludedJars;
    }

    public void addAnnotationExcludedJar(Path jar) {
        if (jar != null) {
            annotationExcludedJars.add(jar);
        }
    }

    public boolean isMetadataComplete() {
        return metadataComplete;
    }

    public void setMetadataComplete(boolean metadataComplete) {
        this.metadataComplete = metadataComplete;
    }

    public Map<String, String> getContextParams() {
        return contextParams;
    }

    public void addContextParam(String name, String value) {
        contextParams.put(name, value);
    }

    public List<String> getListeners() {
        return listeners;
    }

    public void addListener(String className) {
        if (className != null && !listeners.contains(className)) {
            listeners.add(className);
        }
    }

    public Map<String, ServletDef> getServlets() {
        return servlets;
    }

    public ServletDef servlet(String name) {
        ServletDef def = servlets.get(name);
        if (def == null) {
            def = new ServletDef();
            def.setName(name);
            servlets.put(name, def);
        }
        return def;
    }

    public void addServlet(ServletDef def) {
        if (def.getName() != null) {
            servlets.put(def.getName(), def);
        }
    }

    public Map<String, FilterDef> getFilters() {
        return filters;
    }

    public FilterDef filter(String name) {
        FilterDef def = filters.get(name);
        if (def == null) {
            def = new FilterDef();
            def.setName(name);
            filters.put(name, def);
        }
        return def;
    }

    public void addFilter(FilterDef def) {
        if (def.getName() != null) {
            filters.put(def.getName(), def);
        }
    }

    public List<String> getWelcomeFiles() {
        return welcomeFiles;
    }

    public void addWelcomeFile(String file) {
        if (file != null && !file.isEmpty() && !welcomeFiles.contains(file)) {
            welcomeFiles.add(file);
        }
    }

    public List<ErrorPageDef> getErrorPages() {
        return errorPages;
    }

    public void addErrorPage(ErrorPageDef def) {
        errorPages.add(def);
    }

    public Integer getSessionTimeoutMinutes() {
        return sessionTimeoutMinutes;
    }

    public void setSessionTimeoutMinutes(Integer sessionTimeoutMinutes) {
        this.sessionTimeoutMinutes = sessionTimeoutMinutes;
    }

    public String getRequestCharacterEncoding() {
        return requestCharacterEncoding;
    }

    public void setRequestCharacterEncoding(String requestCharacterEncoding) {
        this.requestCharacterEncoding = requestCharacterEncoding;
    }

    public String getResponseCharacterEncoding() {
        return responseCharacterEncoding;
    }

    public void setResponseCharacterEncoding(String responseCharacterEncoding) {
        this.responseCharacterEncoding = responseCharacterEncoding;
    }

    public CookieConfigDef getCookieConfig() {
        return cookieConfig;
    }

    public void setCookieConfig(CookieConfigDef cookieConfig) {
        this.cookieConfig = cookieConfig;
    }

    public boolean isFragment() {
        return fragment;
    }

    public void setFragment(boolean fragment) {
        this.fragment = fragment;
    }

    public String getFragmentName() {
        return fragmentName;
    }

    public void setFragmentName(String fragmentName) {
        this.fragmentName = fragmentName == null || fragmentName.isBlank() ? null : fragmentName.trim();
    }

    public List<String> getBeforeNames() {
        return beforeNames;
    }

    public List<String> getAfterNames() {
        return afterNames;
    }

    public void addBeforeName(String name) {
        if (name != null && !name.isBlank()) {
            beforeNames.add(name.trim());
        }
    }

    public void addAfterName(String name) {
        if (name != null && !name.isBlank()) {
            afterNames.add(name.trim());
        }
    }

    public boolean isBeforeOthers() {
        return beforeOthers;
    }

    public void setBeforeOthers(boolean beforeOthers) {
        this.beforeOthers = beforeOthers;
    }

    public boolean isAfterOthers() {
        return afterOthers;
    }

    public void setAfterOthers(boolean afterOthers) {
        this.afterOthers = afterOthers;
    }

    public boolean isAbsoluteOrderingPresent() {
        return absoluteOrderingPresent;
    }

    public void markAbsoluteOrderingPresent() {
        this.absoluteOrderingPresent = true;
    }

    public List<String> getAbsoluteOrdering() {
        return absoluteOrdering;
    }

    public void addAbsoluteOrderingName(String name) {
        if (name != null && !name.isBlank()) {
            absoluteOrdering.add(name.trim());
        }
    }

    public void addAbsoluteOrderingOthers() {
        absoluteOrdering.add(ABSOLUTE_OTHERS);
    }

    public boolean isDenyUncoveredHttpMethods() {
        return denyUncoveredHttpMethods;
    }

    public void setDenyUncoveredHttpMethods(boolean denyUncoveredHttpMethods) {
        this.denyUncoveredHttpMethods = denyUncoveredHttpMethods;
    }

    /**
     * 合并另一个描述符（web-fragment 或 web.xml）。
     *
     * @param other    被合并方
     * @param override true 表示同名的 servlet/filter/context-param 以 other 覆盖当前值
     */
    public void merge(WebXml other, boolean override) {
        if (other == null) {
            return;
        }
        if (displayName.isEmpty() && !other.displayName.isEmpty()) {
            displayName = other.displayName;
        }
        if (override) {
            metadataComplete = other.metadataComplete;
            // 主 web.xml 的版本语义（2.3 → JSP 1.2 el-ignored 缺省 true）随合并保留。
            legacyJsp12 = other.legacyJsp12;
            if (other.version != null) {
                version = other.version;
            }
            if (other.defaultContextPath != null) {
                defaultContextPath = other.defaultContextPath;
            }
        }
        other.mimeMappings.forEach((ext, type) -> {
            if (override) {
                mimeMappings.put(ext, type);
            } else {
                mimeMappings.putIfAbsent(ext, type);
            }
        });
        other.contextParams.forEach((k, v) -> {
            if (override) {
                contextParams.put(k, v);
            } else {
                contextParams.putIfAbsent(k, v);
            }
        });
        for (String listener : other.listeners) {
            addListener(listener);
        }
        for (ServletDef def : other.servlets.values()) {
            ServletDef existing = servlets.get(def.getName());
            if (existing == null) {
                servlets.put(def.getName(), def);
                continue;
            }
            boolean existingFull = existing.getClassName() != null || existing.getJspFile() != null;
            boolean defFull = def.getClassName() != null || def.getJspFile() != null;
            if (override) {
                // 主 web.xml 的 servlet 定义优先：servlet-class / jsp-file 以主描述符为准；
                // 但片段中的 init-param 仍参与合并（主 web.xml 同名参数优先，Servlet §8.2.3）。
                // 片段里同名的 servlet-mapping 随片段定义一起被覆盖（TCK fragment#addServletURLTest 期望 404）。
                if (existingFull) {
                    for (Map.Entry<String, String> e : existing.getInitParams().entrySet()) {
                        def.getInitParams().putIfAbsent(e.getKey(), e.getValue());
                    }
                }
                servlets.put(def.getName(), def);
            } else if (!existingFull) {
                // 已有条目是仅含 <servlet-mapping> 的占位（先出现映射、后出现定义）：补入定义并继承映射。
                if (defFull) {
                    for (String pattern : existing.getMappings()) {
                        def.addMapping(pattern);
                    }
                    for (Map.Entry<String, String> e : existing.getInitParams().entrySet()) {
                        def.getInitParams().putIfAbsent(e.getKey(), e.getValue());
                    }
                    servlets.put(def.getName(), def);
                } else {
                    for (String pattern : def.getMappings()) {
                        existing.addMapping(pattern);
                    }
                }
            } else if (!defFull) {
                // 后出现的是仅含映射的占位：把映射并入已有定义。
                for (String pattern : def.getMappings()) {
                    existing.addMapping(pattern);
                }
            } else {
                // 多个片段都给出完整定义：先合并顺序优先（保留先出现者）。
                for (Map.Entry<String, String> e : def.getInitParams().entrySet()) {
                    existing.getInitParams().putIfAbsent(e.getKey(), e.getValue());
                }
            }
        }
        for (FilterDef def : other.filters.values()) {
            FilterDef existing = filters.get(def.getName());
            if (existing == null) {
                filters.put(def.getName(), def);
                continue;
            }
            boolean existingFull = existing.getClassName() != null;
            boolean defFull = def.getClassName() != null;
            if (override) {
                // 主 web.xml 的 filter 定义优先；保留片段上的 filter-mapping 与额外 init-param。
                for (FilterDef.UrlMapping m : existing.getUrlMappings()) {
                    def.addUrlMapping(m.pattern(), m.dispatchers());
                }
                for (FilterDef.NameMapping m : existing.getNameMappings()) {
                    def.addNameMapping(m.servletName(), m.dispatchers());
                }
                for (Map.Entry<String, String> e : existing.getInitParams().entrySet()) {
                    def.getInitParams().putIfAbsent(e.getKey(), e.getValue());
                }
                filters.put(def.getName(), def);
            } else if (!existingFull) {
                // 先出现 filter-mapping（占位），后出现 filter 定义：继承占位上的映射并替换占位。
                if (defFull) {
                    for (FilterDef.UrlMapping m : existing.getUrlMappings()) {
                        def.addUrlMapping(m.pattern(), m.dispatchers());
                    }
                    for (FilterDef.NameMapping m : existing.getNameMappings()) {
                        def.addNameMapping(m.servletName(), m.dispatchers());
                    }
                    for (Map.Entry<String, String> e : existing.getInitParams().entrySet()) {
                        def.getInitParams().putIfAbsent(e.getKey(), e.getValue());
                    }
                    filters.put(def.getName(), def);
                } else {
                    for (FilterDef.UrlMapping m : def.getUrlMappings()) {
                        existing.addUrlMapping(m.pattern(), m.dispatchers());
                    }
                    for (FilterDef.NameMapping m : def.getNameMappings()) {
                        existing.addNameMapping(m.servletName(), m.dispatchers());
                    }
                }
            } else if (!defFull) {
                // 后出现的是仅含映射的占位：追加映射。
                for (FilterDef.UrlMapping m : def.getUrlMappings()) {
                    existing.addUrlMapping(m.pattern(), m.dispatchers());
                }
                for (FilterDef.NameMapping m : def.getNameMappings()) {
                    existing.addNameMapping(m.servletName(), m.dispatchers());
                }
            } else {
                // 多个片段都给出完整 filter 定义：保留先出现者，但映射按声明追加。
                for (FilterDef.UrlMapping m : def.getUrlMappings()) {
                    existing.addUrlMapping(m.pattern(), m.dispatchers());
                }
                for (FilterDef.NameMapping m : def.getNameMappings()) {
                    existing.addNameMapping(m.servletName(), m.dispatchers());
                }
            }
        }
        for (String welcome : other.welcomeFiles) {
            addWelcomeFile(welcome);
        }
        if (override || errorPages.isEmpty()) {
            errorPages.addAll(other.errorPages);
        } else {
            // 主 web.xml 先合并：片段的 error-page 仍然追加（主 web.xml 的 error-page 在前，优先匹配）。
            errorPages.addAll(other.errorPages);
        }
        if (other.sessionTimeoutMinutes != null && (override || sessionTimeoutMinutes == null)) {
            sessionTimeoutMinutes = other.sessionTimeoutMinutes;
        }
        // R8 S-20：<request-character-encoding>/<response-character-encoding>（web-fragment 与主 web.xml 合并规则
        // 与 session-timeout 一致：声明了即覆盖）。
        if (other.requestCharacterEncoding != null && (override || requestCharacterEncoding == null)) {
            requestCharacterEncoding = other.requestCharacterEncoding;
        }
        if (other.responseCharacterEncoding != null && (override || responseCharacterEncoding == null)) {
            responseCharacterEncoding = other.responseCharacterEncoding;
        }
        if (other.cookieConfig != null && (override || cookieConfig == null)) {
            cookieConfig = other.cookieConfig;
        }
        if (other.denyUncoveredHttpMethods) {
            denyUncoveredHttpMethods = true;
        }
        for (JspTaglib taglib : other.jspTaglibs) {
            if (!jspTaglibs.contains(taglib)) {
                jspTaglibs.add(taglib);
            }
        }
        for (JspPropertyGroupDef group : other.jspPropertyGroups) {
            if (override || !jspPropertyGroups.contains(group)) {
                jspPropertyGroups.add(group);
            }
        }
        for (SecurityConstraintDef def : other.securityConstraints) {
            if (override || !securityConstraints.contains(def)) {
                securityConstraints.add(def);
            }
        }
        if (other.loginConfig != null && (override || loginConfig == null)) {
            loginConfig = other.loginConfig;
        }
        for (String role : other.securityRoles) {
            addSecurityRole(role);
        }
    }
}
