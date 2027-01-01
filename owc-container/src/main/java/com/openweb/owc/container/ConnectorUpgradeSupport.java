package com.openweb.owc.container;

import java.nio.ByteBuffer;

import com.openweb.owc.connector.RequestUpgrade;
import com.openweb.owc.connector.UpgradeConnection;
import com.openweb.owc.connector.UpgradeHandler;
import com.openweb.owc.servlet.ServletUpgradeSupport;

/**
 * 把 owc-servlet 的 {@link ServletUpgradeSupport} 桥接到连接器的 {@link RequestUpgrade}：
 * {@code HttpServletRequest.upgrade(Class)} 的延迟连接接管（请求头后剩余字节 + 后续原始字节 →
 * {@code WebConnection} 流；应用写入 → 连接器写侧）。
 */
final class ConnectorUpgradeSupport implements ServletUpgradeSupport {

    private final RequestUpgrade requestUpgrade;

    ConnectorUpgradeSupport(RequestUpgrade requestUpgrade) {
        this.requestUpgrade = requestUpgrade;
    }

    @Override
    public boolean isUpgraded() {
        return requestUpgrade.isUpgraded();
    }

    @Override
    public Connection takeover(Listener listener) {
        UpgradeHandler handler = new UpgradeHandler() {
            @Override
            public void onUpgrade(ByteBuffer initialData) {
                deliver(initialData);
            }

            @Override
            public void onData(ByteBuffer data) {
                deliver(data);
            }

            @Override
            public void onClose() {
                listener.onClosed();
            }

            private void deliver(ByteBuffer data) {
                if (data == null || !data.hasRemaining()) {
                    return;
                }
                byte[] bytes = new byte[data.remaining()];
                data.get(bytes);
                listener.onData(bytes, 0, bytes.length);
            }
        };
        UpgradeConnection upgraded = requestUpgrade.upgrade(connection -> handler, null);
        if (upgraded == null) {
            return null;
        }
        return new Connection() {
            @Override
            public void write(byte[] data, int offset, int length) {
                if (data == null || length <= 0) {
                    return;
                }
                byte[] copy = new byte[length];
                System.arraycopy(data, offset, copy, 0, length);
                upgraded.send(ByteBuffer.wrap(copy));
            }

            @Override
            public void close() {
                upgraded.close();
            }
        };
    }
}
