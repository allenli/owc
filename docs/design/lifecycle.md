# OWC 生命周期设计

> **作者 / 维护者**：OpenWeb Container Project

> 文档编号：OWC-DESIGN-002　|　所属阶段：Phase 1　|　状态：已评审基线
> 实现位置：owc-core（`com.openweb.owc.core.lifecycle`），Phase 2 交付

## 1. 设计目标

为全部运行时组件（Server/Service/Connector/Engine/Host/Context/Wrapper/Deployer/各辅助面）提供**统一、可校验、可观测**的生命周期管理：合法的状态转换、确定的启停顺序、失败可见、优雅关闭。

## 2. 核心接口

```java
public interface Lifecycle {
    LifecycleState getState();
    void addLifecycleListener(LifecycleListener listener);
    void removeLifecycleListener(LifecycleListener listener);
    void init() throws LifecycleException;
    void start() throws LifecycleException;
    void stop() throws LifecycleException;
    void destroy() throws LifecycleException;
}
```

- `LifecycleBase`：模板方法基类——`init/start/stop/destroy` 为 final 模板，内部调用抽象 `initInternal/startInternal/stopInternal/destroyInternal`；每次调用前后校验状态、发布事件。
- `LifecycleState`：见第 3 节；`LifecycleException` 携带组件与事件上下文；`LifecycleListener` 接收 12 类事件：`BEFORE_INIT/AFTER_INIT/BEFORE_START/START/AFTER_START/BEFORE_STOP/STOP/AFTER_STOP/BEFORE_DESTROY/DESTROY/AFTER_DESTROY/PERIODIC`。
- 状态变更必须经 `setState(LifecycleState)` 白名单校验，非法转换抛 `LifecycleException`（含当前态与目标态），**禁止绕开**。

## 3. 状态机

```
NEW ─init()→ INITIALIZING ─→ INITIALIZED ─start()→ STARTING_PREP → STARTING → STARTED
                                                      ▲                        │
                                                      └── stop() ── STOPPING_PREP ←─┘
STOPPING → STOPPED ─destroy()→ DESTROYING → DESTROYED
任意态 ──异常/失败──→ FAILED（终止态，仅可 destroy() 回收资源）
```

状态机（Mermaid 图示，与下方转换白名单一致）：

```mermaid
stateDiagram-v2
    [*] --> NEW
    NEW --> INITIALIZING: init()
    INITIALIZING --> INITIALIZED
    INITIALIZED --> STARTING_PREP: start()
    STARTING_PREP --> STARTING
    STARTING --> STARTED
    STARTED --> STOPPING_PREP: stop()
    STOPPING_PREP --> STOPPING
    STOPPING --> STOPPED
    STOPPED --> DESTROYING: destroy()
    STOPPED --> STARTING_PREP: 重启
    DESTROYING --> DESTROYED
    INITIALIZING --> FAILED
    STARTING_PREP --> FAILED
    STARTING --> FAILED
    STOPPING --> FAILED
    FAILED --> DESTROYING: 仅资源回收
```

合法转换白名单（`LifecycleState` 转换表，实现为枚举矩阵）：

| 当前态 | 允许的下一态 |
|---|---|
| NEW | INITIALIZING |
| INITIALIZING | INITIALIZED, FAILED |
| INITIALIZED | STARTING_PREP, DESTROYING, FAILED |
| STARTING_PREP | STARTING, STOPPING_PREP（并发 stop 交错）, FAILED |
| STARTING | STARTED, STOPPING_PREP（并发 stop 交错）, FAILED |
| STARTED | STOPPING_PREP, FAILED |
| STOPPING_PREP | STOPPING, FAILED |
| STOPPING | STOPPED, FAILED |
| STOPPED | DESTROYING, STARTING_PREP（允许重启） |
| DESTROYING | DESTROYED, FAILED |
| DESTROYED | （终止） |
| FAILED | DESTROYING（仅回收资源） |

