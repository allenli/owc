package com.openweb.owc.servlet;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import jakarta.servlet.http.MappingMatch;

/**
 * 连接器 → Servlet 请求的原始数据视图（由 owc-container 的 ContainerAdapter 填充；
 * owc-servlet 不依赖 owc-connector / owc-http，保持兼容层纯净）。
 *
 * <p>2026-12-26（OWC-DESIGN-012 §8）：支持「流式请求体」——HTTP/1.1 固定 Content-Length 的
 * {@code multipart/form-data} 请求可只带 {@link #hasStreamingBody() 流式源}而不预先缓冲整包
 * {@code byte[]}；{@link #body()} 首次调用时才把流读完并缓存（供 WAF 等需要完整 body 的组件），
 * 而 multipart 解析 / {@link #openStreamingBody()} 直接消费流、不物化整包。</p>
 */
public final class RequestData {

    private final String method;
    private final String requestURI;
    /** 原始 request-target 的 path 部分（未解码；WAF 用于检测多重编码/路径混淆；可能为 null → 回退 requestURI）。 */
    private final String rawRequestPath;
    /** 原始 request-target（request-line 原样，含 %xx / dot-segment / query；DIGEST uri 校验用；可能为 null → 回退）。 */
    private final String rawRequestTarget;
    private final String contextPath;
    private final String servletPath;
    private final String pathInfo;
    private final String queryString;
    private final String protocol;
    private final Map<String, List<String>> headers;
    /** 请求体字节（流式请求在物化前为 null；{@link #body()} 懒加载）。 */
    private volatile byte[] body;
    /** 流式请求体（null = 非流式，body 已缓冲；2026-12-26）。 */
    private final InputStream streamingBody;
    /** 流式请求体声明长度（Content-Length）；非流式 / 未知为 -1。 */
    private final long streamingContentLength;
    /** 流式请求体是否已被消费（openStreamingBody / body() 物化）。 */
    private boolean streamingBodyOpened;
    private final String remoteAddr;
    private final String remoteHost;
    private final int remotePort;
    private final String localAddr;
    private final String localName;
    private final int localPort;
    private final String serverName;
    private final int serverPort;
    private final boolean secure;
    private final String mappingPattern;
    private final String servletName;
    private final String matchValue;
    private final MappingMatch mappingMatch;
    private final String connectionId;
    /** 请求 trailers（Servlet 4.0；2026-12-26 第三轮 + 第四轮 HTTP/1.1）：延迟求值（h2 流式 END_STREAM / h1 chunked 流式终止后才就绪）；null → 空 map。 */
    private final Supplier<Map<String, String>> trailerFields;
    /** 请求 trailers 是否已就绪；null → true（无 trailers / 非流式缓冲请求）。 */
    private final BooleanSupplier trailerFieldsReady;
    /**
     * HTTP/2 服务端推送入口（Servlet 6.0 {@code PushBuilder}）：仅当当前请求经由支持 push 的 HTTP/2 连接到达时
     * 由 {@code ContainerAdapter} 注入；HTTP/1.1 / 管理面 / 回显适配器 → null（{@code newPushBuilder()} 返回 null）。
     * {@code owc-servlet} 不依赖 owc-connector，故以本函数式接口反转为容器→连接器的推送回调。
     */
    private final PushHandler pushHandler;

    private RequestData(Builder b) {
        this.method = b.method;
        this.requestURI = b.requestURI;
        this.rawRequestPath = b.rawRequestPath == null ? b.requestURI : b.rawRequestPath;
        this.rawRequestTarget = b.rawRequestTarget;
        this.contextPath = b.contextPath;
        this.servletPath = b.servletPath;
        this.pathInfo = b.pathInfo;
        this.queryString = b.queryString;
        this.protocol = b.protocol;
        this.headers = Collections.unmodifiableMap(b.headers);
        this.streamingBody = b.streamingBody;
        this.body = b.streamingBody != null ? null : b.body;
        this.streamingContentLength = b.streamingBody != null ? b.streamingContentLength : -1L;
        this.remoteAddr = b.remoteAddr;
        this.remoteHost = b.remoteHost;
        this.remotePort = b.remotePort;
        this.localAddr = b.localAddr;
        this.localName = b.localName;
        this.localPort = b.localPort;
        this.serverName = b.serverName;
        this.serverPort = b.serverPort;
        this.secure = b.secure;
        this.mappingPattern = b.mappingPattern;
        this.servletName = b.servletName;
        this.matchValue = b.matchValue;
        this.mappingMatch = b.mappingMatch;
        this.connectionId = b.connectionId;
        this.trailerFields = b.trailerFields;
        this.trailerFieldsReady = b.trailerFieldsReady;
        this.pushHandler = b.pushHandler;
    }

    public String method() {
        return method;
    }

    public String requestURI() {
        return requestURI;
    }

    /** 原始 request-target 的 path 部分（未解码；WAF 用）。 */
    public String rawRequestPath() {
        return rawRequestPath;
    }

