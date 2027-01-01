package com.openweb.owc.websocket;

import java.nio.ByteBuffer;

import jakarta.websocket.PongMessage;

/** {@link PongMessage} 的简单实现：包装收到的 PONG 帧应用数据。 */
final class WsPongMessage implements PongMessage {

    private final byte[] data;

    WsPongMessage(byte[] data) {
        this.data = data == null ? new byte[0] : data;
    }

    @Override
    public ByteBuffer getApplicationData() {
        return ByteBuffer.wrap(data);
    }

    byte[] data() {
        return data;
    }
}
