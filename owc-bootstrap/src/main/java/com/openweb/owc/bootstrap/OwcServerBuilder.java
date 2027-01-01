package com.openweb.owc.bootstrap;

import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Consumer;

import com.openweb.owc.connector.RequestAdapter;
import com.openweb.owc.container.StandardContext;
import com.openweb.owc.deployer.DeployerConfig;
import com.openweb.owc.servlet.ApplicationContextImpl;
import com.openweb.owc.websocket.WsServerContainer;

/**
 * 嵌入式/启动装配器（fluent API，ADR-012）。
 *
 * <pre>{@code
 * OwcServer server = OwcServerBuilder.create()
 *         .baseDir(Path.of("."))
 *         .port(8080)
 *         .start();          // 等价于 init() + start()
 * try {
 *     // 业务……
 * } finally {
 *     server.stop();
 *     server.destroy();
 * }
 * }</pre>
 *
 * <p>测试与开发均经本 API 启动 OWC（保证测试即真实运行）。
 * 未显式配置的项采用内置默认值（docs/deployment/configuration.md）。</p>
 */
public final class OwcServerBuilder {

    private Path baseDir = Path.of(".");
    private Path configFile;
    private int port = 8080;
    private boolean portExplicit;
    private boolean development;
    private int schedulerThreads = 2;
    private RequestAdapter adapter;
    private String contextPath = "";
    private Consumer<ApplicationContextImpl> webappConfigurer;
    private Consumer<StandardContext> contextConfigurer;
    private Path deployDir;
    private DeployerConfig deployerConfig = DeployerConfig.defaults();
    private Boolean managementEnabled;
    private Integer managementPort;
    private Consumer<WsServerContainer> websocketConfigurer;

    private OwcServerBuilder() {
    }

    public static OwcServerBuilder create() {
        return new OwcServerBuilder();
    }

    /** 运行基目录（conf/apps/work/logs/temp 均相对此目录）。默认当前目录。 */
    public OwcServerBuilder baseDir(Path baseDir) {
        this.baseDir = Objects.requireNonNull(baseDir, "baseDir");
        return this;
    }

    /** 配置文件路径。默认 baseDir/conf/server.json（不存在时使用内置默认）。 */
    public OwcServerBuilder configFile(Path configFile) {
        this.configFile = Objects.requireNonNull(configFile, "configFile");
        return this;
    }

