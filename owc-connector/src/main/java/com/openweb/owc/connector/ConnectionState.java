package com.openweb.owc.connector;

/**
 * 连接状态机（与 docs/architecture/core-interfaces.md 第 4 节一致）。
 */
public enum ConnectionState {
    NEW,
    READING,
    PROCESSING,
    WRITING,
    KEEP_ALIVE,
    UPGRADED,
    CLOSING,
    CLOSED
}
