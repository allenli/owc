# OWC 核心接口定义

> **作者 / 维护者**：OpenWeb Container Project

> 文档编号：OWC-ARCH-005　|　所属阶段：Phase 1　|　状态：已评审基线
>
> 约定：包前缀 `com.openweb.owc`。本文定义**接口语义与职责边界**；方法签名在实现阶段可做无语义变化的微调，但任何语义偏离都必须回到本文评审。模块间只允许通过下表接口交互，禁止访问对方实现类。

## 1. owc-core — 基础层

```java
// 生命周期（详见 lifecycle.md）
public interface Lifecycle {
    LifecycleState getState();
    void addLifecycleListener(LifecycleListener l);
    void removeLifecycleListener(LifecycleListener l);
    void init() throws LifecycleException;
    void start() throws LifecycleException;
    void stop() throws LifecycleException;
    void destroy() throws LifecycleException;
}
public enum LifecycleState { NEW, INITIALIZING, INITIALIZED, STARTING_PREP, STARTING,
    STARTED, STOPPING_PREP, STOPPING, STOPPED, DESTROYING, DESTROYED, FAILED }

// 事件总线：进程内发布/订阅，用于解耦通知（部署事件、指标、审计）
public interface EventBus {
    <E extends Event> Subscription subscribe(String topic, EventHandler<E> h);
    void publish(Event event);                    // 同步派发；异步发布走 Scheduler
    void unsubscribe(Subscription s);
}

// 配置管理：JSON 加载、校验、${ENV:NAME} 插值、热加载
public interface ConfigManager {
    ConfigNode load(Path file) throws ConfigException;
    ConfigNode root();
    void reload() throws ConfigException;         // 仅热加载域生效
}
public interface ConfigNode {
    String  text(String path, String def);
    int     number(String path, int def);
    boolean flag(String path, boolean def);
    ConfigNode child(String path);
    List<ConfigNode> children(String path);
}

// 组件注册表：类型到实例的显式登记；装配关系在 OwcServerBuilder 中建立
public interface ComponentRegistry {
    <T> void register(Class<T> type, T instance);
    <T> T resolve(Class<T> type);                 // 未注册即抛 IllegalStateException
}

// 统一调度器：全部容器周期任务与超时清扫的唯一入口（守护线程）
public interface Scheduler {
    ScheduledFuture<?> scheduleAtFixedRate(Runnable task, long initialDelay, long period, TimeUnit unit);
    ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit);
    void shutdown();
}

// 资源抽象：文件/目录/Jar 条目统一视图（供 classloader/container 使用）
public interface Resource {
    boolean exists(); boolean isDirectory();
    long lastModified(); long length();
    InputStream openStream() throws IOException;
    String name();
}

// 统一运行时上下文：单例，贯穿全部组件
public interface OwcRuntime {
    ConfigManager config(); ComponentRegistry registry();
    EventBus events(); Scheduler scheduler(); Version version();
    void requestShutdown(String reason, int exitCode);
}
```

## 2. owc-network — 传输层（无 HTTP 知识）

```java
public interface Transport extends Lifecycle {
    TransportConfig config();
    void setListener(TransportListener listener);
    void stopAccepting();                          // 优雅关闭第一步：不再接收新连接
    int  activeConnections();
}
public interface TransportListener {
    void onAccept(Channel channel);                 // Acceptor 线程；必须快速返回
    void onReadable(Channel channel);               // Poller 线程：可读
    void onWritable(Channel channel);               // Poller 线程：可写
    void onClose(Channel channel, Throwable cause); // 每 channel 至多一次
}
// Phase 3 实现补充：Transport 另有 localPort()/bufferPool()/connectionCounter()/closeChannel()；
// Channel 另有 attachment()/poller()/touch()；Connector 另有 port()/activeConnections()。

public interface Channel {
    long id();
    SocketChannel socket();
    int  read(ByteBuffer dst) throws IOException;
    int  write(ByteBuffer src) throws IOException;
    void close();
    long lastIoTime();
}

// Selector 多路复用：注册/唤醒队列模式，规避 Selector 竞态
public interface Poller {
    void register(Channel ch, int interestOps);
    void addEvent(Runnable event);                 // 唤醒并执行
    void wakeup();
}

// 缓冲池：分桶 direct/heap，线程亲和归还
public interface ByteBufferPool {
    ByteBuffer acquire(int minCapacity, boolean direct);
    void release(ByteBuffer buf);
    long pooledBytes();
}

// 连接限额（accept 层控制）
public interface ConnectionCounter {
    boolean tryAcquire();                          // 超过 maxConnections 返回 false
    void release();
    int active(); int rejectedCount();
}
```

