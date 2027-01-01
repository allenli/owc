package com.openweb.owc.deployer;

import java.io.IOException;
import java.nio.file.Files;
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

import com.openweb.owc.classloader.ClassMetadataReader;
import com.openweb.owc.classloader.JarScanner;
import com.openweb.owc.servlet.UrlPatternSupport;

/**
 * 注解扫描（ASM 字节码，不加载类）：发现 @WebServlet / @WebFilter / @WebListener 并合入 WebXml。
 */
public final class AnnotationScanner {

    public static final String WEB_SERVLET = "Ljakarta/servlet/annotation/WebServlet;";
    public static final String WEB_FILTER = "Ljakarta/servlet/annotation/WebFilter;";
    public static final String WEB_LISTENER = "Ljakarta/servlet/annotation/WebListener;";
    private static final String WEB_INIT_PARAM = "Ljakarta/servlet/annotation/WebInitParam;";
    public static final String MULTIPART_CONFIG = "Ljakarta/servlet/annotation/MultipartConfig;";
    /** {@code @ServletSecurity}（Servlet 6.0 §13.4；2026-12-25 认证后续）。 */
    public static final String SERVLET_SECURITY = "Ljakarta/servlet/annotation/ServletSecurity;";
    public static final String HTTP_METHOD_CONSTRAINT = "Ljakarta/servlet/annotation/HttpMethodConstraint;";
    /** JSR-250 {@code @DeclareRoles}（jakarta.annotation.security.DeclareRoles；2026-12-26 第三轮 J）。 */
    public static final String DECLARE_ROLES = "Ljakarta/annotation/security/DeclareRoles;";
    /** Jakarta WebSocket 2.1：{@code @ServerEndpoint}（部署期端点发现/校验；见 {@link #scanWebSocket}）。 */
    public static final String SERVER_ENDPOINT = "Ljakarta/websocket/server/ServerEndpoint;";
    /** Jakarta WebSocket 2.1：{@code ServerApplicationConfig} 实现（部署期端点选择；见 {@link #scanWebSocket}）。 */
    public static final String SERVER_APPLICATION_CONFIG =
            "Ljakarta/websocket/server/ServerApplicationConfig;";

    public record ScannedClass(String className, ClassMetadataReader.ClassInfo info) {
    }

    /**
     * WebSocket WAR 扫描结果（ASM 元数据，不加载类）。
     *
     * @param endpointClasses             带 {@code @ServerEndpoint} 的类名
     * @param applicationConfigClasses    直接实现 {@code ServerApplicationConfig} 的类名
     * @param allClasses                  webapp 中全部类名（WEB-INF/classes + WEB-INF/lib/*.jar）
     */
    public record WebSocketScan(List<String> endpointClasses, List<String> applicationConfigClasses,
                                List<String> allClasses) {
        public WebSocketScan {
            endpointClasses = List.copyOf(endpointClasses);
            applicationConfigClasses = List.copyOf(applicationConfigClasses);
            allClasses = List.copyOf(allClasses);
        }
    }

    private final ClassMetadataReader reader = new ClassMetadataReader();

    /** 扫描 WEB-INF/classes 与 WEB-INF/lib/*.jar 中的组件注解类（使用默认读取预算）。 */
    public List<ScannedClass> scan(Path webappRoot) throws DeployException {
        return scan(webappRoot, new JarScanner.ReadBudget(
                JarScanner.DEFAULT_MAX_TOTAL_BYTES, JarScanner.DEFAULT_MAX_ENTRIES));
    }

    /**
     * 扫描 WEB-INF/classes 与 WEB-INF/lib/*.jar 中的组件注解类（R9-DEPLOY-02：有界读取）。
     *
     * <p>{@code budget} 在本轮所有 class 读取间共享：单条 + 累计字节/条目都受限，超限 → DeployException
     * （不再对嵌套 jar 的每个 {@code .class} 无界 {@code readAllBytes()}）。</p>
     */
    public List<ScannedClass> scan(Path webappRoot, JarScanner.ReadBudget budget) throws DeployException {
        return scan(webappRoot, budget, java.util.Set.of());
    }

