package com.openweb.owc.deployer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.MultipartConfigElement;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * web.xml / web-fragment.xml 安全解析器（StAX）。
 *
 * <p>安全默认：禁用 DTD、外部实体与实体替换（防 XXE / Billion Laughs）；
 * 仅接受已知元素，未知元素忽略。</p>
 */
public final class WebXmlParser {

    private static final Logger LOG = LoggerFactory.getLogger(WebXmlParser.class);
    /** m8（R6）：安全/生命周期相关但 OWC 尚未实现的 web.xml 元素 → 显式 WARN（不静默忽略）。 */
    private static final Set<String> UNSUPPORTED_SECURITY_ELEMENTS = Set.of(
            "absolute-ordering", "security-role-ref", "tracking-mode", "module-name");

    public WebXml parse(Path file) throws DeployException {
        try (InputStream in = Files.newInputStream(file)) {
            return parse(in);
        } catch (IOException e) {
            throw new DeployException("Cannot read web.xml [" + file + "]: " + e.getMessage(), e);
        }
    }

    public WebXml parse(InputStream in) throws DeployException {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        secure(factory);
        XMLStreamReader reader = null;
        try {
            reader = factory.createXMLStreamReader(in);
            WebXml web = new WebXml();
            parseDocument(reader, web);
            return web;
        } catch (XMLStreamException e) {
            throw new DeployException("Malformed or unsafe web.xml: " + e.getMessage(), e);
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (XMLStreamException ignored) {
                    // ignore
                }
            }
        }
    }

    private static void secure(XMLInputFactory factory) {
        setIfSupported(factory, XMLInputFactory.SUPPORT_DTD, false);
        setIfSupported(factory, XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        setIfSupported(factory, XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);
        setIfSupported(factory, XMLInputFactory.IS_COALESCING, true);
        try {
            factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        } catch (IllegalArgumentException ignored) {
            // JDK 实现不支持该属性时忽略（SUPPORT_DTD=false 已生效）
        }
        try {
            factory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        } catch (IllegalArgumentException ignored) {
            // 同上
        }
    }

    private static void setIfSupported(XMLInputFactory factory, String property, Object value) {
        try {
            factory.setProperty(property, value);
        } catch (IllegalArgumentException ignored) {
            // 属性不受支持时跳过
        }
    }

    // ------------------------------------------------------------------

    private void parseDocument(XMLStreamReader r, WebXml web) throws XMLStreamException {
        while (r.hasNext()) {
            int ev = r.next();
            if (ev != XMLStreamConstants.START_ELEMENT) {
                continue;
            }
            switch (r.getLocalName()) {
                case "web-app" -> {
                    if ("true".equalsIgnoreCase(r.getAttributeValue(null, "metadata-complete"))) {
                        web.setMetadataComplete(true);
                    }
                    // JSP 3.1 Table JSP.3-1：web.xml 2.3 及更早（无 version 且无命名空间，或 version < 2.4）
                    // → isELIgnored 缺省 true。Jakarta EE 命名空间但省略 version 的现代 web.xml 不算 2.3。
                    String version = r.getAttributeValue(null, "version");
                    String ns = r.getNamespaceURI();
                    boolean legacy;
                    if (version != null && !version.isBlank()) {
                        String v = version.trim();
                        legacy = v.startsWith("1.") || v.startsWith("2.3") || v.startsWith("2.2")
                                || v.startsWith("2.1") || v.startsWith("2.0");
                        web.setVersion(version);
                    } else {
                        legacy = ns == null || ns.isEmpty();
                    }
                    web.setLegacyJsp12(legacy);
                }
                case "display-name" -> web.setDisplayName(readText(r));
                case "default-context-path" -> web.setDefaultContextPath(readText(r));
                case "mime-mapping" -> parseMimeMapping(r, web);
                case "web-fragment" -> web.setFragment(true);
                case "name" -> {
                    // web-fragment 根级 <name>（片段排序标识；web-app 根下无 <name>）。
                    if (web.isFragment()) {
                        web.setFragmentName(readText(r));
                    }
                }
                case "ordering" -> parseOrdering(r, web);
                case "absolute-ordering" -> parseAbsoluteOrdering(r, web);
                // R8 S-20：Servlet 4.0+ 默认请求/响应字符编码（空值忽略，避免把空串当默认编码）。
                case "request-character-encoding" -> {
                    String enc = readText(r);
                    if (!enc.isEmpty()) {
                        web.setRequestCharacterEncoding(enc);
                    }
                }
                case "response-character-encoding" -> {
                    String enc = readText(r);
                    if (!enc.isEmpty()) {
                        web.setResponseCharacterEncoding(enc);
                    }
                }
                case "context-param" -> parseContextParam(r, web);
                case "listener" -> {
                    while (r.hasNext()) {
                        int e = r.next();
                        if (e == XMLStreamConstants.START_ELEMENT && "listener-class".equals(r.getLocalName())) {
                            web.addListener(readText(r));
                        } else if (e == XMLStreamConstants.END_ELEMENT && "listener".equals(r.getLocalName())) {
                            break;
                        }
                    }
                }
                case "servlet" -> parseServlet(r, web);
                case "servlet-mapping" -> parseServletMapping(r, web);
                case "filter" -> parseFilter(r, web);
                case "filter-mapping" -> parseFilterMapping(r, web);
                case "session-config" -> parseSessionConfig(r, web);
                case "welcome-file-list" -> parseWelcome(r, web);
                case "error-page" -> parseErrorPage(r, web);
                case "jsp-config" -> parseJspConfig(r, web);
                case "security-constraint" -> parseSecurityConstraint(r, web);
                case "login-config" -> parseLoginConfig(r, web);
                case "security-role" -> parseSecurityRole(r, web);
                case "deny-uncovered-http-methods" -> {
                    // 2026-12-26 R6 审查 M3：Servlet 6.0 §13.8.4（空元素；出现即启用）
                    web.setDenyUncoveredHttpMethods(true);
                    readText(r); // 消费到结束标签
                }
                default -> {
                    // m8（R6）：未知元素不再完全静默——安全/生命周期相关元素 WARN，其余 DEBUG 后跳过子树。
                    String name = r.getLocalName();
                    if (UNSUPPORTED_SECURITY_ELEMENTS.contains(name)) {
                        LOG.warn("web.xml element <{}> is not supported by OWC and will be ignored", name);
                    } else {
                        LOG.debug("Ignoring unsupported web.xml element <{}>", name);
                    }
                    // 注意：不消费子树——web-fragment.xml 的根元素 <web-fragment> 是未知元素，
                    // 其子元素（servlet/servlet-mapping/...）正是这样被解析的（沿用既有行为）。
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 容器管理认证（OWC-DESIGN-014，2026-12-25）：security-constraint / login-config / security-role
    // ------------------------------------------------------------------

    private void parseSecurityConstraint(XMLStreamReader r, WebXml web) throws XMLStreamException {
        WebXml.SecurityConstraintDef def = new WebXml.SecurityConstraintDef();
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "web-resource-collection" -> parseWebResourceCollection(r, def);
                    case "auth-constraint" -> parseAuthConstraint(r, def);
                    case "user-data-constraint" -> parseUserDataConstraint(r, def);
                    default -> {
                        // 忽略未知元素
                    }
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT
                    && "security-constraint".equals(r.getLocalName())) {
                break;
            }
        }
        web.addSecurityConstraint(def);
    }

    private void parseWebResourceCollection(XMLStreamReader r, WebXml.SecurityConstraintDef def)
            throws XMLStreamException {
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "url-pattern" -> def.addUrlPattern(readText(r));
                    case "http-method" -> def.addHttpMethod(readText(r));
                    case "http-method-omission" -> def.addHttpMethodOmission(readText(r));
                    default -> {
                        // 忽略
                    }
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT
                    && "web-resource-collection".equals(r.getLocalName())) {
                break;
            }
        }
    }

    private void parseAuthConstraint(XMLStreamReader r, WebXml.SecurityConstraintDef def)
            throws XMLStreamException {
        def.setAuthConstrained(true);
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                if ("role-name".equals(r.getLocalName())) {
                    def.addRole(readText(r));
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT
                    && "auth-constraint".equals(r.getLocalName())) {
                break;
            }
        }
    }

    private void parseUserDataConstraint(XMLStreamReader r, WebXml.SecurityConstraintDef def)
            throws XMLStreamException {
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                if ("transport-guarantee".equals(r.getLocalName())) {
                    def.setTransportGuarantee(readText(r));
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT
                    && "user-data-constraint".equals(r.getLocalName())) {
                break;
            }
        }
    }

    private void parseLoginConfig(XMLStreamReader r, WebXml web) throws XMLStreamException {
        WebXml.LoginConfigDef def = new WebXml.LoginConfigDef();
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "auth-method" -> def.setAuthMethod(readText(r));
                    case "realm-name" -> def.setRealmName(readText(r));
                    case "form-login-config" -> parseFormLoginConfig(r, def);
                    default -> {
                        // 忽略未知元素
                    }
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "login-config".equals(r.getLocalName())) {
                break;
            }
        }
        web.setLoginConfig(def);
    }

    /** {@code <form-login-config><form-login-page>…</form-login-page><form-error-page>…</form-error-page>}（2026-12-25 FORM 认证）。 */
    private void parseFormLoginConfig(XMLStreamReader r, WebXml.LoginConfigDef def) throws XMLStreamException {
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "form-login-page" -> def.setFormLoginPage(readText(r));
                    case "form-error-page" -> def.setFormErrorPage(readText(r));
                    default -> {
                        // 忽略未知元素
                    }
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "form-login-config".equals(r.getLocalName())) {
                break;
            }
        }
    }

    private void parseSecurityRole(XMLStreamReader r, WebXml web) throws XMLStreamException {
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                if ("role-name".equals(r.getLocalName())) {
                    web.addSecurityRole(readText(r));
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "security-role".equals(r.getLocalName())) {
                break;
            }
        }
    }

    /** {@code <mime-mapping><extension>..</extension><mime-type>..</mime-type></mime-mapping>}。 */
    private void parseMimeMapping(XMLStreamReader r, WebXml web) throws XMLStreamException {
        String extension = null;
        String mimeType = null;
        while (r.hasNext()) {
            int e = r.next();
            if (e == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "extension" -> extension = readText(r);
                    case "mime-type" -> mimeType = readText(r);
                    default -> {
                        // 忽略未知子元素
                    }
                }
            } else if (e == XMLStreamConstants.END_ELEMENT && "mime-mapping".equals(r.getLocalName())) {
                break;
            }
        }
        web.addMimeMapping(extension, mimeType);
    }

    private void parseContextParam(XMLStreamReader r, WebXml web) throws XMLStreamException {
        String name = null;
        String value = null;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                String local = r.getLocalName();
                if ("param-name".equals(local)) {
                    name = readText(r);
                } else if ("param-value".equals(local)) {
                    value = readText(r);
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "context-param".equals(r.getLocalName())) {
                break;
            }
        }
        if (name != null) {
            web.addContextParam(name, value == null ? "" : value);
        }
    }

    private void parseServlet(XMLStreamReader r, WebXml web) throws XMLStreamException {
        WebXml.ServletDef def = new WebXml.ServletDef();
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "servlet-name" -> def.setName(readText(r));
                    case "servlet-class" -> def.setClassName(readText(r));
                    case "jsp-file" -> def.setJspFile(readText(r));
                    case "load-on-startup" -> {
                        String text = readText(r);
                        def.setLoadOnStartup(text.isEmpty() ? 0 : Integer.parseInt(text));
                    }
                    case "async-supported" -> def.setAsyncSupported("true".equalsIgnoreCase(readText(r)));
                    case "init-param" -> parseInitParam(r, def::addInitParam);
                    case "multipart-config" -> parseMultipartConfig(r, def);
                    case "security-role-ref" -> parseSecurityRoleRef(r, def);
                    case "run-as" -> parseRunAs(r, def);
                    default -> {
                        // 忽略未知元素
                    }
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "servlet".equals(r.getLocalName())) {
                break;
            }
        }
        if (def.getName() != null) {
            WebXml.ServletDef placeholder = web.getServlets().get(def.getName());
            if (placeholder != null && placeholder != def && placeholder.getClassName() == null) {
                // servlet-mapping 先于 servlet 定义出现：继承占位上的映射
                for (String pattern : placeholder.getMappings()) {
                    def.addMapping(pattern);
                }
            }
        }
        web.addServlet(def);
    }

    /** {@code <servlet><security-role-ref><role-name>…</role-name><role-link>…</role-link>}（2026-12-25）。 */
    private void parseSecurityRoleRef(XMLStreamReader r, WebXml.ServletDef def) throws XMLStreamException {
        String name = null;
        String link = null;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "role-name" -> name = readText(r);
                    case "role-link" -> link = readText(r);
                    default -> {
                        // 忽略未知元素
                    }
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "security-role-ref".equals(r.getLocalName())) {
                break;
            }
        }
        if (name != null && !name.isBlank()) {
            def.addRoleRef(name.trim(), link == null ? "" : link.trim());
        }
    }

    /** {@code <servlet><run-as><role-name>…</role-name></run-as>}（2026-12-26）。 */
    private void parseRunAs(XMLStreamReader r, WebXml.ServletDef def) throws XMLStreamException {
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                if ("role-name".equals(r.getLocalName())) {
                    def.setRunAsRole(readText(r));
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "run-as".equals(r.getLocalName())) {
                break;
            }
        }
    }

    private void parseMultipartConfig(XMLStreamReader r, WebXml.ServletDef def) throws XMLStreamException {
        String location = "";
        long maxFileSize = -1L;
        long maxRequestSize = -1L;
        int fileSizeThreshold = 0;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "location" -> location = readText(r);
                    case "max-file-size" -> maxFileSize = parseLongOr(readText(r), -1L);
                    case "max-request-size" -> maxRequestSize = parseLongOr(readText(r), -1L);
                    case "file-size-threshold" -> fileSizeThreshold = (int) parseLongOr(readText(r), 0L);
                    default -> {
                        // 忽略未知元素
                    }
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "multipart-config".equals(r.getLocalName())) {
                break;
            }
        }
        def.setMultipartConfig(new MultipartConfigElement(location == null ? "" : location,
                maxFileSize, maxRequestSize, fileSizeThreshold));
    }

    private static long parseLongOr(String text, long def) {
        if (text == null) {
            return def;
        }
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private void parseInitParam(XMLStreamReader r, java.util.function.BiConsumer<String, String> sink)
            throws XMLStreamException {
        String name = null;
        String value = null;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                if ("param-name".equals(r.getLocalName())) {
                    name = readText(r);
                } else if ("param-value".equals(r.getLocalName())) {
                    value = readText(r);
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "init-param".equals(r.getLocalName())) {
                break;
            }
        }
        if (name != null) {
            sink.accept(name, value == null ? "" : value);
        }
    }

    private void parseServletMapping(XMLStreamReader r, WebXml web) throws XMLStreamException {
        String servletName = null;
        List<String> patterns = new ArrayList<>();
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                if ("servlet-name".equals(r.getLocalName())) {
                    servletName = readText(r);
                } else if ("url-pattern".equals(r.getLocalName())) {
                    patterns.add(readText(r));
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "servlet-mapping".equals(r.getLocalName())) {
                break;
            }
        }
        if (servletName != null) {
            WebXml.ServletDef def = web.servlet(servletName);
            for (String pattern : patterns) {
                def.addMapping(pattern);
            }
        }
    }

    private void parseFilter(XMLStreamReader r, WebXml web) throws XMLStreamException {
        WebXml.FilterDef def = new WebXml.FilterDef();
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "filter-name" -> def.setName(readText(r));
                    case "filter-class" -> def.setClassName(readText(r));
                    case "async-supported" -> def.setAsyncSupported("true".equalsIgnoreCase(readText(r)));
                    case "init-param" -> parseInitParam(r, def::addInitParam);
                    default -> {
                        // ignore
                    }
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "filter".equals(r.getLocalName())) {
                break;
            }
        }
        if (def.getName() != null) {
            WebXml.FilterDef placeholder = web.getFilters().get(def.getName());
            if (placeholder != null && placeholder != def && placeholder.getClassName() == null) {
                // filter-mapping 先于 filter 定义出现：继承占位上的映射
                for (WebXml.FilterDef.UrlMapping mapping : placeholder.getUrlMappings()) {
                    def.addUrlMapping(mapping.pattern(), mapping.dispatchers());
                }
                for (WebXml.FilterDef.NameMapping mapping : placeholder.getNameMappings()) {
                    def.addNameMapping(mapping.servletName(), mapping.dispatchers());
                }
            }
        }
        web.addFilter(def);
    }

    private void parseFilterMapping(XMLStreamReader r, WebXml web) throws XMLStreamException {
        String filterName = null;
        List<String> urlPatterns = new ArrayList<>();
        List<String> servletNames = new ArrayList<>();
        EnumSet<DispatcherType> dispatchers = EnumSet.noneOf(DispatcherType.class);
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "filter-name" -> filterName = readText(r);
                    case "url-pattern" -> urlPatterns.add(readText(r));
                    case "servlet-name" -> servletNames.add(readText(r));
                    case "dispatcher" -> {
                        try {
                            dispatchers.add(DispatcherType.valueOf(readText(r).toUpperCase(java.util.Locale.ROOT)));
                        } catch (IllegalArgumentException ignored) {
                            // 未知 dispatcher 忽略
                        }
                    }
                    default -> {
                        // ignore
                    }
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "filter-mapping".equals(r.getLocalName())) {
                break;
            }
        }
        if (filterName == null) {
            return;
        }
        if (dispatchers.isEmpty()) {
            dispatchers = EnumSet.of(DispatcherType.REQUEST);
        }
        WebXml.FilterDef def = web.filter(filterName);
        for (String pattern : urlPatterns) {
            def.addUrlMapping(pattern, EnumSet.copyOf(dispatchers));
        }
        for (String servletName : servletNames) {
            def.addNameMapping(servletName, EnumSet.copyOf(dispatchers));
        }
    }

    private void parseSessionConfig(XMLStreamReader r, WebXml web) throws XMLStreamException {
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "session-timeout" -> {
                        String text = readText(r);
                        if (!text.isEmpty()) {
                            // 0 或负数 = 永不过期（Servlet 6.0 ServletContext#setSessionTimeout 语义）
                            web.setSessionTimeoutMinutes(Integer.parseInt(text));
                        }
                    }
                    case "cookie-config" -> parseCookieConfig(r, web);
                    default -> {
                        // m8（R6）：<tracking-mode> 未实现（仅支持 COOKIE 跟踪）→ WARN 而非静默
                        if ("tracking-mode".equals(r.getLocalName())) {
                            String mode = readText(r);
                            if (!"COOKIE".equalsIgnoreCase(mode.trim())) {
                                LOG.warn("web.xml <tracking-mode>{} is not supported by OWC; only COOKIE tracking "
                                        + "is available and the element is ignored", mode.isBlank() ? "" : " " + mode);
                            }
                        }
                    }
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "session-config".equals(r.getLocalName())) {
                break;
            }
        }
    }

    /** {@code <session-config><cookie-config>}（2026-12-26 R6 审查 M13）。 */
    private void parseCookieConfig(XMLStreamReader r, WebXml web) throws XMLStreamException {
        WebXml.CookieConfigDef def = new WebXml.CookieConfigDef();
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                String text = readText(r);
                switch (r.getLocalName()) {
                    case "name" -> def.setName(text);
                    case "domain" -> def.setDomain(text);
                    case "path" -> def.setPath(text);
                    case "comment" -> def.setComment(text);
                    case "http-only" -> {
                        if (!text.isEmpty()) {
                            def.setHttpOnly(Boolean.parseBoolean(text));
                        }
                    }
                    case "secure" -> {
                        if (!text.isEmpty()) {
                            def.setSecure(Boolean.parseBoolean(text));
                        }
                    }
                    case "max-age" -> {
                        if (!text.isEmpty()) {
                            def.setMaxAge(Integer.valueOf(text));
                        }
                    }
                    default -> {
                        // 忽略未知子元素
                    }
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "cookie-config".equals(r.getLocalName())) {
                break;
            }
        }
        web.setCookieConfig(def);
    }

    private void parseWelcome(XMLStreamReader r, WebXml web) throws XMLStreamException {
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT && "welcome-file".equals(r.getLocalName())) {
                web.addWelcomeFile(readText(r));
            } else if (ev == XMLStreamConstants.END_ELEMENT && "welcome-file-list".equals(r.getLocalName())) {
                break;
            }
        }
    }

    private void parseErrorPage(XMLStreamReader r, WebXml web) throws XMLStreamException {
        WebXml.ErrorPageDef def = new WebXml.ErrorPageDef();
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "error-code" -> {
                        String text = readText(r);
                        if (!text.isEmpty()) {
                            def.setErrorCode(Integer.parseInt(text));
                        }
                    }
                    case "exception-type" -> def.setExceptionType(readText(r));
                    case "location" -> def.setLocation(readText(r));
                    default -> {
                        // ignore
                    }
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "error-page".equals(r.getLocalName())) {
                break;
            }
        }
        web.addErrorPage(def);
    }

    /**
     * {@code <jsp-config>}：解析 {@code <taglib><taglib-uri>/<taglib-location>}（P1）与
     * {@code <jsp-property-group>}（2026-12-25：url-pattern / el-ignored / scripting-invalid / page-encoding）。
     */
    private void parseJspConfig(XMLStreamReader r, WebXml web) throws XMLStreamException {
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                if ("taglib".equals(r.getLocalName())) {
                    String uri = null;
                    String location = null;
                    while (r.hasNext()) {
                        int e = r.next();
                        if (e == XMLStreamConstants.START_ELEMENT) {
                            switch (r.getLocalName()) {
                                case "taglib-uri" -> uri = readText(r);
                                case "taglib-location" -> location = readText(r);
                                default -> skipElement(r);
                            }
                        } else if (e == XMLStreamConstants.END_ELEMENT && "taglib".equals(r.getLocalName())) {
                            break;
                        }
                    }
                    if (uri != null && location != null) {
                        web.addJspTaglib(uri, location);
                    }
                } else if ("jsp-property-group".equals(r.getLocalName())) {
                    parseJspPropertyGroup(r, web);
                } else {
                    skipElement(r);
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "jsp-config".equals(r.getLocalName())) {
                break;
            }
        }
    }

    /**
     * {@code <jsp-property-group>}（2026-12-25；2026-12-26 补全）：url-pattern 多值、el-ignored、
     * scripting-invalid、page-encoding、trim-directive-whitespaces、include-prelude（多值）、
     * include-coda（多值）、is-xml；其余子元素忽略。
     */
    private void parseJspPropertyGroup(XMLStreamReader r, WebXml web) throws XMLStreamException {
        WebXml.JspPropertyGroupDef def = new WebXml.JspPropertyGroupDef();
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "url-pattern" -> def.addUrlPattern(readText(r));
                    case "el-ignored" -> def.setElIgnored("true".equalsIgnoreCase(readText(r)));
                    case "scripting-invalid" -> def.setScriptingInvalid("true".equalsIgnoreCase(readText(r)));
                    case "page-encoding" -> def.setPageEncoding(readText(r));
                    case "trim-directive-whitespaces" ->
                            def.setTrimDirectiveWhitespaces("true".equalsIgnoreCase(readText(r)));
                    case "include-prelude" -> def.addIncludePrelude(readText(r));
                    case "include-coda" -> def.addIncludeCoda(readText(r));
                    case "is-xml" -> def.setXml("true".equalsIgnoreCase(readText(r)));
                    case "deferred-syntax-allowed-as-literal" ->
                            def.setDeferredSyntaxAllowedAsLiteral("true".equalsIgnoreCase(readText(r)));
                    default -> skipElement(r);
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "jsp-property-group".equals(r.getLocalName())) {
                break;
            }
        }
        web.addJspPropertyGroup(def);
    }

    private static void skipElement(XMLStreamReader r) throws XMLStreamException {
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

    /** 读取当前元素的文本内容（容忍空白与 CDATA），并消费到对应 END_ELEMENT。 */
    /** web-fragment {@code <ordering><before|after><name>…|<others/>}（Servlet 6.0 §8.2.3）。 */
    private void parseOrdering(XMLStreamReader r, WebXml web) throws XMLStreamException {
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                String ln = r.getLocalName();
                if ("before".equals(ln)) {
                    parseOrderingList(r, web, true);
                } else if ("after".equals(ln)) {
                    parseOrderingList(r, web, false);
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "ordering".equals(r.getLocalName())) {
                break;
            }
        }
    }

    private void parseOrderingList(XMLStreamReader r, WebXml web, boolean before) throws XMLStreamException {
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                String ln = r.getLocalName();
                if ("name".equals(ln)) {
                    String name = readText(r);
                    if (before) {
                        web.addBeforeName(name);
                    } else {
                        web.addAfterName(name);
                    }
                } else if ("others".equals(ln)) {
                    readText(r);
                    if (before) {
                        web.setBeforeOthers(true);
                    } else {
                        web.setAfterOthers(true);
                    }
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT
                    && (before ? "before" : "after").equals(r.getLocalName())) {
                break;
            }
        }
    }

    /** 主 web.xml {@code <absolute-ordering><name>…|<others/>}。 */
    private void parseAbsoluteOrdering(XMLStreamReader r, WebXml web) throws XMLStreamException {
        web.markAbsoluteOrderingPresent();
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                String ln = r.getLocalName();
                if ("name".equals(ln)) {
                    web.addAbsoluteOrderingName(readText(r));
                } else if ("others".equals(ln)) {
                    readText(r);
                    web.addAbsoluteOrderingOthers();
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "absolute-ordering".equals(r.getLocalName())) {
                break;
            }
        }
    }

    private static String readText(XMLStreamReader r) throws XMLStreamException {
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.CHARACTERS || ev == XMLStreamConstants.CDATA) {
                sb.append(r.getText());
            } else if (ev == XMLStreamConstants.START_ELEMENT) {
                depth++;
            } else if (ev == XMLStreamConstants.END_ELEMENT) {
                if (depth == 0) {
                    break;
                }
                depth--;
            }
        }
        return sb.toString().trim();
    }
}
