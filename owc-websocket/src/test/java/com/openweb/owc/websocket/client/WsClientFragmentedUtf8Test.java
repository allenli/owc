package com.openweb.owc.websocket.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.CloseReason;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.Session;

import org.junit.jupiter.api.Test;

import com.openweb.owc.websocket.WsUpgradeProtocol;

/**
 * R7 SR-2: the client must validate fragmented text incrementally, must not split/replace a UTF-8
 * code point that spans fragments, and must fail with 1007 before delivering invalid text.
 */
class WsClientFragmentedUtf8Test {

    private static byte[] frame(boolean fin, int opcode, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write((fin ? 0x80 : 0) | opcode);
        out.write(payload.length); // all test payloads < 126
        out.write(payload, 0, payload.length);
        return out.toByteArray();
    }

    @Test
    void fragmentedUtf8IsReassembledAcrossFramesAndInvalidDataClosesWith1007() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        CountDownLatch closed = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger closeCode = new java.util.concurrent.atomic.AtomicInteger();

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread fakeServer = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                    String line;
                    String key = null;
                    while ((line = reader.readLine()) != null && !line.isEmpty()) {
                        if (line.regionMatches(true, 0, "Sec-WebSocket-Key:", 0, 18)) {
                            key = line.substring(18).trim();
                        }
                    }
                    OutputStream out = socket.getOutputStream();
                    out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                            + "Sec-WebSocket-Accept: " + WsUpgradeProtocol.acceptKey(key) + "\r\n\r\n")
                            .getBytes(StandardCharsets.ISO_8859_1));
                    byte[] zhong = "中".getBytes(StandardCharsets.UTF_8);
                    out.write(frame(false, 1, new byte[] {'a', zhong[0]}));
                    out.write(frame(false, 0, new byte[] {zhong[1], zhong[2]}));
                    out.write(frame(true, 0, new byte[] {'b'}));
                    out.flush();
                    Thread.sleep(200);
                    // invalid UTF-8: must not be delivered to the partial handler at all
                    out.write(frame(true, 1, new byte[] {'x', (byte) 0xFF}));
                    out.flush();
                    Thread.sleep(300);
                } catch (Exception ignored) {
                    // best effort fake server
                }
            }, "fake-fragmented-utf8-server");
            fakeServer.setDaemon(true);
            fakeServer.start();

            Endpoint endpoint = new Endpoint() {
                @Override
                public void onOpen(Session session, EndpointConfig config) {
                    session.addMessageHandler(String.class,
                            (MessageHandler.Partial<String>) (partial, last) ->
                                    events.add("P:" + partial + ":" + last));
                    session.addMessageHandler(String.class,
                            (MessageHandler.Whole<String>) whole -> events.add("W:" + whole));
                }

                @Override
                public void onClose(Session session, CloseReason reason) {
                    closeCode.set(reason.getCloseCode().getCode());
                    closed.countDown();
                }
            };
            new WsClientContainer().connectToServer(endpoint, ClientEndpointConfig.Builder.create().build(),
                    new URI("ws://127.0.0.1:" + server.getLocalPort() + "/frag"));
            assertThat(closed.await(5, TimeUnit.SECONDS)).isTrue();
            fakeServer.join(5000);
        }

        assertThat(events).containsExactly("P:a:false", "P:中:false", "P:b:true", "W:a中b");
        assertThat(events).noneMatch(event -> event.contains("\uFFFD"));
        assertThat(closeCode.get()).isEqualTo(1007);
    }
}
