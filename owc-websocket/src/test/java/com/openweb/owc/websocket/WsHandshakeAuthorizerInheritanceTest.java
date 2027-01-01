package com.openweb.owc.websocket;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.openweb.owc.connector.WsHandshakeAuthorizer;

/**
 * R6B-WS-01 方案 A：握手鉴权门在宿主容器与 per-context 子容器之间的继承/传播语义
 * （WAR 部署的端点注册在 {@code createContextContainer} 子容器上，不能只对根容器生效）。
 */
class WsHandshakeAuthorizerInheritanceTest {

    private static final WsHandshakeAuthorizer AUTHORIZER =
            request -> WsHandshakeAuthorizer.Decision.allow();

    @Test
    void rootAuthorizerIsInheritedByExistingAndFutureContextContainers() {
        WsServerContainer root = new WsServerContainer();
        // 先创建子容器（模拟部署过程中创建），再给根容器接线：必须立即传播到已存在的子容器。
        WsServerContainer existing = root.createContextContainer("/app");
        assertThat(existing.handshakeAuthorizer()).as("unwired child").isNull();

        root.setHandshakeAuthorizer(AUTHORIZER);
        assertThat(root.handshakeAuthorizer()).as("root authorizer").isSameAs(AUTHORIZER);
        assertThat(existing.handshakeAuthorizer()).as("already-created context container inherits")
                .isSameAs(AUTHORIZER);

        WsServerContainer later = root.createContextContainer("/later");
        assertThat(later.handshakeAuthorizer()).as("context container created after wiring inherits")
                .isSameAs(AUTHORIZER);
    }

    @Test
    void childWithoutOwnAuthorizerFallsBackToParentAndSetterPropagationCanBeCleared() {
        WsServerContainer root = new WsServerContainer();
        WsServerContainer child = root.createContextContainer("/app");
        root.setHandshakeAuthorizer(AUTHORIZER);
        // 直接清子容器字段：查找仍回退父容器 → 共享同一门。
        child.setHandshakeAuthorizer(null);
        assertThat(child.handshakeAuthorizer()).as("child falls back to root").isSameAs(AUTHORIZER);

        // 根容器移除门 → 已存在子容器同步清空（恢复既有直接放行行为）。
        root.setHandshakeAuthorizer(null);
        assertThat(child.handshakeAuthorizer()).as("cleared root propagates to child").isNull();
    }
}
