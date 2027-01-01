package com.openweb.owc.http;

/**
 * 请求超过限制（413 / 414 / 431）。始终强制断连。
 */
public class HttpLimitExceededException extends HttpProtocolException {

    private static final long serialVersionUID = 1L;

    public HttpLimitExceededException(HttpStatus status, String message) {
        super(status, message, true);
    }
}
