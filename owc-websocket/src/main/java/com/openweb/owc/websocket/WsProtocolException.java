package com.openweb.owc.websocket;

/**
 * WebSocket 协议错误（携带应发送的关闭码：1002 协议错误 / 1007 非法 UTF-8 / 1009 消息过大）。
 */
public final class WsProtocolException extends Exception {

    private static final long serialVersionUID = 1L;

    private final int closeCode;

    public WsProtocolException(int closeCode, String message) {
        super(message);
        this.closeCode = closeCode;
    }

    /** 保留根因（如 DecodeException）供客户端 @OnError 观察（caused-by 链）。 */
    public WsProtocolException(int closeCode, String message, Throwable cause) {
        super(message, cause);
        this.closeCode = closeCode;
    }

    public int closeCode() {
        return closeCode;
    }
}
