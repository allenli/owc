package com.openweb.owc.authentication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.security.Principal;
import java.security.Security;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import javax.security.auth.Subject;
import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import jakarta.security.auth.message.AuthException;
import jakarta.security.auth.message.AuthStatus;
import jakarta.security.auth.message.MessageInfo;
import jakarta.security.auth.message.MessagePolicy;
import jakarta.security.auth.message.callback.CallerPrincipalCallback;
import jakarta.security.auth.message.callback.GroupPrincipalCallback;
import jakarta.security.auth.message.config.AuthConfigFactory;
import jakarta.security.auth.message.config.AuthConfigProvider;
import jakarta.security.auth.message.config.ClientAuthConfig;
import jakarta.security.auth.message.config.RegistrationListener;
import jakarta.security.auth.message.config.ServerAuthConfig;
import jakarta.security.auth.message.config.ServerAuthContext;
import jakarta.security.auth.message.module.ServerAuthModule;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import com.openweb.owc.servlet.security.RealmPrincipal;

/**
 * P0 工厂/Provider/Config/Context/MessageInfo/CallbackHandler 单元测试（自建对齐；非 TCK）。
 */
class AuthConfigFactoryTest {

    private AuthConfigFactoryImpl factory;

    @BeforeEach
    void setUp() {
        AuthConfigFactory.setFactory(null);
        Security.setProperty(AuthConfigFactory.DEFAULT_FACTORY_SECURITY_PROPERTY, AuthConfigFactoryImpl.class.getName());
        factory = new AuthConfigFactoryImpl();
        AuthConfigFactory.setFactory(factory);
    }