## 3. owc-http — 协议层（纯编解码，不依赖网络）

> **Phase 3 实现落地（评审复核后按实际代码修订）**：本节签名以已交付实现为准。
> Phase 1 草案中的 `MessageBytes` 双态优化**未实现**（列为性能迭代项，当前解析器使用 String）；
> `Http11ResponseWriter` 由流式写回接口调整为静态序列化；消息对象的访问器按实际落地修订。

```java
public enum HttpMethod { GET, POST, PUT, DELETE, HEAD, OPTIONS, PATCH, TRACE, CONNECT }
public enum HttpVersion { HTTP_1_0, HTTP_1_1 }
public enum HttpStatus { OK(200, "OK"), BAD_REQUEST(400, "Bad Request"), ... }   // code()/reason()/fromCode()

public final class HttpRequestMessage {
    HttpMethod method(); String requestTarget(); String path(); String queryString();
    HttpVersion version(); Headers headers(); byte[] body(); boolean expectContinue();
    void reset();
}
public final class HttpResponseMessage {
    HttpStatus status(); Headers headers(); byte[] body();
    boolean bodyForbidden(); void reset();          // 1xx/204/304 无体
}

// 大小写不敏感、保序、可多值（HttpHeaders 为默认实现）
public interface Headers {
    void add(CharSequence name, String value); void set(CharSequence name, String value);
    String get(String name); List<String> values(String name); boolean contains(String name);
    void remove(String name); List<String> names(); int size(); void clear();
}
// 性能迭代项（Phase 3 未实现）：MessageBytes 双态表示（byte[]/String 惰性物化）。

// 严格增量解析器：每次喂入一段字节 → NEED_MORE_DATA 或 COMPLETE（错误抛 HttpProtocolException）
public final class Http11RequestParser {
    public enum ParseResult { NEED_MORE_DATA, COMPLETE }
    ParseResult parse(ByteBuffer in, HttpRequestMessage target) throws HttpProtocolException;
    void reset(); boolean isInProgress(); boolean consumeExpectContinue();
}

// 响应写回器（静态序列化）：Date/Server/Connection/Content-Length 统一管理；HEAD/204/304；chunked 模式
public final class Http11ResponseWriter {
    static byte[] serialize(HttpResponseMessage msg, HttpVersion version, boolean keepAlive,
                            String serverHeader[, boolean headRequest, boolean chunked]);
    static HttpResponseMessage errorResponse(HttpStatus status);   // 最小化 text/plain 错误体
}

// 请求体源：Phase 3 为有界整体缓冲（ByteArrayBodySource ≤ maxRequestBodySize）；流式实现 Phase 4 引入
public interface RequestBodySource extends Closeable {
    int read(ByteBuffer dst) throws IOException; boolean isFinished(); long bytesRead();
}

// 协议异常携带响应码：由连接器映射为 4xx/5xx 并强制断连（歧义类）
public class HttpProtocolException extends OwcException { HttpStatus status(); boolean closeAfter(); }
public class HttpLimitExceededException extends HttpProtocolException { /* 413/414/431 */ }

// 其他基础类型：HttpHeaders、HttpParserConfig、HttpDate（RFC 1123 按秒缓存）、Cookie（parseCookieHeader/setCookie）
```

## 4. owc-connector — 连接器层

> **Phase 3 实现落地（评审复核后按实际代码修订）**：Phase 1 草案中的 `ProtocolHandler`、`Endpoint`、
> `ConnectionHandler`、`Processor` 四个内部接口在实现时合并为 `NioEndpoint`（实现 owc-network 的
> `TransportListener`）、`Http11Processor`（连接级解析/消息）与 `NioConnection`（连接状态机 + 派发 + 写回）。
> 设计职责与 12 阶段映射不变（technical-architecture.md §4），仅减少内部间接层。

