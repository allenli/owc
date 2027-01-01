package com.openweb.owc.websocket;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.StringReader;
import java.io.Writer;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;

import jakarta.websocket.CloseReason;
import jakarta.websocket.EncodeException;
import jakarta.websocket.Extension;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.PongMessage;
import jakarta.websocket.RemoteEndpoint;
import jakarta.websocket.SendHandler;
import jakarta.websocket.SendResult;
import jakarta.websocket.Session;

/**
 * jakarta.websocket {@link Session} 实现（每连接一个）。
 *
 * <p>消息处理：{@link MessageHandler.Whole} 在整条消息到达（并解压/解码）后调用一次；
 * {@link MessageHandler.Partial} 对未压缩消息逐帧调用（{@code last} = 该帧 FIN 且为消息末帧；
 * 对压缩消息按整消息投递一次 {@code last=true}）。类型 T 为 String（文本）、byte[]/ByteBuffer（二进制）
 * 或自定义类型（整消息时用已注册的 Decoder.Text/Binary 解码；Partial 自定义类型不支持）。</p>
 */
public final class WsSession implements Session {

    private final WsConnection connection;
    private final WsServerContainer container;
    private final String id;
    private final URI requestUri;
    private final String queryString;
    private final Map<String, List<String>> requestParameterMap;
    private final Map<String, String> pathParameters;
    private final Map<String, Object> userProperties;
    private final boolean secure;
    private final String negotiatedSubprotocol;
    private final List<Extension> negotiatedExtensions;
    private WsMessageHandlers messageHandlers = new WsMessageHandlers(WsClientCodecSupport.empty(), t -> { });
    private final Object remoteLock = new Object();

    private volatile WsCodecs codecs = WsCodecs.empty();
    private volatile long maxIdleTimeout;
    private volatile int maxTextMessageBufferSize;
    private volatile int maxBinaryMessageBufferSize;
    private volatile long asyncSendTimeout;
    private volatile boolean open = true;
    private volatile RemoteEndpoint.Basic basicRemote;
    private volatile RemoteEndpoint.Async asyncRemote;

    WsSession(WsConnection connection, WsServerContainer container, String id, URI requestUri,
              String queryString, Map<String, List<String>> requestParameterMap,
              Map<String, String> pathParameters, String negotiatedSubprotocol, boolean secure,
              List<Extension> negotiatedExtensions,
              long maxIdleTimeout, int maxTextMessageBufferSize, int maxBinaryMessageBufferSize,
              Map<String, Object> userProperties) {
        this.connection = connection;
        this.container = container;
        this.id = id;
        this.requestUri = requestUri;
        this.queryString = queryString;
        this.requestParameterMap = requestParameterMap;
        this.pathParameters = pathParameters;
        this.negotiatedSubprotocol = negotiatedSubprotocol;
        this.secure = secure;
        this.negotiatedExtensions = negotiatedExtensions == null ? List.of() : List.copyOf(negotiatedExtensions);
        this.maxIdleTimeout = maxIdleTimeout;
        this.maxTextMessageBufferSize = maxTextMessageBufferSize;
        this.maxBinaryMessageBufferSize = maxBinaryMessageBufferSize;
        this.userProperties = userProperties == null ? new ConcurrentHashMap<>() : userProperties;
    }

    WsConnection connection() {
        return connection;
    }

    /** 由 WsConnection 在连接构造完成、进入 @OnOpen 之前调用。 */
    void attachCodecs(WsCodecs codecs) {
        this.codecs = codecs == null ? WsCodecs.empty() : codecs;
        this.messageHandlers = new WsMessageHandlers(WsClientCodecSupport.of(this.codecs),
                connection::reportError);
    }

    /** 由 WsConnection 在进入 @OnOpen 之前调用：登记到容器的打开会话集合（心跳扫描可见）。 */
    void markOpened() {
        container.sessionOpened(this);
    }

    void markClosed() {
        open = false;
        container.sessionClosed(this);
    }

    @Override
    public Set<Session> getOpenSessions() {
        return container.openSessions();
    }

    // ------------------------------------------------------------------
    // jakarta.websocket.Session
    // ------------------------------------------------------------------

    @Override
    public WsServerContainer getContainer() {
        return container;
    }

    @Override
    public String getProtocolVersion() {
        return WsUpgradeProtocol.VERSION;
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
        return open && !connection.isClosed();
    }

    @Override
    public long getMaxIdleTimeout() {
        return maxIdleTimeout;
    }

