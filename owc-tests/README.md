# owc-tests

> **作者 / 维护者**：OpenWeb Container Project

集成与专项测试模块。

- 内容：集成测试（进程内 OWC + Testcontainers）、差分测试（对照 Tomcat 夹具）、安全测试、泄漏测试、压力测试
- 依赖：owc-bootstrap/owc-core（test）、junit-jupiter、assertj、testcontainers、awaitility
- 状态：Phase 3 起逐步提供（HttpMalformedCorpusTest 已交付：25 条畸形/安全向量）
