package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import owctest.web.jaspic.JaspicRecorder;

/**
 * 对齐 TCK register-session：registerSession=true 后把原始 Principal（含自定义类型）/角色/authType 写入会话；
 * 后续请求在 validateRequest 之前恢复（SAM 可读 request.getUserPrincipal()）；最终身份由本次回调决定：
 * continueSession 回传 restored principal → 保留（无 GroupPrincipalCallback 也恢复角色）；
 * do-nothing（CallerPrincipalCallback(null)）→ 该请求匿名（即使会话里仍有身份）。
 */
class JaspicRegisterSessionIntegrationTest extends JaspicTestBase {

    @BeforeEach
    void deployApp() throws Exception {
        deploy("jaspic-session", SAM_LISTENER, "");
    }

    @Test
    void registerSessionRestoresPrincipalRolesAndCustomType() throws Exception {
        assertThat(get("/protected/servlet").statusCode()).isEqualTo(403);

        HttpResponse<String> login = get("/protected/servlet?doLogin=1&customPrincipal=1&registerSession=1");
        assertThat(login.statusCode()).isEqualTo(200);
        assertThat(login.body()).contains("web username: test", "isCustomPrincipal: true",
                "web user has role \"architect\": true");
        String cookie = cookieOf(login, null);
        assertThat(cookie).as("registerSession must create an HTTP session").isNotNull();

        // 后续受保护请求：SAM 在 validateRequest 里看到已恢复的身份（含自定义 Principal 类型），并回传它。
        HttpResponse<String> continued = get("/protected/servlet?continueSession=1", cookie);
        assertThat(continued.statusCode()).isEqualTo(200);
        assertThat(continued.body()).contains("This is a protected servlet",
                "web username: test", "isCustomPrincipal: true", "web user has role \"architect\": true");
        var v = JaspicRecorder.validations();
        var last = v.get(v.size() - 1);
        assertThat(last.principalBefore).isEqualTo("test");
        assertThat(last.customPrincipalBefore).isTrue();
        assertThat(last.mapMandatory).isTrue();

        // 公开资源也恢复。
        HttpResponse<String> publicContinued = get("/public/servlet?continueSession=1", cookie);
        assertThat(publicContinued.statusCode()).isEqualTo(200);
        assertThat(publicContinued.body()).contains("web username: test", "isCustomPrincipal: true",
                "web user has role \"architect\": true");
        var v2 = JaspicRecorder.validations();
        assertThat(v2.get(v2.size() - 1).principalBefore).isEqualTo("test");
        assertThat(v2.get(v2.size() - 1).customPrincipalBefore).isTrue();
    }

    @Test
    void registerSessionRestoresNamePrincipalAndRoles() throws Exception {
        HttpResponse<String> login = get("/protected/servlet?doLogin=1&registerSession=1");
        assertThat(login.statusCode()).isEqualTo(200);
        assertThat(login.body()).contains("web username: test", "isCustomPrincipal: false",
                "web user has role \"architect\": true");
        String cookie = cookieOf(login, null);
        assertThat(cookie).isNotNull();

        HttpResponse<String> continued = get("/public/servlet?continueSession=1", cookie);
        assertThat(continued.statusCode()).isEqualTo(200);
        assertThat(continued.body()).contains("web username: test", "isCustomPrincipal: false",
                "web user has role \"architect\": true");
        var v = JaspicRecorder.validations();
        assertThat(v.get(v.size() - 1).principalBefore).isEqualTo("test");
    }

    @Test
    void samMustOptInToSessionOnEachRequest() throws Exception {
        HttpResponse<String> login = get("/protected/servlet?doLogin=1&registerSession=1");
        assertThat(login.statusCode()).isEqualTo(200);
        String cookie = cookieOf(login, null);
        assertThat(cookie).isNotNull();
        assertThat(get("/protected/servlet?continueSession=1", cookie).statusCode()).isEqualTo(200);
        JaspicRecorder.reset();

        // 不做 continueSession（SAM 回调 null）→ 虽已恢复身份给 SAM 看，本请求最终匿名 → 403。
        HttpResponse<String> notJoined = get("/protected/servlet", cookie);
        assertThat(notJoined.statusCode()).isEqualTo(403);
        assertThat(notJoined.body()).doesNotContain("This is a protected servlet");
        var v = JaspicRecorder.validations();
        assertThat(v).hasSize(1);
        assertThat(v.get(0).principalBefore).isEqualTo("test"); // 恢复在 validateRequest 之前

        // 公开资源未 join → 匿名。
        HttpResponse<String> publicNotJoined = get("/public/servlet", cookie);
        assertThat(publicNotJoined.statusCode()).isEqualTo(200);
        assertThat(publicNotJoined.body()).contains("This is a public servlet", "web username: null",
                "web user has role \"architect\": false");
    }

