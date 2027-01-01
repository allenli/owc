package com.openweb.owc.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import jakarta.websocket.CloseReason;
import jakarta.websocket.Decoder;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Encoder;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Extension;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerEndpoint;
import jakarta.websocket.server.ServerEndpointConfig;

import org.junit.jupiter.api.Test;

/**
 * Server-side semantics regressions: extension negotiation + ServerEndpointConfig.getExtensions.
 */
class WsServerSemanticsTest {

    /** 无 @ServerEndpoint 注解的程序化端点（须为合法 Endpoint 子类或带 @On* 方法）。 */
    public static class EndpointWithoutAnnotation extends Endpoint {
        @Override
        public void onOpen(Session session, EndpointConfig config) {
        }

        @Override
        public void onClose(Session session, CloseReason closeReason) {
        }
    }

    /** 程序化注册的「注解方法 POJO」端点（OWC 兼容形态，仍受 WsEndpointValidator 方法规则约束）。 */
    public static class PojoProgrammaticEndpoint {
        @OnMessage
        public String onMessage(String message) {
            return message;
        }
    }

    @ServerEndpoint("/bad-decoder")
    public static class InvalidAnnotatedEndpoint {
        @OnMessage
        public String onMessage(NoDecoderPayload payload) {
            return null;
        }
    }

    static final class NoDecoderPayload {
    }

    @ServerEndpoint("no-slash")
    public static class InvalidAnnotatedPathEndpoint {
        @OnMessage
        public String onMessage(String message) {
            return message;
        }
    }

    @Test
    void parsesAndSerializesSecWebSocketExtensionsHeader() {
        List<Extension> parsed = WsExtension.parseHeader(
                "firstExtName; firstName=firstValue; secondName=secondValue, secondExtName; x=1");
        assertThat(parsed).hasSize(2);
        assertThat(parsed.get(0).getName()).isEqualTo("firstExtName");
        assertThat(parsed.get(0).getParameters()).hasSize(2);
        assertThat(parsed.get(0).getParameters().get(0).getName()).isEqualTo("firstName");
        assertThat(parsed.get(0).getParameters().get(0).getValue()).isEqualTo("firstValue");
        assertThat(WsExtension.serialize(parsed.get(0)))
                .isEqualTo("firstExtName; firstName=firstValue; secondName=secondValue");
        assertThat(WsExtension.serialize(parsed.get(1))).isEqualTo("secondExtName; x=1");
        assertThat(WsExtension.parseHeader(null)).isEmpty();
        assertThat(WsExtension.parseHeader("   ")).isEmpty();
    }

    @Test
    void defaultConfiguratorNegotiatesRequestedSupportedExtensionsInRequestOrder() {
        WsConfigurator configurator = WsConfigurator.defaultInstance();
        Extension first = new WsExtension("firstExtName", List.of(new WsExtension.Param("a", "1")));
        Extension second = new WsExtension("secondExtName", List.of());
        Extension third = new WsExtension("thirdExtName", List.of());
        List<Extension> installed = List.of(first, second, third);

        // 请求顺序 = second, first → 结果按请求顺序
        List<Extension> negotiated = configurator.getNegotiatedExtensions(installed,
                List.of(second, first));
        assertThat(negotiated).containsExactly(second, first);

        // 请求了容器不支持的扩展 → 被过滤
        assertThat(configurator.getNegotiatedExtensions(installed,
                List.of(new WsExtension("unsupported", List.of()), second))).containsExactly(second);

        assertThat(configurator.getNegotiatedExtensions(installed, List.of())).isEmpty();
        assertThat(configurator.getNegotiatedExtensions(List.of(), List.of(first))).isEmpty();
    }

    @Test
    void customConfiguratorReceivesInstalledAndRequestedAndControlsResult() {
        Extension first = new WsExtension("firstExtName", List.of(new WsExtension.Param("a", "1")));
        Extension second = new WsExtension("secondExtName", List.of());
        List<Extension> endpointConfigured = List.of(first, second);
        final List<Extension>[] captured = new List[2];
        ServerEndpointConfig.Configurator custom = new ServerEndpointConfig.Configurator() {
            @Override
            public List<Extension> getNegotiatedExtensions(List<Extension> installed,
                                                           List<Extension> requested) {
                captured[0] = installed;
                captured[1] = requested;
                return List.of(second);
            }
        };
        WsUpgradeProtocol.ExtensionNegotiation result = WsUpgradeProtocol.negotiateExtensions(custom,
                endpointConfigured, "firstExtName; a=1, secondExtName");

        assertThat(captured[0]).containsAll(endpointConfigured);
        assertThat(captured[0].stream().map(Extension::getName)).contains(WsPerMessageDeflate.NAME);
        assertThat(captured[1]).extracting(Extension::getName)
                .containsExactly("firstExtName", "secondExtName");
        assertThat(captured[1].get(0).getParameters().get(0).getValue()).isEqualTo("1");
        assertThat(result.negotiated()).containsExactly(second);
        assertThat(result.deflate()).isNull();
        assertThat(result.headerValue()).isEqualTo("secondExtName");
    }

