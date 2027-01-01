package com.openweb.owc.connector;

import com.openweb.owc.http.HttpRequestMessage;

/**
 * 连接器 → 上层（容器/管理面）的唯一桥接接口（Adapter 反转依赖，ADR-004）。
 *
 * <p>实现方：owc-container 的 ContainerAdapter（Phase 4）、owc-management 的
 * ManagementAdapter（Phase 6）、Phase 3 的 {@link EchoRequestAdapter}（验证链路）。</p>
 */
@FunctionalInterface
public interface RequestAdapter {

    /**
     * 处理一个已完整解析的请求。
     *
     * <p>实现必须把响应写入 {@code response}（状态/头/体）；抛出的任何异常由连接器
     * 转换为 500 脱敏响应。调用运行在 Worker 线程上。</p>
     */
    void service(ConnectorRequest request, ConnectorResponse response) throws Exception;

    /**
     * 是否支持「流式请求体」（2026-12-26，OWC-DESIGN-012 §8）。
     *
     * <p>HTTP/1.1 请求头解析完成后由连接器询问（仅对固定 Content-Length、无 Expect/Upgrade/Transfer-Encoding
     * 的请求）：返回 true → 连接器只解析请求头即派发 {@link #service}，请求体字节经
     * {@link ConnectorRequest#body()} 增量喂入（{@link ConnectorRequest#isBodyStreaming()} 为 true，
     * {@code message.body()} 为空数组）；返回 false（默认）→ 保持既有全量缓冲行为（管理面 / 回显适配器等不受影响）。</p>
     *
     * <p>实现方须自行决定哪些请求走流式（如 {@code ContainerAdapter} 仅对 {@code multipart/form-data} 启用）；
     * 实现不得在此方法阻塞或读取请求体。</p>
     */
    default boolean supportsStreamingRequestBody(HttpRequestMessage request) {
        return false;
    }
}
