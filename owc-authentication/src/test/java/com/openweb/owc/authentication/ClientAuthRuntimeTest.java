package com.openweb.owc.authentication;

import static org.assertj.core.api.Assertions.assertThat;

import java.security.Principal;
import java.util.Map;

import javax.security.auth.Subject;
import javax.security.auth.callback.CallbackHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import jakarta.security.auth.message.AuthException;
import jakarta.security.auth.message.AuthStatus;
import jakarta.security.auth.message.MessageInfo;
import jakarta.security.auth.message.MessagePolicy;
import jakarta.security.auth.message.config.AuthConfigFactory;
import jakarta.security.auth.message.config.AuthConfigProvider;
import jakarta.security.auth.message.config.ClientAuthConfig;
import jakarta.security.auth.message.config.ClientAuthContext;
import jakarta.security.auth.message.module.ClientAuthModule;

import com.openweb.owc.servlet.security.RealmPrincipal;

/**
 * P2 补全：{@code ClientAuthConfig / ClientAuthContext / ClientAuthModule} 通用 API/SPI 客户端运行时。
 *
 * <p>Servlet Container Profile 不规定客户端消息层，故默认（仅 ServerAuthModule）保持
 * {@code getClientAuthConfig == null}；当 provider 明确包装 ClientAuthModule 时，注册→配置→上下文→
 * secureRequest/validateResponse/cleanSubject 的语义与 Server 侧对称（不绑定 HTTP/Servlet）。</p>
 */
class ClientAuthRuntimeTest {

    private AuthConfigFactoryImpl factory;

    @BeforeEach
    void setUp() {
        AuthConfigFactory.setFactory(null);
        factory = new AuthConfigFactoryImpl();
        AuthConfigFactory.setFactory(factory);
    }

    @AfterEach
    void tearDown() {
        factory.clearAllRegistrations();
        AuthConfigFactory.setFactory(null);
    }

    /** 可记录调用的 ClientAuthModule（public static + 无参构造 → 可由 class-name 注册实例化）。 */
    public static final class RecordingClientModule implements ClientAuthModule {
        MessagePolicy requestPolicy;
        MessagePolicy responsePolicy;
        CallbackHandler handler;
        Map<String, Object> options;
        int initialized;
        int secured;
        int validated;
        int cleaned;
        AuthStatus secureStatus = AuthStatus.SEND_SUCCESS;
        AuthStatus validateStatus = AuthStatus.SEND_SUCCESS;

        public RecordingClientModule() {
        }

        @Override
        public void initialize(MessagePolicy requestPolicy, MessagePolicy responsePolicy,
                               CallbackHandler handler, Map<String, Object> options) {
            this.initialized++;
            this.requestPolicy = requestPolicy;
            this.responsePolicy = responsePolicy;
            this.handler = handler;
            this.options = options;
        }

        @Override
        public AuthStatus secureRequest(MessageInfo messageInfo, Subject clientSubject) {
            secured++;
            return secureStatus;
        }

        @Override
        public AuthStatus validateResponse(MessageInfo messageInfo, Subject clientSubject, Subject serviceSubject) {
            validated++;
            return validateStatus;
        }

        @Override
        public void cleanSubject(MessageInfo messageInfo, Subject clientSubject) {
            cleaned++;
        }

        @Override
        public Class<?>[] getSupportedMessageTypes() {
            return new Class<?>[] { Object.class };
        }
    }

    @Test
    void clientAuthConfigAndContextDelegateToClientModule() throws Exception {
        RecordingClientModule module = new RecordingClientModule();
        module.secureStatus = AuthStatus.SEND_CONTINUE;
        module.validateStatus = AuthStatus.SEND_FAILURE;
        CallbackHandler handler = callbacks -> { };
        DefaultAuthConfigProvider provider = new DefaultAuthConfigProvider(module, Map.of("k", "v"));
        assertThat(provider.clientModule()).isSameAs(module);

        ClientAuthConfig config = provider.getClientAuthConfig("HTTP", "client-app", handler);
        assertThat(config).isNotNull();
        assertThat(config.getMessageLayer()).isEqualTo("HTTP");
        assertThat(config.getAppContext()).isEqualTo("client-app");
        assertThat(config.isProtected()).isTrue();

        MessageInfoImpl required = new MessageInfoImpl(null, null);
        required.getMap().put(JaspicConstants.KEY_IS_MANDATORY, Boolean.TRUE.toString());
        assertThat(config.getAuthContextID(required)).isEqualTo("owc:mandatory=true");

        ClientAuthContext ctx = config.getAuthContext("owc:mandatory=true", new Subject(), Map.of());
        assertThat(ctx).isInstanceOf(ClientAuthContextImpl.class);
        assertThat(module.initialized).isEqualTo(1);
        assertThat(module.requestPolicy.isMandatory()).isTrue();
        assertThat(module.responsePolicy).isNotNull();
        assertThat(module.handler).isSameAs(handler);
        assertThat(module.options).containsEntry("k", "v");

        assertThat(ctx.secureRequest(required, new Subject())).isEqualTo(AuthStatus.SEND_CONTINUE);
        assertThat(ctx.validateResponse(required, new Subject(), null)).isEqualTo(AuthStatus.SEND_FAILURE);
        ctx.cleanSubject(required, new Subject());
        assertThat(module.secured).isEqualTo(1);
        assertThat(module.validated).isEqualTo(1);
        assertThat(module.cleaned).isEqualTo(1);
        config.refresh(); // 无缓存 → no-op，不重新 initialize
        assertThat(module.initialized).isEqualTo(1);
    }

