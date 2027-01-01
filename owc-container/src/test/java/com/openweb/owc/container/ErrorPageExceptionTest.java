package com.openweb.owc.container;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;

import jakarta.servlet.ServletException;

import org.junit.jupiter.api.Test;

/**
 * P2-2：error-page 包装异常语义回归（Servlet 6.0 §10.1 / TCK errorpage1 vs wrappedException）：
 * 命中 {@code <exception-type>} 的异常若被注册则报告 wrapper 本身（不得二次 rootCause 解包）；
 * 仅按 root cause 命中或仅按 status 回退时才报告 {@code ServletException.getRootCause()} 解包结果。
 */
class ErrorPageExceptionTest {

    static class TestException extends Exception {
        private static final long serialVersionUID = 1L;

        TestException() {
            super("test root");
        }
    }

    static class TestServletException extends ServletException {
        private static final long serialVersionUID = 1L;

        TestServletException(Throwable root) {
            super("wrapper", root);
        }
    }

    private static StandardContext context() {
        ServletContainer container = new ServletContainer("", "localhost", null);
        return container.context();
    }

    @Test
    void wrapperRegisteredReportsWrapperItselfWithoutSecondUnwrap() {
        StandardContext ctx = context();
        ctx.addErrorPage(TestServletException.class, "/wrapper");
        TestException root = new TestException();
        TestServletException wrapper = new TestServletException(root);

        assertThat(ctx.findErrorPage(500, wrapper)).isEqualTo("/wrapper");
        // errorpage1：按 wrapper 类型命中 → ERROR_EXCEPTION 报告 wrapper（不得再解包成 TestException）。
        assertThat(ctx.errorPageException(wrapper)).isSameAs(wrapper);
    }

    @Test
    void rootCauseRegisteredReportsRootCause() {
        StandardContext ctx = context();
        ctx.addErrorPage(TestException.class, "/root");
        TestException root = new TestException();
        TestServletException wrapper = new TestServletException(root);

        assertThat(ctx.findErrorPage(500, wrapper)).isEqualTo("/root");
        // wrappedExceptionTest：仅按 root cause 命中 → 报告 root cause。
        assertThat(ctx.errorPageException(wrapper)).isSameAs(root);
    }

    @Test
    void statusOnlyFallbackReportsRootCause() {
        StandardContext ctx = context();
        ctx.addErrorPage(500, "/status");
        TestException root = new TestException();
        TestServletException wrapper = new TestServletException(root);

        assertThat(ctx.findErrorPage(500, wrapper)).isEqualTo("/status");
        assertThat(ctx.errorPageException(wrapper)).isSameAs(root);
    }

    @Test
    void nestedServletExceptionChainUsesSharedRootCauseHelper() {
        StandardContext ctx = context();
        ctx.addErrorPage(IllegalStateException.class, "/ise");
        IllegalStateException root = new IllegalStateException("root");
        ServletException middle = new ServletException(root);
        ServletException outer = new ServletException(middle);

        assertThat(ctx.findErrorPage(500, outer)).isEqualTo("/ise");
        assertThat(ctx.errorPageException(outer)).isSameAs(root);
    }

    @Test
    void nonServletExceptionCauseChainIsTraversedForMatchingButRootFallbackStaysOuter() {
        StandardContext ctx = context();
        ctx.addErrorPage(IOException.class, "/io");
        IOException io = new IOException("io");
        RuntimeException outer = new RuntimeException("outer", io);

        // 链遍历仍走 getCause() 命中 IOException 映射；errorPageException 报告命中的 IOException。
        assertThat(ctx.findErrorPage(500, outer)).isEqualTo("/io");
        assertThat(ctx.errorPageException(outer)).isSameAs(io);

        // 无映射、仅 status 回退：rootCause 不解普通 RuntimeException 的 getCause() 链 → 返回外层异常本身。
        StandardContext plain = context();
        plain.addErrorPage(500, "/status");
        assertThat(plain.errorPageException(outer)).isSameAs(outer);
    }
}
