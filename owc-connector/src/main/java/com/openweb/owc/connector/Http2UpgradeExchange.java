package com.openweb.owc.connector;

import java.util.List;
import java.util.Map;

import com.openweb.owc.http.HttpRequestMessage;

/**
 * 一条 HTTP/2 扩展 CONNECT 流（RFC 8441）的握手交换视图：由连接器在 Worker 线程传给
 * {@link Http2UpgradeProtocol#upgrade(Http2UpgradeExchange)}。
 *
 * <p>请求侧：{@link #request()} 的 method 为 {@code CONNECT}、path/query 来自 {@code :path}、
 * headers 为小写化的普通请求头（{@code :authority} 映射为 {@code host}；连接器已按 RFC 9113
 * 拒绝 {@code connection}/{@code upgrade} 等连接级头）。</p>
 *
 * <p>响应侧：必须且只能调用一次 {@link #accept} 或 {@link #reject}。{@code accept} 后
 * {@code :status 200} 响应头先入队，随后连接器在 Poller 线程调用 handler 的
 * {@code onUpgrade}（此时 {@code @OnOpen} 可写数据），再按序投递握手期间已到达的 DATA 字节；
 * 之后出站字节经 {@link #connection()} 的 {@code send} 转为 DATA 帧（受 HTTP/2 流控与
 * peer MAX_FRAME_SIZE 约束），{@code close()} 表示在待发字节之后以 END_STREAM 结束本流
 * （不关闭整个 HTTP/2 连接）。</p>
 */
public interface Http2UpgradeExchange {

    /** 扩展 CONNECT 请求（method=CONNECT；path 已归一化；headers 不定序、小写）。 */
    HttpRequestMessage request();

    /** {@code :protocol} 伪头值（如 {@code websocket}）。 */
    String protocol();

    /** 连接器校验后与之一致的 {@code :scheme}（TLS 连接 {@code https}，否则 {@code http}）。 */
    String scheme();

    /** {@code :authority} 伪头值（同时映射为请求的 {@code host} 头）。 */
    String authority();

    /** 底层 HTTP/2 连接是否 TLS（h2 over TLS / h2c 明文）。 */
    boolean secure();

    /**
     * 对端客户端证书链（mTLS；TLS 连接且客户端提供了证书时非空，leaf→issuer）。默认空数组。
     * R6B-WS-01 方案 A：容器鉴权门（{@link WsHandshakeAuthorizer}）构造 CLIENT-CERT 请求视图时使用。
     */
    default java.security.cert.X509Certificate[] peerCertificates() {
        return new java.security.cert.X509Certificate[0];
    }

    /** 协商的 TLS cipher suite（非 TLS / 不可得 → null；容器鉴权门透传为请求属性）。 */
    default String cipherSuite() {
        return null;
    }

    /** 协商的对称密钥长度（bits；非 TLS / 不可得 → null）。 */
    default Integer keySize() {
        return null;
    }

    /** 远端地址（容器鉴权门构造临时请求视图用；不可得 → null）。 */
    default String remoteAddr() {
        return null;
    }

    /** 远端端口（不可得 → 0）。 */
    default int remotePort() {
        return 0;
    }

    /** 本地地址（不可得 → null）。 */
    default String localAddr() {
        return null;
    }

    /** 本地端口（不可得 → 0）。 */
    default int localPort() {
        return 0;
    }

    /**
     * 该流写侧视图：{@code send} 把字节按流控切成 DATA 帧发出（任意线程可调用）；
     * {@code close} 在已入队字节之后发送 END_STREAM（仅结束本条流，不关闭连接）。
     */
    UpgradeConnection connection();

    /** 是否已成功接受（:status 200 已入队）。 */
    boolean isAccepted();

    /** 是否已拒绝（已/将回普通 HTTP 响应并结束流）。 */
    boolean isRejected();

    /**
     * 接受升级：发送 {@code :status 200} + 给定响应头（名称大小写不敏感；连接级头/CRLF 值被丢弃；
     * 另外自动补 date/server），随后安装 {@code handler}。
     *
     * @param responseHeaders 握手响应头（如 Sec-WebSocket-Accept / -Protocol / -Extensions / 自定义头）
     * @param handler         升级后的流处理器（onUpgrade/onData/onClose 在 Poller 线程按序回调）
     */
    void accept(Map<String, List<String>> responseHeaders, UpgradeHandler handler);

    /** 拒绝升级（无额外响应头）：回 {@code status} + text/plain 正文并 END_STREAM 结束该流。 */
    default void reject(int status, String detail) {
        reject(status, detail, Map.of());
    }

    /** 拒绝升级：回 {@code status} + 额外响应头（如 426 的 {@code Sec-WebSocket-Version}）+ 正文并结束流。 */
    void reject(int status, String detail, Map<String, String> responseHeaders);
}