```java
public interface Connector extends Lifecycle {
    ConnectorConfig config();
    void setAdapter(RequestAdapter adapter);      // bootstrap 注入适配器
    RequestAdapter adapter();
    int port();                                   // 实际绑定端口（port=0 时为系统分配）
    int activeConnections();
}
public final class Http11Connector extends LifecycleBase implements Connector { }  // NioEndpoint + Worker 池 + 超时清扫
public final class ConnectorConfig { /* 安全默认值 + connectors[0]/limits.* 配置映射（fromConfig） */ }

public interface Connection {
    long id(); Channel channel(); ConnectionState state();
    long lastActivityMs(); int requestCount(); boolean isKeepAlive();
}
public enum ConnectionState { NEW, READING, PROCESSING, WRITING, KEEP_ALIVE, CLOSING, CLOSED }

// ★ 连接器↔容器唯一桥接点（Adapter 反转依赖）
public interface RequestAdapter {
    void service(ConnectorRequest request, ConnectorResponse response) throws Exception;
}
public interface ConnectorRequest {
    HttpRequestMessage message(); RequestBodySource body();
    String remoteAddr(); int remotePort(); String localAddr(); int localPort();
    boolean secure();                             // TLS 与否（Phase 6）
    Object attribute(String name); void attribute(String name, Object value);
}
public interface ConnectorResponse {
    HttpResponseMessage message();
    OutputStream output();                        // 响应体写入内存缓冲，由连接器统一序列化
    void flush() throws IOException;
}

// 协议升级（WebSocket 等，Phase 6 接入）：connector 只认识 SPI，不依赖具体协议实现
public interface UpgradeProtocol {
    String name(); boolean accepts(Headers requestHeaders);
    UpgradeHandler newHandler(Connection connection, ConnectorRequest request) throws IOException;
}
public interface UpgradeHandler {
    void onUpgrade(ByteBuffer initialData); void onData(ByteBuffer data);
    void onClose(); void write(ByteBuffer data);
}

// 实现类：Http11Connector / NioEndpoint / Http11Processor / NioConnection /
//         ConnectorRequestImpl / ConnectorResponseImpl / EchoRequestAdapter（Phase 3 验证适配器）
```

## 5. owc-container — 容器层

> **Phase 4 实现落地（2026-12-23）**：已交付 `ContainerBase`/`StandardEngine`/`StandardHost`/`StandardContext`/`StandardWrapper`、
> `StandardPipeline` + 4 个标准 Valve（Engine/Host/Context/Wrapper）、`Mapper`/`MappingResult`、`ContainerAdapter`（实现 `RequestAdapter`）、
> `ServletContainer` 装配器。实现差异：`Context` 实际接口为 `path()`/`servletContext()`/`sessionManager()`/`welcomeFiles()`
> （loader/realm/classLoader 尚未引入，随 Phase 5/6）；`AccessLog` 未在 Phase 4 实现（Phase 6）；forward/include/error/async 派发经
> `DispatchSupport.dispatch(...)` 统一入口（`StandardContext` 实现）。

