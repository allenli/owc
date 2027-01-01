package com.openweb.owc.servlet;

/**
 * Multipart 上传进度回调（OWC 扩展，Servlet 规范无进度 API；2026-12-26，OWC-DESIGN-012 §8）。
 *
 * <p>注册方式（应用自选其一）：</p>
 * <ol>
 *   <li>当前请求属性 {@link #REQUEST_ATTRIBUTE}（如 Filter 中 {@code request.setAttribute(...)}）——优先级最高；</li>
 *   <li>{@code ServletContext} 属性 {@link #CONTEXT_ATTRIBUTE}（如 {@code ServletContextListener.contextInitialized} 中
 *       {@code ctx.setAttribute(...)}）——对整个应用生效。</li>
 * </ol>
 *
 * <p>回调在解析 multipart 请求体的线程上同步调用（即调用 {@code getParts()/getPart()/getParameter()} 的线程）；
 * 流式路径按读取块回调（同一 part 会收到多次 {@code onProgress}），全量缓冲路径按解析块回调。
 * 回调抛出的任何异常都会被吞掉，不影响上传结果（进度是旁路观测，不应成为失败源）。
 * 未注册监听器时零额外开销（仅一次属性查找）。</p>
 *
 * <p>进度字节数为「从请求体读取的原始 part 内容字节」：{@code onPartCompleted(name, bytesRead)} 的
 * {@code bytesRead} 与无 {@code Content-Transfer-Encoding} 时的 {@link jakarta.servlet.http.Part#getSize()} 相等；
 * 有 CTE 解码时 {@code Part.getSize()} 为解码后的内容大小，而进度仍按原始字节计。
 * 嵌套 multipart/mixed 的子 part 不再重复触发进度回调（只统计顶层 part）。</p>
 */
public interface MultipartProgressListener {

    /** 请求属性名：请求级监听器（优先于 context 级）。 */
    String REQUEST_ATTRIBUTE = "owc.multipart.progressListener";
    /** ServletContext 属性名：应用级监听器。 */
    String CONTEXT_ATTRIBUTE = "owc.multipart.progressListener";

    /** 解析开始（contentLength 为声明长度；未知为 -1）。 */
    default void onRequestStarted(long contentLength) {
    }

    /**
     * 一个顶层 part 开始。
     *
     * @param partName     表单字段名（{@code name}，缺失为空串）
     * @param fileName     {@code filename}（非文件 part 为 null）
     * @param declaredSize 该 part 声明的内容长度（流式路径通常为 -1：part 大小在边界出现前未知）
     */
    default void onPartStarted(String partName, String fileName, long declaredSize) {
    }

    /**
     * 已从请求体读取该 part 的 {@code bytesRead} 字节（原始字节，递增）。
     *
     * @param total 声明的 part 大小；未知为 -1
     */
    default void onProgress(String partName, long bytesRead, long total) {
    }

    /** 一个顶层 part 解析完成；{@code bytesRead} 为该 part 原始内容字节数。 */
    default void onPartCompleted(String partName, long bytesRead) {
    }

    /** 整个请求解析完成；{@code totalBytes} 为顶层 part 原始内容字节合计，{@code partCount} 为顶层 part 数。 */
    default void onRequestCompleted(long totalBytes, int partCount) {
    }

    /** 解析失败（{@code partName} 为失败时所在 part，可能为 null）。 */
    default void onError(String partName, Throwable error) {
    }
}
