package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * R6 审计补齐：{@link PageLocalHoister} 的声明类型 / 赋值形态边界。
 *
 * <p>既有 {@code PageLocalHoisterTest} 只覆盖 {@code int} 局部 + 简单赋值；本测试补：
 * 泛型与数组类型声明、复合赋值（{@code +=}）、{@code for} 初始化子句里声明的循环变量
 * 被匿名 {@code TagBody} 捕获后仍被 for-update 改写（非 effectively final）、以及增强 for
 * 变量按设计保守不提升（文档化边界）。所有断言只针对 hoist 生成的文本，确认声明完整保留
 * （泛型/数组维数不丢）、引用全部重写、字段类型可直接放进 per-request 持有类。</p>
 */
class R6PageLocalHoisterBoundaryTest {

    private static final String EXEC = "com.openweb.owc.jsp.runtime.TagRuntime.execute(pageContext, \"u\", \"t\", "
            + "new String[]{}, new Object[]{}, new com.openweb.owc.jsp.runtime.TagBody() "
            + "{ public void invoke(jakarta.servlet.jsp.JspWriter out) throws java.lang.Exception {";

    @Test
    void hoistsGenericArrayAndCompoundAssignmentLocals() {
        String body = """
                java.util.List<String> names = new java.util.ArrayList<>();
                String[] parts = new String[]{"a"};
                int count = 0;
                if (%s
                names = new java.util.ArrayList<>();
                parts = new String[]{"b"};
                count += 3;
                out.println(names.size() + parts[0] + count);
                } }, "jspid_1")) { return; }
                names = new java.util.ArrayList<>();
                out.println(names.size() + parts[0] + count);
                """.formatted(EXEC);

        PageLocalHoister.Result r = PageLocalHoister.hoist(body);

        // 字段类型来自声明文本：泛型实参与数组维数必须完整保留（否则持有类字段无法声明）。
        assertThat(r.fields()).containsExactly(
                "java.util.List<String> _owcV1",
                "String[] _owcV2",
                "int _owcV3");
        assertThat(r.code())
                .contains("_owcLocals._owcV1 = new java.util.ArrayList<>();")
                .contains("_owcLocals._owcV2 = new String[]{\"b\"};")
                .contains("_owcLocals._owcV3 += 3;")
                .contains("out.println(_owcLocals._owcV1.size() + _owcLocals._owcV2[0] + _owcLocals._owcV3);")
                .doesNotContain("java.util.List<String> names")
                .doesNotContain("String[] parts")
                .doesNotContain("int count");
    }

    @Test
    void hoistsArrayInitializerShorthandAsNewArrayExpression() {
        // `int[] arr = {1, 2};` 是声明专有的数组初始化器速记；提升为字段赋值后必须改写为
        // `_owcLocals._owcV1 = new int[]{1, 2};`，否则生成 `= {1, 2};` 不是合法 Java。
        String body = """
                int[] arr = {1, 2};
                String[] names = {"a", "b"};
                if (%s
                arr = new int[]{3, 4};
                names = new String[]{"c"};
                out.print(arr[0] + names[0]);
                } }, "jspid_1")) { return; }
                arr = new int[]{5};
                out.print(arr[0]);
                """.formatted(EXEC);

        PageLocalHoister.Result r = PageLocalHoister.hoist(body);

        assertThat(r.fields()).containsExactly("int[] _owcV1", "String[] _owcV2");
        assertThat(r.code())
                .contains("_owcLocals._owcV1 = new int[]{1, 2};")
                .contains("_owcLocals._owcV2 = new String[]{\"a\", \"b\"};")
                .contains("_owcLocals._owcV1 = new int[]{3, 4};")
                .contains("_owcLocals._owcV1 = new int[]{5};")
                .doesNotContain("= {1, 2};")
                .doesNotContain("= {\"a\", \"b\"};");
    }

    @Test
    void hoistsForInitLoopVariableCapturedByTagBody() {
        // i 在 for-init 声明、在 for-update 被 ++（标签体外）→ 非 effectively final；
        // 标签体内读取 i 的匿名 TagBody 只有提升为持有对象字段才能通过 javac。
        String body = """
                for (int i = 0; i < 3; i++) {
                if (%s
                out.print(i);
                } }, "jspid_1")) { return; }
                }
                """.formatted(EXEC);

        PageLocalHoister.Result r = PageLocalHoister.hoist(body);

        assertThat(r.fields()).containsExactly("int _owcV1");
        assertThat(r.code())
                .contains("for (_owcLocals._owcV1 = 0; _owcLocals._owcV1 < 3; _owcLocals._owcV1++) {")
                .contains("out.print(_owcLocals._owcV1);")
                .doesNotContain("int i = 0");
    }

    @Test
    void enhancedForVariableIsConservativelyNotHoisted() {
        // 增强 for 变量按设计不提升（每轮迭代 effectively final，除非页面自己重新赋值）；
        // 这里只读 → 不产生持有字段、原文保持。
        String body = """
                for (String s : new String[]{"a"}) {
                if (%s
                out.print(s);
                } }, "jspid_1")) { return; }
                }
                """.formatted(EXEC);

        PageLocalHoister.Result r = PageLocalHoister.hoist(body);

        assertThat(r.fields()).isEmpty();
        assertThat(r.code()).isEqualTo(body);
    }
}
