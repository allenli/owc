package com.openweb.owc.connector;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.concurrent.RejectedExecutionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.connector.http2.Hpack;
import com.openweb.owc.http.Http11RequestParser;
import com.openweb.owc.http.HttpDate;
import com.openweb.owc.http.HttpHeaders;
import com.openweb.owc.http.HttpMethod;
import com.openweb.owc.http.HttpProtocolException;
import com.openweb.owc.http.HttpRequestMessage;
import com.openweb.owc.http.HttpResponseMessage;
import com.openweb.owc.http.HttpStatus;
import com.openweb.owc.http.HttpTrailers;
import com.openweb.owc.http.HttpVersion;
import com.openweb.owc.monitor.MetricNames;
import com.openweb.owc.monitor.MetricsRegistry;

/**
 * HTTP/2 服务端连接处理器（RFC 9113；h2c prior knowledge / h2c Upgrade / TLS ALPN "h2"）。
 *
 * <p>由 {@link NioConnection} 在进入 HTTP/2 模式后作为 {@link UpgradeHandler} 接管：
 * 读回调（{@link #onData}）运行在 Poller 线程，负责帧解析、HPACK 解码、流控与派发；
 * 业务执行投递到 Worker 池（{@link NioEndpoint#workerPool()}），响应帧经
 * {@link UpgradeConnection#send(ByteBuffer)} 入队，由 Poller 线程串行写回（TLS 同路径）。</p>
 *
 * <p>实现范围：SETTINGS / HEADERS(+CONTINUATION) / DATA / WINDOW_UPDATE / PING / RST_STREAM /
 * GOAWAY / PRIORITY(忽略)；<b>2026-12-27 服务端推送（RFC 9113 §8.4）</b>：Servlet 6.0
 * {@code PushBuilder.push()} 经 {@link ConnectorRequest.PushHandler} 进入 {@link #pushStream}，在父流上
 * 发送 PUSH_PROMISE、分配偶数推送流号并创建新 {@link Stream} 走同一容器管线（DefaultServlet 等），
 * 响应以独立流 HEADERS/DATA 写回；不做扩展协议（RFC 8441 扩展 CONNECT 除外）、不做 priority 调度。
 * 每个请求体仍全量缓冲（受 {@code maxRequestBodySize} 约束，超限回 413）；响应默认经
 * {@link ConnectorResponse} 缓冲后以 HEADERS + DATA 帧发送；<b>2026-12-26 应用层流式响应</b>：
 * 应用 {@code flush()} / 响应缓冲写满时先发 HEADERS，之后增量 DATA（{@link #flushStreamingLocked}）。</p>
 */
final class Http2Handler implements UpgradeHandler {

    private static final Logger LOG = LoggerFactory.getLogger(Http2Handler.class);

    // ---- 帧类型 ----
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
    // ---- 标志 ----
    static final int FLAG_END_STREAM = 0x1;
    static final int FLAG_ACK = 0x1;
    static final int FLAG_END_HEADERS = 0x4;
    static final int FLAG_PADDED = 0x8;
    static final int FLAG_PRIORITY = 0x20;
    // ---- 错误码 ----
    static final int NO_ERROR = 0x0;
    static final int PROTOCOL_ERROR = 0x1;
    static final int INTERNAL_ERROR = 0x2;
    static final int FLOW_CONTROL_ERROR = 0x3;
    static final int SETTINGS_TIMEOUT = 0x4;
    static final int STREAM_CLOSED = 0x5;
    static final int FRAME_SIZE_ERROR = 0x6;
    static final int REFUSED_STREAM = 0x7;
    static final int CANCEL = 0x8;
    static final int COMPRESSION_ERROR = 0x9;
    static final int CONNECT_ERROR = 0xa;
    static final int ENHANCE_YOUR_CALM = 0xb;
    static final int INADEQUATE_SECURITY = 0xc;
    static final int HTTP_1_1_REQUIRED = 0xd;