    /**
     * 同 {@link #scan(Path, JarScanner.ReadBudget)}，但跳过 {@code excludedJars} 中的 JAR（Servlet 6.0 §8.2.3：
     * 主 web.xml 有 {@code <absolute-ordering>} 且无 {@code <others/>} 时，未列出的片段 JAR 不参与注解扫描）。
     */
    public List<ScannedClass> scan(Path webappRoot, JarScanner.ReadBudget budget, java.util.Set<Path> excludedJars)
            throws DeployException {
        JarScanner.ReadBudget readBudget = budget == null
                ? new JarScanner.ReadBudget(JarScanner.DEFAULT_MAX_TOTAL_BYTES, JarScanner.DEFAULT_MAX_ENTRIES)
                : budget;
        java.util.Set<Path> excluded = normalizeJars(excludedJars);
        List<ScannedClass> result = new ArrayList<>();
        try {
            for (Path file : JarScanner.webInfClassFiles(webappRoot)) {
                ClassMetadataReader.ClassInfo info = reader.read(JarScanner.readFile(file, readBudget));
                if (isComponent(info)) {
                    result.add(new ScannedClass(info.className(), info));
                }
            }
            for (Path jar : JarScanner.webInfLibJars(webappRoot)) {
                if (excluded.contains(jar.toAbsolutePath().normalize())) {
                    continue;
                }
                for (String entry : JarScanner.classEntryNames(jar)) {
                    byte[] bytes = JarScanner.readEntry(jar, entry, readBudget);
                    if (bytes == null) {
                        continue;
                    }
                    ClassMetadataReader.ClassInfo info = reader.read(bytes);
                    if (isComponent(info)) {
                        result.add(new ScannedClass(info.className(), info));
                    }
                }
            }
        } catch (IOException e) {
            throw new DeployException("Annotation scan failed: " + e.getMessage(), e);
        }
        return result;
    }

    /** 列出 webapp 全部类名（供 @HandlesTypes 匹配）。 */
    public List<String> scanAllClassNames(Path webappRoot) throws DeployException {
        return scanAllClassNames(webappRoot, java.util.Set.of());
    }

    /** 同 {@link #scanAllClassNames(Path)}，但跳过 {@code excludedJars}（absolute-ordering 排除的片段 JAR）。 */
    public List<String> scanAllClassNames(Path webappRoot, java.util.Set<Path> excludedJars) throws DeployException {
        java.util.Set<Path> excluded = normalizeJars(excludedJars);
        List<String> names = new ArrayList<>();
        try {
            Path classesRoot = webappRoot.resolve("WEB-INF").resolve("classes");
            for (Path file : JarScanner.webInfClassFiles(webappRoot)) {
                String rel = classesRoot.relativize(file).toString().replace('\\', '/');
                names.add(JarScanner.classNameFromEntry(rel));
            }
            for (Path jar : JarScanner.webInfLibJars(webappRoot)) {
                if (excluded.contains(jar.toAbsolutePath().normalize())) {
                    continue;
                }
                for (String entry : JarScanner.classEntryNames(jar)) {
                    names.add(JarScanner.classNameFromEntry(entry));
                }
            }
        } catch (IOException e) {
            throw new DeployException("Class scan failed: " + e.getMessage(), e);
        }
        return names;
    }

    private static java.util.Set<Path> normalizeJars(java.util.Set<Path> jars) {
        if (jars == null || jars.isEmpty()) {
            return java.util.Set.of();
        }
        java.util.Set<Path> out = new java.util.HashSet<>();
        for (Path jar : jars) {
            if (jar != null) {
                out.add(jar.toAbsolutePath().normalize());
            }
        }
        return out;
    }

