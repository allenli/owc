package com.openweb.owc.authentication;

import java.lang.reflect.Constructor;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.security.auth.Subject;
import javax.security.auth.callback.CallbackHandler;

import jakarta.security.auth.message.AuthException;
import jakarta.security.auth.message.MessageInfo;
import jakarta.security.auth.message.config.ServerAuthConfig;
import jakarta.security.auth.message.config.ServerAuthContext;
import jakarta.security.auth.message.module.ServerAuthModule;
import jakarta.servlet.ServletRequest;

/**
 * {@link ServerAuthConfig} 实现：由 {@link DefaultAuthConfigProvider} 为已注册的
 * {@link ServerAuthModule} 创建。
 *
 * <p>authContextID 编码 mandatory 标志（{@code "owc:mandatory=true|false"}），因此
 * {@code getAuthContext(id,...)} 能在初始化模块时给出准确的 request {@code MessagePolicy}
 * （规范：无保护消息时 {@code requestPolicy.isMandatory()} 必须为 false）。对任意
 * authContextID 都返回非空 {@link ServerAuthContext}（只要该 scope 配置了模块）。</p>
 *
 * <p><b>R7-SR3-01 生命周期</b>：按 {@code authContextID} 缓存已初始化的 {@link ServerAuthContext}，
 * 每个上下文只在首次 {@code getAuthContext} 时构造/初始化一次（并发用双检锁）。不同
 * {@code authContextID}（mandatory=true/false）必须使用<b>独立的 ServerAuthModule 实例</b>，
 * 否则同一模块的 {@code initialize} 会用两套 request policy 相互覆盖（共享字段竞态）。因此
 * {@link #moduleFactoryFor(ServerAuthModule)} 对首个上下文使用注册时的原始实例，其余上下文用
 * 模块类的 public 无参构造器（JASPIC 规范要求）新建实例；构造器不可用时退回共享实例并告警（残余竞态，
 * 仅影响不合规模块）。同一 {@code authContextID} 内的并发请求共享同一模块实例（与 Tomcat
 * {@code SimpleServerAuthConfig} 一致的容器生命周期模型）；每请求 CallbackHandler 由稳定的
 * {@link AuthCallbackRouter} 代理路由，{@code MessageInfo} 由 {@link MessageInfoRouter} 代理路由。</p>
 */
public final class ServerAuthConfigImpl implements ServerAuthConfig {

    private static final String ID_PREFIX = "owc:mandatory=";
    private static final Logger LOG = Logger.getLogger(ServerAuthConfigImpl.class.getName());

    private final String messageLayer;
    private final String appContext;
    private final ServerAuthModule module;
    private final Supplier<ServerAuthModule> moduleFactory;
    private final Map<String, Object> options;
    private final CallbackHandler handler;
    private final boolean protectedScope;
    /** authContextID → 已初始化的 ServerAuthContext（每 ID 只 initialize 一次）。 */
    private final ConcurrentHashMap<String, ServerAuthContext> contexts = new ConcurrentHashMap<>();
    private final Object contextLock = new Object();

    public ServerAuthConfigImpl(String messageLayer, String appContext, ServerAuthModule module,
                                Map<String, Object> options, CallbackHandler handler) {
        this(messageLayer, appContext, module, options, handler, true);
    }

    public ServerAuthConfigImpl(String messageLayer, String appContext, ServerAuthModule module,
                                Map<String, Object> options, CallbackHandler handler, boolean protectedScope) {
        this(messageLayer, appContext, module, moduleFactoryFor(module), options, handler, protectedScope);
    }

    ServerAuthConfigImpl(String messageLayer, String appContext, ServerAuthModule module,
                         Supplier<ServerAuthModule> moduleFactory, Map<String, Object> options,
                         CallbackHandler handler, boolean protectedScope) {
        this.messageLayer = messageLayer;
        this.appContext = appContext;
        this.module = module;
        this.moduleFactory = moduleFactory;
        this.options = options == null ? Map.of() : new java.util.LinkedHashMap<>(options);
        this.handler = handler;
        this.protectedScope = protectedScope;
    }