    @AfterEach
    void tearDown() {
        factory.clearAllRegistrations();
        AuthConfigFactory.setFactory(null);
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    static final class Provider implements AuthConfigProvider {
        final String name;
        final Map<String, String> props;
        final AuthConfigFactory ctorFactory;

        Provider(String name) {
            this(name, null, null);
        }

        Provider(String name, Map<String, String> props, AuthConfigFactory ctorFactory) {
            this.name = name;
            this.props = props;
            this.ctorFactory = ctorFactory;
        }

        @Override
        public ServerAuthConfig getServerAuthConfig(String layer, String appContext, CallbackHandler handler) {
            return null;
        }

        @Override
        public ClientAuthConfig getClientAuthConfig(String layer, String appContext, CallbackHandler handler) {
            return null;
        }

        @Override
        public void refresh() {
        }

        @Override
        public String toString() {
            return "Provider[" + name + "]";
        }
    }

    /** 供 registerConfigProvider(className, props,...) 反射实例化：规范要求 (Map, AuthConfigFactory) 构造器。 */
    public static final class ClassNameProvider implements AuthConfigProvider {
        static volatile Map<String, String> lastProps;
        static volatile AuthConfigFactory lastFactory;

        public ClassNameProvider(Map<String, String> props, AuthConfigFactory factory) {
            lastProps = props;
            lastFactory = factory;
        }

        @Override
        public ServerAuthConfig getServerAuthConfig(String layer, String appContext, CallbackHandler handler) {
            return null;
        }

        @Override
        public ClientAuthConfig getClientAuthConfig(String layer, String appContext, CallbackHandler handler) {
            return null;
        }

        @Override
        public void refresh() {
        }
    }

    /** 不带 (Map, AuthConfigFactory) 构造器的 provider：应退回无参构造器。 */
    public static final class NoArgProvider implements AuthConfigProvider {
        public NoArgProvider() {
        }

        @Override
        public ServerAuthConfig getServerAuthConfig(String layer, String appContext, CallbackHandler handler) {
            return null;
        }

        @Override
        public ClientAuthConfig getClientAuthConfig(String layer, String appContext, CallbackHandler handler) {
            return null;
        }

        @Override
        public void refresh() {
        }
    }

    static final class RecordingModule implements ServerAuthModule {
        volatile CallbackHandler handler;
        volatile MessagePolicy requestPolicy;
        volatile MessagePolicy responsePolicy;
        volatile Map<String, Object> options;
        final AtomicInteger initialized = new AtomicInteger();
        final AtomicInteger validated = new AtomicInteger();
        final AtomicInteger secured = new AtomicInteger();
        final AtomicInteger cleaned = new AtomicInteger();
        volatile String callerName;
        volatile String[] groups;

        @Override
        public void initialize(MessagePolicy requestPolicy, MessagePolicy responsePolicy, CallbackHandler handler,
                               Map<String, Object> options) throws AuthException {
            this.handler = handler;
            this.requestPolicy = requestPolicy;
            this.responsePolicy = responsePolicy;
            this.options = options;
            initialized.incrementAndGet();
        }

        @Override
        public AuthStatus validateRequest(MessageInfo messageInfo, Subject clientSubject, Subject serviceSubject)
                throws AuthException {
            validated.incrementAndGet();
            try {
                handler.handle(new Callback[] {
                        new CallerPrincipalCallback(clientSubject, new RealmPrincipal("alice")),
                        new GroupPrincipalCallback(clientSubject, new String[] { "architect" }) });
            } catch (Exception e) {
                throw new AuthException("callback failed", e);
            }
            return AuthStatus.SUCCESS;
        }

        @Override
        public AuthStatus secureResponse(MessageInfo messageInfo, Subject serviceSubject) {
            secured.incrementAndGet();
            return AuthStatus.SEND_SUCCESS;
        }

        @Override
        public void cleanSubject(MessageInfo messageInfo, Subject subject) {
            cleaned.incrementAndGet();
        }

        @Override
        public Class<?>[] getSupportedMessageTypes() {
            return new Class<?>[] { HttpServletRequest.class, HttpServletResponse.class };
        }
    }

    private static ServletContext fakeContext(String host, String contextPath) {
        Map<String, Object> attrs = new ConcurrentHashMap<>();
        return (ServletContext) Proxy.newProxyInstance(AuthConfigFactoryTest.class.getClassLoader(),
                new Class<?>[] { ServletContext.class }, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getVirtualServerName":
                            return host;
                        case "getContextPath":
                            return contextPath;
                        case "setAttribute":
                            if (args[1] == null) {
                                attrs.remove((String) args[0]);
                            } else {
                                attrs.put((String) args[0], args[1]);
                            }
                            return null;
                        case "getAttribute":
                            return attrs.get((String) args[0]);
                        case "toString":
                            return "FakeServletContext[" + host + " " + contextPath + "]";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    private static MessageInfoImpl messageInfo(boolean mandatory) {
        HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
                AuthConfigFactoryTest.class.getClassLoader(), new Class<?>[] { HttpServletRequest.class },
                (p, m, a) -> {
                    if ("toString".equals(m.getName())) {
                        return "fake-request";
                    }
                    if ("hashCode".equals(m.getName())) {
                        return System.identityHashCode(p);
                    }
                    if ("equals".equals(m.getName())) {
                        return p == a[0];
                    }
                    return null;
                });
        HttpServletResponse resp = (HttpServletResponse) Proxy.newProxyInstance(
                AuthConfigFactoryTest.class.getClassLoader(), new Class<?>[] { HttpServletResponse.class },
                (p, m, a) -> {
                    if ("toString".equals(m.getName())) {
                        return "fake-response";
                    }
                    if ("hashCode".equals(m.getName())) {
                        return System.identityHashCode(p);
                    }
                    if ("equals".equals(m.getName())) {
                        return p == a[0];
                    }
                    return null;
                });
        MessageInfoImpl mi = new MessageInfoImpl(req, resp);
        if (mandatory) {
            mi.getMap().put(JaspicConstants.KEY_IS_MANDATORY, "true");
        }
        return mi;
    }

    // ------------------------------------------------------------------
    // getFactory / installDefaultFactory / setFactory
    // ------------------------------------------------------------------

    @Test
    void installDefaultFactorySetsSingletonAndSecurityProperty() {
        AuthConfigFactory.setFactory(null);
        Security.setProperty(AuthConfigFactory.DEFAULT_FACTORY_SECURITY_PROPERTY, "");
        AuthConfigFactoryImpl.installDefaultFactory();
        AuthConfigFactory installed = AuthConfigFactory.getFactory();
        assertThat(installed).isInstanceOf(AuthConfigFactoryImpl.class);
        assertThat(Security.getProperty(AuthConfigFactory.DEFAULT_FACTORY_SECURITY_PROPERTY))
                .isEqualTo(AuthConfigFactoryImpl.class.getName());
        // 已由应用 setFactory 指定工厂时，不覆盖。
        AuthConfigFactory custom = new AuthConfigFactoryImpl();
        AuthConfigFactory.setFactory(custom);
        AuthConfigFactoryImpl.installDefaultFactory();
        assertThat(AuthConfigFactory.getFactory()).isSameAs(custom);
        Security.setProperty(AuthConfigFactory.DEFAULT_FACTORY_SECURITY_PROPERTY, AuthConfigFactoryImpl.class.getName());
    }

    // ------------------------------------------------------------------
    // registerConfigProvider / getConfigProvider / registration context
    // ------------------------------------------------------------------

    @Test
    void registerAndQueryProviderWithRegistrationContext() {
        Provider p = new Provider("p");
        String id = factory.registerConfigProvider(p, "HttpServlet", "localhost /app", "desc-1");
        assertThat(id).isNotBlank();
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /app", null)).isSameAs(p);
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /other", null)).isNull();
        assertThat(factory.getConfigProvider("Other", "localhost /app", null)).isNull();
        assertThat(factory.getRegistrationIDs(null)).containsExactly(id);
        assertThat(factory.getRegistrationIDs(p)).containsExactly(id);
        assertThat(factory.getRegistrationIDs(new Provider("other"))).isEmpty();

        AuthConfigFactory.RegistrationContext rc = factory.getRegistrationContext(id);
        assertThat(rc).isNotNull();
        assertThat(rc.getMessageLayer()).isEqualTo("HttpServlet");
        assertThat(rc.getAppContext()).isEqualTo("localhost /app");
        assertThat(rc.getDescription()).isEqualTo("desc-1");
        assertThat(rc.isPersistent()).isFalse();
        assertThat(factory.getRegistrationContext("nope")).isNull();
    }

    @Test
    void replacementKeepsRegistrationIdAndNotifiesListener() {
        Provider p1 = new Provider("p1");
        Provider p2 = new Provider("p2");
        String id = factory.registerConfigProvider(p1, "HttpServlet", "localhost /app", "first");
        List<String> notified = new ArrayList<>();
        RegistrationListener listener = (layer, app) -> notified.add(layer + "|" + app);
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /app", listener)).isSameAs(p1);

        String id2 = factory.registerConfigProvider(p2, "HttpServlet", "localhost /app", "second");
        assertThat(id2).isEqualTo(id);
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /app", null)).isSameAs(p2);
        assertThat(factory.getRegistrationContext(id).getDescription()).isEqualTo("second");
        assertThat(notified).containsExactly("HttpServlet|localhost /app");
        assertThat(factory.getRegistrationIDs(null)).containsExactly(id);
        assertThat(factory.getRegistrationIDs(p1)).isEmpty();
        assertThat(factory.getRegistrationIDs(p2)).containsExactly(id);
    }

    @Test
    void bestMatchPrefersExactThenAppThenLayerThenWildcard() {
        Provider wild = new Provider("wild");
        Provider layerOnly = new Provider("layerOnly");
        Provider appOnly = new Provider("appOnly");
        factory.registerConfigProvider(wild, null, null, "wild");
        factory.registerConfigProvider(layerOnly, "HttpServlet", null, "layer-only");
        factory.registerConfigProvider(appOnly, null, "localhost /app", "app-only");

        // 规范优先级（AuthConfigFactory.getConfigProvider Javadoc）：exact > (null layer, exact app)
        // > (exact layer, null app) > (null, null)。此前实现给 layer 2 分、appContext 1 分，导致
        // layer-only 压过 app-only（违反规则 2 先于规则 3）。
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /app", null))
                .isSameAs(appOnly);

        Provider exact = new Provider("exact");
        factory.registerConfigProvider(exact, "HttpServlet", "localhost /app", "exact");

        assertThat(factory.getConfigProvider("HttpServlet", "localhost /app", null)).isSameAs(exact);
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /other", null)).isSameAs(layerOnly);
        assertThat(factory.getConfigProvider("Soap", "localhost /app", null)).isSameAs(appOnly);
        assertThat(factory.getConfigProvider("Soap", "localhost /other", null)).isSameAs(wild);
        assertThat(factory.getRegistrationIDs(null)).hasSize(4);
    }

    @Test
    void listenerIsAttachedWhenNoRegistrationMatchesAndNotifiedOnLaterRegister() {
        List<String> notified = new ArrayList<>();
        RegistrationListener listener = (layer, app) -> notified.add(layer + "|" + app);
        // 规范：getConfigProvider 返回 null 时 listener 仍被挂接（等后续匹配注册出现时通知）。
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /app", listener)).isNull();
        // 容器在无 provider 时对每个请求都传同一 listener 实例：不得重复登记/重复通知（防按请求增长）。
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /app", listener)).isNull();
        assertThat(notified).isEmpty();

        Provider p = new Provider("late");
        String id = factory.registerConfigProvider(p, "HttpServlet", "localhost /app", "late");
        assertThat(notified).containsExactly("HttpServlet|localhost /app");
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /app", null)).isSameAs(p);

        // 转挂后与普通 listener 一致：替换该注册仍会通知。
        notified.clear();
        String id2 = factory.registerConfigProvider(new Provider("late2"), "HttpServlet", "localhost /app", "late2");
        assertThat(id2).isEqualTo(id);
        assertThat(notified).containsExactly("HttpServlet|localhost /app");

        // detachListener 后不再通知。
        notified.clear();
        assertThat(factory.detachListener(listener, "HttpServlet", "localhost /app")).containsExactly(id);
        factory.registerConfigProvider(new Provider("late3"), "HttpServlet", "localhost /app", "late3");
        assertThat(notified).isEmpty();
    }

    @Test
    void detachListenerRemovesPendingListenerBeforeRegistrationExists() {
        List<String> notified = new ArrayList<>();
        RegistrationListener listener = (layer, app) -> notified.add(layer + "|" + app);
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /pending", listener)).isNull();
        assertThat(factory.detachListener(listener, "HttpServlet", "localhost /pending")).isEmpty();

        factory.registerConfigProvider(new Provider("p"), "HttpServlet", "localhost /pending", "p");
        assertThat(notified).isEmpty();
    }

    @Test
    void nullProviderMasksBroaderRegistrationAndListenerIsStillAttached() {
        Provider base = new Provider("base");
        factory.registerConfigProvider(base, "HttpServlet", null, "base");
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /app", null)).isSameAs(base);

        String maskId = factory.registerConfigProvider((AuthConfigProvider) null, "HttpServlet", "localhost /app", "mask");
        List<String> notified = new ArrayList<>();
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /app",
                (layer, app) -> notified.add(layer + "|" + app))).isNull();
        assertThat(factory.removeRegistration(maskId)).isTrue();
        assertThat(notified).containsExactly("HttpServlet|localhost /app");
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /app", null)).isSameAs(base);
    }

