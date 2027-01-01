# owc-security

> **作者 / 维护者**：OpenWeb Container Project

安全模块。

- 职责：TLS 安全配置、管理接口认证、RBAC 权限管理、请求大小限制、请求超时限制、路径规范化、防止目录穿越、防止请求走私、安全响应头、敏感信息脱敏、审计日志
- 原则：密码学仅用 JDK JCA（不引第三方实现）；安全默认配置见 docs/security/security-checklist.md
- 依赖：owc-core
- 状态：🚧 Phase 6 部分交付（Pbkdf2PasswordHash/Role/ManagementUserStore/SecurityHeaders/TlsConfig/TlsContextFactory/SecurityChecklist/SensitiveDataMasker；22 项测试）；mTLS/P7 加固待续