    @Test
    void permessageDeflateStillNegotiatedThroughConfigurator() {
        ServerEndpointConfig.Configurator custom = new ServerEndpointConfig.Configurator() {
            @Override
            public List<Extension> getNegotiatedExtensions(List<Extension> installed,
                                                           List<Extension> requested) {
                return requested;
            }
        };
        WsUpgradeProtocol.ExtensionNegotiation result = WsUpgradeProtocol.negotiateExtensions(custom,
                List.of(), "permessage-deflate; client_max_window_bits");
        assertThat(result.deflate()).isNotNull();
        assertThat(result.headerValue()).startsWith("permessage-deflate");
        assertThat(result.negotiated()).hasSize(1);
        assertThat(result.negotiated().get(0).getName()).isEqualTo("permessage-deflate");

        // 无扩展请求 → 不协商压缩
        WsUpgradeProtocol.ExtensionNegotiation none = WsUpgradeProtocol.negotiateExtensions(custom,
                List.of(), null);
        assertThat(none.deflate()).isNull();
        assertThat(none.negotiated()).isEmpty();
        assertThat(none.headerValue()).isNull();
    }

    @Test
    void serverEndpointConfigExposesConfiguredExtensions() throws Exception {
        final List<Extension> extensions = List.of(
                new WsExtension("firstExtName", List.of(new WsExtension.Param("a", "1"))),
                new WsExtension("secondExtName", List.of()));
        ServerEndpointConfig config = ServerEndpointConfig.Builder
                .create(EndpointWithoutAnnotation.class, "/ext")
                .extensions(extensions)
                .build();
        WsServerContainer container = new WsServerContainer();
        container.addEndpoint(config);
        WsEndpoint endpoint = container.endpoint("/ext");
        assertThat(endpoint).isNotNull();
        assertThat(endpoint.extensions()).containsExactlyElementsOf(extensions);
        assertThat(endpoint.serverEndpointConfig(java.util.Map.of()).getExtensions())
                .containsExactlyElementsOf(extensions);
        // 注解端点没有扩展声明
        assertThat(new WsEndpoint("/plain", EndpointWithoutAnnotation.class, List.of()).extensions())
                .isEmpty();
    }

    @Test
    void addEndpointValidatesThroughSingleValidator() throws Exception {
        // 注解端点：未声明的 @OnMessage 参数类型（缺 Decoder）→ DeploymentException（此前 register 不校验）。
        WsServerContainer container = new WsServerContainer();
        assertThatThrownBy(() -> container.addEndpoint(InvalidAnnotatedEndpoint.class))
                .isInstanceOf(DeploymentException.class)
                .hasMessageContaining("No Decoder");
        assertThat(container.registeredPaths()).doesNotContain("/bad-decoder");

        // 注解端点：非法路径 → DeploymentException（validatePath 单一来源）。
        assertThatThrownBy(() -> container.addEndpoint(InvalidAnnotatedPathEndpoint.class))
                .isInstanceOf(DeploymentException.class)
                .hasMessageContaining("must start with '/'");

        // 程序化配置：Builder 本身即拒绝非法路径，这里用自定义 ServerEndpointConfig 直达 addEndpoint。
        ServerEndpointConfig badPath = new ServerEndpointConfig() {
            @Override
            public Class<?> getEndpointClass() {
                return EndpointWithoutAnnotation.class;
            }

            @Override
            public String getPath() {
                return "no-slash";
            }

            @Override
            public List<String> getSubprotocols() {
                return List.of();
            }

            @Override
            public List<Extension> getExtensions() {
                return List.of();
            }

            @Override
            public List<Class<? extends Encoder>> getEncoders() {
                return List.of();
            }

            @Override
            public List<Class<? extends Decoder>> getDecoders() {
                return List.of();
            }

            @Override
            public ServerEndpointConfig.Configurator getConfigurator() {
                return null;
            }

            @Override
            public Map<String, Object> getUserProperties() {
                return Map.of();
            }
        };
        assertThatThrownBy(() -> container.addEndpoint(badPath))
                .isInstanceOf(DeploymentException.class)
                .hasMessageContaining("must start with '/'");

        // 程序化配置：@ServerEndpoint 注解类同样走 validateAnnotated（缺 Decoder 被拒）。
        ServerEndpointConfig badDecoder = ServerEndpointConfig.Builder
                .create(InvalidAnnotatedEndpoint.class, "/bad-decoder-prog").build();
        assertThatThrownBy(() -> container.addEndpoint(badDecoder))
                .isInstanceOf(DeploymentException.class)
                .hasMessageContaining("No Decoder");

        // 合法程序化 POJO 端点仍受支持（同一 validateHandlers 规则，不改变既有兼容语义）。
        ServerEndpointConfig pojo = ServerEndpointConfig.Builder
                .create(PojoProgrammaticEndpoint.class, "/pojo-prog").build();
        container.addEndpoint(pojo);
        assertThat(container.registeredPaths()).contains("/pojo-prog");
    }

