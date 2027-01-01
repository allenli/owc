package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import owctest.web.jaspic.JaspicRecorder;

/**
 * 对齐 TCK dispatching（P2）：SAM 在 validateRequest 内从 MessageInfo 的 request 取得 RequestDispatcher，
 * forward（SEND_CONTINUE，不派发原资源）与 include（SUCCESS，原资源继续并保持顺序）都成立。
 */
class JaspicDispatchingIntegrationTest extends JaspicTestBase {

    @BeforeEach
    void deployApp() throws Exception {
        deploy("jaspic-dispatch", SAM_LISTENER, "");
    }

    @Test
    void samCanForwardDuringValidateRequest() throws Exception {
        HttpResponse<String> r = get("/public/servlet?dispatch=forward");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("response from forwardedServlet");
        assertThat(r.body()).doesNotContain("Resource invoked", "This is a public servlet");
        assertThat(JaspicRecorder.validations()).hasSize(1);
        assertThat(JaspicRecorder.validations().get(0).mapMandatory).isFalse();
        // SEND_CONTINUE → 不派发原资源、不调 secureResponse。
        assertThat(JaspicRecorder.events()).containsExactly("validateRequest");
    }

    @Test
    void samCanIncludeDuringValidateRequestAndOriginalResourceStillRuns() throws Exception {
        HttpResponse<String> r = get("/public/servlet?dispatch=include");
        assertThat(r.statusCode()).isEqualTo(200);
        String body = r.body();
        assertThat(body).contains("response from includedServlet", "This is a public servlet", "Resource invoked",
                "web username: null");
        int included = body.indexOf("response from includedServlet");
        int resource = body.indexOf("Resource invoked");
        assertThat(included).isGreaterThanOrEqualTo(0);
        assertThat(resource).isGreaterThan(included);
        assertThat(JaspicRecorder.validations()).hasSize(1);
        assertThat(JaspicRecorder.events()).containsExactly("validateRequest", "secureResponse");
    }
}
