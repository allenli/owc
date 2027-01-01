# DESIGN — 设计原则与设计模式应用

> **作者 / 维护者**：OpenWeb Container Project

> 详情：[docs/design/](docs/design/)（PRD、生命周期、技术选型、Servlet 兼容边界、风险分析）

## 1. 设计原则

1. **分层单向依赖**：网络→协议→连接器→容器→Servlet→应用，下层不感知上层；
2. **接口与实现分离**：跨模块只经接口与 SPI 包交互；
3. **统一生命周期**：全部组件同一状态机（NEW→…→DESTROYED + FAILED）；
4. **Adapter 反转依赖**：连接器/容器解耦；
5. **安全默认**：限制/超时/脱敏/最小暴露默认开启；
6. **性能基本功**：池化、双态字节、零拷贝、事件驱动；
7. **显式装配**：无运行时 DI；装配关系编译期可见；
8. **克制裁剪**：范围外能力公开声明，不隐性引入。

## 2. 设计模式应用（按架构落点）

| 模式 | OWC 落点 |
|---|---|
| 模板方法 | `LifecycleBase`：init/start/stop/destroy final 模板 + `*Internal` 钩子 |
| 责任链 | `Pipeline`/`Valve`（容器四级）+ `FilterChain`（Servlet 层） |
| 适配器 | `RequestAdapter`（连接器↔容器）；`ContainerAdapter`/`ManagementAdapter` |
| 门面 | `RequestFacade`/`ResponseFacade`：应用只见规范接口 |
| 观察者 | `LifecycleListener`、`EventBus`、`ContainerListener` |
| 策略 | `ClassLoaderPolicy` 委托策略、`SessionStore`、`Realm`、`AccessLogFormatter` |
| 组合 | 容器树（Container 递归组合）、组件注册表 |
| 状态机 | `LifecycleState`、`ConnectionState`、HTTP 解析状态机、部署任务状态 |
| 对象池 | `ByteBufferPool`（分桶 + 线程亲和） |
| 生成器 | `OwcServerBuilder`（显式装配）、`Http11ResponseWriter` |

## 3. 关键机制设计索引

| 机制 | 文档 |
|---|---|
| 生命周期状态机与启停顺序、优雅关闭 | [lifecycle.md](docs/design/lifecycle.md) |
| HTTP/1.1 严格解析与错误映射 | [http11-compliance.md](docs/protocol/http11-compliance.md) |
| WebSocket 协议与 API 覆盖 | [websocket-protocol.md](docs/protocol/websocket-protocol.md) |
| 会话安全（ID 生成/轮换/Cookie 策略） | [threat-model.md](docs/security/threat-model.md) |
| 类加载隔离与泄漏防护 | [core-interfaces.md](docs/architecture/core-interfaces.md) §8 |
| 配置体系与热加载域 | [configuration.md](docs/deployment/configuration.md) |

## 4. 命名与代码规范

- 包：`com.openweb.owc.<module>`；SPI 一律置于 `<module>.spi`；
- 模块内分层：`api`（接口与 DTO）/ `internal`（实现，禁止跨模块引用）；
- 内部实现类命名 `Standard*`（如 StandardEngine）；SPI 默认实现 `Default*`；
- 未完成特性：`TODO(owc-phase-N)` + `@CompatibilityStatus(PLANNED)` 双标注；
- 异常：`OwcException` 基类 + 模块化子类；禁止空 catch；日志级别约定（error=影响服务/warn=可恢复/info=生命周期/debug=协议细节）；
- 提交信息：`<模块>: <动词短语> (#issue)`；公共接口变更必须提评审。

## 5. 错误处理约定

- 边界转换：各层异常在边界处转换为上层语义（协议异常→HTTP 状态码→错误页/脱敏体）；
- 500 响应体不含堆栈与内部路径；堆栈仅入运行日志（脱敏）；
- 可恢复错误记录并继续；不可恢复错误沿生命周期 FAILED 通道处理；
- 请求级异常一律携带 requestId（连接 ID + 序号），贯穿访问日志与运行日志。
