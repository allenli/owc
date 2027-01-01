package com.openweb.owc.connector;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SelectionKey;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.http.Http11RequestParser;
import com.openweb.owc.http.Http11ResponseWriter;
import com.openweb.owc.http.HttpMethod;
import com.openweb.owc.http.HttpParserConfig;
import com.openweb.owc.http.HttpProtocolException;
import com.openweb.owc.http.HttpRequestMessage;
import com.openweb.owc.http.HttpResponseMessage;
import com.openweb.owc.http.HttpStatus;
import com.openweb.owc.http.HttpTrailers;
import com.openweb.owc.http.HttpVersion;
import com.openweb.owc.monitor.MetricNames;
import com.openweb.owc.monitor.MetricsRegistry;
import com.openweb.owc.network.NioChannel;
import com.openweb.owc.network.Poller;

/**
 * NIO 连接：连接状态机 + 增量解析 + 请求派发 + 响应写回（keep-alive / 超时）。
 *
 * <p>线程模型（与 docs/architecture/technical-architecture.md §5 一致）：
 * Poller 线程只做 socket 读/写与就绪事件（onReadable/onWritable/onResponseReady 写回/finishResponse）；
 * Worker 线程执行 HTTP 增量解析、业务适配器调用与<b>普通 HTTP/1.1 响应序列化</b>（2026-12-26 T2-1：prepareResponseBytes；
 * fileBody/sendfile、池拒绝/drain 503、协议错误响应与回退仍在 Poller 旧路径）（parseAndDispatchOnWorker/dispatchRequestOnWorker）；
 * 跨线程的缓冲/状态变更（compact、interestOps）全部经 {@link Poller} 事件队列回到 Poller 线程串行执行；
 * 超时清扫在 Scheduler 线程调用 {@link #checkTimeout(long)}/{@link #close(Throwable)}（线程安全）。</p>
 */
final class NioConnection implements Connection {

    private static final Logger LOG = LoggerFactory.getLogger(NioConnection.class);
    private static final int READ_BUFFER_SIZE = 16 * 1024;
    /** R6 S-05：TLS HTTP/1.1 文件体分块流式写出的单块大小（堆占用上界；非文件大小）。 */
    private static final int FILE_STREAM_CHUNK_SIZE = 64 * 1024;
    private static final byte[] CONTINUE_BYTES = "HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);
    /** R6 S-06：升级后出站队列上限（系统属性；默认 4 MiB；<= 0 = 不限）。超限 → 丢弃并关闭连接。 */
    static final String UPGRADE_MAX_OUTBOUND_PROPERTY = "owc.upgrade.maxOutboundBytes";
    static final long DEFAULT_UPGRADE_MAX_OUTBOUND_BYTES = 4L * 1024 * 1024;
    /**
     * R8-CONN-01：h2 帧专属出站积压安全上限（系统属性；默认 64 MiB；<= 0 = 不限）。
     * 与 h1 Upgrade 的 {@link #UPGRADE_MAX_OUTBOUND_PROPERTY}（4 MiB）解耦：h2 已由流控窗口 +
     * {@code owc.http2.writeQueueLimitBytes}/{@code maxResponseBodyBytes} 约束；这里只是防极端窗口
     * （如 2 GiB）下的堆兜底，默认值不误杀正常大窗口（8–16 MiB）文件/流式响应。
     */
    static final String H2_MAX_OUTBOUND_PROPERTY = "owc.http2.maxOutboundQueueBytes";
    static final long DEFAULT_H2_MAX_OUTBOUND_BYTES = 64L * 1024 * 1024;

    private final long id;
    private final NioChannel channel;
    private final NioEndpoint endpoint;
    private final ConnectorConfig config;
    private final HttpParserConfig parserConfig;
    private final Http11Processor processor;
    private final AtomicBoolean disposed = new AtomicBoolean(false);

    // 连接级只读信息缓存（2026-12-26 性能优化，Tier 1）：accept 后远端/本地地址、端口、id 文本不再变化。
    // 目的：避免每个请求都做 getRemoteAddress()/getLocalAddress() 系统调用 + InetAddress.getHostAddress() 格式化。
    private final String cachedRemoteAddr;
    private final int cachedRemotePort;
    private final String cachedLocalAddr;
    private final int cachedLocalPort;
    private final String cachedIdText;

    private volatile ByteBuffer readBuffer;
    private volatile ConnectionState state;
    private volatile long lastActivityMs;
    private volatile int requestCount;
    private volatile boolean keepAlive = true;

    private ByteBuffer pendingOutput;
    private ByteBuffer interimOutput;
    private boolean responseKeepAlive;
    /** R6 F-04：本次响应是否已开始写出（true → 序列化失败时不能再安全插入 500，只能关闭连接）。Poller 线程读写。 */
    private boolean responseStarted;
    /** R6 F-04：响应已就绪、等待 Poller 写回的时间戳（0 = 未就绪）；用于 PROCESSING 写回兜底超时。 */
    private volatile long responseReadyAtMs;

    // sendfile（2026-12-25；OWC-DESIGN-011 §5）：响应头写完后，用 FileChannel.transferTo 零拷贝写文件区间
    private FileChannel sendfileChannel;
    private long sendfilePosition;
    private long sendfileRemaining;
    /** R6 S-05：TLS 文件体流式写出的复用块缓冲（固定 64 KiB；仅 Poller 线程使用；cleanupSendfile 置 null）。 */
    private ByteBuffer fileStreamChunk;

    // 协议升级（WebSocket 等）
    private volatile UpgradeHandler upgradeHandler;
    /** 仅在 startUpgraded（onUpgrade 完成）后置 true：防止 Poller 在 @OnOpen 之前把数据交给协议。 */
    private volatile boolean upgradeReady;
    private final ConcurrentLinkedQueue<byte[]> upgradedQueue = new ConcurrentLinkedQueue<>();
    private ByteBuffer upgradedCurrent;
    /** R6 S-06：升级后待写字节总量（队列 + upgradedCurrent 剩余）；upgradeQueueLock 保护。 */
    private final Object upgradeQueueLock = new Object();
    private long upgradedQueuedBytes;
    private final long upgradeMaxOutboundBytes;
    private final long h2MaxOutboundBytes;
    /** HTTP/2 连接错误后：待升级队列冲刷完再关闭。 */
    private volatile boolean closeAfterFlush;
    /** 适配器处理期间已发起延迟升级（Servlet upgrade / WebSocket 程序化升级）；置 true 后不再写正常 HTTP 响应。 */
    private volatile boolean deferredUpgradeRequested;
    /** 延迟升级判定与设置（Worker 线程单次调用；锁防并发重复接管）。 */
    private final Object deferredUpgradeLock = new Object();

    // 优雅关闭 drain（2026-12-26）：单连接上当前请求的 in-flight 令牌（HTTP/1.1 连接一次仅处理一个请求）
    private final Object trackingLock = new Object();
    private boolean trackingCounted;
    private boolean trackingClosed;

    // ------------------------------------------------------------------
    // 流式请求体（2026-12-26，OWC-DESIGN-012 §8）：HTTP/1.1 固定 Content-Length 的 multipart 上传
    // ------------------------------------------------------------------
    /** 当前流式请求体（null = 非流式 / 已收尾）；Poller 线程喂入，Servlet 工作线程经 ConnectorRequest.body() 消费。 */
    private volatile StreamingRequestBody streamingBody;
    /** 流式 body 的全部 Content-Length 字节是否已交给 {@link #streamingBody}（消费者随后得到 EOF）。 */
    private volatile boolean streamingDone;
    /** 流式请求是否已中止（适配器提前返回 / 读取失败 / 连接关闭）。 */
    private volatile boolean streamingAborted;
    /** 流式 body 尚未从 socket 读取的字节数（Poller 线程维护）。 */
    private volatile long streamingRemaining;
    /**
     * chunked 流式请求体的增量帧解码器（非 null = 当前流式请求为 Transfer-Encoding: chunked；
     * 2026-12-26，OWC-DESIGN-012 §8.12；Poller 线程独占，Worker 创建后经 volatile 发布）。
     */
    private volatile Http11RequestParser.ChunkedStreamDecoder streamingChunkDecoder;
    /**
     * chunked 流式解码的协议错误（400 畸形 / 413 超限；Poller 设置、Worker 收尾读取）：
     * 非 null → 丢弃适配器可能生成的响应，由 Poller 既有错误路径回写 400/413 并关闭连接。
     */
    private volatile HttpProtocolException streamingProtocolError;
    /** 流式 body 专用读缓冲（Poller 线程独占；不与 readBuffer 混用，保留管线化残留字节）。 */
    private ByteBuffer streamingReadBuffer;
    /**
     * chunked 流式请求的 trailer 字段（2026-12-26 第四轮）：终止 chunk + trailers 全部解析后由 Poller 写入；
     * Worker 经 {@code ConnectorRequest.trailerFields()} 读取（就绪 = {@link #streamingDone}）。
     */
    private volatile Map<String, String> streamingTrailers = Map.of();

    // ------------------------------------------------------------------
    // HTTP/1.1 应用层流式响应（R4，2026-12-27；OWC Servlet 6.0 flushBuffer / 缓冲写满增量发送）
    // ------------------------------------------------------------------
    /** 是否已进入 h1 流式响应（sink.start 置 true；Poller 写完收尾/关闭后置 false）。 */
    private volatile boolean h1Streaming;
    /** 流式响应写入队列（Worker 线程入队；Poller 线程消费）；元素为已序列化的字节块（chunked framing 已编码）。 */
    private final Object h1StreamLock = new Object();
    private final ArrayDeque<byte[]> h1StreamQueue = new ArrayDeque<>();
    /** Poller 线程独占：当前正在写的块。 */
    private ByteBuffer h1StreamCurrent;
    /** 流式响应终止块（0 chunk + trailers / 定长校验）已入队。 */
    private volatile boolean h1StreamEndQueued;
    /** Worker 侧请求收尾已完成（bodyConsumed 已知）；Poller 必须等它才结束响应，避免与请求体状态清理竞争。 */
    private volatile boolean h1StreamDispatchDone;
    private volatile boolean h1StreamKeepAlive;
    private volatile boolean h1StreamChunked;
    private volatile long h1StreamDeclaredLength;
    private volatile long h1StreamBodyBytes;
    private volatile Map<String, String> h1StreamTrailers = Map.of();
    private volatile Throwable h1StreamFailure;

    NioConnection(long id, NioChannel channel, NioEndpoint endpoint, ConnectorConfig config) {
        this.id = id;
        this.channel = channel;
        this.endpoint = endpoint;
        this.config = config;
        this.parserConfig = new HttpParserConfig(
                config.maxRequestLineSize(), config.maxHeaderSize(),
                config.maxHeaderCount(), config.maxRequestBodySize());
        this.processor = new Http11Processor(parserConfig);
        this.upgradeMaxOutboundBytes = longProperty(UPGRADE_MAX_OUTBOUND_PROPERTY,
                DEFAULT_UPGRADE_MAX_OUTBOUND_BYTES);
        this.h2MaxOutboundBytes = longProperty(H2_MAX_OUTBOUND_PROPERTY, DEFAULT_H2_MAX_OUTBOUND_BYTES);
        // 流式请求体策略：请求头完成后由适配器决定是否只解析头、body 边读边喂（2026-12-26）
        this.processor.setBodyStreamPolicy(this::wantsStreamingBody);
        ByteBuffer buffer = endpoint.transport().bufferPool().acquire(READ_BUFFER_SIZE, true);
        buffer.clear();
        this.readBuffer = buffer;
        this.state = ConnectionState.READING;
        this.lastActivityMs = System.currentTimeMillis();
        this.cachedIdText = Long.toString(id);
        String remoteAddr = "unknown";
        int remotePort = 0;
        String localAddr = "unknown";
        int localPort = 0;
        try {
            java.net.SocketAddress raddr = channel.socket().getRemoteAddress();
            if (raddr instanceof java.net.InetSocketAddress inet && inet.getAddress() != null) {
                remoteAddr = inet.getAddress().getHostAddress();
                remotePort = inet.getPort();
            }
        } catch (java.io.IOException | RuntimeException ignored) {
            // 取不到 → 与旧 ConnectorRequestImpl 相同回落 "unknown"/0
        }
        try {
            java.net.SocketAddress laddr = channel.socket().getLocalAddress();
            if (laddr instanceof java.net.InetSocketAddress inet && inet.getAddress() != null) {
                localAddr = inet.getAddress().getHostAddress();
                localPort = inet.getPort();
            }
        } catch (java.io.IOException | RuntimeException ignored) {
            // 同上
        }
        this.cachedRemoteAddr = remoteAddr;
        this.cachedRemotePort = remotePort;
        this.cachedLocalAddr = localAddr;
        this.cachedLocalPort = localPort;
    }

    /** 连接级远端地址文本（2026-12-26 缓存；与旧 ConnectorRequestImpl 每请求计算值一致）。 */
    String remoteAddrText() {
        return cachedRemoteAddr;
    }

    int remotePortValue() {
        return cachedRemotePort;
    }

    String localAddrText() {
        return cachedLocalAddr;
    }

    int localPortValue() {
        return cachedLocalPort;
    }

    // ------------------------------------------------------------------
    // Connection 视图
    // ------------------------------------------------------------------

    @Override
    public long id() {
        return id;
    }

    @Override
    public NioChannel channel() {
        return channel;
    }

