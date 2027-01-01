package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import owctest.web.jaspic.JaspicRecorder;

/**
 * 对齐 TCK status-codes：SAM 写 404 并返回 SEND_FAILURE → 客户端必须看到 404，资源不得被派发，
 * secureResponse 不得被调用。
 */
class JaspicStatusCodesIntegrationTest extends JaspicTestBase {

    @BeforeEach
    void deployApp() throws Exception {
        deploy("jaspic-status", SAM_LISTENER, "");
    }

    @Test
    void sendFailurePreservesSamWritten404OnProtectedResource() throws Exception {
        HttpResponse<String> r = get("/protected/servlet?sendFailure=404");
        assertThat(r.statusCode()).isEqualTo(404);
        assertThat(r.body()).doesNotContain("This is a protected servlet").doesNotContain("Resource invoked");
        assertThat(JaspicRecorder.events()).containsExactly("validateRequest", "sendFailure");
        assertThat(JaspicRecorder.validations()).hasSize(1);
        assertThat(JaspicRecorder.validations().get(0).mapMandatory).isTrue();
    }

    @Test
    void sendFailurePreservesSamWritten404OnPublicResource() throws Exception {
        HttpResponse<String> r = get("/public/servlet?sendFailure=404");
        assertThat(r.statusCode()).isEqualTo(404);
        assertThat(r.body()).doesNotContain("This is a public servlet").doesNotContain("Resource invoked");
        assertThat(JaspicRecorder.events()).containsExactly("validateRequest", "sendFailure");
    }
}
