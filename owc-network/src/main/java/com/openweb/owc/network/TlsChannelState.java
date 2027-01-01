package com.openweb.owc.network;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;

/**
 * 单连接 TLS 状态机（SSLEngine over 非阻塞 SocketChannel）。
 *
 * <p>线程模型：仅由 Poller 线程（经 {@link NioChannel#read}/{@link NioChannel#write}）调用，
 * 无并发。握手在首次读时惰性完成（NEED_WRAP 的握手报文很小，采用有界自旋写出；
 * 应用数据写不完时保留加密缓冲，由连接器以 OP_WRITE 继续 flush）。</p>
 */
final class TlsChannelState {

    private static final ByteBuffer EMPTY = ByteBuffer.allocate(0);

    private final SocketChannel socket;
    private final SSLEngine engine;
    /** 加密入站缓冲：写模式（position..limit = 可写空间；position>0 表示有未解包数据）。 */
    private final ByteBuffer netIn;
    /** 加密出站缓冲：读模式（position..limit = 待写密文）。 */
    private final ByteBuffer netOut;
    private final ByteBuffer handshakeScratch;
    private boolean handshakeComplete;
    private boolean handshakeStarted;
    private boolean closeReceived;
    private boolean eof;

    TlsChannelState(SocketChannel socket, SSLEngine engine) {
        this.socket = socket;
        this.engine = engine;
        int packet = Math.max(engine.getSession().getPacketBufferSize(), 16 * 1024 + 64);
        int app = Math.max(engine.getSession().getApplicationBufferSize(), 16 * 1024);
        this.netIn = ByteBuffer.allocate(packet + 64);
        this.netOut = ByteBuffer.allocate(packet + 64);
        this.handshakeScratch = ByteBuffer.allocate(Math.max(app, 512));
    }

    boolean handshakeComplete() {
        return handshakeComplete;
    }

    /** 对端客户端证书（mTLS 2026-12-25；未提供/未验证/握手未完成 → 空数组）。 */
    java.security.cert.X509Certificate[] peerCertificates() {
        try {
            java.security.cert.Certificate[] certs = engine.getSession().getPeerCertificates();
            if (certs == null || certs.length == 0) {
                return new java.security.cert.X509Certificate[0];
            }
            java.util.List<java.security.cert.X509Certificate> out = new java.util.ArrayList<>();
            for (java.security.cert.Certificate c : certs) {
                if (c instanceof java.security.cert.X509Certificate x) {
                    out.add(x);
                }
            }
            return out.toArray(new java.security.cert.X509Certificate[0]);
        } catch (javax.net.ssl.SSLPeerUnverifiedException e) {
            return new java.security.cert.X509Certificate[0]; // 客户端未提供证书
        } catch (RuntimeException e) {
            return new java.security.cert.X509Certificate[0];
        }
    }

    /** ALPN 协商结果（"h2" / "http/1.1" / ""；握手完成前为空串）。 */
    String applicationProtocol() {
        try {
            String p = engine.getApplicationProtocol();
            return p == null ? "" : p;
        } catch (RuntimeException e) {
            return "";
        }
    }