    /** 原始 request-target（request-line 原样；DIGEST uri 与客户端发送值比较；可能为 null → 回退）。 */
    public String rawRequestTarget() {
        return rawRequestTarget;
    }

    public String contextPath() {
        return contextPath;
    }

    public String servletPath() {
        return servletPath;
    }

    public String pathInfo() {
        return pathInfo;
    }

    public String queryString() {
        return queryString;
    }

    public String protocol() {
        return protocol;
    }

    public Map<String, List<String>> headers() {
        return headers;
    }

    /**
     * 请求体字节。流式请求首次调用会阻塞读到 EOF 并缓存（WAF 等需要完整 body 的组件可用）；
     * 若流式 body 已被 {@link #openStreamingBody()} 消费则返回空数组。
     */
    public byte[] body() {
        byte[] b = body;
        if (b != null) {
            return b;
        }
        InputStream stream = streamingBody;
        if (stream == null) {
            return new byte[0];
        }
        synchronized (this) {
            if (body != null) {
                return body;
            }
            if (streamingBodyOpened) {
                return new byte[0];
            }
            streamingBodyOpened = true;
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
                byte[] buf = new byte[8192];
                int n;
                while ((n = stream.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                body = out.toByteArray();
                return body;
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to read streaming request body", e);
            } finally {
                try {
                    stream.close();
                } catch (IOException ignored) {
                    // best effort
                }
            }
        }
    }

    /** 是否存在尚未消费的流式请求体（HTTP/1.1 multipart 流式路径；WAF 物化后为 false）。 */
    public synchronized boolean hasStreamingBody() {
        return streamingBody != null && body == null && !streamingBodyOpened;
    }

    /**
     * 取得流式请求体（只可消费一次；调用后 {@link #hasStreamingBody()} 为 false，{@link #body()} 返回空数组）。
     *
     * @throws IllegalStateException 非流式请求，或流式请求体已被物化/消费
     */
    public synchronized InputStream openStreamingBody() {
        if (streamingBody == null || body != null || streamingBodyOpened) {
            throw new IllegalStateException("Streaming request body is not available");
        }
        streamingBodyOpened = true;
        return streamingBody;
    }

    /** 流式请求体的声明 Content-Length（非流式或未知 → -1）。 */
    public long streamingContentLength() {
        return streamingBody == null ? -1L : streamingContentLength;
    }

    /**
     * 是否走流式请求体路径（固定 Content-Length 或 chunked 的 multipart；无论是否已消费/被物化）。
     * 用于 {@code Request.getContentLengthLong()}：chunked 流式无 CL → 返回 -1，且**不得**为取长度而物化整包 body。
     */
    public synchronized boolean isStreamingRequest() {
        return streamingBody != null;
    }

    public String remoteAddr() {
        return remoteAddr;
    }

    public String remoteHost() {
        return remoteHost;
    }

    public int remotePort() {
        return remotePort;
    }

    public String localAddr() {
        return localAddr;
    }

    public String localName() {
        return localName;
    }

    public int localPort() {
        return localPort;
    }

    public String serverName() {
        return serverName;
    }

    public int serverPort() {
        return serverPort;
    }

    public boolean secure() {
        return secure;
    }

    public String mappingPattern() {
        return mappingPattern;
    }

    public String servletName() {
        return servletName;
    }

    public String matchValue() {
        return matchValue;
    }

    public MappingMatch mappingMatch() {
        return mappingMatch;
    }

    public String connectionId() {
        return connectionId;
    }

    /**
     * 请求 trailer 字段（不可变 map；无 trailers → 空 map）。调用方（{@link RequestImpl#getTrailerFields()}）
     * 应先检查 {@link #trailerFieldsReady()}。
     */
    public Map<String, String> trailerFields() {
        Supplier<Map<String, String>> supplier = trailerFields;
        if (supplier == null) {
            return Map.of();
        }
        Map<String, String> fields = supplier.get();
        if (fields == null || fields.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(fields));
    }

    /**
     * 请求 trailers 是否已就绪（Servlet 4.0 {@code isTrailerFieldsReady()}）：h2 流式请求在 END_STREAM 前
     * 为 false；非流式缓冲请求 / 无 trailers 的请求为 true。
     */
    public boolean trailerFieldsReady() {
        BooleanSupplier ready = trailerFieldsReady;
        return ready == null || ready.getAsBoolean();
    }

    /** HTTP/2 服务端推送入口；null = 当前请求不支持 server push（{@code newPushBuilder()} 返回 null）。 */
    public PushHandler pushHandler() {
        return pushHandler;
    }

    /**
     * 服务端推送回调（由连接器实现，经 {@code ContainerAdapter} 注入）：把一次 {@code PushBuilder.push()} 变成
     * 真实的 HTTP/2 PUSH_PROMISE + 推送流。{@code method} 为 GET/HEAD；{@code pathAndQuery} 为以 {@code /}
     * 开头的完整路径（含 context path，可带查询串）；{@code headers} 为已小写化的推送请求头（含 Cookie /
     * Authorization 等，不含伪头与连接级头）。返回 true 表示 PUSH_PROMISE 已入队（客户端仍可拒绝）。
     */
    @FunctionalInterface
    public interface PushHandler {
        boolean push(String method, String pathAndQuery, String queryString, Map<String, List<String>> headers);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** RequestData 构建器。 */
    public static final class Builder {
        private String method = "GET";
        private String requestURI = "/";
        private String rawRequestPath;
        private String rawRequestTarget;
        private String contextPath = "";
        private String servletPath = "";
        private String pathInfo;
        private String queryString;
        private String protocol = "HTTP/1.1";
        private final Map<String, List<String>> headers = new LinkedHashMap<>();
        private byte[] body = new byte[0];
        private InputStream streamingBody;
        private long streamingContentLength = -1L;
        private String remoteAddr = "127.0.0.1";
        private String remoteHost = "127.0.0.1";
        private int remotePort;
        private String localAddr = "127.0.0.1";
        private String localName = "localhost";
        private int localPort;
        private String serverName = "localhost";
        private int serverPort;
        private boolean secure;
        private String mappingPattern = "";
        private String servletName = "";
        private String matchValue = "";
        private MappingMatch mappingMatch = MappingMatch.DEFAULT;
        private String connectionId = "";
        private Supplier<Map<String, String>> trailerFields;
        private BooleanSupplier trailerFieldsReady;
        private PushHandler pushHandler;

        public Builder method(String method) {
            this.method = method;
            return this;
        }

        public Builder requestURI(String requestURI) {
            this.requestURI = requestURI;
            return this;
        }

        public Builder rawRequestPath(String rawRequestPath) {
            this.rawRequestPath = rawRequestPath;
            return this;
        }

        public Builder rawRequestTarget(String rawRequestTarget) {
            this.rawRequestTarget = rawRequestTarget;
            return this;
        }

        public Builder contextPath(String contextPath) {
            this.contextPath = contextPath;
            return this;
        }

        public Builder servletPath(String servletPath) {
            this.servletPath = servletPath;
            return this;
        }

        public Builder pathInfo(String pathInfo) {
            this.pathInfo = pathInfo;
            return this;
        }

        public Builder queryString(String queryString) {
            this.queryString = queryString;
            return this;
        }

        public Builder protocol(String protocol) {
            this.protocol = protocol;
            return this;
        }

        public Builder header(String name, String value) {
            headers.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
            return this;
        }

        public Builder headers(Map<String, List<String>> values) {
            values.forEach((k, v) -> headers.put(k, new ArrayList<>(v)));
            return this;
        }

        public Builder body(byte[] body) {
            this.body = body == null ? new byte[0] : body;
            return this;
        }

        /**
         * 流式请求体（2026-12-26）：不预缓冲整包；{@code body()} 懒物化、{@code openStreamingBody()} 直接消费。
         * 设置后忽略 {@link #body(byte[])}。
         */
        public Builder streamingBody(InputStream streamingBody, long contentLength) {
            this.streamingBody = streamingBody;
            this.streamingContentLength = contentLength;
            return this;
        }

        public Builder remoteAddr(String remoteAddr) {
            this.remoteAddr = remoteAddr;
            return this;
        }

        public Builder remoteHost(String remoteHost) {
            this.remoteHost = remoteHost;
            return this;
        }

        public Builder remotePort(int remotePort) {
            this.remotePort = remotePort;
            return this;
        }

        public Builder localAddr(String localAddr) {
            this.localAddr = localAddr;
            return this;
        }

        public Builder localName(String localName) {
            this.localName = localName;
            return this;
        }

        public Builder localPort(int localPort) {
            this.localPort = localPort;
            return this;
        }

        public Builder serverName(String serverName) {
            this.serverName = serverName;
            return this;
        }

        public Builder serverPort(int serverPort) {
            this.serverPort = serverPort;
            return this;
        }

        public Builder secure(boolean secure) {
            this.secure = secure;
            return this;
        }

        public Builder mapping(String pattern, String servletName, String matchValue, MappingMatch match) {
            this.mappingPattern = pattern;
            this.servletName = servletName;
            this.matchValue = matchValue;
            this.mappingMatch = match;
            return this;
        }

        public Builder connectionId(String connectionId) {
            this.connectionId = connectionId == null ? "" : connectionId;
            return this;
        }

        /**
         * 请求 trailers 来源（2026-12-26 第三轮 E；Servlet 4.0）：延迟求值，以支持 h2 流式请求在
         * END_STREAM 之前就派发、之后才就绪的语义。
         */
        public Builder trailers(Supplier<Map<String, String>> trailerFields, BooleanSupplier trailerFieldsReady) {
            this.trailerFields = trailerFields;
            this.trailerFieldsReady = trailerFieldsReady;
            return this;
        }

        /** HTTP/2 服务端推送入口（null = 不支持；HTTP/1.1 保持 null）。 */
        public Builder pushHandler(PushHandler pushHandler) {
            this.pushHandler = pushHandler;
            return this;
        }

        public RequestData build() {
            return new RequestData(this);
        }
    }
}
