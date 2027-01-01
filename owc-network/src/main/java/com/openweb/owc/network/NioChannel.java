package com.openweb.owc.network;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLEngine;

/**
 * {@link Channel} 的 NIO 实现。
 */
public final class NioChannel implements Channel {

    private final long id;
    private final SocketChannel socket;
    private volatile Poller poller;
    private volatile SelectionKey selectionKey;
    private volatile Object attachment;
    private volatile long lastIoTime = System.currentTimeMillis();
    private final AtomicBoolean closing = new AtomicBoolean(false);
    private final TlsChannelState tls;

    NioChannel(long id, SocketChannel socket) {
        this(id, socket, null);
    }

    /** @param tlsEngine 非 null 时该通道启用 TLS（SSLEngine，服务端模式由调用方配置） */
    NioChannel(long id, SocketChannel socket, SSLEngine tlsEngine) {
        this.id = id;
        this.socket = socket;
        this.tls = tlsEngine == null ? null : new TlsChannelState(socket, tlsEngine);
    }

    /** 是否 TLS 通道。 */
    public boolean isTls() {
        return tls != null;
    }

    /** 对端客户端证书（mTLS 2026-12-25；非 TLS 或客户端未提供 → 空数组）。 */
    public java.security.cert.X509Certificate[] peerCertificates() {
        return tls == null ? new java.security.cert.X509Certificate[0] : tls.peerCertificates();
    }

    /** 协商的 TLS cipher suite（{@code jakarta.servlet.request.cipher_suite}）；非 TLS/未握手 → null。 */
    public String cipherSuite() {
        return tls == null ? null : tls.cipherSuite();
    }

    /** 协商的对称密钥长度 bits（{@code jakarta.servlet.request.key_size}）；非 TLS/未握手 → null。 */
    public Integer keySize() {
        return tls == null ? null : tls.keySize();
    }

    /** TLS ALPN 协商结果（"h2" / "http/1.1" / ""）；非 TLS 或握手前返回 ""。 */
    public String applicationProtocol() {
        return tls == null ? "" : tls.applicationProtocol();
    }

    @Override
    public long id() {
        return id;
    }

    @Override
    public SocketChannel socket() {
        return socket;
    }

    @Override
    public boolean isOpen() {
        return !closing.get() && socket.isOpen();
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
        return tls == null ? socket.read(dst) : tls.read(dst);
    }

    @Override
    public int write(ByteBuffer src) throws IOException {
        return tls == null ? socket.write(src) : tls.write(src);
    }

    @Override
    public boolean hasPendingWrites() {
        return tls != null && tls.hasPendingWrites();
    }

    @Override
    public boolean flushPendingWrites() throws IOException {
        return tls == null || tls.flushPendingWrites();
    }

    @Override
    public void close() {
        Poller p = poller;
        if (p != null) {
            p.close(this, null);
        } else {
            closeSocketOnly();
        }
    }

    /** 仅关闭底层 Socket（不触发回调，由 Poller/Transport 统一清理时调用）。 */
    void closeSocketOnly() {
        closing.set(true);
        try {
            socket.close();
        } catch (IOException ignored) {
            // socket 已处于关闭状态
        }
    }

    /**
     * 标记关闭中（幂等）；返回 true 表示本次调用是第一个。
     */
    boolean markClosing() {
        return closing.compareAndSet(false, true);
    }

    boolean isClosing() {
        return closing.get();
    }

    @Override
    public long lastIoTime() {
        return lastIoTime;
    }

    @Override
    public void touch() {
        lastIoTime = System.currentTimeMillis();
    }

    @Override
    public Object attachment() {
        return attachment;
    }

    @Override
    public void attachment(Object attachment) {
        this.attachment = attachment;
    }

    @Override
    public Poller poller() {
        return poller;
    }

    void poller(Poller poller) {
        this.poller = poller;
    }

    SelectionKey selectionKey() {
        return selectionKey;
    }

    void selectionKey(SelectionKey key) {
        this.selectionKey = key;
    }

    @Override
    public String toString() {
        return "NioChannel[id=" + id + ", open=" + isOpen() + ']';
    }
}
