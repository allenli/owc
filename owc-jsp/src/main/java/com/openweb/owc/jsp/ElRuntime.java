package com.openweb.owc.jsp;

import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;

import com.openweb.owc.jsp.el.ElImplicitObjects;

/**
 * JSP EL 运行时桥：以 {@link HttpServletRequest}/{@link HttpSession}/{@link ServletContext} 实现
 * {@link ElEvaluator.Context}（隐式对象与作用域）。
 *
 * <p><b>legacy-only（R5.1）：</b>仅服务于显式 {@code jsp.taglib.enabled=false} 时旧
 * {@link JspTranslator} 生成的模板 EL（子集求值）；默认/taglib 路径由 {@code ElEngine} →
 * Expressly 求值。本类不是 EL 5.0 引擎、不参与 EL TCK，也不是 {@code jsp.el.engine} 回退。</p>
 */
public final class ElRuntime {

    private ElRuntime() {
    }

    /** 求值并转字符串（null → 空串）。EL 错误抛出 {@link IllegalStateException}。 */
    public static String value(String expression, HttpServletRequest request, HttpSession session,
                               ServletContext application) {
        Object result = evaluate(expression, request, session, application);
        return result == null ? "" : String.valueOf(result);
    }

    public static Object evaluate(String expression, HttpServletRequest request, HttpSession session,
                                  ServletContext application) {
        try {
            return ElEvaluator.evaluate(expression, new RuntimeContext(request, session, application));
        } catch (RuntimeException e) {
            throw new IllegalStateException("EL evaluation failed for ${" + expression + "}: " + e.getMessage(), e);
        }
    }

    private static final class RuntimeContext implements ElEvaluator.Context {
        private final HttpServletRequest request;
        private final HttpSession session;
        private final ServletContext application;

        RuntimeContext(HttpServletRequest request, HttpSession session, ServletContext application) {
            this.request = request;
            this.session = session;
            this.application = application;
        }

        @Override
        public Object identifier(String name) {
            switch (name) {
                case "param":
                    return paramMap();
                case "paramValues":
                    return paramValues();
                case "header":
                    return headerMap();
                case "headerValues":
                    return headerValues();
                case "cookie":
                    return cookieMap();
                case "initParam":
                    return initParamMap();
                case "pageScope":
                case "requestScope":
                    return requestScope();
                case "sessionScope":
                    return sessionScope();
                case "applicationScope":
                    return applicationScope();
                default:
                    Object value = request.getAttribute(name);
                    if (value != null) {
                        return value;
                    }
                    if (session != null) {
                        value = session.getAttribute(name);
                        if (value != null) {
                            return value;
                        }
                    }
                    if (application != null) {
                        value = application.getAttribute(name);
                        if (value != null) {
                            return value;
                        }
                    }
                    return null;
            }
        }

        @Override
        public Object property(Object base, String name) {
            return ElEvaluator.accessProperty(base, name);
        }

        @Override
        public Object index(Object base, Object key) {
            return ElEvaluator.accessIndex(base, key);
        }

        private Map<String, String> paramMap() {
            return ElImplicitObjects.paramMap(request);
        }

        private Map<String, String[]> paramValues() {
            return request.getParameterMap();
        }

        private Map<String, String> headerMap() {
            return ElImplicitObjects.headerMap(request);
        }

        private Map<String, String[]> headerValues() {
            return ElImplicitObjects.headerValuesMap(request);
        }

        private Map<String, Cookie> cookieMap() {
            return ElImplicitObjects.cookieMap(request);
        }

        private Map<String, String> initParamMap() {
            return ElImplicitObjects.initParamMap(application);
        }

        private Map<String, Object> requestScope() {
            Map<String, Object> map = new LinkedHashMap<>();
            Enumeration<String> names = request.getAttributeNames();
            if (names != null) {
                while (names.hasMoreElements()) {
                    String name = names.nextElement();
                    map.put(name, request.getAttribute(name));
                }
            }
            return map;
        }

        private Map<String, Object> sessionScope() {
            Map<String, Object> map = new LinkedHashMap<>();
            if (session != null) {
                Enumeration<String> names = session.getAttributeNames();
                if (names != null) {
                    while (names.hasMoreElements()) {
                        String name = names.nextElement();
                        map.put(name, session.getAttribute(name));
                    }
                }
            }
            return map;
        }

        private Map<String, Object> applicationScope() {
            Map<String, Object> map = new LinkedHashMap<>();
            if (application != null) {
                Enumeration<String> names = application.getAttributeNames();
                if (names != null) {
                    while (names.hasMoreElements()) {
                        String name = names.nextElement();
                        map.put(name, application.getAttribute(name));
                    }
                }
            }
            return map;
        }
    }
}
