package com.openweb.owc.websocket;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.websocket.CloseReason;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Extension;
import jakarta.websocket.server.ServerEndpointConfig;

import com.openweb.owc.connector.ConnectorRequest;
import com.openweb.owc.connector.UpgradeConnection;
import com.openweb.owc.connector.UpgradeHandler;

/**
 * 一条已升级连接的 WebSocket 协议状态机（RFC 6455 §5–§7 + RFC 7692 permessage-deflate）：
 * 帧循环、分片、控制帧、关闭握手、UTF-8 校验、消息大小限制、消息级压缩/解压、心跳空闲超时。
 *
 * <p>所有回调主要运行在连接器 Poller 线程：不得阻塞。心跳扫描在独立的 daemon 调度线程只做
 * {@code sendPing}（线程安全入队）或超时关闭；关闭路径用原子标志保证只发一帧 close、只回调一次。</p>
 */
final class WsConnection implements UpgradeHandler {

    private static final Logger LOG = LoggerFactory.getLogger(WsConnection.class);

    private final WsServerContainer container;
    private final UpgradeConnection connection;
    private final WsServerContainer.Match match;
    private final WsFrameDecoder decoder = new WsFrameDecoder();
    private final WsSession session;
    private final WsCodecs codecs;
    private final WsAnnotatedEndpoint endpoint;
    private final int maxMessageSize;
    private final boolean compressionNegotiated;
    private final WsPerMessageDeflate.Compressor compressor;
    private final WsPerMessageDeflate.Decompressor decompressor;
    private final ByteArrayOutputStream messageBuffer = new ByteArrayOutputStream();
    private final ByteArrayOutputStream outgoingPartialBuffer = new ByteArrayOutputStream();
    private final Object sendLock = new Object();
    private final AtomicBoolean closeFired = new AtomicBoolean();
    private final AtomicBoolean closeSent = new AtomicBoolean();

    private volatile boolean closed;
    private int fragmentedOpcode = -1;
    private boolean fragmentedCompressed;
    /** 未压缩分片文本的增量 UTF-8 校验/解码状态（跨帧携带不完整尾字节）。 */
    private WsTextFragmentValidator textFragmentValidator;
    private int outgoingPartialOpcode = -1;

    /** 最近一次入站活动（任意字节/帧到达）的毫秒时间戳，心跳空闲判定用。 */
    private volatile long lastActivityMs = System.currentTimeMillis();
    /** 已发送空闲 PING 且尚未收到任何入站活动。 */
    private volatile boolean pingPending;
    private volatile long pingSentAtMs;

    WsConnection(WsServerContainer container, UpgradeConnection connection, ConnectorRequest request,
                 WsServerContainer.Match match, String subprotocol,
                 WsPerMessageDeflate.Negotiation negotiation,
                 ServerEndpointConfig perConnectionConfig, Object endpointInstance) {
        this(container, connection, request.message().queryString(), WsHandshake.requestUri(request),
                request.secure(), match, subprotocol, negotiation, null, perConnectionConfig, endpointInstance);
    }

    WsConnection(WsServerContainer container, UpgradeConnection connection, ConnectorRequest request,
                 WsServerContainer.Match match, String subprotocol,
                 WsPerMessageDeflate.Negotiation negotiation, List<Extension> negotiatedExtensions,
                 ServerEndpointConfig perConnectionConfig, Object endpointInstance) {
        this(container, connection, request.message().queryString(), WsHandshake.requestUri(request),
                request.secure(), match, subprotocol, negotiation, negotiatedExtensions,
                perConnectionConfig, endpointInstance);
    }

    /** Servlet 程序化升级（upgradeHttpToWebSocket）：连接元数据来自 Servlet 请求（不依赖 ConnectorRequest）。 */
    WsConnection(WsServerContainer container, UpgradeConnection connection, String queryString, URI requestUri,
                 boolean secure, WsServerContainer.Match match, String subprotocol,
                 WsPerMessageDeflate.Negotiation negotiation,
                 ServerEndpointConfig perConnectionConfig, Object endpointInstance) {
        this(container, connection, queryString, requestUri, secure, match, subprotocol, negotiation, null,
                perConnectionConfig, endpointInstance);
    }

