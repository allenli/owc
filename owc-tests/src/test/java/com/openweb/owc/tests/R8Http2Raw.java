package com.openweb.owc.tests;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

import com.openweb.owc.connector.http2.Hpack;

/**
 * 2026-12-26 R8 回归测试用的原始 HTTP/2 帧客户端：可逐帧注入任意类型/标志/流号（{@link H2TestClient}
 * 只发标准请求）；只记录响应帧，不做 HPACK 响应解码（需要时测试自行用 {@link Hpack.Decoder} 解）。
 *
 * <p>非测试类（文件名不含 Test），仅作 R8FixHttp2* 测试的辅助；不做流控/窗口管理。</p>
 */
final class R8Http2Raw implements Closeable {

    static final int DATA = 0x0;
    static final int HEADERS = 0x1;
    static final int PRIORITY = 0x2;
    static final int RST_STREAM = 0x3;
    static final int SETTINGS = 0x4;
    static final int PUSH_PROMISE = 0x5;
    static final int PING = 0x6;
    static final int GOAWAY = 0x7;
    static final int WINDOW_UPDATE = 0x8;
    static final int CONTINUATION = 0x9;

    static final int FLAG_END_STREAM = 0x1;
    static final int FLAG_ACK = 0x1;
    static final int FLAG_END_HEADERS = 0x4;
    static final int FLAG_PADDED = 0x8;
    static final int FLAG_PRIORITY = 0x20;

    static final int NO_ERROR = 0x0;
    static final int PROTOCOL_ERROR = 0x1;
    static final int INTERNAL_ERROR = 0x2;
    static final int FLOW_CONTROL_ERROR = 0x3;
    static final int STREAM_CLOSED = 0x5;
    static final int FRAME_SIZE_ERROR = 0x6;
    static final int REFUSED_STREAM = 0x7;
    static final int CANCEL = 0x8;
    static final int COMPRESSION_ERROR = 0x9;
    static final int ENHANCE_YOUR_CALM = 0xb;

