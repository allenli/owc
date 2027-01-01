# owc-container

> **作者 / 维护者**：OpenWeb Container Project

容器核心模块。

- 职责：Engine、Host、Context、Wrapper、Servlet 容器、容器树结构、组件生命周期、请求分发、Pipeline/Valve、Mapper、错误页/欢迎文件、默认 Servlet、访问日志
- 依赖：owc-core, owc-servlet, owc-session, owc-classloader, owc-security, owc-monitor, jakarta.servlet-api, jakarta.annotation-api
- 状态：✅ Phase 4 已交付（Engine/Host/Context/Wrapper、Pipeline/Valve、Mapper、ContainerAdapter、ServletContainer）；P6 增加 AccessLogValve（CLF/combined/pattern）与多 Context 会话存储注入