    /**
     * WebSocket 2.1 WAR 端点扫描：识别 {@code @ServerEndpoint} 与 {@code ServerApplicationConfig}
     * 实现（WEB-INF/classes 与 WEB-INF/lib/*.jar，包括 web-fragment/SCI 扫描到的全部类）。
     *
     * <p>只读 ASM 元数据，不加载/初始化类。是否真正部署、如何校验由
     * {@code com.openweb.owc.websocket.WsWarDeployer} 在部署期处理（非法端点必须让部署 FAILED）。</p>
     */
    public WebSocketScan scanWebSocket(Path webappRoot, JarScanner.ReadBudget budget) throws DeployException {
        JarScanner.ReadBudget readBudget = budget == null
                ? new JarScanner.ReadBudget(JarScanner.DEFAULT_MAX_TOTAL_BYTES, JarScanner.DEFAULT_MAX_ENTRIES)
                : budget;
        List<String> endpoints = new ArrayList<>();
        List<String> configs = new ArrayList<>();
        List<String> all = new ArrayList<>();
        try {
            for (Path file : JarScanner.webInfClassFiles(webappRoot)) {
                ClassMetadataReader.ClassInfo info = reader.read(JarScanner.readFile(file, readBudget));
                collectWebSocket(info, endpoints, configs, all);
            }
            for (Path jar : JarScanner.webInfLibJars(webappRoot)) {
                for (String entry : JarScanner.classEntryNames(jar)) {
                    byte[] bytes = JarScanner.readEntry(jar, entry, readBudget);
                    if (bytes == null) {
                        continue;
                    }
                    collectWebSocket(reader.read(bytes), endpoints, configs, all);
                }
            }
        } catch (IOException e) {
            throw new DeployException("WebSocket annotation scan failed: " + e.getMessage(), e);
        }
        return new WebSocketScan(endpoints, configs, all);
    }

    private static void collectWebSocket(ClassMetadataReader.ClassInfo info, List<String> endpoints,
                                         List<String> configs, List<String> all) {
        if (info.className() == null || info.className().startsWith("module-info")) {
            return;
        }
        all.add(info.className());
        if (info.hasAnnotation(SERVER_ENDPOINT)) {
            endpoints.add(info.className());
        }
        if (info.interfaces().contains("jakarta.websocket.server.ServerApplicationConfig")) {
            configs.add(info.className());
        }
    }

    private static boolean isComponent(ClassMetadataReader.ClassInfo info) {
        return info.hasAnnotation(WEB_SERVLET) || info.hasAnnotation(WEB_FILTER)
                || info.hasAnnotation(WEB_LISTENER) || info.hasAnnotation(MULTIPART_CONFIG)
                || info.hasAnnotation(SERVLET_SECURITY) || info.hasAnnotation(DECLARE_ROLES);
    }

    /**
     * 把扫描到的注解组件合入 WebXml（web.xml 已声明的同名组件优先，不覆盖）。
     */
    public void applyTo(WebXml web, List<ScannedClass> scanned) {
        if (scanned == null || scanned.isEmpty()) {
            return;
        }
        // Servlet 6.0 §13.4.1：portable deployment descriptor（主 web.xml + web-fragment.xml）中的
        // security-constraint 对其 url-pattern 具有权威性；若其中的 url-pattern 与 @ServletSecurity
        // 所映射的某个 pattern 完全相同（exact match），该 pattern 上的注解必须「no effect」。
        // 必须在下面加入任何注解生成的约束之前快照，否则前一个 @ServletSecurity 生成的约束会被
        // 误当作部署描述符约束而压制后一个注解（annotations 在同一次 applyTo 中按类依次处理）。
        Set<String> descriptorSecurityPatterns = new LinkedHashSet<>();
        for (WebXml.SecurityConstraintDef def : web.getSecurityConstraints()) {
            for (String pattern : def.getUrlPatterns()) {
                // web.xml 遗留「无前导 /」模式在部署期由 HostDeployer 归一化后参与匹配（compat LeadingSlash）；
                // 此处覆盖比较必须用同一归一化结果，否则 DD 约束 "admin/*" 与注解映射 "/admin/*" 不相等 →
                // 注解约束未被 DD 压制，角色并集放宽（Servlet 6.0 §13.4.1）。
                descriptorSecurityPatterns.add(UrlPatternSupport.normalizeDeploymentPattern(pattern));
            }
        }
        for (ScannedClass sc : scanned) {
            ClassMetadataReader.ClassInfo info = sc.info();
            if (info.hasAnnotation(WEB_SERVLET)) {
                if (!web.getServlets().containsKey(servletName(info))) {
                    applyServlet(web, info);
                } else {
                    // web.xml 已声明同名 <servlet>（可能仅含 servlet-class 而无 servlet-mapping，或仅含映射占位）：
                    // 按 Servlet 6.0 §8.2.3 合并注解的 urlPatterns / init-param 等，而不是整体忽略注解
                    // （TCK spec/security/secbasic#test*_anno 依赖）。
                    mergeServlet(web, info);
                }
            }
            if (info.hasAnnotation(MULTIPART_CONFIG)) {
                applyMultipartConfig(web, info);
            }
            if (info.hasAnnotation(WEB_FILTER) && !web.getFilters().containsKey(filterName(info))) {
                applyFilter(web, info);
            }
            if (info.hasAnnotation(WEB_LISTENER)) {
                web.addListener(info.className());
            }
            if (info.hasAnnotation(SERVLET_SECURITY)) {
                applyServletSecurity(web, info, descriptorSecurityPatterns);
            }
            if (info.hasAnnotation(DECLARE_ROLES)) {
                applyDeclareRoles(web, info);
            }
        }
    }

