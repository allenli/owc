package com.openweb.owc.http;

import com.openweb.owc.core.exception.OwcException;

/**
 * HTTP 协议异常：携带应回应的状态码与“是否必须断开连接”标记。
 *
 * <p>安全语义（http11-compliance.md 第 3 节）：任何解析歧义（请求走私类）都必须
 * {@code closeAfter=true}，响应发出后强制关闭连接，绝不尝试复用。</p>
 */
public class HttpProtocolException extends OwcException {

    private static final long serialVersionUID = 1L;

    private final HttpStatus status;
    private final boolean closeAfter;

    public HttpProtocolException(HttpStatus status, String message) {
        this(status, message, true);
    }

    public HttpProtocolException(HttpStatus status, String message, boolean closeAfter) {
        super(message);
        this.status = status;
        this.closeAfter = closeAfter;
    }

    public HttpStatus status() {
        return status;
    }

    public boolean closeAfter() {
        return closeAfter;
    }
}
