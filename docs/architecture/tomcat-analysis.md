# Apache Tomcat 核心架构与关键设计思想分析

> **作者 / 维护者**：OpenWeb Container Project

> 文档编号：OWC-ARCH-001　|　所属阶段：Phase 1　|　状态：已评审基线
>
> **合规声明**：本文基于 Apache Tomcat 官方公开文档、Jakarta EE 规范与 RFC 等公开资料独立撰写，仅用于提炼中间件通用架构思想。OpenWeb Container（OWC）不包含任何 Tomcat 源码或二进制，不将 Tomcat 作为运行依赖，不修改 Tomcat 配置。Tomcat 本身为 Apache-2.0 许可；OWC 的全部实现代码为自主研发，与 Tomcat 无代码级继承关系。

## 1. Tomcat 定位与版本代际

Apache Tomcat 是 Apache 软件基金会维护的开源 Java Web 容器，实现 Jakarta Servlet / JSP（Pages）/ EL / WebSocket / Authentication 规范，是 Java 中间件的事实参照物。当前主流世代：

| 版本 | Servlet | Pages(JSP) | EL | WebSocket | 基线 JDK | 状态 |
|---|---|---|---|---|---|---|
| Tomcat 10.1 | 6.0（Jakarta EE 10） | 3.1 | 5.0 | 2.1 | Java 11+ | 稳定维护线 |
| Tomcat 11 | 6.1（Jakarta EE 11） | 4.0 | 6.0 | 2.2 | **Java 21** | 当前主线 |

OWC 以 **Java 21 LTS + Jakarta Servlet 6.0（EE 10）** 为起步基线：与 Tomcat 11 同代 JDK，同时兼容 Tomcat 10.1 世代的应用生态，兼容边界详见 servlet-compatibility.md。

## 2. 总体架构

Tomcat 的顶层结构是两级组合：**Server → Service → {Connector, Engine}**。

```
┌─────────────────────────────── Server ───────────────────────────────┐
│  JVM 级资源：全局命名、端口、Shutdown 监听、全局生命周期               │
│  ┌────────────────────────── Service ──────────────────────────┐     │
│  │  ┌─────────── Connector (Coyote) ───────────┐               │     │
│  │  │ ProtocolHandler (Http11NioProtocol 等)   │               │     │
│  │  │   ├── Endpoint: Acceptor/Poller/Executor │               │     │
│  │  │   └── Processor: 连接级 HTTP 状态机       │               │     │
│  │  └──────────────────┬───────────────────────┘               │     │
│  │                     ▼ Adapter（唯一桥接点）                   │     │
│  │  ┌──────────────── Container (Catalina) ────┐               │     │
│  │  │ Engine → Host → Context → Wrapper        │               │     │
│  │  │ Pipeline/Valve, Mapper, Realm, Loader,   │               │     │
│  │  │ Manager, 部署/配置系统                    │               │     │
│  │  └──────────────────────────────────────────┘               │     │
│  └──────────────────────────────────────────────────────────────┘     │
└───────────────────────────────────────────────────────────────────────┘
```

关键点：**Connector 不感知 Servlet**，**Catalina 不感知 Socket**，两者仅通过 `CoyoteAdapter`（实现 Coyote 的 `Adapter` 接口）对接。这一“Adapter 反转依赖”的设计是 OWC 架构中连接器/容器解耦的直接参照。

## 3. Coyote（连接器）剖析

- **ProtocolHandler**：协议与 IO 模型的组合抽象。NIO 自 Tomcat 8.5 起为默认，BIO 于 8.5 弃用、9.0 移除；另有 NIO2、APR。OWC 只实现 NIO（Selector 多路复用），符合本项目技术路线约束。
- **Endpoint**：Socket 生命周期管理——Acceptor 线程阻塞 accept → 注册到 Poller（Selector 循环）→ 就绪事件交给 SocketProcessor → 投递到共享 Executor。关键参数：`maxThreads`、`maxConnections`、`acceptCount`、`connectionTimeout`、`keepAliveTimeout`。
- **Processor（Http11Processor）**：连接级状态机（NEW/READING/PROCESSING/CLOSED 等），增量解析请求行与请求头；使用内部 `MessageBytes`（字节/字符串双态）避免热路径字符串分配；输出侧 `Http11OutputBuffer` 负责响应序列化、keep-alive 判断与 chunked 编码。
- **连接复用**：`maxKeepAliveRequests`、keep-alive 空闲超时后关闭；出错即强制关闭，不做歧义恢复。

OWC 对应实现：`owc-network`（Endpoint 职责）+ `owc-http`（解析/序列化职责）+ `owc-connector`（Processor/连接状态机/参数集），三模块职责分离，见 [module-dependencies.md](module-dependencies.md)。

## 4. Catalina（容器）剖析

- **容器树**：Engine（引擎）→ Host（虚拟主机）→ Context（Web 应用）→ Wrapper（单个 Servlet）。统一 `Container` 接口：名称、父子关系、addChild 类型校验、生命周期事件、backgroundProcess 周期任务。
- **Pipeline/Valve**：每层容器持有一条责任链。StandardEngineValve 选 Host、StandardHostValve 选 Context、StandardContextValve 选 Wrapper、StandardWrapperValve 构建 FilterChain 并调 Servlet。每一层 Valve 同时是该层错误处理边界。这是容器级扩展点（AccessLogValve、RemoteIpValve、认证 Valve 等都挂在链上）——注意它与 Servlet Filter 是不同层面的扩展机制。
- **Mapper**：集中式路由组件。将“host 名 → context 路径 → wrapper 路径”的匹配规则（exact / 最长 prefix / extension / default 四级优先级）从容器树中解耦，MapperListener 监听容器注册变化实时重建映射。OWC 独立实现自己的 Mapper 匹配结构（自研，非移植）。
- **Realm / Manager / Loader**：认证域、会话管理（StandardManager/PersistentManager）、WebappClassLoader。其中 WebappClassLoader 的委托策略与卸载清理（clearReferences：JDBC 驱动注销、ThreadLocal 清理、Timer 线程告警）是防止类加载器泄漏的工程范本。
- **Context 配置管线**：web.xml 与 web-fragment.xml 合并规则、`ServletContainerInitializer`（含 @HandlesTypes）、注解扫描（基于 ASM 扫描字节码），共同构成 Servlet 3.0+ 的“无 web.xml 部署”能力。

