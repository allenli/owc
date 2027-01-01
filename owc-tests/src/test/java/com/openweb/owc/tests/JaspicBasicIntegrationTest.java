package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import jakarta.security.auth.message.config.AuthConfigFactory;

import owctest.web.jaspic.JaspicRecorder;

/**
 * 对齐 TCK basic-authentication / custom-principal 的核心断言（自建 integration test；非官方 TCK）：
 * 公开+受保护资源都调用 validateRequest、isMandatory 准确、SUCCESS 后身份/角色/authType 生效、
 * 无状态（每请求重新 validate）、自定义 Principal 原样保留。
 */
class JaspicBasicIntegrationTest extends JaspicTestBase {

    @BeforeEach
    void deployApp() throws Exception {
        deploy("jaspic-basic", SAM_LISTENER, "");
    }

    @Test
    void publicResourceIsNonMandatoryAndAnonymousWithoutLogin() throws Exception {
        HttpResponse<String> r = get("/public/servlet");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("This is a public servlet", "Resource invoked",
                "web username: null", "web user has role \"architect\": false", "authType: null");
        var validations = JaspicRecorder.validations();
        assertThat(validations).hasSize(1);
        assertThat(validations.get(0).uri).endsWith("/jaspic-basic/public/servlet");
        assertThat(validations.get(0).mapMandatory).isFalse();
        assertThat(validations.get(0).policyMandatory).isFalse();
        assertThat(validations.get(0).isMandatoryKeyPresent).isFalse();
        assertThat(validations.get(0).isAuthenticationRequest).isFalse();
        // R7-SR3-01：mandatory=false 的 ServerAuthContext 已由部署探活（/public/servlet?ping=1）初始化一次
        // （探活后 recorder 已 reset，故不在此列表）；本请求复用缓存上下文，不再 initialize（旧实现每请求一次）。
        assertThat(JaspicRecorder.initPolicies()).isEmpty();
    }

    @Test
    void publicResourceCanAuthenticateViaSam() throws Exception {
        HttpResponse<String> r = get("/public/servlet?doLogin=1");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("This is a public servlet", "web username: test", "remoteUser: test",
                "web user has role \"architect\": true", "isCustomPrincipal: false", "authType: JASPIC");
        assertThat(JaspicRecorder.validations().get(0).mapMandatory).isFalse();
    }

    @Test
    void protectedResourceRequiresAuthenticationAndIsMandatory() throws Exception {
        HttpResponse<String> r = get("/protected/servlet");
        assertThat(r.statusCode()).isEqualTo(403);
        assertThat(r.body()).doesNotContain("This is a protected servlet").doesNotContain("Resource invoked");
        var validations = JaspicRecorder.validations();
        assertThat(validations).hasSize(1);
        assertThat(validations.get(0).mapMandatory).isTrue();
        assertThat(validations.get(0).policyMandatory).isTrue();
        assertThat(validations.get(0).isMandatoryKeyPresent).isTrue();
        assertThat(validations.get(0).isAuthenticationRequest).isFalse();
        assertThat(JaspicRecorder.initPolicies()).containsExactly(true);
        assertThat(JaspicRecorder.events()).doesNotContain("secureResponse");
    }

    @Test
    void protectedResourceAccessibleAfterSamLogin() throws Exception {
        HttpResponse<String> r = get("/protected/servlet?doLogin=1");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("This is a protected servlet", "Resource invoked",
                "web username: test", "remoteUser: test", "isCustomPrincipal: false",
                "web user has role \"architect\": true", "authType: JASPIC");
        assertThat(JaspicRecorder.validations().get(0).mapMandatory).isTrue();
        assertThat(JaspicRecorder.events()).containsExactly("validateRequest", "secureResponse");
    }

    @Test
    void identityIsStatelessAcrossRequests() throws Exception {
        assertThat(get("/protected/servlet").statusCode()).isEqualTo(403);
        assertThat(get("/protected/servlet?doLogin=1").statusCode()).isEqualTo(200);
        assertThat(get("/protected/servlet").statusCode()).isEqualTo(403);
        assertThat(get("/public/servlet?doLogin=1").body()).contains("web username: test");
        assertThat(get("/public/servlet").body()).contains("web username: null");
        // 每个请求都重新 validate（无会话注册）。
        assertThat(JaspicRecorder.validations()).hasSize(5);
        assertThat(JaspicRecorder.validations()).allMatch(v -> v.principalBefore == null);
        assertThat(JaspicRecorder.events().stream().filter("validateRequest"::equals).count()).isEqualTo(5);
    }

    @Test
    void customPrincipalObjectIsPreserved() throws Exception {
        HttpResponse<String> r = get("/protected/servlet?doLogin=1&customPrincipal=1");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("web username: test", "remoteUser: test",
                "isCustomPrincipal: true", "web user has role \"architect\": true");
    }

    @Test
    void authTypeComesFromMessageInfoMapWhenSamSetsIt() throws Exception {
        HttpResponse<String> r = get("/public/servlet?doLogin=1&authType=CUSTOM-SAM");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("web username: test", "authType: CUSTOM-SAM");
        assertThat(JaspicRecorder.validations().get(0).hasAuthTypeKey).isTrue();
    }

    @Test
    void providerRegistrationIsRemovedWhenContextStops() throws Exception {
        AuthConfigFactory factory = AuthConfigFactory.getFactory();
        String appContextId = "localhost /" + appName;
        assertThat(factory.getConfigProvider("HttpServlet", appContextId, null)).isNotNull();
        server.stop();
        assertThat(factory.getConfigProvider("HttpServlet", appContextId, null)).isNull();
    }
}
