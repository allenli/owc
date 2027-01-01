# owc-http

> **作者 / 维护者**：OpenWeb Container Project

HTTP 协议处理模块（纯编解码层，无 Socket 依赖）。

- 职责：HTTP 请求解析、响应构建、请求头管理、请求体读取（fixed/chunked）、URL 解析、Cookie 解析、Keep-Alive、Chunked Transfer Encoding、HTTP 错误处理、HTTP/1.1 协议兼容
- 强制规则：严格处理非法请求/畸形报文/超大请求头/请求体限制/协议边界（[http11-compliance.md](../docs/protocol/http11-compliance.md)）
- 依赖：owc-core
- 状态：✅ Phase 3 已交付（消息模型/严格增量解析器/写回器/Cookie/错误映射；60 项测试）
