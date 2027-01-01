package com.openweb.owc.jsp.taglib;

/**
 * TLD {@code <attribute>} 模型（含 2026-12-25 真 deferred 的 {@code deferred-value}/{@code deferred-method}）。
 *
 * @param name                      属性名
 * @param required                  是否必填
 * @param rtexprvalue               是否允许请求期表达式（EL / {@code <%= %>}）；默认 true（JSP 2.0+）
 * @param type                      属性 Java 类型（默认 {@code java.lang.String}）
 * @param fragment                  是否为 fragment 属性（P2）
 * @param deferredValue             是否 {@code <deferred-value>}（真 deferred：setter 收 {@code ValueExpression}）
 * @param deferredValueType         {@code <deferred-value><type>}（期望值类型，默认 {@code java.lang.Object}）
 * @param deferredMethod            是否 {@code <deferred-method>}（setter 收 {@code MethodExpression}）
 * @param deferredMethodSignature   {@code <deferred-method><method-signature>}（如 {@code java.lang.String m(java.lang.String)}）
 */
public record AttributeInfo(String name, boolean required, boolean rtexprvalue, String type, boolean fragment,
                            boolean deferredValue, String deferredValueType,
                            boolean deferredMethod, String deferredMethodSignature,
                            boolean typeSpecified) {

    public AttributeInfo {
        if (type == null || type.isBlank()) {
            type = "java.lang.String";
        }
        if (deferredValueType == null || deferredValueType.isBlank()) {
            deferredValueType = "java.lang.Object";
        }
        if (deferredMethodSignature == null) {
            deferredMethodSignature = "";
        }
    }

    /** 兼容构造（无 deferred 标志；显式传入的 type 视为已声明）。 */
    public AttributeInfo(String name, boolean required, boolean rtexprvalue, String type, boolean fragment) {
        this(name, required, rtexprvalue, type, fragment, false, "java.lang.Object", false, "", true);
    }

    /** 兼容构造（9 参数；type 视为已显式声明）。 */
    public AttributeInfo(String name, boolean required, boolean rtexprvalue, String type, boolean fragment,
                         boolean deferredValue, String deferredValueType,
                         boolean deferredMethod, String deferredMethodSignature) {
        this(name, required, rtexprvalue, type, fragment, deferredValue, deferredValueType,
                deferredMethod, deferredMethodSignature, true);
    }

    public static AttributeInfo ofName(String name) {
        return new AttributeInfo(name, false, true, "java.lang.String", false, false, "java.lang.Object",
                false, "", true);
    }

    /** 是否有 deferred 语义（deferred-value 或 deferred-method）。 */
    public boolean deferred() {
        return deferredValue || deferredMethod;
    }
}
