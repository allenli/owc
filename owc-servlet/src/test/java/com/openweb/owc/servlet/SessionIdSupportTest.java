package com.openweb.owc.servlet;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * {@code ;jsessionid=} URL 重写解析一致性回归：路由剥离（ContainerAdapter）与
 * {@code getRequestedSessionId()}（RequestImpl）共用 {@link SessionIdSupport} 单一实现。
 */
class SessionIdSupportTest {

    @Test
    void stripsSessionIdParameterCaseInsensitively() {
        assertThat(SessionIdSupport.stripPathParameter("/ctx/foo;jsessionid=ABC")).isEqualTo("/ctx/foo");
        assertThat(SessionIdSupport.stripPathParameter("/ctx/foo;JSESSIONID=abc")).isEqualTo("/ctx/foo");
        assertThat(SessionIdSupport.stripPathParameter("/ctx/foo;JsEsSiOnId=abc/bar"))
                .isEqualTo("/ctx/foo/bar");
        assertThat(SessionIdSupport.stripPathParameter("/ctx/foo;jsessionid=abc;jsessionid=def"))
                .isEqualTo("/ctx/foo");
        assertThat(SessionIdSupport.stripPathParameter("/a;jsessionid=1/b;jsessionid=2/c"))
                .isEqualTo("/a/b/c");
    }

    @Test
    void preservesOtherPathParametersAndSegments() {
        assertThat(SessionIdSupport.stripPathParameter("/ctx/foo;v=1;jsessionid=ABC;x=2/bar"))
                .isEqualTo("/ctx/foo;v=1;x=2/bar");
        assertThat(SessionIdSupport.stripPathParameter("/ctx/foo;jsession=keep")).isEqualTo("/ctx/foo;jsession=keep");
        assertThat(SessionIdSupport.stripPathParameter("/ctx/foo")).isEqualTo("/ctx/foo");
        assertThat(SessionIdSupport.stripPathParameter(null)).isNull();
    }

    @Test
    void extractsFirstSessionIdValue() {
        assertThat(SessionIdSupport.extractSessionId("/ctx/foo;jsessionid=ABC")).isEqualTo("ABC");
        assertThat(SessionIdSupport.extractSessionId("/ctx/foo;JSESSIONID=abc;x=1"))
                .isEqualTo("abc");
        assertThat(SessionIdSupport.extractSessionId("/a;jsessionid=1/b;jsessionid=2")).isEqualTo("1");
        // 空值视为无 ID（与旧实现一致）；不再继续取后续出现。
        assertThat(SessionIdSupport.extractSessionId("/a;jsessionid=;jsessionid=2")).isNull();
        assertThat(SessionIdSupport.extractSessionId("/a;jsessionid=abc?x=1")).isEqualTo("abc");
        assertThat(SessionIdSupport.extractSessionId("/ctx/foo")).isNull();
        assertThat(SessionIdSupport.extractSessionId(null)).isNull();
    }

    @Test
    void routeStripAndRequestExtractionShareOneParse() {
        String[] rawPaths = {
                "/ctx/foo;jsessionid=ABC",
                "/ctx/foo;JSESSIONID=abc/path;v=1",
                "/a;jsessionid=1/b;jsessionid=2/c",
                "/a;jsessionid=;jsessionid=2",
                "/plain",
                null,
        };
        for (String raw : rawPaths) {
            SessionIdSupport.Parsed parsed = SessionIdSupport.parse(raw);
            assertThat(SessionIdSupport.stripPathParameter(raw)).isEqualTo(parsed.path());
            assertThat(SessionIdSupport.extractSessionId(raw)).isEqualTo(parsed.sessionId());
            // 剥离后不再能解析出会话 ID（幂等；路由后的路径不会再被误认为携带 jsessionid）。
            assertThat(SessionIdSupport.extractSessionId(parsed.path())).isNull();
        }
    }
}
