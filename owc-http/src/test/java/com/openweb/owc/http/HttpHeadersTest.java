package com.openweb.owc.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class HttpHeadersTest {

    @Test
    void headersAreCaseInsensitiveAndOrdered() {
        HttpHeaders h = new HttpHeaders();
        h.add("Content-Type", "text/plain");
        h.add("X-A", "1");
        h.add("x-a", "2");
        assertThat(h.get("content-type")).isEqualTo("text/plain");
        assertThat(h.get("CONTENT-TYPE")).isEqualTo("text/plain");
        assertThat(h.values("X-A")).containsExactly("1", "2");
        assertThat(h.names()).containsExactly("Content-Type", "X-A");
        assertThat(h.size()).isEqualTo(2);
    }

    @Test
    void setReplacesAllValues() {
        HttpHeaders h = new HttpHeaders();
        h.add("X-A", "1");
        h.add("X-A", "2");
        h.set("x-a", "3");
        assertThat(h.values("X-A")).containsExactly("3");
    }

    @Test
    void cookieParsing() {
        List<Cookie> cookies = Cookie.parseCookieHeader("a=1; b=two; c=3");
        assertThat(cookies).hasSize(3);
        assertThat(cookies.get(0).name()).isEqualTo("a");
        assertThat(cookies.get(1).value()).isEqualTo("two");
        assertThat(Cookie.parseCookieHeader("")).isEmpty();
        assertThat(Cookie.parseCookieHeader(null)).isEmpty();
    }

    @Test
    void setCookieFormatting() {
        String value = Cookie.setCookie("JSESSIONID", "abc123", "/app", true, "Lax", true);
        assertThat(value).isEqualTo("JSESSIONID=abc123; Path=/app; HttpOnly; SameSite=Lax; Secure");
    }

    @Test
    void cookieNameValidation() {
        assertThat(Cookie.isValidName("JSESSIONID")).isTrue();
        assertThat(Cookie.isValidName("bad name")).isFalse();
        assertThat(Cookie.isValidName("bad;name")).isFalse();
        assertThat(Cookie.isValidName("")).isFalse();
    }

    @Test
    void statusMapping() {
        assertThat(HttpStatus.fromCode(200)).isEqualTo(HttpStatus.OK);
        assertThat(HttpStatus.fromCode(404)).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(HttpStatus.fromCode(999)).isNull();
        assertThat(HttpStatus.NO_CONTENT.isInformational()).isFalse();
        assertThat(HttpStatus.CONTINUE.isInformational()).isTrue();
    }
}
