package com.openweb.owc.authentication;

import java.lang.reflect.Constructor;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import javax.security.auth.callback.CallbackHandler;

import jakarta.security.auth.message.AuthException;
import jakarta.security.auth.message.config.AuthConfigFactory;
import jakarta.security.auth.message.config.AuthConfigProvider;
import jakarta.security.auth.message.config.ClientAuthConfig;
import jakarta.security.auth.message.config.ServerAuthConfig;
import jakarta.security.auth.message.module.ClientAuthModule;
import jakarta.security.auth.message.module.ServerAuthModule;

/**
 * OWC 的默认 {@link AuthConfigProvider}：包装一个已构造的 {@link ServerAuthModule} 实例
 * （{@code AuthConfigFactory.registerServerAuthModule} 的底层 provider），为其提供
 * {@link ServerAuthConfigImpl}/{@link ServerAuthContextImpl}。
 *
 * <p>也支持通过 class-name 注册：{@code DefaultAuthConfigProvider} 的
 * {@code (Map<String,String>, AuthConfigFactory)} 构造器会读取属性
 * {@code module.class}（或 {@code serverAuthModule.class}）并实例化模块。</p>
 *
 * <p>Servlet profile 不规定客户端消息层 → 未提供 {@link ClientAuthModule} 时
 * {@link #getClientAuthConfig} 返回 null（既有行为）；应用在 class-name 注册属性中给出
 * {@code clientAuthModule.class}（或直接构造带 client module 的 provider）时，返回
 * {@link ClientAuthConfigImpl}（通用 API/SPI 客户端运行时，不绑定 HTTP/Servlet）。</p>
 */
public final class DefaultAuthConfigProvider implements AuthConfigProvider {

    private final ServerAuthModule module;
    private final ClientAuthModule clientModule;
    private final Map<String, Object> options;
    private final String layer;
    private final String appContext;
    private final boolean protectedScope;
    /** 每 ServerAuthContext 独立模块实例的工厂（见 {@link ServerAuthConfigImpl#moduleFactoryFor}）。 */
    private final Supplier<ServerAuthModule> moduleFactory;
    /**
     * 仅缓存容器运行时（稳定 {@link AuthCallbackRouter} handler）的 {@link ServerAuthConfigImpl}：
     * 同一 provider 的 (layer, appContext) 复用同一 config → 其 {@code getAuthContext} 按
     * {@code authContextID} 缓存已初始化上下文（initialize 只一次）。直接 API 调用者传入实参
     * handler 时不进入缓存（每次新建 config，保持"该 handler 被用于回调"的 API 语义）。
     */
    private final ConcurrentHashMap<ConfigKey, ServerAuthConfigImpl> cachedServerConfigs =
            new ConcurrentHashMap<>();

    public DefaultAuthConfigProvider(ServerAuthModule module) {
        this(module, Map.of());
    }

    public DefaultAuthConfigProvider(ServerAuthModule module, Map<String, Object> options) {
        this(module, options, null, null, true);
    }

    public DefaultAuthConfigProvider(ServerAuthModule module, Map<String, Object> options,
                                     String layer, String appContext, boolean protectedScope) {
        this(module, null, options, layer, appContext, protectedScope);
    }

    /** 仅客户端消息层 provider（{@code getServerAuthConfig} 返回 null）。 */
    public DefaultAuthConfigProvider(ClientAuthModule clientModule) {
        this(clientModule, Map.of());
    }

    public DefaultAuthConfigProvider(ClientAuthModule clientModule, Map<String, Object> options) {
        this(null, clientModule, options, null, null, true);
    }

    /** 同时包装 server / client 模块的 provider（任一可为 null）。 */
    public DefaultAuthConfigProvider(ServerAuthModule module, ClientAuthModule clientModule,
                                     Map<String, Object> options, String layer, String appContext,
                                     boolean protectedScope) {
        this.module = module;
        this.clientModule = clientModule;
        this.options = options == null ? Map.of() : new LinkedHashMap<>(options);
        this.layer = layer;
        this.appContext = appContext;
        this.protectedScope = protectedScope;
        this.moduleFactory = ServerAuthConfigImpl.moduleFactoryFor(module);
    }

