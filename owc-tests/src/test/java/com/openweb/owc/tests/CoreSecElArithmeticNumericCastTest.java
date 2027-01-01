package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.openweb.owc.jsp.ElEvaluator;

/**
 * 安全回归（CodeQL java/tainted-numeric-cast #21/#22）：{@code ElEvaluator} 的整数除法分支
 * 不得先把整型操作数转成 {@code double} 再 {@code (long)} 窄化（大整数精度丢失，且受 EL 输入影响）。
 * 同时锁定 EL 算术语义：整除返回 Long、非整除回退 double、负数、除零、大数、取余与混合类型。
 */
class CoreSecElArithmeticNumericCastTest {

    private static ElEvaluator.Context context(Map<String, Object> vars) {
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

    private static Object eval(String expr) {
        return ElEvaluator.evaluate(expr, context(Map.of()));
    }

    private static Object eval(String expr, Map<String, Object> vars) {
        return ElEvaluator.evaluate(expr, context(vars));
    }

    private static Map<String, Object> vars(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    // ------------------------------------------------------------------
    // 整数除法语义：整除 → Long；非整除 → Double
    // ------------------------------------------------------------------

    @Test
    void integralDivisionKeepsLongWhenExactOtherwiseDouble() {
        assertThat(eval("10 / 2")).isEqualTo(5L);
        assertThat(eval("10 / 4")).isEqualTo(2.5d);
        assertThat(eval("-10 / 2")).isEqualTo(-5L);
        assertThat(eval("-10 / 4")).isEqualTo(-2.5d);
        assertThat(eval("10 / -2")).isEqualTo(-5L);
        assertThat(eval("10 / -4")).isEqualTo(-2.5d);
        assertThat(eval("-10 / -2")).isEqualTo(5L);
        assertThat(eval("-10 / -4")).isEqualTo(2.5d);
        assertThat(eval("0 / 5")).isEqualTo(0L);
        assertThat(eval("7 / 3")).isInstanceOf(Double.class);
        assertThat(((Number) eval("7 / 3")).doubleValue()).isEqualTo(7.0 / 3.0);
        assertThat(eval("-7 / 3")).isInstanceOf(Double.class);
        assertThat(((Number) eval("-7 / 3")).doubleValue()).isEqualTo(-7.0 / 3.0);

        // 混合/非整型操作数（Double、字符串强制转换）沿用原 double 路径。
        assertThat(eval("10 / 4.0")).isEqualTo(2.5d);
        assertThat(eval("10.0 / 4")).isEqualTo(2.5d);
        assertThat(eval("'10' / '2'")).isEqualTo(5.0d);
    }

    // ------------------------------------------------------------------
    // 除零：double 语义（±Infinity / NaN），不得抛 ArithmeticException
    // ------------------------------------------------------------------

    @Test
    void integralDivisionByZeroFallsBackToDoubleSemantics() {
        assertThat(eval("10 / 0")).isEqualTo(Double.POSITIVE_INFINITY);
        assertThat(eval("-10 / 0")).isEqualTo(Double.NEGATIVE_INFINITY);
        assertThat(eval("0 / 0")).isInstanceOf(Double.class);
        assertThat(((Double) eval("0 / 0")).isNaN()).isTrue();
    }

    // ------------------------------------------------------------------
    // 大整数：long 计算，避免 double 精度丢失（原实现 2^53+1 会丢 1）
    // ------------------------------------------------------------------

    @Test
    void largeIntegralOperandsAreComputedAsLongWithoutDoublePrecisionLoss() {
        // 2^53+1：超出 double 精确整数范围。整除判定与结果都必须基于 long 值。
        assertThat(eval("9007199254740993 / 1")).isEqualTo(9007199254740993L);
        assertThat(eval("9007199254740993 % 2")).isEqualTo(1L);
        // 2^53+1 不能被 2 整除 → 回退 double（(double)(2^53+1) = 2^53 → /2 = 2^52）。
        assertThat(eval("9007199254740993 / 2")).isInstanceOf(Double.class);
        assertThat(((Number) eval("9007199254740993 / 2")).doubleValue()).isEqualTo(4503599627370496.0d);

        // Long.MAX_VALUE：除以 1 返回精确 Long；偶数 2^63-2 除以 2 的整除判定与结果都不得被 double 舍入。
        assertThat(eval("9223372036854775807 / 1")).isEqualTo(Long.MAX_VALUE);
        // Long.MAX_VALUE 为奇数 → 除以 2 非整除，回退 double（旧实现同样回退，但整除判定基于被舍入的 double）。
        assertThat(eval("9223372036854775807 / 2")).isInstanceOf(Double.class);
        assertThat(((Number) eval("9223372036854775807 / 2")).doubleValue())
                .isEqualTo((double) Long.MAX_VALUE / 2.0d);
        assertThat(eval("9223372036854775806 / 2")).isEqualTo(4611686018427387903L);
        // Long.MAX_VALUE 不能被 3 整除 → 回退 double。
        assertThat(eval("9223372036854775807 / 3")).isInstanceOf(Double.class);
        assertThat(((Number) eval("9223372036854775807 / 3")).doubleValue())
                .isEqualTo((double) Long.MAX_VALUE / 3.0d);

        // 大数取余同样基于 long：
        assertThat(eval("9223372036854775807 % 2")).isEqualTo(1L);
        assertThat(eval("9223372036854775806 % 2")).isEqualTo(0L);
        assertThat(eval("9223372036854775807 % 3")).isEqualTo(Long.MAX_VALUE % 3L);
        assertThat(eval("9007199254740993 % 3")).isEqualTo(9007199254740993L % 3L);
    }

    // ------------------------------------------------------------------
    // 受请求/上下文影响的变量（CodeQL 污点源）：用户可控 long 走同一安全路径
    // ------------------------------------------------------------------

    @Test
    void userControlledLongVariablesUseLongDivisionAndModulo() {
        Map<String, Object> big = vars("l", 9007199254740993L, "r", 1L);
        assertThat(eval("l / r", big)).isEqualTo(9007199254740993L);

        Map<String, Object> even = vars("l", Long.MAX_VALUE - 1, "r", 2L);
        assertThat(eval("l / r", even)).isEqualTo(4611686018427387903L);
        assertThat(eval("l % r", even)).isEqualTo(0L);

        Map<String, Object> odd = vars("l", Long.MAX_VALUE, "r", 2L);
        assertThat(eval("l / r", odd)).isInstanceOf(Double.class);
        assertThat(eval("l % r", odd)).isEqualTo(1L);

        Map<String, Object> nonDivisible = vars("l", 10L, "r", 4L);
        assertThat(eval("l / r", nonDivisible)).isEqualTo(2.5d);

        Map<String, Object> zero = vars("l", 10L, "r", 0L);
        assertThat(eval("l / r", zero)).isEqualTo(Double.POSITIVE_INFINITY);

        // 用户可控字符串被 number() 强转为 double → 非整型分支，语义不变。
        Map<String, Object> strings = vars("l", "10", "r", "2");
        assertThat(eval("l / r", strings)).isEqualTo(5.0d);
    }

    // ------------------------------------------------------------------
    // 取余与 + / - / * 的既有语义保持不变
    // ------------------------------------------------------------------

    @Test
    void moduloAndAdditiveMultiplicativeSemanticsUnchanged() {
        assertThat(eval("10 % 3")).isEqualTo(1L);
        assertThat(eval("-10 % 3")).isEqualTo(-1L);
        assertThat(eval("10 % -3")).isEqualTo(1L);
        assertThat(eval("-10 % -3")).isEqualTo(-1L);
        // 除零保留历史行为（double NaN → long 0），不抛异常。
        assertThat(eval("10 % 0")).isEqualTo(0L);
        assertThat(eval("10 % 4.0")).isEqualTo(2.0d);

        assertThat(eval("1 + 2")).isEqualTo(3L);
        assertThat(eval("5 - 8")).isEqualTo(-3L);
        assertThat(eval("6 * 7")).isEqualTo(42L);
        assertThat(eval("1 + 2.5")).isEqualTo(3.5d);
        assertThat(eval("'a' + 1")).isEqualTo("a1");
    }
}
