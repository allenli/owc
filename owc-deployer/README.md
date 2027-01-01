# owc-deployer

> **作者 / 维护者**：OpenWeb Container Project

应用部署模块。

- 职责：WAR 部署、目录部署、应用启动、应用停止、应用卸载、应用更新、部署状态管理、部署失败回滚、web.xml/web-fragment 解析合并、注解扫描、ServletContainerInitializer
- 依赖：owc-core, owc-container, owc-classloader, owc-servlet, jakarta.servlet-api, jakarta.annotation-api
- 状态：✅ Phase 5 已交付（HostDeployer / WebXmlParser / WarExtractor / AnnotationScanner / SciProcessor / 热部署 / 回滚；14 项单测 + 12 项端到端测试）