    // ------------------------------------------------------------------
    // R7 SR-2 回归：每 Context 路由 / WSC-4.8.1 继承覆写
    // ------------------------------------------------------------------

    /** 宿主根容器内嵌端点（OwcServerBuilder.websocket(...) 注册在根容器）。 */
    @ServerEndpoint("/embedded")
    public static class EmbeddedHostEndpoint {
        @OnMessage
        public String echo(String message) {
            return message;
        }
    }

    public static class AnnotatedHandlerBase {
        @OnOpen
        public void onOpen(Session session) {
        }

        @OnMessage
        public String onMessage(String message) {
            return message;
        }
    }

    /** WSC-4.8.1 / TCK inheritance：子类覆写父类同一方法并重新注解 = 单个处理器（合法）。 */
    @ServerEndpoint("/inherit-override")
    public static class OverriddenHandlersEndpoint extends AnnotatedHandlerBase {
        @Override
        @OnOpen
        public void onOpen(Session session) {
            super.onOpen(session);
        }

        @Override
        @OnMessage
        public String onMessage(String message) {
            return super.onMessage(message);
        }
    }

    /** 子类额外新增同名注解方法（不同签名）= 重复处理器（非法）。 */
    @ServerEndpoint("/inherit-duplicate")
    public static class DuplicateInheritedHandlersEndpoint extends AnnotatedHandlerBase {
        @OnOpen
        public void secondOpen(Session session) {
        }
    }

    @Test
    void rootContextWebappDoesNotShadowHostEmbeddedEndpoints() throws Exception {
        WsServerContainer root = new WsServerContainer();
        root.addEndpoint(EmbeddedHostEndpoint.class);
        assertThat(root.match("/embedded")).isNotNull();

        // 部署 ROOT.war（contextPath=""）后：ROOT.war 没有该端点 → 必须回退到宿主根容器内嵌端点。
        root.createContextContainer("");
        assertThat(root.match("/embedded")).isNotNull();

        // 非根 Context 的隔离语义不变：命中前缀但该 webapp 无端点时不回退到根容器端点。
        WsServerContainer isolated = new WsServerContainer();
        isolated.addEndpoint(EmbeddedHostEndpoint.class);
        isolated.createContextContainer("/ws-app");
        assertThat(isolated.match("/embedded")).isNotNull();
        assertThat(isolated.match("/ws-app/embedded")).isNull();
    }

    @Test
    void rejectedHandshakeDecisionNeverBecomesA2xxSuccessResponse() {
        // R7 SR-2（R6 鉴权门加固）：allowed=false + status<300 必须兜底 403；302 重定向保留。
        assertThat(com.openweb.owc.websocket.WsUpgradeProtocol.rejectStatus(
                new com.openweb.owc.connector.WsHandshakeAuthorizer.Decision(false, 200, "OK",
                        Map.of(), new byte[0]))).isEqualTo(403);
        assertThat(com.openweb.owc.websocket.WsUpgradeProtocol.rejectStatus(
                new com.openweb.owc.connector.WsHandshakeAuthorizer.Decision(false, 0, null,
                        Map.of(), new byte[0]))).isEqualTo(403);
        assertThat(com.openweb.owc.websocket.WsUpgradeProtocol.rejectStatus(
                new com.openweb.owc.connector.WsHandshakeAuthorizer.Decision(false, 302, "Found",
                        Map.of("Location", List.of("/login")), new byte[0]))).isEqualTo(302);
        assertThat(com.openweb.owc.websocket.WsUpgradeProtocol.rejectStatus(
                new com.openweb.owc.connector.WsHandshakeAuthorizer.Decision(false, 401, "Unauthorized",
                        Map.of(), new byte[0]))).isEqualTo(401);
    }

    @Test
    void overriddenAnnotatedSuperclassMethodCountsOnceAndNewHandlerStillFails() throws Exception {
        WsServerContainer container = new WsServerContainer();
        container.addEndpoint(OverriddenHandlersEndpoint.class);
        assertThat(container.registeredPaths()).contains("/inherit-override");

        assertThatThrownBy(() -> container.addEndpoint(DuplicateInheritedHandlersEndpoint.class))
                .isInstanceOf(DeploymentException.class)
                .hasMessageContaining("Multiple @OnOpen");
    }
}
