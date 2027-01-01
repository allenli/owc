package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class ElEvaluatorTest {

    static ElEvaluator.Context context(Map<String, Object> vars) {
        return new ElEvaluator.Context() {
            @Override
            public Object identifier(String name) {
                return vars.get(name);
            }

            @Override
            public Object property(Object base, String name) {
                return ElEvaluator.accessProperty(base, name);
            }

            @Override
            public Object index(Object base, Object key) {
                return ElEvaluator.accessIndex(base, key);
            }
        };
    }

    private Object eval(String expr) {
        return ElEvaluator.evaluate(expr, context(Map.of()));
    }

    private Object eval(String expr, Map<String, Object> vars) {
        return ElEvaluator.evaluate(expr, context(vars));
    }

    @Test
    void literalsAndArithmetic() {
        assertThat(eval("1 + 2")).isEqualTo(3L);
        assertThat(eval("2 * 3 + 4")).isEqualTo(10L);
        assertThat(((Number) eval("10 / 4")).doubleValue()).isEqualTo(2.5);
        assertThat(((Number) eval("10 % 3")).doubleValue()).isEqualTo(1.0);
        assertThat(eval("'a' + 1")).isEqualTo("a1");
        assertThat(eval("\"x\" + \"y\"")).isEqualTo("xy");
        assertThat(eval("'it\\'s'")).isEqualTo("it's");
        assertThat(eval("true")).isEqualTo(Boolean.TRUE);
        assertThat(eval("null")).isNull();
    }

    @Test
    void comparisonsAndLogic() {
        assertThat(eval("1 == 1")).isEqualTo(Boolean.TRUE);
        assertThat(eval("1 != 2")).isEqualTo(Boolean.TRUE);
        assertThat(eval("3 > 2")).isEqualTo(Boolean.TRUE);
        assertThat(eval("3 >= 3")).isEqualTo(Boolean.TRUE);
        assertThat(eval("2 < 1")).isEqualTo(Boolean.FALSE);
        assertThat(eval("'a' < 'b'")).isEqualTo(Boolean.TRUE);
        assertThat(eval("true && false")).isEqualTo(Boolean.FALSE);
        assertThat(eval("true || false")).isEqualTo(Boolean.TRUE);
        assertThat(eval("!true")).isEqualTo(Boolean.FALSE);
        assertThat(eval("(1 + 1) == 2 && 'a' == 'a'")).isEqualTo(Boolean.TRUE);
    }

    @Test
    void emptyOperatorAndTernary() {
        assertThat(eval("empty null")).isEqualTo(Boolean.TRUE);
        assertThat(eval("empty ''")).isEqualTo(Boolean.TRUE);
        assertThat(eval("empty 'x'")).isEqualTo(Boolean.FALSE);
        assertThat(eval("empty param.x", Map.of("param", Map.of("x", "1")))).isEqualTo(Boolean.FALSE);
        assertThat(eval("empty missing")).isEqualTo(Boolean.TRUE);
        assertThat(eval("empty items", Map.of("items", List.of()))).isEqualTo(Boolean.TRUE);
        assertThat(eval("empty items", Map.of("items", List.of("a")))).isEqualTo(Boolean.FALSE);

        assertThat(eval("empty param.who ? 'anon' : param.who", Map.of("param", Map.of()))).isEqualTo("anon");
        assertThat(eval("empty param.who ? 'anon' : param.who", Map.of("param", Map.of("who", "bob"))))
                .isEqualTo("bob");
    }

    @Test
    void identifierAndPropertyAndIndexAccess() {
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("name", "alice");
        user.put("roles", List.of("admin", "ops"));
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("user", user);
        vars.put("items", List.of("zero", "one", "two"));
        vars.put("map", Map.of("k", "v"));
        vars.put("greeting", "hi");

        assertThat(eval("greeting", vars)).isEqualTo("hi");
        assertThat(eval("user.name", vars)).isEqualTo("alice");
        assertThat(eval("user['name']", vars)).isEqualTo("alice");
        assertThat(eval("user.roles[1]", vars)).isEqualTo("ops");
        assertThat(eval("items[0]", vars)).isEqualTo("zero");
        assertThat(eval("map['k']", vars)).isEqualTo("v");
        assertThat(eval("user.missing", vars)).isNull();
        assertThat(eval("missing.deep", vars)).isNull();
    }

    static class Bean {
        public String getTitle() {
            return "bean-title";
        }

        public boolean isActive() {
            return true;
        }
    }

    @Test
    void beanPropertyAccess() {
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("bean", new Bean());
        assertThat(eval("bean.title", vars)).isEqualTo("bean-title");
        assertThat(eval("bean.active", vars)).isEqualTo(Boolean.TRUE);
    }
}
