package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import owctest.web.jaspic.JaspicRecorder;

/**
 * P2 补全：async 周期内的 JASPIC 子协议（{@code startAsync()} 之后在异步线程调用
 * {@code HttpServletRequest.authenticate(response)}）。自建对齐 —— 非官方 TCK。
 *
 * <p>验证 OWC 在异步派发期间保留同一 {@code SecurityContext}/JaspicHandler：初始请求的
 * validateRequest 仍先执行（非 authenticate 子协议），异步线程中的 authenticate 重新经唯一 bootstrap
 * 引导 provider → config → context，MessageInfo 带 isMandatory=true + isAuthenticationRequest=true，
 * 回调建立身份后 {@code getUserPrincipal()/isUserInRole()} 在异步线程可见。</p>
 */
class JaspicAsyncIntegrationTest extends JaspicTestBase {

    @BeforeEach
    void deployApp() throws Exception {
        deploy("jaspic-async", SAM_LISTENER, "");
    }

    @Test
    void authenticateAfterStartAsyncUsesAuthenticationRequestProtocol() throws Exception {
        HttpResponse<String> r = get("/public/asyncAuthenticate");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains(
                "async request.authenticate outcome: true",
                "async web username: test",
                "async web user has role \"architect\": true");

        var validations = JaspicRecorder.validations();
        // 1) 初始请求（公开资源）：isMandatory=false、非 authenticate 子协议；
        // 2) 异步线程里的 authenticate：isMandatory=true 且 isAuthenticationRequest=true。
        assertThat(validations).hasSize(2);
        assertThat(validations.get(0).isAuthenticationRequest).isFalse();
        assertThat(validations.get(0).mapMandatory).isFalse();
        assertThat(validations.get(1).isAuthenticationRequest).isTrue();
        assertThat(validations.get(1).mapMandatory).isTrue();
        assertThat(validations.get(1).policyMandatory).isTrue();
    }
}