    @Test
    void detachListenerRemovesFromMatchingRegistrationsAndRefreshNotifies() {
        Provider p = new Provider("p");
        String id = factory.registerConfigProvider(p, "HttpServlet", "localhost /app", "p");
        List<String> notified = new ArrayList<>();
        RegistrationListener listener = (layer, app) -> notified.add(layer + "|" + app);
        factory.getConfigProvider("HttpServlet", "localhost /app", listener);
        factory.refresh();
        assertThat(notified).containsExactly("HttpServlet|localhost /app");
        notified.clear();
        assertThat(factory.detachListener(listener, "HttpServlet", "localhost /app")).containsExactly(id);
        factory.refresh();
        assertThat(notified).isEmpty();
        assertThat(factory.detachListener(listener, "HttpServlet", "localhost /app")).isEmpty();
    }

    @Test
    void removeRegistrationUnknownIdReturnsFalse() {
        assertThat(factory.removeRegistration("does-not-exist")).isFalse();
        assertThat(factory.removeRegistration(null)).isFalse();
    }

    @Test
    void registerConfigProviderByClassNameUsesMapFactoryConstructor() {
        Map<String, String> props = new LinkedHashMap<>();
        props.put("k1", "v1");
        props.put("k2", "v2");
        ClassNameProvider.lastProps = null;
        ClassNameProvider.lastFactory = new AuthConfigFactoryImpl();
        String id = factory.registerConfigProvider(ClassNameProvider.class.getName(), props,
                "HttpServlet", "localhost /app", "by-class");
        AuthConfigProvider p = factory.getConfigProvider("HttpServlet", "localhost /app", null);
        assertThat(p).isInstanceOf(ClassNameProvider.class);
        assertThat(ClassNameProvider.lastProps).containsEntry("k1", "v1").containsEntry("k2", "v2");
        // 规范：class-name 注册构造 provider 时 factory 参数必须为 null。
        assertThat(ClassNameProvider.lastFactory).isNull();
        assertThat(factory.getRegistrationContext(id).getDescription()).isEqualTo("by-class");
        // 无 (Map, AuthConfigFactory) 构造器 → 回退无参构造器。
        assertThat(factory.registerConfigProvider(NoArgProvider.class.getName(), null,
                "HttpServlet", "localhost /noarg", "noarg")).isNotBlank();
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /noarg", null))
                .isInstanceOf(NoArgProvider.class);
    }