    WsConnection(WsServerContainer container, UpgradeConnection connection, String queryString, URI requestUri,
                 boolean secure, WsServerContainer.Match match, String subprotocol,
                 WsPerMessageDeflate.Negotiation negotiation, List<Extension> negotiatedExtensions,
                 ServerEndpointConfig perConnectionConfig, Object endpointInstance) {
        this.container = container;
        this.connection = connection;
        this.match = match;
        this.maxMessageSize = container.maxMessageSize();
        // R9-DEPLOY-01：把 maxMessageSize（以帧硬上限 MAX_FRAME_SIZE 封顶）交给解码器，
        // 解析出帧头长度后立即判超限 → 1009，避免整帧在 maxMessageSize 生效前被缓冲。
        this.decoder.setMaxFrameSize(Math.min(this.maxMessageSize, WsFrameDecoder.MAX_FRAME_SIZE));
        this.compressionNegotiated = negotiation != null;
        this.compressor = negotiation == null
                ? null : new WsPerMessageDeflate.Compressor(negotiation.serverNoContextTakeover(),
                        negotiation.serverMaxWindowBits());
        this.decompressor = negotiation == null
                ? null : new WsPerMessageDeflate.Decompressor(negotiation.clientNoContextTakeover());
        this.decoder.setAllowRsv1(compressionNegotiated);

        String query = queryString;
        String rawQuery = query == null ? "" : query;
        URI uri = requestUri;
        Map<String, List<String>> parameterMap = new LinkedHashMap<>(
                WsHandshake.parameterMap(rawQuery, match.pathParams()));
        List<Extension> sessionExtensions;
        if (negotiatedExtensions != null) {
            sessionExtensions = negotiatedExtensions;
        } else {
            sessionExtensions = negotiation == null
                    ? List.of() : List.of(negotiation.extension());
        }
        this.session = new WsSession(this, container, UUID.randomUUID().toString(), uri, query,
                parameterMap, match.pathParams(), subprotocol, secure,
                sessionExtensions,
                container.getDefaultMaxSessionIdleTimeout(),
                container.getDefaultMaxTextMessageBufferSize(),
                container.getDefaultMaxBinaryMessageBufferSize(),
                perConnectionConfig.getUserProperties());
        this.codecs = WsCodecs.create(match.endpoint().encoders(), match.endpoint().decoders(),
                perConnectionConfig);
        session.attachCodecs(codecs);
        this.endpoint = new WsAnnotatedEndpoint(match.endpoint(), session, codecs,
                perConnectionConfig, endpointInstance);
    }

    WsSession session() {
        return session;
    }

    // ------------------------------------------------------------------
    // UpgradeHandler（Poller 线程）
    // ------------------------------------------------------------------

    /**
     * 端点类所属的 webapp ClassLoader（WAR 部署时由 WebappClassLoader 加载）。调用端点回调时
     * 作为线程上下文 ClassLoader，使 {@code ContainerProvider.getWebSocketContainer()} /
     * {@code ServerEndpointConfig.Configurator.getContainerDefaultConfigurator()} 的
     * ServiceLoader 能发现该 WAR 的 {@code META-INF/services}（TCK containerprovider/metainf）。
     */
    private ClassLoader endpointClassLoader() {
        Class<?> endpointClass = match != null && match.endpoint() != null
                ? match.endpoint().endpointClass() : null;
        return endpointClass == null ? null : endpointClass.getClassLoader();
    }

    private ClassLoader enterEndpointContext() {
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        ClassLoader webapp = endpointClassLoader();
        if (webapp != null && webapp != previous) {
            Thread.currentThread().setContextClassLoader(webapp);
        }
        return previous;
    }

