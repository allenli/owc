package com.openweb.owc.websocket.client;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.StringReader;
import java.io.Writer;
import java.lang.reflect.Method;
import java.net.Socket;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.CloseReason;
import jakarta.websocket.DecodeException;
import jakarta.websocket.EncodeException;
import jakarta.websocket.Extension;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.PongMessage;
import jakarta.websocket.RemoteEndpoint;
import jakarta.websocket.SendHandler;
import jakarta.websocket.SendResult;
import jakarta.websocket.Session;

import com.openweb.owc.websocket.WsClientCodecSupport;
import com.openweb.owc.websocket.WsFrame;
import com.openweb.owc.websocket.WsFrameDecoder;
import com.openweb.owc.websocket.WsFrameEncoder;
import com.openweb.owc.websocket.WsHandshake;
import com.openweb.owc.websocket.WsMessageHandlers;
import com.openweb.owc.websocket.WsPrimitiveCodecs;
import com.openweb.owc.websocket.WsProtocolException;
import com.openweb.owc.websocket.WsTextFragmentValidator;

/**
 * Client-side {@link Session} over a live RFC 6455 connection. Client frames are masked; inbound
 * server frames must be unmasked (masked server frame → 1002). A daemon reader thread decodes
 * frames, handles fragmentation, strict UTF-8, ping→pong, close handshake and message dispatch
 * (typed {@link MessageHandler}s + annotated endpoint methods).
 */
final class WsClientSession implements Session {

    private static final Logger LOG = LoggerFactory.getLogger(WsClientSession.class);
    private static final int CLOSE_HANDSHAKE_TIMEOUT_MS = 5_000;

    private final WsClientContainer container;
    private final URI requestUri;
    private final String queryString;
    private final Map<String, List<String>> requestParameterMap;
    private final Map<String, Object> userProperties;
    private final boolean secure;
    private final String negotiatedSubprotocol;
    private final List<Extension> negotiatedExtensions;
    private final String id = UUID.randomUUID().toString();
    private final Socket socket;
    private final BufferedInputStream in;
    private final BufferedOutputStream out;
    private final WsFrameDecoder decoder = new WsFrameDecoder();
    private final byte[] chunk = new byte[WsFrameDecoder.FEED_CHUNK_SIZE];
    private final WsClientCodecSupport codecs;
    private final WsClientEndpointDispatcher endpoint;
    private final ClientEndpointConfig endpointConfig;

    private final WsMessageHandlers messageHandlers;
    private final Object sendLock = new Object();
    private final AtomicBoolean closeSent = new AtomicBoolean();
    private final AtomicBoolean closeFired = new AtomicBoolean();
    /** Counted down once the close handshake has completed and @OnClose has been delivered. */
    private final CountDownLatch closeComplete = new CountDownLatch(1);
    /** Reader thread, used to avoid blocking on the close handshake from inside a callback. */
    private volatile Thread readerThread;
    /** Generation token cancelling stale idle-timeout checks when the timeout is changed/closed. */
    private final AtomicLong idleGeneration = new AtomicLong();
    private volatile long lastActivityNanos = System.nanoTime();

    private volatile boolean open = true;
    private volatile boolean socketClosed;
    private volatile CloseReason sentCloseReason;
    private volatile boolean closeHandshakeFailed;
    private volatile long maxIdleTimeout;
    private volatile int maxTextMessageBufferSize;
    private volatile int maxBinaryMessageBufferSize;
    private volatile long asyncSendTimeout;
    private volatile RemoteEndpoint.Basic basicRemote;
    private volatile RemoteEndpoint.Async asyncRemote;

    private final Object remoteLock = new Object();
    private final ByteArrayOutputStream messageBuffer = new ByteArrayOutputStream();
    private int fragmentedOpcode = -1;
    /** 未压缩分片文本的增量 UTF-8 校验/解码状态（跨帧携带不完整尾字节）。 */
    private WsTextFragmentValidator textFragmentValidator;
    private int outgoingPartialOpcode = -1;
    private boolean listenerAttached;

