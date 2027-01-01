package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;

import jakarta.websocket.OnClose;
import jakarta.websocket.OnMessage;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerEndpoint;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.websocket.WsFrame;
import com.openweb.owc.websocket.WsFrameDecoder;
import com.openweb.owc.websocket.WsProtocolException;

/**
 * R9-DEPLOY-01 修复回归：WebSocket 单帧整帧缓冲 / maxMessageSize 生效太晚（内存 DoS）。
 *
 * <p>修复后在解析出帧头声明长度时立即按 maxMessageSize（&lt;= 硬上限 64MiB）判 1009：
 * 4MiB / 32MiB 单帧不再整帧缓冲；合法消息（&lt;= 上限）、分片、控制帧不受影响。</p>
 */
class R9FixDeployWsFrameBufferTest {

    @TempDir
    Path tempDir;

    private OwcServer server;

    @ServerEndpoint("/echo")
    public static class EchoEndpoint {
        @OnMessage
        public String onText(String message) {
            return "echo:" + message;
        }

        @OnClose
        public void onClose(Session session, jakarta.websocket.CloseReason reason) {
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                server.destroy();
            }
        }
    }

    private void startServer(int maxMessageSize) throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .websocket(ws -> {
                    ws.setMaxMessageSize(maxMessageSize);
                    try {
                        ws.addEndpoint(EchoEndpoint.class);
                    } catch (jakarta.websocket.DeploymentException e) {
                        throw new IllegalStateException(e);
                    }
                }).start();
    }

    private Socket connect() throws IOException {
        Socket socket = new Socket("127.0.0.1", server.port());
        socket.setSoTimeout(5000);
        InputStream in = new BufferedInputStream(socket.getInputStream());
        OutputStream out = socket.getOutputStream();
        String key = Base64.getEncoder().encodeToString("0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        String req = "GET /echo HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
                + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: " + key
                + "\r\nSec-WebSocket-Version: 13\r\n\r\n";
        out.write(req.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        assertThat(readLine(in)).startsWith("HTTP/1.1 101");
        readHeaders(in);
        return socket;
    }

    @Test
    void oversizedSingleFrameIsClosedWith1009AtHeaderTimeNotAfterFullFrame() throws Exception {
        startServer(1024);
        byte[] mask = {0x11, 0x22, 0x33, 0x44};
        int total = 4 * 1024 * 1024;
        long before = usedHeapAfterGc();
        try (Socket socket = connect()) {
            socket.setSoTimeout(5000);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            long start = System.nanoTime();
            // 只发 14 字节帧头（声明 4MiB，FIN=1）：服务端必须在解析出长度后立即 1009 关闭，
            // 不需要等 payload（更不需要等整帧 4MiB 到齐）。
            out.write(maskedTextFrameHeader(total, mask));
            out.flush();
            Frame close = readFrame(in);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            System.out.println("R9FIX-WS-FRAME 4MiB frame(header only, 0 payload sent) closeOpcode=" + close.opcode
                    + " closeCode=" + close.closeCode() + " elapsedMs=" + elapsedMs);
            assertThat(close.opcode).isEqualTo(8);
            assertThat(close.closeCode()).isEqualTo(1009);
            assertThat(elapsedMs).as("close should be early (not after full 4MiB frame)").isLessThan(3000);
        }
        long delta = usedHeapAfterGc() - before;
        System.out.println("R9FIX-WS-FRAME 4MiB early-close heapDelta=" + delta);
        assertThat(delta).as("heap growth for an early-rejected 4MiB frame must be bounded").isLessThan(8L * 1024 * 1024);
    }

    @Test
    void declared32MiBSingleFrameDoesNotRetainTensOfMegabytes() throws Exception {
        startServer(1024);
        byte[] mask = {0x55, 0x66, 0x77, 0x12};
        int total = 32 * 1024 * 1024;
        long before = usedHeapAfterGc();
        try (Socket socket = connect()) {
            socket.setSoTimeout(5000);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            out.write(maskedTextFrameHeader(total, mask));
            out.flush();
            int chunk = 64 * 1024;
            boolean wroteAll = true;
            try {
                for (int sent = 0; sent < total / 2; sent += chunk) {
                    out.write(maskedPayload(chunk, (byte) 'z', mask, sent));
                    out.flush();
                }
            } catch (IOException e) {
                wroteAll = false;
                System.out.println("R9FIX-WS-FRAME write stopped after server closed early: " + e.getMessage());
            }
            Thread.sleep(300);
            long delta = usedHeapAfterGc() - before;
            System.out.println("R9FIX-WS-FRAME 32MiB frame maxMessageSize=1024 sentUpTo16MiB heapDelta=" + delta
                    + " wroteAll=" + wroteAll);
            assertThat(delta).as("server must not buffer half of a 32MiB frame (was ~+37MB before fix)")
                    .isLessThan(8L * 1024 * 1024);
            socket.setSoTimeout(1500);
            try {
                Frame close = readFrame(in);
                System.out.println("R9FIX-WS-FRAME 32MiB closeOpcode=" + close.opcode
                        + " closeCode=" + close.closeCode());
                assertThat(close.opcode).isEqualTo(8);
                assertThat(close.closeCode()).isEqualTo(1009);
            } catch (SocketTimeoutException timeout) {
                // 已经通过“提前关闭 + 堆有界”确认；超时说明 close 帧未读到但不影响内存结论
                assertThat(wroteAll).as("server should have closed early (write should fail) or sent close").isFalse();
            }
        }
    }

    @Test
    void decoderRejectsOversizedDeclaredLengthAsSoonAsHeaderIsParsed() throws Exception {
        byte[] mask = {1, 2, 3, 4};
        // 声明 4MiB 的单帧：只喂 14 字节头，不得继续缓冲/等整帧
        WsFrameDecoder limited = new WsFrameDecoder();
        limited.setMaxFrameSize(1024);
        limited.append(maskedTextFrameHeader(4L * 1024 * 1024, mask));
        assertThat(limited.buffered()).isEqualTo(14);
        assertThatThrownBy(limited::next).isInstanceOf(WsProtocolException.class)
                .satisfies(e -> assertThat(((WsProtocolException) e).closeCode()).isEqualTo(1009));

        // 声明 2GiB-1 的帧：仅头即 1009，不再返回 null 继续缓冲
        WsFrameDecoder defaults = new WsFrameDecoder();
        defaults.append(maskedTextFrameHeader(2L * 1024 * 1024 * 1024 - 1, mask));
        assertThat(defaults.buffered()).isEqualTo(14);
        assertThatThrownBy(defaults::next).isInstanceOf(WsProtocolException.class)
                .satisfies(e -> assertThat(((WsProtocolException) e).closeCode()).isEqualTo(1009));

        // 直接 append 4MiB：append 的硬性缓冲上限防无界增长，next() 报 1009
        WsFrameDecoder direct = new WsFrameDecoder();
        direct.setMaxFrameSize(1024);
        direct.append(new byte[4 * 1024 * 1024]);
        assertThat(direct.buffered()).isLessThanOrEqualTo(1024 + 14 + WsFrameDecoder.FEED_CHUNK_SIZE);
        assertThatThrownBy(direct::next).isInstanceOf(WsProtocolException.class)
                .satisfies(e -> assertThat(((WsProtocolException) e).closeCode()).isEqualTo(1009));
    }

    @Test
    void legalFrameAtLimitFragmentedFramesAndControlFramesStillDecode() throws Exception {
        byte[] mask = {9, 8, 7, 6};
        // 恰好 == maxMessageSize 的单帧合法
        byte[] atLimit = new byte[1024];
        java.util.Arrays.fill(atLimit, (byte) 'x');
        WsFrameDecoder exact = new WsFrameDecoder();
        exact.setMaxFrameSize(1024);
        exact.append(maskedFrame(WsFrame.OP_TEXT, true, atLimit, mask));
        WsFrame decoded = exact.next();
        assertThat(decoded).isNotNull();
        assertThat(decoded.payload()).hasSize(1024);
        assertThat(exact.next()).isNull();

        // 合法分片：两帧各 <= maxFrameSize（消息累积上限由 WsConnection.checkMessageSize 负责）
        WsFrameDecoder frag = new WsFrameDecoder();
        frag.setMaxFrameSize(1024);
        frag.append(maskedFrame(WsFrame.OP_TEXT, false, new byte[600], mask));
        frag.append(maskedFrame(WsFrame.OP_CONTINUATION, true, new byte[400], mask));
        WsFrame first = frag.next();
        WsFrame second = frag.next();
        assertThat(first).isNotNull();
        assertThat(first.fin()).isFalse();
        assertThat(second).isNotNull();
        assertThat(second.fin()).isTrue();
        assertThat(second.opcode()).isEqualTo(WsFrame.OP_CONTINUATION);

        // 控制帧不受数据帧 maxFrameSize 限制（仍按 RFC 125 字节上限）：maxFrameSize=64 时 125B PING 合法
        WsFrameDecoder ping = new WsFrameDecoder();
        ping.setMaxFrameSize(64);
        ping.append(maskedFrame(WsFrame.OP_PING, true, new byte[125], mask));
        WsFrame pingFrame = ping.next();
        assertThat(pingFrame).isNotNull();
        assertThat(pingFrame.opcode()).isEqualTo(WsFrame.OP_PING);
        assertThat(pingFrame.payload()).hasSize(125);
    }

    @Test
    void normalMessageWithinLimitStillRoundTripsOverNetwork() throws Exception {
        startServer(1024);
        byte[] mask = {0x21, 0x22, 0x23, 0x24};
        try (Socket socket = connect()) {
            socket.setSoTimeout(5000);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            String text = "v".repeat(1000);
            out.write(maskedFrame(WsFrame.OP_TEXT, true, text.getBytes(StandardCharsets.UTF_8), mask));
            out.flush();
            Frame reply = readFrame(in);
            assertThat(reply.opcode).isEqualTo(1);
            assertThat(new String(reply.payload, StandardCharsets.UTF_8)).isEqualTo("echo:" + text);
        }
    }

    // -------------------- helpers --------------------

    private static byte[] maskedFrame(int opcode, boolean fin, byte[] payload, byte[] mask) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write((fin ? 0x80 : 0) | opcode);
        int len = payload.length;
        if (len <= 125) {
            out.write(0x80 | len);
        } else if (len <= 65535) {
            out.write(0x80 | 126);
            out.write((len >>> 8) & 0xFF);
            out.write(len & 0xFF);
        } else {
            out.write(0x80 | 127);
            for (int i = 0; i < 8; i++) {
                out.write((int) ((long) len >>> (56 - 8 * i)) & 0xFF);
            }
        }
        out.write(mask, 0, 4);
        for (int i = 0; i < payload.length; i++) {
            out.write(payload[i] ^ mask[i & 3]);
        }
        return out.toByteArray();
    }

    private static byte[] maskedTextFrameHeader(long length, byte[] mask) {
        byte[] h = new byte[2 + 8 + 4];
        h[0] = (byte) 0x81;
        h[1] = (byte) (0x80 | 127);
        for (int i = 0; i < 8; i++) {
            h[2 + i] = (byte) (length >>> (56 - 8 * i));
        }
        System.arraycopy(mask, 0, h, 10, 4);
        return h;
    }

    private static byte[] maskedPayload(int size, byte value, byte[] mask, int offset) {
        byte[] p = new byte[size];
        for (int i = 0; i < size; i++) {
            p[i] = (byte) (value ^ mask[(offset + i) & 3]);
        }
        return p;
    }

    private static long usedHeapAfterGc() {
        Runtime rt = Runtime.getRuntime();
        for (int i = 0; i < 3; i++) {
            System.gc();
            try {
                Thread.sleep(40);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        return rt.totalMemory() - rt.freeMemory();
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b < 0) {
                return sb.length() == 0 ? null : sb.toString();
            }
            if (b == '\n') {
                if (prev == '\r') {
                    sb.setLength(sb.length() - 1);
                }
                return sb.toString();
            }
            sb.append((char) b);
            prev = b;
        }
    }

    private static void readHeaders(InputStream in) throws IOException {
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            // drain
        }
    }

    static final class Frame {
        final boolean fin;
        final int opcode;
        final byte[] payload;

        Frame(boolean fin, int opcode, byte[] payload) {
            this.fin = fin;
            this.opcode = opcode;
            this.payload = payload;
        }

        int closeCode() {
            return ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
        }
    }

    private static Frame readFrame(InputStream in) throws IOException {
        int b0 = in.read();
        assertThat(b0).isGreaterThanOrEqualTo(0);
        int b1 = in.read();
        assertThat(b1).isGreaterThanOrEqualTo(0);
        boolean fin = (b0 & 0x80) != 0;
        int opcode = b0 & 0x0F;
        long length = b1 & 0x7F;
        if (length == 126) {
            length = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
        } else if (length == 127) {
            length = 0;
            for (int i = 0; i < 8; i++) {
                length = (length << 8) | (in.read() & 0xFF);
            }
        }
        byte[] payload = in.readNBytes((int) length);
        return new Frame(fin, opcode, payload);
    }
}