    private static void restoreEndpointContext(ClassLoader previous) {
        if (previous != null) {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Override
    public void onUpgrade(ByteBuffer initialData) {
        touchActivity();
        session.markOpened();
        ClassLoader previousTccl = enterEndpointContext();
        try {
            endpoint.open();
        } catch (Throwable t) {
            LOG.warn("WebSocket @OnOpen failed: {}", t.toString());
            reportError(t);
            fail(1011, "endpoint onOpen failed");
            return;
        } finally {
            restoreEndpointContext(previousTccl);
        }
        if (initialData != null && initialData.hasRemaining()) {
            byte[] bytes = new byte[initialData.remaining()];
            initialData.get(bytes);
            onData(ByteBuffer.wrap(bytes));
        }
    }

    @Override
    public void onData(ByteBuffer data) {
        if (closed || data == null || !data.hasRemaining()) {
            return;
        }
        touchActivity();
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        ClassLoader previousTccl = enterEndpointContext();
        try {
            // 分片喂入（R9-DEPLOY-01）：按 FEED_CHUNK_SIZE 逐步 append + next()，解析出声明长度即做
            // maxFrameSize 检查；未完整帧不会一次把大块数据读入解码器缓冲（append 另有硬上限兜底）。
            int offset = 0;
            while (offset < bytes.length && !closed) {
                int chunk = Math.min(bytes.length - offset, WsFrameDecoder.FEED_CHUNK_SIZE);
                decoder.append(bytes, offset, chunk);
                offset += chunk;
                while (!closed) {
                    WsFrame frame = decoder.next();
                    if (frame == null) {
                        break;
                    }
                    handleFrame(frame);
                }
            }
        } catch (WsProtocolException e) {
            // 解码失败（1007）等协议错误也要通知 @OnError（携带 DecodeException 根因），
            // 再以对应 close code 关闭（TCK throwingcoder 期望 @OnError 收到解码异常消息）。
            reportError(e);
            fail(e.closeCode(), e.getMessage());
        } catch (Throwable t) {
            LOG.warn("WebSocket handler error: {}", t.toString());
            reportError(t);
            fail(1011, "internal error");
        } finally {
            restoreEndpointContext(previousTccl);
        }
    }

    @Override
    public void onClose() {
        boolean wasClosed = closed;
        closed = true;
        pingPending = false;
        session.markClosed();
        if (!wasClosed && !closeFired.get()) {
            fireClose(new CloseReason(CloseReason.CloseCodes.CLOSED_ABNORMALLY,
                    "connection closed without close handshake"));
        }
    }

    /** 任意入站数据到达：刷新空闲计时并取消待确认的 PING 状态。 */
    private void touchActivity() {
        lastActivityMs = System.currentTimeMillis();
        pingPending = false;
    }

    // ------------------------------------------------------------------
    // 心跳 / 空闲超时（由 WsHeartbeatScheduler 线程调用）
    // ------------------------------------------------------------------

    /**
     * 心跳扫描：空闲达到 {@code maxIdleTimeout} 发 PING；再过相同时间仍无任何入站活动 → 1001 关闭。
     * {@code maxIdleTimeout <= 0} 禁用。收到 PONG（或任意入站帧）会刷新 lastActivity 并清除 pingPending。
     */
    /**
     * 空闲超时扫描（WSC-2.2.2 / Session.setMaxIdleTimeout）：会话在 {@code maxIdleTimeout}
     * 内没有任何入站帧（文本/二进制/分片/PING/PONG 都算活动）即由容器关闭；<b>不主动发 PING</b>
     * ——否则对端按 RFC 6455 自动回 PONG，会把空闲计时无限续期，TCK setTimeout2 永不超时
     * （同时未请求的 PONG 仍须续期，sendPongDelaysTimoutOnServerTest）。
     * {@code maxIdleTimeout <= 0} 禁用。
     */
    void checkIdle(long now) {
        if (closed) {
            return;
        }
        long timeout = session.getMaxIdleTimeout();
        if (timeout <= 0) {
            return;
        }
        if (now - lastActivityMs >= timeout) {
            closeIdleTimeout();
        }
    }

    /**
     * 容器本地判定空闲超时关闭：线上 1001 + "idle timeout"（RFC 6455 可发送的 close code），
     * 本地 {@code @OnClose} 的 CloseReason 报告 1006 CLOSED_ABNORMALLY（WSC-2.1.5-1：本地容器
     * 判定会话超时等本地发起的关闭必须使用 1006）。
     */
    void closeIdleTimeout() {
        if (closed) {
            return;
        }
        closed = true;
        pingPending = false;
        try {
            if (closeSent.compareAndSet(false, true)) {
                connection.send(ByteBuffer.wrap(WsFrameEncoder.close(1001, "idle timeout")));
            }
        } catch (RuntimeException ignored) {
            // best effort
        }
        session.markClosed();
        fireClose(new CloseReason(CloseReason.CloseCodes.CLOSED_ABNORMALLY, "idle timeout"));
        connection.close();
    }

    // ------------------------------------------------------------------
    // 帧处理
    // ------------------------------------------------------------------

    private void handleFrame(WsFrame frame) throws WsProtocolException {
        if (frame.isControl()) {
            switch (frame.opcode()) {
                case WsFrame.OP_PING -> sendFrame(WsFrame.OP_PONG, frame.payload(), true);
                case WsFrame.OP_PONG -> {
                    // 任意入站帧（含未请求的 PONG / PING）都刷新空闲计时：WSC-2.2.5-2
                    // sendPongDelaysTimoutOnServerTest / sendPingDelaysTimoutOnServerTest。
                    session.dispatchPong(frame.payload());
                    endpoint.messagePong(frame.payload());
                }
                case WsFrame.OP_CLOSE -> handlePeerClose(frame.payload());
                default -> throw new WsProtocolException(1002, "unknown control opcode");
            }
            return;
        }
        switch (frame.opcode()) {
            case WsFrame.OP_TEXT, WsFrame.OP_BINARY -> {
                if (fragmentedOpcode != -1) {
                    throw new WsProtocolException(1002, "new data frame while a fragmented message is in progress");
                }
                if (frame.fin()) {
                    if (frame.rsv1()) {
                        deliverCompressed(frame.opcode(), frame.payload());
                    } else if (frame.opcode() == WsFrame.OP_TEXT) {
                        // 先做大小上限 + 严格 UTF-8 校验，再投递 Partial/Whole（不得先投递替换字符）。
                        int limit = effectiveMaxMessageSize(WsFrame.OP_TEXT);
                        if (frame.payload().length > limit) {
                            throw new WsProtocolException(1009, "message too big (limit " + limit + ")");
                        }
                        String text = decodeUtf8(frame.payload());
                        dispatchPartialText(text, true);
                        dispatchText(text);
                    } else {
                        int limit = effectiveMaxMessageSize(WsFrame.OP_BINARY);
                        if (frame.payload().length > limit) {
                            throw new WsProtocolException(1009, "message too big (limit " + limit + ")");
                        }
                        dispatchPartialBinary(frame.payload(), true);
                        dispatchBinary(frame.payload());
                    }
                } else {
                    fragmentedOpcode = frame.opcode();
                    fragmentedCompressed = frame.rsv1();
                    messageBuffer.reset();
                    messageBuffer.write(frame.payload(), 0, frame.payload().length);
                    checkMessageSize();
                    if (!fragmentedCompressed) {
                        if (frame.opcode() == WsFrame.OP_TEXT) {
                            textFragmentValidator = new WsTextFragmentValidator();
                            dispatchPartialText(textFragmentValidator.accept(frame.payload(), false), false);
                        } else {
                            dispatchPartialBinary(frame.payload(), false);
                        }
                    }
                }
            }
            case WsFrame.OP_CONTINUATION -> {
                if (fragmentedOpcode == -1) {
                    throw new WsProtocolException(1002, "unexpected continuation frame");
                }
                messageBuffer.write(frame.payload(), 0, frame.payload().length);
                checkMessageSize();
                if (fragmentedCompressed) {
                    if (frame.fin()) {
                        byte[] full = messageBuffer.toByteArray();
                        int opcode = fragmentedOpcode;
                        fragmentedOpcode = -1;
                        fragmentedCompressed = false;
                        messageBuffer.reset();
                        deliverCompressed(opcode, full);
                    }
                } else {
                    if (fragmentedOpcode == WsFrame.OP_TEXT) {
                        String partial = textFragmentValidator == null
                                ? "" : textFragmentValidator.accept(frame.payload(), frame.fin());
                        dispatchPartialText(partial, frame.fin());
                        if (frame.fin()) {
                            textFragmentValidator = null;
                        }
                    } else {
                        dispatchPartialBinary(frame.payload(), frame.fin());
                    }
                    if (frame.fin()) {
                        byte[] full = messageBuffer.toByteArray();
                        int opcode = fragmentedOpcode;
                        fragmentedOpcode = -1;
                        messageBuffer.reset();
                        deliver(opcode, full);
                    }
                }
            }
            default -> throw new WsProtocolException(1002, "unknown data opcode");
        }
    }

    /** Effective limit: container maxMessageSize, optionally tightened by @OnMessage(maxMessageSize). */
    private int effectiveMaxMessageSize(int opcode) {
        long limit = maxMessageSize;
        long handlerLimit = endpoint.maxMessageSize(opcode == WsFrame.OP_TEXT);
        if (handlerLimit > 0 && handlerLimit < limit) {
            limit = handlerLimit;
        }
        return (int) Math.min(limit, Integer.MAX_VALUE);
    }

    private void checkMessageSize() throws WsProtocolException {
        int limit = effectiveMaxMessageSize(fragmentedOpcode == -1 ? WsFrame.OP_TEXT : fragmentedOpcode);
        if (messageBuffer.size() > limit) {
            throw new WsProtocolException(1009, "message too big (limit " + limit + ")");
        }
    }

    /** 压缩消息：解压（有界、防膨胀）后按整条消息投递；压缩数据非法 → 1007，解压超限 → 1009。 */
    private void deliverCompressed(int opcode, byte[] compressed) throws WsProtocolException {
        int limit = effectiveMaxMessageSize(opcode);
        if (compressed.length > limit) {
            throw new WsProtocolException(1009, "message too big (limit " + limit + ")");
        }
        byte[] inflated = decompressor.decompress(compressed, limit);
        if (inflated.length > limit) {
            throw new WsProtocolException(1009, "message too big (limit " + limit + ")");
        }
        // 压缩消息的 Partial 语义：整条解压后投递一次（last=true）
        if (opcode == WsFrame.OP_TEXT) {
            // 解压后的文本先做严格 UTF-8 校验（非法不投递），再投递 Partial/Whole。
            String text = decodeUtf8(inflated);
            dispatchPartialText(text, true);
            dispatchText(text);
        } else {
            dispatchPartialBinary(inflated, true);
            dispatchBinary(inflated);
        }
    }

    private void dispatchPartialText(String partial, boolean last) throws WsProtocolException {
        session.dispatchPartialText(partial, last);
        endpoint.messageTextPartial(partial, last);
    }

    private void dispatchPartialBinary(byte[] payload, boolean last) throws WsProtocolException {
        session.dispatchPartialBinary(payload, last);
        endpoint.messageBinaryPartial(payload, last);
    }

    private void dispatchText(String text) throws WsProtocolException {
        session.dispatchText(text);
        endpoint.messageText(text);
    }

    private void dispatchBinary(byte[] payload) throws WsProtocolException {
        session.dispatchBinary(payload);
        endpoint.messageBinary(payload);
    }

    /** 分片消息末帧（已逐帧 Partial 投递）的 Whole 投递；大小/UTF-8 已在分片路径校验。 */
    private void deliver(int opcode, byte[] payload) throws WsProtocolException {
        int limit = effectiveMaxMessageSize(opcode);
        if (payload.length > limit) {
            throw new WsProtocolException(1009, "message too big (limit " + limit + ")");
        }
        if (opcode == WsFrame.OP_TEXT) {
            dispatchText(decodeUtf8(payload));
        } else {
            dispatchBinary(payload);
        }
    }

    private void handlePeerClose(byte[] payload) throws WsProtocolException {
        if (payload.length == 1) {
            throw new WsProtocolException(1002, "invalid close payload length");
        }
        int code = 1005;
        String reason = "";
        if (payload.length >= 2) {
            code = ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
            if (!validCloseCode(code)) {
                throw new WsProtocolException(1002, "invalid close code: " + code);
            }
            if (payload.length > 2) {
                reason = decodeUtf8(Arrays.copyOfRange(payload, 2, payload.length));
            }
        }
        if (closed) {
            return;
        }
        closed = true;
        pingPending = false;
        if (closeSent.compareAndSet(false, true)) {
            try {
                connection.send(ByteBuffer.wrap(WsFrameEncoder.close(code == 1005 ? 1000 : code, "")));
            } catch (RuntimeException ignored) {
                // best effort
            }
        }
        session.markClosed();
        fireClose(new CloseReason(closeCodeOf(code), reason));
        connection.close();
    }

    private static boolean validCloseCode(int code) {
        return code == 1000 || code == 1001 || code == 1002 || code == 1003
                || (code >= 1007 && code <= 1011) || (code >= 3000 && code <= 4999);
    }

    private static CloseReason.CloseCode closeCodeOf(int code) {
        try {
            return CloseReason.CloseCodes.getCloseCode(code);
        } catch (IllegalArgumentException e) {
            return CloseReason.CloseCodes.NORMAL_CLOSURE;
        }
    }

    private static String decodeUtf8(byte[] payload) throws WsProtocolException {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(payload)).toString();
        } catch (CharacterCodingException e) {
            throw new WsProtocolException(1007, "invalid UTF-8 in text message");
        }
    }

