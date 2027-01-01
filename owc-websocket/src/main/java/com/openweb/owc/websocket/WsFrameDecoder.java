package com.openweb.owc.websocket;

/**
 * WebSocket 入站帧增量解码器（客户端→服务端：强制掩码；校验 RSV/保留 opcode/控制帧规则/最小长度编码）。
 *
 * <p>RSV 位默认必须为 0；仅当协商了 {@code permessage-deflate} 并调用 {@link #setAllowRsv1(boolean)} 后，
 * 才允许数据消息首帧置 RSV1=1（RFC 7692 §6）。控制帧与续帧的 RSV1 永远非法。</p>
 */
public final class WsFrameDecoder {

    /**
     * 单帧硬上限（payload 字节，64 MiB）：无论 {@code maxMessageSize} 配置多大，任何数据帧的线格式
     * payload 都不得超过它（{@link WsConnection} 取 {@code min(maxMessageSize, MAX_FRAME_SIZE)}）。
     */
    public static final int MAX_FRAME_SIZE = 64 * 1024 * 1024;

    /**
     * {@link WsConnection#onData} 每次喂给解码器的分片大小：配合 {@link #append} 的硬性缓冲上限，
     * 保证在解析出帧头之前也不会把超过上限的字节整块读入内存（未完成帧最多缓冲
     * {@code maxFrameSize + 14 + FEED_CHUNK_SIZE} 字节）。
     */
    public static final int FEED_CHUNK_SIZE = 16 * 1024;

    /** 最大帧头长度：2 字节基础头 + 8 字节 64 位扩展长度 + 4 字节掩码。 */
    private static final int MAX_FRAME_HEADER = 14;
    private static final int INITIAL_BUFFER_SIZE = 1024;

    private byte[] buffer = new byte[INITIAL_BUFFER_SIZE];
    private int size;
    private boolean allowRsv1;
    /**
     * 是否要求入站帧必须掩码：true（默认，服务端读取客户端帧）/ false（客户端读取服务端帧，
     * 服务端帧不得掩码）。两者共用同一套帧头/长度/RSV/控制帧校验，避免两份解析器。
     */
    private boolean expectMasked = true;
    /** 数据帧 payload 上限；默认 64 MiB，可被 {@link #setMaxFrameSize(int)} 收紧（不会超过硬上限）。 */
    private int maxFrameSize = MAX_FRAME_SIZE;
    /** append 超过硬性缓冲上限（恶意/异常调用方一次喂入过多未解析字节）：下一次 next() 报 1009。 */
    private boolean overflow;

    /** 是否允许数据消息首帧的 RSV1 位（协商了 permessage-deflate 时为 true）。 */
    public void setAllowRsv1(boolean allowRsv1) {
        this.allowRsv1 = allowRsv1;
    }

    public boolean isAllowRsv1() {
        return allowRsv1;
    }

    /** 设置是否要求入站帧带掩码（默认 true = 服务端模式；客户端读取服务端帧时设为 false）。 */
    public void setExpectMasked(boolean expectMasked) {
        this.expectMasked = expectMasked;
    }

    public boolean isExpectMasked() {
        return expectMasked;
    }

    /** 当前缓冲区中尚未组成完整帧的字节数（EOF 时用于区分正常结束与截断帧）。 */
    public int bufferedBytes() {
        return size;
    }

    /**
     * 设置数据帧允许的最大 payload 字节数（R9-DEPLOY-01）：解析出帧头长度后立即比较，
     * 超过即抛 1009，不再等整帧到齐。控制帧仍只受 RFC 6455 的 125 字节限制。
     *
     * <p>上限不会超过 {@link #MAX_FRAME_SIZE}（硬上限）；负数按 0 处理。</p>
     */
    public void setMaxFrameSize(int maxFrameSize) {
        this.maxFrameSize = Math.max(0, Math.min(maxFrameSize, MAX_FRAME_SIZE));
    }

    public int maxFrameSize() {
        return maxFrameSize;
    }

    /**
     * 解码器缓冲区的硬性上限：一个最大合法帧的线格式长度 + 一次喂入分片。
     * 控制帧独立于 maxMessageSize（最长 125 字节 payload），故对很小的 maxFrameSize 取 {@code max(maxFrameSize, 125)}
     * 作为帧体上界，避免合法的分片 PING/CLOSE 被缓冲上限误伤。
     */
    private long maxBufferedBytes() {
        return Math.max((long) maxFrameSize, 125L) + MAX_FRAME_HEADER + FEED_CHUNK_SIZE;
    }

    public void append(byte[] data) {
        append(data, 0, data.length);
    }