规则：`start()` 仅在 NEW/INITIALIZED/STOPPED 态合法；`stop()` 仅在 STARTED 系列合法；`init()` 仅一次。并发调用以状态机串行化（同步方法 + 校验），重复 start/stop 为 no-op 或明确异常（按组件约定，默认抛异常）。

## 4. 组件树启动顺序（父先子后、同级先连接器后容器）

| 顺序 | 动作 | 说明 |
|---|---|---|
| 1 | `OwcRuntime` 初始化 | 配置加载 → 日志初始化 → 组件注册表 |
| 2 | `OwcServer.init()` | 校验配置（端口冲突预检、目录可写性、TLS 密钥库可加载） |
| 3 | `OwcService.init()` | 组合 Engine + Connector |
| 4 | `Engine.init()` → `Host.init()` | 容器树 init |
| 5 | `Connector.init()` | Endpoint 绑定（SO_REUSEADDR、backlog）、Poller 就绪 |
| 6 | `OwcServer.start()` → Service/Engine/Host start | 容器树 start |
| 7 | `Connector.start()` | Acceptor/Poller 线程启动，**此后开始对外接收连接** |
| 8 | `HostDeployer.start()` | 扫描 apps/ 部署应用（Context.init/start 逐个执行） |
| 9 | 就绪通知 | EventBus 发布 `SERVER_STARTED`；管理面 health=UP |

关键次序约束：**先容器 start、后连接器 start**（保证首批请求到达时路由已就绪）；Context 由 Deployer 在连接器启动后注入（热部署语义）。

## 5. 优雅关闭流程（stop 顺序为 start 的严格逆序）

1. 收到 SIGTERM/SIGINT（ShutdownHook）或管理 API `POST /server/shutdown`；
2. `Connector.stop()`：停止 Acceptor（不再接受新连接）；进入 **drain 期**（默认 `shutdownGracePeriod=30s`）：已建立的连接允许完成在途请求，**新的 keep-alive 请求返回 `503 Service Unavailable` + `Retry-After: 1` + `Connection: close` 后关闭**（HTTP/2 新流同样 503；draining 期间开始的升级请求也按 503；STOPPED/未启动仍 404）；Context 级 `stop/unload` 等待在途请求默认 ≤2s（`-Dowc.container.unloadDelayMs`）；
3. drain 超时后强制关闭剩余连接（含 Async 请求：先触发 AsyncListener.onComplete 通知）；
4. `HostDeployer.stop()` → 各 Context 逆序 stop（会话失效通知、泄漏清理、类加载器释放）；
5. `Engine/Host stop` → `Service stop` → `OwcServer stop`；
6. 释放端口、写 PID 文件删除、日志落盘 flush；
7. 全程进度经 JMX/管理 API 可观测（`shutdown: {state: DRAINING|STOPPED, remaining: n}`）。

异常保护：stop 序列中单个组件失败**不中断**其余组件停止（逐个 try/catch 记日志），确保进程能退出。

## 6. 失败处理

- 任一组件启动失败：置 FAILED，父组件沿树回滚（对已 start 的兄弟执行 stop），错误信息（脱敏后）记日志并写入启动失败报告文件 `logs/startup-failure.log`；进程以非零码退出（前台模式）或拒绝进入就绪态（嵌入式模式）。
- FAILED 态组件禁止继续 start；仅允许 destroy 回收。
- 配置热加载（reload）仅允许在 STARTED 态对“可热加载配置域”（连接器参数、日志级别、会话超时）生效；结构性配置（端口、目录）变更要求 restart。

## 7. 周期任务