    // ------------------------------------------------------------------
    // 发送（session / remote endpoint 调用，线程安全）
    // ------------------------------------------------------------------

    boolean isClosed() {
        return closed;
    }

    void sendText(String text, boolean last) throws IOException {
        sendPartial(WsFrame.OP_TEXT, text == null ? new byte[0]
                : text.getBytes(StandardCharsets.UTF_8), last);
    }

    void sendText(String text) throws IOException {
        sendText(text, true);
    }

    void sendBinary(byte[] data, boolean last) throws IOException {
        sendPartial(WsFrame.OP_BINARY, data == null ? new byte[0] : data, last);
    }

    void sendBinary(byte[] data) throws IOException {
        sendBinary(data, true);
    }

    private void sendPartial(int opcode, byte[] payload, boolean last) throws IOException {
        synchronized (sendLock) {
            if (closed) {
                throw new IOException("WebSocket session is closed");
            }
            if (compressor != null) {
                sendCompressedPartial(opcode, payload, last);
            } else {
                sendPartialPlain(opcode, payload, last);
            }
        }
    }

    /** 未协商压缩：保持原有逐帧发送语义（partial 立即以 TEXT/BINARY + CONTINUATION 帧发出）。 */
    private void sendPartialPlain(int opcode, byte[] payload, boolean last) {
        int frameOpcode;
        if (outgoingPartialOpcode == -1) {
            frameOpcode = opcode;
            if (!last) {
                outgoingPartialOpcode = opcode;
            }
        } else {
            frameOpcode = WsFrame.OP_CONTINUATION;
            if (last) {
                outgoingPartialOpcode = -1;
            }
        }
        sendFrame(frameOpcode, payload, last, false);
    }

