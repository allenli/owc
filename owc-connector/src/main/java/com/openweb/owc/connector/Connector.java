package com.openweb.owc.connector;

import com.openweb.owc.core.lifecycle.Lifecycle;

/**
 * 连接器（HTTP/HTTPS）：网络事件 → HTTP 解析 → 上层适配器。
 *
 * <p>本模块不依赖 owc-container：经 {@link RequestAdapter} 接口向容器层派发。</p>
 */
public interface Connector extends Lifecycle {

    ConnectorConfig config();

    void setAdapter(RequestAdapter adapter);

    RequestAdapter adapter();

    /** 实际绑定端口（start 后有效；port=0 时为系统分配端口）。 */
    int port();

    /** 当前活跃连接数。 */
    int activeConnections();
}
