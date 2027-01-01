# owc-jsp

> **作者 / 维护者**：OpenWeb Container Project

JSP 扩展模块（独立自研实现）。

- 职责：JSP 文件识别、JSP 编译接口（自研解析器 + JDK javac，不用 ECJ）、编译缓存、运行时执行、错误定位（行号映射）
- 依赖：owc-core, owc-classloader, jakarta.servlet-api, jakarta.servlet.jsp-api, jakarta.el-api
- 边界：见 docs/design/servlet-compatibility.md（tag 文件/完整 EL 为 1.x 路线）
- 状态：Phase 2 骨架；Phase 6 交付实现
