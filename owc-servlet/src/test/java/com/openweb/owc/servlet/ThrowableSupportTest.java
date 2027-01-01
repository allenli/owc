package com.openweb.owc.servlet;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;

import jakarta.servlet.ServletException;

import org.junit.jupiter.api.Test;

/**
 * P2-2：{@code ContainerAdapter.rootCause} 与 {@code StandardContext.errorPageException} 共用的
 * {@link ThrowableSupport} 单一实现回归：{@code ServletException.getRootCause()} 解包、自引用/深度上限、
 * 以及 error-page 异常链遍历顺序（{@code getRootCause()} 优先于 {@code getCause()}）。
 */
class ThrowableSupportTest {

    /** getRootCause() 返回自身（模拟恶意/异常 ServletException 链）。 */
    static final class SelfRootServletException extends ServletException {
        private static final long serialVersionUID = 1L;

        @Override
        public Throwable getRootCause() {
            return this;
        }
    }

    @Test
    void nullAndPlainExceptionsAreReturnedAsIs() {
        assertThat(ThrowableSupport.rootCause(null)).isNull();
        RuntimeException plain = new RuntimeException("plain");
        assertThat(ThrowableSupport.rootCause(plain)).isSameAs(plain);
        // 非 ServletException 的 getCause() 链不在此解包（只有 ServletException.getRootCause() 才下钻）。
        RuntimeException withCause = new RuntimeException("outer", new IOException("io"));
        assertThat(ThrowableSupport.rootCause(withCause)).isSameAs(withCause);
    }

    @Test
    void unwrapsNestedServletExceptionRootCausesOnly() {
        IllegalStateException root = new IllegalStateException("root");
        ServletException inner = new ServletException(root);
        ServletException outer = new ServletException(inner);
        assertThat(ThrowableSupport.rootCause(outer)).isSameAs(root);

        // root cause 恰好是 ServletException 时继续下钻。
        ServletException terminal = new ServletException("terminal");
        assertThat(ThrowableSupport.rootCause(new ServletException(terminal))).isSameAs(terminal);
    }

    @Test
    void selfReferentialRootCauseStopsImmediately() {
        SelfRootServletException self = new SelfRootServletException();
        assertThat(ThrowableSupport.rootCause(self)).isSameAs(self);
    }

    @Test
    void rootCauseDepthIsCappedAt16() {
        Throwable expected = new IllegalStateException("deep");
        Throwable current = expected;
        for (int i = 0; i < 20; i++) {
            current = new ServletException(current);
        }
        Throwable result = ThrowableSupport.rootCause(current);
        // 最多下钻 16 层；20 层链的解包结果不是最深处异常，且仍为 ServletException。
        assertThat(result).isNotSameAs(expected);
        assertThat(result).isInstanceOf(ServletException.class);
        // 16 层链恰好到达最深处。
        Throwable exact = expected;
        for (int i = 0; i < 16; i++) {
            exact = new ServletException(exact);
        }
        assertThat(ThrowableSupport.rootCause(exact)).isSameAs(expected);
    }

    @Test
    void errorChainLinkPrefersServletRootCauseOverCause() {
        IOException cause = new IOException("cause");
        IllegalStateException root = new IllegalStateException("root");
        ServletException se = new ServletException("msg", cause);
        // ServletException.getRootCause() == cause（构造器设置）；优先于普通 cause。
        assertThat(ThrowableSupport.nextErrorChainLink(se)).isSameAs(cause);

        ServletException rootOnly = new ServletException(root);
        assertThat(ThrowableSupport.nextErrorChainLink(rootOnly)).isSameAs(root);

        RuntimeException plain = new RuntimeException("outer", new IOException("io"));
        assertThat(ThrowableSupport.nextErrorChainLink(plain)).isInstanceOf(IOException.class);

        RuntimeException noCause = new RuntimeException("none");
        assertThat(ThrowableSupport.nextErrorChainLink(noCause)).isNull();
    }
}
