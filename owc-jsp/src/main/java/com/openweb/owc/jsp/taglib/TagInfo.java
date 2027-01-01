package com.openweb.owc.jsp.taglib;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TLD {@code <tag>} 模型。
 *
 * <p>2026-12-26：新增 {@code tei-class}（{@link TagExtraInfo}）与 {@code <variable>} 声明。</p>
 */
public final class TagInfo {

    private final String name;
    private final String tagClass;
    private final String tagFile;
    private final String bodyContent;
    private final boolean dynamicAttributes;
    private final Map<String, AttributeInfo> attributes;
    /** TLD {@code <tei-class>}（可为 null）。 */
    private final String teiClass;
    /** TLD {@code <variable>} 声明（按声明顺序）。 */
    private final List<VariableDef> variables;
    /** TLD {@code <display-name>}；可为 null。 */
    private final String displayName;
    /** TLD {@code <description>}/{@code <info>}；可为 null。 */
    private final String infoString;
    /** TLD {@code <icon><small-icon>}；可为 null。 */
    private final String smallIcon;
    /** TLD {@code <icon><large-icon>}；可为 null。 */
    private final String largeIcon;

    public TagInfo(String name, String tagClass, String bodyContent, boolean dynamicAttributes,
                   Map<String, AttributeInfo> attributes) {
        this(name, tagClass, null, bodyContent, dynamicAttributes, attributes, null, List.of());
    }

    /**
     * @param tagClass 标签处理类（{@code <tag-class>}；tag 文件标签为 null）
     * @param tagFile  tag 文件路径（TLD {@code <tag-file><path>}；普通标签为 null）
     */
    public TagInfo(String name, String tagClass, String tagFile, String bodyContent, boolean dynamicAttributes,
                   Map<String, AttributeInfo> attributes) {
        this(name, tagClass, tagFile, bodyContent, dynamicAttributes, attributes, null, List.of());
    }

    public TagInfo(String name, String tagClass, String tagFile, String bodyContent, boolean dynamicAttributes,
                   Map<String, AttributeInfo> attributes, String teiClass, List<VariableDef> variables) {
        this(name, tagClass, tagFile, bodyContent, dynamicAttributes, attributes, teiClass, variables,
                null, null, null, null);
    }

    public TagInfo(String name, String tagClass, String tagFile, String bodyContent, boolean dynamicAttributes,
                   Map<String, AttributeInfo> attributes, String teiClass, List<VariableDef> variables,
                   String displayName, String infoString, String smallIcon, String largeIcon) {
        this.name = name;
        this.tagClass = tagClass;
        this.tagFile = tagFile == null || tagFile.isBlank() ? null : tagFile.trim();
        this.bodyContent = bodyContent == null || bodyContent.isBlank() ? "scriptless" : bodyContent;
        this.dynamicAttributes = dynamicAttributes;
        this.attributes = Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
        this.teiClass = teiClass == null || teiClass.isBlank() ? null : teiClass.trim();
        this.variables = variables == null ? List.of() : List.copyOf(variables);
        this.displayName = displayName == null || displayName.isBlank() ? null : displayName.trim();
        this.infoString = infoString == null || infoString.isBlank() ? null : infoString.trim();
        this.smallIcon = smallIcon == null || smallIcon.isBlank() ? null : smallIcon.trim();
        this.largeIcon = largeIcon == null || largeIcon.isBlank() ? null : largeIcon.trim();
    }

    public String name() {
        return name;
    }

    public String tagClass() {
        return tagClass;
    }

    /** tag 文件路径（TLD {@code <tag-file><path>}）；非 tag 文件标签为 null。 */
    public String tagFile() {
        return tagFile;
    }

    /** 是否由 tag 文件（{@code /WEB-INF/tags/**.tag} 或 jar {@code /META-INF/tags/**.tag[x]}）定义。 */
    public boolean isTagFile() {
        return tagFile != null;
    }

    public String bodyContent() {
        return bodyContent;
    }

    public boolean dynamicAttributes() {
        return dynamicAttributes;
    }

    public Map<String, AttributeInfo> attributes() {
        return attributes;
    }

    public AttributeInfo attribute(String attrName) {
        return attributes.get(attrName);
    }

    /** TLD {@code <tei-class>}（{@link jakarta.servlet.jsp.tagext.TagExtraInfo}）；无则 null。 */
    public String teiClass() {
        return teiClass;
    }

    /** TLD {@code <variable>} 声明（按声明顺序；tag 文件的变量在 {@code <%@ variable %>}）。 */
    public List<VariableDef> variables() {
        return variables;
    }

    /** TLD {@code <display-name>}；可为 null。 */
    public String displayName() {
        return displayName;
    }

    /** TLD {@code <description>}/{@code <info>}；可为 null。 */
    public String infoString() {
        return infoString;
    }

    /** TLD {@code <icon><small-icon>}；可为 null。 */
    public String smallIcon() {
        return smallIcon;
    }

    /** TLD {@code <icon><large-icon>}；可为 null。 */
    public String largeIcon() {
        return largeIcon;
    }
}
