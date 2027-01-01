package com.openweb.owc.connector;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.openweb.owc.http.ByteArrayBodySource;
import com.openweb.owc.http.HttpRequestMessage;
import com.openweb.owc.http.RequestBodySource;
import com.openweb.owc.network.NioChannel;

/**
 * {@link ConnectorRequest} 默认实现（连接器内部视图）。
 */
final class ConnectorRequestImpl implements ConnectorRequest {

    private final HttpRequestMessage message;
    private final RequestBodySource body;
    /** 是否为流式请求体（2026-12-26）：true → body 为连接器边读边喂的增量源，message.body() 为空。 */
    private final boolean streamingBody;
    /** 请求 trailers 来源（HTTP/2 尾随 HEADERS；2026-12-26；null → 空 map / 就绪）。延迟求值：流式下 END_STREAM 才就绪。 */
    private final Supplier<Map<String, String>> trailerFields;
    private final BooleanSupplier trailerFieldsReady;
    private final String remoteAddr;
    private final int remotePort;
    private final String localAddr;
    private final int localPort;
    private final boolean secure;
    private final NioChannel channel;
    /** 所属连接（延迟升级入口；测试/独立构造时可为 null）。 */
    private final NioConnection connection;
    /** 连接器请求属性（懒分配；常见路径只写 1 个 owc.connection.id）。 */
    private Map<String, Object> attributes;
    /** HTTP/2 服务端推送回调（null = 当前连接/请求不支持 push；由 {@code Http2Handler} 注入）。 */
    private ConnectorRequest.PushHandler pushHandler;

    ConnectorRequestImpl(HttpRequestMessage message, NioChannel channel) {
        this(message, channel, null);
    }

    ConnectorRequestImpl(HttpRequestMessage message, NioChannel channel, NioConnection connection) {
        this(message, channel, connection, null);
    }

    /**
     * 流式请求体 + 请求 trailers 来源（延迟求值）版本（2026-12-26）：{@code streamingBody} 非 null 时
     * {@link #body()} 返回它（连接器边读边喂），{@link #isBodyStreaming()} 为 true；{@code trailerFields} /
     * {@code trailerFieldsReady} 为 null 时回退默认（空 map / 就绪）。
     */
    ConnectorRequestImpl(HttpRequestMessage message, NioChannel channel, NioConnection connection,
                         RequestBodySource streamingBody,
                         Supplier<Map<String, String>> trailerFields,
                         BooleanSupplier trailerFieldsReady) {
        this.message = message;
        this.trailerFields = trailerFields;
        this.trailerFieldsReady = trailerFieldsReady;
        this.streamingBody = streamingBody != null;
        this.body = streamingBody != null ? streamingBody : new ByteArrayBodySource(message.body());
        this.channel = channel;
        this.connection = connection;
        if (connection != null) {
            // 2026-12-26 性能优化（Tier 1）：连接级缓存（accept 后地址/端口不变）→ 不再每请求做两次系统调用 + getHostAddress 格式化
            this.remoteAddr = connection.remoteAddrText();
            this.remotePort = connection.remotePortValue();
            this.localAddr = connection.localAddrText();
            this.localPort = connection.localPortValue();
        } else {
            // 独立构造（测试 / 非 NioConnection 路径）：保持旧实现逐请求计算
            InetSocketAddress remote = toAddress(remoteAddress(channel));
            InetSocketAddress local = toAddress(localAddress(channel));
            this.remoteAddr = remote == null ? "unknown" : remote.getAddress().getHostAddress();
            this.remotePort = remote == null ? 0 : remote.getPort();
            this.localAddr = local == null ? "unknown" : local.getAddress().getHostAddress();
            this.localPort = local == null ? 0 : local.getPort();
        }
        this.secure = channel.isTls();
    }

    /**
     * 流式请求体版本（2026-12-26，OWC-DESIGN-012 §8）：{@code streamingBody} 非 null 时
     * {@link #body()} 返回它（连接器边读边喂），{@link #isBodyStreaming()} 为 true。
     */
    ConnectorRequestImpl(HttpRequestMessage message, NioChannel channel, NioConnection connection,
                         RequestBodySource streamingBody) {
        this(message, channel, connection, streamingBody, null, null);
    }

    private static java.net.SocketAddress remoteAddress(NioChannel channel) {
        try {
            return channel.socket().getRemoteAddress();
        } catch (java.io.IOException e) {
            return null;
        }
    }

    private static java.net.SocketAddress localAddress(NioChannel channel) {
        try {
            return channel.socket().getLocalAddress();
        } catch (java.io.IOException e) {
            return null;
        }
    }

    private static InetSocketAddress toAddress(java.net.SocketAddress address) {
        return address instanceof InetSocketAddress inet ? inet : null;
    }

    @Override
    public HttpRequestMessage message() {
        return message;
    }

    @Override
    public RequestBodySource body() {
        return body;
    }

    @Override
    public boolean isBodyStreaming() {
        return streamingBody;
    }

    @Override
    public Map<String, String> trailerFields() {
        Supplier<Map<String, String>> supplier = trailerFields;
        if (supplier == null) {
            return Map.of();
        }
        Map<String, String> fields = supplier.get();
        return fields == null ? Map.of() : fields;
    }

    @Override
    public boolean areTrailerFieldsReady() {
        BooleanSupplier ready = trailerFieldsReady;
        return ready == null || ready.getAsBoolean();
    }

    @Override
    public String remoteAddr() {
        return remoteAddr;
    }

    @Override
    public int remotePort() {
        return remotePort;
    }

    @Override
    public String localAddr() {
        return localAddr;
    }

    @Override
    public int localPort() {
        return localPort;
    }

    @Override
    public boolean secure() {
        return secure;
    }

    @Override
    public java.security.cert.X509Certificate[] peerCertificates() {
        return channel.peerCertificates();
    }

    @Override
    public String cipherSuite() {
        return channel.cipherSuite();
    }

    @Override
    public Integer keySize() {
        return channel.keySize();
    }

    /** Http2Handler 注入：把 {@code PushBuilder.push()} 绑定到当前 HTTP/2 流（父流 + 连接）。 */
    void pushHandler(ConnectorRequest.PushHandler handler) {
        this.pushHandler = handler;
    }

    @Override
    public ConnectorRequest.PushHandler pushHandler() {
        return pushHandler;
    }

    @Override
    public Object attribute(String name) {
        return attributes == null ? null : attributes.get(name);
    }

    @Override
    public void attribute(String name, Object value) {
        if (value == null) {
            if (attributes != null) {
                attributes.remove(name);
            }
        } else {
            if (attributes == null) {
                attributes = new HashMap<>(4);
            }
            attributes.put(name, value);
        }
    }

    // ------------------------------------------------------------------
    // 请求处理期间的延迟连接接管（RequestUpgrade）
    // ------------------------------------------------------------------

    @Override
    public UpgradeConnection upgrade(UpgradeHandlerFactory handlerFactory, ByteBuffer prelude) {
        NioConnection target = connection;
        return target == null ? null : target.deferredUpgrade(handlerFactory, prelude);
    }

    @Override
    public boolean isUpgraded() {
        NioConnection target = connection;
        return target != null && target.deferredUpgradeRequested();
    }

    /** 测试/诊断辅助。 */
    int attributeCount() {
        return attributes == null ? 0 : attributes.size();
    }
}