    @Override
    public ConnectionState state() {
        return state;
    }

    @Override
    public long lastActivityMs() {
        return lastActivityMs;
    }

    @Override
    public int requestCount() {
        return requestCount;
    }

    @Override
    public boolean isKeepAlive() {
        return keepAlive;
    }

    // ------------------------------------------------------------------
    // 读事件
    // ------------------------------------------------------------------

    void onReadable() {
        if (state == ConnectionState.UPGRADED) {
            if (upgradeReady) {
                onReadableUpgraded();
            }
            return;
        }
        // 流式请求体（2026-12-26）：请求头已派发，body 字节由 Poller 直接读入有界队列（不经过读缓冲/解析器）
        if (state == ConnectionState.PROCESSING && streamingBody != null) {
            onStreamingReadable();
            return;
        }
        if (state == ConnectionState.KEEP_ALIVE) {
            state = ConnectionState.READING;
        }
        if (state != ConnectionState.READING) {
            return;
        }
        ByteBuffer buffer = readBuffer;
        if (buffer == null) {
            return;
        }
        try {
            int n = channel.read(buffer);
            if (n < 0) {
                close(null);
                return;
            }
            if (n == 0) {
                return;
            }
            lastActivityMs = System.currentTimeMillis();
            add(MetricNames.HTTP_BYTES_RECEIVED, n);
            buffer.flip();
            if (maybeStartHttp2(buffer)) {
                return;
            }
            dispatchParse();
        } catch (IOException e) {
            close(e);
        } catch (Throwable t) {
            LOG.warn("connection {}: unexpected read error: {}", id, t.toString());
            close(t);
        }
    }

    // ------------------------------------------------------------------
    // HTTP/2 入口（OWC-DESIGN-013）：TLS ALPN "h2" / h2c prior knowledge
    // ------------------------------------------------------------------

    /**
     * 在 HTTP/1.1 解析前判定是否切换到 HTTP/2（Poller 线程；buffer 为读模式）。
     * <ul>
     *   <li>TLS 且 ALPN 协商为 {@code h2} → 进入 HTTP/2（客户端随后发送连接前言）；</li>
     *   <li>明文且字节串以 {@code PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n} 开头 → h2c prior knowledge；
     *       前缀不足 24 字节则继续等待（compact 后保持 READ）。</li>
     * </ul>
     */
    private boolean maybeStartHttp2(ByteBuffer buffer) {
        if (channel.isTls()) {
            if ("h2".equals(channel.applicationProtocol())) {
                Http2Handler handler = new Http2Handler(this, endpoint, false, null);
                this.upgradeHandler = handler;
                this.state = ConnectionState.UPGRADED;
                startUpgraded(handler);
                return true;
            }
            return false;
        }
        int n = buffer.remaining();
        if (n == 0) {
            return false;
        }
        int cmp = Math.min(n, Http2Handler.PREFACE.length);
        for (int i = 0; i < cmp; i++) {
            if (buffer.get(buffer.position() + i) != Http2Handler.PREFACE[i]) {
                return false;
            }
        }
        if (n < Http2Handler.PREFACE.length) {
            // 已匹配前言前缀但不足 24 字节：等待更多数据（保持 READING）
            buffer.compact();
            return true;
        }
        Http2Handler handler = new Http2Handler(this, endpoint, false, null);
        this.upgradeHandler = handler;
        this.state = ConnectionState.UPGRADED;
        startUpgraded(handler);
        return true;
    }

    /**
     * h2c Upgrade 候选（RFC 7540 §3.2）：HTTP/1.1 + {@code Upgrade} 含 h2c token + {@code Connection} 含 upgrade token
     * （按全部头值判断，2026-12-26 R8 R6-HTTP-13）；是否真正升级另需恰好一个合法 {@code HTTP2-Settings}。
     */
    private boolean isH2cUpgradeCandidate(HttpRequestMessage message) {
        if (message.version() != HttpVersion.HTTP_1_1) {
            return false;
        }
        if (!headerContainsToken(message.headers().values("upgrade"), "h2c")) {
            return false;
        }
        return headerContainsToken(message.headers().values("connection"), "upgrade");
    }

    /** h2c Upgrade 校验失败（R8 R6-HTTP-13）：回 400 并关闭连接（尚未切换协议 → 绝不发 101）；在 Poller 线程执行。 */
    private void rejectH2cUpgrade(String reason) {
        HttpProtocolException error = new HttpProtocolException(HttpStatus.BAD_REQUEST, reason);
        channel.poller().addEvent(() -> sendErrorAndClose(error));
    }

    // ------------------------------------------------------------------
    // 解析 + 请求派发（Worker 线程）
    // ------------------------------------------------------------------

    /**
     * 投递「解析 + 业务执行」到 Worker 池（Poller 线程调用）。
     *
     * <p>Poller 只负责 socket 读；解析在 Worker 线程执行（设计：Worker = 解析与业务执行）。
     * 解析期间 state=PROCESSING 且 interestOps=0（停止读事件），避免重复读取同一缓冲。</p>
     */
    private void dispatchParse() {
        state = ConnectionState.PROCESSING;
        channel.poller().interestOps(channel, 0);
        try {
            endpoint.workerPool().execute(this::parseAndDispatchOnWorker);
        } catch (RejectedExecutionException e) {
            // Worker 池满载：明确 503，不复用连接（在 Poller 线程写回并关闭）
            count(MetricNames.HTTP_REJECTED);
            LOG.debug("connection {}: worker pool rejected (active={}, queued={}, pool={}, state={})",
                    id, endpoint.workerPool().getActiveCount(), endpoint.workerPool().getQueue().size(),
                    endpoint.workerPool().getPoolSize(), state);
            ConnectorResponseImpl response = new ConnectorResponseImpl();
            fillErrorResponse(response, HttpStatus.SERVICE_UNAVAILABLE);
            responseReadyAtMs = System.currentTimeMillis();
            onResponseReady(response, false);
        }
    }

    /**
     * Worker 线程：增量解析读缓冲；COMPLETE → 直接在同一 Worker 任务内执行适配器业务；
     * 数据不足 → 回 Poller 线程 compact 缓冲并恢复读事件。
     */
    private void parseAndDispatchOnWorker() {
        ByteBuffer buffer = readBuffer;
        if (buffer == null) {
            return;
        }
        try {
            while (true) {
                if (!buffer.hasRemaining()) {
                    postNeedMore();
                    return;
                }
                Http11RequestParser.ParseResult result = processor.parse(buffer);
                if (result == Http11RequestParser.ParseResult.COMPLETE) {
                    dispatchRequestOnWorker();
                    return;
                }
                if (result == Http11RequestParser.ParseResult.BODY_STREAMING) {
                    // 流式请求体（2026-12-26）：请求头已完成，body 不缓冲；创建增量请求体并派发适配器
                    StreamingRequestBody streaming = new StreamingRequestBody();
                    dispatchRequestOnWorker(streaming);
                    return;
                }
                if (processor.consumeExpectContinue()) {
                    channel.poller().addEvent(this::sendContinue);
                }
                // NEED_MORE_DATA：compact + 注册读事件交回 Poller 线程串行执行
                postNeedMore();
                return;
            }
        } catch (HttpProtocolException e) {
            channel.poller().addEvent(() -> sendErrorAndClose(e));
        } catch (Throwable t) {
            LOG.warn("connection {}: parse task failed: {}", id, t.toString());
            channel.poller().addEvent(() -> close(t));
        }
    }

    private void postNeedMore() {
        channel.poller().addEvent(this::onParseNeedMore);
    }

    /**
     * R9 F-08：解析需要更多数据时的 interestOps。100-continue interim（或 TLS 待写密文）未清空时必须保留
     * OP_WRITE 续写——旧实现无条件只设 OP_READ，会覆盖 sendContinue() 刚注册的 OP_WRITE，导致部分写出的
     * 100 Continue 永不续传（客户端等 100 才发 body，连接停摆至超时）。pending 清空后只等 OP_READ。
     */
    static int parseNeedMoreInterestOps(boolean pendingOutput) {
        return pendingOutput
                ? (SelectionKey.OP_READ | SelectionKey.OP_WRITE)
                : SelectionKey.OP_READ;
    }

    /**
     * R9 F-08：100-continue interim 已写完、TLS 待写密文也已清空后按连接状态恢复 interestOps
     * （READING → OP_READ；WRITING → OP_WRITE；其余 → 0）。仍有待写密文时由调用方保留 OP_WRITE（不调用本方法）。
     */
    static int interimCompletedInterestOps(ConnectionState state) {
        if (state == ConnectionState.READING) {
            return SelectionKey.OP_READ;
        }
        if (state == ConnectionState.WRITING) {
            return SelectionKey.OP_WRITE;
        }
        return 0;
    }

    /** Poller 线程：解析需要更多数据 → compact 读缓冲、恢复读事件（状态与缓冲仅 Poller 线程修改）。 */
    private void onParseNeedMore() {
        ConnectionState current = state;
        if (current == ConnectionState.CLOSED || current == ConnectionState.CLOSING) {
            return;
        }
        ByteBuffer buffer = readBuffer;
        if (buffer == null) {
            return;
        }
        buffer.compact();
        state = ConnectionState.READING;
        // R9 F-08：有 interim（100 Continue）或 TLS 待写密文时保留 OP_WRITE，不能被无条件 OP_READ 覆盖。
        channel.poller().interestOps(channel,
                parseNeedMoreInterestOps(interimOutput != null || channel.hasPendingWrites()));
    }

    /** Worker 线程：请求已解析完成 → 计算 keep-alive 并执行适配器（Servlet 容器）业务（非流式）。 */
    private void dispatchRequestOnWorker() {
        dispatchRequestOnWorker(null);
    }

