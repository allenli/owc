package com.openweb.owc.http;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * 请求体数据源（连接器层到应用层的统一读取视图）。
 */
public interface RequestBodySource extends Closeable {

    /** 读取至 dst，返回读到的字节数；-1 表示结束。 */
    int read(ByteBuffer dst) throws IOException;

    boolean isFinished();

    long bytesRead();

    /**
     * R4（2026-12-27）：当前可立即读取（不阻塞）的字节数；无数据/已尽 → 0。
     * 供 Servlet 非阻塞 IO（{@code ReadListener}/{@code isReady()}）就绪判定；默认 0（未知）。
     */
    default int availableBytes() {
        return 0;
    }

    /**
     * R4：阻塞等待直到有数据可读、到达 EOF 或超时；返回 true 表示可读/EOF，false 表示超时。
     * 连接失败/请求体中止 → 抛 {@link IOException}（供 {@code ReadListener.onError}）。
     */
    default boolean awaitReadable(long timeoutMs) throws IOException {
        return availableBytes() > 0 || isFinished();
    }

    @Override
    default void close() throws IOException {
    }
}
