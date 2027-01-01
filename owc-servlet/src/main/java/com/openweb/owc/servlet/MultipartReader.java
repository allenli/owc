package com.openweb.owc.servlet;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Part;

/**
 * 增量/流式 multipart 解析的 OWC 公共入口（2026-12-26，OWC-DESIGN-012 §8）。
 *
 * <p>Servlet 规范只允许容器通过 {@code HttpServletRequest.getParts()/getPart()} 暴露解析结果；
 * 本类把同一套流式解析器开放给应用（例如从任意 {@link InputStream} 解析一份 multipart 数据）。</p>
 *
 * <p>语义：</p>
 * <ul>
 *   <li>从 {@code body} 增量读取（内部 8KB 窗口），不把整个请求体复制成 {@code byte[]}；
 *       part 内容 ≤ {@code fileSizeThreshold} 驻留内存，超过则直接写入 {@code location} 下的
 *       {@code owc_mp_*.tmp}（POSIX 600）；</li>
 *   <li>读到 closing boundary 即停；epilogue 留在流中（调用方拥有并负责关闭输入流，本类不关闭）；</li>
 *   <li>{@code maxRequestSize}（传 {@code declaredContentLength} 时先按声明长度校验，否则按实际读取字节计数）、
 *       {@code maxFileSize}、落盘总配额 {@code owc.multipart.maxSpillBytes} 超限 → {@code IllegalStateException}；
 *       语法错误 / 缺 boundary / 无 config → {@code ServletException}；</li>
 *   <li>嵌套 {@code multipart/mixed} 子 part 通过 {@link MultipartPart#getNestedParts()} 读取；
 *       {@code Content-Transfer-Encoding: base64 / quoted-printable} 自动解码；</li>
 *   <li>临时文件生命周期：本类不自动清理（没有请求收尾）；调用方负责调用
 *       {@link Part#delete()} 或按 {@link MultipartTempFiles} 自行管理（容器 {@code getParts()} 路径由容器清理）。</li>
 * </ul>
 *
 * <p>注意：这是 OWC 扩展 API（非 Servlet 规范）；应用若只需标准行为，请用 {@code request.getParts()}。
 * {@code getParts()} 在 HTTP/1.1 固定 Content-Length 的 multipart 请求上同样走此流式解析器。</p>
 */
public final class MultipartReader {

    private MultipartReader() {
    }

    /** 解析 multipart 流（不回调进度；声明长度未知 → -1）。 */
    public static List<Part> parse(InputStream body, String contentType, MultipartConfigElement config,
                                   String location) throws IOException, ServletException {
        return parse(body, contentType, config, location, -1L, null);
    }

    /** 解析 multipart 流并回调进度（声明长度未知 → -1）。 */
    public static List<Part> parse(InputStream body, String contentType, MultipartConfigElement config,
                                   String location, MultipartProgressListener listener)
            throws IOException, ServletException {
        return parse(body, contentType, config, location, -1L, listener);
    }

    /**
     * 解析 multipart 流。
     *
     * @param body                  multipart 字节流（调用方拥有；本类不关闭）
     * @param contentType           {@code multipart/form-data; boundary=...}（嵌套时可为 multipart/mixed）
     * @param config                限额 / 落盘阈值 / 位置（必填）
     * @param location              落盘目录（空 → {@code java.io.tmpdir}）
     * @param declaredContentLength 声明的请求体长度（Content-Length）；未知传 -1
     * @param listener              进度监听器（可为 null）
     * @return 按出现顺序的顶层 {@link Part}
     */
    public static List<Part> parse(InputStream body, String contentType, MultipartConfigElement config,
                                   String location, long declaredContentLength, MultipartProgressListener listener)
            throws IOException, ServletException {
        if (config == null) {
            throw new ServletException("No multipart config (MultipartConfigElement) supplied to MultipartReader");
        }
        if (body == null) {
            throw new ServletException("Multipart body stream must not be null");
        }
        List<PartImpl> parsed = MultipartParser.parseStream(body, contentType, config, location, listener,
                declaredContentLength);
        List<Part> out = new ArrayList<>(parsed.size());
        out.addAll(parsed);
        return Collections.unmodifiableList(out);
    }
}
