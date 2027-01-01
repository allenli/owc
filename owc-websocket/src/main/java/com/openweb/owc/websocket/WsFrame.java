package com.openweb.owc.websocket;

/**
 * 一枚已解出的 WebSocket 帧（RFC 6455 §5.2）。
 *
 * <p>{@link #rsv1()} 仅在协商了 {@code permessage-deflate}（RFC 7692）时有意义：
 * 数据消息首帧置 1 表示该消息的载荷为压缩数据；续帧与控制帧必须为 0（由解码器强制）。</p>
 */
public final class WsFrame {

    public static final int OP_CONTINUATION = 0x0;
    public static final int OP_TEXT = 0x1;
    public static final int OP_BINARY = 0x2;
    public static final int OP_CLOSE = 0x8;
    public static final int OP_PING = 0x9;
    public static final int OP_PONG = 0xA;

    private final boolean fin;
    private final boolean rsv1;
    private final int opcode;
    private final byte[] payload;

    public WsFrame(boolean fin, int opcode, byte[] payload) {
        this(fin, false, opcode, payload);
    }

    public WsFrame(boolean fin, boolean rsv1, int opcode, byte[] payload) {
        this.fin = fin;
        this.rsv1 = rsv1;
        this.opcode = opcode;
        this.payload = payload == null ? new byte[0] : payload;
    }

    public boolean fin() {
        return fin;
    }

    /** RSV1 位：permessage-deflate 压缩消息首帧为 true；其余（含未协商扩展时）为 false。 */
    public boolean rsv1() {
        return rsv1;
    }

    public int opcode() {
        return opcode;
    }

    public byte[] payload() {
        return payload;
    }

    public boolean isControl() {
        return (opcode & 0x8) != 0;
    }

    @Override
    public String toString() {
        return "WsFrame[fin=" + fin + ", rsv1=" + rsv1 + ", opcode=0x" + Integer.toHexString(opcode)
                + ", len=" + payload.length + ']';
    }
}
