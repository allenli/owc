# owc-connector

> **作者 / 维护者**：OpenWeb Container Project

连接器模块。

- 职责：HTTP Connector、HTTPS Connector、TCP 接入、TLS 配置、连接参数、端口管理、连接限流、连接生命周期
- 关键接口：`RequestAdapter`（连接器↔容器唯一桥接，本模块不依赖 owc-container）、`UpgradeProtocol` SPI（WebSocket 接入点）
- 依赖：owc-core, owc-network, owc-http, owc-security, owc-monitor
- 状态：✅ Phase 3 已交付 HTTP 部分（NioEndpoint/Http11Processor/NioConnection/RequestAdapter SPI/UpgradeProtocol SPI；18 项集成测试）；Phase 6 交付 HTTPS/TLS