    public void append(byte[] data, int offset, int length) {
        if (length <= 0) {
            return;
        }
        if (offset < 0 || offset > data.length - length) {
            throw new IndexOutOfBoundsException("offset=" + offset + ", length=" + length
                    + ", data.length=" + data.length);
        }
        long hardLimit = maxBufferedBytes();
        if ((long) size + length > hardLimit) {
            // 永不无界增长：只保留到硬上限，剩余字节丢弃并置 overflow，下一次 next() 以 1009 关闭。
            // WsConnection 按 FEED_CHUNK_SIZE 分片喂入，合法帧不会走到这里。
            overflow = true;
            long room = hardLimit - size;
            length = room <= 0 ? 0 : (int) Math.min(room, length);
            if (length == 0) {
                return;
            }
        }
        if (size + length > buffer.length) {
            long grown = Math.max((long) buffer.length * 2, (long) size + length);
            int newCapacity = (int) Math.min(grown, Math.max(hardLimit, buffer.length));
            byte[] next = new byte[newCapacity];
            System.arraycopy(buffer, 0, next, 0, size);
            buffer = next;
        }
        System.arraycopy(data, offset, buffer, size, length);
        size += length;
    }

    public int buffered() {
        return size;
    }

    /**
     * 尝试解出一枚完整帧；数据不完整返回 null。
     *
     * @throws WsProtocolException 协议违规（携带关闭码，通常 1002/1009）
     */
    public WsFrame next() throws WsProtocolException {
        if (overflow) {
            throw new WsProtocolException(1009, "frame buffer limit exceeded (max frame " + maxFrameSize
                    + " bytes)");
        }
        if (size < 2) {
            return null;
        }
        int b0 = buffer[0] & 0xFF;
        int b1 = buffer[1] & 0xFF;
        boolean fin = (b0 & 0x80) != 0;
        int rsv = b0 & 0x70;
        boolean rsv1 = (rsv & 0x40) != 0;
        int opcode = b0 & 0x0F;

        if ((rsv & ~0x40) != 0) {
            throw new WsProtocolException(1002, "RSV2/RSV3 bits must be 0 (no extension negotiated)");
        }
        if (rsv1) {
            if (!allowRsv1) {
                throw new WsProtocolException(1002, "RSV bits must be 0 (no extension negotiated)");
            }
            if ((opcode & 0x8) != 0) {
                throw new WsProtocolException(1002, "Control frames must not set RSV1");
            }
            if (opcode == WsFrame.OP_CONTINUATION) {
                throw new WsProtocolException(1002, "Continuation frames must not set RSV1");
            }
        }
        if (!validOpcode(opcode)) {
            throw new WsProtocolException(1002, "Unknown opcode: 0x" + Integer.toHexString(opcode));
        }
        boolean masked = (b1 & 0x80) != 0;
        if (expectMasked && !masked) {
            throw new WsProtocolException(1002, "Client frames must be masked");
        }
        if (!expectMasked && masked) {
            throw new WsProtocolException(1002, "Server frames must not be masked");
        }
        long length = b1 & 0x7F;
        int pos = 2;
        if (length == 126) {
            if (size < pos + 2) {
                return null;
            }
            length = ((buffer[pos] & 0xFF) << 8) | (buffer[pos + 1] & 0xFF);
            pos += 2;
            if (length < 126) {
                throw new WsProtocolException(1002, "Non-minimal 16-bit length encoding");
            }
        } else if (length == 127) {
            if (size < pos + 8) {
                return null;
            }
            length = 0;
            for (int i = 0; i < 8; i++) {
                length = (length << 8) | (buffer[pos + i] & 0xFF);
            }
            pos += 8;
            if (length < 0 || length > Integer.MAX_VALUE) {
                throw new WsProtocolException(1009, "Frame too large");
            }
            if (length < 65536) {
                throw new WsProtocolException(1002, "Non-minimal 64-bit length encoding");
            }
        }
        boolean control = (opcode & 0x8) != 0;
        if (control) {
            if (!fin) {
                throw new WsProtocolException(1002, "Control frames must not be fragmented");
            }
            if (length > 125) {
                throw new WsProtocolException(1002, "Control frame payload too large");
            }
        } else if (length > maxFrameSize) {
            // R9-DEPLOY-01：解析出帧头长度后立即拒绝，不等整帧到齐、不把 payload 读入内存。
            throw new WsProtocolException(1009, "frame too large (limit " + maxFrameSize + " bytes)");
        }
        int maskLen = masked ? 4 : 0;
        if (size < pos + maskLen + length) {
            return null;
        }
        byte[] mask = new byte[4];
        if (masked) {
            System.arraycopy(buffer, pos, mask, 0, 4);
            pos += 4;
        }
        int len = (int) length;
        byte[] payload = new byte[len];
        System.arraycopy(buffer, pos, payload, 0, len);
        if (masked) {
            for (int i = 0; i < len; i++) {
                payload[i] ^= mask[i & 3];
            }
        }
        int consumed = pos + len;
        System.arraycopy(buffer, consumed, buffer, 0, size - consumed);
        size -= consumed;
        return new WsFrame(fin, rsv1, opcode, payload);
    }

    private static boolean validOpcode(int opcode) {
        return opcode == WsFrame.OP_CONTINUATION || opcode == WsFrame.OP_TEXT || opcode == WsFrame.OP_BINARY
                || opcode == WsFrame.OP_CLOSE || opcode == WsFrame.OP_PING || opcode == WsFrame.OP_PONG;
    }
}
