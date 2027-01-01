package com.openweb.owc.tests;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import com.openweb.owc.connector.http2.Hpack;

/**
 * 测试用最小 HTTP/2 客户端（h2c prior knowledge）：明文 socket + 自写帧/HPACK 编码；
 * 处理 SETTINGS ACK、PING ACK、响应 DATA 的 WINDOW_UPDATE（连接级 + 流级），
 * 支持单连接多流并发。仅用于测试（不实现流控发送窗口、不做 TLS）。
 */
final class H2TestClient implements Closeable {

    private static final int DATA = 0;
    private static final int HEADERS = 1;
    private static final int PRIORITY = 2;
    private static final int RST_STREAM = 3;
    private static final int SETTINGS = 4;
    private static final int PING = 6;
    private static final int GOAWAY = 7;
    private static final int WINDOW_UPDATE = 8;
    private static final int CONTINUATION = 9;

    private static final int END_STREAM = 0x1;
    private static final int ACK = 0x1;
    private static final int END_HEADERS = 0x4;

    static final class Response {
        int status = -1;
        /** 该流收到的全部 :status（含 1xx interim；如 100 后 200）；用于 Expect: 100-continue 断言。 */
        final List<Integer> statusHistory = new ArrayList<>();
        /** 该流收到的 HEADERS 帧数（含 1xx interim）。 */
        int headerFrames;
        final Map<String, List<String>> headers = new LinkedHashMap<>();
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        boolean endStream;
        int rstError = -1;
        /** DATA 帧计数与最大 DATA 帧载荷（WebSocket over h2 流控/分帧断言用）。 */
        int dataFrames;
        int maxDataFrameLength;
        /** 响应尾随 HEADERS（trailers；2026-12-26 第三轮 E）：帧数与字段（不并入 headers）。 */
        int trailerFrames;
        final Map<String, List<String>> trailers = new LinkedHashMap<>();

        /** 某个响应 trailer 字段的首值（无 → null）。 */
        String trailer(String name) {
            List<String> v = trailers.get(name.toLowerCase());
            return v == null || v.isEmpty() ? null : v.get(0);
        }

        String bodyText() {
            return body.toString(StandardCharsets.UTF_8);
        }

        String header(String name) {
            List<String> v = headers.get(name.toLowerCase());
            return v == null || v.isEmpty() ? null : v.get(0);
        }
    }

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private final Hpack.Encoder encoder = new Hpack.Encoder();
    private final Hpack.Decoder decoder = new Hpack.Decoder();
    private final Map<Integer, Response> responses = new LinkedHashMap<>();
    private final List<String> goaways = new ArrayList<>();
    /** 服务端 SETTINGS（非 ACK）中的参数：id → value（如 0x8 → 1）。 */
    private final Map<Integer, Long> serverSettings = new LinkedHashMap<>();
    private int pingAcks;
    /** R6-B 安全复评：收到的 PUSH_PROMISE 帧计数（服务端推送负向测试断言用）。 */
    private int pushPromises;
    /** R7 SR4-02/03：每个 promised stream id 的 PUSH_PROMISE 请求头（名小写 → 值列表）。 */
    private final Map<Integer, Map<String, List<String>>> pushPromiseHeaders = new LinkedHashMap<>();
    /** 服务端发来的 WINDOW_UPDATE 累计：连接级（stream 0）与各流级（2026-12-26 第三轮 C m-4 断言用）。 */
    long connectionWindowUpdates;
    final Map<Integer, Long> streamWindowUpdates = new LinkedHashMap<>();
    private volatile boolean closed;
    /** 收到 DATA 时是否自动归还接收窗口（默认 true；写侧背压测试置 false，模拟客户端不读）。 */
    private boolean autoWindowUpdate = true;

    H2TestClient(int port) throws IOException {
        this(new Socket("127.0.0.1", port));
    }

    /** 复用已建立的 socket（如 TLS ALPN "h2" 握手后的 SSLSocket；wss over HTTP/2 测试）。 */
    H2TestClient(Socket socket) throws IOException {
        this.socket = socket;
        this.socket.setSoTimeout(20_000);
        this.in = new DataInputStream(socket.getInputStream());
        this.out = socket.getOutputStream();
    }

    void connectPriorKnowledge() throws IOException {
        connectPriorKnowledge(new int[0]);
    }