    /**
     * Worker 线程：执行适配器业务。
     *
     * @param streaming 非 null = 流式请求体（HTTP/1.1 固定 Content-Length 的 multipart；2026-12-26）：
     *                  适配器运行期间由 Poller 线程把 body 字节边读边喂入；适配器返回后若 body 未被消费完，
     *                  中止流式 body 并在响应后关闭连接（keep-alive 不复用）。
     */
    private void dispatchRequestOnWorker(StreamingRequestBody streaming) {
        state = ConnectionState.PROCESSING;
        requestCount++;
        channel.poller().interestOps(channel, 0);

        HttpRequestMessage message = processor.message();
        boolean keepAliveWanted = computeKeepAlive(message, requestCount);
        this.keepAlive = keepAliveWanted;
        // 2026-12-26 第四轮：HTTP/1.1 请求 trailers（chunked；缓冲请求解析时已就绪；流式请求终止后就绪）
        ConnectorRequestImpl request = streaming == null
                ? new ConnectorRequestImpl(message, channel, this, null,
                        message::trailerFields, () -> true)
                : new ConnectorRequestImpl(message, channel, this, streaming,
                        () -> streamingTrailers, () -> streamingDone);
        request.attribute("owc.connection.id", cachedIdText);

        // 优雅关闭 drain：登记 in-flight（覆盖业务处理 + async 等待 + 响应写回）；连接已关闭则丢弃
        if (!beginTracking()) {
            return;
        }
        // 已进入 draining：已有连接上的新请求不再进入业务处理 → 503 + Connection: close
        if (endpoint.isDraining()) {
            rejectDuringDrain();
            return;
        }

        // HTTP/2 cleartext upgrade（RFC 7540 §3.2）：101 + HTTP/2 帧；原请求即 stream 1
        if (isH2cUpgradeCandidate(message)) {
            // 2026-12-26 R8 R6-HTTP-13（RFC 7540 §3.2.1）：多个 HTTP2-Settings → MUST NOT upgrade（400，不发 101）；
            // 恰好一个 → 必须在发 101 之前完成 base64url 解码 + SETTINGS 校验（非法 → 400，不切协议）。
            List<String> h2Settings = message.headers().values("http2-settings");
            if (h2Settings.size() > 1) {
                rejectH2cUpgrade("Multiple HTTP2-Settings headers are not allowed for h2c upgrade");
                return;
            }
            if (h2Settings.size() == 1) {
                Http2Handler handler = new Http2Handler(this, endpoint, true, message);
                String settingsError = handler.validateUpgradeSettingsBefore101();
                if (settingsError != null) {
                    rejectH2cUpgrade("Invalid HTTP2-Settings header: " + settingsError);
                    return;
                }
                this.upgradeHandler = handler;
                this.state = ConnectionState.UPGRADED;
                endTracking(); // 升级接管：长连接不再计入 drain 等待
                channel.poller().addEvent(() -> startUpgraded(handler));
                return;
            }
            // 缺少 HTTP2-Settings：RFC 7540 §3.2.1 要求不得升级 → 不切协议，按普通 HTTP/1.1 请求继续处理。
        }

        // 协议升级（WebSocket 等）：在适配器（Servlet 容器）处理前判定
        UpgradeHandler upgrade = tryUpgrade(request);
        if (upgrade != null) {
            this.upgradeHandler = upgrade;
            this.state = ConnectionState.UPGRADED;
            endTracking(); // 升级接管：长连接不再计入 drain 等待
            channel.poller().addEvent(() -> startUpgraded(upgrade));
            return;
        }

        ConnectorResponseImpl response = new ConnectorResponseImpl();
        // R4（2026-12-27）：HTTP/1.1 应用层流式响应——与 HTTP/2 共用容器层 StreamListener 桥：
        // 应用显式 flush / 缓冲写满 → 首块发出响应头（chunked 或已声明 Content-Length），后续增量发送。
        // 未发生 flush 的普通响应仍走既有整包序列化路径（bodyForbidden / HEAD / HTTP/1.0 不变）。
        if (requestVersion() == HttpVersion.HTTP_1_1 && !isHeadRequest()) {
            response.enableHttp11Streaming(new H1StreamSink(keepAliveWanted));
        }
        boolean bodyConsumed = true;
        try {
            boolean streamingReady = true;
            if (streaming != null) {
                // 先把读缓冲里已到达的 body 字节交给消费者，再启用 OP_READ 让 Poller 边读边喂
                streamingReady = startStreamingBody(streaming, message);
            }
            if (streamingReady) {
                endpoint.adapter().service(request, response);
            }
        } catch (Throwable t) {
            LOG.warn("Request adapter failed: {}", t.toString());
            fillErrorResponse(response, HttpStatus.INTERNAL_SERVER_ERROR);
        } finally {
            boolean protocolFailed = streaming != null && streamingProtocolError != null;
            if (streaming != null && !streamingDone) {
                if (!protocolFailed) {
                    // 适配器未消费完请求体（提前返回 / 解析失败 / 缺 multipart 配置）：中止流式 body，连接不再复用
                    abortStreamingBody();
                }
                bodyConsumed = false;
            }
            final boolean responseKeepAlive = keepAliveWanted && bodyConsumed;
            if (response.isStreamingStarted()) {
                // R4：HTTP/1.1 流式响应已在 Worker 侧发出头/部分体；先让 Poller 知道 Worker 收尾完成
                // （bodyConsumed 等已知），再由 Poller 写完剩余字节并 finishResponse / close。
                if (protocolFailed || request.isUpgraded()
                        || state == ConnectionState.CLOSED || state == ConnectionState.CLOSING) {
                    endTracking();
                    channel.poller().addEvent(() -> onH1StreamingWorkerDone(false));
                } else {
                    final boolean k = responseKeepAlive;
                    channel.poller().addEvent(() -> onH1StreamingWorkerDone(k));
                }
            } else if (protocolFailed) {
                // chunked 帧畸形 / 超限（400/413）：Poller 已调度 sendErrorAndClose 回写并关闭连接；
                // 丢弃适配器可能生成的响应（不得覆盖协议错误），仅做幂等的 in-flight 收尾。
                endTracking();
            } else if (request.isUpgraded()) {
                // 连接已被适配器（Servlet）在请求处理中接管：不写回正常 HTTP 响应，
                // 升级响应/原始字节由升级处理器经 UpgradeConnection 发出。
                LOG.debug("connection {}: deferred upgrade took over the connection; normal response suppressed", id);
                endTracking();
            } else if (state == ConnectionState.CLOSED || state == ConnectionState.CLOSING) {
                // 处理期间连接已关闭：释放 in-flight，避免 drain 永久等待
                endTracking();
            } else {
                // T2-1（2026-12-26 性能优化）：普通 HTTP/1.1 响应在 Worker 线程完成序列化（同一 Http11ResponseWriter + 同一校验），
                // byte[] 经既有事件队列交给 Poller 写回；fileBody/sendfile 仍由 Poller 旧路径处理。
                byte[] prepared = null;
                Throwable prepareFailure = null;
                if (state != ConnectionState.CLOSED && state != ConnectionState.CLOSING) {
                    try {
                        prepared = prepareResponseBytes(response, responseKeepAlive);
                    } catch (Throwable t) {
                        prepareFailure = t;
                    }
                }
                if (prepareFailure != null) {
                    // R6 F-04（Major）：响应序列化失败（如非法响应头/尾 name/value、非法 Server）不得被 Poller 吞掉后
                    // 永久停在 PROCESSING（无响应、无超时、inFlight 泄漏、drain 必超时）。交给 Poller 统一错误路径。
                    final Throwable failure = prepareFailure;
                    responseReadyAtMs = System.currentTimeMillis();
                    channel.poller().addEvent(() -> handleResponseWriteFailure(failure));
                } else if (state != ConnectionState.CLOSED && state != ConnectionState.CLOSING) {
                    final byte[] preparedBytes = prepared;
                    responseReadyAtMs = System.currentTimeMillis();
                    channel.poller().addEvent(() -> onResponseReady(response, responseKeepAlive, preparedBytes));
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // HTTP/1.1 应用层流式响应（R4，2026-12-27）
    // ------------------------------------------------------------------

    /**
     * HTTP/1.1 流式响应 sink（实现 {@link ConnectorResponseImpl.StreamSink}）：把容器层的
     * {@code ConnectorResponse.flush()/finishStreaming()} 调用转成「首块响应头 + 增量消息体」写入连接器
     * 出站队列，由 Poller 线程按序写回 socket（TLS 走同一 {@code channel.write} 路径）。
     *
     * <p>定界：应用声明了 trailer 字段 → {@code Transfer-Encoding: chunked} + 终止块携带 trailers（复用
     * {@link Http11ResponseWriter#lastChunk}）；否则若应用显式声明了合法 Content-Length → 定长（原样输出
     * 声明长度，超出丢弃并关闭连接、不足关闭连接）；否则 chunked。HEAD / HTTP/1.0 / 1xx·204·304 不绑定
     * sink（整包路径不变）。</p>
     *
     * <p>线程模型：{@code start/flush/finish} 在 Worker/异步线程调用（仅入队）；{@link #pumpH1Streaming()}
     * 在 Poller 线程写 socket（队列由 {@link #h1StreamLock} 保护）。Worker 收尾完成经
     * {@link #onH1StreamingWorkerDone(boolean)} 通知后 Poller 才结束响应，避免与请求体状态清理竞争。</p>
     */
    private final class H1StreamSink implements ConnectorResponseImpl.StreamSink {
        private final boolean keepAliveWanted;

        H1StreamSink(boolean keepAliveWanted) {
            this.keepAliveWanted = keepAliveWanted;
        }

        @Override
        public void start(ConnectorResponseImpl response) {
            try {
                HttpResponseMessage message = response.message();
                // 与整包路径同一 trailer 求值/校验规则（supplier 异常 → WARN 视为无；非法字段 → IAE）。
                Map<String, String> trailers = evaluateResponseTrailers(response);
                boolean chunked = !trailers.isEmpty();
                long declared = -1;
                if (!chunked) {
                    declared = parseDeclaredContentLength(message);
                    if (declared < 0) {
                        chunked = true; // 未声明 Content-Length → chunked（HTTP/1.1 标准流式定界）
                    } else if (response.outputBytes().length > declared) {
                        // 声明长度小于本次将要发送的首块（如 Filter 先写前缀 + DefaultServlet 声明的文件长度）：
                        // 不得按声明长度截断 —— 退回 chunked，完整发送实际缓冲区（与旧整包路径一致）。
                        declared = -1;
                        chunked = true;
                    }
                }
                // 请求体为连接器流式源时，响应期间请求体消费状态与连接复用存在耦合 → 流式响应保守关闭连接。
                boolean ka = keepAliveWanted && streamingBody == null;
                byte[] headers = Http11ResponseWriter.serializeStreamingHeaders(message, requestVersion(), ka,
                        config.serverHeader(), chunked, declared);
                h1StreamChunked = chunked;
                h1StreamDeclaredLength = declared;
                h1StreamTrailers = trailers;
                h1StreamBodyBytes = 0;
                h1StreamKeepAlive = ka;
                h1StreamFailure = null;
                synchronized (h1StreamLock) {
                    h1StreamQueue.addLast(headers);
                    h1StreamEndQueued = false;
                    h1StreamDispatchDone = false;
                    h1StreamCurrent = null;
                    h1Streaming = true;
                }
                count(MetricNames.HTTP_REQUESTS);
                if (message.statusCode() >= 400) {
                    count(MetricNames.HTTP_ERRORS);
                }
                channel.poller().addEvent(NioConnection.this::pumpH1Streaming);
            } catch (RuntimeException e) {
                // 非法响应头/value/Server/content-length：尚未写出任何字节 → 交给既有 500+close 错误路径。
                h1StreamFailure = e;
                synchronized (h1StreamLock) {
                    h1StreamQueue.clear();
                    h1StreamEndQueued = true;
                    h1StreamDispatchDone = true;
                    h1Streaming = true;
                }
                channel.poller().addEvent(NioConnection.this::pumpH1Streaming);
                throw e;
            }
        }

        @Override
        public void flush(byte[] chunk) {
            if (h1StreamFailure != null || chunk == null || chunk.length == 0) {
                return;
            }
            appendBody(chunk);
        }

        @Override
        public void finish(byte[] remaining) {
            if (h1StreamFailure != null) {
                synchronized (h1StreamLock) {
                    h1StreamEndQueued = true;
                }
                channel.poller().addEvent(NioConnection.this::pumpH1Streaming);
                return;
            }
            // R7 SR4-04：流式状态已结束（失败收尾/已收尾）→ 不再入队剩余字节。
            if (!h1Streaming) {
                return;
            }
            if (remaining != null && remaining.length > 0) {
                appendBody(remaining);
            }
            synchronized (h1StreamLock) {
                if (h1StreamChunked) {
                    h1StreamQueue.addLast(Http11ResponseWriter.lastChunk(h1StreamTrailers));
                } else if (h1StreamBodyBytes != h1StreamDeclaredLength) {
                    // 声明长度与实际写出不一致 → 不可复用连接（截断/多余字节客户端可见）。
                    h1StreamKeepAlive = false;
                }
                h1StreamEndQueued = true;
            }
            channel.poller().addEvent(NioConnection.this::pumpH1Streaming);
        }

        private void appendBody(byte[] data) {
            // R7 SR4-04：首块序列化失败后的（粘性）failure 标记 / 已结束的流式状态 → 丢弃后续字节，
            // 不再入队（避免在 500 写回期间再经 pump 写出旧流式数据）。
            if (h1StreamFailure != null || !h1Streaming) {
                return;
            }
            if (h1StreamChunked) {
                byte[] encoded = Http11ResponseWriter.chunkedBody(data);
                synchronized (h1StreamLock) {
                    h1StreamQueue.addLast(encoded);
                }
            } else {
                long allowed = h1StreamDeclaredLength - h1StreamBodyBytes;
                if (allowed <= 0) {
                    h1StreamKeepAlive = false; // 超出声明长度：丢弃多余字节并关闭连接
                    return;
                }
                int n = (int) Math.min(data.length, allowed);
                byte[] out = n == data.length ? data : Arrays.copyOf(data, n);
                h1StreamBodyBytes += n;
                if (n < data.length) {
                    h1StreamKeepAlive = false;
                }
                synchronized (h1StreamLock) {
                    h1StreamQueue.addLast(out);
                }
            }
            channel.poller().addEvent(NioConnection.this::pumpH1Streaming);
        }
    }

    /**
     * 解析并校验流式响应已声明的 Content-Length：无 → -1；非法/多值冲突 → {@link IllegalArgumentException}
     * （与 HTTP/2 流式首帧同口径：单一非负十进制整数）。由 {@link H1StreamSink#start} 捕获转 500 错误路径。
     */
    private static long parseDeclaredContentLength(HttpResponseMessage message) {
        long declared = -1;
        boolean first = true;
        for (String raw : message.headers().values("content-length")) {
            String v = raw == null ? "" : raw.trim();
            if (v.isEmpty()) {
                throw new IllegalArgumentException("Illegal response content-length [" + raw + "]");
            }
            for (int i = 0; i < v.length(); i++) {
                char c = v.charAt(i);
                if (c < '0' || c > '9') {
                    throw new IllegalArgumentException("Illegal response content-length [" + raw + "]");
                }
            }
            long parsed;
            try {
                parsed = Long.parseLong(v);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Illegal response content-length [" + raw + "]");
            }
            if (!first && parsed != declared) {
                throw new IllegalArgumentException("Conflicting response content-length values");
            }
            declared = parsed;
            first = false;
        }
        return declared;
    }

    /**
     * Poller 线程：Worker 侧请求处理收尾完成（{@code responseKeepAlive} = keepAliveWanted && bodyConsumed）。
     * 通知后可安全结束流式响应（下一次请求解析/连接清理不会与旧 Worker 竞争）。
     */
    private void onH1StreamingWorkerDone(boolean responseKeepAlive) {
        if (!h1Streaming) {
            return;
        }
        synchronized (h1StreamLock) {
            h1StreamDispatchDone = true;
            if (!responseKeepAlive) {
                h1StreamKeepAlive = false;
            }
        }
        responseReadyAtMs = System.currentTimeMillis();
        pumpH1Streaming();
    }

    /** 当前是否还有 h1 流式待写字节（Poller 线程）。 */
    private boolean h1HasQueuedOutput() {
        synchronized (h1StreamLock) {
            return h1StreamCurrent != null || !h1StreamQueue.isEmpty();
        }
    }

    /**
     * Poller 线程：把 h1 流式队列中的字节按序写回 socket（部分写 → OP_WRITE 续写），队列排空且 Worker 已收尾
     * 且终止块已入队 → {@link #finishResponse()}（或关闭）；失败 → 既有 500/close 错误路径。
     */
    private void pumpH1Streaming() {
        if (state == ConnectionState.CLOSED || state == ConnectionState.CLOSING
                || state == ConnectionState.UPGRADED) {
            return;
        }
        // R7 SR4-04：只有仍在流式响应中才允许写 socket。失败收尾（h1Streaming=false）后迟到的 pump 事件
        // 必须直接返回，绝不能在 500 / 关闭路径上继续 channel.write。
        if (!h1Streaming) {
            return;
        }
        Throwable failure = h1StreamFailure;
        if (failure != null) {
            synchronized (h1StreamLock) {
                if (!h1StreamDispatchDone) {
                    return; // 等 Worker 收尾，避免提前回写错误响应
                }
                h1StreamQueue.clear();
                h1StreamCurrent = null;
                h1Streaming = false;
                h1StreamEndQueued = false;
                h1StreamDispatchDone = false;
                // SR4-04：h1StreamFailure 保持粘性（不在此清 null）——Worker 后续 finish()/flush() 必须继续
                // 看到失败标记而丢弃字节；仅连接关闭清理（onClosedCleanup）与新响应 start() 重置。
            }
            handleResponseWriteFailure(failure);
            return;
        }
        try {
            while (true) {
                if (h1StreamCurrent == null) {
                    synchronized (h1StreamLock) {
                        byte[] next = h1StreamQueue.pollFirst();
                        if (next != null) {
                            h1StreamCurrent = ByteBuffer.wrap(next);
                        }
                    }
                }
                ByteBuffer cur = h1StreamCurrent;
                if (cur == null) {
                    break;
                }
                while (cur.hasRemaining()) {
                    int n = channel.write(cur);
                    if (n == 0) {
                        break;
                    }
                    responseStarted = true;
                    lastActivityMs = System.currentTimeMillis();
                    add(MetricNames.HTTP_BYTES_SENT, n);
                }
                if (cur.hasRemaining()) {
                    refreshProcessingInterestOps(); // socket 写缓冲满 → OP_WRITE 续写
                    return;
                }
                h1StreamCurrent = null;
            }
            // 队列已空；TLS 可能仍有待冲刷密文
            if (channel.hasPendingWrites() && !channel.flushPendingWrites()) {
                refreshProcessingInterestOps();
                return;
            }
            boolean done;
            boolean endQueued;
            synchronized (h1StreamLock) {
                if (!h1StreamQueue.isEmpty() || h1StreamCurrent != null) {
                    // 并发入队的新块：继续写
                    refreshProcessingInterestOps();
                    return;
                }
                done = h1StreamDispatchDone;
                endQueued = h1StreamEndQueued;
            }
            if (!done) {
                refreshProcessingInterestOps();
                return;
            }
            boolean ka = h1StreamKeepAlive;
            synchronized (h1StreamLock) {
                h1Streaming = false;
                h1StreamEndQueued = false;
                h1StreamDispatchDone = false;
            }
            if (!endQueued) {
                if (ka) {
                    // 未正常 finishStreaming（适配器异常且未 commit）：不得继续复用连接
                    ka = false;
                }
            }
            responseKeepAlive = ka && endQueued;
            finishResponse();
        } catch (IOException e) {
            synchronized (h1StreamLock) {
                h1Streaming = false;
                h1StreamEndQueued = false;
                h1StreamDispatchDone = false;
                h1StreamQueue.clear();
                h1StreamCurrent = null;
            }
            close(e);
        }
    }

    /**
     * Poller 线程：按当前状态刷新 interestOps（h1 流式响应待写 → 保留 OP_WRITE；流式请求体仍需接收 → 保留
     * OP_READ）。仅用于 PROCESSING 阶段的流式响应/流式请求体路径，取代原先无条件 {@code interestOps(0)}，
     * 避免任一方向覆盖另一方向的事件兴趣。
     */
    private void refreshProcessingInterestOps() {
        int ops = 0;
        if (h1Streaming && (h1HasQueuedOutput() || channel.hasPendingWrites())) {
            ops |= SelectionKey.OP_WRITE;
        }
        if (state == ConnectionState.PROCESSING && streamingBody != null && !streamingDone && !streamingAborted
                && streamingBody.availableCapacity() > 0) {
            ops |= SelectionKey.OP_READ;
        }
        channel.poller().interestOps(channel, ops);
    }

    // ------------------------------------------------------------------
    // 流式请求体（2026-12-26，OWC-DESIGN-012 §8）
    // ------------------------------------------------------------------

    /**
     * 请求头解析完成时（Worker 线程，解析器回调）：是否对该请求启用流式请求体。
     * 询问适配器（{@link RequestAdapter#supportsStreamingRequestBody}）；具体条件由适配器判定。
     *
     * <p>chunked 流式（2026-12-26，OWC-DESIGN-012 §8.12）：{@code ContainerAdapter} 的流式判定以固定
     * Content-Length 为前提（看到 {@code Transfer-Encoding} 即返回 false）。这里对「chunked +
     * multipart/form-data」请求用等价固定长度视图（去掉 TE、补 {@code Content-Length: 1}）再询问一次
     * 适配器：配置开关（{@code owc.multipart.streaming}）/ Content-Type / Expect / Upgrade 等条件仍由适配器
     * 统一判定，只有具备 multipart 流式能力的适配器才会对 chunked 启用流式（其余请求保持整包缓冲）。</p>
     */
    private boolean wantsStreamingBody(HttpRequestMessage message) {
        if (streamingBody != null) {
            return false;
        }
        RequestAdapter adapter = endpoint.adapter();
        if (adapter == null) {
            return false;
        }
        try {
            if (adapter.supportsStreamingRequestBody(message)) {
                return true;
            }
            // R4（2026-12-27）：chunked 非 multipart 请求体 → 连接器级流式（增量帧解码 + 有界队列），
            // 供 Servlet 非阻塞 IO（ReadListener）按批就绪回调；multipart 仍由适配器能力/开关决定。
            if (isChunkedNonMultipart(message)) {
                return true;
            }
            return isChunkedMultipart(message)
                    && adapter.supportsStreamingRequestBody(chunkedStreamProbe(message));
        } catch (RuntimeException e) {
            LOG.debug("connection {}: streaming body capability check failed: {}", id, e.toString());
            return false;
        }
    }

    /** 是否为 chunked 的 multipart/form-data 请求（无 Content-Length；TE 仅接受标准 chunked，与解析器规则一致）。 */
    private static boolean isChunkedMultipart(HttpRequestMessage message) {
        if (message == null) {
            return false;
        }
        String te = message.header("Transfer-Encoding");
        if (te == null || !te.trim().equalsIgnoreCase("chunked")) {
            return false;
        }
        if (message.header("Content-Length") != null) {
            return false;
        }
        String contentType = message.header("Content-Type");
        return contentType != null
                && contentType.toLowerCase(Locale.ROOT).startsWith("multipart/form-data");
    }

    /**
     * R4：是否为 chunked 非 multipart 请求体（无 Content-Length；TE 仅接受标准 chunked；无 Expect/Upgrade）。
     * 这类请求走连接器流式请求体 → Servlet ReadListener 可按数据就绪分批回调（TCK readlistener#nioInputTest）。
     */
    private static boolean isChunkedNonMultipart(HttpRequestMessage message) {
        if (message == null || message.header("Content-Length") != null) {
            return false;
        }
        if (message.header("Expect") != null || message.header("Upgrade") != null) {
            return false;
        }
        String te = message.header("Transfer-Encoding");
        if (te == null || !te.trim().equalsIgnoreCase("chunked")) {
            return false;
        }
        String contentType = message.header("Content-Type");
        return contentType == null
                || !contentType.toLowerCase(Locale.ROOT).startsWith("multipart/form-data");
    }

    /**
     * 构造「等价固定长度」的探测请求（复制除 Transfer-Encoding / Content-Length 外的全部请求头，
     * 补 {@code Content-Length: 1}）用于询问适配器的流式能力；不得用于业务处理 / 不得进入消息模型。
     */
    private static HttpRequestMessage chunkedStreamProbe(HttpRequestMessage message) {
        HttpRequestMessage probe = new HttpRequestMessage();
        probe.version(message.version());
        probe.method(message.method());
        message.headers().forEachHeader((name, value) -> {
            if (!name.equalsIgnoreCase("transfer-encoding") && !name.equalsIgnoreCase("content-length")) {
                probe.headers().add(name, value);
            }
        });
        probe.headers().add("Content-Length", "1");
        return probe;
    }

    /**
     * Worker 线程：开始流式请求体。把当前读缓冲中已到达的 body 字节先入队（最多 Content-Length），
     * 设置状态并把剩余字节交给 Poller 边读边喂；若 body 已全部在缓冲中 → 直接 finish（消费者立即可读）。
     * chunked 请求走 {@link #startChunkedStreamingBody(StreamingRequestBody)}（增量帧解码）。
     *
     * @return false → 已检测到 chunked 协议错误（400/413），错误响应由 Poller 回写，调用方不得执行适配器
     */
    private boolean startStreamingBody(StreamingRequestBody body, HttpRequestMessage message) {
        this.streamingTrailers = Map.of();
        if (processor.chunkedStreaming()) {
            return startChunkedStreamingBody(body);
        }
        long contentLength = processor.contentLength();
        if (contentLength <= 0) {
            // 防御：策略只应在固定 Content-Length > 0 时启用；按空 body 处理
            this.streamingBody = body;
            this.streamingRemaining = 0;
            this.streamingDone = true;
            this.streamingAborted = false;
            body.finish();
            return true;
        }
        int fed = 0;
        ByteBuffer buffer = readBuffer;
        if (buffer != null && buffer.hasRemaining()) {
            int toFeed = (int) Math.min(buffer.remaining(), contentLength);
            if (toFeed > 0) {
                byte[] chunk = new byte[toFeed];
                buffer.get(chunk);
                body.offer(chunk);
                fed = toFeed;
            }
        }
        this.streamingBody = body;
        this.streamingDone = false;
        this.streamingAborted = false;
        this.streamingRemaining = contentLength - fed;
        body.setConsumerWakeup(() -> {
            Poller poller = channel.poller();
            if (poller != null) {
                poller.addEvent(this::resumeStreamingRead);
            }
        });
        if (streamingRemaining <= 0) {
            this.streamingDone = true;
            body.finish();
        } else {
            channel.poller().interestOps(channel, SelectionKey.OP_READ);
        }
        return true;
    }

    /**
     * Worker 线程：开始 chunked 流式请求体（2026-12-26，OWC-DESIGN-012 §8.12）。
     *
     * <p>把读缓冲中已到达的 chunked 帧交给 {@link Http11RequestParser.ChunkedStreamDecoder} 增量解码：
     * 可能一次到达多个 chunk / 整个 body / 甚至管线化的下一请求。解码出的 body 字节入队；若 chunked
     * 已终止，终止之后（chunk 终止 CRLF 之后）的残余字节写回 readBuffer 供下一请求解析；
     * 否则启用 OP_READ 由 Poller 继续边读边解码。</p>
     */
    private boolean startChunkedStreamingBody(StreamingRequestBody body) {
        Http11RequestParser.ChunkedStreamDecoder decoder =
                new Http11RequestParser.ChunkedStreamDecoder(parserConfig);
        ByteBuffer buffer = readBuffer;
        byte[] raw = null;
        int rawLen = 0;
        int consumed = 0;
        byte[] decoded = null;
        int decodedLen = 0;
        boolean done;
        if (buffer != null && buffer.hasRemaining()) {
            rawLen = buffer.remaining();
            raw = new byte[rawLen];
            buffer.get(raw);
            try {
                consumed = decoder.feed(raw, 0, rawLen);
            } catch (HttpProtocolException e) {
                handleStreamingProtocolError(e, body);
                return false;
            }
            decoded = decoder.output();
            decodedLen = decoder.outputLength();
            done = decoder.isDone();
            // 读缓冲已全部交给解码器：终止后的字节属于管线化下一请求 → 写回；否则清空读态等待 Poller 再读
            buffer.clear();
            int leftover = done ? rawLen - consumed : 0;
            if (leftover > 0) {
                buffer.put(raw, consumed, leftover);
            }
            buffer.flip();
        } else {
            done = decoder.isDone();
        }
        this.streamingChunkDecoder = decoder;
        this.streamingProtocolError = null;
        this.streamingBody = body;
        this.streamingDone = false;
        this.streamingAborted = false;
        this.streamingRemaining = 0;
        body.setConsumerWakeup(() -> {
            Poller poller = channel.poller();
            if (poller != null) {
                poller.addEvent(this::resumeStreamingRead);
            }
        });
        if (decodedLen > 0 && decoded != null) {
            byte[] out = new byte[decodedLen];
            System.arraycopy(decoded, 0, out, 0, decodedLen);
            body.offer(out);
        }
        if (done) {
            this.streamingTrailers = decoder.trailerFields();
            this.streamingDone = true;
            body.finish();
        } else {
            channel.poller().interestOps(channel, SelectionKey.OP_READ);
        }
        return true;
    }

    /**
     * Poller 线程：流式请求体读取（state=PROCESSING 且 streamingBody 非 null）。
     * 直接读 socket 到有界队列；队列满 → 暂停 OP_READ（背压），消费者取块后经回调恢复。
     */
    private void onStreamingReadable() {
        StreamingRequestBody body = streamingBody;
        if (body == null) {
            return;
        }
        if (streamingAborted || streamingDone || state != ConnectionState.PROCESSING) {
            refreshProcessingInterestOps();
            return;
        }
        if (streamingChunkDecoder != null) {
            // chunked 流式（2026-12-26）：读原始帧 → 增量解码 → 解码后的 body 字节入队
            onChunkedStreamingReadable(body);
            return;
        }
        ByteBuffer scratch = streamingReadBuffer;
        if (scratch == null) {
            scratch = ByteBuffer.allocate(READ_BUFFER_SIZE);
            streamingReadBuffer = scratch;
        }
        while (true) {
            long remaining = streamingRemaining;
            if (remaining <= 0) {
                finishStreamingBody();
                return;
            }
            int capacity = body.availableCapacity();
            if (capacity <= 0) {
                // 背压：队列满 → 暂停读事件；消费者取块后经回调 resumeStreamingRead 恢复
                refreshProcessingInterestOps();
                return;
            }
            scratch.clear();
            int cap = (int) Math.min(Math.min(READ_BUFFER_SIZE, remaining), capacity);
            scratch.limit(cap);
            int n;
            try {
                n = channel.read(scratch);
            } catch (IOException e) {
                streamingReadFailed(e);
                return;
            }
            if (n < 0) {
                streamingReadFailed(new IOException("Unexpected EOF while reading streaming request body"));
                return;
            }
            if (n == 0) {
                return; // 等待下一次可读事件
            }
            lastActivityMs = System.currentTimeMillis();
            add(MetricNames.HTTP_BYTES_RECEIVED, n);
            scratch.flip();
            byte[] chunk = new byte[n];
            scratch.get(chunk);
            streamingRemaining = remaining - n;
            if (streamingAborted || !body.offer(chunk)) {
                // 适配器已提前结束/中止：停止读取
                refreshProcessingInterestOps();
                return;
            }
            if (streamingRemaining <= 0) {
                finishStreamingBody();
                return;
            }
        }
    }

    /**
     * Poller 线程：chunked 流式请求体读取 / 增量解码（2026-12-26，OWC-DESIGN-012 §8.12）。
     * 读 socket 原始字节 → {@link Http11RequestParser.ChunkedStreamDecoder} 解码 → 解码结果入有界队列；
     * 队列满 → 暂停 OP_READ（背压），消费者取块后经回调 {@link #resumeStreamingRead} 恢复。
     * 检测到终止 chunk + trailers 后把同一读缓冲中剩余的管线化字节写回 readBuffer 并 finish。
     */
    private void onChunkedStreamingReadable(StreamingRequestBody body) {
        Http11RequestParser.ChunkedStreamDecoder decoder = streamingChunkDecoder;
        if (decoder == null) {
            return;
        }
        ByteBuffer scratch = streamingReadBuffer;
        if (scratch == null) {
            scratch = ByteBuffer.allocate(READ_BUFFER_SIZE);
            streamingReadBuffer = scratch;
        }
        while (true) {
            if (streamingAborted || streamingDone || state != ConnectionState.PROCESSING) {
                refreshProcessingInterestOps();
                return;
            }
            if (decoder.isDone()) {
                streamingTrailers = decoder.trailerFields();
                finishStreamingBody();
                return;
            }
            int capacity = body.availableCapacity();
            if (capacity <= 0) {
                // 背压：队列满 → 暂停读事件；消费者取块后经回调 resumeStreamingRead 恢复
                refreshProcessingInterestOps();
                return;
            }
            scratch.clear();
            scratch.limit(Math.min(READ_BUFFER_SIZE, Math.max(1, capacity)));
            int n;
            try {
                n = channel.read(scratch);
            } catch (IOException e) {
                streamingReadFailed(e);
                return;
            }
            if (n < 0) {
                streamingReadFailed(new IOException("Unexpected EOF while reading chunked streaming request body"));
                return;
            }
            if (n == 0) {
                return; // 等待下一次可读事件
            }
            lastActivityMs = System.currentTimeMillis();
            add(MetricNames.HTTP_BYTES_RECEIVED, n);
            scratch.flip();
            byte[] raw = new byte[n];
            scratch.get(raw);
            int consumed;
            try {
                consumed = decoder.feed(raw, 0, n);
            } catch (HttpProtocolException e) {
                handleStreamingProtocolError(e, body);
                return;
            }
            byte[] decoded = decoder.output();
            int decodedLen = decoder.outputLength();
            if (decodedLen > 0) {
                byte[] chunk = new byte[decodedLen];
                System.arraycopy(decoded, 0, chunk, 0, decodedLen);
                if (streamingAborted || !body.offer(chunk)) {
                    // 适配器已提前结束/中止：停止读取
                    refreshProcessingInterestOps();
                    return;
                }
            }
            if (decoder.isDone()) {
                // 2026-12-26 第四轮：trailers 终止后即可见（先发布 map，再置 streamingDone）
                streamingTrailers = decoder.trailerFields();
                // 管线化下一请求的残余字节：写回读缓冲（finishResponse 随后派发解析 / compact）
                int leftover = n - consumed;
                if (leftover > 0) {
                    ByteBuffer rb = readBuffer;
                    if (rb != null && rb.capacity() >= leftover) {
                        rb.clear();
                        rb.put(raw, consumed, leftover);
                        rb.flip();
                    } else if (rb != null) {
                        // 防御：读缓冲容量不足（理论上不会发生，leftover ≤ READ_BUFFER_SIZE）→ 关闭避免错位解析
                        LOG.warn("connection {}: chunked streaming leftover {} exceeds read buffer capacity",
                                id, leftover);
                        streamingReadFailed(new IOException("Chunked streaming leftover exceeds read buffer"));
                        return;
                    }
                }
                finishStreamingBody();
                return;
            }
        }
    }

    /**
     * chunked 流式解码协议错误（畸形 chunk/trailer → 400；chunk / 累计 body 超 maxRequestBodySize → 413）。
     * 记录 {@link #streamingProtocolError}、唤醒阻塞读者，并经 Poller 既有协议错误路径
     * （{@link #sendErrorAndClose}）回写错误响应 + 关闭连接；Worker 收尾时丢弃适配器响应、不重复写回。
     */
    private void handleStreamingProtocolError(HttpProtocolException error, StreamingRequestBody body) {
        streamingProtocolError = error;
        streamingAborted = true;
        if (body != null) {
            body.fail(error);
        }
        Poller poller = channel.poller();
        if (poller != null) {
            poller.interestOps(channel, 0);
            poller.addEvent(() -> sendErrorAndClose(error));
        }
    }

    /** Poller 线程：流式 body 已全部读入 → 消费者得到 EOF；停止读事件（响应由适配器完成后写回）。 */
    private void finishStreamingBody() {
        streamingDone = true;
        StreamingRequestBody body = streamingBody;
        if (body != null) {
            body.finish();
        }
        refreshProcessingInterestOps();
    }

    /** Poller 事件（消费者取走数据后投递）：背压解除 → 恢复流式读；已结束/中止/非流式 → 忽略。 */
    private void resumeStreamingRead() {
        StreamingRequestBody body = streamingBody;
        if (body == null || streamingAborted || streamingDone || state != ConnectionState.PROCESSING) {
            return;
        }
        if (h1Streaming) {
            // R4：流式响应进行中 → 合并 OP_WRITE（响应待写）与 OP_READ（请求体待读）兴趣。
            refreshProcessingInterestOps();
            return;
        }
        boolean moreToRead = streamingChunkDecoder != null || streamingRemaining > 0;
        if (moreToRead && body.availableCapacity() > 0) {
            channel.poller().interestOps(channel, SelectionKey.OP_READ);
        }
    }

    /** Worker 线程：适配器返回但 body 未消费完 → 读者收到异常、停止读事件；响应后关闭连接（不复用）。 */
    private void abortStreamingBody() {
        streamingAborted = true;
        StreamingRequestBody body = streamingBody;
        if (body != null) {
            body.fail(new IOException("Request body was not fully consumed; closing connection"));
        }
        Poller poller = channel.poller();
        if (poller != null) {
            poller.addEvent(() -> {
                if (streamingAborted) {
                    refreshProcessingInterestOps();
                }
            });
        }
        keepAlive = false;
    }

    /** Poller 线程：流式 body 读取失败（连接提前关闭 / IO 错误）→ 通知读者并关闭连接。 */
    private void streamingReadFailed(IOException error) {
        streamingAborted = true;
        StreamingRequestBody body = streamingBody;
        if (body != null) {
            body.fail(error);
        }
        close(error);
    }

    /**
     * 清理流式请求体状态（请求收尾 / 连接关闭；幂等）。{@code cause} 非 null 时通知读者异常，
     * 解除 Servlet 线程的阻塞读。
     */
    private void clearStreamingState(Throwable cause) {
        StreamingRequestBody body = streamingBody;
        streamingBody = null;
        streamingDone = false;
        streamingAborted = false;
        streamingRemaining = 0;
        streamingChunkDecoder = null;
        streamingProtocolError = null;
        streamingReadBuffer = null;
        streamingTrailers = Map.of();
        if (body != null && cause != null) {
            body.fail(cause);
        }
    }

    // ------------------------------------------------------------------
    // 优雅关闭 drain：in-flight 请求令牌（2026-12-26）
    // ------------------------------------------------------------------

    /**
     * Worker 线程：登记本次请求的 in-flight 计数（{@link NioEndpoint#enterRequest()} 同时判定 draining）。
     * 连接已关闭 → 返回 false（不计数，请求直接丢弃）。
     */
    private boolean beginTracking() {
        synchronized (trackingLock) {
            if (trackingClosed) {
                return false;
            }
            trackingCounted = true;
            endpoint.enterRequest();
            return true;
        }
    }

    /** 结束当前请求的 in-flight 计数（幂等；响应写完 / 升级接管 / 连接关闭 / 拒绝 503 写回后调用）。 */
    private void endTracking() {
        synchronized (trackingLock) {
            if (trackingCounted) {
                trackingCounted = false;
                endpoint.exitRequest();
            }
        }
    }

    /** 连接关闭：释放可能仍持有的 in-flight 计数，并拒绝后续请求登记。 */
    private void closeTracking() {
        synchronized (trackingLock) {
            trackingClosed = true;
            if (trackingCounted) {
                trackingCounted = false;
                endpoint.exitRequest();
            }
        }
    }

    /** 优雅关闭 drain 中：已有连接上的新请求 → 503 Service Unavailable + Connection: close（不进入适配器）。 */
    private void rejectDuringDrain() {
        count(MetricNames.HTTP_REJECTED);
        LOG.debug("connection {}: request rejected during graceful shutdown drain -> 503", id);
        this.keepAlive = false;
        ConnectorResponseImpl response = new ConnectorResponseImpl();
        fillErrorResponse(response, HttpStatus.SERVICE_UNAVAILABLE);
        responseReadyAtMs = System.currentTimeMillis();
        channel.poller().addEvent(() -> onResponseReady(response, false));
    }

    private static void fillErrorResponse(ConnectorResponseImpl response, HttpStatus status) {
        response.reset();
        response.message().status(status);
        response.message().headers().set("Content-Type", "text/plain; charset=utf-8");
        if (status == HttpStatus.SERVICE_UNAVAILABLE) {
            // RFC 9110 §10.2.3：过载 503 建议客户端稍后重试
            response.message().headers().set("Retry-After", "1");
        }
        try {
            response.output().write((status.code() + " " + status.reason() + "\n")
                    .getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // ByteArrayOutputStream 不会抛 IOException
        }
    }

    private boolean computeKeepAlive(HttpRequestMessage message, int requestNumber) {
        boolean want;
        String connection = message.header("connection");
        if (message.version() == HttpVersion.HTTP_1_1) {
            want = !headerContainsToken(connection, "close");
        } else {
            want = headerContainsToken(connection, "keep-alive");
        }
        return want && requestNumber < config.maxKeepAliveRequests();
    }

    private static boolean headerContainsToken(String value, String token) {
        if (value == null) {
            return false;
        }
        for (String part : value.split(",")) {
            if (part.trim().equalsIgnoreCase(token)) {
                return true;
            }
        }
        return false;
    }

    /** 多个头值逐个做 token 匹配（2026-12-26 R8 R6-HTTP-13：Upgrade/Connection 按全部值判断）。 */
    private static boolean headerContainsToken(List<String> values, String token) {
        if (values == null) {
            return false;
        }
        for (String value : values) {
            if (headerContainsToken(value, token)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 响应写回
    // ------------------------------------------------------------------

    /**
     * Worker 线程：普通 HTTP/1.1 响应序列化（T2-1，2026-12-26 性能优化）。
     *
     * <p>与旧实现（Poller 线程内 {@code onResponseReady}）调用<b>同一个</b>
     * {@code Http11ResponseWriter.serialize(...)} 与同一组输入（响应状态/头/体、version、keepAlive、
     * serverHeader、HEAD）→ 输出逐字节相同、校验不变。仅把这一步纯 CPU 工作从 Poller 线程挪到 Worker 线程；
     * Poller 仍负责写回/状态机/keep-alive/drain 计数。</p>
     *
     * @return 非 null = 待写完整响应字节（交给 Poller 写回）；null = 交给 Poller 旧路径
     *         （fileBody/sendfile 零拷贝与回退，保持原逻辑）
     */
    private byte[] prepareResponseBytes(ConnectorResponseImpl response, boolean keepAliveWanted) {
        HttpResponseMessage message = response.message();
        if (message.hasFileBody()) {
            return null; // sendfile / 文件体：仍由 Poller 线程按原逻辑打开文件、零拷贝或回退
        }
        message.body(response.effectiveBody());
        HttpVersion version = requestVersion();
        boolean head = isHeadRequest();
        // 2026-12-26 第四轮：HTTP/1.1 响应 trailers（Servlet 4.0 setTrailerFields）→ 改用 chunked 编码 + 尾部字段；
        // 无 trailers → 维持 Content-Length 原路径（字节输出不变）。
        Map<String, String> trailers = Map.of();
        if (version == HttpVersion.HTTP_1_1 && !head && !message.bodyForbidden()) {
            trailers = evaluateResponseTrailers(response);
        }
        boolean chunked = !trailers.isEmpty();
        return Http11ResponseWriter.serialize(message, version, keepAliveWanted,
                config.serverHeader(), head, chunked, trailers);
    }

    /**
     * 2026-12-26 第四轮：求值响应 trailer supplier（与 h2 同规则：supplier 抛运行时异常 → WARN 视为无；
     * 非法字段 → IllegalArgumentException，由调用方按响应头 N7 同路径处理（不发出非法 trailer））。
     */
    private static Map<String, String> evaluateResponseTrailers(ConnectorResponseImpl response) {
        Supplier<Map<String, String>> supplier = response.message().trailerFieldsSupplier();
        if (supplier == null) {
            return Map.of();
        }
        Map<String, String> raw;
        try {
            raw = supplier.get();
        } catch (RuntimeException e) {
            LOG.warn("response trailer supplier failed: {}", e.toString());
            return Map.of();
        }
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        // HTTP/1.1：字段名大小写不敏感，但按应用声明的大小写输出（TCK TrailerTest 断言原始文本 myTrailer: foo）。
        return HttpTrailers.normalizeForHttp11(raw);
    }

    /** 请求版本（null → HTTP/1.1；与旧 onResponseReady 的取值一致；prepare 与回退路径共用，避免漂移）。 */
    private HttpVersion requestVersion() {
        HttpVersion v = processor.message().version();
        return v == null ? HttpVersion.HTTP_1_1 : v;
    }

    /** 是否 HEAD 请求（prepare 与回退路径共用）。 */
    private boolean isHeadRequest() {
        return processor.message().method() == HttpMethod.HEAD;
    }

    /** Poller 线程：响应就绪 → 写回（无预序列化字节：fileBody / 回退 / 池拒绝等旧路径）。 */
    private void onResponseReady(ConnectorResponseImpl response, boolean keepAliveWanted) {
        onResponseReady(response, keepAliveWanted, null);
    }

    /**
     * Poller 线程：响应就绪 → 写回。
     *
     * <p>T2-1（2026-12-26）：{@code preparedBytes != null} 时字节已由 Worker 线程按原序列化逻辑生成 →
     * Poller 只做计数/状态/写回；{@code null} → 走原路径（fileBody/sendfile，或回退到 Poller 内序列化）。</p>
     */
    private void onResponseReady(ConnectorResponseImpl response, boolean keepAliveWanted, byte[] preparedBytes) {
        if (state == ConnectionState.CLOSED || state == ConnectionState.CLOSING) {
            return;
        }
        try {
            onResponseReadyInternal(response, keepAliveWanted, preparedBytes);
        } catch (Throwable t) {
            // R6 F-04：Poller.drainEvents 会吞掉事件异常；响应写回路径必须在这里自行收尾（500+close / close）。
            handleResponseWriteFailure(t);
        }
    }

    private void onResponseReadyInternal(ConnectorResponseImpl response, boolean keepAliveWanted, byte[] preparedBytes) {
        lastActivityMs = System.currentTimeMillis();
        HttpResponseMessage message = response.message();
        count(MetricNames.HTTP_REQUESTS);
        if (message.statusCode() >= 400) {
            count(MetricNames.HTTP_ERRORS);
        }
        if (preparedBytes != null) {
            add(MetricNames.HTTP_BYTES_SENT, preparedBytes.length);
            pendingOutput = ByteBuffer.wrap(preparedBytes);
            responseKeepAlive = keepAliveWanted;
            state = ConnectionState.WRITING;
            flushPending();
            return;
        }
        HttpVersion version = requestVersion();
        boolean head = isHeadRequest();
        // 2026-12-26 第四轮：HTTP/1.1 响应 trailers（与 prepareResponseBytes 同求值；chunked 时不走 sendfile）
        Map<String, String> trailers = Map.of();
        if (version == HttpVersion.HTTP_1_1 && !head && !message.bodyForbidden()) {
            trailers = evaluateResponseTrailers(response);
        }
        boolean chunked = !trailers.isEmpty();

        // 文件体（2026-12-25；R6 S-05 2026-12-26）：
        //  - 明文 HTTP/1.1：只序列化头，体由 FileChannel.transferTo 零拷贝（sendfile）；
        //  - TLS HTTP/1.1：只序列化头，体由 flushFileBodyTls() 分块读文件 → NioChannel.write（SSLEngine wrap）
        //    经 pendingOutput/OP_WRITE 状态机写出——不再把整个文件读入堆 byte[]（旧实现在 -Xmx128m 下
        //    80 MiB TLS 静态文件即 OOM）；堆占用上界 = 头 + 固定 64 KiB 块；
        //  - HEAD：只发头（Content-Length = 文件长度），不读文件体（避免大文件 HEAD 整包入堆）；
        //  - 响应 trailers（chunked 编码）等特例：维持原整包字节路径。
        if (message.hasFileBody() && !chunked) {
            if (head) {
                byte[] headers = Http11ResponseWriter.serializeFileHeaders(message, version, keepAliveWanted,
                        config.serverHeader());
                add(MetricNames.HTTP_BYTES_SENT, headers.length);
                pendingOutput = ByteBuffer.wrap(headers);
            } else {
                try {
                    sendfileChannel = FileChannel.open(message.fileBodyPath(), StandardOpenOption.READ);
                    sendfilePosition = message.fileBodyOffset();
                    sendfileRemaining = message.fileBodyLength();
                } catch (IOException e) {
                    // 打开/定位文件失败 → 回退字节体（若读取也失败则空体）
                    cleanupSendfile();
                    message.body(readFileBodyQuietly(message));
                    byte[] bytes = Http11ResponseWriter.serialize(message, version, keepAliveWanted,
                            config.serverHeader(), head, chunked, trailers);
                    add(MetricNames.HTTP_BYTES_SENT, bytes.length);
                    pendingOutput = ByteBuffer.wrap(bytes);
                }
                if (sendfileChannel != null) {
                    // 非法响应头/Server → serializeFileHeaders 抛 IAE/RuntimeException（不再先读整文件）→ F-04 500+close。
                    byte[] headers = Http11ResponseWriter.serializeFileHeaders(message, version, keepAliveWanted,
                            config.serverHeader());
                    add(MetricNames.HTTP_BYTES_SENT, headers.length);
                    pendingOutput = ByteBuffer.wrap(headers);
                    if (!channel.isTls()) {
                        count(MetricNames.HTTP_SENDFILE_REQUESTS);
                    }
                }
            }
        } else {
            if (message.hasFileBody()) {
                // chunked trailers / 其它回退场景：维持原字节路径。
                message.body(readFileBodyQuietly(message));
            } else {
                message.body(response.effectiveBody());
            }
            byte[] bytes = Http11ResponseWriter.serialize(message, version, keepAliveWanted,
                    config.serverHeader(), head, chunked, trailers);
            add(MetricNames.HTTP_BYTES_SENT, bytes.length);
            pendingOutput = ByteBuffer.wrap(bytes);
        }

        responseKeepAlive = keepAliveWanted;
        state = ConnectionState.WRITING;
        flushPending();
    }

    /**
     * R6 F-04（Major）：h1 响应序列化/写回失败的统一错误路径。旧实现异常被 Poller.drainEvents 吞掉，连接永久停在
     * PROCESSING：无响应、无超时、inFlight 永不归零、drain 必等满 grace。现：若尚未写出任何响应字节 → 回最小合法
     * 500 + Connection: close；否则（或 500 也无法序列化，如非法 Server 配置）→ 直接关闭连接。两种路径都会经
     * finishResponse/closeTracking 释放 in-flight，连接槽位可回收，后续连接不受影响。
     */
    private void handleResponseWriteFailure(Throwable failure) {
        if (state == ConnectionState.CLOSED || state == ConnectionState.CLOSING) {
            return;
        }
        LOG.warn("connection {}: response serialization/write failed: {}", id, failure.toString());
        cleanupSendfile();
        if (!responseStarted && pendingOutput == null) {
            try {
                HttpResponseMessage error = Http11ResponseWriter.errorResponse(HttpStatus.INTERNAL_SERVER_ERROR);
                HttpVersion version = requestVersion();
                byte[] bytes = Http11ResponseWriter.serialize(error, version, false, config.serverHeader(),
                        isHeadRequest(), false);
                count(MetricNames.HTTP_ERRORS);
                add(MetricNames.HTTP_BYTES_SENT, bytes.length);
                pendingOutput = ByteBuffer.wrap(bytes);
                responseKeepAlive = false;
                state = ConnectionState.WRITING;
                flushPending();
                return;
            } catch (Throwable fallbackFailure) {
                LOG.warn("connection {}: 500 fallback response failed: {}", id, fallbackFailure.toString());
                cleanupSendfile();
            }
        }
        close(failure);
    }

    /** 回退：把文件体区间读成 byte[]（TLS / 打开失败时）。失败 → 空体。 */
    private static byte[] readFileBodyQuietly(HttpResponseMessage message) {
        try (FileChannel fc = FileChannel.open(message.fileBodyPath(), StandardOpenOption.READ)) {
            long length = message.fileBodyLength();
            if (length > Integer.MAX_VALUE) {
                return new byte[0];
            }
            ByteBuffer buf = ByteBuffer.allocate((int) length);
            long pos = message.fileBodyOffset();
            while (buf.hasRemaining()) {
                int n = fc.read(buf, pos);
                if (n < 0) {
                    break;
                }
                pos += n;
            }
            byte[] out = new byte[buf.position()];
            buf.flip();
            buf.get(out);
            return out;
        } catch (IOException | RuntimeException e) {
            return new byte[0];
        }
    }

    private void flushPending() {
        try {
            while (pendingOutput != null && pendingOutput.hasRemaining()) {
                int written = channel.write(pendingOutput);
                if (written == 0) {
                    break;
                }
                responseStarted = true;
                lastActivityMs = System.currentTimeMillis();
            }
            boolean plainDone = pendingOutput == null || !pendingOutput.hasRemaining();
            if (plainDone && channel.hasPendingWrites()) {
                // TLS 等：明文已交给通道但仍有未冲刷的密文
                channel.flushPendingWrites();
            }
            if (plainDone && !channel.hasPendingWrites()) {
                pendingOutput = null;
                if (sendfileChannel != null) {
                    flushSendfile(); // 头写完 → 零拷贝写文件体（可能停在部分写 → OP_WRITE）
                    return;
                }
                finishResponse();
            } else {
                channel.poller().interestOps(channel, SelectionKey.OP_WRITE);
            }
        } catch (IOException e) {
            cleanupSendfile();
            close(e);
        }
    }

    /**
     * Poller 线程：响应头已写完 → 写文件体。明文走 {@code FileChannel.transferTo} 零拷贝（sendfile）；
     * TLS 走固定 64 KiB 分块读 + SSLEngine wrap 写出（R6 S-05；堆占用有界，不再整文件入堆）。
     */
    private void flushSendfile() {
        FileChannel fc = sendfileChannel;
        if (fc == null) {
            finishResponse();
            return;
        }
        if (channel.isTls()) {
            flushFileBodyTls(fc);
        } else {
            flushFileBodyPlain(fc);
        }
    }

    /**
     * Poller 线程：明文文件体——用 {@code FileChannel.transferTo} 零拷贝写文件区间。
     * 部分写（返回 0，socket 写缓冲满）→ 等 OP_WRITE 再续传；文件被截断 → 主动关闭（避免永久挂起）。
     */
    private void flushFileBodyPlain(FileChannel fc) {
        try {
            java.nio.channels.SocketChannel socket = channel.socket();
            while (sendfileRemaining > 0) {
                long n = fc.transferTo(sendfilePosition, sendfileRemaining, socket);
                if (n <= 0) {
                    if (fc.size() <= sendfilePosition) {
                        // 文件在传输中被截断：无法补齐 Content-Length → 关闭连接，不让客户端空等
                        LOG.debug("connection {}: sendfile source truncated (pos={}, remaining={})",
                                id, sendfilePosition, sendfileRemaining);
                        cleanupSendfile();
                        close(null);
                        return;
                    }
                    break; // socket 写缓冲满 → OP_WRITE 续传
                }
                sendfilePosition += n;
                sendfileRemaining -= n;
                responseStarted = true;
                add(MetricNames.HTTP_SENDFILE_BYTES, n);
                add(MetricNames.HTTP_BYTES_SENT, n);
                lastActivityMs = System.currentTimeMillis();
            }
            if (sendfileRemaining <= 0) {
                cleanupSendfile();
                finishResponse();
            } else {
                channel.poller().interestOps(channel, SelectionKey.OP_WRITE);
            }
        } catch (IOException e) {
            cleanupSendfile();
            close(e);
        }
    }

    /**
     * R6 S-05（Major）：TLS HTTP/1.1 文件体分块流式写出。
     *
     * <p>TLS 下 sendfile 不可用（socket 是 SSLEngine 包装）。旧实现 {@code readFileBodyQuietly()} 把整个文件
     * 读入堆 byte[] 再交给 Http11ResponseWriter 拼包 → 单个 TLS 大文件静态下载即可 OOM（-Xmx128m / 80 MiB）。
     * 现从 FileChannel 按固定 {@link #FILE_STREAM_CHUNK_SIZE}（64 KiB）positional read 到复用缓冲，经
     * {@code channel.write}（SSLEngine wrap → 密文 netOut）写出；socket 写缓冲满 / 密文待冲刷时把未消费明文
     * 挂到 {@code pendingOutput} 并注册 OP_WRITE，由既有 {@code flushPending()} 状态机续写。Content-Length 已在
     * 头里按文件体长度声明（{@code serializeFileHeaders}），不改变 HTTP 语义（Range/offset/length 同样适用）。</p>
     */
    private void flushFileBodyTls(FileChannel fc) {
        ByteBuffer chunk = fileStreamChunk;
        if (chunk == null) {
            chunk = ByteBuffer.allocate(FILE_STREAM_CHUNK_SIZE);
            fileStreamChunk = chunk;
        }
        try {
            while (sendfileRemaining > 0) {
                // 防御：进入本方法时 flushPending 已确认无待写密文；若仍有则等 OP_WRITE，不读新块。
                if (channel.hasPendingWrites() && !channel.flushPendingWrites()) {
                    channel.poller().interestOps(channel, SelectionKey.OP_WRITE);
                    return;
                }
                chunk.clear();
                chunk.limit((int) Math.min(chunk.capacity(), sendfileRemaining));
                long pos = sendfilePosition;
                int read = 0;
                while (chunk.hasRemaining()) {
                    int n = fc.read(chunk, pos);
                    if (n < 0) {
                        break;
                    }
                    pos += n;
                    read += n;
                }
                if (read <= 0) {
                    // 文件在传输中被截断：无法补齐 Content-Length → 关闭连接，不让客户端空等（与明文 sendfile 一致）。
                    LOG.debug("connection {}: TLS file body source truncated (pos={}, remaining={})",
                            id, sendfilePosition, sendfileRemaining);
                    cleanupSendfile();
                    close(null);
                    return;
                }
                sendfilePosition += read;
                sendfileRemaining -= read;
                responseStarted = true;
                add(MetricNames.HTTP_BYTES_SENT, read);
                lastActivityMs = System.currentTimeMillis();
                chunk.flip();
                while (chunk.hasRemaining()) {
                    int n = channel.write(chunk);
                    if (n == 0) {
                        break;
                    }
                    lastActivityMs = System.currentTimeMillis();
                }
                if (chunk.hasRemaining()) {
                    // 明文未全部交给 TLS 引擎（密文 netOut 待冲刷）→ 余下明文挂 pendingOutput，OP_WRITE 续写。
                    pendingOutput = chunk;
                    channel.poller().interestOps(channel, SelectionKey.OP_WRITE);
                    return;
                }
                // 本块明文已全部 wrap：尝试冲刷密文；未清空 → OP_WRITE（下一轮 flushPending→flushSendfile 前再检查）。
                if (channel.hasPendingWrites() && !channel.flushPendingWrites()) {
                    channel.poller().interestOps(channel, SelectionKey.OP_WRITE);
                    return;
                }
            }
            cleanupSendfile();
            finishResponse();
        } catch (IOException e) {
            cleanupSendfile();
            close(e);
        }
    }

    /** 关闭 sendfile 文件通道（幂等）。 */
    private void cleanupSendfile() {
        FileChannel fc = sendfileChannel;
        sendfileChannel = null;
        sendfileRemaining = 0;
        sendfilePosition = 0;
        fileStreamChunk = null;
        if (fc != null) {
            try {
                fc.close();
            } catch (IOException ignored) {
                // 已关闭 / 通道异常：忽略
            }
        }
    }

    void onWritable() {
        if (state == ConnectionState.UPGRADED) {
            flushUpgraded();
            return;
        }
        if (h1Streaming) {
            // R4：HTTP/1.1 流式响应（状态维持 PROCESSING；写/读兴趣由 refreshProcessingInterestOps 合并）。
            pumpH1Streaming();
            return;
        }
        if (interimOutput != null) {
            try {
                while (interimOutput.hasRemaining()) {
                    if (channel.write(interimOutput) == 0) {
                        break;
                    }
                }
                boolean interimDone = !interimOutput.hasRemaining();
                boolean stillPending = !interimDone;
                if (interimDone) {
                    interimOutput = null;
                    // R9 F-08：必须看 flushPendingWrites() 的返回值（TLS 下 100 Continue 的密文可能仍未清空）；
                    // 旧实现忽略返回值，state=READING 时只设 OP_READ → 余下密文再也写不出去。
                    stillPending = channel.hasPendingWrites() && !channel.flushPendingWrites();
                }
                if (stillPending) {
                    // interim 部分写 / TLS 密文未清空：保留 OP_WRITE 续写（READING 时同时等读事件）。
                    int ops = SelectionKey.OP_WRITE
                            | (state == ConnectionState.READING ? SelectionKey.OP_READ : 0);
                    channel.poller().interestOps(channel, ops);
                } else {
                    channel.poller().interestOps(channel, interimCompletedInterestOps(state));
                }
            } catch (IOException e) {
                close(e);
            }
            return;
        }
        if (state == ConnectionState.WRITING) {
            flushPending();
        } else if (channel.hasPendingWrites()) {
            try {
                boolean cleared = channel.flushPendingWrites();
                if (!cleared) {
                    // R9 F-08：TLS 待写密文仍未清空 → 保留 OP_WRITE（不能被只读事件覆盖/遗忘）。
                    int ops = SelectionKey.OP_WRITE
                            | (state == ConnectionState.READING ? SelectionKey.OP_READ : 0);
                    channel.poller().interestOps(channel, ops);
                } else if (state == ConnectionState.READING) {
                    channel.poller().interestOps(channel, SelectionKey.OP_READ);
                }
            } catch (IOException e) {
                close(e);
            }
        }
    }

    private void finishResponse() {
        endTracking(); // 响应已完整写出：结束本次请求的 in-flight 计数
        responseReadyAtMs = 0;
        responseStarted = false;
        if (responseKeepAlive) {
            state = ConnectionState.KEEP_ALIVE;
            clearStreamingState(null); // 流式请求体状态清理（2026-12-26；keep-alive 复用连接）
            processor.reset();
            ByteBuffer buffer = readBuffer;
            if (buffer != null && buffer.hasRemaining()) {
                // 管线化残留字节：投递 Worker 立即解析下一请求
                dispatchParse();
            } else if (buffer != null) {
                buffer.compact(); // 读模式（空）→ 写模式
                state = ConnectionState.READING;
                channel.poller().interestOps(channel, SelectionKey.OP_READ);
            }
        } else {
            close(null);
        }
    }

    private void sendContinue() {
        if (interimOutput != null) {
            return;
        }
        ByteBuffer buffer = ByteBuffer.wrap(CONTINUE_BYTES);
        try {
            while (buffer.hasRemaining()) {
                if (channel.write(buffer) == 0) {
                    break;
                }
            }
            if (buffer.hasRemaining() || channel.hasPendingWrites()) {
                interimOutput = buffer;
                channel.poller().interestOps(channel, SelectionKey.OP_WRITE | SelectionKey.OP_READ);
            }
        } catch (IOException e) {
            close(e);
        }
    }

    private void sendErrorAndClose(HttpProtocolException exception) {
        if (h1Streaming) {
            // R4：已开始的 h1 流式响应不能再插入错误响应 → 直接关闭连接。
            close(exception);
            return;
        }
        LOG.debug("connection {}: protocol error {} ({})", id, exception.status(), exception.getMessage());
        try {
            HttpResponseMessage error = Http11ResponseWriter.errorResponse(exception.status());
            HttpVersion version = processor.message().version() == null
                    ? HttpVersion.HTTP_1_1 : processor.message().version();
            // 2026-12-26 R8 R6-HTTP-11（RFC 9110 §9.3.2）：HEAD 请求的错误响应不得带消息体（保留 Content-Length）。
            boolean headRequest = processor.message().method() == HttpMethod.HEAD;
            byte[] bytes = Http11ResponseWriter.serialize(error, version, false,
                    config.serverHeader(), headRequest, false);
            pendingOutput = ByteBuffer.wrap(bytes);
            responseKeepAlive = false;
            state = ConnectionState.WRITING;
            channel.poller().interestOps(channel, 0);
            flushPending();
        } catch (Throwable t) {
            close(exception);
        }
    }

    // ------------------------------------------------------------------
    // 关闭与超时
    // ------------------------------------------------------------------

    void close(Throwable cause) {
        ConnectionState current = state;
        if (current == ConnectionState.CLOSED || current == ConnectionState.CLOSING) {
            return;
        }
        state = ConnectionState.CLOSING;
        cleanupSendfile();
        Poller poller = channel.poller();
        if (poller != null) {
            poller.close(channel, cause);
        } else {
            channel.close();
        }
    }

    /** 由 NioEndpoint.onClose 调用（Poller 线程）：释放缓冲、置终止态。幂等。 */
    void onClosedCleanup() {
        closeTracking(); // 连接关闭：释放可能仍持有的 in-flight 计数（幂等）
        // 流式请求体：通知可能仍在阻塞读的 Servlet 线程（2026-12-26）
        clearStreamingState(new IOException("Connection closed"));
        // R4：h1 流式响应在途状态清理（幂等；已写字节不可回收，未写字节丢弃）
        h1Streaming = false;
        synchronized (h1StreamLock) {
            h1StreamQueue.clear();
            h1StreamCurrent = null;
            h1StreamEndQueued = false;
            h1StreamDispatchDone = false;
            h1StreamFailure = null;
        }
        UpgradeHandler handler = upgradeHandler;
        if (handler != null) {
            upgradeHandler = null;
            try {
                handler.onClose();
            } catch (Throwable t) {
                LOG.debug("upgrade handler onClose failed: {}", t.toString());
            }
        }
        cleanupSendfile();
        upgradedQueue.clear();
        upgradedCurrent = null;
        synchronized (upgradeQueueLock) {
            upgradedQueuedBytes = 0;
        }
        state = ConnectionState.CLOSED;
        if (disposed.compareAndSet(false, true)) {
            ByteBuffer buffer = readBuffer;
            readBuffer = null;
            if (buffer != null) {
                endpoint.transport().bufferPool().release(buffer);
            }
        }
    }

    /** 读取系统属性（long）；未设置/非法 → 默认值；<= 0 原样保留（= 禁用上限）。 */
    private static long longProperty(String name, long defaultValue) {
        try {
            String raw = System.getProperty(name);
            if (raw == null || raw.isBlank()) {
                return defaultValue;
            }
            return Long.parseLong(raw.trim());
        } catch (RuntimeException e) {
            return defaultValue;
        }
    }

    // ------------------------------------------------------------------
    // 协议升级（WebSocket 等；Phase 6 UpgradeProtocol SPI）
    // ------------------------------------------------------------------

    /** Worker 线程：按注册顺序询问升级协议；返回处理器表示接管成功。 */
    private UpgradeHandler tryUpgrade(ConnectorRequest request) {
        List<UpgradeProtocol> protocols = endpoint.upgradeProtocols();
        if (protocols == null || protocols.isEmpty()) {
            return null;
        }
        for (UpgradeProtocol protocol : protocols) {
            try {
                if (protocol.accepts(request.message().headers())) {
                    UpgradeHandler handler = protocol.newHandler(new UpgradeConnectionImpl(), request);
                    if (handler != null) {
                        return handler;
                    }
                }
            } catch (Throwable t) {
                LOG.warn("Upgrade protocol [{}] failed: {}", protocol.name(), t.toString());
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 延迟升级（适配器处理期间接管连接：Servlet 3.1 upgrade / WebSocket 程序化升级）
    // ------------------------------------------------------------------

    /** 是否已由适配器在请求处理中发起延迟升级（一旦为 true 不再写正常 HTTP 响应）。 */
    boolean deferredUpgradeRequested() {
        return deferredUpgradeRequested;
    }

    /**
     * Worker 线程：请求处理期间接管当前连接（调用方：Servlet 请求的 {@code upgrade()} 或
     * {@code WsServerContainer.upgradeHttpToWebSocket}）。
     *
     * <p>仅在请求已完整解析（state=PROCESSING）且尚未升级时成功：创建写侧视图，调用
     * {@code factory.create(connection)} 得到处理器；把 {@code prelude}（如 101 响应）先入队，
     * 再向 Poller 投递 {@code startUpgraded}（读取已缓冲的请求后剩余字节 → onUpgrade）。</p>
     *
     * @return 连接写侧视图；null 表示不可升级（已升级 / 状态不符 / 工厂失败）
     */
    UpgradeConnection deferredUpgrade(RequestUpgrade.UpgradeHandlerFactory factory, ByteBuffer prelude) {
        if (factory == null) {
            return null;
        }
        synchronized (deferredUpgradeLock) {
            if (state != ConnectionState.PROCESSING || upgradeHandler != null || deferredUpgradeRequested) {
                return null;
            }
            UpgradeConnectionImpl connection = new UpgradeConnectionImpl();
            UpgradeHandler handler;
            try {
                handler = factory.create(connection);
            } catch (Throwable t) {
                LOG.warn("connection {}: deferred upgrade handler factory failed: {}", id, t.toString());
                return null;
            }
            if (handler == null) {
                return null;
            }
            // 先置标志：适配器返回后 dispatchRequestOnWorker 据此跳过正常 HTTP 响应写回
            deferredUpgradeRequested = true;
            upgradeHandler = handler;
            state = ConnectionState.UPGRADED;
            if (prelude != null && prelude.hasRemaining()) {
                enqueueUpgraded(prelude);
            }
            channel.poller().addEvent(() -> startUpgraded(handler));
            return connection;
        }
    }

    /** Poller 线程：升级交接 → 把请求之后的剩余字节交给协议处理器。 */
    private void startUpgraded(UpgradeHandler handler) {
        try {
            ByteBuffer initial = ByteBuffer.allocate(0);
            ByteBuffer buffer = readBuffer;
            if (buffer != null && buffer.hasRemaining()) {
                byte[] rest = new byte[buffer.remaining()];
                buffer.get(rest);
                initial = ByteBuffer.wrap(rest);
            }
            handler.onUpgrade(initial);
            upgradeReady = true;
            flushUpgraded();
        } catch (Throwable t) {
            LOG.warn("Upgrade handler failed to start: {}", t.toString());
            close(t);
        }
    }

    private void onReadableUpgraded() {
        UpgradeHandler handler = upgradeHandler;
        ByteBuffer buffer = readBuffer;
        if (handler == null || buffer == null) {
            return;
        }
        try {
            buffer.clear();
            int n = channel.read(buffer);
            if (n < 0) {
                close(null);
                return;
            }
            if (n == 0) {
                return;
            }
            lastActivityMs = System.currentTimeMillis();
            buffer.flip();
            byte[] data = new byte[n];
            buffer.get(data);
            handler.onData(ByteBuffer.wrap(data));
        } catch (IOException e) {
            close(e);
        } catch (Throwable t) {
            LOG.warn("Upgrade handler error: {}", t.toString());
            close(t);
        }
    }

    /**
     * 任意线程：协议发送原始字节（复制后入队，由 Poller 线程写出）。
     *
     * @return true = 已入队；false = 因既有积压已达上限而拒绝（连接已关闭；调用方应向上报错）
     */
    boolean enqueueUpgraded(ByteBuffer data) {
        return enqueueUpgraded(data, true);
    }

    /**
     * R8-CONN-01（Major）：h2 帧专用入队路径。与 h1 Upgrade 共用同一 upgradedQueue / flushUpgraded / 写状态机，
     * 但**不受** {@code owc.upgrade.maxOutboundBytes}（h1 Upgrade 4 MiB 积压上限）约束——否则大窗口客户端
     * （INITIAL_WINDOW_SIZE 8 MiB+）下载 >4 MiB h2 文件/大响应时，一次 flush 入队的 DATA 帧会触发该上限被
     * 误杀（EOF 截断）。h2 背压仍由流控窗口 + {@code owc.http2.writeQueueLimitBytes}/{@code maxResponseBodyBytes}
     * 负责；另以宽裕的 {@code owc.http2.maxOutboundQueueBytes}（默认 64 MiB）作为极端积压的堆兜底。
     * 连接 CLOSED/CLOSING 时返回 false 且不入队（h2 调用方忽略返回值，保持原丢弃语义）。
     */
    boolean enqueueH2Frame(ByteBuffer data) {
        return enqueueUpgraded(data, false);
    }

    private boolean enqueueUpgraded(ByteBuffer data, boolean enforceUpgradeLimit) {
        if (data == null || !data.hasRemaining()) {
            return true;
        }
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        boolean rejected = false;
        long backlog = 0;
        long limit = enforceUpgradeLimit ? upgradeMaxOutboundBytes : h2MaxOutboundBytes;
        synchronized (upgradeQueueLock) {
            if (state == ConnectionState.CLOSED || state == ConnectionState.CLOSING) {
                return false;
            }
            // R6 S-06 + R7-CONN-01：出站队列必须有界（防慢客户端把堆写爆），但上限约束的是「既有积压」而非
            // 单条消息：合法大消息（如 WS 一条 5 MiB 单次 send）或从空积压开始的快速突发不应被误杀；仅当已排队
            // 积压已达上限时拒绝后续发送。也不再清空已入队字节（尤其 101 握手 prelude）——只拒绝新消息并关闭。
            backlog = upgradedQueuedBytes;
            if (limit > 0 && backlog >= limit) {
                rejected = true;
            } else {
                upgradedQueuedBytes = backlog + bytes.length;
                upgradedQueue.add(bytes);
            }
        }
        if (rejected) {
            if (enforceUpgradeLimit) {
                LOG.warn("connection {}: upgraded outbound backlog {} bytes already at limit {}; rejecting send",
                        id, backlog, upgradeMaxOutboundBytes);
                close(new IOException("Upgraded connection outbound queue limit exceeded"));
            } else {
                LOG.warn("connection {}: HTTP/2 outbound backlog {} bytes reached safety limit {}; closing connection",
                        id, backlog, h2MaxOutboundBytes);
                close(new IOException("HTTP/2 outbound queue limit exceeded"));
            }
            return false;
        }
        Poller poller = channel.poller();
        if (poller != null) {
            if (poller.isPollerThread()) {
                // 已在 Poller 线程（例如端点 @OnMessage 内同步 sendText）：事件队列要等当前回调返回
                // 才会被 drain，若回调阻塞（TCK setTimeout1 的 Thread.sleep）已入队帧会延迟到返回后
                // 才写出。这里直接同步冲刷，保证回调内的发送立即到达对端；其它情况仍投递事件。
                flushUpgraded();
            } else {
                poller.addEvent(this::flushUpgraded);
            }
        }
        return true;
    }

    /** Poller 线程：冲刷升级后的待写字节（含 TLS 待写密文），并维护 interestOps。 */
    private void flushUpgraded() {
        try {
            while (true) {
                while (true) {
                    ByteBuffer cur = upgradedCurrent;
                    if (cur == null || !cur.hasRemaining()) {
                        byte[] next = upgradedQueue.poll();
                        if (next == null) {
                            upgradedCurrent = null;
                            break;
                        }
                        cur = ByteBuffer.wrap(next);
                        upgradedCurrent = cur;
                    }
                    int n = channel.write(cur);
                    if (n == 0) {
                        break;
                    }
                    synchronized (upgradeQueueLock) {
                        upgradedQueuedBytes = Math.max(0, upgradedQueuedBytes - n);
                    }
                    lastActivityMs = System.currentTimeMillis();
                }
                boolean pending = (upgradedCurrent != null && upgradedCurrent.hasRemaining())
                        || channel.hasPendingWrites();
                if (pending && (upgradedCurrent == null || !upgradedCurrent.hasRemaining())) {
                    channel.flushPendingWrites();
                    pending = channel.hasPendingWrites();
                }
                if (pending) {
                    channel.poller().interestOps(channel, SelectionKey.OP_READ | SelectionKey.OP_WRITE);
                    return;
                }
                if (upgradedQueue.isEmpty()) {
                    if (closeAfterFlush) {
                        close(null);
                        return;
                    }
                    channel.poller().interestOps(channel, SelectionKey.OP_READ);
                    return;
                }
                // 队列仍有待写数据（上一轮因 TLS 待写而中断）→ 继续循环
            }
        } catch (IOException e) {
            close(e);
        }
    }

    /** 协议错误后：已入队的帧（如 GOAWAY）冲刷完再关闭连接（Poller 线程执行 close）。 */
    void closeAfterFlush() {
        closeAfterFlush = true;
        Poller poller = channel.poller();
        if (poller != null) {
            poller.addEvent(this::flushUpgraded);
        } else {
            flushUpgraded();
        }
    }

    /** 升级协议（HTTP/2）是否还有未写出的字节（Poller 线程读；供空闲超时判定）。 */
    boolean hasPendingUpgradedOutput() {
        return !upgradedQueue.isEmpty()
                || (upgradedCurrent != null && upgradedCurrent.hasRemaining())
                || channel.hasPendingWrites();
    }

    /** UpgradeConnection 实现：协议实现经此发送 / 关闭。 */
    private final class UpgradeConnectionImpl implements UpgradeConnection {
        @Override
        public Connection connection() {
            return NioConnection.this;
        }

        @Override
        public void send(ByteBuffer data) {
            if (!enqueueUpgraded(data)) {
                // WS/升级应用侧得到明确错误（IOException 语义）。区分真实原因：连接已关闭/正在关闭 ≠ 队列积压超限。
                // 注：接口 send 未声明受检 IOException（兼容既有调用方），故以 UncheckedIOException 表达；h2 帧走
                // enqueueH2Frame 独立路径（不受本上限约束），调用方忽略返回值。
                ConnectionState s = state;
                if (s == ConnectionState.CLOSED || s == ConnectionState.CLOSING) {
                    throw new UncheckedIOException(new IOException("Upgraded connection is closed"));
                }
                throw new UncheckedIOException(new IOException("Upgraded connection outbound queue limit exceeded"));
            }
        }

        @Override
        public void close() {
            NioConnection.this.close(null);
        }
    }

    // ------------------------------------------------------------------
    // 指标计数（可选；registry 为 null 时为空操作）
    // ------------------------------------------------------------------

    private void count(String name) {
        MetricsRegistry m = endpoint.metrics();
        if (m != null) {
            m.counter(name).increment();
        }
    }

    private void add(String name, long delta) {
        MetricsRegistry m = endpoint.metrics();
        if (m != null) {
            m.counter(name).add(delta);
        }
    }

    /** 超时清扫（Scheduler 线程定期调用）。 */
    void checkTimeout(long now) {
        long idle = now - lastActivityMs;
        ConnectionState current = state;
        if (current == ConnectionState.KEEP_ALIVE) {
            if (config.keepAliveTimeoutMs() > 0 && idle > config.keepAliveTimeoutMs()) {
                close(new IOException("Keep-alive timeout after " + idle + " ms"));
            }
        } else if (current == ConnectionState.READING) {
            // R6 F-02（Major）：READING 既覆盖「新连接首包」也覆盖「keep-alive 响应后等待下一请求」。
            // 旧实现一律按 connectionTimeoutMs 计 → keepAliveTimeoutMs 对空闲 keep-alive 失效
            // （connectionTimeoutMs=0 时永不回收）。按语义区分：
            //   - 请求进行中（已收到部分请求数据）→ headerTimeoutMs；
            //   - 已有请求完成（requestCount>0）且当前无进行中请求 → keepAliveTimeoutMs（空闲 keep-alive）；
            //   - 尚无任何请求（requestCount==0）→ connectionTimeoutMs（首包到达时限）。
            long limit;
            if (processor.isInProgress()) {
                limit = config.headerTimeoutMs();
            } else if (requestCount > 0) {
                limit = config.keepAliveTimeoutMs();
            } else {
                limit = config.connectionTimeoutMs();
            }
            if (limit > 0 && idle > limit) {
                close(new IOException("Read timeout after " + idle + " ms"));
            }
        } else if (current == ConnectionState.PROCESSING && streamingBody == null) {
            // R6 F-04 兜底：响应已就绪但 Poller 写回失败/未执行 → 不得永久停在 PROCESSING（无响应、无超时、
            // inFlight 泄漏）。以 writeTimeoutMs 为界回收；只从「响应就绪」起算，不误杀慢应用处理。
            long readyAt = responseReadyAtMs;
            if (readyAt > 0 && config.writeTimeoutMs() > 0 && now - readyAt > config.writeTimeoutMs()) {
                close(new IOException("Response write-back timeout after " + (now - readyAt) + " ms"));
            }
        } else if (current == ConnectionState.PROCESSING && streamingBody != null
                && !streamingDone && !streamingAborted) {
            // 流式请求体接收期间的慢速/停滞超时（与 READING 期间读 body 的 headerTimeout 同语义；2026-12-26）
            long limit = config.headerTimeoutMs();
            if (limit > 0 && idle > limit) {
                close(new IOException("Streaming request body read timeout after " + idle + " ms"));
            }
        } else if (current == ConnectionState.WRITING) {
            if (config.writeTimeoutMs() > 0 && idle > config.writeTimeoutMs()) {
                close(new IOException("Write timeout after " + idle + " ms"));
            }
        } else if (current == ConnectionState.UPGRADED) {
            // HTTP/2 连接空闲超时（2026-12-26）：HTTP/1.1 的 keep-alive 清扫不覆盖 UPGRADED 连接，
            // 这里只针对 Http2Handler；WebSocket 等其它升级协议仍由其自身心跳/空闲机制管理。
            UpgradeHandler handler = upgradeHandler;
            if (handler instanceof Http2Handler h2) {
                Poller poller = channel.poller();
                // HTTP/2 流级读超时（2026-12-26）：半开请求流无入站进展 → RST_STREAM(CANCEL)（跳过 WS 隧道）
                if (config.http2StreamReadTimeoutMs() > 0 && h2.hasHalfOpenStreams()) {
                    if (poller != null) {
                        poller.addEvent(h2::checkStreamReadTimeouts);
                    } else {
                        h2.checkStreamReadTimeouts();
                    }
                }
                if (config.http2IdleTimeoutMs() > 0
                        && idle >= config.http2IdleTimeoutMs() && h2.activeStreams() == 0) {
                    // 判定与 GOAWAY/关闭都在 Poller 线程串行执行（与帧解析互斥），避免与刚到达的 HEADERS 竞态。
                    if (poller != null) {
                        poller.addEvent(h2::checkIdleTimeout);
                    } else {
                        h2.checkIdleTimeout();
                    }
                }
            }
        }
    }
}
