# owc-core

> **作者 / 维护者**：OpenWeb Container Project

核心基础模块（底层基座，禁止依赖任何兄弟模块）。

- 职责：生命周期管理（12 态状态机）、组件注册、事件总线、资源管理、配置管理（JSON + env 插值）、异常管理、统一上下文、调度器、版本
- 对外 API：`com.openweb.owc.core.*`（接口签名见 [docs/architecture/core-interfaces.md](../docs/architecture/core-interfaces.md) §1）
- 依赖：slf4j-api, jackson-databind
- 状态：**Phase 2 已交付**（生命周期/事件总线/配置/注册表/调度器/资源/版本/运行时上下文）
- 测试：状态机全矩阵、非法转换、并发启停、事件总线、配置插值/类型校验、注册表、调度器