```java
public interface Container extends Lifecycle {
    String name();
    Container parent(); void setParent(Container parent);
    Container[] children();
    void addChild(Container child) throws ContainerException;   // 类型白名单校验
    void removeChild(Container child);
    Pipeline pipeline();
    void addContainerListener(ContainerListener l);
    void backgroundProcess();                    // 链式周期任务
}

public interface Engine extends Container { void setDefaultHost(String host); Host defaultHost(); }
public interface Host  extends Container { String appBase(); Context addContext(String path); }
public interface Context extends Container {
    String path();                               // "/app1"
    Loader loader();                             // WebappClassLoader 视图
    SessionManager sessionManager();             // 来自 owc-session
    Realm realm();                               // 来自 owc-security
    ClassLoader classLoader();                   // 暴露给 ServletContext.getClassLoader()
}
public interface Wrapper extends Container {
    String servletClass();                       // 全限定类名
    Servlet servletInstance();                   // 单实例语义，由容器持有
    boolean asyncSupported();
}

// 容器级责任链（Engine/Host/Context/Wrapper 各一条；basic=StandardValve）
public interface Pipeline {
    Valve basic(); void setBasic(Valve valve);
    void addValve(Valve valve); void removeValve(Valve valve);
    Valve[] valves();
    void invoke(Request req, Response res) throws Exception;   // 上下文对象为容器内部请求
}
public interface Valve {
    Valve next(); void setNext(Valve v);
    void invoke(Request req, Response res) throws Exception;
}

// 集中路由：host→context→wrapper 四级匹配
public interface Mapper {
    void addHost(String hostName, Host host);
    void addContext(String hostName, String contextPath, Context context);
    void addWrapper(String hostName, String contextPath, String path, Wrapper w); // 前缀/精确/扩展名
    MappingResult map(String hostName, String uri);
    void removeContext(String hostName, String contextPath);
}
public final class MappingResult {
    Host host(); Context context(); Wrapper wrapper();
    String pathInfo(); String servletPath();
    MatchKind kind();   // EXACT / PREFIX / EXTENSION / DEFAULT / NOT_FOUND
}

// 容器侧连接器适配器：实现 owc-connector.RequestAdapter
public interface ContainerAdapter extends RequestAdapter { }

// 访问日志：异步批量落盘，支持 CLF/combined/自定义 pattern，敏感参数脱敏
public interface AccessLog extends Lifecycle {
    void log(Request req, Response res, long elapsedMs);
    void setFormatter(AccessLogFormatter f);
}
```

## 6. owc-servlet — Servlet 兼容层（jakarta.servlet 实现）

> **Phase 4 实现落地（2026-12-23）**：已交付 `RequestImpl`/`ResponseImpl`/`RequestFacade`/`ResponseFacade`、`ApplicationContextImpl`
> （含程序化注册 + 监听器通知）、`ServletRegistrationImpl`/`FilterRegistrationImpl`、`FilterChainImpl`、`RequestDispatcherImpl`、
> `AsyncContextImpl`、`ServletConfigImpl`/`FilterConfigImpl`、`SessionCookieConfigImpl`、`ServletInputStreamImpl`/`ServletOutputStreamImpl`、
> `HttpServletMappingImpl`、`RequestData`、`DispatchSupport`。`RequestImpl` 含容器内部方法（setMappingFields/setDispatcherType/
> setDispatchSupport/containerAttachment/facade 等），非规范方法仅供容器层使用。

```java
// 应用可见对象一律经 Facade 暴露；内部对象不直接外泄
public class RequestImpl implements HttpServletRequest { /* 内部完整状态 */ }
public class ResponseImpl implements HttpServletResponse { /* 内部完整状态 */ }
public class RequestFacade extends HttpServletRequestWrapper { /* 只暴露规范方法 */ }
public class ResponseFacade extends HttpServletResponseWrapper { }

public class FilterChainImpl implements FilterChain {
    public void doFilter(ServletRequest req, ServletResponse res)
        throws IOException, ServletException;    // 遍历映射过滤器，末端进入 Wrapper 的 servlet
}
public class AsyncContextImpl implements AsyncContext {
    public void dispatch(String path); public void dispatch();
    public void complete(); public void start(Runnable run);
    public void addListener(AsyncListener l, ServletRequest r, ServletResponse s);
    public void setTimeout(long ms);
}
public class ApplicationContextImpl implements ServletContext {
    // 属性/初始化参数/程序化注册 API(Servlet 3.0+)/日志/资源访问
    public ServletRegistration.Dynamic addServlet(String name, String className);
    public FilterRegistration.Dynamic  addFilter(String name, String className);
    public void addListener(String className);
}
public class RequestDispatcherImpl implements RequestDispatcher {
    // forward/include/error/async 四种派发语义，含包装器链与路径修正
}
```

## 7. owc-session — 会话管理

