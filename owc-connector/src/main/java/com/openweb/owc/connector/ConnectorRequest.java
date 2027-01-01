package com.openweb.owc.connector;

import java.util.List;
import java.util.Map;

import com.openweb.owc.http.HttpRequestMessage;
import com.openweb.owc.http.RequestBodySource;

/**
 * 连接器层请求视图：给 RequestAdapter 的输入。
 *
 * <p>同时是请求处理期间延迟连接接管的入口（{@link RequestUpgrade}）：Servlet 升级 /
 * WebSocket 程序化升级在适配器处理过程中调用 {@link #upgrade}。</p>
 */
public interface ConnectorRequest extends RequestUpgrade {

    HttpRequestMessage message();

    RequestBodySource body();

    /**
     * 当前请求体是否为流式源（2026-12-26，OWC-DESIGN-012 §8）：true → {@link #body()} 为边到边喂入的
     * 增量源、{@link #message()}.body() 为空数组（HTTP/1.1 固定 Content-Length 的 multipart 请求）；
     * false → 既有全量缓冲（{@link #body()} 为基于 {@code message.body()} 的 ByteArray 源）。
     */
    default boolean isBodyStreaming() {
        return false;
    }

    /**
     * 请求末尾 trailer 字段（Servlet 4.0 {@code HttpServletRequest.getTrailerFields()} 的连接器来源；
     * 2026-12-26）：HTTP/2 尾随 HEADERS（trailing HEADERS，END_STREAM）与 HTTP/1.1 chunked trailers（第四轮）
     * 解析校验后的字段；无 trailers → 空 map。返回不可变 map（字段名小写、同名多值按到达顺序以 {@code ", "} 连接）。
     * HTTP/1.1 非 chunked / 非流式缓冲请求默认空 map 且就绪；chunked 流式请求在终止 chunk + trailers 后由
     * {@link #areTrailerFieldsReady()} 置就绪。
     */
    default Map<String, String> trailerFields() {
        return Map.of();
    }

    /**
     * 请求 trailers 是否已就绪（Servlet 4.0 {@code isTrailerFieldsReady()}）：HTTP/2 在收到 {@code END_STREAM}
     * （或带 END_STREAM 的尾随 HEADERS）后为 true；流式请求体（{@link #isBodyStreaming()}）在请求体尚未结束时
     * 为 false。非流式缓冲请求派发时已就绪 → 默认 true。
     */
    default boolean areTrailerFieldsReady() {
        return true;
    }

    String remoteAddr();

    int remotePort();

    String localAddr();

    int localPort();

    /** 是否 TLS 连接（Phase 6 HTTPS 起为 true）。 */
    boolean secure();

    Object attribute(String name);

    void attribute(String name, Object value);

    /**
     * 对端客户端证书链（mTLS 2026-12-25；TLS 连接且客户端提供了证书时非空，按 leaf→issuer 顺序）。
     * 默认空数组（测试桩/非 TLS 实现无需覆盖）。
     */
    default java.security.cert.X509Certificate[] peerCertificates() {
        return new java.security.cert.X509Certificate[0];
    }

    /**
     * HTTP/2 服务端推送入口（Servlet 6.0 {@code PushBuilder}）：连接器为支持 push 的 HTTP/2 请求提供非 null 回调，
     * 由 {@code ContainerAdapter} 转成 Servlet 层 {@code RequestData.PushHandler}。HTTP/1.1 / 管理面 / 回显适配器
     * → null（{@code HttpServletRequest.newPushBuilder()} 返回 null）。
     */
    default PushHandler pushHandler() {
        return null;
    }

    /**
     * 一次服务端推送的回调：{@code method} 为 GET（或 HEAD）；{@code path} 为以 {@code /} 开头的完整路径
     * （含 context path，可带查询串）；{@code queryString} 可再追加查询串；{@code headers} 为已小写化的普通
     * 请求头（不得含伪头 / 连接级头）。返回 true 表示 PUSH_PROMISE 已入队（客户端仍可拒绝）。
     */
    @FunctionalInterface
    interface PushHandler {
        boolean push(String method, String path, String queryString, Map<String, List<String>> headers);
    }

    /**
     * 协商的 TLS cipher suite（Servlet 6.0 §6.5 {@code jakarta.servlet.request.cipher_suite} 请求属性来源；
     * 非 TLS / 未握手 → null）。
     */
    default String cipherSuite() {
        return null;
    }

    /**
     * 协商的对称密钥长度（bits；Servlet 6.0 §6.5 {@code jakarta.servlet.request.key_size} 请求属性来源；
     * 非 TLS / 无法判定 → null）。
     */
    default Integer keySize() {
        return null;
    }
}