    @Test
    void logoutClearsRegisteredSession() throws Exception {
        HttpResponse<String> login = get("/protected/servlet?doLogin=1&registerSession=1&echoLifecycle=1");
        assertThat(login.statusCode()).isEqualTo(200);
        String cookie = cookieOf(login, null);
        assertThat(cookie).isNotNull();
        assertThat(get("/protected/servlet?continueSession=1", cookie).statusCode()).isEqualTo(200);

        HttpResponse<String> logout = get("/protected/servlet?continueSession=1&doLogout=1&echoLifecycle=1", cookie);
        assertThat(logout.statusCode()).isEqualTo(200);
        assertThat(logout.body()).contains("cleanSubject invoked", "after logout username: null");

        JaspicRecorder.reset();
        HttpResponse<String> after = get("/protected/servlet?continueSession=1", cookie);
        assertThat(after.statusCode()).isEqualTo(403);
        assertThat(after.body()).doesNotContain("This is a protected servlet");
        assertThat(JaspicRecorder.validations()).hasSize(1);
        assertThat(JaspicRecorder.validations().get(0).principalBefore).isNull();
    }

    /**
     * R6-B P2-3（会话固定）：认证前已存在的匿名会话在 registerSession 建立身份时必须轮换会话 ID；
     * 旧 ID 失效（不能继续/恢复身份），新 ID 可继续会话；同一身份重复 registerSession 不反复换 ID。
     */
    @Test
    void registerSessionRotatesPreExistingSessionIdToPreventFixation() throws Exception {
        HttpResponse<String> pre = get("/public/servlet?createSession=1");
        assertThat(pre.statusCode()).isEqualTo(200);
        String oldCookie = cookieOf(pre, null);
        assertThat(oldCookie).as("pre-auth anonymous session cookie").isNotNull();

        // 带着预置（匿名）会话 ID 登录并 registerSession=true。
        HttpResponse<String> login = get("/protected/servlet?doLogin=1&registerSession=1", oldCookie);
        assertThat(login.statusCode()).isEqualTo(200);
        String newCookie = cookieOf(login, null);
        assertThat(newCookie).as("rotated session cookie").isNotNull();
        assertThat(newCookie).as("session id must change on JASPIC registerSession login")
                .isNotEqualTo(oldCookie);

        // 旧会话 ID 已失效：无法恢复已注册身份，受保护资源拒绝（匿名 → 403）。
        HttpResponse<String> withOldId = get("/protected/servlet?continueSession=1", oldCookie);
        assertThat(withOldId.statusCode()).isEqualTo(403);
        assertThat(withOldId.body()).doesNotContain("This is a protected servlet");

        // 新会话 ID 正常继续（同一会话对象/属性保留）。
        HttpResponse<String> continued = get("/protected/servlet?continueSession=1", newCookie);
        assertThat(continued.statusCode()).isEqualTo(200);
        assertThat(continued.body()).contains("This is a protected servlet", "web username: test");

        // 同一身份再次 registerSession=true（如 SAM 每请求都置位/重复登录同一用户）不应再次轮换 ID。
        HttpResponse<String> again = get("/protected/servlet?doLogin=1&registerSession=1", newCookie);
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(cookieOf(again, newCookie)).isEqualTo(newCookie);
    }

    /**
     * logout 的 cleanSubject 抛异常时，容器仍必须清除请求身份与已注册 JASPIC 会话（try/finally）：
     * 否则旧会话在后续请求仍可 continueSession → 认证状态"登出失败后仍有效"。
     */
    @Test
    void failedCleanSubjectStillClearsLocalIdentityAndRegisteredSession() throws Exception {
        HttpResponse<String> login = get("/protected/servlet?doLogin=1&registerSession=1&echoLifecycle=1");
        assertThat(login.statusCode()).isEqualTo(200);
        String cookie = cookieOf(login, null);
        assertThat(cookie).isNotNull();

        HttpResponse<String> logout = get(
                "/protected/servlet?continueSession=1&doLogout=1&echoLifecycle=1&cleanFailure=1", cookie);
        assertThat(logout.statusCode()).isEqualTo(500);
        assertThat(JaspicRecorder.events()).contains("cleanFailure");

        // 后续请求：会话注册已被清除 → validateRequest 前无恢复身份；SAM continueSession 不成立 → 匿名 403。
        JaspicRecorder.reset();
        HttpResponse<String> after = get("/protected/servlet?continueSession=1", cookie);
        assertThat(after.statusCode()).isEqualTo(403);
        assertThat(after.body()).doesNotContain("This is a protected servlet");
        assertThat(JaspicRecorder.validations()).hasSize(1);
        assertThat(JaspicRecorder.validations().get(0).principalBefore).isNull();
    }
}
