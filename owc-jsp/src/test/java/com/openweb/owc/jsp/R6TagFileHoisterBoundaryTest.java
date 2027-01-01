package com.openweb.owc.jsp;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * R6/N6 边界：{@link PageLocalHoister} 接入 tag 文件 {@code doTag} 后的语义边界（单元级）。
 *
 * <p>与页面 {@code _jspService} 共享同一套重写规则（预声明名字只用于标记隐式对象的未声明引用；
 * 脚本里显式声明的局部变量会覆盖同名预声明并照常参与提升）。tag 文件的隐式对象集合是
 * {@code jspContext} / {@code _owcBody} 与页面共享的 {@code request}/{@code response}/{@code session}/
 * {@code pageContext}/{@code out}/{@code application}/{@code config}，没有 {@code page} /
 * {@code exception} / {@code _owcHandled}。另记录两类保守边界：
 * 增强 for 变量不提升；只被 Java lambda 捕获（不在 {@code TagBody} 边界内）的非 effectively-final
 * 局部变量不在本类修复范围（由 javac 按 Java 语义处理）。</p>
 */
class R6TagFileHoisterBoundaryTest {

    private static final String EXEC = "com.openweb.owc.jsp.runtime.TagRuntime.execute(pageContext, \"u\", \"t\", "
            + "new String[]{}, new Object[]{}, new com.openweb.owc.jsp.runtime.TagBody() "
            + "{ public void invoke(jakarta.servlet.jsp.JspWriter out) throws java.lang.Exception {";

    @Test
    void tagFileAndPageUseSameRewriteRulesForDeclaredLocals() {
        String body = """
                int page = 0;
                int exception = 0;
                if (%s
                page = page + 1;
                exception = page;
                out.print(exception);
                } }, "jspid_1")) { return; }
                out.print(page);
                """.formatted(EXEC);

        // 显式声明的局部变量覆盖同名预声明（页面 page/exception 是隐式对象；tag 文件里它们只是普通局部变量），
        // 两种入口的重写规则完全一致。
        PageLocalHoister.Result tagFile = PageLocalHoister.hoistTagFile(body);
        assertThat(tagFile.fields()).containsExactly("int _owcV1", "int _owcV2");
        assertThat(tagFile.code())
                .contains("_owcLocals._owcV1 = 0;")
                .contains("_owcLocals._owcV2 = 0;")
                .contains("_owcLocals._owcV1 = _owcLocals._owcV1 + 1;")
                .contains("_owcLocals._owcV2 = _owcLocals._owcV1;")
                .contains("out.print(_owcLocals._owcV2);")
                .contains("out.print(_owcLocals._owcV1);");

        PageLocalHoister.Result page = PageLocalHoister.hoist(body);
        assertThat(page.fields()).isEqualTo(tagFile.fields());
        assertThat(page.code()).isEqualTo(tagFile.code());
    }

    @Test
    void tagFileEnhancedForVariableIsConservativelyNotHoisted() {
        String body = """
                for (String s : new String[]{"a"}) {
                if (%s
                out.print(s);
                } }, "jspid_1")) { return; }
                }
                """.formatted(EXEC);
        PageLocalHoister.Result r = PageLocalHoister.hoistTagFile(body);
        assertThat(r.fields()).isEmpty();
        assertThat(r.code()).isEqualTo(body);
    }

    @Test
    void tagFileJavaLambdaOnlyCaptureOutsideTagBodyIsNotHoisted() {
        // 语义边界：PageLocalHoister 只修复匿名 TagBody 捕获边界；仅由 Java lambda 捕获的非
        // effectively-final 局部变量（x 在 lambda 之后被重新赋值）不由本类提升，仍由 javac 报错，
        // 与页面 _jspService 一致（tag 文件不引入额外 magic）。无 TagBody 时直接原样返回。
        String body = """
                int x = 0;
                java.util.function.IntSupplier s = () -> x;
                x = 1;
                out.print(s.getAsInt());
                """;
        PageLocalHoister.Result r = PageLocalHoister.hoistTagFile(body);
        assertThat(r.fields()).isEmpty();
        assertThat(r.code()).isEqualTo(body);
    }

    @Test
    void tagFileLocalDeclaredInsideOuterTagBodyCapturedByNestedTagBodyIsHoisted() {
        // 标签体内声明的局部变量再被嵌套标签体捕获并赋值：同样非 effectively final。提升到 doTag 的
        // holder 后，外层/内层匿名 TagBody 都捕获同一个 effectively-final 的 _owcLocals 引用。
        String nestedExec = "com.openweb.owc.jsp.runtime.TagRuntime.execute(pageContext, \"u\", \"inner\", "
                + "new String[]{}, new Object[]{}, new com.openweb.owc.jsp.runtime.TagBody() "
                + "{ public void invoke(jakarta.servlet.jsp.JspWriter out) throws java.lang.Exception {";
        String body = """
                if (%s
                int inner = 0;
                if (%s
                inner = inner + 1;
                out.print("inner=" + inner);
                } }, "jspid_2")) { if (true) { throw new jakarta.servlet.jsp.SkipPageException(); } }
                out.print("after=" + inner);
                } }, "jspid_1")) { if (true) { throw new jakarta.servlet.jsp.SkipPageException(); } }
                """.formatted(EXEC, nestedExec);
        PageLocalHoister.Result r = PageLocalHoister.hoistTagFile(body);
        assertThat(r.fields()).containsExactly("int _owcV1");
        assertThat(r.code())
                .contains("_owcLocals._owcV1 = 0;")
                .contains("_owcLocals._owcV1 = _owcLocals._owcV1 + 1;")
                .contains("out.print(\"inner=\" + _owcLocals._owcV1);")
                .contains("out.print(\"after=\" + _owcLocals._owcV1);");
    }
}