    static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);
    static final int DEFAULT_MAX_FRAME_SIZE = 16384;
    static final int DEFAULT_INITIAL_WINDOW = 65535;
    static final int MAX_CONCURRENT_STREAMS = 128;
    /** SETTINGS 标识：MAX_CONCURRENT_STREAMS / MAX_HEADER_LIST_SIZE（2026-12-26 起均可配并发出）。 */
    static final int SETTINGS_MAX_CONCURRENT_STREAMS = 0x3;
    static final int SETTINGS_MAX_HEADER_LIST_SIZE = 0x6;
    /**
     * 2026-12-27 R7 SR4-02：客户端未发送 SETTINGS_MAX_CONCURRENT_STREAMS 时，服务端推送采用的保守并发上限
     * （RFC 9113 §6.5.2 初始值无限制；取 RFC 推荐最小值 100，避免无上限推送流表膨胀；客户端显式设置时以客户端为准）。
     */
    static final int DEFAULT_PEER_MAX_CONCURRENT_STREAMS = 100;
    /** 每连接服务端推送流总数硬上限（系统属性；默认 32；<=0 = 不限）——防应用循环 push 无界放大流表/队列。 */
    static final String MAX_PUSH_STREAMS_PROPERTY = "owc.http2.maxPushStreamsPerConnection";
    static final int DEFAULT_MAX_PUSH_STREAMS = 32;
    /** RFC 8441 §3：SETTINGS_ENABLE_CONNECT_PROTOCOL（0x8）；服务端宣告 = 1 表示支持扩展 CONNECT。 */
    static final int SETTINGS_ENABLE_CONNECT_PROTOCOL = 0x8;
    /** 压缩头块累计缓冲硬上限（字节）；防止 CONTINUATION 无限拼接放大内存（超限 → 连接错误 ENHANCE_YOUR_CALM）。 */
    private static final int MIN_MAX_HEADER_BLOCK_BYTES = 65536;
    /**
     * 2026-12-26 R6 审查 H7（Major）：RFC 8441 扩展 CONNECT 握手完成前到达的 DATA 缓冲硬上限（256 KiB）。
     * 对端初始流窗仅 65535；合规客户端在未收到 WINDOW_UPDATE 前不可能超过此上限；超限（无视流控）→
     * RST_STREAM(FLOW_CONTROL_ERROR)，避免 tunnelInbound 无界增长。
     */
    private static final long TUNNEL_PRE_HANDSHAKE_MAX_BYTES = 256L * 1024;

    // ---- h2 写侧保护（2026-12-26 P2-4；系统属性，不新增 server.json 键 / 不改 ConnectorConfig） ----
    /** h2 单流响应体字节上限（系统属性；默认 64 MiB；<= 0 = 不限）。超限 → RST_STREAM(INTERNAL_ERROR)。 */
    static final String MAX_RESPONSE_BODY_PROPERTY = "owc.http2.maxResponseBodyBytes";
    static final long DEFAULT_MAX_RESPONSE_BODY_BYTES = 64L * 1024 * 1024;
    /** h2 流式响应写侧待发队列上限（系统属性；默认 4 MiB；<= 0 = 不限）。超限 → RST_STREAM(INTERNAL_ERROR)。 */
    static final String WRITE_QUEUE_LIMIT_PROPERTY = "owc.http2.writeQueueLimitBytes";
    static final long DEFAULT_WRITE_QUEUE_LIMIT_BYTES = 4L * 1024 * 1024;

    private static final String[] CONNECTION_SPECIFIC = {
            "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade",
            "http2-settings"
    };

    private final NioConnection connection;
    private final NioEndpoint endpoint;
    private final ConnectorConfig config;
    private final boolean h2cUpgrade;
    private final HttpRequestMessage upgradeRequest;
    /**
     * 2026-12-26 R8 R6-HTTP-13：h2c Upgrade 的 HTTP2-Settings 是否已在发出 101 之前校验并应用
     * （{@link NioConnection} 调 {@link #validateUpgradeSettingsBefore101()}；onUpgrade 不重复应用）。
     */
    private boolean upgradeSettingsApplied;
    private final Hpack.Decoder hpackDecoder = new Hpack.Decoder();
    private final Hpack.Encoder hpackEncoder = new Hpack.Encoder();
    /** 单流响应体上限（字节；<=0 不限；构造时读取系统属性，测试在启动 server 前设置）。 */
    private final long maxResponseBodyBytes;
    /** 流式响应窗口不足时的待发队列上限（字节；<=0 不限）。 */
    private final long writeQueueLimitBytes;

    // ---- 入站缓冲（Poller 线程） ----
    private byte[] in = new byte[8192];
    private int inLen;
    private boolean prefaceDone;

    // ---- 头块拼接（Poller 线程） ----
    private int pendingHeaderStream = -1;
    private ByteArrayOutputStream pendingHeaderBlock;
    private boolean pendingHeaderEndStream;

    // ---- 流 ----
    private final ConcurrentHashMap<Integer, Stream> streams = new ConcurrentHashMap<>();
    private int lastStreamId;
    private volatile boolean goawayReceived;
    private volatile boolean closed;
    private volatile boolean goawaySent;
    /** 客户端 SETTINGS_ENABLE_CONNECT_PROTOCOL 最近值（RFC 8441 §3；0/1；仅记录/诊断）。 */
    private volatile int peerEnableConnectProtocol;
    /** 客户端 SETTINGS_ENABLE_PUSH 最近值（RFC 9113 §6.5.2；默认 1 = 允许服务端推送；0 → 拒绝 PUSH_PROMISE）。 */
    private volatile boolean peerEnablePush = true;
    /** 下一条服务端发起的推送流号（偶数 2,4,6…；flowLock 保护；JDK HttpClient 要求严格连续递增）。 */
    private int nextPushStreamId = 2;
    /** 已分配的最大推送流号（用于 isIdleStream 判断偶数流是否已非 idle；volatile 供 Poller 读）。 */
    private volatile int maxPushedStreamId;
    /**
     * 客户端 SETTINGS_MAX_CONCURRENT_STREAMS（RFC 9113 §5.1.2/§6.5.2：限制本端可发起的流 = 服务端推送流）；
     * 未收到时取 {@link #DEFAULT_PEER_MAX_CONCURRENT_STREAMS}。flowLock 保护（SETTINGS 与 pushStream 都在锁内读写）。
     */
    private int peerMaxConcurrentStreams = DEFAULT_PEER_MAX_CONCURRENT_STREAMS;
    /** 本连接已创建的推送流总数（flowLock 保护；受 maxPushStreamsPerConnection 限制）。 */
    private int pushStreamsCreated;
    /** 每连接推送流总数上限（构造时读系统属性；<=0 = 不限）。 */
    private final int maxPushStreamsPerConnection;

    // ---- 出站流控（flowLock 保护；MAX_FRAME_SIZE 为 volatile 供 Worker 读） ----
    private final Object flowLock = new Object();
    /**
     * 2026-12-26 R6 审查 H3（Major）：连接级帧发送互斥。HEADERS 的多个帧（HEADERS + CONTINUATION）
     * 必须连续发出，不能被其它流的帧插入（RFC 9113 §6.2/§6.10；旧实现各 Worker 各自 sendHeaderBlock
     * 不在锁内 → 40KB 头并发时交错 → 客户端 PROTOCOL_ERROR）。锁序：flowLock → frameLock（禁止反向）。
     */
    private final Object frameLock = new Object();
    private long connSendWindow = DEFAULT_INITIAL_WINDOW;
    private int peerInitialWindow = DEFAULT_INITIAL_WINDOW;
    private volatile int peerMaxFrameSize = DEFAULT_MAX_FRAME_SIZE;

    Http2Handler(NioConnection connection, NioEndpoint endpoint, boolean h2cUpgrade,
                 HttpRequestMessage upgradeRequest) {
        this.connection = connection;
        this.endpoint = endpoint;
        this.config = endpoint.config();
        this.h2cUpgrade = h2cUpgrade;
        this.upgradeRequest = upgradeRequest;
        this.maxResponseBodyBytes = longProperty(MAX_RESPONSE_BODY_PROPERTY, DEFAULT_MAX_RESPONSE_BODY_BYTES);
        this.writeQueueLimitBytes = longProperty(WRITE_QUEUE_LIMIT_PROPERTY, DEFAULT_WRITE_QUEUE_LIMIT_BYTES);
        long maxPush = longProperty(MAX_PUSH_STREAMS_PROPERTY, DEFAULT_MAX_PUSH_STREAMS);
        this.maxPushStreamsPerConnection = maxPush > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) maxPush;
    }

    /** 读取系统属性（long）；未设置/非法 → 默认值；<=0 原样保留（= 禁用）。 */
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

    // ==================================================================
    // 内部异常
    // ==================================================================

    private static final class ConnError extends RuntimeException {
        final int code;

        ConnError(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private static final class StreamError extends RuntimeException {
        final int code;

        StreamError(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** 流式响应的待发字节块（带读取偏移：窗口不足时只复制本帧片段，避免大块反复整块复制）。 */
    private static final class PendingChunk {
        final byte[] data;
        int offset;

        PendingChunk(byte[] data) {
            this.data = data;
        }

        int remaining() {
            return data.length - offset;
        }
    }

    static final class Stream {
        final int id;
        final HttpRequestMessage message;
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        volatile boolean remoteClosed;
        volatile boolean dispatched;
        volatile boolean cancelled;
        volatile boolean responseDone;
        // 出站流控状态（flowLock 保护）
        long sendWindow = DEFAULT_INITIAL_WINDOW;
        byte[] pendingBody;
        /** 文件体（sendfile；2026-12-26）：HTTP/2 按流控窗口分块读文件发 DATA，不整文件入内存。 */
        Path pendingFile;
        FileChannel pendingFileChannel;
        long pendingFileOffset;
        long pendingFileLength;
        long pendingOffset;
        // ---- 应用层流式响应（2026-12-26；flowLock 保护） ----
        /** 是否已进入流式响应（HEADERS 已发；后续 flush 仅追加 DATA，由 flushStreamingLocked 发送）。 */
        boolean streaming;
        /** 应用已结束响应：待发队列排空后以 END_STREAM 收尾。 */
        boolean streamEndRequested;
        /** 流式待发字节块（flush 增量入队；受连接/流窗口与 peer MAX_FRAME_SIZE 约束）。 */
        final ArrayDeque<PendingChunk> streamChunks = new ArrayDeque<>();
        /** 流式已发送的响应体字节数（指标/诊断）。 */
        long sentBodyBytes;
        /** 流式待发队列（streamChunks）中尚未发送的字节数（flowLock 保护；写侧背压上限判定用）。 */
        long queuedBodyBytes;
        /** 流式响应声明的 content-length（-1 = 未声明；flowLock 保护；与实际字节不一致 → RST）。 */
        long declaredContentLength = -1;
        // ---- 流级读超时（2026-12-26；Poller 写 / Scheduler 读） ----
        /** 最近一次该流入站进展（建流 / 收到 DATA）时间戳；仅半开请求流（!remoteClosed）参与读超时。 */
        volatile long lastInboundActivityMs;
        // ---- 请求体流式（2026-12-26 第三轮 D；除注明外由 Poller 线程读写） ----
        /** 流式请求体（null = 既有全量缓冲路径；非 null 时在 HEADERS 后即派发，DATA 经有界队列边收边喂）。 */
        volatile StreamingRequestBody requestBody;
        /** 声明请求体长度（Content-Length；-1 = 未声明）——流式路径一致性校验用。 */
        long declaredRequestLength = -1;
        /** 流式请求体已收到字节数 / 已归还流级窗口字节数（Poller 线程）。 */
        long requestBytesReceived;
        long requestWindowAcked;
        // ---- 请求/响应 trailers（2026-12-26 第三轮 E） ----
        /** 请求 trailers（h2 尾随 HEADERS；不可变 map；无 → 空 map）；volatile 供 Worker 延迟读取。 */
        volatile Map<String, String> trailerFields = Map.of();
        /** 请求 trailers 是否就绪（流式请求体建流时为 false，END_STREAM / 尾随 HEADERS 后为 true；其它路径默认 true）。 */
        volatile boolean trailerFieldsReady = true;
        /** 响应 trailers（已校验、小写、不可变；空 = 无）；由响应写回路径在发送前设置，收尾时以 trailing HEADERS 发出。 */
        volatile Map<String, String> responseTrailers = Map.of();
        // ---- RFC 8441 扩展 CONNECT 隧道（WebSocket over HTTP/2） ----
        volatile boolean tunnel;
        volatile String tunnelProtocol;
        volatile boolean tunnelAccepted;
        volatile boolean tunnelReady;
        volatile boolean tunnelEndQueued;
        volatile boolean tunnelEndSent;
        volatile UpgradeHandler tunnelHandler;
        /**
         * R6 F-06：tunnel handler 的 {@code onClose} 至多触发一次（无论经 onClose / RST / abortStream /
         * deliverTunnelEnd / attachTunnel 失败中哪条路径先到达）。
         */
        final AtomicBoolean tunnelHandlerClosed = new AtomicBoolean();
        /** 握手完成前到达的入站 DATA 字节（Poller 线程写；attach 时消费）。 */
        final ByteArrayOutputStream tunnelInbound = new ByteArrayOutputStream();
        /** 握手前已缓冲但尚未归还流级窗口的 flow 字节（含 padding；仅 Poller 线程/attach 使用；H7）。 */
        long tunnelInboundFlowBytes;
        /** 待发出的 WS 帧字节（flowLock 保护）；出站受连接/流窗口与 peer MAX_FRAME_SIZE 约束。 */
        final ArrayDeque<byte[]> tunnelOutbound = new ArrayDeque<>();
        int tunnelOutOffset;
        long tunnelOutQueued;

        Stream(int id, HttpRequestMessage message) {
            this.id = id;
            this.message = message;
            this.lastInboundActivityMs = System.currentTimeMillis();
        }
    }

    // ==================================================================
    // UpgradeHandler 回调
    // ==================================================================

    @Override
    public void onUpgrade(ByteBuffer initialData) {
        try {
            if (h2cUpgrade) {
                // RFC 7540 §3.2：101 响应 → 服务端连接前言（SETTINGS）→ 之后是 HTTP/2 帧
                sendRaw("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: h2c\r\n\r\n"
                        .getBytes(StandardCharsets.ISO_8859_1));
                // R8 R6-HTTP-13：settings 已在发 101 之前校验并应用（非法 → 400，绝不发 101）；兜底兼容直接调用。
                if (!upgradeSettingsApplied) {
                    applyUpgradeSettings(upgradeRequest);
                }
                sendServerSettings();
                startUpgradeStream1();
            } else {
                sendServerSettings();
            }
            if (initialData != null && initialData.hasRemaining()) {
                byte[] bytes = new byte[initialData.remaining()];
                initialData.get(bytes);
                onData(ByteBuffer.wrap(bytes));
            }
        } catch (ConnError e) {
            connectionError(e.code, e.getMessage());
        } catch (Throwable t) {
            LOG.warn("connection {}: HTTP/2 upgrade failed: {}", connection.id(), t.toString());
            connectionError(INTERNAL_ERROR, "HTTP/2 startup failed");
        }
    }

    @Override
    public void onData(ByteBuffer data) {
        if (closed) {
            return;
        }
        try {
            append(data);
            if (!prefaceDone) {
                int cmp = Math.min(inLen, PREFACE.length);
                for (int i = 0; i < cmp; i++) {
                    if (in[i] != PREFACE[i]) {
                        throw new ConnError(PROTOCOL_ERROR, "invalid HTTP/2 client preface");
                    }
                }
                if (inLen < PREFACE.length) {
                    return; // 等待完整前言
                }
                consume(PREFACE.length);
                prefaceDone = true;
            }
            parseFrames();
        } catch (ConnError e) {
            connectionError(e.code, e.getMessage());
        } catch (Throwable t) {
            LOG.warn("connection {}: HTTP/2 processing failed: {}", connection.id(), t.toString());
            connectionError(INTERNAL_ERROR, "HTTP/2 processing failed");
        }
    }

    @Override
    public void onClose() {
        closed = true;
        for (Stream s : streams.values()) {
            s.cancelled = true;
            closePendingFile(s);
            // 流式请求体：连接关闭 → 唤醒阻塞在 InputStream.read 的 Worker（收到 IOException），避免泄漏线程
            StreamingRequestBody body = s.requestBody;
            if (body != null) {
                body.fail(new IOException("HTTP/2 connection closed"));
            }
            if (s.tunnel && s.tunnelHandler != null) {
                safeCloseTunnelHandler(s);
            }
        }
        streams.clear();
    }

    // ==================================================================
    // 入站缓冲 / 帧循环（Poller 线程）
    // ==================================================================

    private void append(ByteBuffer data) {
        int n = data.remaining();
        if (n <= 0) {
            return;
        }
        if (inLen + n > in.length) {
            in = Arrays.copyOf(in, Math.max(in.length * 2, inLen + n));
        }
        data.get(in, inLen, n);
        inLen += n;
    }

    private void consume(int n) {
        if (n <= 0) {
            return;
        }
        System.arraycopy(in, n, in, 0, inLen - n);
        inLen -= n;
    }

    private void parseFrames() {
        while (inLen >= 9) {
            int len = ((in[0] & 0xff) << 16) | ((in[1] & 0xff) << 8) | (in[2] & 0xff);
            int type = in[3] & 0xff;
            int flags = in[4] & 0xff;
            int streamId = ((in[5] & 0x7f) << 24) | ((in[6] & 0xff) << 16)
                    | ((in[7] & 0xff) << 8) | (in[8] & 0xff);
            if (len > DEFAULT_MAX_FRAME_SIZE) {
                throw new ConnError(FRAME_SIZE_ERROR, "frame length " + len + " exceeds MAX_FRAME_SIZE");
            }
            if (inLen < 9 + len) {
                break;
            }
            byte[] payload = Arrays.copyOfRange(in, 9, 9 + len);
            consume(9 + len);
            try {
                handleFrame(type, flags, streamId, payload);
            } catch (StreamError e) {
                // 2026-12-26 R6 审查 F1（Blocker）：流级错误必须走完整 abortStream 清理（移除 streams 表项、
                // 清待发队列/关闭 pendingFile、fail 流式请求体唤醒阻塞 Worker、发 RST）；旧实现只置 cancelled +
                // sendRst → 在途流式 multipart 的 Worker 永久阻塞在 StreamingRequestBody.read()，且流表项泄漏
                // 占用 maxConcurrentStreams（单连接可耗尽 worker 池/拖住 drain）。
                Stream s = streams.get(streamId);
                if (s != null && !s.cancelled) {
                    abortStream(s, e.code);
                } else {
                    if (s != null) {
                        streams.remove(streamId, s);
                    }
                    sendRst(streamId, e.code);
                }
            }
        }
    }

    private void handleFrame(int type, int flags, int streamId, byte[] payload) {
        // 2026-12-26 R8 R6-HTTP-10（RFC 9113 §6.10 / §4.3）：字段块必须由连续帧组成（HEADERS + 同流
        // CONTINUATION）；未完成头块期间收到任何其它帧（PING/SETTINGS/DATA/RST_STREAM/WINDOW_UPDATE/HEADERS/
        // PRIORITY/PUSH_PROMISE/未知扩展帧）或不同流的 CONTINUATION → 连接错误 PROTOCOL_ERROR。
        if (pendingHeaderStream != -1 && (type != CONTINUATION || streamId != pendingHeaderStream)) {
            throw new ConnError(PROTOCOL_ERROR, "expected CONTINUATION on stream " + pendingHeaderStream
                    + ", got frame type " + type + " on stream " + streamId);
        }
        switch (type) {
            case SETTINGS -> handleSettings(flags, streamId, payload);
            case PING -> handlePing(flags, streamId, payload);
            case WINDOW_UPDATE -> handleWindowUpdate(streamId, payload);
            case HEADERS -> handleHeaders(flags, streamId, payload);
            case CONTINUATION -> handleContinuation(flags, streamId, payload);
            case DATA -> handleData(flags, streamId, payload);
            case RST_STREAM -> handleRstStream(streamId, payload);
            case GOAWAY -> handleGoaway(streamId, payload);
            case PRIORITY -> handlePriority(streamId, payload);
            case PUSH_PROMISE -> throw new ConnError(PROTOCOL_ERROR, "client sent PUSH_PROMISE");
            default -> {
                // 未知帧类型：按规范忽略
            }
        }
    }

    /**
     * 2026-12-26 R8 R6-HTTP-19（RFC 9113 §6.3）：PRIORITY 已废弃但保留兼容——可在任意流状态（含 idle/closed）出现，
     * 不改变流状态；校验 streamId≠0（PROTOCOL_ERROR，连接错误）与 payload 长度=5（FRAME_SIZE_ERROR，流错误）。
     */
    private void handlePriority(int streamId, byte[] payload) {
        if (streamId == 0) {
            throw new ConnError(PROTOCOL_ERROR, "PRIORITY on stream 0");
        }
        if (payload.length != 5) {
            throw new StreamError(FRAME_SIZE_ERROR, "PRIORITY payload length " + payload.length);
        }
        // 合法 PRIORITY：忽略（不做优先级调度）
    }

    /**
     * 2026-12-26 R8 R6-HTTP-19（RFC 9113 §5.1/§5.1.1）：该 streamId 是否处于 "idle" 状态。
     * 客户端发起的流为奇数；服务端推送的偶数流号 ≤ {@link #maxPushedStreamId} 视为非 idle（已预留/已打开/已关闭），
     * 更高偶数流号才是 idle。已被更高流号隐式关闭的低号流（以及关闭后已移出 {@code streams} 的流，
     * ≤ {@code lastStreamId}）视为 closed。
     */
    private boolean isIdleStream(int streamId) {
        if (streamId <= 0) {
            return false;
        }
        if ((streamId & 1) == 0) {
            return streamId > maxPushedStreamId;
        }
        return streamId > lastStreamId;
    }

    // ==================================================================
    // 控制帧
    // ==================================================================

    private void handleSettings(int flags, int streamId, byte[] payload) {
        if (streamId != 0) {
            throw new ConnError(PROTOCOL_ERROR, "SETTINGS on stream " + streamId);
        }
        if ((flags & FLAG_ACK) != 0) {
            if (payload.length != 0) {
                throw new ConnError(FRAME_SIZE_ERROR, "SETTINGS ACK with payload");
            }
            return;
        }
        applySettingsPayload(payload);
        sendSettingsAck();
    }

    private void applySettingsPayload(byte[] payload) {
        if (payload.length % 6 != 0) {
            throw new ConnError(FRAME_SIZE_ERROR, "SETTINGS payload length " + payload.length);
        }
        synchronized (flowLock) {
            for (int i = 0; i < payload.length; i += 6) {
                int id = ((payload[i] & 0xff) << 8) | (payload[i + 1] & 0xff);
                long value = ((long) (payload[i + 2] & 0xff) << 24) | ((payload[i + 3] & 0xff) << 16)
                        | ((payload[i + 4] & 0xff) << 8) | (payload[i + 5] & 0xff);
                switch (id) {
                    case 0x4 -> { // SETTINGS_INITIAL_WINDOW_SIZE
                        if (value > Integer.MAX_VALUE) {
                            throw new ConnError(FLOW_CONTROL_ERROR, "INITIAL_WINDOW_SIZE too large");
                        }
                        int delta = (int) value - peerInitialWindow;
                        peerInitialWindow = (int) value;
                        for (Stream s : streams.values()) {
                            // 2026-12-26 R8 R6-HTTP-18（RFC 9113 §6.9.2）：SETTINGS_INITIAL_WINDOW_SIZE 变更使
                            // sender 窗口超过 2^31-1 → 连接错误 FLOW_CONTROL_ERROR（合法正/负 delta 仍保留）。
                            long adjusted = s.sendWindow + (long) delta;
                            if (adjusted > Integer.MAX_VALUE) {
                                throw new ConnError(FLOW_CONTROL_ERROR, "stream " + s.id
                                        + " window overflow after INITIAL_WINDOW_SIZE change");
                            }
                            s.sendWindow = adjusted;
                        }
                    }
                    case 0x5 -> { // SETTINGS_MAX_FRAME_SIZE
                        if (value < 16384 || value > 16777215) {
                            throw new ConnError(PROTOCOL_ERROR, "MAX_FRAME_SIZE out of range: " + value);
                        }
                        peerMaxFrameSize = (int) value;
                    }
                    case SETTINGS_ENABLE_CONNECT_PROTOCOL -> { // RFC 8441 §3：值必须为 0 或 1
                        if (value != 0 && value != 1) {
                            throw new ConnError(PROTOCOL_ERROR,
                                    "ENABLE_CONNECT_PROTOCOL invalid value: " + value);
                        }
                        if (value == 0 && peerEnableConnectProtocol == 1) {
                            throw new ConnError(PROTOCOL_ERROR,
                                    "ENABLE_CONNECT_PROTOCOL must not change from 1 to 0");
                        }
                        peerEnableConnectProtocol = (int) value;
                    }
                    case 0x2 -> { // SETTINGS_ENABLE_PUSH（RFC 9113 §6.5.2）：0/1；0 = 客户端拒绝推送
                        if (value != 0 && value != 1) {
                            throw new ConnError(PROTOCOL_ERROR,
                                    "ENABLE_PUSH invalid value: " + value);
                        }
                        peerEnablePush = value == 1;
                    }
                    case SETTINGS_MAX_CONCURRENT_STREAMS -> { // 0x3（RFC 9113 §5.1.2/§6.5.2）：
                        // 客户端允许服务端发起（推送）的并发流数；pushStream 在发 PUSH_PROMISE/打开偶数流前核对。
                        peerMaxConcurrentStreams = value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
                    }
                    default -> {
                        // HEADER_TABLE_SIZE / MAX_HEADER_LIST_SIZE：
                        // 对端设置仅接受并忽略（我们不写动态表；服务端自身上限见 sendServerSettings）
                    }
                }
            }
            flushAllLocked();
        }
    }

    /**
     * 2026-12-26 R8 R6-HTTP-13（RFC 7540 §3.2.1）：在发出 101 之前解码并校验/应用 h2c Upgrade 的
     * {@code HTTP2-Settings}（base64url → SETTINGS payload → 值校验）。成功返回 {@code null} 并置
     * {@link #upgradeSettingsApplied}；失败返回原因（调用方回 400，不切换协议、不发 101）。
     */
    String validateUpgradeSettingsBefore101() {
        if (upgradeRequest == null) {
            return null;
        }
        try {
            applyUpgradeSettings(upgradeRequest);
            upgradeSettingsApplied = true;
            return null;
        } catch (ConnError e) {
            return e.getMessage() == null ? "invalid HTTP2-Settings header" : e.getMessage();
        } catch (RuntimeException e) {
            return "invalid HTTP2-Settings header";
        }
    }

    private void applyUpgradeSettings(HttpRequestMessage request) {
        List<String> values = request.headers().values("HTTP2-Settings");
        if (values.size() != 1) {
            // RFC 7540 §3.2.1：缺失/多个 HTTP2-Settings 均不得升级（多个由调用方在发 101 前回 400）。
            throw new ConnError(PROTOCOL_ERROR, "h2c upgrade requires exactly one HTTP2-Settings header");
        }
        String raw = values.get(0);
        if (raw == null || raw.isBlank()) {
            return;
        }
        try {
            String v = raw.trim();
            while (v.length() % 4 != 0) {
                v = v + "=";
            }
            byte[] payload = Base64.getUrlDecoder().decode(v);
            applySettingsPayload(payload);
        } catch (ConnError e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ConnError(PROTOCOL_ERROR, "invalid HTTP2-Settings header");
        }
    }

    private void handlePing(int flags, int streamId, byte[] payload) {
        if (streamId != 0) {
            throw new ConnError(PROTOCOL_ERROR, "PING on stream " + streamId);
        }
        if (payload.length != 8) {
            throw new ConnError(FRAME_SIZE_ERROR, "PING payload length " + payload.length);
        }
        if ((flags & FLAG_ACK) != 0) {
            return;
        }
        sendFrame(PING, FLAG_ACK, 0, payload);
    }

    private void handleWindowUpdate(int streamId, byte[] payload) {
        if (payload.length != 4) {
            throw new ConnError(FRAME_SIZE_ERROR, "WINDOW_UPDATE payload length " + payload.length);
        }
        long increment = ((long) (payload[0] & 0x7f) << 24) | ((payload[1] & 0xff) << 16)
                | ((payload[2] & 0xff) << 8) | (payload[3] & 0xff);
        synchronized (flowLock) {
            if (streamId == 0) {
                if (increment == 0) {
                    throw new ConnError(PROTOCOL_ERROR, "WINDOW_UPDATE increment 0");
                }
                connSendWindow += increment;
                if (connSendWindow > Integer.MAX_VALUE) {
                    throw new ConnError(FLOW_CONTROL_ERROR, "connection window overflow");
                }
                flushAllLocked();
                return;
            }
            Stream s = streams.get(streamId);
            if (s == null) {
                if (isIdleStream(streamId)) {
                    // 2026-12-26 R8 R6-HTTP-19（RFC 9113 §5.1/§6.9）：idle 流上 WINDOW_UPDATE → 连接错误 PROTOCOL_ERROR
                    throw new ConnError(PROTOCOL_ERROR, "WINDOW_UPDATE on idle stream " + streamId);
                }
                // 已关闭流：RFC 9113 §6.9 明确要求不得当作错误（对端可能尚未看到关闭帧）→ 忽略；increment 0 仍按流错误处理
                if (increment == 0) {
                    throw new StreamError(PROTOCOL_ERROR, "WINDOW_UPDATE increment 0");
                }
                return;
            }
            if (increment == 0) {
                throw new StreamError(PROTOCOL_ERROR, "WINDOW_UPDATE increment 0");
            }
            s.sendWindow += increment;
            if (s.sendWindow > Integer.MAX_VALUE) {
                throw new StreamError(FLOW_CONTROL_ERROR, "stream window overflow");
            }
            if (s.tunnel) {
                flushTunnelLocked(s);
            } else {
                flushStreamLocked(s);
            }
        }
    }

    private void handleRstStream(int streamId, byte[] payload) {
        if (streamId == 0) {
            throw new ConnError(PROTOCOL_ERROR, "RST_STREAM on stream 0");
        }
        if (payload.length != 4) {
            throw new ConnError(FRAME_SIZE_ERROR, "RST_STREAM payload length " + payload.length);
        }
        Stream s = streams.get(streamId);
        if (s == null) {
            if (isIdleStream(streamId)) {
                // 2026-12-26 R8 R6-HTTP-19（RFC 9113 §6.4）：idle 流上 RST_STREAM → 连接错误 PROTOCOL_ERROR
                throw new ConnError(PROTOCOL_ERROR, "RST_STREAM on idle stream " + streamId);
            }
            // 已关闭流：对端关闭帧可能仍在途 → 按 RFC 9113 §5.1 忽略（不误伤合法并发流/已结束流）
            return;
        }
        streams.remove(streamId, s);
        if (s != null) {
            s.cancelled = true;
            closePendingFile(s);
            // 2026-12-26 第三轮 D：客户端 RST_STREAM（取消上传）→ 唤醒阻塞读的 Worker（IOException）并释放队列
            StreamingRequestBody body = s.requestBody;
            if (body != null) {
                body.fail(new IOException("HTTP/2 stream reset by peer (RST_STREAM " + payload[3] + ")"));
            }
            if (s.tunnel) {
                // R6 F-06：RST_STREAM 结束隧道流时同样清空入/出站缓冲，并关闭 handler（幂等）。
                synchronized (flowLock) {
                    s.tunnelOutbound.clear();
                    s.tunnelOutQueued = 0;
                    s.tunnelOutOffset = 0;
                    s.tunnelEndQueued = true;
                    s.tunnelEndSent = true;
                }
                synchronized (s.tunnelInbound) {
                    s.tunnelInbound.reset();
                    s.tunnelInboundFlowBytes = 0;
                }
                safeCloseTunnelHandler(s);
            }
        }
    }

    private void handleGoaway(int streamId, byte[] payload) {
        if (streamId != 0) {
            throw new ConnError(PROTOCOL_ERROR, "GOAWAY on stream " + streamId);
        }
        if (payload.length < 8) {
            throw new ConnError(FRAME_SIZE_ERROR, "GOAWAY payload length " + payload.length);
        }
        goawayReceived = true;
    }

    // ==================================================================
    // HEADERS / CONTINUATION
    // ==================================================================

    private void handleHeaders(int flags, int streamId, byte[] payload) {
        if (streamId == 0) {
            throw new ConnError(PROTOCOL_ERROR, "HEADERS on stream 0");
        }
        if (pendingHeaderStream != -1) {
            throw new ConnError(PROTOCOL_ERROR, "expected CONTINUATION");
        }
        int p = 0;
        int end = payload.length;
        if ((flags & FLAG_PADDED) != 0) {
            if (end < 1) {
                throw new ConnError(PROTOCOL_ERROR, "HEADERS padding missing");
            }
            int pad = payload[0] & 0xff;
            p = 1;
            end -= pad;
            if (end < p) {
                throw new ConnError(PROTOCOL_ERROR, "HEADERS padding exceeds payload");
            }
        }
        if ((flags & FLAG_PRIORITY) != 0) {
            if (end - p < 5) {
                throw new ConnError(FRAME_SIZE_ERROR, "HEADERS priority truncated");
            }
            p += 5;
        }
        byte[] fragment = Arrays.copyOfRange(payload, p, end);
        boolean endStream = (flags & FLAG_END_STREAM) != 0;
        boolean endHeaders = (flags & FLAG_END_HEADERS) != 0;
        if (endHeaders) {
            finishHeaders(streamId, fragment, endStream);
        } else {
            pendingHeaderStream = streamId;
            pendingHeaderBlock = new ByteArrayOutputStream(256);
            pendingHeaderBlock.writeBytes(fragment);
            if (pendingHeaderBlock.size() > maxHeaderBlockBytes()) {
                throw new ConnError(ENHANCE_YOUR_CALM, "header block too large");
            }
            pendingHeaderEndStream = endStream;
        }
    }

    private void handleContinuation(int flags, int streamId, byte[] payload) {
        if (pendingHeaderStream == -1 || pendingHeaderStream != streamId) {
            throw new ConnError(PROTOCOL_ERROR, "unexpected CONTINUATION");
        }
        pendingHeaderBlock.writeBytes(payload);
        // 压缩头块累计上限（2026-12-26）：避免 CONTINUATION 无限拼接造成内存放大（连接错误，避免 HPACK 状态失步）
        if (pendingHeaderBlock.size() > maxHeaderBlockBytes()) {
            throw new ConnError(ENHANCE_YOUR_CALM, "header block too large");
        }
        if ((flags & FLAG_END_HEADERS) != 0) {
            byte[] block = pendingHeaderBlock.toByteArray();
            boolean endStream = pendingHeaderEndStream;
            pendingHeaderStream = -1;
            pendingHeaderBlock = null;
            finishHeaders(streamId, block, endStream);
        }
    }

    /** 压缩头块累计缓冲上限（字节）：默认 max(64 KiB, 配置的 maxHeaderListSize)。 */
    private int maxHeaderBlockBytes() {
        return Math.max(MIN_MAX_HEADER_BLOCK_BYTES, config.http2MaxHeaderListSize());
    }

    private void finishHeaders(int streamId, byte[] block, boolean endStream) {
        List<Hpack.Header> headers;
        try {
            headers = hpackDecoder.decode(block);
        } catch (RuntimeException e) {
            throw new ConnError(COMPRESSION_ERROR, "HPACK decode failed: " + e.getMessage());
        }
        // 2026-12-26 R8 R6-HTTP-11：HEAD 请求的错误响应不得携带消息体（respondSimple 仅发 HEADERS(END_STREAM)，
        // 保留 Content-Length）。在进入任何错误响应分支前从已解码头块取 :method（未解析出方法 → 非 HEAD）。
        boolean headRequest = false;
        for (Hpack.Header h : headers) {
            if (":method".equals(h.name())) {
                headRequest = "HEAD".equals(h.value());
                break;
            }
        }

        // 已建立的流：仅允许「尾随 HEADERS」（trailers；必须先 DATA 后带 END_STREAM）。2026-12-26 P2-4。
        Stream existing = streams.get(streamId);
        if (existing != null) {
            handleTrailingHeaders(existing, headers, endStream);
            return;
        }
        // 新流校验：必须大于已见的最大流号（客户端发起，奇数）
        if (goawayReceived) {
            sendRst(streamId, REFUSED_STREAM);
            return;
        }
        if (streamId <= lastStreamId || (streamId & 1) == 0) {
            // 偶数流号：协议错误；R8 R6-HTTP-19（RFC 9113 §5.1.1）：新流号必须大于此前已开启的全部流，
            // 回退/复用 ≤ lastStreamId 的流号（含已被隐式关闭的跳号流）→ 连接错误 PROTOCOL_ERROR。
            if ((streamId & 1) == 0) {
                throw new ConnError(PROTOCOL_ERROR, "even stream id from client: " + streamId);
            }
            throw new ConnError(PROTOCOL_ERROR,
                    "stream id " + streamId + " is not greater than last stream id " + lastStreamId);
        }
        // 请求 header list 上限（2026-12-26）：RFC 9113 §6.5.2 的 name+value+32 逐项累加（含伪头）。
        // 已完整 HPACK 解码（保持动态表状态一致）后再判限；超限 → 431（不建流，不进入应用）。
        int maxHeaderListSize = config.http2MaxHeaderListSize();
        long headerListSize = 0;
        for (Hpack.Header h : headers) {
            String hv = h.value();
            headerListSize += (long) h.name().length() + (hv == null ? 0 : hv.length()) + 32;
            if (headerListSize > maxHeaderListSize) {
                break;
            }
        }
        if (headerListSize > maxHeaderListSize) {
            lastStreamId = streamId;
            respondSimple(streamId, 431, "431 Request Header Fields Too Large\n", headRequest);
            return;
        }
        // 并发流上限（2026-12-26 可配：connectors[0].http2.maxConcurrentStreams，默认 128）；
        // 超过上限的新流按规范拒绝（REFUSED_STREAM：未处理，客户端可安全重试）。
        if (streams.size() >= config.http2MaxConcurrentStreams()) {
            lastStreamId = streamId;
            sendRst(streamId, REFUSED_STREAM);
            return;
        }
        lastStreamId = streamId;

        String methodText = null;
        String protocol = null;
        String rawPath = null;
        String scheme = null;
        String authority = null;
        HttpHeaders regular = new HttpHeaders();
        boolean regularSeen = false;
        for (Hpack.Header h : headers) {
            String name = h.name();
            String value = h.value();
            if (name == null || name.isEmpty()) {
                throw new StreamError(PROTOCOL_ERROR, "empty header name");
            }
            // 2026-12-26 R6 审查 H6（Major）：h2 请求头 value 此前完全不校验（CR/LF/NUL/首尾空白进 Servlet）。
            // RFC 9113 §8.2.1 / RFC 9110 field-value：拒绝 NUL/CR/LF 与除 HTAB 外 CTL、DEL；字段值不得以
            // SP/HTAB 开头或结尾（malformed → 流错误 PROTOCOL_ERROR）。伪头值同样校验。
            validateRequestHeaderValue(name, value);
            if (name.charAt(0) == ':') {
                if (regularSeen) {
                    throw new StreamError(PROTOCOL_ERROR, "pseudo-header after regular header");
                }
                switch (name) {
                    case ":method" -> {
                        if (methodText != null) {
                            throw new StreamError(PROTOCOL_ERROR, "duplicate :method");
                        }
                        methodText = value;
                    }
                    case ":path" -> {
                        if (rawPath != null) {
                            throw new StreamError(PROTOCOL_ERROR, "duplicate :path");
                        }
                        rawPath = value;
                    }
                    case ":scheme" -> {
                        if (scheme != null) {
                            throw new StreamError(PROTOCOL_ERROR, "duplicate :scheme");
                        }
                        scheme = value;
                    }
                    case ":authority" -> {
                        if (authority != null) {
                            throw new StreamError(PROTOCOL_ERROR, "duplicate :authority");
                        }
                        authority = value;
                    }
                    case ":protocol" -> {
                        if (protocol != null) {
                            throw new StreamError(PROTOCOL_ERROR, "duplicate :protocol");
                        }
                        protocol = value;
                    }
                    default -> throw new StreamError(PROTOCOL_ERROR, "unknown pseudo-header " + name);
                }
                continue;
            }
            regularSeen = true;
            // 头部名必须小写（RFC 9113 §8.2）
            for (int i = 0; i < name.length(); i++) {
                char c = name.charAt(i);
                if (c >= 'A' && c <= 'Z') {
                    throw new StreamError(PROTOCOL_ERROR, "uppercase header name: " + name);
                }
                if (c <= ' ' || c >= 0x7f || c == ':') {
                    throw new StreamError(PROTOCOL_ERROR, "invalid header name: " + name);
                }
            }
            if (isConnectionSpecific(name)) {
                throw new StreamError(PROTOCOL_ERROR, "connection-specific header in HTTP/2: " + name);
            }
            if (name.equals("te") && !"trailers".equalsIgnoreCase(value)) {
                throw new StreamError(PROTOCOL_ERROR, "invalid te header");
            }
            regular.add(name, value);
        }
        if (methodText == null) {
            throw new StreamError(PROTOCOL_ERROR, "missing :method");
        }
        HttpMethod method = HttpMethod.fromName(methodText);
        if (method == null) {
            respondSimple(streamId, 501, "501 Not Implemented\n");
            return;
        }
        if (method == HttpMethod.CONNECT) {
            if (protocol == null) {
                // 普通 CONNECT（隧道到 :authority 主机）：未实现，保持 501。
                respondSimple(streamId, 501, "501 Not Implemented\n");
                return;
            }
            // RFC 8441 扩展 CONNECT：CONNECT + :protocol（如 websocket）+ :scheme + :path + :authority。
            handleExtendedConnect(streamId, protocol, scheme, authority, rawPath, regular, endStream);
            return;
        }
        if (protocol != null) {
            throw new StreamError(PROTOCOL_ERROR, ":protocol is only valid with CONNECT");
        }
        if (rawPath == null || rawPath.isEmpty()) {
            throw new StreamError(PROTOCOL_ERROR, "missing :path");
        }
        if (scheme == null) {
            throw new StreamError(PROTOCOL_ERROR, "missing :scheme");
        }

        // Expect（2026-12-26 P2-4；RFC 9110 §10.1.1 / RFC 9113）：仅 100-continue 受支持 → 等请求体前发
        // interim HEADERS(:status=100, 无 END_STREAM)；其它 Expect 值 → 417 最终响应（不建流、不读请求体）。
        List<String> expectValues = regular.values("expect");
        boolean expectContinue = false;
        if (!expectValues.isEmpty()) {
            boolean onlyContinue = true;
            for (String ev : expectValues) {
                if (ev == null) {
                    onlyContinue = false;
                    break;
                }
                for (String token : ev.split(",", -1)) {
                    if (!"100-continue".equalsIgnoreCase(token.trim())) {
                        onlyContinue = false;
                        break;
                    }
                }
                if (!onlyContinue) {
                    break;
                }
            }
            if (!onlyContinue) {
                respondSimple(streamId, 417, "417 Expectation Failed\n", method == HttpMethod.HEAD);
                return;
            }
            expectContinue = true;
        }

        String pathPart;
        String query;
        if ("*".equals(rawPath) && method == HttpMethod.OPTIONS) {
            pathPart = "*";
            query = null;
        } else {
            int q = rawPath.indexOf('?');
            pathPart = q >= 0 ? rawPath.substring(0, q) : rawPath;
            query = q >= 0 ? rawPath.substring(q + 1) : null;
            if (!pathPart.startsWith("/")) {
                throw new StreamError(PROTOCOL_ERROR, ":path must start with '/'");
            }
        }
        String normalizedPath;
        try {
            normalizedPath = "*".equals(pathPart) ? "*" : Http11RequestParser.normalizePath(pathPart);
        } catch (HttpProtocolException e) {
            respondSimple(streamId, 400, "400 Bad Request\n", method == HttpMethod.HEAD);
            return;
        }

        HttpRequestMessage message = new HttpRequestMessage();
        message.method(method);
        message.requestTarget(rawPath);
        message.path(normalizedPath);
        message.queryString(query);
        message.version(HttpVersion.HTTP_2);
        for (String name : regular.names()) {
            for (String value : regular.values(name)) {
                message.headers().add(name, value);
            }
        }
        String host = authority != null ? authority : message.headers().get("host");
        if (host != null) {
            message.headers().set("host", host);
        }
        // 2026-12-26 R6 审查 H2（Major）：h2 请求 Content-Length 此前仅流式路径解析（非法退回 -1、全量缓冲不校验）；
        // RFC 9113 §8.1.1：非法/冲突 CL、END_STREAM 却声明 >0 的体、DATA 长度不符 → malformed（流错误 PROTOCOL_ERROR）。
        long declaredRequestLength = validateRequestContentLength(message);
        if (endStream && declaredRequestLength > 0) {
            throw new StreamError(PROTOCOL_ERROR, "content-length " + declaredRequestLength
                    + " declared but request has END_STREAM");
        }
        Stream stream = new Stream(streamId, message);
        stream.declaredRequestLength = declaredRequestLength;
        synchronized (flowLock) {
            stream.sendWindow = peerInitialWindow;
            streams.put(streamId, stream);
        }
        if (expectContinue && !endStream) {
            // interim 100（无 END_STREAM）；最终响应仍由正常派发/写回发出。
            sendContinue(streamId);
        }
        if (endStream) {
            stream.remoteClosed = true;
            stream.trailerFieldsReady = true;
            dispatchStream(stream);
            return;
        }
        // 请求体流式（2026-12-26 第三轮 D）：适配器支持流式的请求（multipart/form-data；含带 Expect: 100-continue /
        // 未声明 Content-Length 的情形）：第一个 DATA 之前即派发 Worker 开始读；后续 DATA 由 Poller 非阻塞喂入
        // StreamingRequestBody 有界队列（消费进度驱动流级窗口归还 → 背压；见 handleStreamingData）。
        // 其余请求保持既有「全量缓冲到 END_STREAM 再派发」路径（如普通 text/plain / 表单）。
        if (shouldStreamRequestBody(message)) {
            StreamingRequestBody body = new StreamingRequestBody();
            stream.requestBody = body;
            stream.trailerFieldsReady = false;
            body.setConsumerWakeup(() -> {
                var poller = connection.channel().poller();
                if (poller != null) {
                    poller.addEvent(() -> replenishRequestWindow(stream));
                }
            });
            dispatchStream(stream);
        }
    }

    /**
     * 是否对该 h2 请求启用流式请求体（2026-12-26 第三轮 D）：复用适配器能力判定
     * {@link RequestAdapter#supportsStreamingRequestBody(HttpRequestMessage)}；h2 无 Transfer-Encoding，
     * 对 multipart/form-data 且未声明 Content-Length（h2 允许）或带 Expect: 100-continue 的情形构造探测视图
     * （补 {@code Content-Length: 1}、去 {@code expect}）后再询问；其判定条件（multipart 流式开关等）仍由适配器
     * 统一决定。非 multipart / 适配器不支持 → false（保持全量缓冲路径）。
     */
    private boolean shouldStreamRequestBody(HttpRequestMessage message) {
        RequestAdapter adapter = endpoint.adapter();
        if (adapter == null) {
            return false;
        }
        try {
            if (adapter.supportsStreamingRequestBody(message)) {
                return true;
            }
            HttpRequestMessage probe = streamingProbe(message);
            return probe != null && adapter.supportsStreamingRequestBody(probe);
        } catch (RuntimeException e) {
            LOG.debug("connection {}: streaming body capability check failed: {}", connection.id(), e.toString());
            return false;
        }
    }

    /** 构造流式探测视图（仅 multipart/form-data 才可能；去 expect、未声明 Content-Length 时补 1）；无需探测 → null。 */
    private static HttpRequestMessage streamingProbe(HttpRequestMessage message) {
        String ct = message.header("content-type");
        if (ct == null || !ct.toLowerCase(Locale.ROOT).startsWith("multipart/form-data")) {
            return null;
        }
        HttpRequestMessage probe = new HttpRequestMessage();
        probe.version(message.version());
        probe.method(message.method());
        boolean[] hasContentLength = {false};
        message.headers().forEachHeader((name, value) -> {
            if (name.equalsIgnoreCase("expect")) {
                return;
            }
            if (name.equalsIgnoreCase("content-length")) {
                hasContentLength[0] = true;
            }
            probe.headers().add(name, value);
        });
        if (!hasContentLength[0]) {
            probe.headers().add("Content-Length", "1");
        }
        return probe;
    }

    /**
     * 2026-12-26 R6 审查 H6（Major）：请求头 value 校验（伪头与普通头一致）：拒绝 NUL/CR/LF 与除 HTAB 外 CTL、
     * DEL；禁止首尾 SP/HTAB（RFC 9113 §8.2.1 malformed）。返回 StreamError(PROTOCOL_ERROR)。
     */
    private static void validateRequestHeaderValue(String name, String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        if (first == ' ' || first == '\t' || last == ' ' || last == '\t') {
            throw new StreamError(PROTOCOL_ERROR, "invalid header value for " + name
                    + ": leading or trailing whitespace");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < 0x20 && c != '\t') || c == 0x7f) {
                throw new StreamError(PROTOCOL_ERROR, "invalid header value for " + name);
            }
        }
    }

    /**
     * 2026-12-26 R6 审查 H2（Major）：严格解析并校验请求声明的 Content-Length（RFC 9113 §8.1.1）：
     * 缺省 → -1；出现则每个值必须是纯十进制非负整数（不接受符号/空白/非数字），多值必须一致；
     * 非法或冲突 → {@link StreamError}(PROTOCOL_ERROR)。返回值供缓冲/流式/trailers 路径做长度一致性校验。
     */
    private static long validateRequestContentLength(HttpRequestMessage message) {
        List<String> values = message.headers().values("content-length");
        if (values.isEmpty()) {
            return -1L;
        }
        long declared = -1L;
        for (String raw : values) {
            if (raw == null || raw.isEmpty()) {
                throw new StreamError(PROTOCOL_ERROR, "invalid content-length");
            }
            for (int i = 0; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if (c < '0' || c > '9') {
                    throw new StreamError(PROTOCOL_ERROR, "invalid content-length: " + raw);
                }
            }
            long parsed;
            try {
                parsed = Long.parseLong(raw);
            } catch (NumberFormatException e) {
                throw new StreamError(PROTOCOL_ERROR, "invalid content-length: " + raw);
            }
            if (declared >= 0 && declared != parsed) {
                throw new StreamError(PROTOCOL_ERROR, "conflicting content-length values: " + declared + " vs " + parsed);
            }
            declared = parsed;
        }
        return declared;
    }

    /**
     * 请求尾随 HEADERS（trailers；2026-12-26 P2-4 校验/接受；2026-12-26 第三轮 E 暴露给 Servlet 4.0
     * {@code getTrailerFields()}）：只允许在未结束的请求流上、带 END_STREAM、无伪头；校验名字/连接级头/
     * 禁字段/值/大小后接受。
     *
     * <ul>
     *   <li>全量缓冲路径：尾随字段存入 {@link Stream#trailerFields}（ready=true）→ {@code message.body(s.body)} →
     *       {@code dispatchStream}（与 DATA END_STREAM 等价；应用派发时 trailers 已就绪）；</li>
     *   <li>流式请求体路径（D）：字段存入 + ready=true → {@link StreamingRequestBody#finish()}（读者得到 EOF）；
     *       流已派发，不再 {@code dispatchStream}（应用需在读完 body 后调用 {@code getTrailerFields()}）。</li>
     * </ul>
     *
     * <p>不合法 → 流错误（PROTOCOL_ERROR / ENHANCE_YOUR_CALM），不进入应用。</p>
     */
    private void handleTrailingHeaders(Stream s, List<Hpack.Header> headers, boolean endStream) {
        if (s.tunnel) {
            throw new StreamError(PROTOCOL_ERROR, "trailing HEADERS on extended CONNECT stream");
        }
        boolean streamingBody = s.requestBody != null;
        if (s.remoteClosed || s.cancelled || (s.dispatched && !streamingBody)) {
            throw new StreamError(STREAM_CLOSED, "trailing HEADERS on closed stream");
        }
        if (!endStream) {
            throw new StreamError(PROTOCOL_ERROR, "trailing HEADERS without END_STREAM");
        }
        long headerListSize = 0;
        Map<String, String> fields = new LinkedHashMap<>();
        for (Hpack.Header h : headers) {
            String name = h.name();
            String value = h.value();
            try {
                validateTrailerField(name, value);
            } catch (IllegalArgumentException e) {
                // 伪头 / 大写 / 非法字符 / 连接级 / 禁字段 / 非法 value → 流错误 PROTOCOL_ERROR
                throw new StreamError(PROTOCOL_ERROR, e.getMessage());
            }
            headerListSize += (long) name.length() + (value == null ? 0 : value.length()) + 32;
            if (headerListSize > config.http2MaxHeaderListSize()) {
                throw new StreamError(ENHANCE_YOUR_CALM, "trailer list too large");
            }
            // 同名多值按到达顺序以 ", " 连接（Servlet getTrailerFields 语义；Map 不可变）
            fields.merge(name, value == null ? "" : value, (a, b) -> a + ", " + b);
        }
        s.trailerFields = Collections.unmodifiableMap(fields);
        s.trailerFieldsReady = true;
        s.remoteClosed = true;
        if (streamingBody) {
            long declared = s.declaredRequestLength;
            if (declared >= 0 && s.requestBytesReceived != declared) {
                // 2026-12-26 第三轮审查 B-3：由 trailing HEADERS(END_STREAM) 结束的流式请求体，同样必须满足声明
                // Content-Length（与 DATA END_STREAM 分支一致 → RST PROTOCOL_ERROR；否则 CL「不足」校验被绕过）。
                s.cancelled = true;
                streams.remove(s.id, s);
                s.requestBody.fail(new IOException("Request body length " + s.requestBytesReceived
                        + " != declared content-length " + declared));
                sendRst(s.id, PROTOCOL_ERROR);
                return;
            }
            s.requestBody.finish();
            return;
        }
        // 2026-12-26 R6 审查 H2：缓冲路径由 trailing HEADERS(END_STREAM) 结束的请求体也须满足声明的 Content-Length
        // （与流式路径 / DATA END_STREAM 分支一致；否则 CL 不足/超出可绕过）。
        long bufferedDeclared = s.declaredRequestLength;
        if (bufferedDeclared >= 0 && s.body.size() != bufferedDeclared) {
            s.cancelled = true;
            streams.remove(s.id, s);
            sendRst(s.id, PROTOCOL_ERROR);
            return;
        }
        s.message.body(s.body.toByteArray());
        dispatchStream(s);
    }

    /**
     * 校验单个 trailer 字段（请求 trailers 与响应 trailers 共用；2026-12-26 第三轮 E）：name 必须非空、
     * 小写 token（无伪头 / 冒号 / 空格 / 非 ASCII），不得为连接级头或禁字段（content-length / host / expect /
     * te）；value 拒绝 CR/LF/NUL 及除 HTAB 外的其它 CTL 与 DEL（RFC 9110 field-value）。
     *
     * @throws IllegalArgumentException 非法 name / value
     */
    private static void validateTrailerField(String name, String value) {
        HttpTrailers.validateField(name, value);
    }

    /** 发送 interim 100 响应（HEADERS :status=100，END_HEADERS，无 END_STREAM；不受流控约束）。 */
    private void sendContinue(int streamId) {
        List<Hpack.Header> hs = new ArrayList<>(1);
        hs.add(new Hpack.Header(":status", "100"));
        sendHeaderBlock(streamId, hpackEncoder.encode(hs), false);
    }

    // ==================================================================
    // RFC 8441：扩展 CONNECT（WebSocket over HTTP/2）
    // ==================================================================

    /**
     * 扩展 CONNECT（RFC 8441 §4/§5）：{@code CONNECT} + {@code :protocol}，且必须带 {@code :scheme} 与
     * {@code :path}（{@code :authority} 按普通请求解释，不建立到该主机的 TCP 隧道）。
     *
     * <p>校验通过后创建隧道流并投递 Worker 线程执行协议握手（owc-websocket 的
     * {@code WsUpgradeProtocol} 实现 {@link Http2UpgradeProtocol}）；成功时回 {@code :status 200} +
     * 握手响应头，之后 DATA 帧载荷即 WebSocket 帧字节。</p>
     */
    private void handleExtendedConnect(int streamId, String protocol, String scheme, String authority,
                                       String rawPath, HttpHeaders regular, boolean endStream) {
        if (protocol.isBlank()) {
            respondSimple(streamId, 400, "400 Bad Request: empty :protocol\n");
            return;
        }
        // RFC 8441 §4：带 :protocol 的 CONNECT 必须同时带 :scheme 与 :path（缺失 → 畸形请求/流错误）。
        if (rawPath == null || rawPath.isEmpty()) {
            throw new StreamError(PROTOCOL_ERROR, "extended CONNECT missing :path");
        }
        if (scheme == null || scheme.isEmpty()) {
            throw new StreamError(PROTOCOL_ERROR, "extended CONNECT missing :scheme");
        }
        if (authority == null || authority.isEmpty()) {
            respondSimple(streamId, 400, "400 Bad Request: missing :authority\n");
            return;
        }
        // RFC 8441 §5：ws → http、wss → https；:scheme 必须与连接安全状态一致。
        boolean secure = connection.channel().isTls();
        String expectedScheme = secure ? "https" : "http";
        if (!expectedScheme.equals(scheme)) {
            respondSimple(streamId, 400, "400 Bad Request: :scheme " + scheme
                    + " does not match connection (" + expectedScheme + ")\n");
            return;
        }
        if (!rawPath.startsWith("/")) {
            throw new StreamError(PROTOCOL_ERROR, "extended CONNECT :path must start with '/'");
        }
        int q = rawPath.indexOf('?');
        String pathPart = q >= 0 ? rawPath.substring(0, q) : rawPath;
        String query = q >= 0 ? rawPath.substring(q + 1) : null;
        String normalizedPath;
        try {
            normalizedPath = Http11RequestParser.normalizePath(pathPart);
        } catch (HttpProtocolException e) {
            respondSimple(streamId, 400, "400 Bad Request\n");
            return;
        }
        Http2UpgradeProtocol upgradeProtocol = null;
        for (UpgradeProtocol p : endpoint.upgradeProtocols()) {
            if (p instanceof Http2UpgradeProtocol h2 && protocol.equalsIgnoreCase(h2.protocol())) {
                upgradeProtocol = h2;
                break;
            }
        }
        if (upgradeProtocol == null) {
            respondSimple(streamId, 501, "501 Not Implemented: unsupported :protocol " + protocol + "\n");
            return;
        }
        if (endStream) {
            // 握手前就 END_STREAM：流上不可能再有 WebSocket 数据。
            respondSimple(streamId, 400, "400 Bad Request: extended CONNECT must not end the stream\n");
            return;
        }
        HttpRequestMessage message = new HttpRequestMessage();
        message.method(HttpMethod.CONNECT);
        message.requestTarget(rawPath);
        message.path(normalizedPath);
        message.queryString(query);
        message.version(HttpVersion.HTTP_2);
        for (String name : regular.names()) {
            for (String value : regular.values(name)) {
                message.headers().add(name, value);
            }
        }
        String host = authority != null ? authority : message.headers().get("host");
        if (host != null) {
            message.headers().set("host", host);
        }
        Stream stream = new Stream(streamId, message);
        stream.tunnel = true;
        stream.tunnelProtocol = protocol;
        synchronized (flowLock) {
            stream.sendWindow = peerInitialWindow;
            streams.put(streamId, stream);
        }
        dispatchTunnel(stream, upgradeProtocol);
    }

    /** 投递扩展 CONNECT 握手到 Worker 池（与普通请求一样受 drain 的 in-flight 计数约束）。 */
    private void dispatchTunnel(Stream s, Http2UpgradeProtocol protocol) {
        try {
            endpoint.workerPool().execute(() -> runTunnelHandshake(s, protocol));
        } catch (RejectedExecutionException e) {
            s.cancelled = true;
            streams.remove(s.id, s);
            respondSimple(s.id, 503, "503 Service Unavailable\n");
        }
    }

    private void runTunnelHandshake(Stream s, Http2UpgradeProtocol protocol) {
        boolean allowed = endpoint.enterRequest();
        TunnelExchange exchange = new TunnelExchange(s);
        try {
            if (s.cancelled || closed) {
                return;
            }
            if (!allowed) {
                exchange.reject(503, "Service Unavailable", Map.of("retry-after", "1"));
                return;
            }
            try {
                protocol.upgrade(exchange);
            } catch (Throwable t) {
                LOG.warn("HTTP/2 stream {}: upgrade protocol [{}] failed: {}", s.id,
                        protocol.protocol(), t.toString());
                if (!exchange.responded) {
                    exchange.reject(500, "Internal Server Error");
                }
                return;
            }
            if (!exchange.responded && !s.cancelled) {
                exchange.reject(500, "Internal Server Error");
            }
        } finally {
            endpoint.exitRequest();
        }
    }

    /** 单条扩展 CONNECT 隧道的握手交换视图（Worker 线程调用；accept/reject 由流状态机回写帧）。 */
    private final class TunnelExchange implements Http2UpgradeExchange {

        private final Stream s;
        private volatile boolean responded;

        TunnelExchange(Stream s) {
            this.s = s;
        }

        @Override
        public HttpRequestMessage request() {
            return s.message;
        }

        @Override
        public String protocol() {
            return s.tunnelProtocol;
        }

        @Override
        public String scheme() {
            return connection.channel().isTls() ? "https" : "http";
        }

        @Override
        public String authority() {
            return s.message.header("host");
        }

        @Override
        public boolean secure() {
            return connection.channel().isTls();
        }

        @Override
        public java.security.cert.X509Certificate[] peerCertificates() {
            return connection.channel().peerCertificates();
        }

        @Override
        public String cipherSuite() {
            return connection.channel().cipherSuite();
        }

        @Override
        public Integer keySize() {
            return connection.channel().keySize();
        }

        @Override
        public String remoteAddr() {
            return connection.remoteAddrText();
        }

        @Override
        public int remotePort() {
            return connection.remotePortValue();
        }

        @Override
        public String localAddr() {
            return connection.localAddrText();
        }

        @Override
        public int localPort() {
            return connection.localPortValue();
        }

        @Override
        public UpgradeConnection connection() {
            return new UpgradeConnection() {
                @Override
                public Connection connection() {
                    return Http2Handler.this.connection;
                }

                @Override
                public void send(ByteBuffer data) {
                    tunnelSend(s, data);
                }

                @Override
                public void close() {
                    tunnelClose(s);
                }
            };
        }

        @Override
        public boolean isAccepted() {
            return s.tunnelAccepted;
        }

        @Override
        public boolean isRejected() {
            return responded && !s.tunnelAccepted;
        }

        @Override
        public void accept(Map<String, List<String>> responseHeaders, UpgradeHandler handler) {
            if (responded) {
                throw new IllegalStateException("HTTP/2 upgrade exchange already completed");
            }
            if (handler == null) {
                throw new IllegalArgumentException("upgrade handler must not be null");
            }
            responded = true;
            List<Hpack.Header> hs = new ArrayList<>();
            hs.add(new Hpack.Header(":status", "200"));
            try {
                appendUpgradeResponseHeaders(hs, responseHeaders);
                hs.add(new Hpack.Header("date", HttpDate.now()));
                addServerHeader(hs);
            } catch (IllegalArgumentException e) {
                // N7 h2：非法握手响应头 / 非法 Server → 不发出非法头；RST_STREAM(INTERNAL_ERROR) 并关闭 handler。
                LOG.warn("HTTP/2 stream {}: invalid upgrade response header/value: {}", s.id, e.getMessage());
                abortStream(s, INTERNAL_ERROR);
                closeTunnelHandler(s, handler);
                throw e;
            }
            byte[] block = hpackEncoder.encode(hs);
            boolean accepted;
            synchronized (flowLock) {
                accepted = !(s.cancelled || closed || s.tunnelEndSent);
                if (accepted) {
                    s.tunnelAccepted = true;
                    sendHeaderBlock(s.id, block, false);
                }
            }
            if (!accepted) {
                closeTunnelHandler(s, handler);
                return;
            }
            countMetrics(200, block.length);
            // 200 响应头已入队；Poller 线程随后安装 handler（先 @OnOpen，再按序投递已缓冲 DATA）。
            connection.channel().poller().addEvent(() -> attachTunnel(s, handler));
        }

        @Override
        public void reject(int status, String detail) {
            reject(status, detail, Map.of());
        }

        @Override
        public void reject(int status, String detail, Map<String, String> responseHeaders) {
            if (responded) {
                throw new IllegalStateException("HTTP/2 upgrade exchange already completed");
            }
            responded = true;
            rejectTunnel(s, status, detail, responseHeaders);
        }
    }

    /**
     * 追加扩展 CONNECT 的 200 响应头：小写化、跳过连接级头；握手关键头由协议实现负责。
     * N7 h2（2026-12-26）：非法 name / 含 CR/LF/NUL/其它 CTL 的 value 不再静默丢弃 → {@link IllegalArgumentException}
     * （调用方 {@link TunnelExchange#accept} 转 RST_STREAM(INTERNAL_ERROR)，不发出非法头）。
     */
    private static void appendUpgradeResponseHeaders(List<Hpack.Header> hs,
                                                     Map<String, List<String>> responseHeaders) {
        if (responseHeaders == null) {
            return;
        }
        for (Map.Entry<String, List<String>> e : responseHeaders.entrySet()) {
            String name = e.getKey();
            if (name == null || name.isEmpty()) {
                throw new IllegalArgumentException("Illegal response header name [" + name + "]");
            }
            if (e.getValue() == null) {
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.equals("connection") || lower.equals("upgrade") || lower.equals("keep-alive")
                    || lower.equals("proxy-connection") || lower.equals("transfer-encoding")
                    || lower.equals("content-length")) {
                continue;
            }
            validateResponseHeaderName(name);
            for (String value : e.getValue()) {
                if (value == null) {
                    continue;
                }
                validateResponseHeaderValue(lower, value);
                hs.add(new Hpack.Header(lower, value));
            }
        }
    }

    /** 拒绝扩展 CONNECT：回普通 HTTP 响应（status + 正文）并 END_STREAM 结束该流；不影响连接上其它流。 */
    private void rejectTunnel(Stream s, int status, String detail, Map<String, String> extraHeaders) {
        if (s.cancelled || closed || s.tunnelEndSent) {
            return;
        }
        try {
            String text = detail == null || detail.isEmpty() ? ("HTTP " + status) : detail;
            byte[] body = (text.endsWith("\n") ? text : text + "\n").getBytes(StandardCharsets.UTF_8);
            List<Hpack.Header> hs = new ArrayList<>();
            hs.add(new Hpack.Header(":status", Integer.toString(status)));
            if (extraHeaders != null) {
                for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null) {
                        continue;
                    }
                    validateResponseHeaderName(e.getKey());
                    validateResponseHeaderValue(e.getKey(), e.getValue());
                    hs.add(new Hpack.Header(e.getKey().toLowerCase(Locale.ROOT), e.getValue()));
                }
            }
            hs.add(new Hpack.Header("content-type", "text/plain; charset=utf-8"));
            hs.add(new Hpack.Header("content-length", Integer.toString(body.length)));
            hs.add(new Hpack.Header("date", HttpDate.now()));
            addServerHeader(hs);
            byte[] block = hpackEncoder.encode(hs);
            sendHeaderBlock(s.id, block, false);
            sendFrame(DATA, FLAG_END_STREAM, s.id, body);
            markResponseDone(s);
            countMetrics(status, block.length + body.length);
        } catch (IllegalArgumentException e) {
            LOG.warn("HTTP/2 stream {}: invalid tunnel reject response header/value: {}", s.id, e.getMessage());
            abortStream(s, INTERNAL_ERROR);
        }
    }

    /**
     * Poller 线程：200 响应头入队后安装隧道处理器。先置 handler 并调用 {@code onUpgrade}（@OnOpen），
     * 再按序投递握手期间到达的 DATA 字节；若客户端已提前 END_STREAM，则按对端关闭处理并结束本流。
     */
    private void attachTunnel(Stream s, UpgradeHandler handler) {
        if (s.cancelled || closed || s.tunnelEndSent || streams.get(s.id) != s) {
            closeTunnelHandler(s, handler);
            return;
        }
        s.tunnelHandler = handler;
        s.tunnelReady = true;
        byte[] pending;
        long pendingFlow;
        synchronized (s.tunnelInbound) {
            pending = s.tunnelInbound.toByteArray();
            s.tunnelInbound.reset();
            pendingFlow = s.tunnelInboundFlowBytes;
            s.tunnelInboundFlowBytes = 0;
        }
        try {
            handler.onUpgrade(pending.length == 0 ? ByteBuffer.allocate(0) : ByteBuffer.wrap(pending));
        } catch (Throwable t) {
            LOG.warn("HTTP/2 stream {}: tunnel handler onUpgrade failed: {}", s.id, t.toString());
            closeTunnelHandler(s, handler);
            endTunnelStream(s);
            return;
        }
        if (s.cancelled || s.tunnelEndSent || closed) {
            closeTunnelHandler(s, handler);
            return;
        }
        // 2026-12-26 R6 审查 H7：握手前 DATA 的流级窗口延后到投递（onUpgrade）后才归还；若已 END_STREAM 则无需归还。
        if (pendingFlow > 0 && !s.remoteClosed) {
            sendWindowUpdate(s.id, (int) Math.min(pendingFlow, Integer.MAX_VALUE - 1L));
        }
        if (s.remoteClosed) {
            deliverTunnelEnd(s);
        }
    }

    /** Poller 线程：把一条 DATA 载荷投递给隧道处理器（握手未完成时先缓冲，保持字节顺序）。 */
    private void deliverTunnelData(Stream s, byte[] data) {
        UpgradeHandler handler = s.tunnelHandler;
        if (handler != null) {
            try {
                handler.onData(ByteBuffer.wrap(data));
            } catch (Throwable t) {
                LOG.warn("HTTP/2 stream {}: tunnel handler onData failed: {}", s.id, t.toString());
                closeTunnelHandler(s, handler);
                endTunnelStream(s);
            }
            return;
        }
        synchronized (s.tunnelInbound) {
            s.tunnelInbound.writeBytes(data);
        }
    }

    /** Poller 线程：对端 END_STREAM → 按连接关闭处理（无 close 握手时 WS 侧回 1006）并结束本端流。 */
    private void deliverTunnelEnd(Stream s) {
        UpgradeHandler handler = s.tunnelHandler;
        if (handler == null) {
            return; // attachTunnel 会按 remoteClosed 处理
        }
        closeTunnelHandler(s, handler);
        endTunnelStream(s);
    }

    /** 结束隧道本端：若还有待发字节，冲刷完再带 END_STREAM；否则立刻发空 DATA(END_STREAM)。 */
    private void endTunnelStream(Stream s) {
        synchronized (flowLock) {
            if (s.tunnelEndSent) {
                return;
            }
            if (s.cancelled || closed) {
                streams.remove(s.id, s);
                return;
            }
            s.tunnelEndQueued = true;
            flushTunnelLocked(s);
        }
    }

    /** 隧道写侧 send（任意线程）：入队 WS 帧字节并按流控窗口发出 DATA 帧（不结束流）。 */
    private void tunnelSend(Stream s, ByteBuffer data) {
        if (data == null || !data.hasRemaining()) {
            return;
        }
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        synchronized (flowLock) {
            if (s.cancelled || s.tunnelEndSent || closed) {
                return;
            }
            s.tunnelOutbound.addLast(bytes);
            s.tunnelOutQueued += bytes.length;
            flushTunnelLocked(s);
        }
    }

    /** 隧道写侧 close（任意线程）：已入队字节之后发送 END_STREAM（只结束本流，不关闭连接）。 */
    private void tunnelClose(Stream s) {
        synchronized (flowLock) {
            if (s.cancelled || s.tunnelEndSent || closed) {
                return;
            }
            s.tunnelEndQueued = true;
            flushTunnelLocked(s);
        }
    }

    /** 流控感知地发送隧道的待发 WS 帧字节（flowLock 已持有）；关闭请求 → 末块/空 DATA 带 END_STREAM。 */
    private void flushTunnelLocked(Stream s) {
        if (s.cancelled || s.tunnelEndSent) {
            return;
        }
        while (s.tunnelOutQueued > 0) {
            long allowed = Math.min(connSendWindow, s.sendWindow);
            int max = peerMaxFrameSize;
            if (allowed <= 0 || max <= 0) {
                break;
            }
            int n = (int) Math.min(Math.min(max, allowed), s.tunnelOutQueued);
            if (n <= 0) {
                break;
            }
            byte[] chunk = takeTunnelBytes(s, n);
            boolean last = s.tunnelEndQueued && s.tunnelOutQueued == 0;
            sendFrame(DATA, last ? FLAG_END_STREAM : 0, s.id, chunk);
            connSendWindow -= n;
            s.sendWindow -= n;
            if (last) {
                finishTunnelSent(s);
                return;
            }
        }
        if (s.tunnelEndQueued && s.tunnelOutQueued == 0) {
            sendFrame(DATA, FLAG_END_STREAM, s.id, new byte[0]);
            finishTunnelSent(s);
        }
    }

    private static byte[] takeTunnelBytes(Stream s, int n) {
        byte[] out = new byte[n];
        int off = 0;
        while (off < n) {
            byte[] head = s.tunnelOutbound.peekFirst();
            if (head == null) {
                break; // 不应发生（tunnelOutQueued 与队列总字节一致）
            }
            int avail = head.length - s.tunnelOutOffset;
            int take = Math.min(avail, n - off);
            System.arraycopy(head, s.tunnelOutOffset, out, off, take);
            off += take;
            s.tunnelOutOffset += take;
            s.tunnelOutQueued -= take;
            if (s.tunnelOutOffset >= head.length) {
                s.tunnelOutbound.pollFirst();
                s.tunnelOutOffset = 0;
            }
        }
        return off == n ? out : Arrays.copyOf(out, off);
    }

    private void finishTunnelSent(Stream s) {
        s.tunnelEndSent = true;
        s.responseDone = true;
        streams.remove(s.id, s);
        if (goawaySent && streams.isEmpty() && !closed) {
            connection.closeAfterFlush();
        }
    }

    private void safeCloseTunnelHandler(Stream s) {
        closeTunnelHandler(s, s.tunnelHandler);
    }

    /**
     * R6 F-06：关闭隧道 handler 的 {@code onClose} 幂等入口（至多一次）。{@code handler} 显式传入以覆盖
     * 「尚未安装到 {@code s.tunnelHandler} 就在握手阶段失败」的情形。
     */
    private static void closeTunnelHandler(Stream s, UpgradeHandler handler) {
        if (handler == null || !s.tunnelHandlerClosed.compareAndSet(false, true)) {
            return;
        }
        safeCloseHandler(handler);
    }

    private static void safeCloseHandler(UpgradeHandler handler) {
        if (handler == null) {
            return;
        }
        try {
            handler.onClose();
        } catch (Throwable t) {
            LOG.debug("HTTP/2 tunnel handler onClose failed: {}", t.toString());
        }
    }

    // ==================================================================
    // DATA
    // ==================================================================

    private void handleData(int flags, int streamId, byte[] payload) {
        if (streamId == 0) {
            throw new ConnError(PROTOCOL_ERROR, "DATA on stream 0");
        }
        Stream s = streams.get(streamId);
        if (s == null) {
            if (isIdleStream(streamId)) {
                // 2026-12-26 R8 R6-HTTP-19（RFC 9113 §5.1/§6.1）：idle 流上的 DATA → 连接错误 PROTOCOL_ERROR
                throw new ConnError(PROTOCOL_ERROR, "DATA on idle stream " + streamId);
            }
            // 2026-12-26 第三轮 C m-4：已关闭/被拒绝（如 Expect 417、413 已回错误响应）的流仍可能收到在途 DATA。
            // RFC 9113 §6.9.1：接收方必须为已关闭流上收到的 DATA 计入连接级流控窗口 → 归还连接窗口
            // （原实现直接 return → 连接窗口泄漏，持续发 DATA 会把连接窗口耗尽，拖死后续大响应 / 新流）。
            // 流已关闭 → 流级窗口无需归还；DATA 载荷按规范忽略（不派发、不进入应用），连接保持可用。
            if (payload.length > 0) {
                sendWindowUpdate(0, payload.length);
            }
            return;
        }
        // 流级读超时（2026-12-26）：该流收到 DATA 即视为入站进展（半开请求流重置计时；流式请求体同理）
        s.lastInboundActivityMs = System.currentTimeMillis();
        if (s.remoteClosed) {
            // DATA after END_STREAM：仍须计入连接级流控（RFC 9113 §6.9.1）→ 归还连接窗口后再按流错误 STREAM_CLOSED 处理
            if (payload.length > 0) {
                sendWindowUpdate(0, payload.length);
            }
            throw new StreamError(STREAM_CLOSED, "DATA after END_STREAM");
        }
        int p = 0;
        int end = payload.length;
        if ((flags & FLAG_PADDED) != 0) {
            if (end < 1) {
                throw new ConnError(PROTOCOL_ERROR, "DATA padding missing");
            }
            int pad = payload[0] & 0xff;
            p = 1;
            end -= pad;
            if (end < p) {
                throw new ConnError(PROTOCOL_ERROR, "DATA padding exceeds payload");
            }
        }
        byte[] data = Arrays.copyOfRange(payload, p, end);
        boolean endStream = (flags & FLAG_END_STREAM) != 0;

        // 接收流控（2026-12-26 第三轮 D）：连接窗口对所有路径立即归还（padding 亦计入；含上面的 s == null 分支）。
        int flowBytes = payload.length;
        if (flowBytes > 0) {
            sendWindowUpdate(0, flowBytes);
        }
        if (s.tunnel) {
            // RFC 8441：DATA 载荷即 WebSocket 帧字节；握手完成前先缓冲，attach 后按序投递。
            // 2026-12-26 R6 审查 H7（Major）：旧实现在握手前也立即归还流级窗口 → 客户端可无视窗口无限灌入
            // 无界 tunnelInbound。现：握手前仅缓冲、不归还流级窗口（自然背压），并设 256 KiB 硬上限；
            // 仅当 handler 已安装（数据同步交付）后才按 flowBytes 归还；attach 时再归还已缓冲 flow 字节。
            if (s.tunnelHandler != null) {
                if (data.length > 0) {
                    deliverTunnelData(s, data);
                }
                if (flowBytes > 0 && !endStream && !s.cancelled) {
                    sendWindowUpdate(streamId, flowBytes);
                }
            } else if (data.length > 0) {
                boolean overflow = false;
                synchronized (s.tunnelInbound) {
                    s.tunnelInbound.writeBytes(data);
                    s.tunnelInboundFlowBytes += flowBytes;
                    overflow = s.tunnelInboundFlowBytes > TUNNEL_PRE_HANDSHAKE_MAX_BYTES;
                }
                if (overflow) {
                    LOG.warn("HTTP/2 stream {}: pre-handshake tunnel DATA exceeds {} bytes (client ignored flow control)",
                            s.id, TUNNEL_PRE_HANDSHAKE_MAX_BYTES);
                    abortStream(s, FLOW_CONTROL_ERROR);
                    return;
                }
            } else if (flowBytes > 0 && !endStream) {
                // 仅 padding（无实际载荷）：无消费语义，可立即归还流级窗口
                sendWindowUpdate(streamId, flowBytes);
            }
            if (endStream) {
                s.remoteClosed = true;
                deliverTunnelEnd(s);
            }
            return;
        }
        if (s.requestBody != null) {
            // 2026-12-26 第三轮审查 B-2（RFC 9113 §6.9.1）：DATA 载荷的 Pad Length + Padding 也计入流控；
            // 流式路径的数据字节按消费进度归还（replenishRequestWindow），padding 字节无消费语义 → 立即归还流级窗口
            // （否则 padded 客户端流窗口只扣不还 → 死锁）。END_STREAM 后不再收 DATA，无需归还流级窗口。
            int padBytes = flowBytes - data.length;
            if (padBytes > 0 && !endStream) {
                sendWindowUpdate(streamId, padBytes);
            }
            // 流式请求体（2026-12-26 第三轮 D）：非阻塞喂入有界队列；流级窗口按消费进度归还（背压）；END_STREAM → finish
            handleStreamingData(s, data, endStream);
            return;
        }
        // ---- 既有全量缓冲路径（非流式请求）----
        if (flowBytes > 0 && !endStream) {
            sendWindowUpdate(streamId, flowBytes);
        }
        long limit = config.maxRequestBodySize();
        // 2026-12-26 R8 R6-HTTP-12：maxRequestBodySize=0 语义与 h1 统一（0 = 禁止任何正 body → 413），
        // 不再用 `limit > 0` 把 0 当成不限；默认 10 MiB 与既有超限行为不变。
        if (limit >= 0 && (long) s.body.size() + data.length > limit) {
            // 超限：响应 413 并放弃该流（不再读取后续 DATA）
            s.cancelled = true;
            streams.remove(streamId, s);
            respondSimple(streamId, 413, "413 Payload Too Large\n", s.message.method() == HttpMethod.HEAD);
            return;
        }
        // 2026-12-26 R6 审查 H2（Major）：全量缓冲路径同样校验声明 Content-Length（此前完全不校验）。
        long declared = s.declaredRequestLength;
        long total = (long) s.body.size() + data.length;
        if (declared >= 0 && total > declared) {
            throw new StreamError(PROTOCOL_ERROR, "request body exceeds declared content-length " + declared);
        }
        if (endStream && declared >= 0 && total != declared) {
            throw new StreamError(PROTOCOL_ERROR, "request body length " + total
                    + " != declared content-length " + declared);
        }
        if (data.length > 0) {
            s.body.writeBytes(data);
        }
        if (endStream) {
            s.remoteClosed = true;
            s.trailerFieldsReady = true;
            s.message.body(s.body.toByteArray());
            dispatchStream(s);
        }
    }

    /**
     * 流式请求体 DATA 处理（2026-12-26 第三轮 D；Poller 线程，非阻塞）：把已解码的 body 字节写入
     * {@link StreamingRequestBody} 有界队列（{@code offer} 永不阻塞）；累计字节用于 {@code maxRequestBodySize}
     * 413 与声明 Content-Length 一致性校验；END_STREAM / 尾随 HEADERS 时 {@code finish()} 唤醒读者；
     * 仅在应用消费掉队列字节后按进度归还流级窗口（见 {@link #replenishRequestWindow}）→ 客户端流窗口
     * 自然耗尽形成背压，队列有界、不整包缓冲。
     *
     * <p>连接级窗口已在调用方（{@link #handleData}）立即归还。超限 / 声明长度不符 → 停止该流并唤醒读者
     * （读者收到 {@link IOException}）；413 保持既有语义（响应 413 + 放弃流）。</p>
     */
    private void handleStreamingData(Stream s, byte[] data, boolean endStream) {
        StreamingRequestBody body = s.requestBody;
        if (data.length > 0) {
            s.requestBytesReceived += data.length;
            long limit = config.maxRequestBodySize();
            // 2026-12-26 R8 R6-HTTP-12：limit >= 0 都执行（0 = 禁止任何正 body → 413），与 h1 语义一致。
            if (limit >= 0 && s.requestBytesReceived > limit) {
                // 超限：413 语义与既有缓冲路径一致（回 413 并放弃该流）；唤醒被阻塞的读者，不再处理后续 DATA
                s.cancelled = true;
                streams.remove(s.id, s);
                body.fail(new IOException("Request body exceeds maxRequestBodySize (" + limit + ")"));
                respondSimple(s.id, 413, "413 Payload Too Large\n",
                        s.message.method() == HttpMethod.HEAD);
                return;
            }
            long declared = s.declaredRequestLength;
            if (declared >= 0 && s.requestBytesReceived > declared) {
                // 声明 Content-Length < 实际 DATA 字节：协议错误（流错误 PROTOCOL_ERROR），不派发成功响应
                s.cancelled = true;
                streams.remove(s.id, s);
                body.fail(new IOException("Request body exceeds declared content-length " + declared));
                sendRst(s.id, PROTOCOL_ERROR);
                return;
            }
            if (data.length > body.availableCapacity()) {
                // 队列满（客户端无视流控窗口继续发送）→ 流错误 FLOW_CONTROL_ERROR，避免无界内存
                s.cancelled = true;
                streams.remove(s.id, s);
                body.fail(new IOException("Request body exceeds flow control window"));
                sendRst(s.id, FLOW_CONTROL_ERROR);
                return;
            }
            body.offer(data);
        }
        if (endStream) {
            long declared = s.declaredRequestLength;
            if (declared >= 0 && s.requestBytesReceived != declared) {
                // END_STREAM 时实际字节 < 声明 Content-Length → 协议错误（流错误 PROTOCOL_ERROR）
                s.cancelled = true;
                streams.remove(s.id, s);
                body.fail(new IOException("Request body length " + s.requestBytesReceived
                        + " != declared content-length " + declared));
                sendRst(s.id, PROTOCOL_ERROR);
                return;
            }
            s.remoteClosed = true;
            s.trailerFieldsReady = true;
            body.finish();
            return;
        }
        // 按已消费字节归还流级窗口（未消费的字节不归还 → 客户端流窗口耗尽 → 自然背压）
        replenishRequestWindow(s);
    }

    /**
     * 流式请求体：按应用已消费的字节归还流级窗口（2026-12-26 第三轮 D；Poller 线程）。
     *
     * <p>可归还量 = 已收到 − 已归还 − 队列/当前块中尚未被消费者取走的字节（{@link StreamingRequestBody#bufferedBytes()}）。
     * 应用读得慢 / 不读 → 不归还 → 客户端流级窗口（初始 65535）耗尽而暂停发送；队列因此有界（≤ 初始窗口 +
     * 在途帧），不会整包缓冲，也不会无限增长。END_STREAM 后流级窗口无需归还（不再收 DATA）；连接级窗口始终即时归还。</p>
     */
    private void replenishRequestWindow(Stream s) {
        StreamingRequestBody body = s.requestBody;
        if (body == null || s.cancelled || s.remoteClosed || closed) {
            return;
        }
        if (streams.get(s.id) != s) {
            return;
        }
        long buffered = body.bufferedBytes();
        long ackable = s.requestBytesReceived - s.requestWindowAcked - buffered;
        if (ackable <= 0) {
            return;
        }
        long inc = Math.min(ackable, Integer.MAX_VALUE - 1L);
        s.requestWindowAcked += inc;
        sendWindowUpdate(s.id, (int) inc);
    }

    // ==================================================================
    // 派发与响应
    // ==================================================================

    private void startUpgradeStream1() {
        HttpRequestMessage message = upgradeRequest;
        if (message == null) {
            return;
        }
        message.version(HttpVersion.HTTP_2);
        for (String h : CONNECTION_SPECIFIC) {
            message.headers().remove(h);
        }
        Stream stream = new Stream(1, message);
        synchronized (flowLock) {
            stream.sendWindow = peerInitialWindow;
            streams.put(1, stream);
        }
        lastStreamId = 1;
        stream.remoteClosed = true;
        dispatchStream(stream);
    }

    private void dispatchStream(Stream s) {
        if (s.dispatched || s.cancelled) {
            return;
        }
        s.dispatched = true;
        try {
            endpoint.workerPool().execute(() -> processStream(s));
        } catch (RejectedExecutionException e) {
            // 2026-12-26 R6 审查 F2（Major）：旧实现先置 s.cancelled=true 再 sendResponse(503)，而 sendResponse
            // 首行 `if (s.cancelled || closed) return;` → 503 永不发出（无响应无 RST）。改为先发 503（由
            // markResponseDone 负责移除 streams / 必要时唤醒请求体读者），再兜底清理。
            ConnectorResponseImpl resp = new ConnectorResponseImpl();
            fillError(resp, 503);
            resp.message().headers().set("Retry-After", "1");
            MetricsRegistry m = endpoint.metrics();
            if (m != null) {
                m.counter(MetricNames.HTTP_REJECTED).increment();
            }
            sendResponse(s, resp);
            // 兜底：连接已关闭 / sendResponse 未发送时仍要清理流表与阻塞读者（幂等）
            s.cancelled = true;
            streams.remove(s.id, s);
            StreamingRequestBody body = s.requestBody;
            if (body != null) {
                body.fail(new IOException("HTTP/2 worker pool rejected the request"));
            }
        }
    }

    private void processStream(Stream s) {
        if (s.cancelled) {
            return;
        }
        // 优雅关闭 drain（2026-12-26）：计入 in-flight（覆盖业务处理 + 响应帧入队）；draining 时新流 → 503
        boolean allowed = endpoint.enterRequest();
        try {
            if (!allowed) {
                ConnectorResponseImpl rejected = new ConnectorResponseImpl();
                fillError(rejected, 503);
                rejected.message().headers().set("Retry-After", "1");
                sendResponse(s, rejected);
                return;
            }
            // 2026-12-26 第三轮 D/E：流式请求体（可能为 null → 既有全量缓冲）+ 延迟求值的请求 trailers 来源
            ConnectorRequestImpl request = new ConnectorRequestImpl(s.message, connection.channel(), null,
                    s.requestBody, () -> s.trailerFields, () -> s.trailerFieldsReady);
            request.attribute("owc.connection.id", Long.toString(connection.id()));
            // HTTP/2 服务端推送（Servlet 6.0 PushBuilder）：仅客户端发起的奇数流（父流）可承载 PUSH_PROMISE；
            // 推送流（偶数）内部的嵌套推送不支持（JDK 客户端亦拒绝偶数父流上的 PUSH_PROMISE）。
            if ((s.id & 1) == 1 && !s.tunnel) {
                request.pushHandler((method, path, query, headers) ->
                        pushStream(s, method, path, query, headers));
            }
            ConnectorResponseImpl response = new ConnectorResponseImpl();
            // 应用层流式响应（2026-12-26）：绑定 sink；首个 flush 发 HEADERS，之后增量 DATA
            response.enableStreaming(new StreamSinkImpl(s));
            try {
                endpoint.adapter().service(request, response);
            } catch (Throwable t) {
                LOG.warn("HTTP/2 stream {}: request adapter failed: {}", s.id, t.toString());
                if (!response.isStreamingStarted()) {
                    fillError(response, 500);
                }
            }
            if (s.cancelled) {
                return;
            }
            if (response.isStreamingStarted()) {
                // 流式响应已发 HEADERS：剩余字节 + END_STREAM 由 finishStreaming 收尾（ContainerAdapter.commit
                // 通常已调用；此处幂等兜底，兼容未走 ContainerAdapter 的 RequestAdapter）。
                response.finishStreaming();
                return;
            }
            sendResponse(s, response);
        } finally {
            endpoint.exitRequest();
        }
    }

    // ==================================================================
    // HTTP/2 服务端推送（RFC 9113 §8.4；Servlet 6.0 PushBuilder）
    // ==================================================================

    /**
     * 对父流 {@code parent} 发起一次服务端推送：校验 & 编码推送请求头 → 分配下一个偶数流号 → 在父流上发送
     * PUSH_PROMISE（必要时 CONTINUATION）→ 创建推送流并派发到容器管线（与普通 GET 完全同一条
     * {@link #processStream} / {@code RequestAdapter} 路径，由 DefaultServlet 等产生真实响应）。
     *
     * <p>线程：由父流 Worker 线程在 {@code PushBuilder.push()} 内调用。只做入队（非阻塞）；是否真正得到推送响应
     * 由客户端决定（客户端可 RST_STREAM / SETTINGS_ENABLE_PUSH=0 拒绝）。</p>
     *
     * @return true = PUSH_PROMISE 已入队；false = 当前连接/父流状态不允许推送（静默忽略，符合 PushBuilder.push 语义）
     */
    private boolean pushStream(Stream parent, String methodName, String rawPath, String queryString,
                               Map<String, List<String>> headers) {
        if (parent == null || parent.cancelled || parent.responseDone) {
            return false;
        }
        if (closed || goawayReceived || goawaySent || !peerEnablePush || (parent.id & 1) == 0) {
            return false;
        }
        HttpMethod method = methodName == null ? null : HttpMethod.fromName(methodName);
        if (method != HttpMethod.GET && method != HttpMethod.HEAD) {
            return false;
        }
        if (rawPath == null || rawPath.isEmpty() || rawPath.charAt(0) != '/') {
            return false;
        }
        String pathPart = rawPath;
        String pathQuery = null;
        int q = rawPath.indexOf('?');
        if (q >= 0) {
            pathPart = rawPath.substring(0, q);
            pathQuery = rawPath.substring(q + 1);
        }
        String mergedQuery;
        boolean hasPathQuery = pathQuery != null && !pathQuery.isEmpty();
        boolean hasQuery = queryString != null && !queryString.isEmpty();
        if (!hasPathQuery) {
            mergedQuery = hasQuery ? queryString : null;
        } else if (!hasQuery) {
            mergedQuery = pathQuery;
        } else {
            mergedQuery = pathQuery + "&" + queryString;
        }
        String fullPath = mergedQuery == null ? pathPart : pathPart + "?" + mergedQuery;
        String authority = parent.message.header("host");
        if (authority == null || authority.isEmpty()) {
            return false;
        }
        try {
            validateRequestHeaderValue(":path", fullPath);
        } catch (StreamError e) {
            return false;
        }
        String scheme = connection.channel().isTls() ? "https" : "http";

        List<Hpack.Header> pseudo = new ArrayList<>(4);
        pseudo.add(new Hpack.Header(":method", method.name()));
        pseudo.add(new Hpack.Header(":scheme", scheme));
        pseudo.add(new Hpack.Header(":authority", authority));
        pseudo.add(new Hpack.Header(":path", fullPath));
        List<Hpack.Header> regular = new ArrayList<>();
        if (headers != null) {
            for (Map.Entry<String, List<String>> e : headers.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                String name = e.getKey().toLowerCase(Locale.ROOT);
                if (name.isEmpty() || name.equals("host") || name.equals("content-length")
                        || isConnectionSpecific(name)) {
                    continue;
                }
                if (name.equals("te")) {
                    // RFC 9113 §8.2.2：HTTP/2 请求中 TE 仅允许值 "trailers"（大小写不敏感、可 trim）；
                    // 其它值（如 gzip）丢弃，避免服务端发出非法 PUSH_PROMISE 字段（客户端可 RST PROTOCOL_ERROR）。
                    for (String value : e.getValue()) {
                        if (value != null && "trailers".equalsIgnoreCase(value.trim())) {
                            regular.add(new Hpack.Header("te", "trailers"));
                        }
                    }
                    continue;
                }
                if (!isValidPushHeaderName(name)) {
                    continue;
                }
                for (String value : e.getValue()) {
                    if (value == null) {
                        continue;
                    }
                    try {
                        validateRequestHeaderValue(name, value);
                    } catch (StreamError invalid) {
                        continue;
                    }
                    regular.add(new Hpack.Header(name, value));
                }
            }
        }
        // 伪头与普通头合并编码为同一 Header Block（同一个 PUSH_PROMISE 片段序列）。
        List<Hpack.Header> all = new ArrayList<>(pseudo.size() + regular.size());
        all.addAll(pseudo);
        all.addAll(regular);
        byte[] block = hpackEncoder.encode(all);

        HttpRequestMessage message = new HttpRequestMessage();
        message.method(method);
        message.requestTarget(fullPath);
        String normalizedPath;
        try {
            normalizedPath = Http11RequestParser.normalizePath(pathPart);
        } catch (HttpProtocolException e) {
            return false;
        }
        message.path(normalizedPath);
        message.queryString(mergedQuery);
        message.version(HttpVersion.HTTP_2);
        for (Hpack.Header h : regular) {
            message.headers().add(h.name(), h.value());
        }
        message.headers().set("host", authority);

        int promisedId;
        Stream pushed;
        synchronized (flowLock) {
            if (parent.cancelled || parent.responseDone || closed || goawayReceived || goawaySent
                    || !peerEnablePush) {
                return false;
            }
            // R7 SR4-02：对端 SETTINGS_MAX_CONCURRENT_STREAMS 限制本端可发起的并发流（推送流）。
            // 已打开（含 reserved→本实现创建即派发）的偶数推送流数达到限额 → 不写 PUSH_PROMISE、不建流、不消耗流号。
            if (peerMaxConcurrentStreams >= 0
                    && countOpenPushedStreamsLocked() >= peerMaxConcurrentStreams) {
                return false;
            }
            // 每连接推送总数硬上限（默认 32；系统属性可调）：防应用循环 push 无界放大 streams/队列。
            if (maxPushStreamsPerConnection > 0 && pushStreamsCreated >= maxPushStreamsPerConnection) {
                return false;
            }
            promisedId = nextPushStreamId;
            if (promisedId <= 0 || promisedId > 0x7fffffff || streams.containsKey(promisedId)) {
                return false;
            }
            nextPushStreamId = promisedId + 2;
            maxPushedStreamId = promisedId;
            pushStreamsCreated++;
            Stream ps = new Stream(promisedId, message);
            ps.sendWindow = peerInitialWindow;
            ps.remoteClosed = true;
            ps.trailerFieldsReady = true;
            streams.put(promisedId, ps);
            // RFC 9113 §8.4：PUSH_PROMISE 必须在父流响应关闭前发出；帧在 frameLock 内成块原子入队。
            sendPushPromiseLocked(parent.id, promisedId, block);
            pushed = ps;
        }
        // 推送流按普通请求派发到容器管线：DefaultServlet 等生成真实响应，经同一连接独立流写回。
        dispatchStream(pushed);
        return true;
    }

    /** 当前已打开（未结束/未取消）的偶数推送流数；调用方须持有 flowLock（供 SR4-02 并发限额核对）。 */
    private int countOpenPushedStreamsLocked() {
        int n = 0;
        for (Stream s : streams.values()) {
            if ((s.id & 1) == 0 && !s.cancelled && !s.responseDone) {
                n++;
            }
        }
        return n;
    }

    /** 推送请求头名合法性（小写 token：非空、无 CTL/空格/':'；与 RFC 9113 §8.2 一致）。 */
    private static boolean isValidPushHeaderName(String name) {
        if (name.isEmpty()) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c <= ' ' || c >= 0x7f || c == ':' || (c >= 'A' && c <= 'Z')) {
                return false;
            }
        }
        return true;
    }

    /**
     * 发送 PUSH_PROMISE（+CONTINUATION）块。负载首 4 字节为 promised stream id（保留位清零），后接头块片段；
     * 按 peer MAX_FRAME_SIZE 切片，首帧容量减 4；整块在 frameLock 内原子发出，不与其它流的 HEADERS/CONTINUATION
     * 交错。调用方须持有 flowLock（锁序 flowLock → frameLock）。
     */
    private void sendPushPromiseLocked(int parentStreamId, int promisedStreamId, byte[] block) {
        int max = peerMaxFrameSize;
        int firstMax = Math.max(1, max - 4);
        byte[] prefix = new byte[] {
                (byte) ((promisedStreamId >>> 24) & 0x7f),
                (byte) ((promisedStreamId >>> 16) & 0xff),
                (byte) ((promisedStreamId >>> 8) & 0xff),
                (byte) (promisedStreamId & 0xff)
        };
        synchronized (frameLock) {
            int off = 0;
            boolean first = true;
            while (off < block.length) {
                int cap = first ? firstMax : max;
                int n = Math.min(cap, block.length - off);
                byte[] chunk = Arrays.copyOfRange(block, off, off + n);
                off += n;
                boolean last = off >= block.length;
                if (first) {
                    byte[] payload = new byte[4 + chunk.length];
                    System.arraycopy(prefix, 0, payload, 0, 4);
                    System.arraycopy(chunk, 0, payload, 4, chunk.length);
                    sendFrameLocked(PUSH_PROMISE, last ? FLAG_END_HEADERS : 0, parentStreamId, payload);
                    first = false;
                } else {
                    sendFrameLocked(CONTINUATION, last ? FLAG_END_HEADERS : 0, parentStreamId, chunk);
                }
            }
            if (block.length == 0) {
                sendFrameLocked(PUSH_PROMISE, FLAG_END_HEADERS, parentStreamId, prefix);
            }
        }
    }

    /**
     * 整包响应写回（N7 h2，2026-12-26）：响应头在发送前严格校验；非法 name / value（CR/LF/NUL/其它 CTL）/
     * 非法 {@code Server} 配置 → 不发出非法头，流以 {@code RST_STREAM(INTERNAL_ERROR)} 结束（连接保持可用，
     * Poller / Worker 不抛出未捕获异常）。HTTP/1.1 写回器对同样输入抛 {@link IllegalArgumentException}，
     * 由 Poller 事件日志记录（响应不写出）；h2 在此显式转成流错误（见 http2-design.md §12.1）。
     */
    private void sendResponse(Stream s, ConnectorResponseImpl response) {
        if (s.cancelled || closed) {
            return;
        }
        try {
            sendResponseUnchecked(s, response);
        } catch (IllegalArgumentException e) {
            LOG.warn("HTTP/2 stream {}: invalid response header/value: {}", s.id, e.getMessage());
            abortStream(s, INTERNAL_ERROR);
        }
    }

    private void sendResponseUnchecked(Stream s, ConnectorResponseImpl response) {
        if (s.cancelled || closed) {
            return;
        }
        HttpResponseMessage message = response.message();
        int status = message.statusCode();
        boolean fileBody = message.hasFileBody();
        byte[] body = fileBody ? new byte[0] : response.effectiveBody();
        long bodyLength = fileBody ? message.fileBodyLength() : body.length;
        boolean bodyForbidden = message.bodyForbidden();
        boolean head = s.message.method() == HttpMethod.HEAD;
        // 响应 trailers（2026-12-26 第三轮 E）：在发出任何帧之前求值 + 校验（非法 → IAE → sendResponse 转 RST）；
        // HEAD / 1xx / 204 / 304 不发送 trailer 段（无 END_STREAM 后的 trailer 位置 / 规范不建议）→ 不求值。
        Map<String, String> trailers = (bodyForbidden || head) ? Map.of() : evaluateResponseTrailers(response);
        // 响应体上限（2026-12-26 P2-4；系统属性 owc.http2.maxResponseBodyBytes，默认 64 MiB；<=0 不限）。
        // HEAD / 1xx / 204 / 304 无响应体，不参与上限；超限 → 尚未发任何帧，直接 RST_STREAM(INTERNAL_ERROR)。
        if (!bodyForbidden && !head && maxResponseBodyBytes > 0 && bodyLength > maxResponseBodyBytes) {
            LOG.warn("HTTP/2 stream {}: response body {} bytes exceeds limit {}; resetting stream",
                    s.id, bodyLength, maxResponseBodyBytes);
            abortStream(s, INTERNAL_ERROR);
            return;
        }
        long contentLength = bodyLength;
        String declaredLength = message.headers().get("content-length");
        if (head && declaredLength != null) {
            try {
                contentLength = Long.parseLong(declaredLength.trim());
            } catch (NumberFormatException ignored) {
                contentLength = bodyLength;
            }
        }

        List<Hpack.Header> hs = new ArrayList<>();
        hs.add(new Hpack.Header(":status", Integer.toString(status)));
        appendResponseHeaders(hs, message, false);
        appendDefaultHeaders(hs);
        if (!bodyForbidden) {
            hs.add(new Hpack.Header("content-length", Long.toString(contentLength)));
        }
        byte[] block = hpackEncoder.encode(hs);
        boolean responseEndStream = bodyForbidden || head || bodyLength == 0;

        if (responseEndStream) {
            if (!trailers.isEmpty()) {
                // 无响应体（GET/200 空体等）但有 trailers：HEADERS（不带 END_STREAM）→ trailing HEADERS(END_STREAM)
                sendHeaderBlock(s.id, block, false);
                s.responseTrailers = trailers;
                sendTrailersAndDoneLocked(s);
                countMetrics(status, block.length);
                return;
            }
            sendHeaderBlock(s.id, block, true);
            markResponseDone(s);
            countMetrics(status, block.length);
            return;
        }
        // 文件体（sendfile；2026-12-26）：开放文件通道，由 flushStreamLocked 按流控窗口分块读取；
        // 不再把整个文件读成 byte[]（大静态文件不整包入内存）。打开失败 → 尚未发任何帧，回落 500。
        FileChannel fileChannel = null;
        if (fileBody) {
            try {
                fileChannel = FileChannel.open(message.fileBodyPath(), StandardOpenOption.READ);
            } catch (IOException | RuntimeException e) {
                LOG.warn("HTTP/2 stream {}: cannot open response file {}: {}", s.id,
                        message.fileBodyPath(), e.toString());
                ConnectorResponseImpl fallback = new ConnectorResponseImpl();
                fillError(fallback, 500);
                sendResponse(s, fallback);
                return;
            }
        }
        sendHeaderBlock(s.id, block, false);
        synchronized (flowLock) {
            if (s.cancelled) {
                if (fileChannel != null) {
                    try {
                        fileChannel.close();
                    } catch (IOException ignored) {
                        // best effort
                    }
                }
                return;
            }
            if (fileBody) {
                s.pendingFile = message.fileBodyPath();
                s.pendingFileChannel = fileChannel;
                s.pendingFileOffset = message.fileBodyOffset();
                s.pendingFileLength = bodyLength;
            } else {
                s.pendingBody = body;
            }
            s.pendingOffset = 0;
            s.responseTrailers = trailers;
            flushStreamLocked(s);
        }
        countMetrics(status, block.length + bodyLength);
    }

    /**
     * 求值 + 校验响应 trailers（2026-12-26 第三轮 E）：读 {@link HttpResponseMessage#trailerFieldsSupplier()}
     * （Servlet {@code setTrailerFields} → ContainerAdapter → ConnectorResponse → HttpResponseMessage）。
     * supplier 抛运行时异常 → 记录 warn 并当作无 trailers（响应体已/即将正常收尾，不因旁路元数据失败而中断）；
     * 字段非法（空名/伪头/大写/非 token/连接级/禁字段/非法 value）→ {@link IllegalArgumentException}，由调用方
     * 转 {@code RST_STREAM(INTERNAL_ERROR)}（与 N7 响应头严格化口径一致：不发出非法 trailer）。名统一小写输出；
     * 同名多值按 Map 合并（不能重复 key；大小写变体合并为 {@code ", "} 连接）。返回不可变有序 map。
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
            LOG.warn("HTTP/2 response trailer supplier failed: {}", e.toString());
            return Map.of();
        }
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : raw.entrySet()) {
            String name = e.getKey();
            if (name == null) {
                throw new IllegalArgumentException("Illegal response trailer name [null]");
            }
            String lower = name.toLowerCase(Locale.ROOT);
            String value = e.getValue() == null ? "" : e.getValue();
            validateTrailerField(lower, value);
            normalized.merge(lower, value, (a, b) -> a + ", " + b);
        }
        return Collections.unmodifiableMap(normalized);
    }

    /**
     * 发送已校验的响应 trailers（trailing HEADERS，END_STREAM；2026-12-26 第三轮 E）并结束响应。
     * 调用方须已发完所有响应体 DATA（或不带 END_STREAM 的初始 HEADERS）；持有 flowLock（或处于单线程写回路径）。
     */
    private void sendTrailersAndDoneLocked(Stream s) {
        Map<String, String> trailers = s.responseTrailers;
        if (trailers == null || trailers.isEmpty()) {
            markResponseDone(s);
            return;
        }
        List<Hpack.Header> hs = new ArrayList<>(trailers.size());
        for (Map.Entry<String, String> e : trailers.entrySet()) {
            hs.add(new Hpack.Header(e.getKey(), e.getValue()));
        }
        sendHeaderBlock(s.id, hpackEncoder.encode(hs), true);
        s.responseTrailers = Map.of();
        markResponseDone(s);
    }

    /**
     * 追加响应头（普通整包响应与流式首帧共用）：跳过连接级头与由 h2 层统一生成的 date/server。
     * {@code includeContentLength} 为 false 时跳过 content-length（整包路径会按实际体长重新生成）；
     * 为 true 时原样保留应用声明的 content-length（流式路径：固定长度 DATA；未声明则不带）。
     *
     * <p><b>N7 h2 严格化（2026-12-26）</b>：非法 name（空 / 非 token：含空格、冒号、CR/LF/NUL/其它 CTL、非 ASCII）
     * 与非法 value（CR/LF/NUL 及除 HTAB 外的其它 CTL / DEL；RFC 9110 field-value）**不再静默丢弃**，
     * 而是抛 {@link IllegalArgumentException}；调用方（{@link #sendResponse} / {@link StreamSinkImpl#start}）
     * 在发出任何帧之前转成 {@code RST_STREAM(INTERNAL_ERROR)}。被 h2 统一管理的头（date/server/连接级）
     * 仍在校验前跳过（与 h1 对 managed header 的口径一致；{@code Server} 配置值由 {@link #addServerHeader} 校验）。</p>
     */
    private static void appendResponseHeaders(List<Hpack.Header> hs, HttpResponseMessage message,
                                              boolean includeContentLength) {
        for (String name : message.headers().names()) {
            if (name == null) {
                throw new IllegalArgumentException("Illegal response header name [null]");
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.equals("transfer-encoding")
                    || lower.equals("connection") || lower.equals("keep-alive")
                    || lower.equals("proxy-connection") || lower.equals("upgrade")
                    || lower.equals("date") || lower.equals("server")) {
                continue;
            }
            if (!includeContentLength && lower.equals("content-length")) {
                continue;
            }
            validateResponseHeaderName(name);
            for (String value : message.headers().values(name)) {
                validateResponseHeaderValue(lower, value);
                hs.add(new Hpack.Header(lower, value == null ? "" : value));
            }
        }
    }

    /** 追加 h2 层统一生成的 date / 可选 server 响应头（Server 值严格校验：含 CR/LF/NUL/CTL → IAE）。 */
    private void appendDefaultHeaders(List<Hpack.Header> hs) {
        hs.add(new Hpack.Header("date", HttpDate.now()));
        addServerHeader(hs);
    }

    /** 追加可选 {@code server} 响应头；配置值非法（CR/LF/NUL/其它 CTL/DEL）→ {@link IllegalArgumentException}。 */
    private void addServerHeader(List<Hpack.Header> hs) {
        String server = config.serverHeader();
        if (server != null && !server.isEmpty()) {
            validateResponseHeaderValue("server", server);
            hs.add(new Hpack.Header("server", server));
        }
    }

    /**
     * 响应头 name 校验（N7 h2，2026-12-26）：非空，且每个字符为 RFC 9110 token 字符（大小写 ASCII 字母/数字及
     * {@code !#$%&'*+-.^_`|~}）；拒绝空格/冒号/CR/LF/NUL/其它 CTL 与非 ASCII。调用方随后 lower-case 输出。
     */
    private static void validateResponseHeaderName(String name) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("Illegal response header name [" + name + "]");
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!isTokenChar(c)) {
                throw new IllegalArgumentException("Illegal response header name [" + name + "]");
            }
        }
    }

    private static boolean isTokenChar(char c) {
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
            return true;
        }
        return c == '!' || c == '#' || c == '$' || c == '%' || c == '&' || c == '\''
                || c == '*' || c == '+' || c == '-' || c == '.' || c == '^' || c == '_'
                || c == '`' || c == '|' || c == '~';
    }

    /**
     * 响应头 value 校验（N7 h2，2026-12-26；RFC 9110 field-value）：拒绝 CR / LF / NUL 以及除 HTAB 外的
     * 其它 CTL（0x00–0x08、0x0A–0x1F）与 DEL（0x7F）；HTAB/SP/VCHAR/obs-text 允许。与 h1 写回器相比，
     * h2 额外拒绝 CR/LF/NUL 之外的 CTL 与 DEL（h1 仅拒绝 CR/LF/NUL，见 http2-design.md §12.1）。
     */
    private static void validateResponseHeaderValue(String name, String value) {
        if (value == null) {
            return;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < 0x20 && c != '\t') || c == 0x7f) {
                throw new IllegalArgumentException("Illegal character in response header [" + name + "]");
            }
        }
    }

    /**
     * 流式响应首帧（2026-12-26）：发送 HEADERS（状态 + 当前响应头；应用已声明的 Content-Length 原样保留，
     * 未声明则不带 —— h2 以 END_STREAM 定界，无需 chunked）。调用方须持有 flowLock；仅首次调用。
     */
    private void sendStreamingHeadersLocked(Stream s, ConnectorResponseImpl response) {
        if (s.cancelled || s.responseDone || s.streaming || s.pendingFile != null || s.tunnel) {
            return;
        }
        HttpResponseMessage message = response.message();
        int status = message.statusCode();
        // 声明的 Content-Length（流式路径原样保留；必须为单一非负十进制整数；与实际发送字节不一致 → RST）。
        long declared = -1;
        boolean firstCl = true;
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
            if (!firstCl && parsed != declared) {
                throw new IllegalArgumentException("Conflicting response content-length values");
            }
            declared = parsed;
            firstCl = false;
        }
        List<Hpack.Header> hs = new ArrayList<>();
        hs.add(new Hpack.Header(":status", Integer.toString(status)));
        appendResponseHeaders(hs, message, true);
        appendDefaultHeaders(hs);
        byte[] block = hpackEncoder.encode(hs);
        s.declaredContentLength = declared;
        s.streaming = true;
        // 响应 trailers（2026-12-26 第三轮 E）：首帧前求值 + 校验（非法 → IAE → StreamSinkImpl.start 转 RST）；
        // 在流收尾（END_STREAM）时以 trailing HEADERS 发送（见 flushStreamingLocked）。
        s.responseTrailers = evaluateResponseTrailers(response);
        sendHeaderBlock(s.id, block, false);
        countMetrics(status, block.length);
    }

    /** 响应体字节计数（流式响应逐帧累加；请求/错误计数已在首帧计入）。 */
    private void countBodyBytes(int n) {
        if (n <= 0) {
            return;
        }
        MetricsRegistry m = endpoint.metrics();
        if (m != null) {
            m.counter(MetricNames.HTTP_BYTES_SENT).add(n);
        }
    }

    /**
     * 应用层流式响应 sink（2026-12-26）：把 {@link ConnectorResponse} 的增量 flush 转成 HEADERS / DATA。
     * 调用线程为请求 worker / 异步线程；流状态与待发队列均在 flowLock 下修改。窗口不足的字节暂存队列，
     * WINDOW_UPDATE 到达（Poller 线程）后由 flushStreamLocked → flushStreamingLocked 继续发送，调用线程不阻塞。
     */
    private final class StreamSinkImpl implements ConnectorResponseImpl.StreamSink {
        private final Stream s;

        StreamSinkImpl(Stream s) {
            this.s = s;
        }

        @Override
        public void start(ConnectorResponseImpl response) {
            synchronized (flowLock) {
                if (s.cancelled || s.responseDone || s.streaming || s.tunnel) {
                    return;
                }
                try {
                    sendStreamingHeadersLocked(s, response);
                } catch (IllegalArgumentException e) {
                    // 非法响应头 / 非法 Server / 非法 content-length：未发任何帧；RST_STREAM(INTERNAL_ERROR)。
                    LOG.warn("HTTP/2 stream {}: invalid streaming response header/value: {}", s.id, e.getMessage());
                    abortStream(s, INTERNAL_ERROR);
                    throw e;
                }
            }
        }

        @Override
        public void flush(byte[] chunk) {
            synchronized (flowLock) {
                if (s.cancelled || s.responseDone || s.tunnel || !s.streaming) {
                    return;
                }
                if (chunk.length > 0) {
                    if (exceedsResponseBodyLimitLocked(s, chunk.length)) {
                        return;
                    }
                    s.streamChunks.addLast(new PendingChunk(chunk));
                    s.queuedBodyBytes += chunk.length;
                }
                flushStreamingLocked(s);
            }
        }

        @Override
        public void finish(byte[] remaining) {
            synchronized (flowLock) {
                if (s.cancelled || s.responseDone || s.tunnel || !s.streaming) {
                    return;
                }
                if (remaining.length > 0) {
                    if (exceedsResponseBodyLimitLocked(s, remaining.length)) {
                        return;
                    }
                    s.streamChunks.addLast(new PendingChunk(remaining));
                    s.queuedBodyBytes += remaining.length;
                }
                s.streamEndRequested = true;
                flushStreamingLocked(s);
            }
        }
    }

    /**
     * 流式响应体上限（2026-12-26 P2-4）：已发送 + 待发队列 + 本次新增 > 上限 → RST_STREAM(INTERNAL_ERROR)
     * 并释放队列/流；返回 true 表示已中止（调用方不再入队）。默认 64 MiB，系统属性
     * {@code owc.http2.maxResponseBodyBytes} 覆盖（<=0 不限）。
     */
    private boolean exceedsResponseBodyLimitLocked(Stream s, int add) {
        if (maxResponseBodyBytes <= 0) {
            return false;
        }
        if (s.sentBodyBytes + s.queuedBodyBytes + add > maxResponseBodyBytes) {
            LOG.warn("HTTP/2 stream {}: streaming response body exceeds limit {} bytes; resetting stream",
                    s.id, maxResponseBodyBytes);
            abortStream(s, INTERNAL_ERROR);
            return true;
        }
        return false;
    }

    private void countMetrics(int status, long bytes) {
        MetricsRegistry m = endpoint.metrics();
        if (m == null) {
            return;
        }
        m.counter(MetricNames.HTTP_REQUESTS).increment();
        if (status >= 400) {
            m.counter(MetricNames.HTTP_ERRORS).increment();
        }
        if (bytes > 0) {
            m.counter(MetricNames.HTTP_BYTES_SENT).add(bytes);
        }
    }

    private void markResponseDone(Stream s) {
        s.responseDone = true;
        streams.remove(s.id, s);
        // 流式请求体（2026-12-26 第三轮 D）：响应已完整结束但请求体未收完（应用未读完就提前响应）→
        // 按 RFC 9113 §8.1 以 RST_STREAM(NO_ERROR) 请客户端停止发送剩余请求体，并唤醒/释放读者资源。
        StreamingRequestBody body = s.requestBody;
        if (body != null && !s.remoteClosed && !s.cancelled) {
            s.cancelled = true;
            body.fail(new IOException("Response completed before the request body was fully consumed"));
            sendRst(s.id, NO_ERROR);
        }
        if (goawaySent && streams.isEmpty() && !closed) {
            connection.closeAfterFlush();
        }
    }

    /**
     * 中止单流（2026-12-26 P2-4 / N7 h2）：置 cancelled、清空待发队列与文件、移出 streams，并发送
     * {@code RST_STREAM(errorCode)}；不关闭连接、不影响其它流，可在持有 flowLock 时重入调用。
     * 用于非法响应头/value/Server、响应体超限、写侧待发队列超限、声明 Content-Length 不一致等。
     */
    private void abortStream(Stream s, int errorCode) {
        if (s.cancelled) {
            return;
        }
        s.cancelled = true;
        s.responseDone = true;
        synchronized (flowLock) {
            s.streamChunks.clear();
            s.queuedBodyBytes = 0;
            s.pendingBody = null;
            s.pendingFile = null;
            s.responseTrailers = Map.of();
            closePendingFile(s);
            if (s.tunnel) {
                // R6 F-06：中止隧道流 = 结束该 WS 会话的传输；清空待发帧并标记结束，避免残留字节被后续路径写出。
                s.tunnelOutbound.clear();
                s.tunnelOutQueued = 0;
                s.tunnelOutOffset = 0;
                s.tunnelEndQueued = true;
                s.tunnelEndSent = true;
            }
            streams.remove(s.id, s);
        }
        if (s.tunnel) {
            // 2026-12-26 R6 H7：中止隧道流时释放握手前缓冲（可能较大），避免等待 GC 前继续占用内存。
            synchronized (s.tunnelInbound) {
                s.tunnelInbound.reset();
                s.tunnelInboundFlowBytes = 0;
            }
            // R6 F-06（Major）：隧道流被 StreamError（如扩展 CONNECT 上的尾随 HEADERS / WINDOW_UPDATE 0）
            // 中止时必须关闭 tunnelHandler —— 否则 WS @OnClose 永不触发、Session/openSessions 永久泄漏
            // （streams.remove 之后 connection onClose 也遍历不到它）。幂等（tunnelHandlerClosed），
            // 且在 flowLock 块之外调用，避免持锁执行应用回调；s.cancelled 已置 → 回调内 tunnelSend/Close 直接返回。
            safeCloseTunnelHandler(s);
        }
        // 流式请求体（D）：响应侧中止流 → 唤醒阻塞读的 Worker（若仍在读请求体），释放有界队列
        StreamingRequestBody body = s.requestBody;
        if (body != null) {
            body.fail(new IOException("HTTP/2 stream aborted (error " + errorCode + ")"));
        }
        sendRst(s.id, errorCode);
        if (goawaySent && streams.isEmpty() && !closed) {
            connection.closeAfterFlush();
        }
    }

    /** 发送 HEADERS（+CONTINUATION）块；按 peer MAX_FRAME_SIZE 切片；整块在 frameLock 内原子发出。 */
    private void sendHeaderBlock(int streamId, byte[] block, boolean endStream) {
        int max = peerMaxFrameSize;
        synchronized (frameLock) {
            if (block.length <= max) {
                sendFrameLocked(HEADERS, (endStream ? FLAG_END_STREAM : 0) | FLAG_END_HEADERS, streamId, block);
                return;
            }
            int off = 0;
            boolean first = true;
            while (off < block.length) {
                int n = Math.min(max, block.length - off);
                byte[] chunk = Arrays.copyOfRange(block, off, off + n);
                off += n;
                boolean last = off >= block.length;
                if (first) {
                    sendFrameLocked(HEADERS, (endStream ? FLAG_END_STREAM : 0) | (last ? FLAG_END_HEADERS : 0),
                            streamId, chunk);
                    first = false;
                } else {
                    sendFrameLocked(CONTINUATION, last ? FLAG_END_HEADERS : 0, streamId, chunk);
                }
            }
        }
    }

    /** 流控感知地发送某流的待发 DATA（flowLock 已持有）；内存体与文件体共用，文件体按窗口分块读文件。 */
    private void flushStreamLocked(Stream s) {
        if (s.cancelled) {
            return;
        }
        if (s.streaming) {
            flushStreamingLocked(s);
            return;
        }
        boolean file = s.pendingFile != null;
        if (!file && s.pendingBody == null) {
            return;
        }
        long total = file ? s.pendingFileLength : s.pendingBody.length;
        boolean hasTrailers = !s.responseTrailers.isEmpty();
        while (s.pendingOffset < total) {
            long allowed = Math.min(connSendWindow, s.sendWindow);
            int max = peerMaxFrameSize;
            if (allowed <= 0 || max <= 0) {
                break;
            }
            int n = (int) Math.min(Math.min(max, allowed), total - s.pendingOffset);
            if (n <= 0) {
                break;
            }
            boolean last = s.pendingOffset + n >= total;
            byte[] chunk;
            if (file) {
                chunk = readFileChunk(s, n);
                if (chunk == null) {
                    // 文件在发送期间不可读/被截断：已声明 content-length 无法满足 → RST_STREAM(INTERNAL_ERROR)
                    sendRst(s.id, INTERNAL_ERROR);
                    s.cancelled = true;
                    s.pendingBody = null;
                    s.pendingFile = null;
                    closePendingFile(s);
                    markResponseDone(s);
                    return;
                }
            } else {
                chunk = Arrays.copyOfRange(s.pendingBody, (int) s.pendingOffset,
                        (int) (s.pendingOffset + n));
            }
            // 有响应 trailers：最后一帧 DATA 不带 END_STREAM，随后以 trailing HEADERS(END_STREAM) 收尾
            sendFrame(DATA, (last && !hasTrailers) ? FLAG_END_STREAM : 0, s.id, chunk);
            s.pendingOffset += n;
            connSendWindow -= n;
            s.sendWindow -= n;
        }
        if (s.pendingOffset >= total) {
            s.pendingBody = null;
            s.pendingFile = null;
            closePendingFile(s);
            if (hasTrailers) {
                sendTrailersAndDoneLocked(s);
            } else {
                markResponseDone(s);
            }
        }
    }

    /**
     * 流式响应：按流控窗口发送待发队列中的 DATA 帧（flowLock 已持有）。
     * 窗口不足即停止（字节留在队列，WINDOW_UPDATE 后继续）；队列排空且应用已结束 → END_STREAM。
     * 调用方（worker flush / Poller WINDOW_UPDATE）均不阻塞等待窗口。
     */
    private void flushStreamingLocked(Stream s) {
        if (s.cancelled || s.responseDone || !s.streaming) {
            return;
        }
        long declared = s.declaredContentLength;
        boolean hasTrailers = !s.responseTrailers.isEmpty();
        while (!s.streamChunks.isEmpty()) {
            long allowed = Math.min(connSendWindow, s.sendWindow);
            int max = peerMaxFrameSize;
            if (allowed <= 0 || max <= 0) {
                break;
            }
            PendingChunk pc = s.streamChunks.peekFirst();
            if (pc == null) {
                s.streamChunks.pollFirst();
                continue;
            }
            int n = (int) Math.min(Math.min(max, allowed), pc.remaining());
            if (n <= 0) {
                break;
            }
            if (declared >= 0 && s.sentBodyBytes + n > declared) {
                // 声明 Content-Length 小于实际写入字节（2026-12-26 P2-4）：不能发出与声明不一致的响应体 → RST。
                LOG.warn("HTTP/2 stream {}: response body exceeds declared content-length {}; resetting stream",
                        s.id, declared);
                abortStream(s, INTERNAL_ERROR);
                return;
            }
            boolean chunkDone = n >= pc.remaining();
            boolean declaredComplete = declared < 0 || s.sentBodyBytes + n == declared;
            boolean last = chunkDone && s.streamEndRequested && s.streamChunks.size() == 1
                    && declaredComplete;
            byte[] chunk = (pc.offset == 0 && n == pc.data.length)
                    ? pc.data : Arrays.copyOfRange(pc.data, pc.offset, pc.offset + n);
            pc.offset += n;
            if (chunkDone) {
                s.streamChunks.pollFirst();
            }
            boolean lastData = last && !hasTrailers;
            sendFrame(DATA, lastData ? FLAG_END_STREAM : 0, s.id, chunk);
            s.sentBodyBytes += n;
            s.queuedBodyBytes -= n;
            countBodyBytes(n);
            connSendWindow -= n;
            s.sendWindow -= n;
            if (lastData) {
                markResponseDone(s);
                return;
            }
        }
        if (s.streamEndRequested && s.streamChunks.isEmpty() && !s.responseDone) {
            if (declared >= 0 && s.sentBodyBytes != declared) {
                // 实际发送字节少于声明的 Content-Length → 不能发 END_STREAM 假装完成 → RST。
                LOG.warn("HTTP/2 stream {}: response body length {} != declared content-length {}; resetting stream",
                        s.id, s.sentBodyBytes, declared);
                abortStream(s, INTERNAL_ERROR);
                return;
            }
            if (hasTrailers) {
                // 响应 trailers（2026-12-26 第三轮 E）：body 已发完（或原本无 body）→ trailing HEADERS(END_STREAM) 收尾
                sendTrailersAndDoneLocked(s);
                return;
            }
            // 应用已结束但队列为空（如 flush 后未再写字节）：发空 DATA(END_STREAM) 收尾
            sendFrame(DATA, FLAG_END_STREAM, s.id, new byte[0]);
            markResponseDone(s);
            return;
        }
        // 写侧背压（2026-12-26 P2-4）：窗口不足导致待发队列超过上限 → RST_STREAM(INTERNAL_ERROR) 并释放队列/流，
        // 防止客户端长期不读时队列随应用写入无限增长。窗口足够时队列在本次 flush 内已排空，不会触发。
        if (writeQueueLimitBytes > 0 && s.queuedBodyBytes > writeQueueLimitBytes) {
            LOG.warn("HTTP/2 stream {}: streaming response write queue {} bytes exceeds limit {}; resetting stream",
                    s.id, s.queuedBodyBytes, writeQueueLimitBytes);
            abortStream(s, INTERNAL_ERROR);
        }
    }

    /** 文件体：从当前偏移读取 {@code n} 字节（positional read）；读不全 / IO 失败 → null。 */
    private static byte[] readFileChunk(Stream s, int n) {
        if (s.pendingFileChannel == null) {
            return null;
        }
        byte[] buf = new byte[n];
        ByteBuffer bb = ByteBuffer.wrap(buf);
        long base = s.pendingFileOffset + s.pendingOffset;
        try {
            while (bb.hasRemaining()) {
                int r = s.pendingFileChannel.read(bb, base + bb.position());
                if (r < 0) {
                    break;
                }
            }
        } catch (IOException e) {
            return null;
        }
        return bb.hasRemaining() ? null : buf;
    }

    private static void closePendingFile(Stream s) {
        if (s.pendingFileChannel != null) {
            try {
                s.pendingFileChannel.close();
            } catch (IOException ignored) {
                // best effort
            }
            s.pendingFileChannel = null;
        }
    }

    private void flushAllLocked() {
        for (Stream s : streams.values()) {
            if (s.tunnel) {
                flushTunnelLocked(s);
            } else if (s.streaming || s.pendingBody != null || s.pendingFile != null) {
                flushStreamLocked(s);
            }
        }
    }

    // ==================================================================
    // 帧写出 / 错误
    // ==================================================================

    private void sendSettingsAck() {
        sendFrame(SETTINGS, FLAG_ACK, 0, new byte[0]);
    }

    private void sendServerSettings() {
        // 0x3 = MAX_CONCURRENT_STREAMS（可配，默认 128）；0x6 = MAX_HEADER_LIST_SIZE（可配，默认 16384）；
        // 0x8 = SETTINGS_ENABLE_CONNECT_PROTOCOL（RFC 8441，服务端宣告 =1）。
        sendFrame(SETTINGS, 0, 0, settingsPayload(new int[] {
                SETTINGS_MAX_CONCURRENT_STREAMS, config.http2MaxConcurrentStreams(),
                SETTINGS_MAX_HEADER_LIST_SIZE, config.http2MaxHeaderListSize(),
                SETTINGS_ENABLE_CONNECT_PROTOCOL, 1}));
    }

    private byte[] settingsPayload(int[] idValuePairs) {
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

    private void sendWindowUpdate(int streamId, int increment) {
        sendFrame(WINDOW_UPDATE, 0, streamId, new byte[] {
                (byte) ((increment >>> 24) & 0x7f), (byte) ((increment >>> 16) & 0xff),
                (byte) ((increment >>> 8) & 0xff), (byte) (increment & 0xff)
        });
    }

    private void sendRst(int streamId, int errorCode) {
        sendFrame(RST_STREAM, 0, streamId, new byte[] {
                (byte) ((errorCode >>> 24) & 0xff), (byte) ((errorCode >>> 16) & 0xff),
                (byte) ((errorCode >>> 8) & 0xff), (byte) (errorCode & 0xff)
        });
    }

    private void sendGoaway(int lastId, int errorCode) {
        byte[] payload = new byte[8];
        payload[0] = (byte) ((lastId >>> 24) & 0x7f);
        payload[1] = (byte) ((lastId >>> 16) & 0xff);
        payload[2] = (byte) ((lastId >>> 8) & 0xff);
        payload[3] = (byte) (lastId & 0xff);
        payload[4] = (byte) ((errorCode >>> 24) & 0xff);
        payload[5] = (byte) ((errorCode >>> 16) & 0xff);
        payload[6] = (byte) ((errorCode >>> 8) & 0xff);
        payload[7] = (byte) (errorCode & 0xff);
        sendFrame(GOAWAY, 0, 0, payload);
    }

    private void sendFrame(int type, int flags, int streamId, byte[] payload) {
        synchronized (frameLock) {
            sendFrameLocked(type, flags, streamId, payload);
        }
    }

    /** 调用方须持有 frameLock（sendHeaderBlock 整块原子）。 */
    private void sendFrameLocked(int type, int flags, int streamId, byte[] payload) {
        byte[] p = payload == null ? new byte[0] : payload;
        byte[] frame = new byte[9 + p.length];
        frame[0] = (byte) ((p.length >>> 16) & 0xff);
        frame[1] = (byte) ((p.length >>> 8) & 0xff);
        frame[2] = (byte) (p.length & 0xff);
        frame[3] = (byte) (type & 0xff);
        frame[4] = (byte) (flags & 0xff);
        frame[5] = (byte) ((streamId >>> 24) & 0x7f);
        frame[6] = (byte) ((streamId >>> 16) & 0xff);
        frame[7] = (byte) ((streamId >>> 8) & 0xff);
        frame[8] = (byte) (streamId & 0xff);
        System.arraycopy(p, 0, frame, 9, p.length);
        // R8-CONN-01：h2 帧走专用入队路径——不受 h1 Upgrade 的 owc.upgrade.maxOutboundBytes（4 MiB）积压上限
        // 约束（大窗口客户端下载 >4 MiB 文件/大响应会被误杀 EOF）；共用同一出站队列/flush 状态机，
        // h2 自身流控 + writeQueueLimitBytes/maxResponseBodyBytes 兜底不变；另有 64 MiB h2 安全上限。
        connection.enqueueH2Frame(ByteBuffer.wrap(frame));
    }

    private void sendRaw(byte[] bytes) {
        synchronized (frameLock) {
            connection.enqueueH2Frame(ByteBuffer.wrap(bytes));
        }
    }

    /** 直接以最小 200 之外的状态响应并结束流（用于 400/413/501 等）。 */
    private void respondSimple(int streamId, int status, String text) {
        respondSimple(streamId, status, text, false);
    }

    /**
     * 2026-12-26 R8 R6-HTTP-11（RFC 9110 §9.3.2）：{@code head=true}（HEAD 请求的错误响应）只发
     * HEADERS(END_STREAM) + Content-Length（不发 DATA 体）；非 HEAD 仍 HEADERS + DATA(END_STREAM)。
     */
    private void respondSimple(int streamId, int status, String text, boolean head) {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        List<Hpack.Header> hs = new ArrayList<>();
        hs.add(new Hpack.Header(":status", Integer.toString(status)));
        hs.add(new Hpack.Header("content-type", "text/plain; charset=utf-8"));
        hs.add(new Hpack.Header("content-length", Integer.toString(body.length)));
        hs.add(new Hpack.Header("date", HttpDate.now()));
        // N7 h2：Server 配置值非法 → IAE（由 Poller onData 的 Throwable 兜底 → GOAWAY(INTERNAL_ERROR)，不发出非法头）。
        addServerHeader(hs);
        sendHeaderBlock(streamId, hpackEncoder.encode(hs), head);
        if (!head) {
            sendFrame(DATA, FLAG_END_STREAM, streamId, body);
        }
        if (streamId <= lastStreamId) {
            // 不加入 streams 表：没有待处理请求
        }
    }

    private static boolean isConnectionSpecific(String name) {
        return HttpTrailers.isConnectionSpecific(name);
    }

    private static void fillError(ConnectorResponseImpl response, int code) {
        response.reset();
        HttpStatus status = HttpStatus.fromCode(code);
        if (status == null) {
            status = HttpStatus.INTERNAL_SERVER_ERROR;
        }
        response.message().status(status);
        response.message().headers().set("Content-Type", "text/plain; charset=utf-8");
        try {
            response.output().write((code + " " + status.reason() + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // ByteArrayOutputStream 不会抛 IOException
        }
    }

    /** 连接级错误：GOAWAY + 待队列冲刷后关闭。 */
    private void connectionError(int code, String message) {
        if (closed) {
            return;
        }
        closed = true;
        LOG.debug("connection {}: HTTP/2 connection error {} ({})", connection.id(), code, message);
        if (!goawaySent) {
            goawaySent = true;
            sendGoaway(lastStreamId, code);
        }
        connection.closeAfterFlush();
    }

    /**
     * HTTP/2 连接空闲超时（2026-12-26；Poller 线程执行）。
     *
     * <p>仅当没有任何活动流、没有未写出的升级字节、且空闲时长达到
     * {@code connectors[0].http2.idleTimeoutMs}（未配置时继承 {@code limits.keepAliveTimeoutMs}；0 = 禁用）时触发：
     * 发送 {@code GOAWAY(lastStreamId, NO_ERROR)}，待已入队帧冲刷完后关闭连接。
     * 有活跃流（含请求体未收完 / worker 正在处理 / 响应受流控待发）不会被误杀。</p>
     */
    void checkIdleTimeout() {
        int timeout = config.http2IdleTimeoutMs();
        if (timeout <= 0 || closed || goawaySent || !streams.isEmpty()) {
            return;
        }
        if (connection.hasPendingUpgradedOutput()) {
            return;
        }
        long idle = System.currentTimeMillis() - connection.lastActivityMs();
        if (idle < timeout) {
            return;
        }
        LOG.debug("connection {}: HTTP/2 idle timeout after {} ms; sending GOAWAY(NO_ERROR)",
                connection.id(), idle);
        connectionError(NO_ERROR, "idle timeout after " + idle + " ms");
    }

    /**
     * HTTP/2 流级读超时（2026-12-26；Poller 线程执行）。
     *
     * <p>仅作用于「半开请求流」——客户端已发 HEADERS 建流但尚未 END_STREAM，且该流上超过
     * {@code connectors[0].http2.streamReadTimeoutMs}（默认 30000；&lt;=0 禁用）没有收到 DATA。
     * 超时 → {@code RST_STREAM(CANCEL)} 并移除该流（不关闭连接，其它流不受影响）。</p>
     *
     * <p>已收到 END_STREAM 的请求（worker 处理中 / 慢响应 / 流式响应 / 异步处理）不受影响；
     * WebSocket over HTTP/2 隧道（{@code s.tunnel}）是长生命周期流，同样不参与请求体读超时。</p>
     */
    void checkStreamReadTimeouts() {
        int timeout = config.http2StreamReadTimeoutMs();
        if (timeout <= 0 || closed) {
            return;
        }
        long now = System.currentTimeMillis();
        for (Stream s : streams.values()) {
            // 2026-12-26 第三轮 D：流式请求体在 HEADERS 后即派发（dispatched=true）但请求体仍未结束 →
            // 仍须参与读超时（客户端停发 DATA 时唤醒阻塞读者并 RST CANCEL）；已收完 END_STREAM（remoteClosed）
            // 的慢响应/流式响应/异步处理与隧道不受影响。
            if (s.tunnel || s.remoteClosed || s.cancelled) {
                continue;
            }
            if (s.dispatched && s.requestBody == null) {
                continue;
            }
            long idle = now - s.lastInboundActivityMs;
            if (idle < timeout) {
                continue;
            }
            if (streams.remove(s.id, s)) {
                s.cancelled = true;
                StreamingRequestBody body = s.requestBody;
                if (body != null) {
                    body.fail(new IOException("HTTP/2 request body read timeout after " + idle + " ms"));
                }
                LOG.debug("connection {}: HTTP/2 stream {} read timeout after {} ms; sending RST_STREAM(CANCEL)",
                        connection.id(), s.id, idle);
                sendRst(s.id, CANCEL);
            }
        }
    }

    /** 是否存在半开请求流（供 Scheduler 粗筛：仅存在时投递 Poller 线程复核流级读超时）。 */
    boolean hasHalfOpenStreams() {
        for (Stream s : streams.values()) {
            if (s.tunnel || s.remoteClosed || s.cancelled) {
                continue;
            }
            // 半开请求流：未派发（全量缓冲等 END_STREAM）或已派发但仍在流式接收请求体（requestBody != null）
            if (!s.dispatched || s.requestBody != null) {
                return true;
            }
        }
        return false;
    }

    /** 供测试/诊断：当前活动流数。 */
    int activeStreams() {
        return streams.size();
    }

    /** 供测试/诊断：客户端 SETTINGS_ENABLE_CONNECT_PROTOCOL 最近值（未发送为 0）。 */
    int peerEnableConnectProtocol() {
        return peerEnableConnectProtocol;
    }
}
