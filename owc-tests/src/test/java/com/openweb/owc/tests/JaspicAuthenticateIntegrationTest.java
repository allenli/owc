package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import owctest.web.jaspic.JaspicRecorder;

/**
 * 对齐 TCK programmatic-authentication：HttpServletRequest.authenticate(response) 在配置 provider 时
 * 走 JASPIC validateRequest（MessageInfo 含 isMandatory=true + isAuthenticationRequest=true），
 * SUCCESS 且建立身份 → true；先失败一/两次再成功也可行；不可在 SAM validateRequest 内重入。
 */
class JaspicAuthenticateIntegrationTest extends JaspicTestBase {

    @BeforeEach
    void deployApp() throws Exception {
        deploy("jaspic-authn", SAM_LISTENER, "");
    }

    @Test
    void authenticateTriggersValidateRequestAndReturnsTrue() throws Exception {
        HttpResponse<String> r = get("/public/authenticate");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("before web username: null", "before web user has role \"architect\": false",
                "request.authenticate outcome: true", "after web username: test",
                "after web user has role \"architect\": true");
        var validations = JaspicRecorder.validations();
        assertThat(validations).hasSize(2);
        // 初始请求：public/非 mandatory/非 authentication request。
        assertThat(validations.get(0).mapMandatory).isFalse();
        assertThat(validations.get(0).isAuthenticationRequest).isFalse();
        // authenticate() 子协议：isMandatory=true + isAuthenticationRequest=true。
        assertThat(validations.get(1).mapMandatory).isTrue();
        assertThat(validations.get(1).policyMandatory).isTrue();
        assertThat(validations.get(1).isAuthenticationRequest).isTrue();
        // R7-SR3-01：public(false) 上下文已由部署探活初始化；本测试内仅 authenticate 子协议的
        // mandatory=true 上下文首次创建并 initialize(true) 一次（旧实现每请求 [false,true]）。
        assertThat(JaspicRecorder.initPolicies()).containsExactly(true);
        assertThat(JaspicRecorder.events()).containsExactly("validateRequest", "validateRequest", "secureResponse");
    }

    @Test
    void authenticateAfterOneFailedAttemptSucceeds() throws Exception {
        HttpResponse<String> r = get("/public/authenticate?failFirst=1");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("request.authenticate outcome: true", "after web username: test",
                "after web user has role \"architect\": true");
        var validations = JaspicRecorder.validations();
        assertThat(validations).hasSize(3);
        assertThat(validations.get(1).isAuthenticationRequest).isTrue();
        assertThat(validations.get(1).mapMandatory).isTrue();
        assertThat(validations.get(2).isAuthenticationRequest).isTrue();
    }

    @Test
    void authenticateAfterTwoFailedAttemptsSucceeds() throws Exception {
        HttpResponse<String> r = get("/public/authenticate?failFirst=2");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("request.authenticate outcome: true", "after web username: test",
                "after web user has role \"architect\": true");
        var validations = JaspicRecorder.validations();
        assertThat(validations).hasSize(4);
        assertThat(validations.get(1).isAuthenticationRequest).isTrue();
        assertThat(validations.get(2).isAuthenticationRequest).isTrue();
        assertThat(validations.get(3).isAuthenticationRequest).isTrue();
    }
}
