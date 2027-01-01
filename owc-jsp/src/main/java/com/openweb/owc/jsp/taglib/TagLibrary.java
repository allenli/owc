package com.openweb.owc.jsp.taglib;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一个 TLD（Tag Library Descriptor）的解析结果：uri / short-name / tags / functions / validator。
 *
 * <p>2026-12-26：新增 {@code <validator><validator-class>} 与 init-param（{@link TagLibraryValidator}）。</p>
 */
public final class TagLibrary {

    private final String uri;
    private final String shortName;
    private final String version;
    private final String origin;
    private final Map<String, TagInfo> tags;
    private final Map<String, FunctionInfo> functions;
    private final String validatorClass;
    private final Map<String, String> validatorInitParams;
    /** TLD {@code <description>}/{@code <info>}（{@code TagLibraryInfo.getInfoString()}）；可为 null。 */
    private final String description;
    /** TLD 根元素 {@code version} 属性（要求的 JSP 规范版本；{@code getRequiredVersion()}）；可为 null。 */
    private final String tldVersion;
    /** TLD {@code <listener><listener-class>} 声明的监听器类名（Servlet 6.0 §4.4：TLD 监听器受限）。 */
    private final List<String> listeners;

    public TagLibrary(String uri, String shortName, String version, String origin,
                      Map<String, TagInfo> tags, Map<String, FunctionInfo> functions) {
        this(uri, shortName, version, origin, tags, functions, null, Map.of());
    }

    public TagLibrary(String uri, String shortName, String version, String origin,
                      Map<String, TagInfo> tags, Map<String, FunctionInfo> functions,
                      String validatorClass, Map<String, String> validatorInitParams) {
        this(uri, shortName, version, origin, tags, functions, validatorClass, validatorInitParams, null, null);
    }

    public TagLibrary(String uri, String shortName, String version, String origin,
                      Map<String, TagInfo> tags, Map<String, FunctionInfo> functions,
                      String validatorClass, Map<String, String> validatorInitParams,
                      String description, String tldVersion) {
        this.uri = uri == null ? null : uri.trim();
        this.shortName = shortName == null ? null : shortName.trim();
        this.version = version == null ? null : version.trim();
        this.origin = origin;
        this.tags = Collections.unmodifiableMap(new LinkedHashMap<>(tags));
        this.functions = Collections.unmodifiableMap(new LinkedHashMap<>(functions));
        this.validatorClass = validatorClass == null || validatorClass.isBlank() ? null : validatorClass.trim();
        this.validatorInitParams = validatorInitParams == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(validatorInitParams));
        this.description = description == null || description.isBlank() ? null : description.trim();
        this.tldVersion = tldVersion == null || tldVersion.isBlank() ? null : tldVersion.trim();
        this.listeners = List.of();
    }

    private TagLibrary(String uri, String shortName, String version, String origin,
                       Map<String, TagInfo> tags, Map<String, FunctionInfo> functions,
                       String validatorClass, Map<String, String> validatorInitParams,
                       String description, String tldVersion, List<String> listeners) {
        this.uri = uri == null ? null : uri.trim();
        this.shortName = shortName == null ? null : shortName.trim();
        this.version = version == null ? null : version.trim();
        this.origin = origin;
        this.tags = Collections.unmodifiableMap(new LinkedHashMap<>(tags));
        this.functions = Collections.unmodifiableMap(new LinkedHashMap<>(functions));
        this.validatorClass = validatorClass == null || validatorClass.isBlank() ? null : validatorClass.trim();
        this.validatorInitParams = validatorInitParams == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(validatorInitParams));
        this.description = description == null || description.isBlank() ? null : description.trim();
        this.tldVersion = tldVersion == null || tldVersion.isBlank() ? null : tldVersion.trim();
        List<String> copy = new ArrayList<>();
        if (listeners != null) {
            for (String l : listeners) {
                if (l != null && !l.isBlank() && !copy.contains(l.trim())) {
                    copy.add(l.trim());
                }
            }
        }
        this.listeners = Collections.unmodifiableList(copy);
    }

    /** 返回带 {@code <listener>} 列表的副本（解析期由 TldParser 调用）。 */
    public TagLibrary withListeners(List<String> listenerClasses) {
        return new TagLibrary(uri, shortName, version, origin, tags, functions, validatorClass,
                validatorInitParams, description, tldVersion, listenerClasses);
    }

    /** TLD {@code <listener><listener-class>}（声明顺序；无则空列表）。 */
    public List<String> listeners() {
        return listeners;
    }

    /** TLD 声明的 {@code <uri>}（可能为 null，此时靠 web.xml 的 taglib-uri 映射）。 */
    public String uri() {
        return uri;
    }

    public String shortName() {
        return shortName;
    }

    public String version() {
        return version;
    }

    /** TLD 来源（文件路径 / jar!entry），用于诊断。 */
    public String origin() {
        return origin;
    }

    public Map<String, TagInfo> tags() {
        return tags;
    }

    public Map<String, FunctionInfo> functions() {
        return functions;
    }

    public TagInfo tag(String name) {
        return tags.get(name);
    }

    public FunctionInfo function(String name) {
        return functions.get(name);
    }

    /** TLD {@code <validator><validator-class>}（{@link jakarta.servlet.jsp.tagext.TagLibraryValidator}）；无则 null。 */
    public String validatorClass() {
        return validatorClass;
    }

    /** TLD {@code <validator><init-param>}（name → value）。 */
    public Map<String, String> validatorInitParams() {
        return validatorInitParams;
    }

    /** TLD {@code <description>}/{@code <info>}（{@code TagLibraryInfo.getInfoString()}）；可为 null。 */
    public String description() {
        return description;
    }

    /** TLD 根元素 {@code version} 属性（要求的 JSP 版本；{@code getRequiredVersion()}）；可为 null。 */
    public String tldVersion() {
        return tldVersion;
    }

    @Override
    public String toString() {
        return "TagLibrary{uri=" + uri + ", shortName=" + shortName + ", origin=" + origin
                + ", tags=" + tags.size() + ", functions=" + functions.size() + "}";
    }
}