| 任务 | 载体 | 周期 | 职责 |
|---|---|---|---|
| `backgroundProcess` | ContainerBase 链式调用（每 Context 一个任务） | 10s | 会话清理、JSP 编译缓存清扫、Context 级维护 |
| 连接超时清扫 | owc-core Scheduler（每 Endpoint 一个任务） | 5s（`limits.sweepIntervalMs`，默认 5000） | 读写/keep-alive 超时、慢速连接侦测 |
| 部署扫描 | owc-core Scheduler（HostDeployer） | `scanIntervalMs`（默认 10000ms；`host.deployCheckIntervalSec` 缺键 10s、显式 1..3600） | `apps/` 目录轮询热部署：新增→部署、变更→重载、删除→卸载（`host.appBase` 已删除，应用目录固定 `$OWC_HOME/apps`） |
| 异步超时定时器 | owc-servlet `owc-async-timer`（静态 daemon） | 按 `setTimeout` 一次性调度 | AsyncContext 超时触发 AsyncListener.onTimeout |
| 指标聚合 | owc-monitor | 10s | 快照生成、JMX 更新（**Phase 6 实现**） |
| 泄漏检测 | owc-classloader LeakDetector | 60s | ThreadLocal 残留、JDBC 驱动、类加载器回收核查（**周期任务 Phase 6；当前在卸载时同步执行 cleanup**） |

> **Phase 5 实现状态（2026-12-24）**：`backgroundProcess` 10s 与连接超时清扫 5s 已按本表落地（`StandardContext.BACKGROUND_PROCESS_INTERVAL_MS`、`ConnectorConfig.sweepIntervalMs`）；部署扫描与异步定时器同样走全局 Scheduler（守护线程）；指标聚合与 60s 泄漏检测周期任务尚未实现（Phase 6）。

全部周期任务统一走 `Scheduler`（守护线程），进程退出时随生命周期 stop，不允许自行创建非守护线程（应用代码线程不在容器管理范围，卸载时以泄漏检测告警）。

## 8. 生命周期质量要求（Phase 2 验收项）

1. 状态机单元测试：合法/非法转换全矩阵用例；
2. 乱序与并发调用测试（多线程同时 start/stop 不产生非法态）；
3. 启动失败注入测试（端口占用、密钥库损坏、apps 目录不可读）验证回滚与 FAILED 语义；
4. 优雅关闭集成测试：drain 期内完成在途请求、超时强制关闭、Async 通知；
5. 组件树事件序断言测试（事件序列与第 4/5 节顺序一致）。

## R9 回填（0.8.6，2026-12-26）

- **WAF 阀常驻（R9-D5-04）**：`WafValve` 首次启用后常驻 engine pipeline——运行期关闭/降级只让 runtime 早退（`inspect`/`prepareResponse`/`afterResponse` 均 O(1) 空操作），不再运行期 `removeValve`（避免共享 `Valve.next` 被并发重写而跳过 WAF）；**通用 `StandardPipeline` 共享 `next` 竞态仍为边界**（非 WAF 的任意 valve 动态增删）。
- **响应扫描时机（R9-D5-01）**：响应最终定型（async 完成、async dispatch、error-page/异常/默认错误体）之后、`ContainerAdapter.commit` 写回连接器之前，经 `ResponseImpl.addBeforeCommitHook` 触发 `WafManager.afterResponse`；`WafValve` 同步 afterResponse 已移除；`markWafResponseScanned` 幂等（每条响应只扫一次）；`context==null`/`STOPPED` 超早期 404 不扫响应仍为边界。
- **部署/卸载 work 清理（R9-DEPLOY-03）**：JSP 编译 work 按 context 隔离（`work/deploy/jsp/<contextKey>/jsp/<hash>/{src,classes}`，root=`ROOT`）；undeploy / 失败部署 best-effort 清理 `work/deploy/deployed/<ctx>` 与对应 JSP work（只删 `work/deployed` 之下的展开目录；永不删 `apps/` 应用目录 / 目录部署 / 原 WAR）。
- **HTTP 范围**：WS 帧长提前判限（R9-DEPLOY-01）、`Range`/条件请求在 ERROR 派发中一律忽略（R9-CONT-02）、HEAD 请求行错误无体（R9-HTTP-01）、Host 空端口/前导零端口接受（R9-HTTP-03）见各设计文档；`getReader()` 同一 Reader / `jakarta.servlet.async.*` 快照 / `setBufferSize(<=0)` no-op 见 servlet-compatibility。