    /**
     * 协商压缩：partial 序列在本地累积，last=true 时合并为一条消息整体压缩后以单个 FIN 帧
     * （RSV1=1）发出；续帧 RSV1=0。context takeover 时由持久 Compressor 复用 LZ77 历史；
     * {@code server_max_window_bits<15} 时 Compressor 走 stored-block 流（无历史、无回引）。
     */
    private void sendCompressedPartial(int opcode, byte[] payload, boolean last) {
        if (outgoingPartialOpcode == -1) {
            outgoingPartialOpcode = opcode;
            outgoingPartialBuffer.reset();
        }
        outgoingPartialBuffer.write(payload, 0, payload.length);
        if (!last) {
            return;
        }
        int messageOpcode = outgoingPartialOpcode;
        outgoingPartialOpcode = -1;
        byte[] message = outgoingPartialBuffer.toByteArray();
        outgoingPartialBuffer.reset();
        byte[] compressed = compressor.compress(message);
        sendFrame(messageOpcode, compressed, true, true);
    }

    void sendPing(byte[] payload) throws IOException {
        sendFrame(WsFrame.OP_PING, payload == null ? new byte[0] : payload, true);
    }

    void sendPong(byte[] payload) throws IOException {
        sendFrame(WsFrame.OP_PONG, payload == null ? new byte[0] : payload, true);
    }

