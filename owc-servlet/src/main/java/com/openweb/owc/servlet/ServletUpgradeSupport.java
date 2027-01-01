package com.openweb.owc.servlet;

/**
 * Servlet 3.1/6.0 HTTP 升级（{@code HttpServletRequest.upgrade(Class)}）的容器支持 SPI。
 *
 * <p>owc-servlet 不依赖连接器：owc-container 在派发前为每个请求注入实现（连接器延迟接管），
 * {@link RequestImpl#upgrade(Class)} 经此接管底层连接，并以原始字节流语义的
 * {@link jakarta.servlet.http.WebConnection} 交给 {@code HttpUpgradeHandler}。</p>
 *
 * <p>WebSocket 程序化升级（{@code ServerContainer.upgradeHttpToWebSocket}）直接使用
 * owc-connector 的 {@code RequestUpgrade}（Servlet 请求属性），不走本接口。</p>
 */
public interface ServletUpgradeSupport {

    /**
     * 接管当前请求的底层连接（请求处理线程调用）。成功返回写侧句柄后，连接器不再写回正常
     * HTTP 响应；请求头之后已读入缓冲的剩余字节与后续字节都经 {@code listener} 回调
     * （连接器线程，不得阻塞）。
     *
     * @param listener 连接读取侧/关闭回调
     * @return 接管句柄；null 表示连接不可升级（已升级 / 状态不符）
     */
    Connection takeover(Listener listener);

    /**
     * 当前请求是否已被升级接管（含 WebSocket 程序化升级直接经连接器 {@code RequestUpgrade} 接管、
     * 未走 {@link RequestImpl#upgrade(Class)} 的情形）。
     */
    default boolean isUpgraded() {
        return false;
    }

    /** 连接读取侧回调（连接器线程）。 */
    interface Listener {

        /** 原始字节到达（在 {@code data[offset, offset+length)}）；回调返回后数组不再被引用。 */
        void onData(byte[] data, int offset, int length);

        /** 底层连接关闭（幂等回调一次）。 */
        void onClosed();
    }

    /** 接管后的原始连接写侧（线程安全）。 */
    interface Connection {

        /** 写出原始字节（连接器内部复制并排队，由 Poller 线程串行写出）。 */
        void write(byte[] data, int offset, int length);

        /** 关闭底层连接（幂等）。 */
        void close();
    }
}
