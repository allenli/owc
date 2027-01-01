# owc-classloader

> **作者 / 维护者**：OpenWeb Container Project

类加载模块。

- 职责：应用独立 ClassLoader、类加载隔离、资源加载、依赖隔离、类加载冲突检测、应用卸载后的资源释放、泄漏检测（LeakDetector）
- 依赖：owc-core, org.ow2.asm:asm（字节码元数据/注解扫描）
- 状态：✅ Phase 5 已交付（WebappClassLoader 隔离 / ClassLoaderPolicy / ClassMetadataReader(ASM) / JarScanner / LeakDetector；12 项测试）
