package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import owctest.web.jaspic.JaspicRecorder;

/**
 * 对齐 TCK lifecycle：validateRequest → 资源 → secureResponse 的顺序；isMandatory 对受保护/公开资源准确；
 * logout() 触发 cleanSubject；initialize 收到的 requestPolicy.isMandatory 与资源匹配。
 */
class JaspicLifecycleIntegrationTest extends JaspicTestBase {

    @BeforeEach
    void deployApp() throws Exception {
        deploy("jaspic-life", SAM_LISTENER, "");
    }

    @Test
    void validateRequestPrecedesResourceAndSecureResponseFollowsIt() throws Exception {
        HttpResponse<String> r = get("/protected/servlet?doLogin=1&echoLifecycle=1");
        assertThat(r.statusCode()).isEqualTo(200);
        String body = r.body();
        int validate = body.indexOf("validateRequest invoked");
        int resource = body.indexOf("Resource invoked");
        int secure = body.indexOf("secureResponse invoked");
        assertThat(validate).isGreaterThanOrEqualTo(0);
        assertThat(resource).isGreaterThan(validate);
        assertThat(secure).isGreaterThan(resource);
        assertThat(body).contains("isMandatory: true");
        assertThat(JaspicRecorder.events()).containsExactly("validateRequest", "secureResponse");
        assertThat(JaspicRecorder.initPolicies()).containsExactly(true);
    }

    @Test
    void publicResourceGetsMandatoryFalseInMapAndPolicy() throws Exception {
        HttpResponse<String> r = get("/public/servlet?doLogin=1&echoLifecycle=1");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("isMandatory: false", "validateRequest invoked", "secureResponse invoked");
        assertThat(JaspicRecorder.validations().get(0).mapMandatory).isFalse();
        assertThat(JaspicRecorder.validations().get(0).policyMandatory).isFalse();
        // R7-SR3-01：mandatory=false 上下文已由部署探活初始化一次（探活后 recorder 已 reset）；本请求命中缓存。
        assertThat(JaspicRecorder.initPolicies()).isEmpty();
    }

    @Test
    void logoutInvokesCleanSubjectOnSameMessageInfoBetweenResourceAndSecureResponse() throws Exception {
        HttpResponse<String> r = get("/protected/servlet?doLogin=1&echoLifecycle=1&doLogout=1");
        assertThat(r.statusCode()).isEqualTo(200);
        String body = r.body();
        assertThat(body).contains("cleanSubject invoked", "after logout username: null");
        int validate = body.indexOf("validateRequest invoked");
        int resource = body.indexOf("Resource invoked");
        int clean = body.indexOf("cleanSubject invoked");
        int secure = body.indexOf("secureResponse invoked");
        assertThat(resource).isGreaterThan(validate);
        assertThat(clean).isGreaterThan(resource);
        assertThat(secure).isGreaterThan(clean);
        assertThat(JaspicRecorder.events()).containsExactly("validateRequest", "cleanSubject", "secureResponse");
    }

    @Test
    void requestPolicyMandatoryMatchesEachResourceType() throws Exception {
        assertThat(get("/public/servlet?doLogin=1").statusCode()).isEqualTo(200);
        assertThat(get("/protected/servlet?doLogin=1").statusCode()).isEqualTo(200);
        assertThat(JaspicRecorder.validations()).hasSize(2);
        assertThat(JaspicRecorder.validations().get(0).policyMandatory).isFalse();
        assertThat(JaspicRecorder.validations().get(1).policyMandatory).isTrue();
        // R7-SR3-01：public（false）上下文已由部署探活初始化；本测试内仅首次 protected 请求创建并 initialize(true)
        // 上下文一次；后续同 authContextID 复用（不再是每请求 [false,true]）。每上下文仍仅一次。
        assertThat(JaspicRecorder.initPolicies()).containsExactly(true);
    }
}
