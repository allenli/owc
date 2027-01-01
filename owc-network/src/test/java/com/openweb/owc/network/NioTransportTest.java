package com.openweb.owc.network;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * 传输层端到端测试：真实 Socket 连接 → Selector 读事件 → 回调 → 回写。
 */
class NioTransportTest {

    private static void await(java.util.function.BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
    }

    private static final class EchoListener implements TransportListener {
        final AtomicInteger accepted = new AtomicInteger();
        final AtomicInteger closed = new AtomicInteger();
        final AtomicInteger echoed = new AtomicInteger();
        volatile boolean closeAfterEcho;

        @Override
        public void onAccept(Channel channel) {
            accepted.incrementAndGet();
        }

        @Override
        public void onReadable(Channel channel) {
            ByteBuffer buf = ByteBuffer.allocate(4096);
            try {
                int n = channel.read(buf);
                if (n < 0) {
                    channel.close();
                    return;
                }
                if (n == 0) {
                    return;
                }
                buf.flip();
                while (buf.hasRemaining()) {
                    int w = channel.write(buf);
                    if (w == 0) {
                        break;
                    }
                }
                echoed.incrementAndGet();
                if (closeAfterEcho) {
                    channel.close();
                }
            } catch (IOException e) {
                channel.close();
            }
        }

        @Override
        public void onWritable(Channel channel) {
            // 测试中写缓冲很小，直接在 onReadable 完成
        }

        @Override
        public void onClose(Channel channel, Throwable cause) {
            closed.incrementAndGet();
        }
    }

    @Test
    void echoRoundTripOverRealSocket() throws Exception {
        NioTransport transport = new NioTransport(TransportConfig.builder()
                .bindHost("127.0.0.1").port(0).pollerThreads(1).build());
        EchoListener listener = new EchoListener();
        transport.setListener(listener);

        transport.init();
        assertThat(transport.getState()).isEqualTo(LifecycleState.INITIALIZED);
        transport.start();
        assertThat(transport.getState()).isEqualTo(LifecycleState.STARTED);
        assertThat(transport.localPort()).isPositive();

        try (SocketChannel client = SocketChannel.open(new InetSocketAddress("127.0.0.1", transport.localPort()))) {
            client.write(ByteBuffer.wrap("hello".getBytes(StandardCharsets.UTF_8)));
            ByteBuffer in = ByteBuffer.allocate(64);
            int n = readSome(client, in, 3000);
            assertThat(new String(in.array(), 0, n, StandardCharsets.UTF_8)).isEqualTo("hello");

            // 第二次往返（同一连接）
            client.write(ByteBuffer.wrap("again".getBytes(StandardCharsets.UTF_8)));
            ByteBuffer in2 = ByteBuffer.allocate(64);
            int n2 = readSome(client, in2, 3000);
            assertThat(new String(in2.array(), 0, n2, StandardCharsets.UTF_8)).isEqualTo("again");
        }
        await(() -> listener.closed.get() >= 1, 3000);
        assertThat(listener.accepted.get()).isEqualTo(1);

        transport.stop();
        assertThat(transport.getState()).isEqualTo(LifecycleState.STOPPED);
        transport.destroy();
        assertThat(transport.getState()).isEqualTo(LifecycleState.DESTROYED);
    }

    @Test
    void maxConnectionsRejectsExcessConnections() throws Exception {
        NioTransport transport = new NioTransport(TransportConfig.builder()
                .bindHost("127.0.0.1").port(0).pollerThreads(1).maxConnections(1).build());
        EchoListener listener = new EchoListener();
        transport.setListener(listener);
        transport.start();
        try {
            SocketChannel first = SocketChannel.open(new InetSocketAddress("127.0.0.1", transport.localPort()));
            await(() -> transport.activeConnections() == 1, 3000);
            // 第二条连接应被 accept 层拒绝并立即关闭
            SocketChannel second = SocketChannel.open(new InetSocketAddress("127.0.0.1", transport.localPort()));
            second.configureBlocking(true);
            ByteBuffer buf = ByteBuffer.allocate(8);
            int n = second.read(buf);
            assertThat(n).isEqualTo(-1); // 被服务端关闭
            second.close();
            await(() -> transport.connectionCounter().rejectedCount() >= 1, 3000);
            assertThat(transport.connectionCounter().rejectedCount()).isGreaterThanOrEqualTo(1);
            first.close();
        } finally {
            transport.stop();
            transport.destroy();
        }
    }

    private static int readSome(SocketChannel client, ByteBuffer buf, long timeoutMs) throws Exception {
        client.configureBlocking(true);
        client.socket().setSoTimeout((int) timeoutMs);
        return client.read(buf);
    }
}