    @Test
    void publicMessageYieldsNonMandatoryClientContext() throws Exception {
        RecordingClientModule module = new RecordingClientModule();
        DefaultAuthConfigProvider provider = new DefaultAuthConfigProvider(module);
        ClientAuthConfig config = provider.getClientAuthConfig("HTTP", "client-app", null);
        MessageInfoImpl publicMessage = new MessageInfoImpl(null, null);
        assertThat(config.getAuthContextID(publicMessage)).isEqualTo("owc:mandatory=false");

        ClientAuthContext ctx = config.getAuthContext("owc:mandatory=false", new Subject(), Map.of());
        assertThat(module.requestPolicy.isMandatory()).isFalse();
        assertThat(module.responsePolicy.isMandatory()).isFalse();
        assertThat(ctx).isNotNull();
    }

    @Test
    void serverOnlyProviderKeepsClientAuthConfigNull() throws Exception {
        DefaultAuthConfigProvider provider = new DefaultAuthConfigProvider(new NoopServerModule());
        assertThat(provider.getClientAuthConfig("HTTP", "app", null)).isNull();
        assertThat(provider.clientModule()).isNull();
    }

    @Test
    void classNamedClientAuthModuleIsInstantiated() throws Exception {
        String className = DefaultAuthConfigProvider.class.getName();
        Map<String, String> properties = Map.of("clientAuthModule.class", RecordingClientModule.class.getName());
        String id = factory.registerConfigProvider(className, properties, "HTTP", "client-app", "client runtime");
        assertThat(id).isNotBlank();

        AuthConfigProvider provider = factory.getConfigProvider("HTTP", "client-app", null);
        assertThat(provider).isInstanceOf(DefaultAuthConfigProvider.class);
        assertThat(provider.getServerAuthConfig("HTTP", "client-app", null)).isNull();
        ClientAuthConfig config = provider.getClientAuthConfig("HTTP", "client-app", null);
        assertThat(config).isInstanceOf(ClientAuthConfigImpl.class);
        assertThat(((ClientAuthConfigImpl) config).module()).isInstanceOf(RecordingClientModule.class);
    }

    @Test
    void clientAuthConfigRespectsProviderLayerScope() throws Exception {
        RecordingClientModule module = new RecordingClientModule();
        DefaultAuthConfigProvider provider = new DefaultAuthConfigProvider(
                (jakarta.security.auth.message.module.ServerAuthModule) null, module, Map.of(), "HTTP", "app", true);
        assertThat(provider.getClientAuthConfig("HTTP", "app", null)).isNotNull();
        assertThat(provider.getClientAuthConfig("OTHER", "app", null)).isNull();
    }

    static final class NoopServerModule implements jakarta.security.auth.message.module.ServerAuthModule {
        @Override
        public void initialize(MessagePolicy requestPolicy, MessagePolicy responsePolicy, CallbackHandler handler,
                               Map<String, Object> options) {
        }

        @Override
        public AuthStatus validateRequest(MessageInfo messageInfo, Subject clientSubject, Subject serviceSubject)
                throws AuthException {
            return AuthStatus.SUCCESS;
        }

        @Override
        public AuthStatus secureResponse(MessageInfo messageInfo, Subject serviceSubject) {
            return AuthStatus.SEND_SUCCESS;
        }

        @Override
        public void cleanSubject(MessageInfo messageInfo, Subject subject) {
        }

        @Override
        public Class<?>[] getSupportedMessageTypes() {
            return new Class<?>[] { Object.class };
        }
    }

    // 说明：本测试锁定 canonical name principal 的唯一实现类型；SimplePrincipal 仅保留为 @Deprecated 空别名。
    @Test
    @SuppressWarnings("deprecation")
    void namePrincipalIsCanonicalRealmPrincipal() {
        Principal p = new RealmPrincipal("alice");
        assertThat(p).isEqualTo(new RealmPrincipal("alice"));
        assertThat(p).isNotEqualTo(new Principal() {
            @Override
            public String getName() {
                return "alice";
            }
        });
        // 兼容别名：零字段/零逻辑，equals/hashCode 继承 → 与 canonical 实例互相相等（跨路径身份一致）。
        SimplePrincipal alias = new SimplePrincipal("alice");
        assertThat(alias).isInstanceOf(RealmPrincipal.class);
        assertThat(alias).isEqualTo(p);
        assertThat(p).isEqualTo(alias);
        assertThat(alias.hashCode()).isEqualTo(p.hashCode());
        assertThat(alias.getName()).isEqualTo("alice");
        assertThat(alias).isNotEqualTo(new SimplePrincipal("bob"));
    }
}
