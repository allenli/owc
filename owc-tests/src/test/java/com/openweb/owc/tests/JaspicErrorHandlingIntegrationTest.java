package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import owctest.web.jaspic.JaspicRecorder;

/**
 * AuthException / secureResponse 异常 / authenticate 重入 / login 与 JASPIC 不兼容 等边界（P1/P2 自建对齐）。
 */
class JaspicErrorHandlingIntegrationTest extends JaspicTestBase {

    @BeforeEach
    void deployApp() throws Exception {
        deploy("jaspic-err", SAM_LISTENER, "");
    }

    @Test
    void authExceptionFromValidateRequestYields500AndNoDispatchOrSecureResponse() throws Exception {
        HttpResponse<String> r = get("/protected/servlet?doLogin=1&validateFailure=1");
        assertThat(r.statusCode()).isEqualTo(500);
        assertThat(r.body()).doesNotContain("This is a protected servlet").doesNotContain("Resource invoked");
        assertThat(JaspicRecorder.events()).containsExactly("validateRequest", "validateFailure");
    }

    @Test
    void authExceptionFromSecureResponseYields500() throws Exception {
        HttpResponse<String> r = get("/protected/servlet?doLogin=1&secureFailure=1");
        assertThat(r.statusCode()).isEqualTo(500);
        assertThat(JaspicRecorder.events()).containsExactly("validateRequest", "secureResponse", "secureFailure");
    }

    @Test
    void secureResponseSendFailureYields500() throws Exception {
        HttpResponse<String> r = get("/protected/servlet?doLogin=1&secureSendFailure=1");
        assertThat(r.statusCode()).isEqualTo(500);
        assertThat(r.body()).doesNotContain("This is a protected servlet");
        assertThat(JaspicRecorder.events()).containsExactly("validateRequest", "secureResponse", "secureSendFailure");
    }

    @Test
    void secureResponseRuntimeExceptionYields500() throws Exception {
        HttpResponse<String> r = get("/protected/servlet?doLogin=1&secureRuntimeFailure=1");
        assertThat(r.statusCode()).isEqualTo(500);
        assertThat(r.body()).doesNotContain("This is a protected servlet");
        assertThat(JaspicRecorder.events()).containsExactly("validateRequest", "secureResponse", "secureRuntimeFailure");
    }

    @Test
    void authenticateCalledInsideValidateRequestDoesNotReenterSam() throws Exception {
        HttpResponse<String> r = get("/protected/servlet?doLogin=1&authenticateInValidate=1");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("inValidateAuthenticate: false", "web username: test");
        // 只有初始请求那一次 validateRequest；authenticate 在 SAM 内被调用不得重入。
        assertThat(JaspicRecorder.validations()).hasSize(1);
        assertThat(JaspicRecorder.validations().get(0).isAuthenticationRequest).isFalse();
        assertThat(JaspicRecorder.events()).containsExactly("validateRequest", "secureResponse");
    }

    @Test
    void httpServletRequestLoginIsRejectedWhenJaspicIsConfigured() throws Exception {
        HttpResponse<String> r = get("/public/servlet?doLogin=1&loginAttempt=1");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("login rejected");
        // login() 抛 ServletException 不改变已建立的 JASPIC 身份。
        assertThat(r.body()).contains("web username: test");
    }
}