    WsClientSession(WsClientContainer container, WsClientHandshake.Result handshake, URI requestUri,
                    ClientEndpointConfig config, WsClientCodecSupport codecs,
                    WsClientEndpointDispatcher.Model model, Object endpointInstance) {
        this.container = container;
        this.socket = handshake.socket();
        this.in = handshake.in();
        this.out = handshake.out();
        this.decoder.setExpectMasked(false);
        this.decoder.setMaxFrameSize(Math.max(1, Math.min(WsFrameDecoder.MAX_FRAME_SIZE,
                Math.max(container.newMaxTextMessageBufferSize(), container.newMaxBinaryMessageBufferSize()))));
        this.secure = handshake.secure();
        this.negotiatedSubprotocol = handshake.subprotocol() == null ? "" : handshake.subprotocol();
        this.negotiatedExtensions = handshake.negotiatedExtensions() == null
                ? List.of() : List.copyOf(handshake.negotiatedExtensions());
        this.requestUri = requestUri;
        this.queryString = requestUri.getRawQuery();
        this.requestParameterMap = WsHandshake.parseQuery(this.queryString);
        this.endpointConfig = config;
        Map<String, Object> configured = config.getUserProperties();
        this.userProperties = new ConcurrentHashMap<>();
        if (configured != null) {
            this.userProperties.putAll(configured);
        }
        this.codecs = codecs;
        this.maxIdleTimeout = container.newMaxIdleTimeout();
        this.maxTextMessageBufferSize = container.newMaxTextMessageBufferSize();
        this.maxBinaryMessageBufferSize = container.newMaxBinaryMessageBufferSize();
        this.asyncSendTimeout = container.newAsyncSendTimeout();
        this.messageHandlers = new WsMessageHandlers(codecs, this::reportError);
        this.endpoint = new WsClientEndpointDispatcher(model, endpointInstance, this, config, codecs);
    }

    /** Registers the session, invokes @OnOpen, then starts the daemon reader thread. */
    void start() {
        container.sessionOpened(this);
        try {
            endpoint.open();
        } catch (Throwable t) {
            reportError(t);
            fail(1011, "endpoint onOpen failed");
            return;
        }
        Thread reader = new Thread(this::readLoop, "owc-ws-client-reader-" + id.substring(0, 8));
        reader.setDaemon(true);
        readerThread = reader;
        listenerAttached = true;
        reader.start();
        armIdleTimeout();
    }

    // ------------------------------------------------------------------
    // Reader loop & frame handling
    // ------------------------------------------------------------------

    private void readLoop() {
        try {
            while (!socketClosed) {
                int n = in.read(chunk);
                if (n < 0) {
                    if (decoder.bufferedBytes() > 0) {
                        throw new IOException("connection closed in the middle of a WebSocket frame");
                    }
                    onTransportClosed(null);
                    return;
                }
                decoder.append(chunk, 0, n);
                while (!socketClosed) {
                    WsFrame frame = decoder.next();
                    if (frame == null) {
                        break;
                    }
                    handleFrame(frame);
                }
            }
        } catch (WsProtocolException e) {
            reportError(e);
            fail(e.closeCode(), e.getMessage());
        } catch (IOException e) {
            onTransportClosed(e);
        } catch (Throwable t) {
            reportError(t);
            fail(1011, "internal error");
        }
    }

