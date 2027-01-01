package com.openweb.owc.servlet;

import java.util.Collection;

import jakarta.servlet.http.Part;

/**
 * 带 OWC 扩展能力的 multipart {@link Part} 视图（2026-12-26，OWC-DESIGN-012 §8）。
 *
 * <p>Servlet 规范没有「嵌套 multipart」API：{@code getParts()/getPart(name)} 只返回顶层 part。
 * 当某个顶层 part 的 {@code Content-Type} 为 {@code multipart/mixed; boundary=...}（RFC 2046 嵌套）时，
 * 解析器会递归解析其内容；应用可把 {@code Part} 向下转型为本接口读取子 part：</p>
 *
 * <pre>{@code
 * for (Part p : request.getParts()) {
 *     if (p instanceof MultipartPart mp && mp.isNestedMultipart()) {
 *         for (Part child : mp.getNestedParts()) { ... }
 *     }
 * }
 * }</pre>
 *
 * <p>嵌套解析为 OWC 扩展（非 Servlet 规范）：子 part 的内容同样受 {@code maxFileSize} 与
 * {@code fileSizeThreshold} 约束；总大小由父 part 的内容大小（已计入 {@code maxRequestSize}）天然限定，
 * 不重复计入请求体上限；递归深度受 {@code owc.multipart.maxNestingDepth} 限制（默认 4）。</p>
 */
public interface MultipartPart extends Part {

    /** 该 part 是否承载了已解析的嵌套 multipart/mixed 内容。 */
    boolean isNestedMultipart();

    /** 嵌套子 part（按出现顺序）；非嵌套 part 返回空集合。子 part 不再继续实现本接口时可递归向下转型。 */
    Collection<Part> getNestedParts();
}