## 5. Jasper（JSP）剖析

Jasper 流程：JSP 源 → 解析生成 Servlet Java 源码 → 调用嵌入式 ECJ（Eclipse Java 编译器）编译 → WebappClassLoader 加载执行；运行期按文件修改时间缓存/重编译，支持预编译。JSP/EL/标签库/tag 文件是 Tomcat 中最复杂的子系统，且引入了 ECJ 这一重型第三方编译器。

OWC 决策：自研 JSP 解析器与代码生成器 + JDK 自带 `javax.tools.JavaCompiler`（不引入 ECJ），EL 自研实现子集，边界在 servlet-compatibility.md 中显式声明。

## 6. 线程模型与性能技术

- 线程模型：少量 Acceptor/Poller 线程 + 共享 Worker 池；keep-alive 空闲连接挂起在 Poller 上，不占用 Worker 线程。
- 性能技术清单（OWC 将以自有代码逐项实现，作为 [PERFORMANCE.md](../../PERFORMANCE.md) 的架构策略依据）：
  1. ByteBuffer 池化与复用（按大小分桶）；
  2. MessageBytes 字节/字符串双态表示，减少热路径分配与拷贝；
  3. 响应 Date 头按秒缓存 + GMT 格式化复用；
  4. 静态文件 sendfile（FileChannel.transferTo 零拷贝）；
  5. 输出缓冲聚合 + 压缩；
  6. 访问日志异步批量落盘。

## 7. 配置与生命周期

- 配置：server.xml / context.xml / web.xml 三层 XML 配置 + 反射式组件实例化。
- 生命周期：`Lifecycle` 接口统一 init/start/stop/destroy；`LifecycleBase` 状态机（NEW → INITIALIZING → INITIALIZED → STARTING_PREP → STARTING → STARTED → STOPPING_PREP → STOPPING → STOPPED → DESTROYING → DESTROYED）校验非法状态转换；全部组件注册 JMX MBean。

OWC 差异决策（详见 ADR 记录，[technical-architecture.md](technical-architecture.md)）：
- 配置格式改用 **JSON**（Jackson），消除 XML 外部实体/DTD 解析攻击面；
- 组件组装改为**显式代码装配**（ComponentRegistry + OwcServerBuilder），不采用反射实例化，牺牲少量配置灵活性换取可调试性与编译期安全。

## 8. 历史教训（转化为 OWC 强制要求）

| 历史问题 | 教训 | OWC 强制要求 |
|---|---|---|
| CVE-2020-1938（Ghostcat）：AJP 任意文件读取 | 多余协议 = 多余攻击面 | 不实现 AJP；发行包无默认应用 |
| 请求走私类 CVE（如 CVE-2023-46589） | HTTP 解析歧义被利用 | TE/CL 冲突、歧义报文一律 400 并断连 |
| CVE-2019-0199（slow HTTP DoS） | 慢速连接耗尽资源 | 读速率/读超时控制 + 连接限额 |
| 早期默认应用（examples/manager）漏洞 | 默认暴露管理面 | 管理面独立端口、默认仅 127.0.0.1、必须认证 |
| WebappClassLoader 泄漏历史 | 应用重部署导致元空间泄漏 | 内置泄漏清理 + 重复部署泄漏测试 |
| Jasper/ECJ 复杂度 | 重型子系统的维护成本 | JSP 边界显式化，用 JDK 编译器替代 ECJ |

## 9. 对 OWC 设计的十点关键启示

1. **Adapter 反转依赖**：连接器只认识 `RequestAdapter` 接口，容器实现它 —— OWC `owc-connector` 不依赖 `owc-container`。
2. **容器树 + 统一生命周期**：所有组件走同一状态机，启动/停止顺序由树结构决定。
3. **Pipeline/Valve 容器级扩展点**：与 Servlet Filter 分层，互不替代。
4. **Mapper 集中路由**：路由与容器树解耦，四级匹配优先级。
5. **Endpoint/Processor 职责分离**：IO 事件与协议状态机分离，各自可独立测试。
6. **WebappClassLoader + 卸载清理**：应用隔离与防泄漏是容器可长期运行的前提。
7. **安全默认**：请求限制参数（头大小、请求体上限、超时）全部默认开启。
8. **配置外置 + 热部署**：部署目录监控 + 上下文生命周期管理。
9. **性能基本功**：池化、双态字节、零拷贝、避免热路径分配。
10. **克制裁剪**：不实现 AJP/集群/Comet 等边际能力，聚焦 HTTP/1.1 + Servlet 主链路。

## 10. 参考来源

- Apache Tomcat 官方文档（架构、Connector、ClassLoader、Deployer）：https://tomcat.apache.org/
- Tomcat 10.1/11 迁移与规范版本说明：https://tomcat.apache.tw/migration-11.0.html
- Jakarta Servlet 6.0 规范：https://jakarta.ee/specifications/servlet/6.0/
- HTTP/1.1：RFC 9110/9112；Cookie：RFC 6265；WebSocket：RFC 6455
- CVE 记录：https://nvd.nist.gov/（CVE-2020-1938、CVE-2023-46589、CVE-2019-0199）
