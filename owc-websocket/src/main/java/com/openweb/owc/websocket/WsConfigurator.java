package com.openweb.owc.websocket;

import java.util.List;

import jakarta.websocket.Extension;
import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerEndpointConfig;

/**
 * 默认 {@link ServerEndpointConfig.Configurator} 提供者（OWC-DESIGN-016，2026-12-25）。
 *
 * <p>经 {@code META-INF/services/jakarta.websocket.server.ServerEndpointConfig$Configurator} 注册，
 * 使程序化 {@code ServerEndpointConfig.Builder.create(...).build()} 无需显式
 * {@code .configurator(...)} 即可工作（Jakarta WebSocket API 通过 ServiceLoader 查找默认 Configurator）。</p>
 *
 * <p>同时作为自定义 Configurator 的兜底默认实现：API 的 {@code Configurator} 默认方法会回调
 * {@code getContainerDefaultConfigurator()}（即本类），因此本类显式覆盖
 * {@code checkOrigin}/{@code getNegotiatedSubprotocol}/{@code getNegotiatedExtensions}/
 * {@code modifyHandshake}/{@code getEndpointInstance}，避免自定义 Configurator 未覆盖时递归。
 * 2026-12-25 后续增强：容器现在真实调用自定义 Configurator 的三个扩展点
 * （{@code getEndpointInstance}/{@code checkOrigin}/{@code modifyHandshake}）。</p>
 */
public final class WsConfigurator extends ServerEndpointConfig.Configurator {

    private static final WsConfigurator INSTANCE = new WsConfigurator();

    /** 容器默认 Configurator 单例（@ServerEndpoint 未指定 configurator 时使用）。 */
    public static WsConfigurator defaultInstance() {
        return INSTANCE;
    }

    /** 默认来源校验：全部允许（应用可自定义 Configurator 覆盖 checkOrigin 做 Origin 白名单）。 */
    @Override
    public boolean checkOrigin(String originHeaderValue) {
        return true;
    }

    /** 默认握手修改：无操作。 */
    @Override
    public void modifyHandshake(ServerEndpointConfig sec, HandshakeRequest request, HandshakeResponse response) {
        // 默认不修改握手
    }

    /** 默认子协议协商：按客户端偏好顺序选择第一个服务端支持项；无匹配返回空串。 */
    @Override
    public String getNegotiatedSubprotocol(List<String> supported, List<String> requested) {
        if (supported == null || requested == null || supported.isEmpty()) {
            return "";
        }
        for (String client : requested) {
            String candidate = client == null ? "" : client.trim();
            if (!candidate.isEmpty() && supported.contains(candidate)) {
                return candidate;
            }
        }
        return "";
    }

    /**
     * 默认扩展协商（WSC-3.1.3-1 / Configurator javadoc）：按客户端请求顺序返回所有「容器支持
     * （installed 中存在同名扩展）」的请求扩展，参数沿用客户端请求值。permessage-deflate 的
     * 实际参数与压缩设置仍由 {@link WsPerMessageDeflate#negotiateDetailed(String)} 决定。
     */
    @Override
    public List<Extension> getNegotiatedExtensions(List<Extension> installed, List<Extension> requested) {
        if (requested == null || requested.isEmpty() || installed == null || installed.isEmpty()) {
            return List.of();
        }
        java.util.List<Extension> negotiated = new java.util.ArrayList<>();
        for (Extension request : requested) {
            if (request == null || request.getName() == null) {
                continue;
            }
            for (Extension candidate : installed) {
                if (candidate != null && request.getName().equalsIgnoreCase(candidate.getName())) {
                    negotiated.add(request);
                    break;
                }
            }
        }
        return negotiated;
    }

    @Override
    public <T> T getEndpointInstance(Class<T> endpointClass) throws InstantiationException {
        try {
            var ctor = endpointClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        } catch (ReflectiveOperationException e) {
            InstantiationException failure = new InstantiationException(
                    "Cannot instantiate endpoint " + endpointClass.getName());
            failure.initCause(e);
            throw failure;
        }
    }
}
