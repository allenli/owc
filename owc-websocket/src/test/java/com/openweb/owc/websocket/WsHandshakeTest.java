package com.openweb.owc.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import java.util.List;
import java.util.Map;

import jakarta.websocket.DeploymentException;
import jakarta.websocket.server.ServerEndpoint;

import org.junit.jupiter.api.Test;

class WsHandshakeTest {

    @Test
    void acceptKeyMatchesRfc6455Example() {
        // RFC 6455 §1.3 示例向量
        assertThat(WsUpgradeProtocol.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="))
                .isEqualTo("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=");
    }

    @Test
    void validatesClientKey() {
        String valid = Base64.getEncoder().encodeToString("0123456789abcdef".getBytes());
        assertThat(WsUpgradeProtocol.validKey(valid)).isTrue();
        assertThat(WsUpgradeProtocol.validKey("c2hvcnQ=")).isFalse(); // 解码后 5 字节
        assertThat(WsUpgradeProtocol.validKey("not base64!!")).isFalse();
        assertThat(WsUpgradeProtocol.validKey(null)).isFalse();
        assertThat(WsUpgradeProtocol.validKey("")).isFalse();
    }

    @Test
    void subprotocolNegotiationPicksClientPreferredSupported() {
        assertThat(WsUpgradeProtocol.negotiate(List.of("chat", "v2"), "v2, chat")).isEqualTo("v2");
        assertThat(WsUpgradeProtocol.negotiate(List.of("chat", "v2"), "chat, v2")).isEqualTo("chat");
        assertThat(WsUpgradeProtocol.negotiate(List.of("chat"), "unknown")).isNull();
        assertThat(WsUpgradeProtocol.negotiate(List.of(), "chat")).isNull();
        assertThat(WsUpgradeProtocol.negotiate(List.of("chat"), null)).isNull();
    }

    @Test
    void acceptsOnlyWebsocketUpgradeHeaders() {
        WsServerContainer container = new WsServerContainer();
        WsUpgradeProtocol protocol = new WsUpgradeProtocol(container);
        assertThat(protocol.name()).isEqualTo("websocket");
        assertThat(protocol.accepts(headers("websocket", "keep-alive, Upgrade"))).isTrue();
        assertThat(protocol.accepts(headers("h2c", "Upgrade"))).isFalse();
        assertThat(protocol.accepts(headers(null, "Upgrade"))).isFalse();
        assertThat(protocol.accepts(headers("websocket", "keep-alive"))).isFalse();
    }

    private static com.openweb.owc.http.Headers headers(String upgrade, String connection) {
        com.openweb.owc.http.HttpRequestMessage message = new com.openweb.owc.http.HttpRequestMessage();
        if (upgrade != null) {
            message.headers().set("Upgrade", upgrade);
        }
        if (connection != null) {
            message.headers().set("Connection", connection);
        }
        return message.headers();
    }

    @Test
    void handshakeRequestParameterMapIsUnmodifiable() {
        Map<String, List<String>> headers = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        WsHandshake.Request request = new WsHandshake.Request(headers, "a=1&b=2",
                java.net.URI.create("ws://localhost/p?a=1&b=2"), Map.of("p", "v"));
        Map<String, List<String>> params = request.getParameterMap();
        assertThat(params).containsEntry("a", List.of("1")).containsEntry("b", List.of("2"))
                .containsEntry("p", List.of("v"));
        assertThatThrownBy(() -> params.put("injected", List.of("x")))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> params.get("a").add("2"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(request.getParameterMap()).doesNotContainKey("injected");
    }

    @Test
    void pathTemplateMatchingExtractsParameters() {
        WsEndpoint endpoint = new WsEndpoint("/chat/{room}/user/{user}", String.class, List.of());
        Map<String, String> params = endpoint.match("/chat/alpha/user/bob");
        assertThat(params).containsEntry("room", "alpha").containsEntry("user", "bob");
        assertThat(endpoint.match("/chat/alpha")).isNull();
        assertThat(endpoint.match("/chat/alpha/user/bob/extra")).isNull();
        assertThat(endpoint.match("/other/alpha/user/bob")).isNull();

        WsEndpoint exact = new WsEndpoint("/echo", String.class, List.of());
        assertThat(exact.match("/echo")).isEmpty();
        assertThat(exact.match("/echo/x")).isNull();
    }

    @ServerEndpoint("/hello-ws")
    public static class AnnotatedEndpoint {
    }

    public static class NotAnnotated {
    }

    @Test
    void serverContainerRegistersAnnotatedEndpointsAndRejectsInvalid() throws Exception {
        WsServerContainer container = new WsServerContainer();
        container.addEndpoint(AnnotatedEndpoint.class);
        assertThat(container.registeredPaths()).contains("/hello-ws");
        assertThat(container.match("/hello-ws")).isNotNull();
        assertThat(container.match("/hello-ws").pathParams()).isEmpty();
        assertThat(container.match("/missing")).isNull();

        assertThatThrownBy(() -> container.addEndpoint(AnnotatedEndpoint.class))
                .isInstanceOf(DeploymentException.class);
        assertThatThrownBy(() -> container.addEndpoint(NotAnnotated.class))
                .isInstanceOf(DeploymentException.class);
    }
}
