package com.openweb.owc.connector;

import java.io.IOException;

import com.openweb.owc.http.Headers;

/**
 * HTTP 协议升级 SPI（WebSocket 等，Phase 6 接入）。
 *
 * <p>连接器只认识本接口，不依赖具体协议实现（owc-websocket 提供实现）。
 * 升级在请求解析完成后、适配器（Servlet 容器）处理前由 Worker 线程判定；
 * 成功升级后连接进入 {@link ConnectionState#UPGRADED}，原始字节经
 * {@link UpgradeHandler} 在 Poller 线程回调。</p>
 */
public interface UpgradeProtocol {

    /** 协议名（如 "websocket"）。 */
    String name();

    /** 依据请求头判断是否可能接管该请求（如 Upgrade: websocket + Connection: Upgrade）。 */
    boolean accepts(Headers requestHeaders);

    /**
     * 创建升级处理器（握手与协议状态机由实现负责）。
     *
     * @param connection 升级连接（发送原始字节 / 关闭）
     * @param request    已解析的原始请求
     * @return 处理器；返回 null 表示不接管该请求（连接器回退普通 HTTP 处理）
     */
    UpgradeHandler newHandler(UpgradeConnection connection, ConnectorRequest request) throws IOException;
}