    private void sendFrame(int opcode, byte[] payload, boolean fin) {
        sendFrame(opcode, payload, fin, false);
    }

    private void sendFrame(int opcode, byte[] payload, boolean fin, boolean rsv1) {
        if (closed) {
            throw new IllegalStateException("WebSocket session is closed");
        }
        connection.send(ByteBuffer.wrap(WsFrameEncoder.encode(fin, rsv1, opcode, payload)));
        // WSC-2.2.2 / Session.setMaxIdleTimeout: 空闲 = 既没有发送也没有接收消息。出站活动同样
        // 刷新空闲计时（Tomcat WsSession.lastActiveWrite 语义），否则只发不收的连接会在
        // maxIdleTimeout 后被容器误判空闲关闭。
        touchActivity();
    }

    // ------------------------------------------------------------------
    // 关闭
    // ------------------------------------------------------------------

    void closeFromSession(int code, String reason) {
        if (closed) {
            return;
        }
        closed = true;
        pingPending = false;
        try {
            if (closeSent.compareAndSet(false, true)) {
                connection.send(ByteBuffer.wrap(WsFrameEncoder.close(code, reason)));
            }
        } catch (RuntimeException ignored) {
            // best effort
        }
        session.markClosed();
        fireClose(new CloseReason(closeCodeOf(code), reason == null ? "" : reason));
        connection.close();
    }