    private void handleFrame(WsFrame frame) throws WsProtocolException {
        touchActivity();
        if (frame.isControl()) {
            switch (frame.opcode()) {
                case WsFrame.OP_PING -> sendAutoPong(frame.payload());
                case WsFrame.OP_PONG -> {
                    dispatchPongMessage(frame.payload());
                    try {
                        endpoint.onPong(frame.payload());
                    } catch (WsClientEndpointDispatcher.DecodeFailure e) {
                        throw new WsProtocolException(1007, e.getMessage(), e);
                    } catch (RuntimeException e) {
                        throw e;
                    }
                }
                case WsFrame.OP_CLOSE -> handlePeerClose(frame.payload());
                default -> throw new WsProtocolException(1002, "unknown control opcode");
            }
            return;
        }
        switch (frame.opcode()) {
            case WsFrame.OP_TEXT, WsFrame.OP_BINARY -> {
                if (fragmentedOpcode != -1) {
                    throw new WsProtocolException(1002,
                            "new data frame while a fragmented message is in progress");
                }
                if (frame.fin()) {
                    deliver(frame.opcode(), frame.payload(), true);
                } else {
                    fragmentedOpcode = frame.opcode();
                    messageBuffer.reset();
                    messageBuffer.write(frame.payload(), 0, frame.payload().length);
                    checkMessageSize(frame.opcode());
                    if (frame.opcode() == WsFrame.OP_TEXT) {
                        textFragmentValidator = new WsTextFragmentValidator();
                        dispatchPartialText(textFragmentValidator.accept(frame.payload(), false), false);
                    } else {
                        dispatchPartialBinary(frame.payload(), false);
                    }
                }
            }
            case WsFrame.OP_CONTINUATION -> {
                if (fragmentedOpcode == -1) {
                    throw new WsProtocolException(1002, "unexpected continuation frame");
                }
                messageBuffer.write(frame.payload(), 0, frame.payload().length);
                checkMessageSize(fragmentedOpcode);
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
                    int opcode = fragmentedOpcode;
                    fragmentedOpcode = -1;
                    byte[] full = messageBuffer.toByteArray();
                    messageBuffer.reset();
                    // The final fragment was already delivered to @OnMessage(partial=true)
                    // handlers above; only whole-message handlers receive the reassembled message.
                    deliver(opcode, full, false);
                }
            }
            default -> throw new WsProtocolException(1002, "unknown data opcode");
        }
    }

    /** Effective message size limit: session max buffer, optionally tightened by @OnMessage(maxMessageSize). */
    private long messageLimit(boolean text) {
        long limit = text ? maxTextMessageBufferSize : maxBinaryMessageBufferSize;
        long handlerLimit = endpoint.maxMessageSize(text);
        if (handlerLimit > 0 && (limit <= 0 || handlerLimit < limit)) {
            limit = handlerLimit;
        }
        return limit;
    }

    private void checkMessageSize(int opcode) throws WsProtocolException {
        long limit = messageLimit(opcode == WsFrame.OP_TEXT);
        if (limit > 0 && messageBuffer.size() > limit) {
            throw new WsProtocolException(1009, "message too big (limit " + limit + ")");
        }
    }

    private void deliver(int opcode, byte[] payload, boolean partialPending) throws WsProtocolException {
        long limit = messageLimit(opcode == WsFrame.OP_TEXT);
        if (limit > 0 && payload.length > limit) {
            throw new WsProtocolException(1009, "message too big (limit " + limit + ")");
        }
        if (opcode == WsFrame.OP_TEXT) {
            String text = decodeUtf8(payload);
            if (partialPending) {
                dispatchPartialText(text, true);
            }
            dispatchText(text);
        } else {
            if (partialPending) {
                dispatchPartialBinary(payload, true);
            }
            dispatchBinary(payload);
        }
    }

    private void dispatchPartialText(String text, boolean last) throws WsProtocolException {
        messageHandlers.dispatchPartialText(text, last);
        try {
            endpoint.onPartialText(text, last);
        } catch (WsClientEndpointDispatcher.DecodeFailure e) {
            throw decodeFailure(e);
        }
    }

    private void dispatchPartialBinary(byte[] data, boolean last) throws WsProtocolException {
        messageHandlers.dispatchPartialBinary(data, last);
        try {
            endpoint.onPartialBinary(data, last);
        } catch (WsClientEndpointDispatcher.DecodeFailure e) {
            throw decodeFailure(e);
        }
    }

    private void dispatchText(String text) throws WsProtocolException {
        messageHandlers.dispatchText(text);
        try {
            endpoint.onText(text);
        } catch (WsClientEndpointDispatcher.DecodeFailure e) {
            throw decodeFailure(e);
        }
    }

    private void dispatchBinary(byte[] data) throws WsProtocolException {
        messageHandlers.dispatchBinary(data);
        try {
            endpoint.onBinary(data);
        } catch (WsClientEndpointDispatcher.DecodeFailure e) {
            throw decodeFailure(e);
        }
    }

    private WsProtocolException decodeFailure(WsClientEndpointDispatcher.DecodeFailure e) {
        Throwable cause = e.getCause();
        if (cause instanceof WsProtocolException protocol) {
            // Preserve the Decoder's DecodeException as the root cause so @OnError sees its message
            // (getCauseMessage walks to the deepest cause); readLoop reports the error exactly once.
            Throwable root = protocol.getCause();
            return new WsProtocolException(protocol.closeCode(), protocol.getMessage(),
                    root != null ? root : protocol);
        }
        return new WsProtocolException(1007, e.getMessage(), cause != null ? cause : e);
    }

    private void dispatchPongMessage(byte[] payload) {
        messageHandlers.dispatchPong(payload);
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
        CloseReason.CloseCode closeCode = closeCodeOf(code);
        boolean reply;
        synchronized (sendLock) {
            reply = closeSent.compareAndSet(false, true);
            if (reply) {
                try {
                    byte[] replyPayload = payload.length == 0 ? new byte[0] : closePayload(code == 1005 ? 1000 : code, "");
                    writeFrame(WsFrame.OP_CLOSE, replyPayload, true);
                } catch (IOException ignored) {
                    // peer is gone
                }
            }
        }
        closeQuietly();
        CloseReason closeReason = new CloseReason(closeCode, reason);
        // Deliver @OnClose before marking the session closed: TCK helpers poll Session.isOpen()
        // to wait for the close event, so isOpen() must only become false after the callback ran.
        fireClose(closeReason);
    }

    private static byte[] closePayload(int code, String reason) {
        // 与服务器共用：reason 限定 123 字节且在 UTF-8 字符边界截断（RFC 6455 §5.5.1）。
        return WsFrameEncoder.closePayload(code, reason);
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

    private void onTransportClosed(Throwable error) {
        if (closeFired.get()) {
            return;
        }
        closeQuietly();
        if (error != null) {
            reportError(error);
        }
        fireClose(new CloseReason(CloseReason.CloseCodes.CLOSED_ABNORMALLY,
                "connection closed without close handshake"));
    }

    private void sendAutoPong(byte[] payload) {
        synchronized (sendLock) {
            if (socketClosed) {
                return;
            }
            try {
                writeFrame(WsFrame.OP_PONG, payload == null ? new byte[0] : payload, true);
            } catch (IOException e) {
                LOG.debug("Client auto-pong failed: {}", e.toString());
            }
        }
    }

    /** Closes the socket after a protocol error, notifying the endpoint. */
    private void fail(int code, String reason) {
        if (closeFired.get()) {
            return;
        }
        boolean send = false;
        synchronized (sendLock) {
            if (closeSent.compareAndSet(false, true)) {
                send = true;
                try {
                    writeFrame(WsFrame.OP_CLOSE, closePayload(code, reason), true);
                } catch (IOException ignored) {
                    // best effort
                }
            }
        }
        closeQuietly();
        fireClose(new CloseReason(closeCodeOf(code), reason == null ? "" : reason));
    }

    private void fireClose(CloseReason reason) {
        if (!closeFired.compareAndSet(false, true)) {
            return;
        }
        deliverClose(reason);
    }

    /** Delivers the single @OnClose event and then marks the session closed. */
    private void deliverClose(CloseReason reason) {
        idleGeneration.incrementAndGet();
        try {
            endpoint.onClose(reason);
        } catch (Throwable t) {
            // WSC-4.2.3: an exception thrown from @OnClose is delivered to @OnError.
            LOG.warn("WebSocket client @OnClose failed: {}", t.toString());
            reportError(t);
        }
        open = false;
        socketClosed = true;
        container.sessionClosed(this);
        try {
            codecs.destroy();
        } catch (Throwable t) {
            LOG.warn("WebSocket client codec destroy failed: {}", t.toString());
        }
        closeComplete.countDown();
    }

    // ------------------------------------------------------------------
    // Idle timeout (Session.setMaxIdleTimeout / getMaxIdleTimeout, WSC-4.4)
    // ------------------------------------------------------------------

    private void touchActivity() {
        lastActivityNanos = System.nanoTime();
    }

    /** (Re)arms the idle-timeout watchdog for the current maxIdleTimeout, cancelling stale checks. */
    private void armIdleTimeout() {
        long generation = idleGeneration.incrementAndGet();
        long timeout = maxIdleTimeout;
        if (timeout <= 0 || readerThread == null) {
            return;
        }
        try {
            container.scheduler().schedule(() -> checkIdleTimeout(generation), timeout, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            // container shutting down
        }
    }

    private void checkIdleTimeout(long generation) {
        if (generation != idleGeneration.get() || !isOpen()) {
            return;
        }
        long timeout = maxIdleTimeout;
        if (timeout <= 0) {
            return;
        }
        long idleMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastActivityNanos);
        if (idleMillis >= timeout) {
            closeDueToIdleTimeout();
            return;
        }
        try {
            container.scheduler().schedule(() -> checkIdleTimeout(generation),
                    Math.max(1L, timeout - idleMillis), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            // container shutting down
        }
    }

    /** Local container-initiated close after the idle timeout: no close handshake, code 1006. */
    private void closeDueToIdleTimeout() {
        if (!closeFired.compareAndSet(false, true)) {
            return;
        }
        closeQuietly();
        deliverClose(new CloseReason(CloseReason.CloseCodes.CLOSED_ABNORMALLY, "Session idle timeout"));
    }

    private void reportError(Throwable error) {
        try {
            endpoint.onError(error);
        } catch (Throwable t) {
            LOG.warn("WebSocket client @OnError failed: {}", t.toString());
        }
    }

    private void closeQuietly() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // best effort
        }
    }

    // ------------------------------------------------------------------
    // Session API
    // ------------------------------------------------------------------

    @Override
    public WsClientContainer getContainer() {
        return container;
    }

    @Override
    public Set<Session> getOpenSessions() {
        return container.openSessions();
    }

    @Override
    public String getId() {
        return id;
    }

    @Override
    public URI getRequestURI() {
        return requestUri;
    }

    @Override
    public Map<String, List<String>> getRequestParameterMap() {
        return requestParameterMap;
    }

    @Override
    public String getQueryString() {
        return queryString;
    }

    @Override
    public Map<String, String> getPathParameters() {
        return Collections.emptyMap();
    }

    @Override
    public Map<String, Object> getUserProperties() {
        return userProperties;
    }

    @Override
    public Principal getUserPrincipal() {
        return null;
    }

    @Override
    public String getProtocolVersion() {
        return "13";
    }

    @Override
    public String getNegotiatedSubprotocol() {
        return negotiatedSubprotocol == null ? "" : negotiatedSubprotocol;
    }

    @Override
    public List<Extension> getNegotiatedExtensions() {
        return negotiatedExtensions;
    }

    @Override
    public boolean isSecure() {
        return secure;
    }

    @Override
    public boolean isOpen() {
        return open && !socketClosed;
    }

    @Override
    public long getMaxIdleTimeout() {
        return maxIdleTimeout;
    }

    @Override
    public void setMaxIdleTimeout(long milliseconds) {
        this.maxIdleTimeout = milliseconds;
        armIdleTimeout();
    }

    @Override
    public void setMaxBinaryMessageBufferSize(int length) {
        this.maxBinaryMessageBufferSize = length;
    }

    @Override
    public int getMaxBinaryMessageBufferSize() {
        return maxBinaryMessageBufferSize;
    }

    @Override
    public void setMaxTextMessageBufferSize(int length) {
        this.maxTextMessageBufferSize = length;
    }

    @Override
    public int getMaxTextMessageBufferSize() {
        return maxTextMessageBufferSize;
    }

    @Override
    public void close() throws IOException {
        close(new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE, ""));
    }

    @Override
    public void close(CloseReason closeReason) throws IOException {
        CloseReason reason = closeReason == null
                ? new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE, "") : closeReason;
        int code = reason.getCloseCode().getCode();
        String phrase = reason.getReasonPhrase() == null ? "" : reason.getReasonPhrase();
        boolean initiated = false;
        synchronized (sendLock) {
            if (closeSent.get() || socketClosed) {
                if (!closeSent.get() || socketClosed) {
                    return;
                }
                // Another thread (or the reader replying to a peer close) is completing the
                // handshake; fall through and wait for @OnClose below.
            } else {
                closeSent.set(true);
                open = false;
                sentCloseReason = reason;
                writeFrame(WsFrame.OP_CLOSE, closePayload(code, phrase), true);
                initiated = true;
            }
        }
        if (initiated) {
            container.sessionClosed(this);
            try {
                container.scheduler().schedule(() -> {
                    if (!socketClosed) {
                        closeHandshakeFailed = true;
                        socketClosed = true;
                        closeQuietly();
                        fireClose(sentCloseReason == null ? reason : sentCloseReason);
                    }
                }, CLOSE_HANDSHAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {
                // container shutting down
            }
        }
        awaitCloseHandshake();
    }

    /**
     * Blocks until the close handshake completed and {@code @OnClose} has been delivered (WSC-2.1.5:
     * {@code Session.close()} does not return before the close handshake is complete or times out).
     * Never blocks when invoked from the reader thread itself (e.g. {@code session.close()} inside a
     * message callback), nor before the reader thread exists ({@code close()} from {@code @OnOpen}).
     */
    private void awaitCloseHandshake() {
        Thread reader = readerThread;
        if (reader == null || Thread.currentThread() == reader || closeComplete.getCount() == 0) {
            return;
        }
        try {
            closeComplete.await(CLOSE_HANDSHAKE_TIMEOUT_MS + 1000L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------
    // MessageHandler registration / dispatch
    // ------------------------------------------------------------------

    @Override
    public void addMessageHandler(MessageHandler handler) throws IllegalStateException {
        messageHandlers.add(handler);
    }

    @Override
    public <T> void addMessageHandler(Class<T> clazz, MessageHandler.Whole<T> handler) {
        messageHandlers.add(clazz, handler);
    }

    @Override
    public <T> void addMessageHandler(Class<T> clazz, MessageHandler.Partial<T> handler) {
        messageHandlers.add(clazz, handler);
    }

    @Override
    public Set<MessageHandler> getMessageHandlers() {
        return messageHandlers.handlers();
    }

    @Override
    public void removeMessageHandler(MessageHandler handler) {
        messageHandlers.remove(handler);
    }

    // ------------------------------------------------------------------
    // Sending (client frames are masked, RFC 6455 §5.3)
    // ------------------------------------------------------------------

    private void writeFrame(int opcode, byte[] payload, boolean fin) throws IOException {
        byte[] masked = WsFrameEncoder.encodeMasked(fin, false, opcode, payload, null);
        out.write(masked);
        out.flush();
        touchActivity();
    }

    private void ensureOpenForSend() throws IOException {
        if (!open || socketClosed) {
            throw new IOException("WebSocket session is closed");
        }
    }

    private void sendData(int opcode, byte[] payload, boolean last) throws IOException {
        synchronized (sendLock) {
            ensureOpenForSend();
            int frameOpcode = opcode;
            if (outgoingPartialOpcode != -1) {
                frameOpcode = WsFrame.OP_CONTINUATION;
                if (last) {
                    outgoingPartialOpcode = -1;
                }
            } else if (!last) {
                outgoingPartialOpcode = opcode;
            }
            writeFrame(frameOpcode, payload, last);
        }
    }

    private void sendTextNow(String text, boolean last) throws IOException {
        if (text == null) {
            throw new IllegalArgumentException("text must not be null");
        }
        sendData(WsFrame.OP_TEXT, text.getBytes(StandardCharsets.UTF_8), last);
    }

    private void sendBinaryNow(ByteBuffer data, boolean last) throws IOException {
        if (data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        sendData(WsFrame.OP_BINARY, bytes(data), last);
    }

    private void sendObjectNow(Object object) throws IOException, EncodeException {
        if (object == null) {
            throw new IllegalArgumentException("object must not be null");
        }
        if (object instanceof String text) {
            sendTextNow(text, true);
        } else if (object instanceof byte[] data) {
            sendData(WsFrame.OP_BINARY, data, true);
        } else if (object instanceof ByteBuffer buffer) {
            sendBinaryNow(buffer, true);
        } else if (codecs.canEncode(object.getClass())) {
            WsClientCodecSupport.Encoded encoded = codecs.encode(object);
            if (encoded.isText()) {
                sendTextNow(encoded.text(), true);
            } else {
                sendData(WsFrame.OP_BINARY, encoded.binary(), true);
            }
        } else if (WsPrimitiveCodecs.isSupported(object.getClass())) {
            // Built-in default encoders for primitive types and their wrappers (WSC-4.7-2).
            sendTextNow(WsPrimitiveCodecs.encode(object), true);
        } else {
            throw new EncodeException(object, "No Encoder for object type: " + object.getClass().getName());
        }
    }

    private void sendControl(int opcode, ByteBuffer data) throws IOException {
        if (data != null && data.remaining() > 125) {
            throw new IllegalArgumentException("control frame payload must not exceed 125 bytes");
        }
        byte[] payload = data == null ? new byte[0] : bytes(data);
        synchronized (sendLock) {
            if (socketClosed) {
                throw new IOException("WebSocket session is closed");
            }
            if (!open && opcode != WsFrame.OP_PONG) {
                throw new IOException("WebSocket session is closed");
            }
            writeFrame(opcode, payload, true);
        }
    }

    private static byte[] bytes(ByteBuffer buffer) {
        if (buffer == null) {
            return new byte[0];
        }
        ByteBuffer dup = buffer.duplicate();
        byte[] out = new byte[dup.remaining()];
        dup.get(out);
        return out;
    }

    @Override
    public RemoteEndpoint.Basic getBasicRemote() {
        RemoteEndpoint.Basic remote = basicRemote;
        if (remote == null) {
            synchronized (remoteLock) {
                if (basicRemote == null) {
                    basicRemote = new BasicRemote();
                }
                remote = basicRemote;
            }
        }
        return remote;
    }

    @Override
    public RemoteEndpoint.Async getAsyncRemote() {
        RemoteEndpoint.Async remote = asyncRemote;
        if (remote == null) {
            synchronized (remoteLock) {
                if (asyncRemote == null) {
                    asyncRemote = new AsyncRemote();
                }
                remote = asyncRemote;
            }
        }
        return remote;
    }

    private abstract class BaseRemote implements RemoteEndpoint {
        private volatile boolean batchingAllowed;

        @Override
        public void setBatchingAllowed(boolean allowed) throws IOException {
            this.batchingAllowed = allowed;
        }

        @Override
        public boolean getBatchingAllowed() {
            return batchingAllowed;
        }

        @Override
        public void flushBatch() throws IOException {
            // Frames are written immediately; nothing is buffered.
        }

        @Override
        public void sendPing(ByteBuffer applicationData) throws IOException, IllegalArgumentException {
            sendControl(WsFrame.OP_PING, applicationData);
        }

        @Override
        public void sendPong(ByteBuffer applicationData) throws IOException, IllegalArgumentException {
            sendControl(WsFrame.OP_PONG, applicationData);
        }
    }

    private final class BasicRemote extends BaseRemote implements RemoteEndpoint.Basic {

        @Override
        public void sendText(String text) throws IOException {
            sendTextNow(text, true);
        }

        @Override
        public void sendBinary(ByteBuffer data) throws IOException {
            sendBinaryNow(data, true);
        }

        @Override
        public void sendText(String partialMessage, boolean isLast) throws IOException {
            sendTextNow(partialMessage, isLast);
        }

        @Override
        public void sendBinary(ByteBuffer partialByte, boolean isLast) throws IOException {
            sendBinaryNow(partialByte, isLast);
        }

        @Override
        public OutputStream getSendStream() throws IOException {
            ensureOpenForSend();
            return new OutputStream() {
                private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                private boolean closed;

                @Override
                public void write(int b) throws IOException {
                    if (closed) {
                        throw new IOException("send stream is closed");
                    }
                    buffer.write(b);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    if (closed) {
                        throw new IOException("send stream is closed");
                    }
                    buffer.write(b, off, len);
                }

                @Override
                public void flush() {
                }

                @Override
                public void close() throws IOException {
                    if (!closed) {
                        closed = true;
                        sendData(WsFrame.OP_BINARY, buffer.toByteArray(), true);
                    }
                }
            };
        }

        @Override
        public Writer getSendWriter() throws IOException {
            ensureOpenForSend();
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            OutputStreamWriter writer = new OutputStreamWriter(buffer, StandardCharsets.UTF_8);
            return new Writer() {
                private boolean closed;

                @Override
                public void write(char[] cbuf, int off, int len) throws IOException {
                    if (closed) {
                        throw new IOException("send writer is closed");
                    }
                    writer.write(cbuf, off, len);
                }

                @Override
                public void write(String str, int off, int len) throws IOException {
                    if (closed) {
                        throw new IOException("send writer is closed");
                    }
                    writer.write(str, off, len);
                }

                @Override
                public void flush() throws IOException {
                    writer.flush();
                }

                @Override
                public void close() throws IOException {
                    if (!closed) {
                        closed = true;
                        writer.flush();
                        sendData(WsFrame.OP_TEXT,
                                buffer.toString(StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8), true);
                    }
                }
            };
        }

        @Override
        public void sendObject(Object object) throws IOException, EncodeException {
            sendObjectNow(object);
        }
    }

    private final class AsyncRemote extends BaseRemote implements RemoteEndpoint.Async {

        private Future<Void> submit(SendTask task, SendHandler handler) {
            CompletableFuture<Void> future = new CompletableFuture<>();
            try {
                container.asyncExecutor().execute(() -> {
                    try {
                        task.run();
                        future.complete(null);
                        if (handler != null) {
                            handler.onResult(new SendResult());
                        }
                    } catch (Throwable t) {
                        future.completeExceptionally(t);
                        if (handler != null) {
                            handler.onResult(new SendResult(t));
                        }
                    }
                });
            } catch (RejectedExecutionException e) {
                future.completeExceptionally(e);
                if (handler != null) {
                    handler.onResult(new SendResult(e));
                }
            }
            return future;
        }

        @Override
        public long getSendTimeout() {
            return asyncSendTimeout;
        }

        @Override
        public void setSendTimeout(long timeoutmillis) {
            asyncSendTimeout = timeoutmillis;
        }

        @Override
        public void sendText(String text, SendHandler handler) {
            if (text == null) {
                throw new IllegalArgumentException("text must not be null");
            }
            if (handler == null) {
                throw new IllegalArgumentException("handler must not be null");
            }
            submit(() -> sendTextNow(text, true), handler);
        }

        @Override
        public Future<Void> sendText(String text) {
            if (text == null) {
                throw new IllegalArgumentException("text must not be null");
            }
            return submit(() -> sendTextNow(text, true), null);
        }

        @Override
        public Future<Void> sendBinary(ByteBuffer data) {
            if (data == null) {
                throw new IllegalArgumentException("data must not be null");
            }
            return submit(() -> sendBinaryNow(data, true), null);
        }

        @Override
        public void sendBinary(ByteBuffer data, SendHandler handler) {
            if (data == null) {
                throw new IllegalArgumentException("data must not be null");
            }
            if (handler == null) {
                throw new IllegalArgumentException("handler must not be null");
            }
            submit(() -> sendBinaryNow(data, true), handler);
        }

        @Override
        public Future<Void> sendObject(Object object) {
            if (object == null) {
                throw new IllegalArgumentException("object must not be null");
            }
            return submit(() -> sendObjectNow(object), null);
        }

        @Override
        public void sendObject(Object object, SendHandler handler) {
            if (object == null) {
                throw new IllegalArgumentException("object must not be null");
            }
            if (handler == null) {
                throw new IllegalArgumentException("handler must not be null");
            }
            submit(() -> sendObjectNow(object), handler);
        }
    }

    @FunctionalInterface
    private interface SendTask {
        void run() throws Exception;
    }
}
