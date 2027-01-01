package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 回归：JASPIC 模式下空 auth-constraint（deny-all）的匿名请求必须 403，不得由容器抢发
 * 401 + {@code WWW-Authenticate}（容器管理认证挑战由 SAM 负责）；已认证仍 403。
 */
class JaspicDenyAllIntegrationTest extends JaspicTestBase {

    private static final String EXTRA = """
            <security-constraint>
              <web-resource-collection>
                <web-resource-name>deny-all</web-resource-name>
                <url-pattern>/public/deny/*</url-pattern>
              </web-resource-collection>
              <auth-constraint/>
            </security-constraint>
            """;

    @BeforeEach
    void deployApp() throws Exception {
        deploy("jaspic-denyall", SAM_LISTENER, EXTRA);
    }

    @Test
    void anonymousDenyAllConstraintIs403WithoutContainerChallenge() throws Exception {
        HttpResponse<String> anonymous = get("/public/deny/servlet");
        assertThat(anonymous.statusCode()).isEqualTo(403);
        assertThat(anonymous.headers().allValues("www-authenticate")).isEmpty();
        assertThat(anonymous.body()).doesNotContain("This is a public servlet", "Resource invoked");
    }

    @Test
    void authenticatedDenyAllConstraintRemains403() throws Exception {
        HttpResponse<String> auth = get("/public/deny/servlet?doLogin=1");
        assertThat(auth.statusCode()).isEqualTo(403);
        assertThat(auth.headers().allValues("www-authenticate")).isEmpty();
        assertThat(auth.body()).doesNotContain("This is a public servlet", "Resource invoked");
    }
}
