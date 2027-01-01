package com.openweb.owc.servlet;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Servlet 兼容状态标注（docs/design/servlet-compatibility.md 第 5 节）。
 *
 * <p>未完整实现的规范能力必须以此标注，禁止用固定值桩冒充完成。</p>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface CompatibilityStatus {

    Status value();

    /** 计划阶段（如 "Phase 6"），SUPPORTED 时可留空。 */
    String phase() default "";

    String note() default "";

    enum Status {
        SUPPORTED,
        PARTIAL,
        PLANNED,
        NOT_PLANNED
    }
}