    /**
     * 每 ServerAuthContext 一个模块实例的工厂：首个 {@code get()} 返回注册时的原始实例（保持
     * {@code registerServerAuthModule} 的实例语义/应用注入状态），其后为每个上下文新建同类型实例
     * （规范要求 ServerAuthModule 有 public 无参构造器）。不可实例化时退回原实例并 WARN（残余竞态）。
     */
    static Supplier<ServerAuthModule> moduleFactoryFor(ServerAuthModule module) {
        if (module == null) {
            return () -> null;
        }
        AtomicBoolean originalClaimed = new AtomicBoolean();
        return () -> {
            if (originalClaimed.compareAndSet(false, true)) {
                return module;
            }
            return newModuleInstance(module);
        };
    }

    private static ServerAuthModule newModuleInstance(ServerAuthModule module) {
        try {
            Constructor<?> ctor = module.getClass().getDeclaredConstructor();
            try {
                ctor.setAccessible(true);
            } catch (RuntimeException ignored) {
                // 依赖 public 构造器访问；失败时 newInstance 会抛 IllegalAccessException 并走 fallback。
            }
            return (ServerAuthModule) ctor.newInstance();
        } catch (Exception | LinkageError e) {
            LOG.log(Level.WARNING, "Unable to instantiate a per-context ServerAuthModule copy of "
                    + module.getClass().getName() + "; reusing the shared instance (authContextID policies may race): "
                    + e, e);
            return module;
        }
    }

    @Override
    public String getMessageLayer() {
        return messageLayer;
    }

    @Override
    public String getAppContext() {
        return appContext;
    }

    @Override
    public String getAuthContextID(MessageInfo messageInfo) {
        if (messageInfo == null) {
            throw new IllegalArgumentException("messageInfo is null");
        }
        Object request = messageInfo.getRequestMessage();
        if (request != null && !(request instanceof ServletRequest)) {
            throw new IllegalArgumentException(
                    "Incompatible request message type for HttpServlet layer: " + request.getClass().getName());
        }
        boolean mandatory = isMandatory(messageInfo);
        return ID_PREFIX + mandatory;
    }

    /** 从 MessageInfo map 读取 mandatory（仅当值为 true 的字符串/布尔时 true）。 */
    public static boolean isMandatory(MessageInfo messageInfo) {
        Object raw = messageInfo.getMap().get(JaspicConstants.KEY_IS_MANDATORY);
        if (raw == null) {
            return false;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(String.valueOf(raw));
    }

    @Override
    public ServerAuthContext getAuthContext(String authContextID, Subject clientSubject,
                                            Map<String, Object> properties) throws AuthException {
        if (module == null) {
            return null;
        }
        String cacheKey = authContextID == null ? "\u0000null" : authContextID;
        ServerAuthContext cached = contexts.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        synchronized (contextLock) {
            cached = contexts.get(cacheKey);
            if (cached != null) {
                return cached;
            }
            boolean mandatory = false;
            if (authContextID == null) {
                mandatory = protectedScope;
            } else if (authContextID.startsWith(ID_PREFIX)) {
                mandatory = Boolean.parseBoolean(authContextID.substring(ID_PREFIX.length()));
            } else {
                // 任意 authContextID 仍返回非空上下文（规范/评估要求）；默认按受保护处理（安全侧）。
                mandatory = true;
            }
            ServerAuthModule contextModule = moduleFactory == null ? module : moduleFactory.get();
            if (contextModule == null) {
                return null;
            }
            ServerAuthContext created = new ServerAuthContextImpl(contextModule,
                    MessagePolicyFactory.requestPolicy(mandatory), MessagePolicyFactory.responsePolicy(),
                    handler, options);
            contexts.put(cacheKey, created);
            return created;
        }
    }

    @Override
    public void refresh() {
        // 丢弃已初始化的上下文：下一次 getAuthContext 重新 initialize（module 工厂继续为后续上下文用新实例）。
        contexts.clear();
    }

    @Override
    public boolean isProtected() {
        return protectedScope;
    }

    public ServerAuthModule module() {
        return module;
    }
}