    /** h2c prior knowledge + 客户端 SETTINGS：ENABLE_PUSH=0 之外追加 id/value 对（如 0x8,1）。 */
    void connectPriorKnowledge(int... extraSettings) throws IOException {
        out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        // 客户端 SETTINGS：ENABLE_PUSH=0（不接收服务端推送）
        writeFrame(SETTINGS, 0, 0, settingsPayload(extraSettings.length == 0
                ? new int[] {0x0, 0x2}
                : concat(new int[] {0x0, 0x2}, extraSettings)));
        out.flush();
    }

    /** 关闭/开启接收窗口自动归还（默认 true）。false 时客户端读取 DATA 也不发 WINDOW_UPDATE。 */
    void setAutoWindowUpdate(boolean autoWindowUpdate) {
        this.autoWindowUpdate = autoWindowUpdate;
    }

    private static int[] concat(int[] a, int[] b) {
        int[] r = new int[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    private static byte[] settingsPayload(int[] idValuePairs) {
        byte[] payload = new byte[idValuePairs.length / 2 * 6];
        int p = 0;
        for (int i = 0; i < idValuePairs.length; i += 2) {
            int id = idValuePairs[i];
            int value = idValuePairs[i + 1];
            payload[p++] = (byte) ((id >>> 8) & 0xff);
            payload[p++] = (byte) (id & 0xff);
            payload[p++] = (byte) ((value >>> 24) & 0xff);
            payload[p++] = (byte) ((value >>> 16) & 0xff);
            payload[p++] = (byte) ((value >>> 8) & 0xff);
            payload[p++] = (byte) (value & 0xff);
        }
        return payload;
    }

    /** 发送任意 SETTINGS（连接建立后也可用；如校验 ENABLE_CONNECT_PROTOCOL 非法值）。 */
    void sendSettings(int... idValuePairs) throws IOException {
        writeFrame(SETTINGS, 0, 0, settingsPayload(idValuePairs));
        out.flush();
    }

    /** 服务端 SETTINGS 中某个参数的值；未出现 → null。 */
    Long serverSetting(int id) {
        return serverSettings.get(id);
    }

    void sendGet(int streamId, String path) throws IOException {
        sendGet(streamId, path, Map.of());
    }

    void sendGet(int streamId, String path, Map<String, String> extraHeaders) throws IOException {
        List<Hpack.Header> hs = new ArrayList<>();
        hs.add(new Hpack.Header(":method", "GET"));
        hs.add(new Hpack.Header(":scheme", "http"));
        hs.add(new Hpack.Header(":path", path));
        hs.add(new Hpack.Header(":authority", "127.0.0.1"));
        extraHeaders.forEach((k, v) -> hs.add(new Hpack.Header(k.toLowerCase(), v)));
        writeFrame(HEADERS, END_HEADERS | END_STREAM, streamId, encoder.encode(hs));
        out.flush();
    }

    /** 发送 8 字节 PING（非 ACK）；用于验证任意入站字节都会重置空闲计时。 */
    void sendPing() throws IOException {
        writeFrame(PING, 0, 0, new byte[] {0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x7f});
        out.flush();
    }

    /** 读帧直到收到 PING ACK（或超时/连接结束）；返回是否收到 ACK。 */
    boolean awaitPingAck(long timeoutMs) throws IOException {
        int old = socket.getSoTimeout();
        socket.setSoTimeout((int) Math.max(1, timeoutMs));
        try {
            while (pingAcks == 0) {
                if (!readNextFrame()) {
                    return false;
                }
            }
            return true;
        } catch (SocketTimeoutException e) {
            return false;
        } finally {
            try {
                socket.setSoTimeout(old);
            } catch (IOException ignored) {
                // ignore
            }
        }
    }

    /**
     * 读帧直到收到 GOAWAY、连接关闭或超时；返回已收到的 GOAWAY 摘要（形如 {@code last=1,error=0}）。
     */
    List<String> awaitGoaways(long timeoutMs) throws IOException {
        int old = socket.getSoTimeout();
        socket.setSoTimeout((int) Math.max(1, timeoutMs));
        try {
            while (goaways.isEmpty()) {
                if (!readNextFrame()) {
                    break;
                }
            }
            return new ArrayList<>(goaways);
        } catch (SocketTimeoutException e) {
            return new ArrayList<>(goaways);
        } finally {
            try {
                socket.setSoTimeout(old);
            } catch (IOException ignored) {
                // ignore
            }
        }
    }

    /** 等待对端关闭连接（读到 EOF 返回 true；超时返回 false）。 */
    boolean awaitEof(long timeoutMs) throws IOException {
        int old = socket.getSoTimeout();
        socket.setSoTimeout((int) Math.max(1, timeoutMs));
        try {
            return in.read() == -1;
        } catch (SocketTimeoutException e) {
            return false;
        } finally {
            try {
                socket.setSoTimeout(old);
            } catch (IOException ignored) {
                // ignore
            }
        }
    }

    void sendPost(int streamId, String path, String contentType, byte[] body) throws IOException {
        List<Hpack.Header> hs = new ArrayList<>();
        hs.add(new Hpack.Header(":method", "POST"));
        hs.add(new Hpack.Header(":scheme", "http"));
        hs.add(new Hpack.Header(":path", path));
        hs.add(new Hpack.Header(":authority", "127.0.0.1"));
        hs.add(new Hpack.Header("content-type", contentType));
        hs.add(new Hpack.Header("content-length", Integer.toString(body.length)));
        writeFrame(HEADERS, END_HEADERS, streamId, encoder.encode(hs));
        writeFrame(DATA, END_STREAM, streamId, body);
        out.flush();
    }

    /** 发送任意 HEADERS 块（endStream 可选）；用于畸形扩展 CONNECT / 自定义伪头测试。 */
    void sendHeaders(int streamId, List<Hpack.Header> headers, boolean endStream) throws IOException {
        writeFrame(HEADERS, END_HEADERS | (endStream ? END_STREAM : 0), streamId, encoder.encode(headers));
        out.flush();
    }

    /** 标准扩展 CONNECT（RFC 8441）：:scheme=http、:authority=127.0.0.1、:protocol 可选（null=普通 CONNECT）。 */
    void sendConnect(int streamId, String protocol, String path, Map<String, String> extraHeaders)
            throws IOException {
        sendConnect(streamId, "CONNECT", protocol, "http", path,
                "127.0.0.1:" + socket.getPort(), extraHeaders, false);
    }

    /** 可定制伪头的 CONNECT：protocol/scheme/path/authority 为 null 时不发送该伪头。 */
    void sendConnect(int streamId, String method, String protocol, String scheme, String path,
                     String authority, Map<String, String> extraHeaders, boolean endStream) throws IOException {
        List<Hpack.Header> hs = new ArrayList<>();
        hs.add(new Hpack.Header(":method", method));
        if (protocol != null) {
            hs.add(new Hpack.Header(":protocol", protocol));
        }
        if (scheme != null) {
            hs.add(new Hpack.Header(":scheme", scheme));
        }
        if (path != null) {
            hs.add(new Hpack.Header(":path", path));
        }
        if (authority != null) {
            hs.add(new Hpack.Header(":authority", authority));
        }
        if (extraHeaders != null) {
            extraHeaders.forEach((k, v) -> hs.add(new Hpack.Header(k.toLowerCase(), v)));
        }
        sendHeaders(streamId, hs, endStream);
    }

    /** 发送 DATA 帧（payload 为 WebSocket 帧字节；endStream 表示对端关流）。 */
    void sendData(int streamId, byte[] payload, boolean endStream) throws IOException {
        writeFrame(DATA, endStream ? END_STREAM : 0, streamId, payload);
        out.flush();
    }

    /**
     * 发送带 padding 的 DATA 帧（RFC 9113 §6.1：payload = [Pad Length][data][Padding]；PADDED 标志 0x8）。
     * 2026-12-26 第三轮审查 B-2 测试用（padding 字节同样计入流控）。
     */
    void sendPaddedData(int streamId, byte[] data, int padding, boolean endStream) throws IOException {
        byte[] payload = new byte[1 + data.length + padding];
        payload[0] = (byte) padding;
        System.arraycopy(data, 0, payload, 1, data.length);
        writeFrame(DATA, 0x8 | (endStream ? END_STREAM : 0), streamId, payload);
        out.flush();
    }

    /** 发送尾随 HEADERS（trailers；2026-12-26 第三轮 E）：通常 endStream=true（END_STREAM 由 trailers 携带）。 */
    void sendTrailers(int streamId, Map<String, String> trailers, boolean endStream) throws IOException {
        List<Hpack.Header> hs = new ArrayList<>(trailers.size());
        trailers.forEach((k, v) -> hs.add(new Hpack.Header(k.toLowerCase(), v)));
        writeFrame(HEADERS, END_HEADERS | (endStream ? END_STREAM : 0), streamId, encoder.encode(hs));
        out.flush();
    }

    /** 发送 RST_STREAM。 */
    void sendRstStream(int streamId, int errorCode) throws IOException {
        writeFrame(RST_STREAM, 0, streamId, new byte[] {
                (byte) ((errorCode >>> 24) & 0xff), (byte) ((errorCode >>> 16) & 0xff),
                (byte) ((errorCode >>> 8) & 0xff), (byte) (errorCode & 0xff)
        });
        out.flush();
    }

    /** 发送 WINDOW_UPDATE（公开版；connection=0）。 */
    void sendWindowUpdate(int streamId, int increment) throws IOException {
        windowUpdate(streamId, increment);
        out.flush();
    }

    // ------------------------------------------------------------------
    // 流式等待（WebSocket over HTTP/2 用：按阶段读取响应头 / 增量 DATA / 流结束）
    // ------------------------------------------------------------------

    /** 读帧直到指定流收到响应头（:status）或 RST_STREAM / 超时。 */
    Response awaitHeaders(int streamId, long timeoutMs) throws IOException {
        return awaitCondition(streamId, timeoutMs, r -> r.status > 0 || r.rstError >= 0);
    }

    /** 读帧直到指定流收到某个 :status（含 1xx interim，如 100）或 RST / 超时。 */
    Response awaitStatus(int streamId, int status, long timeoutMs) throws IOException {
        return awaitCondition(streamId, timeoutMs,
                r -> r.statusHistory.contains(status) || r.rstError >= 0 || r.endStream);
    }

    /** 读帧直到指定流累计 body 至少 minBytes，或流结束/RST/超时；返回当前累计视图。 */
    Response awaitBody(int streamId, int minBytes, long timeoutMs) throws IOException {
        return awaitCondition(streamId, timeoutMs,
                r -> r.body.size() >= minBytes || r.endStream || r.rstError >= 0);
    }

    /** 读帧直到指定流 END_STREAM（或 RST/GOAWAY/超时）。 */
    Response awaitEnd(int streamId, long timeoutMs) throws IOException {
        return awaitCondition(streamId, timeoutMs, r -> r.endStream || r.rstError >= 0);
    }

    /** 读帧直到指定流收到 GOAWAY（返回 GOAWAY 摘要列表；超时返回已收到的）。 */
    List<String> awaitGoaway(long timeoutMs) throws IOException {
        return awaitGoaways(timeoutMs);
    }

    /**
     * 读帧直到服务端对指定流的 WINDOW_UPDATE 累计达到 {@code minTotal}（或超时/连接结束）；返回当前累计值。
     * 用于流式请求体流控/背压测试（客户端按服务端归还的流级窗口发送 DATA）。
     */
    /** R6-B 安全复评：已收到的 PUSH_PROMISE 帧计数（需先读帧，如 awaitPingAck/await）。 */
    int pushPromises() {
        return pushPromises;
    }

    /** R7 SR4-02/03：指定 promised stream 的 PUSH_PROMISE 请求头（未收到/未解码 → 空 map）。 */
    Map<String, List<String>> pushPromiseHeaders(int promisedStreamId) {
        return pushPromiseHeaders.getOrDefault(promisedStreamId, Map.of());
    }

    long awaitStreamWindowUpdates(int streamId, long minTotal, long timeoutMs) throws IOException {
        int old = socket.getSoTimeout();
        socket.setSoTimeout((int) Math.max(1, timeoutMs));
        try {
            while (streamWindowUpdates.getOrDefault(streamId, 0L) < minTotal) {
                if (!readNextFrame()) {
                    break;
                }
            }
        } catch (SocketTimeoutException e) {
            // 超时：返回当前累计值
        } finally {
            try {
                socket.setSoTimeout(old);
            } catch (IOException ignored) {
                // ignore
            }
        }
        return streamWindowUpdates.getOrDefault(streamId, 0L);
    }

    private Response awaitCondition(int streamId, long timeoutMs, Predicate<Response> done) throws IOException {
        int old = socket.getSoTimeout();
        socket.setSoTimeout((int) Math.max(1, timeoutMs));
        try {
            while (true) {
                Response r = responses.get(streamId);
                if (r != null && done.test(r)) {
                    return r;
                }
                if (!readNextFrame()) {
                    break;
                }
            }
        } catch (SocketTimeoutException e) {
            // 超时：返回当前累计视图（可能为 null）
        } finally {
            try {
                socket.setSoTimeout(old);
            } catch (IOException ignored) {
                // ignore
            }
        }
        return responses.get(streamId);
    }

    /** 当前已累计的响应（未收到任何帧 → null）。 */
    Response response(int streamId) {
        return responses.get(streamId);
    }

    /** 等待指定流完成（期间处理其它流的帧并缓存其响应）。 */
    Response await(int streamId) throws IOException {
        while (true) {
            Response r = responses.get(streamId);
            if (r != null && r.endStream) {
                return r;
            }
            if (r != null && r.rstError >= 0) {
                return r;
            }
            if (!readNextFrame()) {
                throw new EOFException("connection closed before stream " + streamId + " completed");
            }
        }
    }

    /** 读并处理一帧；连接结束返回 false。 */
    private boolean readNextFrame() throws IOException {
        byte[] h = new byte[9];
        try {
            in.readFully(h);
        } catch (EOFException e) {
            return false;
        }
        int len = ((h[0] & 0xff) << 16) | ((h[1] & 0xff) << 8) | (h[2] & 0xff);
        int type = h[3] & 0xff;
        int flags = h[4] & 0xff;
        int streamId = ((h[5] & 0x7f) << 24) | ((h[6] & 0xff) << 16) | ((h[7] & 0xff) << 8) | (h[8] & 0xff);
        byte[] payload = new byte[len];
        in.readFully(payload);

        switch (type) {
            case SETTINGS -> {
                if ((flags & ACK) == 0) {
                    for (int i = 0; i + 6 <= payload.length; i += 6) {
                        int id = ((payload[i] & 0xff) << 8) | (payload[i + 1] & 0xff);
                        long value = ((long) (payload[i + 2] & 0xff) << 24) | ((payload[i + 3] & 0xff) << 16)
                                | ((payload[i + 4] & 0xff) << 8) | (payload[i + 5] & 0xff);
                        serverSettings.put(id, value);
                    }
                    writeFrame(SETTINGS, ACK, 0, new byte[0]);
                    out.flush();
                }
            }
            case PING -> {
                if ((flags & ACK) == 0) {
                    writeFrame(PING, ACK, 0, payload);
                    out.flush();
                } else {
                    pingAcks++;
                }
            }
            case WINDOW_UPDATE -> {
                if (payload.length >= 4) {
                    long inc = ((long) (payload[0] & 0x7f) << 24) | ((payload[1] & 0xff) << 16)
                            | ((payload[2] & 0xff) << 8) | (payload[3] & 0xff);
                    if (streamId == 0) {
                        connectionWindowUpdates += inc;
                    } else {
                        streamWindowUpdates.merge(streamId, inc, Long::sum);
                    }
                }
            }
            case HEADERS -> {
                ByteArrayOutputStream block = new ByteArrayOutputStream();
                block.writeBytes(payload);
                while ((flags & END_HEADERS) == 0) {
                    byte[] hh = new byte[9];
                    in.readFully(hh);
                    int l2 = ((hh[0] & 0xff) << 16) | ((hh[1] & 0xff) << 8) | (hh[2] & 0xff);
                    int t2 = hh[3] & 0xff;
                    if (t2 != CONTINUATION) {
                        throw new IOException("expected CONTINUATION, got " + t2);
                    }
                    flags = hh[4] & 0xff;
                    byte[] p2 = new byte[l2];
                    in.readFully(p2);
                    block.writeBytes(p2);
                }
                Response r = responses.computeIfAbsent(streamId, k -> new Response());
                r.headerFrames++;
                int statusCode = -1;
                boolean hasStatus = false;
                List<Hpack.Header> decoded = decoder.decode(block.toByteArray());
                for (Hpack.Header hd : decoded) {
                    if (":status".equals(hd.name())) {
                        hasStatus = true;
                        statusCode = Integer.parseInt(hd.value());
                        r.statusHistory.add(statusCode);
                        if (statusCode >= 200) {
                            r.status = statusCode;
                        }
                    }
                }
                if (!hasStatus && r.status >= 200) {
                    // 尾随 HEADERS（trailers；2026-12-26 第三轮 E）：不并入响应头，单独收集
                    r.trailerFrames++;
                    for (Hpack.Header hd : decoded) {
                        r.trailers.computeIfAbsent(hd.name().toLowerCase(), k -> new ArrayList<>())
                                .add(hd.value());
                    }
                } else {
                    for (Hpack.Header hd : decoded) {
                        // interim 1xx 的非伪头不并入最终响应头（100 通常只有 :status）
                        if (!":status".equals(hd.name()) && statusCode >= 200) {
                            r.headers.computeIfAbsent(hd.name().toLowerCase(), k -> new ArrayList<>())
                                    .add(hd.value());
                        }
                    }
                }
                if ((flags & END_STREAM) != 0) {
                    r.endStream = true;
                }
            }
            case DATA -> {
                Response r = responses.computeIfAbsent(streamId, k -> new Response());
                r.body.writeBytes(payload);
                r.dataFrames++;
                r.maxDataFrameLength = Math.max(r.maxDataFrameLength, payload.length);
                if (payload.length > 0 && autoWindowUpdate) {
                    // 归还接收窗口（连接级 + 未结束的流级），让服务端继续发大数据
                    windowUpdate(0, payload.length);
                    if ((flags & END_STREAM) == 0) {
                        windowUpdate(streamId, payload.length);
                    }
                    out.flush();
                }
                if ((flags & END_STREAM) != 0) {
                    r.endStream = true;
                }
            }
            case RST_STREAM -> {
                Response r = responses.computeIfAbsent(streamId, k -> new Response());
                if (payload.length >= 4) {
                    r.rstError = ((payload[0] & 0xff) << 24) | ((payload[1] & 0xff) << 16)
                            | ((payload[2] & 0xff) << 8) | (payload[3] & 0xff);
                }
                r.endStream = true;
            }
            case GOAWAY -> {
                int last = ((payload.length >= 4) ? (((payload[0] & 0x7f) << 24) | ((payload[1] & 0xff) << 16)
                        | ((payload[2] & 0xff) << 8) | (payload[3] & 0xff)) : 0);
                int err = (payload.length >= 8) ? (((payload[4] & 0xff) << 24) | ((payload[5] & 0xff) << 16)
                        | ((payload[6] & 0xff) << 8) | (payload[7] & 0xff)) : 0;
                goaways.add("last=" + last + ",error=" + err);
                return false;
            }
            case PRIORITY, CONTINUATION -> {
                // 忽略
            }
            case 0x5 -> {
                // R6-B 安全复评：PUSH_PROMISE；R7 SR4-03：解码 promised 请求头（promised id + HPACK 块）。
                pushPromises++;
                if (payload.length >= 4 && (flags & END_HEADERS) != 0) {
                    int promised = ((payload[0] & 0x7f) << 24) | ((payload[1] & 0xff) << 16)
                            | ((payload[2] & 0xff) << 8) | (payload[3] & 0xff);
                    ByteArrayOutputStream block = new ByteArrayOutputStream();
                    block.write(payload, 4, payload.length - 4);
                    Map<String, List<String>> hs = new LinkedHashMap<>();
                    for (Hpack.Header hd : decoder.decode(block.toByteArray())) {
                        hs.computeIfAbsent(hd.name().toLowerCase(), k -> new ArrayList<>()).add(hd.value());
                    }
                    pushPromiseHeaders.put(promised, hs);
                }
            }
            default -> {
                // 未知帧：忽略
            }
        }
        return true;
    }

    List<String> goaways() {
        return goaways;
    }

    private void windowUpdate(int streamId, int increment) throws IOException {
        writeFrame(WINDOW_UPDATE, 0, streamId, new byte[] {
                (byte) ((increment >>> 24) & 0x7f), (byte) ((increment >>> 16) & 0xff),
                (byte) ((increment >>> 8) & 0xff), (byte) (increment & 0xff)
        });
    }

    private void writeFrame(int type, int flags, int streamId, byte[] payload) throws IOException {
        byte[] h = new byte[9];
        h[0] = (byte) ((payload.length >>> 16) & 0xff);
        h[1] = (byte) ((payload.length >>> 8) & 0xff);
        h[2] = (byte) (payload.length & 0xff);
        h[3] = (byte) type;
        h[4] = (byte) flags;
        h[5] = (byte) ((streamId >>> 24) & 0x7f);
        h[6] = (byte) ((streamId >>> 16) & 0xff);
        h[7] = (byte) ((streamId >>> 8) & 0xff);
        h[8] = (byte) (streamId & 0xff);
        out.write(h);
        out.write(payload);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            socket.close();
        } catch (IOException ignored) {
            // ignore
        }
    }
}
