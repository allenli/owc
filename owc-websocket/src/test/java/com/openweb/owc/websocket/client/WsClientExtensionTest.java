package com.openweb.owc.websocket.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Extension;
import jakarta.websocket.Session;

import org.junit.jupiter.api.Test;

import com.openweb.owc.websocket.WsUpgradeProtocol;

/**
 * Client-side Sec-WebSocket-Extensions negotiation: the configured extensions are offered in order
 * (with parameters) in the opening handshake (WSC-3.1.3-1 / WSC-3.2.2-1), and the server-selected
 * extensions from the 101 response are exposed by {@link Session#getNegotiatedExtensions()}.
 */
class WsClientExtensionTest {

    private static final class Param implements Extension.Parameter {
        private final String name;
        private final String value;

        Param(String name, String value) {
            this.name = name;
            this.value = value;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public String getValue() {
            return value;
        }
    }

    private static final class Ext implements Extension {
        private final String name;
        private final List<Parameter> parameters;

        Ext(String name, Parameter... parameters) {
            this.name = name;
            this.parameters = List.of(parameters);
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public List<Parameter> getParameters() {
            return parameters;
        }
    }

    @Test
    void offersRequestedExtensionsAndExposesNegotiatedExtensions() throws Exception {
        AtomicReference<String> requestHeaders = new AtomicReference<>("");
        CountDownLatch responseSent = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread fakeServer = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                    StringBuilder headers = new StringBuilder();
                    String line;
                    String key = null;
                    while ((line = reader.readLine()) != null && !line.isEmpty()) {
                        headers.append(line).append("\r\n");
                        if (line.regionMatches(true, 0, "Sec-WebSocket-Key:", 0, 18)) {
                            key = line.substring(18).trim();
                        }
                    }
                    requestHeaders.set(headers.toString());
                    String accept = WsUpgradeProtocol.acceptKey(key);
                    String response = "HTTP/1.1 101 Switching Protocols\r\n"
                            + "Upgrade: websocket\r\n"
                            + "Connection: Upgrade\r\n"
                            + "Sec-WebSocket-Accept: " + accept + "\r\n"
                            + "Sec-WebSocket-Extensions: ext1; a=b, ext2\r\n"
                            + "\r\n";
                    OutputStream out = socket.getOutputStream();
                    out.write(response.getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    responseSent.countDown();
                    Thread.sleep(300);
                } catch (Exception ignored) {
                    // test server best effort
                }
            }, "fake-ws-extension-server");
            fakeServer.setDaemon(true);
            fakeServer.start();

            ClientEndpointConfig config = ClientEndpointConfig.Builder.create()
                    .extensions(List.of(new Ext("ext1", new Param("a", "b")), new Ext("ext2")))
                    .build();
            List<Extension> negotiated = new ArrayList<>();
            CountDownLatch opened = new CountDownLatch(1);
            Endpoint endpoint = new Endpoint() {
                @Override
                public void onOpen(Session session, EndpointConfig endpointConfig) {
                    negotiated.addAll(session.getNegotiatedExtensions());
                    opened.countDown();
                }
            };
            WsClientContainer container = new WsClientContainer();
            Session session = container.connectToServer(endpoint, config,
                    new URI("ws://127.0.0.1:" + server.getLocalPort() + "/ext"));
            assertThat(opened.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(responseSent.await(5, TimeUnit.SECONDS)).isTrue();
            fakeServer.join(5000);
            try {
                session.close();
            } catch (Exception ignored) {
                // peer already gone; only the negotiation assertions matter here
            }

            String request = requestHeaders.get();
            assertThat(request).contains("Sec-WebSocket-Extensions: ext1; a=b, ext2\r\n");
            assertThat(negotiated).extracting(Extension::getName).containsExactly("ext1", "ext2");
            assertThat(negotiated.get(0).getParameters()).hasSize(1);
            assertThat(negotiated.get(0).getParameters().get(0).getName()).isEqualTo("a");
            assertThat(negotiated.get(0).getParameters().get(0).getValue()).isEqualTo("b");
        }
    }

    // ------------------------------------------------------------------
    // R7 SR-2：扩展协商健壮性（RFC 6455 §4.1 / §9.1）
    // ------------------------------------------------------------------

    /** 伪服务端：读完请求后回 101 + extraHeaders，记录请求头，短暂停留后关闭连接。 */
    private static String fakeHandshake(ClientEndpointConfig config, String extraHeaders,
                                        AtomicReference<Throwable> failure) throws Exception {
        AtomicReference<String> requestText = new AtomicReference<>("");
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread fakeServer = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                    StringBuilder headers = new StringBuilder();
                    String line;
                    String key = null;
                    while ((line = reader.readLine()) != null && !line.isEmpty()) {
                        headers.append(line).append("\r\n");
                        if (line.regionMatches(true, 0, "Sec-WebSocket-Key:", 0, 18)) {
                            key = line.substring(18).trim();
                        }
                    }
                    requestText.set(headers.toString());
                    String response = "HTTP/1.1 101 Switching Protocols\r\n"
                            + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                            + "Sec-WebSocket-Accept: " + WsUpgradeProtocol.acceptKey(key) + "\r\n"
                            + extraHeaders + "\r\n";
                    OutputStream out = socket.getOutputStream();
                    out.write(response.getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    Thread.sleep(300);
                } catch (Exception ignored) {
                    // best effort fake server
                }
            }, "fake-ws-extension-server");
            fakeServer.setDaemon(true);
            fakeServer.start();
            Endpoint endpoint = new Endpoint() {
                @Override
                public void onOpen(Session session, EndpointConfig endpointConfig) {
                }
            };
            try {
                Session session = new WsClientContainer().connectToServer(endpoint, config,
                        new URI("ws://127.0.0.1:" + server.getLocalPort() + "/ext"));
                session.close();
            } catch (Throwable t) {
                failure.set(t);
            }
            fakeServer.join(5000);
        }
        return requestText.get();
    }

    @Test
    void rejectsExtensionTheClientDidNotOffer() throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        ClientEndpointConfig config = ClientEndpointConfig.Builder.create().build();
        fakeHandshake(config, "Sec-WebSocket-Extensions: permessage-deflate\r\n", failure);
        assertThat(failure.get()).isInstanceOf(DeploymentException.class)
                .hasMessageContaining("not offered");
    }

    @Test
    void doesNotOfferPerMessageDeflateWhichTheClientCannotDecode() throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        ClientEndpointConfig config = ClientEndpointConfig.Builder.create()
                .extensions(List.of(new Ext("permessage-deflate")))
                .build();
        String request = fakeHandshake(config, "", failure);
        assertThat(failure.get()).isNull();
        assertThat(request).doesNotContainIgnoringCase("Sec-WebSocket-Extensions:");
    }
}