    static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);

    static final class Frame {
        final int type;
        final int flags;
        final int streamId;
        final byte[] payload;

        Frame(int type, int flags, int streamId, byte[] payload) {
            this.type = type;
            this.flags = flags;
            this.streamId = streamId;
            this.payload = payload;
        }

        boolean has(int flag) {
            return (flags & flag) != 0;
        }

        /** GOAWAY → 错误码（payload[4..7]）；RST_STREAM → 错误码（payload[0..3]）；否则 -1。 */
        int errorCode() {
            if (type == GOAWAY && payload.length >= 8) {
                return intAt(payload, 4);
            }
            if (type == RST_STREAM && payload.length >= 4) {
                return intAt(payload, 0);
            }
            return -1;
        }

        int goawayLastStreamId() {
            if (type != GOAWAY || payload.length < 8) {
                return -1;
            }
            return intAt(payload, 0) & 0x7fffffff;
        }

        private static int intAt(byte[] p, int off) {
            return ((p[off] & 0xff) << 24) | ((p[off + 1] & 0xff) << 16)
                    | ((p[off + 2] & 0xff) << 8) | (p[off + 3] & 0xff);
        }

        @Override
        public String toString() {
            return switch (type) {
                case DATA -> "DATA(flags=" + flags + ",sid=" + streamId + ",len=" + payload.length + ")";
                case HEADERS -> "HEADERS(flags=" + flags + ",sid=" + streamId + ",len=" + payload.length + ")";
                case PRIORITY -> "PRIORITY(sid=" + streamId + ",len=" + payload.length + ")";
                case RST_STREAM -> "RST_STREAM(sid=" + streamId + ",err=" + errorCode() + ")";
                case SETTINGS -> "SETTINGS(flags=" + flags + ",len=" + payload.length + ")";
                case PUSH_PROMISE -> "PUSH_PROMISE(sid=" + streamId + ")";
                case PING -> "PING(flags=" + flags + ",sid=" + streamId + ")";
                case GOAWAY -> "GOAWAY(last=" + goawayLastStreamId() + ",err=" + errorCode() + ")";
                case WINDOW_UPDATE -> "WINDOW_UPDATE(sid=" + streamId + ")";
                case CONTINUATION -> "CONTINUATION(flags=" + flags + ",sid=" + streamId + ")";
                default -> "FRAME(type=" + type + ",flags=" + flags + ",sid=" + streamId
                        + ",len=" + payload.length + ")";
            };
        }
    }

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private final Hpack.Encoder encoder = new Hpack.Encoder();
    private final List<Frame> seen = new ArrayList<>();

    /** 新建连接并发送 h2c prior-knowledge 前言 + 空 SETTINGS。 */
    R8Http2Raw(int port) throws IOException {
        this(new Socket("127.0.0.1", port), true);
    }

    /**
     * @param sendPreface true = 新 h2 连接：发送前言 + 空 SETTINGS；false = 复用已完成 h2c Upgrade 101 的 socket
     */
    R8Http2Raw(Socket socket, boolean sendPreface) throws IOException {
        this.socket = socket;
        this.socket.setSoTimeout(5000);
        this.in = new DataInputStream(socket.getInputStream());
        this.out = socket.getOutputStream();
        if (sendPreface) {
            sendPreface();
        }
    }

    void sendPreface() throws IOException {
        out.write(PREFACE);
        out.write(frame(SETTINGS, 0, 0, new byte[0]));
        out.flush();
    }

    static byte[] frame(int type, int flags, int streamId, byte[] payload) {
        byte[] p = payload == null ? new byte[0] : payload;
        byte[] f = new byte[9 + p.length];
        f[0] = (byte) ((p.length >>> 16) & 0xff);
        f[1] = (byte) ((p.length >>> 8) & 0xff);
        f[2] = (byte) (p.length & 0xff);
        f[3] = (byte) (type & 0xff);
        f[4] = (byte) (flags & 0xff);
        f[5] = (byte) ((streamId >>> 24) & 0x7f);
        f[6] = (byte) ((streamId >>> 16) & 0xff);
        f[7] = (byte) ((streamId >>> 8) & 0xff);
        f[8] = (byte) (streamId & 0xff);
        System.arraycopy(p, 0, f, 9, p.length);
        return f;
    }

    void write(int type, int flags, int streamId, byte[] payload) throws IOException {
        out.write(frame(type, flags, streamId, payload));
        out.flush();
    }

    void writeRaw(byte[] bytes) throws IOException {
        out.write(bytes);
        out.flush();
    }

    /** 编码一个常规请求头块（:method / :scheme=http / :path / :authority=127.0.0.1 + extra 小写名）。 */
    byte[] requestBlock(String method, String path, Map<String, String> extra) {
        List<Hpack.Header> hs = new ArrayList<>();
        hs.add(new Hpack.Header(":method", method));
        hs.add(new Hpack.Header(":scheme", "http"));
        hs.add(new Hpack.Header(":path", path));
        hs.add(new Hpack.Header(":authority", "127.0.0.1"));
        if (extra != null) {
            for (Map.Entry<String, String> e : extra.entrySet()) {
                hs.add(new Hpack.Header(e.getKey().toLowerCase(Locale.ROOT), e.getValue()));
            }
        }
        return encoder.encode(hs);
    }

    Frame readFrame() throws IOException {
        byte[] h = new byte[9];
        in.readFully(h);
        int len = ((h[0] & 0xff) << 16) | ((h[1] & 0xff) << 8) | (h[2] & 0xff);
        int type = h[3] & 0xff;
        int flags = h[4] & 0xff;
        int streamId = ((h[5] & 0x7f) << 24) | ((h[6] & 0xff) << 16)
                | ((h[7] & 0xff) << 8) | (h[8] & 0xff);
        byte[] p = new byte[len];
        in.readFully(p);
        Frame f = new Frame(type, flags, streamId, p);
        seen.add(f);
        return f;
    }

    List<Frame> seen() {
        return new ArrayList<>(seen);
    }

    /**
     * 读帧直到 stop 命中、EOF 或超时（超时返回已读帧，不抛 SocketTimeoutException）。命中帧包含在返回值内。
     */
    List<Frame> readUntil(Predicate<Frame> stop, long timeoutMs) throws IOException {
        List<Frame> result = new ArrayList<>();
        int old = socket.getSoTimeout();
        socket.setSoTimeout((int) Math.max(1, timeoutMs));
        try {
            while (true) {
                Frame f;
                try {
                    f = readFrame();
                } catch (SocketTimeoutException | EOFException e) {
                    break;
                }
                result.add(f);
                if (stop.test(f)) {
                    break;
                }
            }
        } finally {
            try {
                socket.setSoTimeout(old);
            } catch (IOException ignored) {
                // ignore
            }
        }
        return result;
    }

    /** 读直到收到 GOAWAY（返回该 GOAWAY；EOF/超时无 GOAWAY 返回 null）。 */
    Frame readGoaway(long timeoutMs) throws IOException {
        for (Frame f : readUntil(f -> f.type == GOAWAY, timeoutMs)) {
            if (f.type == GOAWAY) {
                return f;
            }
        }
        return null;
    }

    /**
     * 读直到某流结束（RST_STREAM(sid) / DATA(END_STREAM, sid) / HEADERS(END_STREAM, sid)）或 GOAWAY/EOF；
     * 返回终止帧（无则 null）。
     */
    Frame readStreamEnd(int streamId, long timeoutMs) throws IOException {
        Frame[] terminal = new Frame[1];
        readUntil(f -> {
            if (f.type == GOAWAY) {
                terminal[0] = f;
                return true;
            }
            if (f.type == RST_STREAM && f.streamId == streamId) {
                terminal[0] = f;
                return true;
            }
            if ((f.type == DATA || f.type == HEADERS) && f.streamId == streamId
                    && f.has(FLAG_END_STREAM)) {
                terminal[0] = f;
                return true;
            }
            return false;
        }, timeoutMs);
        return terminal[0];
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
