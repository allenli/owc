package com.openweb.owc.jsp.taglib;

/**
 * TLD {@code <tag><variable>} / tag 文件 {@code <%@ variable %>} 声明（2026-12-26）。
 *
 * <p>两种命名方式（互斥）：</p>
 * <ul>
 *   <li>{@code name-given}：变量名固定；</li>
 *   <li>{@code name-from-attribute}：变量名取自标签某个属性的字面量值，{@code alias} 为调用页面中的变量名。</li>
 * </ul>
 *
 * @param nameGiven          固定变量名（可为 null）
 * @param nameFromAttribute  以该属性的字面量值作为变量名（可为 null）
 * @param alias              调用页面中的变量名（name-from-attribute 时必填；name-given 时可省，默认同 name-given）
 * @param variableClass      变量类型（默认 {@code java.lang.String}）
 * @param declare            是否由容器声明脚本变量（默认 true）
     * @param scope              {@code NESTED}（默认，TLD/@variable 规范默认）/ {@code AT_BEGIN} / {@code AT_END}
 */
public record VariableDef(String nameGiven, String nameFromAttribute, String alias, String variableClass,
                          boolean declare, String scope) {

    public static final String AT_BEGIN = "AT_BEGIN";
    public static final String NESTED = "NESTED";
    public static final String AT_END = "AT_END";

    public VariableDef {
        variableClass = variableClass == null || variableClass.isBlank() ? "java.lang.String" : variableClass.trim();
        scope = scope == null || scope.isBlank() ? NESTED : scope.trim();
    }

    /** 是否使用 {@code name-from-attribute} 命名。 */
    public boolean fromAttribute() {
        return nameFromAttribute != null && !nameFromAttribute.isBlank();
    }
}
