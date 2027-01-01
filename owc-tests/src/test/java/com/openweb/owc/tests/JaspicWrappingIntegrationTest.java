package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import owctest.web.jaspic.JaspicRecorder;

/**
 * 对齐 TCK wrapping（尽力 P2）：SAM 在 validateRequest 通过 MessageInfo.setRequestMessage/setResponseMessage
 * 包装 request/response → 声明的 Filter、程序化注册的 Filter 与目标 Servlet 都必须看到 wrapper；
 * secureResponse 仍用同一 MessageInfo（可解包）并被调用。
 */
class JaspicWrappingIntegrationTest extends JaspicTestBase {

    private static final String EXTRA = """
            <filter>
              <filter-name>jaspicDeclaredFilter</filter-name>
              <filter-class>owctest.web.jaspic.JaspicDeclaredFilter</filter-class>
            </filter>
            <filter-mapping>
              <filter-name>jaspicDeclaredFilter</filter-name>
              <url-pattern>/protected/*</url-pattern>
            </filter-mapping>
            """;

    @BeforeEach
    void deployApp() throws Exception {
        deploy("jaspic-wrap", WRAPPING_LISTENER, EXTRA);
    }

    @Test
    void samWrappedRequestAndResponseReachFiltersAndServlet() throws Exception {
        HttpResponse<String> r = get("/protected/servlet?doLogin=1&wrap=1");
        assertThat(r.statusCode()).isEqualTo(200);
        String body = r.body();
        assertThat(body).contains(
                "declared filter request isWrapped: true",
                "declared filter response isWrapped: true",
                "programmatic filter request isWrapped: true",
                "programmatic filter response isWrapped: true",
                "isWrapped: true",
                "responseIsWrapped: true",
                "web username: test",
                "web user has role \"architect\": true");
        assertThat(JaspicRecorder.events()).containsExactly("validateRequest", "secureResponse");
    }

    @Test
    void withoutWrappingFiltersAndServletSeeOriginalRequest() throws Exception {
        HttpResponse<String> r = get("/protected/servlet?doLogin=1");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains(
                "declared filter request isWrapped: null",
                "programmatic filter request isWrapped: null",
                "isWrapped: null",
                "responseIsWrapped: null",
                "web username: test");
        assertThat(r.body()).doesNotContain("isWrapped: true", "responseIsWrapped: true");
    }
}
