package com.openweb.owc.cli;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import com.openweb.owc.jsp.JspPropertyGroup;
import com.openweb.owc.jsp.taglib.TaglibMapping;

/**
 * {@code owc jspc} 的极简 web.xml 读取：只解析 {@code <jsp-config>}（{@code <jsp-property-group>} 与
 * {@code <taglib>} 映射），供预编译与运行期 {@code JspServlet} 的 JSP 语义对齐。
 *
 * <p>与 owc-deployer 的 {@code WebXmlParser} 同语义（字段一致），但 owc-cli 不依赖 owc-deployer；
 * StAX 加固：禁用 DTD / 外部实体 / 实体替换。web.xml 其它内容（servlet/filter/security 等）不解析。</p>
 */
final class JspcWebXml {

    record Config(List<JspPropertyGroup> propertyGroups, List<TaglibMapping> taglibMappings) {
        static Config empty() {
            return new Config(List.of(), List.of());
        }
    }

    private JspcWebXml() {
    }

    static Config parse(Path webxml) throws IOException {
        try (InputStream in = Files.newInputStream(webxml)) {
            XMLInputFactory factory = XMLInputFactory.newFactory();
            setIfSupported(factory, XMLInputFactory.SUPPORT_DTD, false);
            setIfSupported(factory, XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
            setIfSupported(factory, XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);
            setIfSupported(factory, XMLInputFactory.IS_COALESCING, true);
            setIfSupported(factory, "javax.xml.stream.isSupportingExternalEntities", false);
            XMLStreamReader r = factory.createXMLStreamReader(in);
            try {
                List<JspPropertyGroup> groups = new ArrayList<>();
                List<TaglibMapping> taglibs = new ArrayList<>();
                while (r.hasNext()) {
                    int ev = r.next();
                    if (ev == XMLStreamConstants.START_ELEMENT && "jsp-config".equals(r.getLocalName())) {
                        parseJspConfig(r, groups, taglibs);
                    }
                }
                return new Config(List.copyOf(groups), List.copyOf(taglibs));
            } finally {
                r.close();
            }
        } catch (XMLStreamException e) {
            throw new IOException("Cannot parse web.xml [" + webxml + "]: " + e.getMessage(), e);
        }
    }

    private static void parseJspConfig(XMLStreamReader r, List<JspPropertyGroup> groups,
                                       List<TaglibMapping> taglibs) throws XMLStreamException {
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
                        taglibs.add(new TaglibMapping(uri, location));
                    }
                } else if ("jsp-property-group".equals(r.getLocalName())) {
                    groups.add(parseJspPropertyGroup(r));
                } else {
                    skipElement(r);
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "jsp-config".equals(r.getLocalName())) {
                break;
            }
        }
    }

    private static JspPropertyGroup parseJspPropertyGroup(XMLStreamReader r) throws XMLStreamException {
        List<String> urlPatterns = new ArrayList<>();
        boolean elIgnored = false;
        boolean scriptingInvalid = false;
        String pageEncoding = "";
        boolean trim = false;
        List<String> preludes = new ArrayList<>();
        List<String> codas = new ArrayList<>();
        boolean isXml = false;
        boolean deferredSyntax = false;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                switch (r.getLocalName()) {
                    case "url-pattern" -> urlPatterns.add(readText(r));
                    case "el-ignored" -> elIgnored = "true".equalsIgnoreCase(readText(r).trim());
                    case "scripting-invalid" -> scriptingInvalid = "true".equalsIgnoreCase(readText(r).trim());
                    case "page-encoding" -> pageEncoding = readText(r).trim();
                    case "trim-directive-whitespaces" -> trim = "true".equalsIgnoreCase(readText(r).trim());
                    case "include-prelude" -> preludes.add(readText(r));
                    case "include-coda" -> codas.add(readText(r));
                    case "is-xml" -> isXml = "true".equalsIgnoreCase(readText(r).trim());
                    case "deferred-syntax-allowed-as-literal" ->
                            deferredSyntax = "true".equalsIgnoreCase(readText(r).trim());
                    default -> skipElement(r);
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT && "jsp-property-group".equals(r.getLocalName())) {
                break;
            }
        }
        return new JspPropertyGroup(urlPatterns, elIgnored, scriptingInvalid, pageEncoding, trim,
                preludes, codas, isXml, deferredSyntax);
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

    private static String readText(XMLStreamReader r) throws XMLStreamException {
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.CHARACTERS || ev == XMLStreamConstants.CDATA
                    || ev == XMLStreamConstants.SPACE) {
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

    private static void setIfSupported(XMLInputFactory factory, String property, Object value) {
        try {
            factory.setProperty(property, value);
        } catch (IllegalArgumentException ignored) {
            // JDK 实现不支持该属性时忽略
        }
    }
}