    /** HTTP 端口（0 = 随机端口，经 {@link OwcServer#port()} 读取实际端口）。默认 8080。 */
    public OwcServerBuilder port(int port) {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port must be in [0, 65535]: " + port);
        }
        this.port = port;
        this.portExplicit = true;
        return this;
    }

    /**
     * 自定义请求适配器（默认 {@code EchoRequestAdapter}，Phase 4 起默认 ContainerAdapter）。
     * 主要供测试与嵌入式场景使用。
     */
    public OwcServerBuilder adapter(RequestAdapter adapter) {
        this.adapter = adapter;
        return this;
    }

    /**
     * 配置一个 Servlet 应用（根上下文 ""）：通过标准 ServletContext 程序化注册 API
     * （addServlet/addFilter/addListener）声明 Servlet/Filter/Listener。
     * 配置在上下文初始化前应用；设置后连接器默认使用 ContainerAdapter 而非 Echo 适配器。
     */
    public OwcServerBuilder webapp(Consumer<ApplicationContextImpl> configurer) {
        return webapp("", configurer);
    }

    /** 配置一个带上下文路径（如 "/app"）的 Servlet 应用。 */
    public OwcServerBuilder webapp(String contextPath, Consumer<ApplicationContextImpl> configurer) {
        this.contextPath = contextPath == null ? "" : contextPath;
        this.webappConfigurer = Objects.requireNonNull(configurer, "configurer");
        return this;
    }

    /**
     * 配置 Context 级行为（错误页、欢迎文件等）：如 {@code ctx -> ctx.addErrorPage(404, "/errors/404")}。
     * 需与 {@link #webapp} 搭配使用。
     */
    public OwcServerBuilder context(Consumer<StandardContext> configurer) {
        this.contextConfigurer = Objects.requireNonNull(configurer, "configurer");
        return this;
    }

    /**
     * 启用应用部署目录（appBase）：启动时自动部署其中的 WAR / 展开目录，并轮询热部署
     * （新增 → 部署，变更 → 重载，删除 → 卸载）。相对路径以 {@link #baseDir} 为基准。
     */
    public OwcServerBuilder deploy(Path appBase) {
        this.deployDir = Objects.requireNonNull(appBase, "appBase");
        return this;
    }

    /** 启用默认部署目录 {@code baseDir/apps}（Phase 5 的标准部署目录）。 */
    public OwcServerBuilder deploy() {
        this.deployDir = Path.of("apps");
        return this;
    }

    /** 启用管理面（独立连接器，默认 127.0.0.1:9080 或配置 management.port）。 */
    public OwcServerBuilder management() {
        this.managementEnabled = true;
        return this;
    }

    /** 启用管理面并指定端口（0 = 随机端口，经 {@link OwcServer#management()} 读取实际端口）。 */
    public OwcServerBuilder management(int port) {
        this.managementEnabled = true;
        this.managementPort = port;
        return this;
    }

    /** 显式关闭管理面（覆盖配置）。 */
    public OwcServerBuilder managementDisabled() {
        this.managementEnabled = false;
        return this;
    }

    /**
     * 启用 WebSocket：注册 {@code @ServerEndpoint} 注解端点类或程序化 {@code ServerEndpointConfig}。
     * 例：{@code .websocket(ChatEndpoint.class)} 或 {@code .websocket(ws -> ws.addEndpoint(ChatEndpoint.class))}。
     */
    public OwcServerBuilder websocket(Consumer<WsServerContainer> configurer) {
        this.websocketConfigurer = Objects.requireNonNull(configurer, "configurer");
        return this;
    }

    /** 便捷：注册一个或多个 {@code @ServerEndpoint} 注解端点类。 */
    public OwcServerBuilder websocket(Class<?>... endpointClasses) {
        this.websocketConfigurer = ws -> {
            for (Class<?> endpointClass : endpointClasses) {
                try {
                    ws.addEndpoint(endpointClass);
                } catch (jakarta.websocket.DeploymentException e) {
                    throw new IllegalStateException("WebSocket endpoint registration failed: " + e.getMessage(), e);
                }
            }
        };
        return this;
    }

    /** 部署器配置（自动部署、扫描间隔、解压限制等）。 */
    public OwcServerBuilder deployerConfig(DeployerConfig config) {
        this.deployerConfig = Objects.requireNonNull(config, "config");
        return this;
    }

    /** 开发模式（dev 错误页/热重载等，Phase 4 起逐步生效）。默认 false。 */
    public OwcServerBuilder development(boolean development) {
        this.development = development;
        return this;
    }

    /** 统一调度器线程数（周期任务与超时清扫）。默认 2。 */
    public OwcServerBuilder schedulerThreads(int schedulerThreads) {
        if (schedulerThreads < 1) {
            throw new IllegalArgumentException("schedulerThreads must be >= 1: " + schedulerThreads);
        }
        this.schedulerThreads = schedulerThreads;
        return this;
    }

    /** 构建服务器（不启动）。 */
    public OwcServer build() {
        return new OwcServer(this);
    }

    /** 构建并完成 init()+start()（等价于嵌入式一键启动）。 */
    public OwcServer start() throws com.openweb.owc.core.lifecycle.LifecycleException {
        OwcServer server = build();
        server.init();
        server.start();
        return server;
    }

    Path baseDir() {
        return baseDir;
    }

    Path configFile() {
        return configFile;
    }

    int port() {
        return port;
    }

    boolean portExplicit() {
        return portExplicit;
    }

    RequestAdapter adapter() {
        return adapter;
    }

    String contextPath() {
        return contextPath;
    }

    Consumer<ApplicationContextImpl> webappConfigurer() {
        return webappConfigurer;
    }

    Consumer<StandardContext> contextConfigurer() {
        return contextConfigurer;
    }

    Path deployDir() {
        return deployDir;
    }

    DeployerConfig deployerConfig() {
        return deployerConfig;
    }

    Boolean managementEnabled() {
        return managementEnabled;
    }

    Integer managementPort() {
        return managementPort;
    }

    Consumer<WsServerContainer> websocketConfigurer() {
        return websocketConfigurer;
    }

    boolean development() {
        return development;
    }

    int schedulerThreads() {
        return schedulerThreads;
    }
}
