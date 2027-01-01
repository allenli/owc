package com.openweb.owc.websocket;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;

import jakarta.websocket.Endpoint;
import jakarta.websocket.OnMessage;
import jakarta.websocket.server.ServerApplicationConfig;
import jakarta.websocket.server.ServerEndpoint;
import jakarta.websocket.server.ServerEndpointConfig;

import org.junit.jupiter.api.Test;

/**
 * R7 SR-2: ServerApplicationConfig discovery must follow the spec (all concrete implementations,
 * including indirect ones) and must not fail deployment on an abstract/interface base type.
 */
class WsWarDeployerTest {

    @ServerEndpoint("/deployer-echo")
    public static class EchoEndpoint {
        @OnMessage
        public String echo(String message) {
            return message;
        }
    }

    /** 常见写法：抽象基类实现 ServerApplicationConfig。 */
    public static abstract class AbstractConfig implements ServerApplicationConfig {
        @Override
        public Set<ServerEndpointConfig> getEndpointConfigs(Set<Class<? extends Endpoint>> endpointClasses) {
            return Set.of();
        }

        @Override
        public Set<Class<?>> getAnnotatedEndpointClasses(Set<Class<?>> scanned) {
            return Set.of();
        }
    }

    /** 间接实现（extends 抽象基类），选择不部署任何注解端点。 */
    public static class ConcreteConfig extends AbstractConfig {
    }

    @Test
    void abstractBaseIsSkippedAndIndirectConcreteImplementationIsDiscovered() throws Exception {
        WsServerContainer container = new WsServerContainer();
        ClassLoader cl = WsWarDeployerTest.class.getClassLoader();
        // ASM 只能扫到直接接口：候选里只有抽象基类；具体子类只出现在 allClasses。
        WsWarDeployer.deploy(container, cl,
                List.of(EchoEndpoint.class.getName()),
                List.of(AbstractConfig.class.getName()),
                List.of(EchoEndpoint.class.getName(), AbstractConfig.class.getName(),
                        ConcreteConfig.class.getName()));
        // ConcreteConfig 被调用且选择空集 → 注解端点不得部署（旧实现会抛 must be concrete）。
        assertThat(container.registeredPaths()).isEmpty();
    }

    @Test
    void abstractConfigWithoutConcreteImplementationDoesNotFailTheDeployment() throws Exception {
        WsServerContainer container = new WsServerContainer();
        ClassLoader cl = WsWarDeployerTest.class.getClassLoader();
        WsWarDeployer.deploy(container, cl,
                List.of(EchoEndpoint.class.getName()),
                List.of(AbstractConfig.class.getName()),
                List.of(EchoEndpoint.class.getName(), AbstractConfig.class.getName()));
        // 没有可实例化的 ServerApplicationConfig → 等价于没有配置 → 部署全部注解端点。
        assertThat(container.registeredPaths()).contains("/deployer-echo");
    }
}
