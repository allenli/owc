package com.openweb.owc.jsp.el;

import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

/**
 * JSP EL 隐式对象 map 构造的<b>单一</b>实现：{@code param} / {@code header} / {@code headerValues} /
 * {@code cookie} / {@code initParam}（JSP 3.1 §JSP.7.1.2 / EL 5.0 隐式对象）。
 *
 * <p>完整 EL 路径（{@link JspElContext.ImplicitObjectResolver}，Expressly resolver 链）与 legacy-only
 * 路径（{@code com.openweb.owc.jsp.ElRuntime.RuntimeContext}，仅显式 {@code jsp.taglib.enabled=false}
 * 时的旧翻译器模板 EL 子集）共用本类，避免两套 EL 上下文各自维护隐式对象 map 的复制粘贴。
 * 两个调用方各自的「作用域 map」语义不同（完整 EL 按 page/request/session/application 作用域，
 * legacy 子集把 pageScope 映射到 request 属性），因此不在此统一。</p>
 *
 * <p>行为：与收敛前逐项一致（{@link LinkedHashMap} 保持迭代顺序；null request/application 返回空 map，
 * 与完整 EL 路径此前的 null 安全行为一致）。</p>
 */
public final class ElImplicitObjects {

    private ElImplicitObjects() {
    }

    /** {@code ${param.x}}：请求参数首值（多值取第一个，空数组为 null）。 */
    public static Map<String, String> paramMap(HttpServletRequest request) {
        Map<String, String> map = new LinkedHashMap<>();
        if (request == null) {
            return map;
        }
        for (Map.Entry<String, String[]> entry : request.getParameterMap().entrySet()) {
            String[] values = entry.getValue();
            map.put(entry.getKey(), values == null || values.length == 0 ? null : values[0]);
        }
        return map;
    }

    /** {@code ${header.x}}：请求头名 → 首值。 */
    public static Map<String, String> headerMap(HttpServletRequest request) {
        Map<String, String> map = new LinkedHashMap<>();
        if (request == null) {
            return map;
        }
        Enumeration<String> names = request.getHeaderNames();
        if (names != null) {
            while (names.hasMoreElements()) {
                String name = names.nextElement();
                map.put(name, request.getHeader(name));
            }
        }
        return map;
    }

    /** {@code ${headerValues.x}}：请求头名 → 全部值（保持 getHeaders 顺序）。 */
    public static Map<String, String[]> headerValuesMap(HttpServletRequest request) {
        Map<String, String[]> map = new LinkedHashMap<>();
        if (request == null) {
            return map;
        }
        Enumeration<String> names = request.getHeaderNames();
        if (names != null) {
            while (names.hasMoreElements()) {
                String name = names.nextElement();
                java.util.List<String> values = Collections.list(request.getHeaders(name));
                map.put(name, values.toArray(new String[0]));
            }
        }
        return map;
    }

    /** {@code ${cookie.x}}：cookie 名 → {@link Cookie}。 */
    public static Map<String, Cookie> cookieMap(HttpServletRequest request) {
        Map<String, Cookie> map = new LinkedHashMap<>();
        if (request == null) {
            return map;
        }
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                map.put(c.getName(), c);
            }
        }
        return map;
    }

    /** {@code ${initParam.x}}：ServletContext 初始化参数。 */
    public static Map<String, String> initParamMap(ServletContext application) {
        Map<String, String> map = new LinkedHashMap<>();
        if (application == null) {
            return map;
        }
        Enumeration<String> names = application.getInitParameterNames();
        if (names != null) {
            while (names.hasMoreElements()) {
                String name = names.nextElement();
                map.put(name, application.getInitParameter(name));
            }
        }
        return map;
    }
}