    @Override
    public void setMaxIdleTimeout(long milliseconds) {
        this.maxIdleTimeout = milliseconds;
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
    public String getId() {
        return id;
    }

    @Override
    public void close() throws IOException {
        close(new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE, ""));
    }

    @Override
    public void close(CloseReason closeReason) throws IOException {
        int code = closeReason == null ? 1000 : closeReason.getCloseCode().getCode();
        String reason = closeReason == null ? "" : closeReason.getReasonPhrase();
        connection.closeFromSession(code, reason);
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
        return pathParameters;
    }

    @Override
    public Map<String, Object> getUserProperties() {
        return userProperties;
    }

    @Override
    public Principal getUserPrincipal() {
        return null;
    }

    // ------------------------------------------------------------------
    // 消息处理器注册 / 分发（WsMessageHandlers 共享实现）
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

    // 由 WsConnection 在 Poller 线程调用；实际分发给共享 WsMessageHandlers。

    void dispatchText(String text) throws WsProtocolException {
        messageHandlers.dispatchText(text);
    }

    void dispatchBinary(byte[] data) throws WsProtocolException {
        messageHandlers.dispatchBinary(data);
    }

    void dispatchPong(byte[] payload) {
        messageHandlers.dispatchPong(payload);
    }

    void dispatchPartialText(String text, boolean last) throws WsProtocolException {
        messageHandlers.dispatchPartialText(text, last);
    }

    void dispatchPartialBinary(byte[] data, boolean last) throws WsProtocolException {
        messageHandlers.dispatchPartialBinary(data, last);
    }

    // ------------------------------------------------------------------
    // RemoteEndpoint 实现（Basic / Async）
    // ------------------------------------------------------------------

    private abstract class BaseRemote implements RemoteEndpoint {
        private volatile boolean batchingAllowed;

        @Override
        public void setBatchingAllowed(boolean allowed) {
            this.batchingAllowed = allowed;
        }

        @Override
        public boolean getBatchingAllowed() {
            return batchingAllowed;
        }

        @Override
        public void flushBatch() {
            // 无批处理：发送即刷出
        }

        @Override
        public void sendPing(ByteBuffer applicationData) throws IOException {
            connection.sendPing(controlPayload(applicationData));
        }

        @Override
        public void sendPong(ByteBuffer applicationData) throws IOException {
            connection.sendPong(controlPayload(applicationData));
        }
    }

