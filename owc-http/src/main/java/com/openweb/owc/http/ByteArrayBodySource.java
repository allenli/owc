package com.openweb.owc.http;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * 基于已缓冲字节数组的 {@link RequestBodySource}（Phase 3 有界整体缓冲模型）。
 */
public final class ByteArrayBodySource implements RequestBodySource {

    private final byte[] data;
    private int position;

    public ByteArrayBodySource(byte[] data) {
        this.data = data == null ? new byte[0] : data;
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
        if (position >= data.length) {
            return -1;
        }
        int n = Math.min(dst.remaining(), data.length - position);
        dst.put(data, position, n);
        position += n;
        return n;
    }

    @Override
    public boolean isFinished() {
        return position >= data.length;
    }

    @Override
    public long bytesRead() {
        return position;
    }

    public byte[] bytes() {
        return data;
    }
}
