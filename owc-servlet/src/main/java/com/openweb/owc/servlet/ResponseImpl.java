package com.openweb.owc.servlet;

import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.UnsupportedEncodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletResponse;

/**
 * {@link HttpServletResponse} 实现：状态/头/Cookie/缓冲/Writer 语义。
 *
 * <p>响应体写入内存缓冲，由 owc-container 的 ContainerAdapter 在请求结束后一次性
 * 交给连接器（Http11ResponseWriter 负责 Date/Server/Content-Length 等默认头）。</p>
 *
 * <p>2026-12-26：<b>HTTP/2 应用层流式响应</b>——容器可通过 {@link #setStreamListener(StreamListener)}
 * 安装流式回调；此后 {@code getOutputStream().flush()} / {@code getWriter().flush()} /
 * {@link #flushBuffer()}（以及缓冲写满）会把已写字节增量交给连接器（首次先发 HEADERS），
 * 不再等整个响应完成。未安装回调（HTTP/1.1）时保持原有整包缓冲语义。</p>
 */
public final class ResponseImpl implements HttpServletResponse {

        private static final byte[] EMPTY_BYTES = new byte[0];

    /** sendError 默认错误体（无 error-page 映射时）的 Content-Type 单一来源。 */
    private static final String ERROR_CONTENT_TYPE = "text/html;charset=UTF-8";

