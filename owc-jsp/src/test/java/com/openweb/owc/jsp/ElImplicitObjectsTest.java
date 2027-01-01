package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.Test;

import com.openweb.owc.jsp.el.ElImplicitObjects;

/**
 * R6/N6 回归：EL 隐式对象 map 构造统一到共享 {@link ElImplicitObjects}（完整 EL 的
 * {@code JspElContext.ImplicitObjectResolver} 与 legacy-only 的 {@code ElRuntime} 共用），
 * 并验证 legacy {@link ElRuntime} 对 param/header/headerValues/cookie/initParam 的解析行为不变。
 */
class ElImplicitObjectsTest {

    private static HttpServletRequest request(Map<String, String[]> params, Map<String, List<String>> headers,
                                              Cookie[] cookies, Map<String, Object> attributes) {
        return (HttpServletRequest) Proxy.newProxyInstance(ElImplicitObjectsTest.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getParameterMap":
                            return params;
                        case "getHeaderNames":
                            return Collections.enumeration(headers.keySet());
                        case "getHeader":
                            return headers.getOrDefault(args[0], List.of()).stream().findFirst().orElse(null);
                        case "getHeaders":
                            return Collections.enumeration(headers.getOrDefault(args[0], List.of()));
                        case "getCookies":
                            return cookies;
                        case "getAttributeNames":
                            return Collections.enumeration(attributes.keySet());
                        case "getAttribute":
                            return attributes.get(args[0]);
                        case "toString":
                            return "test-request";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    private static ServletContext servletContext(Map<String, String> initParams) {
        return (ServletContext) Proxy.newProxyInstance(ElImplicitObjectsTest.class.getClassLoader(),
                new Class<?>[] {ServletContext.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getInitParameterNames":
                            return Collections.enumeration(initParams.keySet());
                        case "getInitParameter":
                            return initParams.get(args[0]);
                        case "toString":
                            return "test-servlet-context";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    @Test
    void sharedHelperBuildsImplicitObjectMapsWithLegacyCompatibleSemantics() {
        Map<String, String[]> params = new LinkedHashMap<>();
        params.put("x", new String[] {"one", "two"});
        params.put("empty", new String[0]);
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("H", List.of("h1", "h2"));
        Cookie c = new Cookie("sid", "abc");
        HttpServletRequest req = request(params, headers, new Cookie[] {c}, Map.of());
        ServletContext app = servletContext(Map.of("mode", "test"));

        // param：首值；空数组为 null
        Map<String, String> pm = ElImplicitObjects.paramMap(req);
        assertThat(pm).containsEntry("x", "one").containsEntry("empty", null);
        assertThat(ElImplicitObjects.paramMap(null)).isEmpty();
        // header / headerValues
        assertThat(ElImplicitObjects.headerMap(req)).containsEntry("H", "h1");
        assertThat(ElImplicitObjects.headerValuesMap(req).get("H")).containsExactly("h1", "h2");
        assertThat(ElImplicitObjects.headerMap(null)).isEmpty();
        assertThat(ElImplicitObjects.headerValuesMap(null)).isEmpty();
        // cookie
        assertThat(ElImplicitObjects.cookieMap(req)).containsEntry("sid", c);
        assertThat(ElImplicitObjects.cookieMap(null)).isEmpty();
        // initParam
        assertThat(ElImplicitObjects.initParamMap(app)).containsEntry("mode", "test");
        assertThat(ElImplicitObjects.initParamMap(null)).isEmpty();
    }

    @Test
    void legacyRuntimeResolvesImplicitObjectsThroughSharedHelper() {
        Map<String, String[]> params = Map.of("x", new String[] {"one", "two"});
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("H", List.of("h1", "h2"));
        Cookie c = new Cookie("sid", "abc");
        c.setValue("abc");
        Map<String, Object> attrs = Map.of("pageAttr", "pv");
        HttpServletRequest req = request(params, headers, new Cookie[] {c}, attrs);
        ServletContext app = servletContext(Map.of("mode", "test"));

        // ElRuntime.value 接的是 ${...} 内部表达式（JspTranslator 生成代码时已剥离 ${}）
        assertThat(ElRuntime.value("param.x", req, null, app)).isEqualTo("one");
        assertThat(ElRuntime.value("header.H", req, null, app)).isEqualTo("h1");
        assertThat(ElRuntime.value("headerValues.H[1]", req, null, app)).isEqualTo("h2");
        assertThat(ElRuntime.value("cookie.sid.value", req, null, app)).isEqualTo("abc");
        assertThat(ElRuntime.value("initParam.mode", req, null, app)).isEqualTo("test");
        // legacy 子集语义保持不变：pageScope 映射到 request 属性（不是完整 EL 的 PageContext 作用域）
        assertThat(ElRuntime.value("pageScope.pageAttr", req, null, app)).isEqualTo("pv");
        assertThat(ElRuntime.value("requestScope.pageAttr", req, null, app)).isEqualTo("pv");
        assertThat(ElRuntime.value("sessionScope.x", req, null, app)).isEmpty();
    }
}