```java
public interface SessionManager extends Lifecycle {        // 每 Context 一个
    Session findSession(String id);                        // 校验 ID 合法性
    Session createSession();
    void removeSession(String id);
    void changeSessionId(Session s);                       // 防固定攻击
    void backgroundProcess();                              // 过期清理
    SessionCookiePolicy cookiePolicy();
}
public interface Session {                                  // 内部视图；应用侧经 Facade 见 HttpSession
    String id(); long creationTime(); long lastAccessedTime();
    int  maxInactiveInterval(); void setMaxInactiveInterval(int sec);
    boolean isValid(); void invalidate();
    Object attribute(String name); void attribute(String name, Object v);
    void access();                                          // 更新最近访问时间
}
public interface SessionStore {                             // 持久化 SPI（Phase 6）
    void save(Session s) throws SessionStoreException;
    Session load(String id);
    void delete(String id);
}
public interface SessionIdGenerator {
    String generateId();                                    // SecureRandom 16B → base64url
    boolean isValid(String id);                             // 字符集/长度校验，防伪造注入
}
```

## 8. owc-classloader — 应用隔离

> **Phase 5 实现落地（2026-12-24）**：已交付 `WebappClassLoader`（`URLClassLoader` 子类）、`ClassLoaderPolicy`/`DefaultClassLoaderPolicy`、
> `ClassMetadataReader`（ASM）、`JarScanner`、`LeakDetector`。`WebappClassLoader` 构造入参为 webappRoot（自动发现 WEB-INF/classes
> 与 WEB-INF/lib/*.jar），资源查找 webapp-first；`LeakDetector` 的 ThreadLocal 清理为 best-effort（JDK 未开放 java.lang 时跳过）。

```java
public final class WebappClassLoader extends URLClassLoader {   // AutoCloseable
    public WebappClassLoader(Path webappRoot, ClassLoader parent);
    public WebappClassLoader(Path webappRoot, ClassLoader parent, ClassLoaderPolicy policy);
    // 委托：java.*/jakarta.*/com.openweb.owc.* 等公共包 parent-first；应用类 webapp-first
    public void close();                                    // 释放全部 Jar 句柄
    public boolean isLoadedByWebapp(Class<?> c);
    public List<Path> jarFiles();  public Path webappRoot();
}
public interface ClassLoaderPolicy {
    boolean parentFirst(String className);                  // 公共包白名单
    default boolean delegateResource(String resourceName);
}
public final class JarScanner {                             // 静态工具：WEB-INF/lib、class 条目、fragment 发现
    static List<Path> webInfLibJars(Path webappRoot);
    static List<String> classEntryNames(Path jar);
    static List<Path> fragmentJars(Path webappRoot);
}
public final class ClassMetadataReader {                    // 基于 ASM
    ClassInfo read(byte[] classBytes);                      // className/superName/interfaces/annotations/majorVersion
    static String toClassName(String descriptor);
}
public final class LeakDetector {                           // 卸载时防泄漏
    static void cleanup(ClassLoader cl);
    static int clearThreadLocalReferences(ClassLoader cl);  // best-effort
    static int deregisterJdbcDrivers(ClassLoader cl);
    static boolean isGarbageCollected(WeakReference<?> ref, long timeoutMs);
}
```

## 9. owc-deployer — 部署

> **Phase 5 实现落地（2026-12-24）**：已交付 `HostDeployer`（`Deployer` 实现）、`WebXml`/`WebXmlParser`、`AnnotationScanner`、
> `WarExtractor`、`SciProcessor`、`DeployerConfig`、`DeploymentStatus`/`DeploymentState`；`OwcServerBuilder.deploy(...)` 装配。

```java
public interface Deployer extends Lifecycle {
    DeploymentStatus deploy(Path artifact) throws DeployException; // WAR 或展开目录
    void undeploy(String contextPath) throws DeployException;
    void reload(String contextPath) throws DeployException;
    DeploymentStatus status(String contextPath);
    List<DeploymentStatus> statuses();
    ClassLoader classLoader(String contextPath);
    String contextPathOf(Path artifact);                    // ROOT.war → ""；app.war → "/app"
}
public enum DeploymentState { DEPLOYING, RUNNING, FAILED, STOPPED, UNDEPLOYED }
public final class DeploymentStatus { contextPath(); sourcePath(); state(); message(); deployTime(); updatedAt(); }
public final class HostDeployer extends LifecycleBase implements Deployer { /* appBase 轮询热部署 + 失败回滚 */ }
public final class WebXmlParser { WebXml parse(Path file | InputStream in) throws DeployException; } // StAX，禁 DTD/外部实体
public final class WebXml { ServletDef / FilterDef / ErrorPageDef; merge(WebXml other, boolean override); }
public final class AnnotationScanner {
    List<ScannedClass> scan(Path webappRoot);               // ASM，不加载类
    void applyTo(WebXml web, List<ScannedClass> scanned);
}
public final class WarExtractor { Path extract(Path war, Path dest); }  // Zip Slip / zip bomb 防护
public final class SciProcessor { void process(ClassLoader cl, ApplicationContextImpl ctx, List<String> allClassNames); }
public final class DeployerConfig { /* autoDeploy / unpackWars / scanIntervalMs / maxExtractedBytes / maxEntries */ }
```

## 10. owc-security — 安全

```java
public interface TlsContextFactory extends Lifecycle {
    SSLContext sslContext();
    SSLEngine createEngine(boolean clientMode);
    TlsConfig config();                                     // 协议版本/密码套件/密钥库
}
public interface Realm {
    Principal authenticate(String username, String credential);
    boolean hasRole(Principal p, String role);
}
public interface Authenticator {
    AuthenticationResult authenticate(HttpHeaders headers, InputStream body);
}
public interface Authorizer {
    boolean allowed(Principal p, String operation);         // RBAC: viewer/operator/admin
}
public interface AuditSink {
    void record(AuditEvent event);                          // 结构化审计，含结果与来源
}
public interface PathSanitizer {
    String normalize(String rawUri) throws SecurityException; // 拒绝穿越/反斜杠/空字节
}
public interface SecurityHeaders {
    void apply(HttpResponseMessage response, SecurityContext ctx);
}
public interface SensitiveDataMasker {
    String mask(String input);                              // 密码/Token/SessionID/Authorization
}
```

## 11. owc-monitor — 监控

```java
public interface MetricsRegistry {
    Counter counter(String name, String... tags);
    Gauge gauge(String name, Gauge.Reader reader);
    Histogram histogram(String name, String... tags);       // 定桶直方图，P50/P95/P99
    MetricsSnapshot snapshot();
}
public interface Collector {
    String name(); void collect(MetricsRegistry registry);
}
public interface JmxRegistrar {
    void register(Object mbean, ObjectName name);           // 域 "owc"
    void unregister(ObjectName name);
}
```

## 12. owc-management — 管理面

```java
public interface ManagementServer extends Lifecycle {       // 复用 owc-connector，独立端口
    void register(ManagementEndpoint endpoint);
}
public interface ManagementEndpoint {
    String path();                                          // 如 /api/v1/applications
    HttpMethod method();
    boolean requiresRole(); String requiredRole();
    ManagementResult handle(ManagementRequest req, Principal caller);
}
```

## 13. owc-jsp / owc-websocket / owc-cli（要点）

```java
// owc-jsp：自研编译管线
public interface JspCompiler {
    JspCompilationResult compile(JspCompilationContext ctx); // 解析→生成源码→javax.tools 编译
}
public class JspServlet extends HttpServlet { }              // *.jsp 前端，缓存/重编译/错误行号映射

// owc-websocket：实现 owc-connector.UpgradeProtocol
public class WsProtocol implements UpgradeProtocol { }
public interface WsFrameCodec { /* FIN/opcode/mask/length、分片、UTF-8 校验 */ }
public interface WsEndpointRegistry { /* @ServerEndpoint 注册、Session 管理、心跳 */ }

// owc-cli：start/stop/restart/status/logs/deploy/undeploy/version/check/init(应用脚手架)
public final class CliMain { public static void main(String[] args); }
```

## 14. 接口使用纪律

1. 跨模块交互只允许经上表接口与 `com.openweb.owc.*.spi` 包；
2. SPI 实现经 `ServiceLoader` 或显式注册接入，实现模块不得反向依赖使用方；
3. 任何接口语义变更需更新本文件并走评审；
4. 新增外部依赖前必须复核第 3 节白名单（[module-dependencies.md](module-dependencies.md)）。
