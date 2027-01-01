package com.openweb.owc.servlet;

import jakarta.servlet.ServletException;

/**
 * 异常链处理的单一来源（Servlet 6.0 §10.1 error-page / 容器失败处理）。
 *
 * <p>此前 {@code ContainerAdapter.rootCause} 与 {@code StandardContext.errorPageException}
 * 各维护一份 {@code ServletException.getRootCause()} 解包规则；二者语义必须一致：</p>
 * <ul>
 *   <li>只有 {@link ServletException#getRootCause()} 非 null 时才沿它下钻（{@code getCause()} 链不主动
 *       解包）；</li>
 *   <li>防御自引用/过深链：{@code rootCause != self} 且最多 16 层；</li>
 *   <li>error-page 命中判定仍按完整异常链（{@link ServletException#getRootCause()} 优先于
 *       {@code getCause()}，见 {@link #nextErrorChainLink(Throwable)}）逐项匹配；只有「按 root cause
 *       命中 / 无匹配回退」时才使用 {@link #rootCause(Throwable)}。</li>
 * </ul>
 *
 * <p><b>error-page 包装例外</b>：{@code errorpage1} 的 {@code TestServletException(TestException)}
 * 按 wrapper 注册 error-page 时应报告 wrapper 本身（{@code StandardContext.errorPageException}），
 * 不得再经 {@link #rootCause(Throwable)} 二次解包；仅按 root cause 注册时才报告解包结果。调用方
 * {@code ContainerAdapter.setErrorAttributes} 不再做任何解包，只写入已解析的异常对象。</p>
 */
public final class ThrowableSupport {

    /** 解包深度上限（防御恶意/环路 ServletException 链）。 */
    private static final int MAX_ROOT_CAUSE_DEPTH = 16;

    private ThrowableSupport() {
    }

    /**
     * 提取 {@link ServletException} 的 root cause：沿 {@code getRootCause()} 下钻（最多 16 层，
     * 自引用即停）；非 ServletException 或 root cause 为 null 时返回当前异常本身。
     *
     * <p>null 输入返回 null；普通 {@code getCause()} 链（非 ServletException）保持原样，不在此解包。</p>
     */
    public static Throwable rootCause(Throwable failure) {
        Throwable t = failure;
        for (int depth = 0; t instanceof ServletException se && se.getRootCause() != null
                && se.getRootCause() != t && depth < MAX_ROOT_CAUSE_DEPTH; depth++) {
            t = se.getRootCause();
        }
        return t;
    }

    /**
     * error-page 异常链的下一个节点：{@link ServletException#getRootCause()} 优先，否则
     * {@code getCause()}（调用方用 identity set 防环）。仅用于「沿完整链逐项匹配
     * {@code <exception-type>}」的遍历，不用于最终 root cause 报告。
     */
    public static Throwable nextErrorChainLink(Throwable current) {
        if (current instanceof ServletException se && se.getRootCause() != null) {
            return se.getRootCause();
        }
        return current.getCause();
    }
}