    /**
     * class-name 注册路径要求的 {@code (Map, AuthConfigFactory)} 构造器（规范要求实现该构造器）。
     * properties 中的 {@code module.class} / {@code serverAuthModule.class} 指定要包装的 SAM 类；
     * 其余属性原样作为模块 options。
     */
    @SuppressWarnings("unchecked")
    public DefaultAuthConfigProvider(Map<String, String> properties, AuthConfigFactory factory) {
        Map<String, String> props = properties == null ? Map.of() : properties;
        Map<String, Object> opts = new LinkedHashMap<>();
        opts.putAll(props);
        ServerAuthModule created = null;
        String moduleClass = props.get("module.class");
        if (moduleClass == null || moduleClass.isBlank()) {
            moduleClass = props.get("serverAuthModule.class");
        }
        if (moduleClass != null && !moduleClass.isBlank()) {
            created = instantiate(moduleClass, ServerAuthModule.class, "ServerAuthModule");
        }
        ClientAuthModule createdClient = null;
        String clientModuleClass = props.get("clientAuthModule.class");
        if (clientModuleClass != null && !clientModuleClass.isBlank()) {
            createdClient = instantiate(clientModuleClass, ClientAuthModule.class, "ClientAuthModule");
        }
        this.module = created;
        this.clientModule = createdClient;
        this.options = Map.copyOf(opts);
        this.layer = null;
        this.appContext = null;
        this.protectedScope = true;
        this.moduleFactory = ServerAuthConfigImpl.moduleFactoryFor(created);
    }

    private static <T> T instantiate(String className, Class<T> expected, String role) {
        try {
            Class<?> type = Class.forName(className, true, Thread.currentThread().getContextClassLoader());
            if (!expected.isAssignableFrom(type)) {
                throw new SecurityException("Class does not implement " + role + ": " + className);
            }
            return expected.cast(type.getDeclaredConstructor().newInstance());
        } catch (SecurityException e) {
            throw e;
        } catch (Exception e) {
            throw new SecurityException("Unable to instantiate " + role + " " + className + ": " + e, e);
        }
    }

    @Override
    public ServerAuthConfig getServerAuthConfig(String messageLayer, String appContextID, CallbackHandler handler)
            throws AuthException {
        if (module == null) {
            return null;
        }
        if (layer != null && !layer.equals(messageLayer)) {
            return null;
        }
        String effectiveLayer = layer != null ? layer : messageLayer;
        String effectiveApp = this.appContext != null ? this.appContext : appContextID;
        if (handler instanceof AuthCallbackRouter) {
            // JASPIC 容器运行时（JaspicSupport）：稳定 router handler → 复用 config/context（initialize 一次）。
            return cachedServerConfigs.computeIfAbsent(new ConfigKey(effectiveLayer, effectiveApp),
                    key -> new ServerAuthConfigImpl(effectiveLayer, effectiveApp, module, moduleFactory,
                            options, handler, protectedScope));
        }
        // 直接 API 调用者（具体 handler）：每次返回新 config（其内部仍按 authContextID 缓存 context）。
        return new ServerAuthConfigImpl(effectiveLayer, effectiveApp, module, moduleFactory,
                options, handler, protectedScope);
    }

    @Override
    public ClientAuthConfig getClientAuthConfig(String layer, String appContext, CallbackHandler handler)
            throws AuthException {
        // Servlet Container Profile 不规定客户端运行时；仅当 provider 明确包装了 ClientAuthModule 时提供
        // 通用客户端 API/SPI 运行时（不绑定 HTTP/Servlet 消息层）；否则保持既有 null 语义。
        if (clientModule == null) {
            return null;
        }
        if (this.layer != null && !this.layer.equals(layer)) {
            return null;
        }
        String effectiveLayer = this.layer != null ? this.layer : layer;
        String effectiveApp = this.appContext != null ? this.appContext : appContext;
        return new ClientAuthConfigImpl(effectiveLayer, effectiveApp, clientModule, options, handler, protectedScope);
    }

    @Override
    public void refresh() {
        // 已创建的缓存 config 也刷新（丢弃其已初始化上下文），再丢弃 config 缓存；下次重新初始化。
        for (ServerAuthConfigImpl config : cachedServerConfigs.values()) {
            config.refresh();
        }
        cachedServerConfigs.clear();
    }

    public ServerAuthModule module() {
        return module;
    }

    public ClientAuthModule clientModule() {
        return clientModule;
    }

    public Map<String, Object> options() {
        return options;
    }

    private record ConfigKey(String layer, String appContext) {
    }
}
