# owc-management

> **作者 / 维护者**：OpenWeb Container Project

管理控制模块。

- 职责：REST 管理接口、应用管理、运行状态管理、配置管理、线程池监控、连接监控、性能指标、健康检查
- 强制：管理接口必须进行身份认证、授权和审计（默认仅 127.0.0.1:9080）
- 依赖：owc-core, owc-connector, owc-container, owc-deployer, owc-security, owc-monitor, jackson-databind
- 状态：🚧 Phase 6 部分交付（ManagementServer/ManagementAdapter/ManagementConfig/AuditLogger/RateLimiter/LoginGuard；9 项端到端测试）
