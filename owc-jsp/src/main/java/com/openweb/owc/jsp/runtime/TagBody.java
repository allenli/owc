package com.openweb.owc.jsp.runtime;

import jakarta.servlet.jsp.JspWriter;

/**
 * 生成代码里某个自定义标签体的回调：标签运行时以「体输出 writer」调用它
 * （{@code EVAL_BODY_INCLUDE} → 当前 out；{@code EVAL_BODY_BUFFERED} → {@code BodyContent}；
 * {@code SimpleTag} → {@code JspFragment} 被 invoke 时的 writer）。
 */
@FunctionalInterface
public interface TagBody {
    void invoke(JspWriter out) throws Exception;
}