    /** 2026-12-26 R6 审查 H5：IMF-fixdate（RFC 9110 §5.6.7）day 两位补零（owc-servlet 不依赖 owc-http，故本地定义）。 */
    private static final DateTimeFormatter HTTP_DATE =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.ENGLISH);

    /**
     * 流式响应回调（2026-12-26；仅连接器支持增量输出时由 ContainerAdapter 安装，当前为 HTTP/2）。
     */
    public interface StreamListener {
        /**
         * 首次 flush：决定是否对该响应启用流式并已把状态/头交给连接器。返回 false → 放弃流式（如 204/304），
         * 继续整包缓冲；返回 true 后由 {@link #onFlush} 送达首个字节块。
         */
        boolean tryStart(ResponseImpl response);

        /** 流式增量：把 {@code chunk}（可为空数组）交给连接器发送。 */
        void onFlush(ResponseImpl response, byte[] chunk);

        /** 流式收尾：把 {@code remaining} 交给连接器，并以 END_STREAM 结束响应。 */
        void onComplete(ResponseImpl response, byte[] remaining);

        /**
         * R4：是否保留「声明 Content-Length 且写入达到该长度 → 响应自动提交」语义。
         * HTTP/1.1 流式为 true（与整包 h1 一致）；HTTP/2 为 false（需整包缓冲到上限检查/显式 flush）。
         */
        default boolean autoCommitAtContentLength() {
            return false;
        }
    }

    /**
     * R7-CROSS-01：WAF 有界响应缓冲的边界回调。在首次真正流式发送前调用（应用显式 flush 或缓冲达到上限），
     * 允许 WAF 对已缓冲前缀做完整扫描；返回 true 表示已拦截/改写响应（不得进入流式）。
     */
    @FunctionalInterface
    public interface WafBufferBoundaryHandler {
        boolean onWafBufferBoundary(ResponseImpl response);
    }

    private int status = SC_OK;
    private String reasonPhrase;

    private static final class HeaderEntry {
        final String name;
        final List<String> values = new ArrayList<>(2);

        HeaderEntry(String name) {
            this.name = name;
        }
    }

    private final LinkedHashMap<String, HeaderEntry> headers = new LinkedHashMap<>();
    private final ByteArrayOutputStream body = new ByteArrayOutputStream(256);
    /** 已写入响应体的总字节数（含已流式发送/已从 body 取走的字节；供访问日志 %b）。 */
    private long totalBodyBytes;

    private String characterEncoding;
    private String contentType;
    /** 应用是否显式指定过字符集（setCharacterEncoding / setContentType 带 charset）；setLocale 不得覆盖。 */
    private boolean charsetExplicit;
    /** include 派发嵌套深度：被 include 的资源不得修改响应头/状态/内容类型（Servlet 6.0 §8.3）。 */
    private int includeDepth;
    private int bufferSize = 8192;
    private boolean committed;
    /** sendfile 文件体（2026-12-25）：与内存 body 互斥；由连接器零拷贝写出 [fileBodyOffset, +fileBodyLength)。 */
    private Path fileBodyPath;
    private long fileBodyOffset;
    private long fileBodyLength;
    private boolean fileBody;
    private boolean errorSent;
    private int errorStatus;
    private String errorMessage;
    private boolean redirectSent;
    /** 流式响应状态：回调、首次 flush 决策、是否已进入流式。 */
    private StreamListener streamListener;
    private boolean streamDecided;
    private boolean streaming;
    /** R7-CROSS-01：WAF 有界缓冲（<0 = 未启用）。达到上限/显式 flush 时先回调 WAF 扫描前缀，再切回流式。 */
    private int wafBufferLimit = -1;
    private WafBufferBoundaryHandler wafBufferBoundaryHandler;
    /** WAF 缓冲边界已处理（已扫描前缀；后续不再重复扫描/补充 detect 头由边界时点负责）。 */
    private boolean wafBufferBoundaryHandled;
    /** R8-CROSS-01：WAF 边界扫描判定 block 后封口——后续应用写入/flush/重开流式全部丢弃，保持 403 WAF 页。 */
    private boolean sealedByWafBlock;
    /**
     * forward 完成后禁止调用页继续输出（Servlet 6.0 §8.4 / 容器语义，对齐 Tomcat ResponseFacade.finish）：
     * forward 已 flush/提交响应，调用页返回后的 write/flush 不得再追加到已转发的响应体。
     */
    private boolean outputSuspended;
    /**
     * R9-D5-01：最终提交前钩子（容器 commit 前调用；供 WAF 响应侧在 async/error-page/异常路径的最终响应体上
     * 统一扫描）。与 WAF 有界缓冲边界/封口幂等：同一响应在 fireBeforeCommitHooks 中至多执行一次。
     */
    private final java.util.List<Runnable> beforeCommitHooks = new java.util.concurrent.CopyOnWriteArrayList<>();
    private boolean beforeCommitHooksFired;
    /** WAF 响应体扫描（afterResponse）幂等标志：同一响应只扫描一次。 */
    private boolean wafResponseScanned;
    /** flushWriter() 内部刷新（仅把 Writer 字符推入 body）期间不得触发流式发送。 */
    private boolean writerFlushingInternally;

    private ServletOutputStreamImpl outputStream;
    private PrintWriter writer;
    private WriterBodySink currentWriterSink;
    /**
     * 响应体写代次：sendError/sendRedirect/prepareForErrorDispatch 后旧 Writer/OutputStream 写入必须丢弃。
     * reset()/resetBuffer() 不清代次：Servlet 6.0 允许 reset 后继续使用已取得的流（TCK resetTest/resetTest1）。
     */
    private int bodyGeneration;
    private boolean outputStreamObtained;
    private boolean writerObtained;
    private Locale locale = Locale.getDefault();
    /** 响应 trailer 字段来源（Servlet 4.0；2026-12-26 第三轮 E；null = 未设置）。延迟求值（收尾时求值）。 */
    private Supplier<Map<String, String>> trailerFieldsSupplier;

    private volatile HttpServletResponse facade;

    /** 所属请求（非阻塞 IO 的 async 校验用；由 RequestImpl 构造时 attach）。 */
    private RequestImpl request;

    /** 应用可见门面（ResponseFacade）。 */
    public HttpServletResponse facade() {
        HttpServletResponse current = facade;
        if (current == null) {
            current = new ResponseFacade(this);
            facade = current;
        }
        return current;
    }

    // ------------------------------------------------------------------
    // ServletResponse
    // ------------------------------------------------------------------

    @Override
    public String getCharacterEncoding() {
        if (characterEncoding != null) {
            return characterEncoding;
        }
        // R8 S-20：未显式设置 charset 时回退到 ServletContext 的 response-character-encoding；仍未配置 → ISO-8859-1。
        String contextEncoding = contextResponseEncoding();
        return contextEncoding != null ? contextEncoding : "ISO-8859-1";
    }

    /** ServletContext 配置的 response-character-encoding（未配置/无请求 → null）。 */
    private String contextResponseEncoding() {
        RequestImpl req = request;
        if (req == null) {
            return null;
        }
        jakarta.servlet.ServletContext sc = req.getServletContext();
        if (sc instanceof ApplicationContextImpl app) {
            return app.getResponseCharacterEncoding();
        }
        return null;
    }

    @Override
    public String getContentType() {
        // 2026-12-26 R6 S-09：setContentType("text/html") + setCharacterEncoding("UTF-8")（任意顺序）后，
        // 规范要求 getContentType() 与响应头都带 charset。仅当字符集被显式/隐式设置且 contentType
        // 自身未携带 charset= 时追加（`setContentType("text/html")` 单独调用时 characterEncoding 仍为 null，
        // 返回值保持入参，既有等价性测试不受影响）。
        String type = contentType;
        if (type == null) {
            return null;
        }
        String enc = characterEncoding;
        if (enc != null && indexOfIgnoreCase(type, "charset=") < 0) {
            return type + ";charset=" + enc;
        }
        return type;
    }

    @Override
    public ServletOutputStream getOutputStream() {
        if (writerObtained) {
            throw new IllegalStateException("getWriter() has already been called for this response");
        }
        if (outputStream == null) {
            outputStream = new ServletOutputStreamImpl(this);
        }
        outputStreamObtained = true;
        return outputStream;
    }

    @Override
    public PrintWriter getWriter() throws IOException {
        if (outputStreamObtained) {
            throw new IllegalStateException("getOutputStream() has already been called for this response");
        }
        if (writer == null) {
            String encoding = getCharacterEncoding();
            // R8 S-20：context 配置了 response-character-encoding 时，getWriter() 使用的就是该编码；
            // 同时把 charset 落到 Content-Type（若应用已 setContentType 且未带 charset），使响应头如实反映编码
            // （对齐 Tomcat enforceEncodingInGetWriter 默认行为；未配置 context 编码时既有行为不变）。
            if (characterEncoding == null) {
                String contextEncoding = contextResponseEncoding();
                if (contextEncoding != null) {
                    this.characterEncoding = contextEncoding;
                    if (contentType != null && indexOfIgnoreCase(contentType, "charset=") < 0) {
                        this.contentType = replaceContentTypeCharset(contentType, contextEncoding);
                    }
                }
            }
            // 一旦调用 getWriter()，使用的字符集即固定（Servlet 6.0 §5.4）：后续 setContentType/setLocale 不得改变它。
            if (this.characterEncoding == null) {
                this.characterEncoding = encoding;
            }
            Charset charset;
            try {
                charset = Charset.forName(encoding);
            } catch (IllegalArgumentException e) {
                throw new UnsupportedEncodingException("Unsupported character encoding: " + encoding);
            }
            // 直接编码写入（不用 OutputStreamWriter 的 8K 内部缓冲）：Content-Length 达限自动提交、
            // getWriter().flush()/flushBuffer 语义与字符集立即反映到响应缓冲（TCK flushBufferTest/getWriterFlushTest）。
            currentWriterSink = new WriterBodySink();
            writer = new PrintWriter(new CharsetWriter(charset, currentWriterSink), false);
        }
        writerObtained = true;
        return writer;
    }

    /**
     * 容器内部字节写出通道（DefaultServlet 静态资源体使用；<b>不是</b>应用 API）。
     *
     * <p>Servlet 6.0 §5.4 规定应用层 getWriter()/getOutputStream() 互斥，应用调用
     * {@link #getOutputStream()} 仍照常抛 IllegalStateException。但容器默认 Servlet 在 Filter
     * 已 {@code getWriter()} 后仍需提供静态资源字节（TCK multifiltermapping）：此通道是
     * <b>唯一的</b>「字节 → 既有 Writer」转换点，按 ISO-8859-1 逐字节 1:1 写入（静态资源字节不受
     * 响应字符集影响），不绕过 writer/outputStream 状态机。</p>
     */
    public OutputStream containerOutputStream() throws IOException {
        if (writerObtained) {
            return writerByteAdapter(getWriter());
        }
        return getOutputStream();
    }

    /**
     * 静态资源写字节的单一入口：直接持有 ResponseImpl/ResponseFacade 时走
     * {@link #containerOutputStream()}；应用自定义 wrapper 无法得知内部状态，退回公开 API
     * （writer 已占用时同样经 {@link #writerByteAdapter(PrintWriter)} 写既有 Writer）。
     */
    public static OutputStream containerOutputStream(HttpServletResponse resp) throws IOException {
        ResponseImpl raw = null;
        if (resp instanceof ResponseImpl direct) {
            raw = direct;
        } else if (resp instanceof ResponseFacade facade
                && facade.getResponse() instanceof ResponseImpl direct) {
            raw = direct;
        }
        if (raw != null) {
            return raw.containerOutputStream();
        }
        try {
            return resp.getOutputStream();
        } catch (IllegalStateException writerAlreadyUsed) {
            return writerByteAdapter(resp.getWriter());
        }
    }

    /** ISO-8859-1 字节 ↔ Writer 字符 1:1 适配（唯一实现，仅供容器内部通道使用）。 */
    private static OutputStream writerByteAdapter(final PrintWriter writer) {
        return new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                writer.write(b & 0xFF);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                writer.write(new String(b, off, len, StandardCharsets.ISO_8859_1));
            }

            @Override
            public void flush() throws IOException {
                writer.flush();
            }
        };
    }

    @Override
    public void setCharacterEncoding(String charset) {
        // include 目标不得改变响应头（charset 属于 Content-Type；Servlet 6.0 §8.3）。
        if (committed || writerObtained || includeDepth > 0) {
            return;
        }
        if (charset == null) {
            this.characterEncoding = null;
            this.charsetExplicit = false;
            // R7-SERVLET-02：清除 contentType 内旧 charset（否则 getContentType/响应头仍带旧值）。
            this.contentType = replaceContentTypeCharset(this.contentType, null);
            return;
        }
        // Servlet 6.0 / TCK：非法字符集名仍由 getCharacterEncoding() 反映，延迟到 getWriter() 时抛
        // UnsupportedEncodingException（不得在 setCharacterEncoding 静默丢弃）。
        this.characterEncoding = charset;
        this.charsetExplicit = true;
        // R7-SERVLET-02：setContentType("text/html;charset=ISO-8859-1") 之后 setCharacterEncoding("UTF-8")
        // 必须覆盖 contentType 内的旧 charset（getContentType/响应头均使用新值）。
        this.contentType = replaceContentTypeCharset(this.contentType, charset);
    }

    /** 把 Content-Type 中的 charset 参数替换为 {@code charset}（null = 删除该参数），保留其余参数。 */
    private static String replaceContentTypeCharset(String type, String charset) {
        if (type == null) {
            return null;
        }
        int idx = indexOfIgnoreCase(type, "charset=");
        if (idx < 0) {
            return charset == null ? type : type + ";charset=" + charset;
        }
        int valStart = idx + "charset=".length();
        int valEnd = type.indexOf(';', valStart);
        if (valEnd < 0) {
            valEnd = type.length();
        }
        String before = type.substring(0, idx);
        String after = type.substring(valEnd);
        if (charset == null) {
            String b = before.trim();
            if (b.endsWith(";")) {
                b = b.substring(0, b.length() - 1).trim();
            }
            String a = after.startsWith(";") ? after.substring(1).trim() : after.trim();
            if (b.isEmpty()) {
                return a;
            }
            if (a.isEmpty()) {
                return b;
            }
            return b + ";" + a;
        }
        return before + "charset=" + charset + after;
    }

    @Override
    public void setContentLength(int len) {
        setContentLengthLong(len);
    }

    @Override
    public void setContentLengthLong(long len) {
        if (committed || includeDepth > 0) {
            return;
        }
        setHeader("Content-Length", Long.toString(len));
    }

    @Override
    public void setContentType(String type) {
        if (committed) {
            return;
        }
        if (includeDepth > 0) {
            return; // include 目标不得改变响应 Content-Type
        }
        if (writerObtained) {
            // getWriter() 之后字符集已固定：忽略新 Content-Type 中的 charset，并回填已固定的 charset。
            this.contentType = replaceContentTypeCharset(type, characterEncoding);
            return;
        }
        this.contentType = type;
        if (type != null) {
            int idx = indexOfIgnoreCase(type, "charset=");
            if (idx >= 0) {
                String cs = type.substring(idx + "charset=".length()).trim();
                int semi = cs.indexOf(';');
                if (semi >= 0) {
                    cs = cs.substring(0, semi).trim();
                }
                if (!cs.isEmpty()) {
                    this.characterEncoding = cs;
                    this.charsetExplicit = true;
                }
            }
        }
    }

    @Override
    public void setBufferSize(int size) {
        // include 目标不得改变响应缓冲/头状态；对齐 Tomcat ApplicationHttpResponse（included=true 时 no-op）。
        if (includeDepth > 0) {
            return;
        }
        if (committed || body.size() > 0) {
            throw new IllegalStateException("Buffer size cannot be changed after content has been written");
        }
        // S-22（R9）：Servlet 6.0 仅要求「内容已写/已提交」时抛 ISE；size 为 preferred。
        // Tomcat 10.1/11 的 OutputBuffer.setBufferSize 对 <= 0 不抛异常（也不缩小缓冲）→ 保持当前缓冲不变。
        // 旧实现直接赋值会把 bufferSize 设为 0/负数，导致之后每次 write 都满足 body.size() >= bufferSize
        // 而立即自动提交（副作用）。正数照旧设置（至少与请求值一样大）。
        if (size <= 0) {
            return;
        }
        this.bufferSize = size;
    }

    @Override
    public int getBufferSize() {
        return bufferSize;
    }

    @Override
    public void flushBuffer() {
        flushWriter();
        flushToConnector(true);
    }

    @Override
    public void resetBuffer() {
        if (committed) {
            throw new IllegalStateException("Response is already committed");
        }
        flushWriter(); // 内部刷新（不触发流式提交）
        body.reset();
        totalBodyBytes = 0;
        clearFileBody();
    }

    @Override
    public boolean isCommitted() {
        return committed;
    }

    @Override
    public void reset() {
        // include 目标不得清空调用方响应（状态/头/缓冲）；对齐 Tomcat Response.reset() 的 included 直接返回
        // （Servlet 6.0 §8.3）。
        if (includeDepth > 0) {
            return;
        }
        if (committed) {
            throw new IllegalStateException("Response is already committed");
        }
        flushWriter(); // 内部刷新（不触发流式提交）
        status = SC_OK;
        reasonPhrase = null;
        headers.clear();
        body.reset();
        totalBodyBytes = 0;
        clearFileBody();
        // Servlet 6.0 reset()：清除 getWriter()/getOutputStream() 的互斥占用状态（下一次可选择任一出口），
        // 但不清 bodyGeneration / 不 invalidate 已取得的 Writer/OutputStream —— 规范要求 reset 后同一流仍可写
        // （TCK resetTest/resetTest1 在 reset() 后通过原 ServletOutputStream 写 "Test PASSED"/"YesPlease"；
        // 对齐 Tomcat：流对象共享底层 OutputBuffer，reset 只丢弃缓冲内容，不使已取得的流失效）。
        // 注意：sendRedirect/sendError/prepareForErrorDispatch 仍用 resetWriterStreamFlags() 丢弃旧流。
        resetStreamFlagsPreservingStreams();
        characterEncoding = null;
        contentType = null;
        charsetExplicit = false;
        locale = Locale.getDefault();
        errorSent = false;
        redirectSent = false;
        trailerFieldsSupplier = null;
    }

    @Override
    public void setLocale(Locale loc) {
        if (loc == null || committed || includeDepth > 0) {
            return;
        }
        this.locale = loc;
        // Content-Language（BCP 47 语言标签，如 en-US）。
        StringBuilder lang = new StringBuilder(loc.getLanguage());
        if (loc.getCountry() != null && !loc.getCountry().isEmpty()) {
            lang.append('-').append(loc.getCountry());
        }
        if (lang.length() > 0) {
            setHeader("Content-Language", lang.toString());
        }
        // 仅在应用未显式指定字符集、且 getWriter() 尚未调用时按 locale 推导（Servlet 6.0 §5.4；
        // ja → Shift_JIS）。locale 本身与 Content-Language 不受 getWriter() 影响（TCK getLocaleTest
        // 先 getWriter() 再 setLocale 后仍要求 getLocale() 返回设置值）。
        if (!charsetExplicit && !writerObtained) {
            this.characterEncoding = charsetForLocale(loc);
            if (contentType != null) {
                this.contentType = replaceContentTypeCharset(contentType, characterEncoding);
            }
        }
    }

    private static String charsetForLocale(Locale loc) {
        String lang = loc.getLanguage() == null ? "" : loc.getLanguage().toLowerCase(Locale.ROOT);
        String country = loc.getCountry() == null ? "" : loc.getCountry().toUpperCase(Locale.ROOT);
        return switch (lang) {
            case "ja" -> "JP".equals(country) ? "EUC-JP" : "Shift_JIS";
            case "zh" -> "CN".equals(country) ? "GB18030" : "GBK";
            case "ko" -> "EUC-KR";
            default -> "ISO-8859-1";
        };
    }

    @Override
    public Locale getLocale() {
        return locale;
    }

    /**
     * 响应 trailer 字段（Servlet 4.0；2026-12-26 第三轮 E + 第四轮 HTTP/1.1）：应用在响应提交前声明 {@code Supplier}；
     * 连接器在响应收尾时求值并发送（HTTP/2：END_STREAM 前以 trailing HEADERS；**HTTP/1.1：若声明了非空 trailers →
     * 以 chunked 编码 + 尾部字段发送**（2026-12-26 第四轮）；HTTP/1.0 / HEAD / 1xx·204·304 不发 trailers）。
     * {@code null} 或返回空 map 清除/不发送 trailers（保持原 Content-Length 路径）。
     *
     * @throws IllegalStateException 响应已提交（{@link #isCommitted()}；含流式响应已发首帧）
     */
    @Override
    @CompatibilityStatus(value = CompatibilityStatus.Status.SUPPORTED, phase = "Phase 8",
            note = "Servlet 4.0 响应 trailers：HTTP/2 trailing HEADERS（2026-12-26 第三轮）+ HTTP/1.1 chunked trailers（2026-12-26 第四轮）")
    public void setTrailerFields(Supplier<Map<String, String>> supplier) {
        if (committed) {
            throw new IllegalStateException("Cannot set trailer fields after the response has been committed");
        }
        // Servlet 4.0/6.0：底层协议不支持 trailer（HTTP/1.0）→ IllegalStateException（TCK TrailerTestWithHTTP10）。
        RequestImpl req = request;
        if (req != null && "HTTP/1.0".equalsIgnoreCase(req.getProtocol())) {
            throw new IllegalStateException("Trailer fields are not supported for HTTP/1.0");
        }
        this.trailerFieldsSupplier = supplier;
    }

    /**
     * 返回 {@link #setTrailerFields(Supplier)} 声明的 supplier（未设置 → null）。
     * 默认 HttpServletResponse.getTrailerFields() 返回 null，即使已设置 trailer 也读不到（TCK TrailerTest 依赖
     * setTrailerFields 后立即 getTrailerFields().get() 得到同一 map）。
     */
    @Override
    public Supplier<Map<String, String>> getTrailerFields() {
        return trailerFieldsSupplier;
    }

    /** 响应 trailer supplier 访问器（ContainerAdapter → ConnectorResponse；null = 未设置）。 */
    public Supplier<Map<String, String>> trailerFieldsSupplier() {
        return trailerFieldsSupplier;
    }

    // ------------------------------------------------------------------
    // HttpServletResponse
    // ------------------------------------------------------------------

    /**
     * 容器内部会话 Cookie 写入（仅 {@code RequestImpl.sendSessionCookie} 调用）：不受 includeDepth 限制。
     * TCK httpsessionx：跨 Context include 的 GetNewSession 调 {@code getSession(true)} 后，客户端需收到
     * JSESSIONID 才能在下一次请求 include InvalidateHttpSession 时找到该会话；应用层的 addCookie/addHeader
     * 仍受 include 响应隔离（Servlet 6.0 §8.3）；Tomcat 对容器会话 Cookie 也是直接写底层 Response。
     */
    public void addSessionCookieHeader(String value) {
        if (committed || value == null) {
            return;
        }
        headers.computeIfAbsent(norm("Set-Cookie"), k -> new HeaderEntry("Set-Cookie")).values.add(value);
    }

    @Override
    public void addCookie(Cookie cookie) {
        // include 目标不得修改响应头（Set-Cookie 是响应头）；Servlet 6.0 §8.3 / Tomcat Response.addCookie。
        if (committed || cookie == null || includeDepth > 0) {
            return;
        }
        String name = cookie.getName();
        String value = cookie.getValue() == null ? "" : cookie.getValue();
        // 2026-12-26 R6 S-10：Cookie name 必须是 RFC 6265 token；value 不得含 CTL/空格/`,`/`;`/`"`/`\`
        // （防 Set-Cookie 头注入/属性注入；与 Tomcat Rfc6265CookieProcessor 校验口径一致）。非法 → IAE。
        if (!isCookieToken(name)) {
            throw new IllegalArgumentException("Invalid cookie name");
        }
        if (!isValidCookieValue(value)) {
            throw new IllegalArgumentException("Invalid cookie value");
        }
        StringBuilder sb = new StringBuilder();
        sb.append(name).append('=').append(value);
        if (cookie.getPath() != null) {
            sb.append("; Path=").append(cookie.getPath());
        }
        if (cookie.getDomain() != null) {
            sb.append("; Domain=").append(cookie.getDomain());
        }
        if (cookie.getMaxAge() >= 0) {
            sb.append("; Max-Age=").append(cookie.getMaxAge());
        }
        if (cookie.getSecure()) {
            sb.append("; Secure");
        }
        if (cookie.isHttpOnly()) {
            sb.append("; HttpOnly");
        }
        // 2026-12-26 R6 S-10：Servlet 6.0 泛型 Cookie 属性（SameSite / Partitioned / Priority …）此前被静默丢弃。
        // 标准属性已由 Cookie 的专用字段输出（优先保留）；同名（忽略大小写）泛型属性去重跳过，其余按插入顺序追加。
        Map<String, String> attributes = cookie.getAttributes();
        if (attributes != null && !attributes.isEmpty()) {
            Set<String> seen = new HashSet<>();
            seen.add("path");
            seen.add("domain");
            seen.add("max-age");
            seen.add("secure");
            seen.add("httponly");
            for (Map.Entry<String, String> entry : attributes.entrySet()) {
                String attrName = entry.getKey();
                if (!isCookieToken(attrName)) {
                    throw new IllegalArgumentException("Invalid cookie attribute name");
                }
                String lower = attrName.toLowerCase(Locale.ROOT);
                if (!seen.add(lower)) {
                    continue; // 与标准属性/先前属性重名 → 去重（先出现的生效）
                }
                String attrValue = entry.getValue();
                if (attrValue == null || attrValue.isEmpty()) {
                    sb.append("; ").append(attrName);
                } else {
                    if (!isValidCookieAttributeValue(attrValue)) {
                        throw new IllegalArgumentException("Invalid cookie attribute value");
                    }
                    sb.append("; ").append(attrName).append('=').append(attrValue);
                }
            }
        }
        addHeader("Set-Cookie", sb.toString());
    }

    @Override
    public boolean containsHeader(String name) {
        return headers.containsKey(norm(name));
    }

    @Override
    public String encodeURL(String url) {
        return url; // Phase 4：不启用 URL 重写（仅 Cookie 会话跟踪）
    }

    @Override
    public String encodeRedirectURL(String url) {
        return url;
    }

    @Override
    public void sendError(int sc, String msg) throws IOException {
        if (committed) {
            throw new IllegalStateException("Response is already committed");
        }
        // include 目标不得设置状态/错误页/响应体（Servlet 6.0 §8.3）；对齐 Tomcat Response.sendError 的
        // included 直接返回（committed 时仍按上面抛 ISE）。
        if (includeDepth > 0) {
            return;
        }
        // 2026-12-26 R6 S-03：先把 Writer 中尚未 flush 的字符推入 body（内部刷新，不触发流式提交），
        // 随后 body.reset() 丢弃 → 经 getWriter() 缓冲的残留内容不会拼到错误体之后/污染错误页。
        flushWriter();
        status = sc;
        reasonPhrase = null;
        errorSent = true;
        errorStatus = sc;
        errorMessage = msg;
        body.reset();
        totalBodyBytes = 0;
        clearFileBody();
        // 2026-12-26 R6 S-02：对齐 Tomcat sendError → resetBuffer(true)：解除 writer/stream 互斥标志并丢弃旧对象，
        // 使错误页（或 sendError 之后）可重新选择 getWriter()/getOutputStream()。
        resetWriterStreamFlags();
        String text = msg == null || msg.isEmpty() ? (sc + " " + defaultReason(sc)) : msg;
        byte[] errorBody = text.getBytes(StandardCharsets.UTF_8);
        body.writeBytes(errorBody);
        totalBodyBytes = errorBody.length;
        // 先设置 Content-Type 再 committed=true（setContentType 在 committed 后是 no-op）。
        // 否则错误响应会没有 Content-Type（或残留旧值），Safari 会把无 Content-Type 的响应当文件下载。
        // 单一来源：sendError(int) 与 sendError(int, String) 的默认错误体都使用 ERROR_CONTENT_TYPE
        // （不再以消息有无分叉；TCK HttpServletResponse#sendError(int, String) 期望 text/html）。
        setContentType(ERROR_CONTENT_TYPE);
        committed = true;
    }

    @Override
    public void sendError(int sc) throws IOException {
        sendError(sc, null);
    }

    @Override
    public void sendRedirect(String location) throws IOException {
        redirect(location, true);
    }

    /**
     * 容器内部使用：写相对 Location（不做绝对化），用于 /ctx → /ctx/ 等既有行为；保持 OWC 既有测试语义。
     */
    public void sendRedirectRelative(String location) throws IOException {
        redirect(location, false);
    }

    private void redirect(String location, boolean absolutize) throws IOException {
        if (committed) {
            throw new IllegalStateException("Response is already committed");
        }
        // include 目标不得设置 Location/状态/提交（Servlet 6.0 §8.3）；对齐 Tomcat Response.sendRedirect。
        if (includeDepth > 0) {
            return;
        }
        if (absolutize) {
            // Servlet 6.0 §5.5：sendRedirect 把相对/根相对 Location 转为绝对 URL。
            location = absoluteRedirectLocation(location);
        }
        // Servlet 6.0：sendRedirect 清空缓冲并提交响应；旧 Writer/OutputStream 的残留与后续写入均丢弃。
        flushWriter();
        status = SC_FOUND;
        reasonPhrase = null;
        setHeader("Location", location);
        redirectSent = true;
        committed = true;
        body.reset();
        totalBodyBytes = 0;
        clearFileBody();
        resetWriterStreamFlags();
    }

    /** 仅对真正的相对引用（不含 scheme、不以 '/' 或 '\\' 开头）做绝对化；其余原样返回。 */
    private String absoluteRedirectLocation(String location) {
        if (location == null || location.isEmpty()) {
            return location;
        }
        char first = location.charAt(0);
        if (first == '\\') {
            return location;
        }
        RequestImpl req = request;
        String scheme = req == null ? null : req.getScheme();
        String host = req == null ? null : req.getServerName();
        StringBuilder authority = null;
        if (scheme != null && !scheme.isEmpty() && host != null && !host.isEmpty()) {
            authority = new StringBuilder();
            authority.append(scheme).append("://").append(host);
            int port = req.getServerPort();
            boolean defaultPort = ("http".equals(scheme) && port == 80)
                    || ("https".equals(scheme) && port == 443);
            if (!defaultPort && port > 0) {
                authority.append(':').append(port);
            }
        }
        if (first == '/') {
            // 根相对引用（/path）：相对服务器根解析为绝对 URL（TCK sendRedirectWithLeadingSlashTest）。
            if (authority == null) {
                return location;
            }
            if (location.startsWith("//")) {
                return location; // scheme-relative：保持原样
            }
            return authority.append(location).toString();
        }
        // 已带 scheme（http:、https:、mailto: 等）→ 视为绝对 URL，保持原样。
        for (int i = 0; i < location.length(); i++) {
            char c = location.charAt(i);
            if (c == ':') {
                return location;
            }
            if (!(Character.isLetterOrDigit(c) || c == '+' || c == '-' || c == '.')) {
                break;
            }
        }
        if (req == null) {
            return location;
        }
        if (scheme == null || scheme.isEmpty() || host == null || host.isEmpty()) {
            return location;
        }
        StringBuilder sb = authority;
        String base = req.getRequestURI();
        if (base == null || base.isEmpty()) {
            base = "/";
        }
        if (first == '?') {
            // 查询串相对引用：保留当前路径，仅替换 query。
            return sb.append(base).append(location).toString();
        }
        if (first == '#') {
            return sb.append(base).append(location).toString();
        }
        int cut = location.length();
        for (int i = 0; i < location.length(); i++) {
            char c = location.charAt(i);
            if (c == '?' || c == '#') {
                cut = i;
                break;
            }
        }
        String relPath = location.substring(0, cut);
        String suffix = location.substring(cut);
        int lastSlash = base.lastIndexOf('/');
        String dir = lastSlash >= 0 ? base.substring(0, lastSlash + 1) : "/";
        sb.append(normalizeRelativePath(dir + relPath)).append(suffix);
        return sb.toString();
    }

    private static String normalizeRelativePath(String path) {
        boolean trailingSlash = path.endsWith("/");
        java.util.ArrayDeque<String> stack = new java.util.ArrayDeque<>();
        for (String seg : path.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                if (!stack.isEmpty()) {
                    stack.removeLast();
                }
            } else {
                stack.addLast(seg);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String seg : stack) {
            sb.append('/').append(seg);
        }
        if (sb.length() == 0) {
            return "/";
        }
        if (trailingSlash) {
            sb.append('/');
        }
        return sb.toString();
    }

    @Override
    public void setDateHeader(String name, long date) {
        setHeader(name, formatDate(date));
    }

    @Override
    public void addDateHeader(String name, long date) {
        addHeader(name, formatDate(date));
    }

    @Override
    public void setHeader(String name, String value) {
        // 被 include 的资源不得修改响应头（Servlet 6.0 §8.3；includeDepth 由 StandardContext 的 INCLUDE 派发维护）。
        if (committed || includeDepth > 0) {
            return;
        }
        if (value == null) {
            // Servlet 容器惯例（与 Tomcat 一致）：setHeader(name, null) 移除该头。
            // Spring DispatcherServlet 处理异常时会 setHeader("Content-Type", null) /
            // setHeader("Content-Disposition", null) 清空旧值；若存成字符串 "null"，
            // 浏览器会看到 Content-Disposition: null 而把错误响应当文件下载。
            headers.remove(norm(name));
            return;
        }
        HeaderEntry entry = headers.computeIfAbsent(norm(name), k -> new HeaderEntry(name));
        entry.values.clear();
        entry.values.add(value);
    }

    @Override
    public void addHeader(String name, String value) {
        if (committed || includeDepth > 0) {
            return;
        }
        if (value == null) {
            headers.remove(norm(name));
            return;
        }
        headers.computeIfAbsent(norm(name), k -> new HeaderEntry(name)).values.add(value);
    }

    /**
     * 2026-12-26 第五轮：sendfile 文件体由 {@link #setFileBody} 置 committed 后，WAF 响应侧仍需补写自己的
     * 检测标记头（{@code X-OWC-WAF}/{@code X-OWC-Request-Id}）。仅在 {@code fileBody=true} 时生效——应用层
     * committed 后 {@link #setHeader} 的 no-op 语义保持不变；由 {@code WafManager.afterResponse} 调用。
     */
    public void setHeaderAfterFileBodyCommit(String name, String value) {
        if (!fileBody || value == null) {
            return;
        }
        HeaderEntry entry = headers.computeIfAbsent(norm(name), k -> new HeaderEntry(name));
        entry.values.clear();
        entry.values.add(value);
    }

    /**
     * 2026-12-26 R6 审查 F3/L2：WAF 响应侧延迟补充标记头（X-OWC-WAF / X-OWC-Request-Id）。
     * 允许「逻辑 committed 但响应头尚未真正发出」的情况：h1 flushBuffer / DefaultServlet 的 os.flush、
     * sendfile 的 setFileBody、以及响应侧 WAF 禁用 h2 应用流式后的缓冲响应（此时普通 setHeader 因 committed
     * 被忽略）。若 h2 已开始流式发送（streaming=true；头已发出）则忽略。
     */
    public void setWafResponseHeader(String name, String value) {
        if (name == null || value == null || streaming) {
            return;
        }
        HeaderEntry entry = headers.computeIfAbsent(norm(name), k -> new HeaderEntry(name));
        entry.values.clear();
        entry.values.add(value);
    }

    @Override
    public void setIntHeader(String name, int value) {
        setHeader(name, Integer.toString(value));
    }

    @Override
    public void addIntHeader(String name, int value) {
        addHeader(name, Integer.toString(value));
    }

    @Override
    public void setStatus(int sc) {
        if (committed || includeDepth > 0) {
            return;
        }
        this.status = sc;
        this.reasonPhrase = null;
    }

    @Override
    public int getStatus() {
        return status;
    }

    @Override
    public String getHeader(String name) {
        HeaderEntry entry = headers.get(norm(name));
        return entry == null || entry.values.isEmpty() ? null : entry.values.get(0);
    }

    @Override
    public Collection<String> getHeaders(String name) {
        HeaderEntry entry = headers.get(norm(name));
        // TCK getHeadersTest：返回的集合必须可修改（应用可 remove），且不得反映内部存储。
        return entry == null ? new ArrayList<>() : new ArrayList<>(entry.values);
    }

    @Override
    public Collection<String> getHeaderNames() {
        List<String> names = new ArrayList<>();
        for (HeaderEntry entry : headers.values()) {
            names.add(entry.name);
        }
        return Collections.unmodifiableList(names);
    }

    // ------------------------------------------------------------------
    // 内部（owc-servlet / owc-container 使用）
    // ------------------------------------------------------------------

    /** 由 RequestImpl 构造时调用：关联所属请求（非阻塞 IO 判定 isAsyncStarted 用）。 */
    void attachRequest(RequestImpl request) {
        this.request = request;
    }

    /** include 派发开始：期间忽略一切头/状态/内容类型变更（Servlet 6.0 §8.3）。 */
    public void beginInclude() {
        includeDepth++;
    }

    /** include 派发结束：恢复头变更能力。 */
    public void endInclude() {
        if (includeDepth > 0) {
            includeDepth--;
        }
    }

    /** 所属请求（可能为 null，如容器内部/错误页场景）。 */
    RequestImpl request() {
        return request;
    }

    void writeBodyByte(int b) {
        if (sealedByWafBlock || outputSuspended) {
            return;
        }
        clearFileBody();
        body.write(b);
        totalBodyBytes++;
        afterBodyWrite();
    }

    void writeBody(byte[] b, int off, int len) {
        if (sealedByWafBlock || outputSuspended) {
            return;
        }
        clearFileBody();
        if (b == null) {
            throw new NullPointerException("buffer is null");
        }
        if (off < 0 || len < 0 || off + len > b.length) {
            throw new IndexOutOfBoundsException();
        }
        body.write(b, off, len);
        totalBodyBytes += len;
        afterBodyWrite();
    }

    /** 写入后检查缓冲是否已满：满 → 提交；HTTP/2 流式下同时增量发送已写字节。 */
    private void afterBodyWrite() {
        // Content-Length 已声明且写入达到该长度 → 响应自动提交（Servlet 6.0 §5.3；TCK flushBufferTest）。
        // 仅 HTTP/1.1（无流式桥）走此路径：HTTP/2 必须保持整包缓冲，直到 Http2Handler 完成
        // maxResponseBodyBytes 上限检查（整包超限 → RST 且不得先发 HEADERS），并由整包路径单帧发出
        // （h2FilterBufferedResponseFallsBackToWholePacket）；h2 的增量提交由显式 flush / 缓冲满 / 结束驱动。
        String cl = (streamListener == null || streamListener.autoCommitAtContentLength())
                ? getHeader("Content-Length") : null;
        if (cl != null) {
            try {
                long declared = Long.parseLong(cl.trim());
                if (declared >= 0 && totalBodyBytes >= declared) {
                    if (streamListener == null) {
                        flushToConnector(false);
                        return;
                    }
                    // R4：HTTP/1.1 流式桥保留「写入达到声明 Content-Length 即逻辑提交」语义（isCommitted()），
                    // 但**不**在此刻固化响应定界：旧整包路径在结束时按实际 body 长度生成 Content-Length，
                    // 若提前按声明长度开始定长流式，后续写入（Filter 前缀先写 / DefaultServlet forward 等
                    // 声明长度与实际写入不一致的兼容场景）会被截断。真正流式由显式 flush / 缓冲写满 / 结束驱动，
                    // 首块超过声明长度时退回 chunked（见 NioConnection.H1StreamSink.start）。
                    committed = true;
                }
            } catch (NumberFormatException ignored) {
                // 非法 Content-Length：忽略
            }
        }
        if (!sealedByWafBlock && body.size() >= bufferSize) {
            flushToConnector(false);
        }
    }

    /** 内部直接写文本（不经过 Writer 缓冲）。 */
    public void writeBodyDirect(byte[] bytes) {
        if (sealedByWafBlock) {
            return;
        }
        clearFileBody();
        body.writeBytes(bytes);
        totalBodyBytes += bytes.length;
    }

    public void flushWriter() {
        if (writer != null) {
            writerFlushingInternally = true;
            try {
                writer.flush();
            } finally {
                writerFlushingInternally = false;
            }
        }
    }

    public byte[] bodyBytes() {
        flushWriter();
        return body.toByteArray();
    }

    // ------------------------------------------------------------------
    // 流式响应（2026-12-26；HTTP/2 应用层 flush 增量输出）
    // ------------------------------------------------------------------

    /** 安装流式回调（ContainerAdapter 在连接器 supportsStreaming() 时安装）。 */
    public void setStreamListener(StreamListener listener) {
        this.streamListener = listener;
    }

    /**
     * 2026-12-26 R6 审查 F3（Major）：WAF 响应侧整包扫描需要完整响应体；在调用应用链之前调用本方法关闭本响应的
     * 增量流式输出（仅在尚未开始流式时生效）。之后 flush/缓冲满只置 committed，不向连接器增量发送；响应体由
     * afterResponse 扫描后整包提交（可正确 403 / detect）。
     */
    public void disableResponseStreamingForWaf() {
        if (!streamDecided && !streaming) {
            this.streamListener = null;
        }
    }

    /**
     * R7-CROSS-01：启用 WAF 有界响应缓冲（h2 应用层流式 + 响应体扫描的折中）。
     *
     * <p>缓冲未超过 {@code maxBufferedBytes} 且应用未显式 flush 时保持整包缓冲（使 afterResponse 能完整扫描
     * 前缀并 block/detect）；一旦应用显式 flush 或缓冲超过上限，先调用 {@code handler} 扫描已缓冲前缀
     * （可 block/detect），未被拦截则切回真正的流式输出并跳过后段扫描（由 WAF 记事件）。内存上限
     * ≈ {@code maxBufferedBytes}，不再随响应体无限增长。</p>
     */
    public void enableWafResponseBuffering(int maxBufferedBytes, WafBufferBoundaryHandler handler) {
        if (!streamDecided && !streaming) {
            this.wafBufferLimit = Math.max(0, maxBufferedBytes);
            this.wafBufferBoundaryHandler = handler;
        }
    }

    /** 是否已处理 WAF 有界缓冲边界（WAF afterResponse 据此跳过后段重复扫描）。 */
    public boolean isWafBufferBoundaryHandled() {
        return wafBufferBoundaryHandled;
    }

    /**
     * R8-CROSS-01：WAF 边界扫描已按 block 语义改写响应（prepareForErrorDispatch + 403 WAF 页）后封口。
     * 之后应用的 write/flush/WAF 边界重入全部 no-op：不追加 403 body、不重开流式、不改变 headers/status。
     */
    public void sealAfterWafBlock() {
        this.sealedByWafBlock = true;
    }

    /** 是否已被 WAF block 封口（测试/容器诊断用）。 */
    public boolean isSealedByWafBlock() {
        return sealedByWafBlock;
    }

    /**
     * forward 完成后关闭进一步输出（对齐 Tomcat ResponseFacade.finish / Servlet 6.0 §8.4）：
     * 调用方在 {@code RequestDispatcher.forward} 返回后继续写的字节/字符不得追加到转发响应。
     * 只影响后续应用写入；已提交的响应体仍由容器正常写回连接器。
     */
    public void suspendOutput() {
        this.outputSuspended = true;
    }

    /** 是否已因 forward 完成而禁止继续输出。 */
    public boolean isOutputSuspended() {
        return outputSuspended;
    }

    /** R9-D5-01：注册"最终提交前"钩子（在响应最终定型：async 完成/错误页派发/异常处理之后，commit 写回之前执行）。 */
    public void addBeforeCommitHook(Runnable hook) {
        if (hook != null && !beforeCommitHooksFired) {
            beforeCommitHooks.add(hook);
        }
    }

    /**
     * R9-D5-01：在最终 commit 之前触发并清空提交前钩子（幂等；钩子异常不影响响应提交）。
     * 由 {@code ContainerAdapter.commit} 在写回连接器前调用一次。
     */
    public void fireBeforeCommitHooks() {
        if (beforeCommitHooksFired || beforeCommitHooks.isEmpty()) {
            beforeCommitHooksFired = true;
            return;
        }
        beforeCommitHooksFired = true;
        java.util.List<Runnable> snapshot = new ArrayList<>(beforeCommitHooks);
        beforeCommitHooks.clear();
        for (Runnable hook : snapshot) {
            try {
                hook.run();
            } catch (RuntimeException ignored) {
                // 响应扫描/收尾钩子失败不得阻断响应提交（WAF 自身已记录错误事件）
            }
        }
    }

    /** R9-D5-01：响应体扫描幂等标记；首次调用返回 true，之后 false。 */
    public boolean markWafResponseScanned() {
        if (wafResponseScanned) {
            return false;
        }
        wafResponseScanned = true;
        return true;
    }

    /** 是否已进入流式响应（首次 flush 已把状态/头发给连接器，此后不可改状态/头/错误页）。 */
    public boolean isStreamingActive() {
        return streaming;
    }

    /** 已写入响应体的总字节数（含已流式发送的字节；供访问日志 %b）。 */
    public long totalBodyBytes() {
        return totalBodyBytes;
    }

    /**
     * 流式收尾（容器在请求结束 commit 时调用）：把 Writer 缓冲与剩余响应体字节交给流式回调，
     * 由连接器发送并以 END_STREAM 结束。未进入流式时为空操作（非流式路径仍用 {@link #bodyBytes()}）。
     */
    public void finishStreaming() {
        if (sealedByWafBlock || !streaming || streamListener == null) {
            return;
        }
        flushWriter();
        streamListener.onComplete(this, takeBody());
    }

    /** 应用 flush / 缓冲满 / 显式 commit：置 committed，并在流式回调存在时增量发送。 */
    private void flushToConnector(boolean explicit) {
        if (sealedByWafBlock || outputSuspended) {
            return;
        }
        committed = true;
        StreamListener listener = streamListener;
        if (listener == null || errorSent || redirectSent) {
            // 错误 / 重定向响应保持整包缓冲（错误页仍可替换；也避免 forward 结尾的 flushBuffer 提前发送错误体）
            return;
        }
        // R7-CROSS-01：WAF 有界缓冲。自动 buffer-full 时在上限内继续缓冲；显式 flush 或超过上限时
        // 先扫描已缓冲前缀（block/detect），未拦截则切回流式并跳过后续扫描。
        if (wafBufferLimit >= 0 && !streamDecided && !wafBufferBoundaryHandled) {
            if (!explicit && body.size() <= wafBufferLimit) {
                return; // 上限内继续整包缓冲，等待 afterResponse 完整扫描
            }
            wafBufferBoundaryHandled = true;
            WafBufferBoundaryHandler handler = wafBufferBoundaryHandler;
            boolean blocked = false;
            if (handler != null) {
                try {
                    blocked = handler.onWafBufferBoundary(this);
                } catch (RuntimeException ignored) {
                    blocked = false;
                }
            }
            if (blocked) {
                return; // WAF 已通过 prepareForErrorDispatch + 403 响应改写；保持非流式整包提交
            }
        }
        if (!streamDecided) {
            streamDecided = true;
            streaming = listener.tryStart(this);
        }
        if (!streaming) {
            return;
        }
        listener.onFlush(this, takeBody());
    }

    /** 从 body 取走全部待发字节并清空缓冲（已计入 totalBodyBytes，不清总计数）。 */
    private byte[] takeBody() {
        if (body.size() == 0) {
            return EMPTY_BYTES;
        }
        byte[] bytes = body.toByteArray();
        body.reset();
        return bytes;
    }

    /** 无内部缓冲的字符编码 Writer：每次 write 立即按固定字符集编码写入底层字节 sink。 */
    private static final class CharsetWriter extends java.io.Writer {
        private final Charset charset;
        private final OutputStream sink;

        CharsetWriter(Charset charset, OutputStream sink) {
            this.charset = charset;
            this.sink = sink;
        }

        @Override
        public void write(char[] cbuf, int off, int len) throws IOException {
            if (len == 0) {
                return;
            }
            sink.write(new String(cbuf, off, len).getBytes(charset));
        }

        @Override
        public void write(String str, int off, int len) throws IOException {
            if (len == 0) {
                return;
            }
            sink.write(str.substring(off, off + len).getBytes(charset));
        }

        @Override
        public void write(int c) throws IOException {
            sink.write(String.valueOf((char) c).getBytes(charset));
        }

        @Override
        public void flush() throws IOException {
            sink.flush();
        }

        @Override
        public void close() throws IOException {
            sink.close();
        }
    }

    /** Writer 的底层输出：写字节入 body 并计数；flush()（应用 PrintWriter.flush()）触发流式增量发送。 */
    private final class WriterBodySink extends OutputStream {
        private boolean invalidated;

        @Override
        public void write(int b) {
            if (sealedByWafBlock || outputSuspended || invalidated) {
                return;
            }
            body.write(b);
            totalBodyBytes++;
            afterBodyWrite();
        }

        @Override
        public void write(byte[] b, int off, int len) {
            if (sealedByWafBlock || outputSuspended || invalidated) {
                return;
            }
            if (b == null) {
                throw new NullPointerException();
            }
            if (off < 0 || len < 0 || off + len > b.length) {
                throw new IndexOutOfBoundsException();
            }
            body.write(b, off, len);
            totalBodyBytes += len;
            // R8-CROSS-02：getWriter() 路径同样走「缓冲写满自动 flush / WAF 有界缓冲边界」检查。
            afterBodyWrite();
        }

        @Override
        public void flush() {
            if (!sealedByWafBlock && !outputSuspended && !invalidated && !writerFlushingInternally) {
                flushToConnector(true);
            }
        }
    }

    // ------------------------------------------------------------------
    // sendfile 文件体（2026-12-25；OWC-DESIGN-011 §5）
    // ------------------------------------------------------------------

    /**
     * 设置「文件体」：响应体由连接器以零拷贝（{@code FileChannel.transferTo}）从 {@code file} 的
     * {@code [offset, offset + length)} 写出；与内存 body 互斥。设置后视为已提交（{@code committed = true}），
     * 调用方不得再写字节体 / sendError / sendRedirect。
     *
     * <p>仅当连接器支持时才应调用：明文 HTTP/1.x NIO（{@code FileChannel.transferTo} 零拷贝）与 HTTP/2
     * （2026-12-26：{@code Http2Handler} 按流控窗口分块读文件发 DATA，h2c / TLS h2 均适用）；
     * HTTP/1.x 的 TLS / 应用包装响应等场景应走原有字节体路径。</p>
     */
    public void setFileBody(Path file, long offset, long length) {
        if (committed) {
            throw new IllegalStateException("Response is already committed");
        }
        if (file == null || offset < 0 || length < 0) {
            throw new IllegalArgumentException("invalid file body: " + file + " offset=" + offset + " length=" + length);
        }
        if (writer != null) {
            writer.flush();
            writer = null;
            writerObtained = false;
        }
        this.fileBodyPath = file;
        this.fileBodyOffset = offset;
        this.fileBodyLength = length;
        this.fileBody = true;
        this.body.reset();
        this.totalBodyBytes = length;
        this.committed = true;
    }

    /** 是否设置了 sendfile 文件体。 */
    public boolean hasFileBody() {
        return fileBody;
    }

    public Path fileBodyPath() {
        return fileBodyPath;
    }

    public long fileBodyOffset() {
        return fileBodyOffset;
    }

    public long fileBodyLength() {
        return fileBodyLength;
    }

    private void clearFileBody() {
        fileBody = false;
        fileBodyPath = null;
        fileBodyOffset = 0;
        fileBodyLength = 0;
    }

    /** 响应头（保留原始大小写）。 */
    public List<String[]> headerPairs() {
        List<String[]> pairs = new ArrayList<>();
        for (HeaderEntry entry : headers.values()) {
            for (String value : entry.values) {
                pairs.add(new String[] {entry.name, value});
            }
        }
        return pairs;
    }

    public String reasonPhrase() {
        return reasonPhrase;
    }

    public boolean isErrorSent() {
        return errorSent;
    }

    public int errorStatus() {
        return errorStatus;
    }

    public String errorMessage() {
        return errorMessage;
    }

    public boolean isRedirectSent() {
        return redirectSent;
    }

    /**
     * 为错误页派发做准备：清空已写入的错误体并解除提交标记（容器内部使用）。
     */
    public void prepareForErrorDispatch() {
        flushWriter();
        body.reset();
        totalBodyBytes = 0;
        clearFileBody();
        // 2026-12-26 R6 S-02：错误页与触发者共用同一 ResponseImpl —— 必须解除“已调用 getWriter/getOutputStream”
        // 互斥标志并丢弃旧 Writer/流对象（对齐 Tomcat resetBuffer(true) / reopenForErrorPage），否则
        // stream→writer / writer→stream 的错误页会抛 IllegalStateException 被默认错误体替换。
        resetWriterStreamFlags();
        trailerFieldsSupplier = null; // 2026-12-26 第三轮审查：错误页重置时不得沿用先前 setTrailerFields
        headers.remove("content-length");
        headers.remove("content-type");
        contentType = null;
        characterEncoding = null;
        charsetExplicit = false;
        committed = false;
        streamDecided = false;
        streaming = false;
    }

    /** 容器在错误页派发完成后调用：重置错误标志并强制提交。 */
    public void finishErrorDispatch() {
        errorSent = false;
        committed = true;
    }

    /** 清空正文（供容器写入默认错误体前使用）。 */
    public void clearBodyForContainer() {
        body.reset();
        totalBodyBytes = 0;
        clearFileBody();
    }

    /**
     * 2026-12-26 R6 S-02：解除 writer / outputStream 的互斥占用状态（丢弃旧对象）。
     * 调用前必须已 {@link #flushWriter()}（把旧 Writer 缓冲推入 body），之后由调用方 reset body。
     * bufferSize 保留（与 Tomcat resetBuffer(true) 保留 bufferSize 一致）。
     */
    private void resetWriterStreamFlags() {
        if (currentWriterSink != null) {
            currentWriterSink.invalidated = true;
            currentWriterSink = null;
        }
        bodyGeneration++;
        writer = null;
        outputStream = null;
        writerObtained = false;
        outputStreamObtained = false;
    }

    /**
     * reset() 专用：仅清除 writer/outputStream 的互斥占用标志，让下一次 getWriter()/getOutputStream() 可以重新
     * 选择出口；不提升 bodyGeneration、不 invalidate 已取得的 Writer/OutputStream（旧流对象继续写入同一 body）。
     * 已存在的 Writer 保留其既有编码（与 Tomcat 一致：Writer 一旦创建即绑定字符集），下次 getWriter() 复用；
     * 下一次 getOutputStream() 复用同一 ServletOutputStreamImpl。sendError/sendRedirect 等仍走
     * {@link #resetWriterStreamFlags()} 丢弃旧流。
     */
    private void resetStreamFlagsPreservingStreams() {
        writerObtained = false;
        outputStreamObtained = false;
    }

    /** 当前响应体写代次（OutputStream 写入校验用）。 */
    int bodyGeneration() {
        return bodyGeneration;
    }

    /** RFC 6265 token（Cookie 名 / 泛型属性名）：ASCII 字母数字与 {@code !#$%&'*+-.^_`|~}。 */
    private static boolean isCookieToken(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean alnum = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
            if (alnum) {
                continue;
            }
            if ("!#$%&'*+-.^_`|~".indexOf(c) >= 0) {
                continue;
            }
            return false;
        }
        return true;
    }

    /** Cookie value 校验（对齐 Tomcat Rfc6265CookieProcessor）：拒绝 CTL/空格/双引号/逗号/分号/反斜杠/DEL。 */
    private static boolean isValidCookieValue(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x21 || c == 0x22 || c == 0x2c || c == 0x3b || c == 0x5c || c == 0x7f) {
                return false;
            }
        }
        return true;
    }

    /** 泛型 Cookie 属性值校验：拒绝 CTL/DEL 与 {@code ;}（防止注入额外属性或拆分 Set-Cookie 头）。 */
    private static boolean isValidCookieAttributeValue(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f || c == ';') {
                return false;
            }
        }
        return true;
    }

    /** 设置自定义原因短语（容器内部/测试用）。 */
    public void reasonPhrase(String reasonPhrase) {
        this.reasonPhrase = reasonPhrase;
    }

    /** 是否已经因错误被提交（供容器判定）。 */
    public void markCommitted() {
        committed = true;
    }

    private static String formatDate(long epochMillis) {
        // 2026-12-26 R6 H5：IMF-fixdate（day 两位补零），避免 Date/Last-Modified/Expires 输出 "Sat, 5 Dec ..."。
        return HTTP_DATE.format(ZonedDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC));
    }

    private static String norm(String name) {
        return name == null ? "" : name.toLowerCase(Locale.ROOT);
    }

    /**
     * 大小写不敏感子串查找。纯 ASCII 输入走零分配快路径（regionMatches(true) 对 ASCII 与旧
     * {@code toLowerCase(Locale.ROOT).indexOf} 等价）；含非 ASCII 字符时回退到旧表达式本身
     * （Unicode 折叠如 U+017F/U+0130 与 ASCII 折叠不同 → 保证逐例等价，2026-12-26 审查 M1）。
     */
    private static int indexOfIgnoreCase(String s, String needle) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) >= 0x80) {
                return s.toLowerCase(Locale.ROOT).indexOf(needle);
            }
        }
        int max = s.length() - needle.length();
        for (int i = 0; i <= max; i++) {
            if (s.regionMatches(true, i, needle, 0, needle.length())) {
                return i;
            }
        }
        return -1;
    }

    private static String defaultReason(int sc) {
        return switch (sc) {
            case 200 -> "OK";
            case 201 -> "Created";
            case 204 -> "No Content";
            case 301 -> "Moved Permanently";
            case 302 -> "Found";
            case 304 -> "Not Modified";
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 500 -> "Internal Server Error";
            case 503 -> "Service Unavailable";
            default -> "";
        };
    }
}
