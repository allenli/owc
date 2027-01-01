# 兼容矩阵与已知边界 — OWC 0.9.0

> 适用版本：OpenWeb Container 0.9.0。本文是公开的兼容性摘要；详细的实现设计与验证方法见源码仓库文档。
>
> **重要声明**：TCK 结果为**自测**（使用公开的 Jakarta TCK 工件），**不代表 Eclipse Foundation 官方认证，也不表示“Compatible”**。TCK 自测通过不等于所有规范细节、边界行为或生产场景均已验证。升级前请阅读本页“已知边界”并运行目标环境测试。

## 1. 目标平台与基线

| 项 | 基线 |
|---|---|
| Java | JDK 21（LTS） |
| Servlet | Jakarta Servlet **6.0**（Jakarta EE 10 基线） |
| JSP / EL | JSP 3.1 / EL 5.0 API 与自研 JSP 子集；taglib/TLD、自定义标签、标准动作、tag 文件；EL 采用 Expressly 5.0.0（受信模板模型） |
| WebSocket | Jakarta WebSocket 2.1 服务端与客户端能力（RFC 6455；permessage-deflate 协商） |
| Authentication | Jakarta Authentication 3.0（JASPIC）实现；验证范围为 Servlet-only 子集 |
| Tags / Platform | Tags 3.0 未运行；Platform 规范不在当前目标范围 |
| 参考实现 | Apache Tomcat 10.1.x / 11.0.x 仅作功能与基准参照，**不依赖、不包装、不修改 Tomcat** |
| 平台 | Linux / macOS / Windows 为目标平台；当前发布验证以 macOS 与 Windows 为主，Linux 与 Docker 的完整验证仍在持续补齐 |

Servlet 6.1 / EE 11（Pages 4.0 / EL 6.0 / WebSocket 2.2 / Authentication 3.1）**不属于 0.9.0 的目标**，将在后续版本单独评估。

## 2. TCK 自测结果（0.9.0 基线）

下表为 0.9.0 自测轮的结果摘要。TCK 版本、运行器与原始证据保存在项目内部；公开仓库只发布汇总结果与已知边界。

| 规范/工件 | 结果 | 关键数字 | 标签 |
|---|---|---|---|
| Servlet 6.0（TCK 6.0.2） | PASS | 1689/1689（100%）；0 failed / 0 error / 0 notRun；Exclude 5 未改；210/210 WAR RUNNING；5/5 组 | TCK-PASS（自测） |
| Pages 3.1 | PASS | 708/708（100%）；0 failed；98/98 WAR RUNNING；10/10 组；产品默认配置 | TCK-PASS（自测） |
| WebSocket 2.1 | PASS | 737/737（100%）；0 failed / 0 error / 0 notRun；excluded 0 | TCK-PASS（自测） |
| EL 5.0 | PASS（实现级） | 350/350；Expressly 5.0.0 实现；受信模板模型 | TCK-PASS（自测） |
| Authentication 3.0 | 部分 | Servlet-only 子集 36/36；未覆盖完整 EE 依赖与全部断言 | TCK-PARTIAL（自测） |
| Tags 3.0 | 未运行 | — | TCK-NOT-RUN |
| Platform | 不支持/非目标 | — | TCK-UNSUPPORTED |

说明：

- “TCK-PASS（自测）”仅表示按相应 TCK 判据的自测结果，不构成官方认证、商标授权或对任意应用兼容性的保证。
- TCK 的 Exclude 清单、未运行项与子集范围属于已知边界；不应把自测结果解读为“全部 Jakarta 规范均已实现”。
- Pages 3.1 自测采用产品默认配置（含 taglib 默认开启）；EL 采用 Expressly 实现，项目自研的 legacy EL 子集仅在显式关闭 taglib 时使用。
- 每次大版本或关键行为变更后应重新运行自测；当前版本不宣称已通过任何第三方认证。

## 3. 能力摘要

| 域 | 状态 | 说明 |
|---|---|---|
| HTTP/1.1 | ✅ | 严格解析/写回、keep-alive、超时、chunked、Range、条件请求、访问日志 |
| HTTP/2 | ✅ | h2c（prior knowledge / Upgrade）与 TLS ALPN；流控/HPACK/流级限制/server push |
| HTTPS/TLS | ✅ | JDK SSLEngine、TLS 1.2/1.3、SNI 多证书、mTLS（管理面可选） |
| Servlet 6.0 | ✅ | Request/Response、Filter/Listener、Async、映射、错误页、Session、forward/include、multipart、安全约束 |
| JSP / EL | ✅（子集） | 自研翻译 + JDK javac；taglib/TLD、自定义标签、标准动作、tag 文件、EL 5.0（Expressly） |
| WebSocket 2.1 | ✅（服务端+客户端） | 端点注解/程序化注册、帧/分片/控制帧、压缩协商、Basic/Async、Encoder/Decoder、HTTP/2 升级（RFC 8441） |
| 部署 | ✅ | WAR/目录部署、自动部署/热更新、类加载隔离、泄漏检测、卸载/回滚语义 |
| 管理/监控 | ✅ | REST 管理面、CLI、JMX、健康检查、指标、访问/审计日志、管理认证/RBAC |
| WAF（可选） | ✅（默认关闭） | OWASP CRS 4.25.2 规则内容 + 自研 CRS 兼容引擎 + 自研 SQLi/XSS 启发式；detect/block、排除、撞库/上传检测、响应侧与规则更新 |
| 容器/打包 | ⚠️ 需按平台验证 | Dockerfile、docker-compose、K8s 清单、Debian/RPM 与 macOS 安装器脚本；具体平台验证范围见发布说明 |

