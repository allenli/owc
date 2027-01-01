# owc-network

> **作者 / 维护者**：OpenWeb Container Project

网络通信模块（NIO 传输层，不包含 HTTP 知识）。

- 职责：NIO Server、Socket 管理、Selector 管理、连接生命周期、缓冲区管理、TCP 连接管理、超时控制、流量控制
- 对外 API：`com.openweb.owc.network.*`（接口签名见 [docs/architecture/core-interfaces.md](../docs/architecture/core-interfaces.md) §2）
- 依赖：owc-core
- 状态：✅ Phase 3 已交付（NioTransport/Acceptor/Poller/NioChannel/DefaultByteBufferPool/ConnectionCounter；8 项测试）
