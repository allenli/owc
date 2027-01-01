package com.openweb.owc.jsp.runtime;

import java.io.IOException;
import java.io.Writer;

import jakarta.servlet.jsp.JspContext;
import jakarta.servlet.jsp.JspException;
import jakarta.servlet.jsp.JspWriter;
import jakarta.servlet.jsp.PageContext;
import jakarta.servlet.jsp.tagext.JspFragment;

/**
 * {@link JspFragment} 实现：把生成代码里的一段标签体回调包装成 {@code JspFragment}
 * （{@code SimpleTag} 的 {@code getJspBody().invoke(writer)} 用）。
 */
public final class JspFragmentImpl extends JspFragment {

    /** 标签体回调（生成代码的匿名实现；{@code out} 即体输出目标）。 */
    @FunctionalInterface
    public interface Body {
        void invoke(JspWriter out) throws Exception;
    }

    private final JspContext jspContext;
    private final Body body;

    public JspFragmentImpl(JspContext jspContext, Body body) {
        this.jspContext = jspContext;
        this.body = body;
    }

    /** 由生成代码的 {@link TagBody} 回调构造 fragment（供 {@code <jsp:attribute>} / 属性片段使用）。 */
    public static JspFragmentImpl of(JspContext jspContext, TagBody body) {
        return new JspFragmentImpl(jspContext, body::invoke);
    }

    @Override
    public JspContext getJspContext() {
        return jspContext;
    }

    @Override
    public void invoke(Writer writer) throws JspException, IOException {
        JspWriter target;
        if (writer == null) {
            target = jspContext.getOut();
        } else if (writer instanceof JspWriter jw) {
            target = jw;
        } else {
            target = new JspWriterImpl(writer, 8192, true);
        }
        PageContextImpl pc = jspContext instanceof PageContextImpl impl ? impl : null;
        if (pc != null) {
            pc.pushOut(target);
        }
        try {
            body.invoke(target);
        } catch (JspException e) {
            throw e;
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new JspException(e);
        } finally {
            if (pc != null) {
                pc.popOut();
            }
            if (target instanceof JspWriterImpl jwi && writer != null && !(writer instanceof JspWriter)) {
                jwi.flushBuffer();
            }
        }
    }

    /** 供 SimpleTag 实现自行调用 {@code invoke(null)} 时使用 public API（{@link PageContext} 兼容）。 */
    public PageContext pageContext() {
        return jspContext instanceof PageContext pc ? pc : null;
    }
}
