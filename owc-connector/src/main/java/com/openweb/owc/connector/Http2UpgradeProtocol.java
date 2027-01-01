package com.openweb.owc.connector;

import java.io.IOException;

/**
 * HTTP/2 扩展 CONNECT 协议升级 SPI（RFC 8441：{@code CONNECT} + {@code :protocol}）。
 *
 * <p>与 HTTP/1.1 的 {@link UpgradeProtocol}（{@code Upgrade: websocket} + 101）不同，HTTP/2 的
 * 升级复用单条流：{@code CONNECT} 请求带 {@code :protocol} 伪头（如 {@code websocket}），
 * 服务端成功时回 {@code :status 200} + 握手响应头，之后该流的 {@code DATA} 帧载荷即隧道协议字节。
 * 连接器只认识本接口（不依赖 owc-websocket）；owc-websocket 的
 * {@code WsUpgradeProtocol} 同时实现 {@link UpgradeProtocol} 与本接口。</p>
 *
 * <p>发现方式：连接器在 {@code NioEndpoint.upgradeProtocols()} 中按 {@link #protocol()} 匹配
 * 扩展 CONNECT 的 {@code :protocol} 值；未找到 → 501。</p>
 *
 * <p>线程模型：{@link #upgrade(Http2UpgradeExchange)} 在 Worker 线程调用（可做端点实例化 /
 * Configurator 钩子）；成功后通过 {@link Http2UpgradeExchange#accept} 回 200 并安装
 * {@link UpgradeHandler}，其 {@code onUpgrade}/{@code onData}/{@code onClose} 由连接器在
 * Poller 线程按序回调（不得阻塞）。</p>
 */
public interface Http2UpgradeProtocol {

    /**
     * 协议 token（对应扩展 CONNECT 的 {@code :protocol} 伪头值，大小写不敏感；如 {@code "websocket"}）。
     */
    String protocol();

    /**
     * 执行扩展 CONNECT 握手（Worker 线程）。
     *
     * <p>实现必须且只能完成一次：成功 → {@link Http2UpgradeExchange#accept}（连接器回
     * {@code :status 200} + 响应头并安装 handler）；失败 → {@link Http2UpgradeExchange#reject}
     * （连接器回普通 HTTP 4xx/5xx 并结束该流，不影响连接上其它流）。</p>
     */
    void upgrade(Http2UpgradeExchange exchange) throws IOException;
}
