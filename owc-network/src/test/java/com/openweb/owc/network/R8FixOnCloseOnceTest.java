package com.openweb.owc.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

/**
 * R8 F-07 回归：{@code NioTransport.stopInternal} 的直关路径与 Poller 已入队的 {@code doClose} 竞态下，
 * {@link TransportListener#onClose} 每个 channel 仍至多触发一次（原 R6 探针 {@code ONCLOSE count=2}）。
 */
class R8FixOnCloseOnceTest {

    @Test
    void onCloseFiresAtMostOnceWhenStopRacesWithPendingClose() throws Exception {
        AtomicInteger closed = new AtomicInteger();
        AtomicInteger readableEntered = new AtomicInteger();
        NioTransport transport = new NioTransport(TransportConfig.builder()
                .bindHost("127.0.0.1").port(0).pollerThreads(1).build());
        transport.setListener(new TransportListener() {
            @Override public void onAccept(Channel channel) { }

            @Override public void onReadable(Channel channel) {
                readableEntered.incrementAndGet();
                try {
                    ByteBuffer b = ByteBuffer.allocate(16);
                    channel.read(b);
                } catch (Exception ignored) {
                    // ignore
                }
                channel.close(); // 在 Poller 线程内 markClosing + 入队 doClose（Poller 线程内不 wakeup）
                try {
                    Thread.sleep(1200); // 不让 doClose 立即被 drain：把 stop 快照直关插进队列前
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override public void onWritable(Channel channel) { }

            @Override public void onClose(Channel channel, Throwable cause) {
                int n = closed.incrementAndGet();
                if (n == 1) {
                    try {
                        // 拉长 onClose #1 的窗口，让 Poller 在 stopInternal 期间/之后继续 drain queued doClose
                        Thread.sleep(1200);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        });
        transport.start();
        SocketChannel c = null;
        try {
            c = SocketChannel.open(new InetSocketAddress("127.0.0.1", transport.localPort()));
            c.write(ByteBuffer.wrap("x".getBytes()));
            long deadline = System.currentTimeMillis() + 3000;
            while (readableEntered.get() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            assertTrue(readableEntered.get() > 0, "onReadable should run");
            Thread.sleep(50); // 确保 onReadable 里 channel.close() 已执行（doClose 已入队、尚未 drain）
            transport.stop(); // 快照直关 → onChannelClosed；Poller 之后还会 drain 已入队的 doClose
            Thread.sleep(1000); // 给（修复前的）第二次通知留出时间
            System.out.println("R8 F-07 ONCLOSE count=" + closed.get()
                    + " activeConnections=" + transport.activeConnections());
            assertEquals(1, closed.get(), "TransportListener.onClose contract says at most once per channel");
            assertEquals(0, transport.activeConnections(), "connection slot must be released exactly once");
        } finally {
            if (c != null) {
                c.close();
            }
            transport.stop(); // 再次 stop 幂等（不应再触发 onClose / 计数变化）
            transport.destroy();
            assertEquals(1, closed.get(), "repeated stop must not notify onClose again");
            assertEquals(0, transport.activeConnections(), "repeated stop must not double-release");
        }
    }

    @Test
    void onCloseFiresOnceAndCounterReleasedOnPollerInitiatedClose() throws Exception {
        AtomicInteger closed = new AtomicInteger();
        AtomicInteger readableEntered = new AtomicInteger();
        NioTransport transport = new NioTransport(TransportConfig.builder()
                .bindHost("127.0.0.1").port(0).pollerThreads(1).build());
        transport.setListener(new TransportListener() {
            @Override public void onAccept(Channel channel) { }

            @Override public void onReadable(Channel channel) {
                readableEntered.incrementAndGet();
                try {
                    ByteBuffer b = ByteBuffer.allocate(16);
                    channel.read(b);
                } catch (Exception ignored) {
                    // ignore
                }
                channel.close();
            }

            @Override public void onWritable(Channel channel) { }

            @Override public void onClose(Channel channel, Throwable cause) {
                closed.incrementAndGet();
            }
        });
        transport.start();
        SocketChannel c = null;
        try {
            c = SocketChannel.open(new InetSocketAddress("127.0.0.1", transport.localPort()));
            c.write(ByteBuffer.wrap("x".getBytes()));
            long deadline = System.currentTimeMillis() + 3000;
            while (closed.get() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            assertTrue(readableEntered.get() > 0, "onReadable should run");
            assertEquals(1, closed.get(), "poller-initiated close must notify onClose exactly once");
            long releaseDeadline = System.currentTimeMillis() + 1500;
            while (transport.activeConnections() != 0 && System.currentTimeMillis() < releaseDeadline) {
                Thread.sleep(5);
            }
            assertEquals(0, transport.activeConnections(), "connection slot must be released");
            Thread.sleep(300);
            assertEquals(1, closed.get(), "no duplicate onClose after normal poller close");
        } finally {
            if (c != null) {
                c.close();
            }
            transport.stop();
            transport.destroy();
        }
    }
}