    /**
     * JSR-250 {@code @DeclareRoles} → 合并进 WebXml 的安全角色集合（与 {@code <security-role>} 等价，
     * 去重）。仅当未设置 {@code metadata-complete="true"} 时由 {@link HostDeployer} 调用
     * {@link #applyTo}；因此 metadata-complete 下不会扫描该注解（与其它部署注解一致）。
     * 运行时由 HostDeployer 写入 {@code StandardContext.addSecurityRole}。
     */
    private void applyDeclareRoles(WebXml web, ClassMetadataReader.ClassInfo info) {
        ClassMetadataReader.AnnotationData data = info.annotation(DECLARE_ROLES);
        if (data == null) {
            return;
        }
        for (String role : strList(data, "value")) {
            if (role != null && !role.isBlank()) {
                web.addSecurityRole(role.trim());
            }
        }
    }

    // ------------------------------------------------------------------
    // @ServletSecurity / @HttpConstraint / @HttpMethodConstraint（2026-12-25）
    // ------------------------------------------------------------------

    /**
     * 把类上的 {@code @ServletSecurity} 转成等价的 {@code <security-constraint>}（加到使用该类作为
     * servlet-class 的 ServletDef 的全部 URL 映射上）：
     * <ul>
     *   <li>类级 {@code value()}（@HttpConstraint）→ 应用于未被 {@code httpMethodConstraints} 点名的 HTTP 方法
     *       （用 http-method-omission 表达）；默认 {@code @HttpConstraint} = DENY（无角色 → 拒绝访问）；</li>
     *   <li>每个 {@code @HttpMethodConstraint} → 一条带 http-method 的约束；</li>
     *   <li>{@code rolesAllowed} 非空 → 允许这些角色；为空且 {@code emptyRoleSemantic=PERMIT} → 不要求认证；
     *       否则 DENY（auth-constrint 但无角色）；{@code transportGuarantee} 映射到 user-data-constraint。</li>
     * </ul>
     */
    private void applyServletSecurity(WebXml web, ClassMetadataReader.ClassInfo info,
            Set<String> descriptorSecurityPatterns) {
        ClassMetadataReader.AnnotationData ss = info.annotation(SERVLET_SECURITY);
        if (ss == null) {
            return;
        }
        Map<String, Object> base = asMap(ss.values().get("value"));
        List<Map<String, Object>> methodConstraints = asMapList(ss.values().get("httpMethodConstraints"));
        List<String> methods = new ArrayList<>();
        for (Map<String, Object> mc : methodConstraints) {
            String m = strFromMap(mc, "value");
            if (m != null && !m.isBlank()) {
                methods.add(m.trim());
            }
        }
        // Servlet 6.0 §13.8.4 case 3：@ServletSecurity 的 @HttpConstraint 全为默认值（emptyRoleSemantic=PERMIT、
        // 无 rolesAllowed、transportGuarantee=NONE）且至少有一个非默认的 @HttpMethodConstraint 时，
        // 未被 @HttpMethodConstraint 点名的 HTTP 方法属于「uncovered」——不能生成覆盖它们的 base 约束，
        // 否则 deny-uncovered-http-methods 无法拒绝（TCK denyUncovered#testPartialDDServlet）。
        boolean baseAllDefaults = strListFromMap(base, "rolesAllowed").isEmpty()
                && (strFromMap(base, "emptyRoleSemantic") == null
                    || "PERMIT".equalsIgnoreCase(strFromMap(base, "emptyRoleSemantic")))
                && (strFromMap(base, "transportGuarantee") == null
                    || "NONE".equalsIgnoreCase(strFromMap(base, "transportGuarantee")));
        boolean hasNonDefaultMethodConstraint = false;
        for (Map<String, Object> mc : methodConstraints) {
            String m = strFromMap(mc, "value");
            if (m == null || m.isBlank()) {
                continue;
            }
            String mcTransport = strFromMap(mc, "transportGuarantee");
            String mcEmpty = strFromMap(mc, "emptyRoleSemantic");
            boolean nonDefault = !strListFromMap(mc, "rolesAllowed").isEmpty()
                    || "DENY".equalsIgnoreCase(mcEmpty)
                    || (mcTransport != null && !mcTransport.isBlank() && !"NONE".equalsIgnoreCase(mcTransport));
            if (nonDefault) {
                hasNonDefaultMethodConstraint = true;
            }
        }
        boolean emitBase = !(baseAllDefaults && hasNonDefaultMethodConstraint);

        for (WebXml.ServletDef def : web.getServlets().values()) {
            if (!info.className().equals(def.getClassName()) || def.getMappings().isEmpty()) {
                continue;
            }
            // Servlet 6.0 §13.4.1：部署描述符中已存在完全相同 url-pattern 的 security-constraint 时，
            // 该 pattern 上的 @ServletSecurity（含 @HttpConstraint 与全部 @HttpMethodConstraint）
            // 整体失效，由部署描述符的约束（method/role/transport-guarantee）独自决定访问策略。
            // 同一 servlet 的其他未被覆盖的 pattern 仍按注解生效（逐 pattern 过滤）。
            List<String> annotationPatterns = new ArrayList<>();
            for (String pattern : def.getMappings()) {
                String normalized = UrlPatternSupport.normalizeDeploymentPattern(pattern);
                if (normalized == null) {
                    continue;
                }
                if (!descriptorSecurityPatterns.contains(normalized)) {
                    annotationPatterns.add(pattern);
                }
            }
            if (annotationPatterns.isEmpty()) {
                continue;
            }
            if (emitBase) {
                WebXml.SecurityConstraintDef baseDef = new WebXml.SecurityConstraintDef();
                for (String pattern : annotationPatterns) {
                    baseDef.addUrlPattern(pattern);
                }
                for (String m : methods) {
                    baseDef.addHttpMethodOmission(m);
                }
                applyHttpConstraint(baseDef, base);
                web.addSecurityConstraint(baseDef);
            }
            for (Map<String, Object> mc : methodConstraints) {
                String m = strFromMap(mc, "value");
                if (m == null || m.isBlank()) {
                    continue;
                }
                WebXml.SecurityConstraintDef md = new WebXml.SecurityConstraintDef();
                for (String pattern : annotationPatterns) {
                    md.addUrlPattern(pattern);
                }
                md.addHttpMethod(m.trim());
                applyHttpConstraint(md, mc);
                web.addSecurityConstraint(md);
            }
        }
    }

