# owc-websocket

> **作者 / 维护者**：OpenWeb Container Project

WebSocket 扩展模块。

- 职责：WebSocket 协议升级、连接管理、消息收发、心跳、关闭管理；RFC 6455 完整 + jakarta.websocket 2.1 服务端端点
- 接入方式：实现 owc-connector 的 `UpgradeProtocol` SPI，连接器零感知
- 依赖：owc-core, owc-connector, jakarta.websocket-api
- 状态：Phase 2 骨架；Phase 6 交付实现