    private void fail(int code, String reason) {
        if (closed) {
            return;
        }
        closed = true;
        pingPending = false;
        try {
            if (closeSent.compareAndSet(false, true)) {
                connection.send(ByteBuffer.wrap(WsFrameEncoder.close(code, reason)));
            }
        } catch (RuntimeException ignored) {
            // best effort
        }
        session.markClosed();
        fireClose(new CloseReason(closeCodeOf(code), reason == null ? "" : reason));
        connection.close();
    }

    void reportError(Throwable error) {
        try {
            endpoint.error(error);
        } catch (Throwable t) {
            LOG.warn("WebSocket @OnError failed: {}", t.toString());
        }
    }

    private void fireClose(CloseReason reason) {
        if (closeFired.compareAndSet(false, true)) {
            try {
                endpoint.close(reason);
            } catch (Throwable t) {
                LOG.warn("WebSocket @OnClose failed: {}", t.toString());
            }
            try {
                codecs.destroy();
            } catch (Throwable t) {
                LOG.warn("WebSocket codec destroy failed: {}", t.toString());
            }
            try {
                if (compressor != null) {
                    compressor.close();
                }
            } catch (Throwable t) {
                LOG.warn("WebSocket deflate compressor close failed: {}", t.toString());
            }
            try {
                if (decompressor != null) {
                    decompressor.close();
                }
            } catch (Throwable t) {
                LOG.warn("WebSocket deflate decompressor close failed: {}", t.toString());
            }
        }
    }

}
