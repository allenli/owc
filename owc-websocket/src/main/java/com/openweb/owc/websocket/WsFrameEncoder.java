package com.openweb.owc.websocket;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ThreadLocalRandom;

/**
 * WebSocket 帧编码（RFC 6455 §5.2）。服务端→客户端帧不掩码；测试/客户端辅助可掩码。
 *
 * <p>RSV1 仅用于 permessage-deflate 压缩消息的首帧（RFC 7692 §6）。</p>
 */
public final class WsFrameEncoder {

    private WsFrameEncoder() {
    }

    /** 服务端→客户端帧（不掩码，RSV1=0）。 */
    public static byte[] encode(boolean fin, int opcode, byte[] payload) {
        return encode(fin, false, opcode, payload);
    }

    /** 服务端→客户端帧（不掩码，可设置 RSV1）。 */
    public static byte[] encode(boolean fin, boolean rsv1, int opcode, byte[] payload) {
        byte[] data = payload == null ? new byte[0] : payload;
        int headerLen = 2 + (data.length < 126 ? 0 : data.length <= 0xFFFF ? 2 : 8);
        byte[] out = new byte[headerLen + data.length];
        out[0] = (byte) ((fin ? 0x80 : 0) | (rsv1 ? 0x40 : 0) | (opcode & 0x0F));
        if (data.length < 126) {
            out[1] = (byte) data.length;
        } else if (data.length <= 0xFFFF) {
            out[1] = 126;
            out[2] = (byte) (data.length >>> 8);
            out[3] = (byte) data.length;
        } else {
            out[1] = 127;
            long len = data.length;
            for (int i = 0; i < 8; i++) {
                out[2 + i] = (byte) (len >>> (56 - 8 * i));
            }
        }
        System.arraycopy(data, 0, out, headerLen, data.length);
        return out;
    }

    /** 客户端→服务端帧（掩码；测试用，RSV1=0）。 */
    public static byte[] encodeMasked(boolean fin, int opcode, byte[] payload, byte[] mask) {
        return encodeMasked(fin, false, opcode, payload, mask);
    }

    /** 客户端→服务端帧（掩码；测试用，可设置 RSV1）。 */
    public static byte[] encodeMasked(boolean fin, boolean rsv1, int opcode, byte[] payload, byte[] mask) {
        byte[] data = payload == null ? new byte[0] : payload;
        int headerLen = 2 + (data.length < 126 ? 0 : data.length <= 0xFFFF ? 2 : 8) + 4;
        byte[] out = new byte[headerLen + data.length];
        out[0] = (byte) ((fin ? 0x80 : 0) | (rsv1 ? 0x40 : 0) | (opcode & 0x0F));
        if (data.length < 126) {
            out[1] = (byte) (0x80 | data.length);
        } else if (data.length <= 0xFFFF) {
            out[1] = (byte) (0x80 | 126);
            out[2] = (byte) (data.length >>> 8);
            out[3] = (byte) data.length;
        } else {
            out[1] = (byte) (0x80 | 127);
            long len = data.length;
            for (int i = 0; i < 8; i++) {
                out[2 + i] = (byte) (len >>> (56 - 8 * i));
            }
        }
        byte[] m = mask == null ? randomMask() : mask;
        int maskPos = headerLen - 4;
        System.arraycopy(m, 0, out, maskPos, 4);
        for (int i = 0; i < data.length; i++) {
            out[headerLen + i] = (byte) (data[i] ^ m[i & 3]);
        }
        return out;
    }

    public static byte[] close(int code, String reason) {
        return encode(true, WsFrame.OP_CLOSE, closePayload(code, reason));
    }

    /**
     * CLOSE 帧 payload：2 字节 code + UTF-8 reason（最多 123 字节）。reason 超过 123 字节时在
     * 字符边界截断——RFC 6455 §5.5.1 要求 reason 是合法 UTF-8，不能把多字节字符切成半个。
     */
    public static byte[] closePayload(int code, String reason) {
        byte[] reasonBytes = reason == null ? new byte[0] : reason.getBytes(StandardCharsets.UTF_8);
        int n = Math.min(reasonBytes.length, 123);
        if (n < reasonBytes.length) {
            // reasonBytes[n] 是第一个未包含的字节；若它是续字节（10xxxxxx）说明截断点落在字符内 →
            // 回退到该字符的起始字节之前。
            while (n > 0 && (reasonBytes[n] & 0xC0) == 0x80) {
                n--;
            }
        }
        byte[] payload = new byte[2 + n];
        payload[0] = (byte) (code >>> 8);
        payload[1] = (byte) code;
        System.arraycopy(reasonBytes, 0, payload, 2, n);
        return payload;
    }

    public static byte[] ping(byte[] payload) {
        return encode(true, WsFrame.OP_PING, payload);
    }

    public static byte[] pong(byte[] payload) {
        return encode(true, WsFrame.OP_PONG, payload);
    }

    public static byte[] randomMask() {
        byte[] mask = new byte[4];
        ThreadLocalRandom.current().nextBytes(mask);
        return mask;
    }
}