    @Test
    void registerConfigProviderUnknownClassThrowsSecurityException() {
        assertThatThrownBy(() -> factory.registerConfigProvider("no.such.Provider", null,
                "HttpServlet", "localhost /x", "bad")).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> factory.registerConfigProvider("java.lang.String", null,
                "HttpServlet", "localhost /x", "bad")).isInstanceOf(SecurityException.class);
    }

    // ------------------------------------------------------------------
    // registerServerAuthModule / ServerAuthConfig / ServerAuthContext
    // ------------------------------------------------------------------

    @Test
    void registerServerAuthModuleWiresContextAppIdAndServerAuthConfig() throws Exception {
        ServletContext context = fakeContext("localhost", "/app");
        RecordingModule module = new RecordingModule();
        String id = factory.registerServerAuthModule(module, context);
        assertThat(id).isNotBlank();
        assertThat(context.getAttribute(JaspicConstants.SERVLET_CONTEXT_REGISTRATION_ID)).isEqualTo(id);
        assertThat(JaspicConstants.appContextID(context)).isEqualTo("localhost /app");

        AuthConfigProvider provider = factory.getConfigProvider("HttpServlet", "localhost /app", null);
        assertThat(provider).isInstanceOf(DefaultAuthConfigProvider.class);
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /elsewhere", null)).isNull();
        assertThat(factory.getConfigProvider("Other", "localhost /app", null)).isNull();

        List<String> notifications = new ArrayList<>();
        factory.getConfigProvider("HttpServlet", "localhost /app", (l, a) -> notifications.add(l + "|" + a));
        MessageInfoImpl required = messageInfo(true);
        AuthCallbackHandler callbacks = new AuthCallbackHandler(null, null);
        ServerAuthConfig config = provider.getServerAuthConfig("HttpServlet", "localhost /app", callbacks);
        assertThat(config).isNotNull();
        assertThat(config.getMessageLayer()).isEqualTo("HttpServlet");
        assertThat(config.getAppContext()).isEqualTo("localhost /app");
        assertThat(config.isProtected()).isTrue();
        String contextId = config.getAuthContextID(required);
        assertThat(contextId).isEqualTo("owc:mandatory=true");

        ServerAuthContext ctx = config.getAuthContext(contextId, new Subject(), Map.of());
        assertThat(ctx).isNotNull();
        assertThat(module.initialized.get()).isEqualTo(1);
        assertThat(module.requestPolicy.isMandatory()).isTrue();
        assertThat(module.responsePolicy).isNotNull();
        assertThat(module.handler).isSameAs(callbacks);
        assertThat(module.options).isNotNull();

        AuthStatus status = ctx.validateRequest(required, new Subject(), null);
        assertThat(status).isEqualTo(AuthStatus.SUCCESS);
        assertThat(module.validated.get()).isEqualTo(1);
        assertThat(callbacks.callerPrincipal()).isInstanceOf(RealmPrincipal.class);
        assertThat(callbacks.callerName()).isEqualTo("alice");
        assertThat(callbacks.groups()).containsExactly("architect");
        assertThat(ctx.secureResponse(required, null)).isEqualTo(AuthStatus.SEND_SUCCESS);
        assertThat(module.secured.get()).isEqualTo(1);
        ctx.cleanSubject(required, new Subject());
        assertThat(module.cleaned.get()).isEqualTo(1);

        // 公开资源：message policy mandatory=false（id 由 MessageInfo map 决定）。
        MessageInfoImpl optional = messageInfo(false);
        String optionalId = config.getAuthContextID(optional);
        assertThat(optionalId).isEqualTo("owc:mandatory=false");
        ServerAuthContext optionalCtx = config.getAuthContext(optionalId, null, null);
        assertThat(optionalCtx).isNotNull();
        // R7-SR3-01：每 authContextID 使用独立 module 实例（原实例保留给首个上下文；其余按 public 无参
        // 构造器新建）→ mandatory=false 的 policy 不会覆盖原实例的 mandatory=true；同一 id 再次获取返回
        // 同一已初始化上下文，initialize 只执行一次（每 ServerAuthContext 一次）。
        assertThat(optionalCtx).isNotSameAs(ctx);
        ServerAuthModule optionalModule = ((ServerAuthContextImpl) optionalCtx).module();
        assertThat(optionalModule).isNotSameAs(module);
        assertThat(optionalModule).isInstanceOf(RecordingModule.class);
        assertThat(((RecordingModule) optionalModule).requestPolicy.isMandatory()).isFalse();
        assertThat(module.requestPolicy.isMandatory()).as("first context module policy untouched").isTrue();
        assertThat(config.getAuthContext(contextId, null, null)).isSameAs(ctx);
        assertThat(config.getAuthContext(optionalId, null, null)).isSameAs(optionalCtx);
        assertThat(module.initialized.get()).isEqualTo(1);
        assertThat(((RecordingModule) optionalModule).initialized.get()).isEqualTo(1);
        // refresh() 丢弃已初始化上下文：下一次 getAuthContext 重新构造/初始化，之后再次命中新缓存。
        config.refresh();
        ServerAuthContext refreshed = config.getAuthContext(contextId, null, null);
        assertThat(refreshed).isNotSameAs(ctx);
        assertThat(config.getAuthContext(contextId, null, null)).isSameAs(refreshed);
        // 任意 authContextID 仍返回非空 ServerAuthContext。
        assertThat(config.getAuthContext("whatever", null, null)).isNotNull();

        // removeServerAuthModule 移除注册并清理 ServletContext 属性；listener 被通知。
        factory.removeServerAuthModule(context);
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /app", null)).isNull();
        assertThat(context.getAttribute(JaspicConstants.SERVLET_CONTEXT_REGISTRATION_ID)).isNull();
        assertThat(factory.getRegistrationIDs(null)).isEmpty();
        assertThat(notifications).containsExactly("HttpServlet|localhost /app");
    }

    @Test
    void registerServerAuthModuleRequiresServletContext() {
        RecordingModule module = new RecordingModule();
        assertThatThrownBy(() -> factory.registerServerAuthModule(module, "not-a-context"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> factory.registerServerAuthModule(null, fakeContext("localhost", "/x")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void removeServerAuthModuleByRegistrationIdHasSameEffect() {
        ServletContext context = fakeContext("localhost", "/byid");
        String id = factory.registerServerAuthModule(new RecordingModule(), context);
        assertThat(factory.removeRegistration(id)).isTrue();
        assertThat(context.getAttribute(JaspicConstants.SERVLET_CONTEXT_REGISTRATION_ID)).isNull();
        assertThat(factory.getConfigProvider("HttpServlet", "localhost /byid", null)).isNull();
    }

    // ------------------------------------------------------------------
    // MessageInfo / MessagePolicy / CallbackHandler 单元
    // ------------------------------------------------------------------

    @Test
    void messageInfoKeepsWrappersAndMutableMap() {
        HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { HttpServletRequest.class }, (p, m, a) -> null);
        HttpServletResponse resp = (HttpServletResponse) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { HttpServletResponse.class }, (p, m, a) -> null);
        MessageInfoImpl mi = new MessageInfoImpl(req, resp);
        assertThat(mi.getRequestMessage()).isSameAs(req);
        assertThat(mi.getResponseMessage()).isSameAs(resp);
        mi.getMap().put(JaspicConstants.KEY_AUTH_TYPE, "X");
        assertThat(mi.getMap()).containsEntry("jakarta.servlet.http.authType", "X");
        assertThatThrownBy(() -> mi.setRequestMessage("wrong-type")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> mi.setResponseMessage("wrong-type")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void messagePolicyFactoryProducesRealTargetsAndMandatoryFlag() {
        MessageInfoImpl mi = messageInfo(false);
        MessagePolicy required = MessagePolicyFactory.requestPolicy(true);
        assertThat(required.isMandatory()).isTrue();
        assertThat(required.getTargetPolicies()).hasSize(1);
        MessagePolicy.TargetPolicy tp = required.getTargetPolicies()[0];
        assertThat(tp.getProtectionPolicy().getID()).isEqualTo(MessagePolicy.ProtectionPolicy.AUTHENTICATE_SENDER);
        MessagePolicy.Target target = tp.getTargets()[0];
        assertThat(target.get(mi)).isSameAs(mi.getRequestMessage());
        HttpServletRequest replacement = (HttpServletRequest) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { HttpServletRequest.class }, (p, m, a) -> null);
        target.put(mi, replacement);
        assertThat(mi.getRequestMessage()).isSameAs(replacement);
        target.remove(mi);
        assertThat(mi.getRequestMessage()).isNull();

        MessagePolicy optional = MessagePolicyFactory.requestPolicy(false);
        assertThat(optional.isMandatory()).isFalse();
        MessagePolicy response = MessagePolicyFactory.responsePolicy();
        assertThat(response.isMandatory()).isFalse();
        assertThat(response.getTargetPolicies()[0].getTargets()[0].get(
                new MessageInfoImpl(replacement, messageInfo(false).getResponseMessage())))
                .isNotNull();
    }

    @Test
    void callbackHandlerSupportsCallerGroupPasswordAndRejectsUnsupported() throws Exception {
        RecordingPasswordValidator validator = new RecordingPasswordValidator();
        AuthCallbackHandler handler = new AuthCallbackHandler(validator, null);
        Subject subject = new Subject();
        handler.handle(new Callback[] {
                new CallerPrincipalCallback(subject, "bob"),
                new GroupPrincipalCallback(subject, new String[] { "g1", "g2" }),
                new jakarta.security.auth.message.callback.PasswordValidationCallback(subject, "bob", "secret".toCharArray()) });
        assertThat(handler.callerName()).isEqualTo("bob");
        // 单一 canonical name principal：回调路径与容器认证路径使用同一 RealmPrincipal 类型且相等。
        assertThat(handler.callerPrincipal()).isInstanceOf(RealmPrincipal.class);
        assertThat(handler.callerPrincipal()).isEqualTo(new RealmPrincipal("bob"));
        assertThat(handler.groups()).containsExactly("g1", "g2");
        assertThat(validator.lastUser).isEqualTo("bob");
        assertThat(validator.lastPassword).isEqualTo("secret");

        // 自定义 Principal 原样保留
        MyPrincipal custom = new MyPrincipal("carol");
        handler.reset();
        handler.handle(new Callback[] { new CallerPrincipalCallback(subject, custom) });
        assertThat(handler.callerPrincipal()).isSameAs(custom);

        // 匿名（null principal / null name）
        handler.reset();
        handler.handle(new Callback[] { new CallerPrincipalCallback(subject, (Principal) null) });
        assertThat(handler.anonymous()).isTrue();
        assertThat(handler.callerPrincipal()).isNull();

        // 未配置/无证书链 → CertStoreCallback 明确 Unsupported；不支持的类型也明确抛出。
        handler.reset();
        assertThatThrownBy(() -> handler.handle(new Callback[] {
                new jakarta.security.auth.message.callback.CertStoreCallback() }))
                .isInstanceOf(javax.security.auth.callback.UnsupportedCallbackException.class);
        assertThatThrownBy(() -> handler.handle(new Callback[] {
                new jakarta.security.auth.message.callback.TrustStoreCallback() }))
                .isInstanceOf(javax.security.auth.callback.UnsupportedCallbackException.class);
        assertThatThrownBy(() -> handler.handle(new Callback[] {
                new jakarta.security.auth.message.callback.SecretKeyCallback(null) }))
                .isInstanceOf(javax.security.auth.callback.UnsupportedCallbackException.class);
        assertThatThrownBy(() -> handler.handle(new Callback[] {
                new jakarta.security.auth.message.callback.PrivateKeyCallback(null) }))
                .isInstanceOf(javax.security.auth.callback.UnsupportedCallbackException.class);
        assertThatThrownBy(() -> handler.handle(new Callback[] { new javax.security.auth.callback.NameCallback("x") }))
                .isInstanceOf(javax.security.auth.callback.UnsupportedCallbackException.class);
    }

    static final class RecordingPasswordValidator implements PasswordValidator {
        volatile String lastUser;
        volatile String lastPassword;

        @Override
        public boolean validate(String username, char[] password) {
            lastUser = username;
            lastPassword = password == null ? null : new String(password);
            return "bob".equals(username) && "secret".equals(lastPassword);
        }
    }

    static final class MyPrincipal implements Principal {
        final String name;

        MyPrincipal(String name) {
            this.name = name;
        }

        @Override
        public String getName() {
            return name;
        }
    }
}
