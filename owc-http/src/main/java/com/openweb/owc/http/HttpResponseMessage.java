package com.openweb.owc.http;

import java.nio.file.Path;
import java.util.Map;
import java.util.function.Supplier;

/**
 * HTTP 响应消息（由上层构建，{@link Http11ResponseWriter} 序列化）。
 *
 * <p>状态可用 {@link HttpStatus} 或任意整数状态码表达（Servlet 可设置非标准码）。</p>
 *
 * <p>响应体二选一：内存 {@code byte[] body}，或「文件体」{@code fileBody(path, offset, length)}
 * （2026-12-25 sendfile：由连接器零拷贝写出 {@code FileChannel.transferTo}；与 {@code body} 互斥）。</p>
 */
public final class HttpResponseMessage {

    private static final byte[] EMPTY = new byte[0];

    private HttpStatus status = HttpStatus.OK;
    private int statusCode = 200;
    private String reasonPhrase = "OK";
    private final HttpHeaders headers = new HttpHeaders();
    private byte[] body = EMPTY;
    private Path fileBodyPath;
    private long fileBodyOffset;
    private long fileBodyLength;
    private boolean fileBody;
    /** 响应 trailer 字段来源（Servlet 4.0；2026-12-26 第三轮 E；null = 未设置）。收尾时求值。 */
    private Supplier<Map<String, String>> trailerFieldsSupplier;

    public HttpStatus status() {
        return status;
    }

    public void status(HttpStatus status) {
        this.status = status;
        this.statusCode = status.code();
        this.reasonPhrase = status.reason();
    }

    /** 实际状态码（支持 Servlet 设置的非标准码）。 */
    public int statusCode() {
        return statusCode;
    }

    public String reasonPhrase() {
        return reasonPhrase;
    }

    /**
     * 设置任意状态码（未知码时 {@link #status()} 返回 null，reason 缺省回退到已知原因短语）。
     */
    public void status(int code, String reason) {
        this.statusCode = code;
        HttpStatus known = HttpStatus.fromCode(code);
        this.status = known;
        this.reasonPhrase = (reason == null || reason.isEmpty())
                ? (known == null ? "" : known.reason()) : reason;
    }

    public Headers headers() {
        return headers;
    }

    /** 包内强类型视图（2026-12-26 审查 发布验证：避免写回器强制转换；headers 字段始终是 HttpHeaders）。 */
    HttpHeaders headersImpl() {
        return headers;
    }

    public byte[] body() {
        return body;
    }

    public void body(byte[] body) {
        this.body = body == null ? EMPTY : body;
        clearFileBody();
    }

    /** 是否以「文件体」形式写出（sendfile；与 {@link #body()} 互斥）。 */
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

    /**
     * 设置文件体：响应体 = {@code path} 的 {@code [offset, offset + length)}（sendfile 零拷贝）。
     * 会清空内存 body；{@code length == 0} / 非法参数 → {@link IllegalArgumentException}。
     */
    public void fileBody(Path path, long offset, long length) {
        if (path == null || offset < 0 || length < 0) {
            throw new IllegalArgumentException("invalid file body: " + path + " offset=" + offset + " length=" + length);
        }
        this.fileBodyPath = path;
        this.fileBodyOffset = offset;
        this.fileBodyLength = length;
        this.fileBody = true;
        this.body = EMPTY;
    }

    public void clearFileBody() {
        this.fileBody = false;
        this.fileBodyPath = null;
        this.fileBodyOffset = 0;
        this.fileBodyLength = 0;
    }

    /** 响应 trailer 字段来源（null = 未设置）。HTTP/2 写回器在 END_STREAM 前求值并以 trailing HEADERS 发送。 */
    public Supplier<Map<String, String>> trailerFieldsSupplier() {
        return trailerFieldsSupplier;
    }

    public void trailerFieldsSupplier(Supplier<Map<String, String>> supplier) {
        this.trailerFieldsSupplier = supplier;
    }

    public void reset() {
        status = HttpStatus.OK;
        statusCode = 200;
        reasonPhrase = "OK";
        headers.clear();
        body = EMPTY;
        clearFileBody();
        trailerFieldsSupplier = null;
    }

    /** 该状态是否禁止携带响应体（1xx / 204 / 304）。 */
    public boolean bodyForbidden() {
        return (statusCode >= 100 && statusCode < 200) || statusCode == 204 || statusCode == 304;
    }
}
