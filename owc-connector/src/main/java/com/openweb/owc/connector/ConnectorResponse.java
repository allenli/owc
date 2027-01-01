package com.openweb.owc.connector;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Map;
import java.util.function.Supplier;

import com.openweb.owc.http.HttpResponseMessage;

/**
 * 连接器层响应视图：RequestAdapter 通过它写入响应。
 *
 * <p>HTTP/1.1：响应体先写入内存缓冲，由连接器在请求结束时统一序列化（{@link #supportsStreaming()} = false）。
 * HTTP/2（2026-12-26）：支持应用层增量流式响应——首次 {@link #flush()} 先发 HEADERS（状态与当前响应头），
 * 之后每次 {@link #flush()} 把 {@link #output()} 中新增字节按流控以 DATA 帧发送，
 * {@link #finishStreaming()} 发送剩余字节并以 END_STREAM 收尾。</p>
 */
public interface ConnectorResponse {

    HttpResponseMessage message();

    /** 响应体输出流（写入缓冲；由连接器统一序列化并计算 Content-Length）。 */
    OutputStream output();

    /** 刷出缓冲：HTTP/2 流式模式下把已写字节增量发送；HTTP/1.1 为内存缓冲（不改变语义）。 */
    void flush() throws IOException;

    /** 连接器是否支持应用层增量流式响应（HTTP/2 = true；HTTP/1.1 = false → 整包缓冲）。 */
    default boolean supportsStreaming() {
        return false;
    }

    /**
     * R4（2026-12-27）：本连接器的流式响应是否保留「声明 Content-Length 达到即自动提交」语义
     * （HTTP/1.1 流式：是；HTTP/2：否——h2 需保持整包缓冲直到上限检查/显式 flush）。
     */
    default boolean autoCommitOnContentLength() {
        return false;
    }

    /**
     * 流式响应收尾：把 {@link #output()} 中尚未发送的字节发出，并以 END_STREAM 结束该流。
     * 仅在 {@link #supportsStreaming()} 为 true 且已通过 {@link #flush()} 开始流式后有效；否则无操作。
     * （HTTP/2：由容器在请求结束（commit）时调用；HTTP/1.1：无操作。）
     */
    default void finishStreaming() throws IOException {
    }

    /**
     * 声明响应 trailer 字段（Servlet 4.0 {@code HttpServletResponse.setTrailerFields} 的连接器入口；
     * 2026-12-26 第三轮 E + 第四轮 HTTP/1.1）：{@code supplier} 在响应收尾时求值（null = 未设置/清除）。HTTP/2 在
     * END_STREAM 前以 trailing HEADERS 发送；**HTTP/1.1（缓冲响应，2026-12-26 第四轮）**：非空 trailers →
     * 自动 chunked + 尾部字段发送（空体亦可；HTTP/1.0/HEAD/1xx·204·304 忽略；无 trailers 保持原 Content-Length）。
     * 容器在提交响应头时调用。
     */
    default void setTrailerFields(Supplier<Map<String, String>> supplier) {
    }
}
