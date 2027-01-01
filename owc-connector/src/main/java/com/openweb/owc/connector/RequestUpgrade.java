package com.openweb.owc.connector;

import java.nio.ByteBuffer;

/**
 * 请求处理期间的延迟连接接管（Servlet 3.1/6.0 {@code HttpServletRequest.upgrade} 与
 * WebSocket 程序化升级 {@code ServerContainer.upgradeHttpToWebSocket} 共用）。
 *
 * <p>与 {@link UpgradeProtocol} 的「适配器（Servlet 容器）处理前升级」不同，本接口允许容器在
 * 请求处理过程中（Worker 线程）接管当前连接：连接器不再写回正常 HTTP 响应，改为在 Poller 线程
 * 把请求头之后的剩余字节交给 {@link UpgradeHandler}，后续字节经 {@code onData} 回调，写字节经
 * {@link UpgradeConnection#send} 发出。</p>
 *
 * <p>Servlet 请求属性名 {@link #REQUEST_ATTRIBUTE} 下由 owc-container 在派发前放入当前请求的
 * {@code ConnectorRequest}（实现本接口）；owc-websocket 的
 * {@code WsServerContainer.upgradeHttpToWebSocket} 通过该属性取得本接口。</p>
 */
public interface RequestUpgrade {

    /** Servlet 请求属性名：当前请求的连接接管入口（owc-container 在派发前设置）。 */
    String REQUEST_ATTRIBUTE = "com.openweb.owc.connector.RequestUpgrade";

    /**
     * 接管当前连接（请求处理线程调用；成功后连接器不再写正常 HTTP 响应）。
     *
     * <p>连接器在 Poller 线程先写出 {@code prelude}（不为空时），再调用
     * {@code handler.onUpgrade(initialData)}（initialData 为已读缓冲中请求之后的剩余字节）。</p>
     *
     * @param handlerFactory 用连接写侧视图创建升级处理器（如 WebSocket 的 {@code WsConnection}）
     * @param prelude        接管后先写出的原始字节（如 101 响应）；可为 null
     * @return 连接写侧视图；null 表示请求不可升级（已升级 / 响应已提交 / 非 HTTP/1.x 等）
     */
    default UpgradeConnection upgrade(UpgradeHandlerFactory handlerFactory, ByteBuffer prelude) {
        return null;
    }

    /** 当前请求是否已被接管（已升级）。 */
    default boolean isUpgraded() {
        return false;
    }

    /** 用连接写侧视图创建 {@link UpgradeHandler}。 */
    @FunctionalInterface
    interface UpgradeHandlerFactory {
        UpgradeHandler create(UpgradeConnection connection);
    }
}