    private static void applyHttpConstraint(WebXml.SecurityConstraintDef def, Map<String, Object> hc) {
        List<String> roles = strListFromMap(hc, "rolesAllowed");
        // @HttpMethodConstraint 的属性名是 emptyRoleSemantic()；@HttpConstraint 的叫 value()（类型 ServletSecurity.EmptyRoleSemantic）
        String empty = strFromMap(hc, "emptyRoleSemantic");
        if (empty == null) {
            String v = strFromMap(hc, "value");
            if (v != null && ("PERMIT".equalsIgnoreCase(v) || "DENY".equalsIgnoreCase(v))) {
                empty = v;
            }
        }
        String transport = strFromMap(hc, "transportGuarantee");
        if (!roles.isEmpty()) {
            def.setAuthConstrained(true);
            for (String r : roles) {
                def.addRole(r);
            }
        } else if (empty != null && "DENY".equalsIgnoreCase(empty)) {
            def.setAuthConstrained(true); // 显式 DENY（auth-constraint 无角色 → 拒绝所有）
        } else {
            // HttpConstraint.emptyRoleSemantic() / HttpMethodConstraint.emptyRoleSemantic() 的注解默认值
            // 是 PERMIT（Servlet 6.0 API；裸 @ServletSecurity = 放行）。仅显式 DENY 才拒绝。
            def.setAuthConstrained(false);
        }
        if (transport != null && !transport.isBlank()) {
            def.setTransportGuarantee(transport);
        }
    }