    /**
     * 协商的 TLS cipher suite（Servlet 6.0 §6.5 {@code jakarta.servlet.request.cipher_suite} 请求属性来源；
     * 握手前/非 TLS → null）。
     */
    String cipherSuite() {
        try {
            String cs = engine.getSession().getCipherSuite();
            if (cs == null || cs.isBlank() || "SSL_NULL_WITH_NULL_NULL".equals(cs)
                    || "TLS_NULL_WITH_NULL_NULL".equals(cs)) {
                return null;
            }
            return cs;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 对称密钥长度（bits；Servlet 6.0 §6.5 {@code jakarta.servlet.request.key_size} 请求属性来源）。
     * 从协商 cipher suite 名推导（JSSE 的 {@code SSLSession} 不直接暴露 key size）：AES/CHACHA20 看
     * 256/192/128；3DES=168；DES=56；RC4=128/40；无法识别 → null（不伪造）。
     */
    Integer keySize() {
        String cs = cipherSuite();
        if (cs == null) {
            return null;
        }
        String upper = cs.toUpperCase(java.util.Locale.ROOT);
        if (upper.contains("CHACHA20")) {
            return 256;
        }
        if (upper.contains("3DES") || upper.contains("DES_EDE")) {
            return 168;
        }
        if (upper.contains("_DES_") || upper.startsWith("TLS_DES") || upper.contains("_DES40")) {
            return 56;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(256|192|128|112|56|40)").matcher(upper);
        if (m.find()) {
            return Integer.valueOf(m.group(1));
        }
        return null;
    }

    boolean hasPendingWrites() {
        return netOut.hasRemaining();
    }

    /** 尝试冲刷尚未写出的密文；返回是否已清空。 */
    boolean flushPendingWrites() throws IOException {
        if (netOut.hasRemaining()) {
            socket.write(netOut);
        }
        return !netOut.hasRemaining();
    }

    // ------------------------------------------------------------------
    // 读：握手（惰性）→ 解包应用数据
    // ------------------------------------------------------------------

    int read(ByteBuffer dst) throws IOException {
        if (!handshakeComplete) {
            ensureHandshakeStarted();
            if (!doHandshake()) {
                return 0;
            }
        }
        int total = unwrapApp(dst);
        if (total == 0 && (closeReceived || eof)) {
            return -1;
        }
        return total;
    }

    /** 新建的服务端 SSLEngine 初始为 NOT_HANDSHAKING；需显式 beginHandshake() 才会进入握手状态机。 */
    private void ensureHandshakeStarted() throws IOException {
        if (!handshakeStarted) {
            engine.beginHandshake();
            handshakeStarted = true;
        }
    }

    private boolean doHandshake() throws IOException {
        if (handshakeComplete) {
            return true;
        }
        while (!handshakeComplete) {
            SSLEngineResult.HandshakeStatus status = engine.getHandshakeStatus();
            switch (status) {
                case NEED_WRAP -> {
                    netOut.clear();
                    SSLEngineResult result = engine.wrap(EMPTY, netOut);
                    netOut.flip();
                    writeFully(netOut);
                    if (result.getStatus() == SSLEngineResult.Status.CLOSED) {
                        throw new SSLException("TLS handshake closed");
                    }
                    if (result.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                        runTasks();
                    }
                }
                case NEED_UNWRAP -> {
                    if (netIn.position() == 0) {
                        int n = socket.read(netIn);
                        if (n < 0) {
                            throw new SSLException("TLS handshake: EOF from peer");
                        }
                        if (n == 0) {
                            return false; // 等待更多握手数据（Poller 下次可读时再进来）
                        }
                    }
                    netIn.flip();
                    handshakeScratch.clear();
                    SSLEngineResult result = engine.unwrap(netIn, handshakeScratch);
                    netIn.compact();
                    if (result.getStatus() == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                        int n = socket.read(netIn);
                        if (n < 0) {
                            throw new SSLException("TLS handshake: EOF from peer");
                        }
                        if (n == 0) {
                            return false;
                        }
                        break;
                    }
                    if (result.getStatus() == SSLEngineResult.Status.CLOSED) {
                        throw new SSLException("TLS handshake closed by peer");
                    }
                    if (result.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                        runTasks();
                    }
                }
                case NEED_TASK -> runTasks();
                case FINISHED, NOT_HANDSHAKING -> handshakeComplete = true;
                default -> {
                    // 未知状态：退出本轮，等待下次事件
                    return handshakeComplete;
                }
            }
        }
        return true;
    }

    private int unwrapApp(ByteBuffer dst) throws IOException {
        int total = 0;
        while (true) {
            if (netIn.position() > 0) {
                netIn.flip();
                SSLEngineResult result = engine.unwrap(netIn, dst);
                netIn.compact();
                total += result.bytesProduced();
                if (result.getStatus() == SSLEngineResult.Status.CLOSED) {
                    closeReceived = true;
                    break;
                }
                if (result.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                    break; // dst 已满
                }
                if (result.getStatus() == SSLEngineResult.Status.OK) {
                    if (result.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                        runTasks();
                    }
                    if (!dst.hasRemaining()) {
                        break;
                    }
                    if (result.bytesConsumed() == 0 && result.bytesProduced() == 0) {
                        break;
                    }
                    continue;
                }
                // BUFFER_UNDERFLOW：继续从 socket 读取
            }
            int n = socket.read(netIn);
            if (n < 0) {
                eof = true;
                break;
            }
            if (n == 0) {
                break;
            }
        }
        return total;
    }

    // ------------------------------------------------------------------
    // 写：wrap → 冲刷（写不完保留 netOut，由 OP_WRITE 继续）
    // ------------------------------------------------------------------

    int write(ByteBuffer src) throws IOException {
        if (!handshakeComplete) {
            ensureHandshakeStarted();
            if (!doHandshake()) {
                throw new IOException("TLS handshake not complete");
            }
        }
        if (netOut.hasRemaining()) {
            socket.write(netOut);
            if (netOut.hasRemaining()) {
                return 0; // 先冲刷已有密文（OP_WRITE 后再来）
            }
        }
        int consumed = 0;
        while (src.hasRemaining()) {
            netOut.clear();
            SSLEngineResult result = engine.wrap(src, netOut);
            consumed += result.bytesConsumed();
            if (result.getStatus() == SSLEngineResult.Status.CLOSED) {
                throw new SSLException("TLS connection closed");
            }
            if (result.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                runTasks();
            }
            netOut.flip();
            socket.write(netOut);
            if (netOut.hasRemaining()) {
                return consumed; // 剩余密文等待 OP_WRITE
            }
        }
        return consumed;
    }

    // ------------------------------------------------------------------

    private void runTasks() {
        Runnable task;
        while ((task = engine.getDelegatedTask()) != null) {
            task.run();
        }
    }

    /**
     * 握手期小报文：有界自旋直到写出（正常情况下 socket 发送缓冲可容纳，一次写完）。
     */
    private void writeFully(ByteBuffer buffer) throws IOException {
        int stalls = 0;
        while (buffer.hasRemaining()) {
            int n = socket.write(buffer);
            if (n > 0) {
                stalls = 0;
                continue;
            }
            if (++stalls > 2000) {
                throw new IOException("TLS handshake write stalled");
            }
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("TLS handshake write interrupted", e);
            }
        }
    }
}
