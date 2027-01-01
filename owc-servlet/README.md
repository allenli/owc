# owc-servlet

> **作者 / 维护者**：OpenWeb Container Project

Servlet 兼容模块（Jakarta Servlet 6.0 实现）。

- 职责：Servlet、ServletRequest、ServletResponse、ServletConfig、ServletContext、Filter、FilterChain、ServletContextListener、Servlet 生命周期、URL Mapping、AsyncContext
- 兼容边界：见 docs/design/servlet-compatibility.md
- 依赖：owc-core, owc-session, jakarta.servlet-api
- 状态：✅ Phase 4 已交付（Request/Response/Facade、ApplicationContext + 注册 API、FilterChain、RequestDispatcher、AsyncContext；17 项端到端测试）