    /** Control frame payload validation (RFC 6455 §5.5 / RemoteEndpoint javadoc): not null, <= 125 bytes. */
    private static byte[] controlPayload(ByteBuffer applicationData) {
        if (applicationData == null) {
            throw new IllegalArgumentException("control frame data must not be null");
        }
        if (applicationData.remaining() > 125) {
            throw new IllegalArgumentException("control frame payload must not exceed 125 bytes");
        }
        return bytes(applicationData);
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

    /**
     * sendObject 的核心：String / byte[] / ByteBuffer 直发；其它类型优先使用端点声明的
     * {@link jakarta.websocket.Encoder}（应用 Encoder 覆盖容器默认编码器，WSC-4.7-2），
     * 无匹配 Encoder 时才回退到容器内建的 primitive 默认编码器。
     *
     * @throws IllegalArgumentException data 为 null
     * @throws EncodeException 无匹配 Encoder，或应用 Encoder 编码失败/返回 null
     * @throws IOException 发送失败
     */
    private void sendObjectNow(Object object) throws IOException, EncodeException {
        if (object == null) {
            throw new IllegalArgumentException("object must not be null");
        }
        if (object instanceof String text) {
            connection.sendText(text);
        } else if (object instanceof byte[] data) {
            connection.sendBinary(data);
        } else if (object instanceof ByteBuffer buffer) {
            connection.sendBinary(bytes(buffer));
        } else if (codecs.canEncode(object.getClass())) {
            WsCodecs.Encoded encoded;
            try {
                encoded = codecs.encode(object);
            } catch (IOException e) {
                if (e.getCause() instanceof EncodeException encodeException) {
                    throw encodeException;
                }
                throw new EncodeException(object, e.getMessage() == null ? "Encoding failed" : e.getMessage(), e);
            }
            if (encoded.isText()) {
                connection.sendText(encoded.text());
            } else {
                connection.sendBinary(encoded.binary());
            }
        } else if (WsPrimitiveCodecs.isSupported(object.getClass())) {
            // Built-in default encoders for primitive types and their wrappers (WSC-4.7-2).
            connection.sendText(WsPrimitiveCodecs.encode(object));
        } else {
            throw new EncodeException(object, "No Encoder for object type: " + object.getClass().getName());
        }
    }

    private final class BasicRemote extends BaseRemote implements RemoteEndpoint.Basic {

        @Override
        public void sendText(String text) throws IOException {
            if (text == null) {
                throw new IllegalArgumentException("text must not be null");
            }
            connection.sendText(text);
        }

        @Override
        public void sendBinary(ByteBuffer data) throws IOException {
            if (data == null) {
                throw new IllegalArgumentException("data must not be null");
            }
            connection.sendBinary(bytes(data));
        }

        @Override
        public void sendText(String partialMessage, boolean isLast) throws IOException {
            if (partialMessage == null) {
                throw new IllegalArgumentException("partialMessage must not be null");
            }
            connection.sendText(partialMessage, isLast);
        }

        @Override
        public void sendBinary(ByteBuffer partialByte, boolean isLast) throws IOException {
            if (partialByte == null) {
                throw new IllegalArgumentException("partialByte must not be null");
            }
            connection.sendBinary(bytes(partialByte), isLast);
        }

        @Override
        public OutputStream getSendStream() {
            return new ByteArrayOutputStream() {
                @Override
                public void close() throws IOException {
                    try {
                        connection.sendBinary(toByteArray());
                    } catch (IOException e) {
                        throw e;
                    }
                }

                @Override
                public void flush() {
                }
            };
        }

        @Override
        public Writer getSendWriter() {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            return new OutputStreamWriter(buffer, StandardCharsets.UTF_8) {
                @Override
                public void close() throws IOException {
                    super.flush();
                    connection.sendText(buffer.toString(StandardCharsets.UTF_8));
                }
            };
        }

        @Override
        public void sendObject(Object object) throws IOException, EncodeException {
            sendObjectNow(object);
        }
    }

    private final class AsyncRemote extends BaseRemote implements RemoteEndpoint.Async {

        private Future<Void> run(java.util.concurrent.Callable<Void> task, SendHandler handler) {
            try {
                task.call();
                if (handler != null) {
                    handler.onResult(new SendResult());
                }
                return CompletableFuture.completedFuture(null);
            } catch (Throwable t) {
                if (handler != null) {
                    handler.onResult(new SendResult(t));
                }
                CompletableFuture<Void> failed = new CompletableFuture<>();
                failed.completeExceptionally(t);
                return failed;
            }
        }

        private void requireHandler(SendHandler handler) {
            if (handler == null) {
                throw new IllegalArgumentException("SendHandler must not be null");
            }
        }

        @Override
        public void sendText(String text, SendHandler handler) {
            if (text == null) {
                throw new IllegalArgumentException("text must not be null");
            }
            requireHandler(handler);
            run(() -> {
                connection.sendText(text);
                return null;
            }, handler);
        }

        @Override
        public Future<Void> sendText(String text) {
            if (text == null) {
                throw new IllegalArgumentException("text must not be null");
            }
            return run(() -> {
                connection.sendText(text);
                return null;
            }, null);
        }

        @Override
        public Future<Void> sendBinary(ByteBuffer data) {
            if (data == null) {
                throw new IllegalArgumentException("data must not be null");
            }
            return run(() -> {
                connection.sendBinary(bytes(data));
                return null;
            }, null);
        }

        @Override
        public void sendBinary(ByteBuffer data, SendHandler handler) {
            if (data == null) {
                throw new IllegalArgumentException("data must not be null");
            }
            requireHandler(handler);
            run(() -> {
                connection.sendBinary(bytes(data));
                return null;
            }, handler);
        }

        @Override
        public Future<Void> sendObject(Object object) {
            if (object == null) {
                throw new IllegalArgumentException("object must not be null");
            }
            return run(() -> {
                sendObjectNow(object);
                return null;
            }, null);
        }

        @Override
        public void sendObject(Object object, SendHandler handler) {
            if (object == null) {
                throw new IllegalArgumentException("object must not be null");
            }
            requireHandler(handler);
            run(() -> {
                sendObjectNow(object);
                return null;
            }, handler);
        }

        @Override
        public long getSendTimeout() {
            return asyncSendTimeout;
        }

        @Override
        public void setSendTimeout(long timeoutmillis) {
            asyncSendTimeout = timeoutmillis;
        }
    }

    /** 便捷：查询参数名列表。 */
    List<String> parameterNames() {
        return new ArrayList<>(requestParameterMap.keySet());
    }
}