    private static Map<String, Object> asMap(Object o) {
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put(String.valueOf(e.getKey()), e.getValue());
            }
            return out;
        }
        return new LinkedHashMap<>();
    }

    private static List<Map<String, Object>> asMapList(Object o) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (o instanceof List<?> l) {
            for (Object e : l) {
                if (e instanceof Map<?, ?>) {
                    out.add(asMap(e));
                }
            }
        }
        return out;
    }

    private static String strFromMap(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private static List<String> strListFromMap(Map<String, Object> map, String key) {
        List<String> out = new ArrayList<>();
        Object v = map.get(key);
        if (v instanceof List<?> l) {
            for (Object e : l) {
                if (e != null) {
                    out.add(String.valueOf(e));
                }
            }
        }
        return out;
    }

    private static String servletName(ClassMetadataReader.ClassInfo info) {
        ClassMetadataReader.AnnotationData data = info.annotation(WEB_SERVLET);
        String name = str(data, "name", null);
        return name == null || name.isEmpty() ? info.className() : name;
    }

    private static String filterName(ClassMetadataReader.ClassInfo info) {
        ClassMetadataReader.AnnotationData data = info.annotation(WEB_FILTER);
        String name = str(data, "filterName", null);
        return name == null || name.isEmpty() ? info.className() : name;
    }

    /**
     * 把 {@code @WebServlet} 合并到 web.xml 已声明的同名 {@code <servlet>}（Servlet 6.0 §8.2.3）：
     * web.xml 的 servlet-class 优先；注解的 urlPatterns 补入映射（web.xml 未映射该 servlet 时生效），
     * init-param 采用「已声明者优先」合并，load-on-startup/asyncSupported 仅在未声明时补入。
     */
    private void mergeServlet(WebXml web, ClassMetadataReader.ClassInfo info) {
        ClassMetadataReader.AnnotationData data = info.annotation(WEB_SERVLET);
        if (data == null) {
            return;
        }
        WebXml.ServletDef def = web.getServlets().get(servletName(info));
        if (def == null) {
            return;
        }
        if (def.getClassName() == null || def.getClassName().isEmpty()) {
            // 仅含 <servlet-mapping> 的占位：补入注解声明的 class。
            def.setClassName(info.className());
        } else if (!info.className().equals(def.getClassName())) {
            // web.xml 指向另一个类：web.xml 优先，忽略该注解。
            return;
        }
        List<String> patterns = strList(data, "urlPatterns");
        patterns.addAll(strList(data, "value"));
        for (String pattern : patterns) {
            def.addMapping(pattern);
        }
        applyInitParams(data, def::addInitParam);
        Integer loadOnStartup = intVal(data, "loadOnStartup");
        if (loadOnStartup != null && def.getLoadOnStartup() < 0) {
            def.setLoadOnStartup(loadOnStartup);
        }
        Boolean async = boolVal(data, "asyncSupported");
        if (async != null && async) {
            def.setAsyncSupported(true);
        }
    }

    private void applyServlet(WebXml web, ClassMetadataReader.ClassInfo info) {
        ClassMetadataReader.AnnotationData data = info.annotation(WEB_SERVLET);
        WebXml.ServletDef def = new WebXml.ServletDef();
        def.setName(servletName(info));
        def.setClassName(info.className());
        List<String> patterns = strList(data, "urlPatterns");
        patterns.addAll(strList(data, "value"));
        for (String pattern : patterns) {
            def.addMapping(pattern);
        }
        Integer loadOnStartup = intVal(data, "loadOnStartup");
        if (loadOnStartup != null) {
            def.setLoadOnStartup(loadOnStartup);
        }
        Boolean async = boolVal(data, "asyncSupported");
        if (async != null) {
            def.setAsyncSupported(async);
        }
        applyInitParams(data, def::addInitParam);
        web.addServlet(def);
    }

    /** 把类上的 @MultipartConfig 应用到以该类为 servlet-class 的 ServletDef（web.xml 显式 <multipart-config> 优先）。 */
    private void applyMultipartConfig(WebXml web, ClassMetadataReader.ClassInfo info) {
        MultipartConfigElement cfg = multipartConfigFromAnnotation(info);
        for (WebXml.ServletDef def : web.getServlets().values()) {
            if (info.className().equals(def.getClassName()) && def.getMultipartConfig() == null) {
                def.setMultipartConfig(cfg);
            }
        }
    }

    private static MultipartConfigElement multipartConfigFromAnnotation(ClassMetadataReader.ClassInfo info) {
        ClassMetadataReader.AnnotationData data = info.annotation(MULTIPART_CONFIG);
        if (data == null) {
            return new MultipartConfigElement("");
        }
        String location = str(data, "location", "");
        long maxFileSize = longVal(data, "maxFileSize", -1L);
        long maxRequestSize = longVal(data, "maxRequestSize", -1L);
        int threshold = (int) longVal(data, "fileSizeThreshold", 0L);
        return new MultipartConfigElement(location == null ? "" : location, maxFileSize, maxRequestSize, threshold);
    }

    private static long longVal(ClassMetadataReader.AnnotationData data, String key, long def) {
        Object value = data.values().get(key);
        if (value instanceof Number n) {
            return n.longValue();
        }
        return def;
    }

    private void applyFilter(WebXml web, ClassMetadataReader.ClassInfo info) {
        ClassMetadataReader.AnnotationData data = info.annotation(WEB_FILTER);
        WebXml.FilterDef def = new WebXml.FilterDef();
        def.setName(filterName(info));
        def.setClassName(info.className());
        EnumSet<DispatcherType> dispatchers = dispatchers(data);
        List<String> patterns = strList(data, "urlPatterns");
        patterns.addAll(strList(data, "value"));
        List<String> servletNames = strList(data, "servletNames");
        if (patterns.isEmpty() && servletNames.isEmpty()) {
            patterns.add("/*");
        }
        for (String pattern : patterns) {
            def.addUrlMapping(pattern, EnumSet.copyOf(dispatchers));
        }
        for (String servletName : servletNames) {
            def.addNameMapping(servletName, EnumSet.copyOf(dispatchers));
        }
        Boolean async = boolVal(data, "asyncSupported");
        if (async != null) {
            def.setAsyncSupported(async);
        }
        applyInitParams(data, def::addInitParam);
        web.addFilter(def);
    }

    private static EnumSet<DispatcherType> dispatchers(ClassMetadataReader.AnnotationData data) {
        EnumSet<DispatcherType> set = EnumSet.noneOf(DispatcherType.class);
        for (String name : strList(data, "dispatcherTypes")) {
            try {
                set.add(DispatcherType.valueOf(name.toUpperCase(java.util.Locale.ROOT)));
            } catch (IllegalArgumentException ignored) {
                // 忽略未知类型
            }
        }
        return set.isEmpty() ? EnumSet.of(DispatcherType.REQUEST) : set;
    }

    private static void applyInitParams(ClassMetadataReader.AnnotationData data,
                                        java.util.function.BiConsumer<String, String> sink) {
        Object raw = data.values().get("initParams");
        if (!(raw instanceof List<?> list)) {
            return;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                Object name = map.get("name");
                Object value = map.get("value");
                if (name instanceof String s) {
                    sink.accept(s, value == null ? "" : String.valueOf(value));
                }
            }
        }
    }

    private static String str(ClassMetadataReader.AnnotationData data, String key, String def) {
        Object value = data.values().get(key);
        return value instanceof String s ? s : def;
    }

    private static List<String> strList(ClassMetadataReader.AnnotationData data, String key) {
        List<String> result = new ArrayList<>();
        Object raw = data.values().get(key);
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String s) {
                    result.add(s);
                }
            }
        }
        return result;
    }

    private static Integer intVal(ClassMetadataReader.AnnotationData data, String key) {
        Object value = data.values().get(key);
        return value instanceof Integer i ? i : null;
    }

    private static Boolean boolVal(ClassMetadataReader.AnnotationData data, String key) {
        Object value = data.values().get(key);
        return value instanceof Boolean b ? b : null;
    }

    /** 供测试/诊断：注解常量集合。 */
    static Map<String, String> annotationConstants() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("WebServlet", WEB_SERVLET);
        m.put("WebFilter", WEB_FILTER);
        m.put("WebListener", WEB_LISTENER);
        m.put("WebInitParam", WEB_INIT_PARAM);
        m.put("DeclareRoles", DECLARE_ROLES);
        return m;
    }
}