## 4. 已知边界

### 4.1 规范与运行时

- **JSP/EL 为子集实现**：不等同于完整 JSP 3.1/EL 5.0；JSTL 由应用自带、不内置；完整 JSP 标签/EL 边界以源码仓库设计文档与测试为准。
- **Authentication 3.0 为 Servlet-only 子集**：未验证完整 JAR/PAR 与全部 EE 依赖组合；生产使用前请针对认证场景做专项验证。
- **Tags 3.0 未运行；Platform 不在目标范围**；Servlet 6.1/EE 11 不在当前版本目标内。
- **WebSocket**：服务端与客户端 API 的主要路径已覆盖；部分高级组合（如服务端 `server_max_window_bits<15` 的真实窗口、部分自定义 `MessageHandler.Partial` 泛型组合）仍属后续项。
- **HTTP/2**：支持 h2c、TLS ALPN、流控、流级限制与 server push；生产部署请在目标网络/代理环境下验证。
- **管理面**：默认仅监听回环地址并强制认证；远程管理需显式启用 TLS 与访问控制。管理台默认仅允许本机访问。

### 4.2 WAF

- WAF **默认关闭**；首次启用建议使用 `detect` 模式并基于自身业务流量校准误报。
- 内置 OWASP CRS 4.25.2 规则内容的兼容子集（不是 ModSecurity 全量实现）；部分 CRS 规则/chain 可能跳过或降级，统计以运行时 `waf status` 为准。
- OWC 自研启发式与响应侧检测可能产生误报/漏报；WAF 不能替代应用侧输入校验、输出编码、认证授权和网络隔离。

### 4.3 平台、打包与运维

- **Linux 与 Docker 的完整发布验证仍在持续补齐**；macOS/Windows 为当前主要验证环境。Dockerfile/K8s 清单需在目标环境执行 `docker build`/`docker run`/实际部署验证；无 Docker 环境不影响普通发行包使用。
- **RPM/MSI 等平台安装器**需要对应平台工具链（`rpmbuild`、WiX 等）实测；macOS `.dmg`/`.pkg` 与 `.deb` 的签名/公证/安装流程请按组织策略验证。
- **≥72h 长稳**：当前版本不宣称已完成 ≥72h 长稳；短时 soak 与基准数据见 [benchmark-report.md](../benchmarks/benchmark-report.md)，长稳测试为持续验证项。
- 基准数字依赖硬件、JDK、配置、负载与测量方法，不应直接外推到其它环境；详见 [PERFORMANCE.md](../../PERFORMANCE.md)。
- 项目不提供 SecurityManager（已被 JDK 标记弃用）；请通过进程/容器隔离、最小权限与网络边界部署。

## 5. 验证方法

在源码仓库执行：

```bash
mvn -B clean verify                  # 构建 + 单元/集成测试 + enforcer + dependency-check
python3 scripts/check-docs.py
python3 scripts/check-config-docs.py
python3 scripts/check-version.py
python3 scripts/check-module-deps.py
python3 scripts/check-dockerfile.py
make gates
```

发行包构建后可运行：

```bash
python3 scripts/smoke-distribution.py
python3 scripts/smoke-demo-apps.py
python3 scripts/smoke-waf-demo.py
python3 scripts/smoke-admin-console.py
```

这些脚本用于本地/持续集成验证，不替代针对具体业务的兼容性、安全与性能测试。

## 6. 相关文档

- [技术架构](../architecture/technical-architecture.md) · [架构总览](../../ARCHITECTURE.md)
- [HTTP/1.1 行为](../protocol/http11-compliance.md) · [WebSocket 协议](../protocol/websocket-protocol.md)
- [技术选型与许可证](../design/technology-selection.md)
- [安全威胁模型](../security/threat-model.md) · [安全配置检查清单](../security/security-checklist.md)
- [性能方法与数据](../benchmarks/benchmark-report.md) · [PERFORMANCE.md](../../PERFORMANCE.md)
- [部署指南](../../DEPLOYMENT.md) · [开发指南](../../DEVELOPMENT.md) · [安全总览](../../SECURITY.md)
