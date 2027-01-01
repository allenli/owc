package owctest.tags;

import java.io.IOException;

import jakarta.el.MethodExpression;
import jakarta.el.ValueExpression;
import jakarta.servlet.jsp.JspException;
import jakarta.servlet.jsp.JspWriter;
import jakarta.servlet.jsp.tagext.JspFragment;
import jakarta.servlet.jsp.tagext.SimpleTagSupport;
import jakarta.servlet.jsp.tagext.TagSupport;

/**
 * OWC JSP P2 集成测试用自定义标签：fragment 属性（SimpleTag / 经典 Tag）、JspFragment setter、
 * 类型属性、带 body 的 fragment 组合等。
 */
public final class P2Tags {

    private P2Tags() {
    }

    /** SimpleTag：fragment 属性 → JspFragment setter 直接 invoke（<f>fragment</f>）。 */
    public static class FragEchoTag extends SimpleTagSupport {
        private JspFragment frag;

        public void setFrag(JspFragment frag) {
            this.frag = frag;
        }

        @Override
        public void doTag() throws JspException, IOException {
            JspWriter out = getJspContext().getOut();
            out.write("<f>");
            if (frag == null) {
                out.write("NULL");
            } else {
                frag.invoke(out);
            }
            out.write("</f>");
        }
    }

    /** SimpleTag：fragment 属性 + body（(fragment|body)）。 */
    public static class FragBodyTag extends SimpleTagSupport {
        private JspFragment frag;

        public void setFrag(JspFragment frag) {
            this.frag = frag;
        }

        @Override
        public void doTag() throws JspException, IOException {
            JspWriter out = getJspContext().getOut();
            out.write("(");
            if (frag != null) {
                frag.invoke(out);
            }
            out.write("|");
            if (getJspBody() != null) {
                getJspBody().invoke(out);
            }
            out.write(")");
        }
    }

    /** SimpleTag：只执行 body（用于测试 body 内的 <jsp:invoke> fragment 作用域）。 */
    public static class WithFragTag extends SimpleTagSupport {
        private JspFragment frag;

        public void setFrag(JspFragment frag) {
            this.frag = frag;
        }

        @Override
        public void doTag() throws JspException, IOException {
            JspWriter out = getJspContext().getOut();
            out.write("[");
            if (getJspBody() != null) {
                getJspBody().invoke(out);
            }
            out.write("]");
        }
    }

    /** 经典 Tag：fragment 属性 setter，收到 JspFragment 后在 doStartTag 内 invoke。 */
    public static class ClassicFragTag extends TagSupport {
        private JspFragment frag;

        public void setFrag(JspFragment frag) {
            this.frag = frag;
        }

        @Override
        public int doStartTag() throws JspException {
            try {
                if (frag != null) {
                    frag.invoke(pageContext.getOut());
                }
            } catch (IOException e) {
                throw new JspException(e);
            }
            return SKIP_BODY;
        }
    }

    /** 真 deferred（2026-12-25）：ValueExpression 属性（deferred-value）。打印值 + expected type。 */
    public static class DeferredValueTag extends SimpleTagSupport {
        private ValueExpression value;

        public void setValue(ValueExpression value) {
            this.value = value;
        }

        @Override
        public void doTag() throws JspException, IOException {
            JspWriter out = getJspContext().getOut();
            Object v = value == null ? null : value.getValue(getJspContext().getELContext());
            out.write("dv=[" + v + "]|type=" + (value == null ? "null" : value.getExpectedType().getSimpleName()));
        }
    }

    /**
     * Dynamic Attribute or Deferred Expression（JSP 3.1 §2.3.5）：TLD 同时声明 rtexprvalue=true +
     * deferred-value。setter 按规范接收 {@code Object} 并用 instanceof 区分：{@code #{...}} 得到
     * {@code ValueExpression}，{@code ${...}} / {@code <%= %>} 得到立即求值结果。JSTL 1.2 c:set 同型。
     */
    public static class DeferredOrImmediateTag extends SimpleTagSupport {
        private Object value;

        public void setValue(Object value) {
            this.value = value;
        }

        @Override
        public void doTag() throws JspException, IOException {
            JspWriter out = getJspContext().getOut();
            if (value instanceof ValueExpression ve) {
                Object v = ve.getValue(getJspContext().getELContext());
                out.write("dvr=[" + v + "]|kind=Deferred|type=" + ve.getExpectedType().getSimpleName());
            } else {
                out.write("dvr=[" + value + "]|kind=Immediate|type="
                        + (value == null ? "null" : value.getClass().getSimpleName()));
            }
        }
    }

    /** 真 deferred（2026-12-25）：MethodExpression（deferred-method）+ ValueExpression（deferred-value）。 */
    public static class DeferredMethodTag extends SimpleTagSupport {
        private MethodExpression hello;
        private ValueExpression name;

        public void setHello(MethodExpression hello) {
            this.hello = hello;
        }

        public void setName(ValueExpression name) {
            this.name = name;
        }

        @Override
        public void doTag() throws JspException, IOException {
            JspWriter out = getJspContext().getOut();
            Object nameVal = name == null ? null : name.getValue(getJspContext().getELContext());
            Object result = hello.invoke(getJspContext().getELContext(), new Object[] {nameVal});
            out.write("dm=[" + result + "]|name=[" + nameVal + "]");
        }
    }

    /** MethodExpression 的目标 bean。 */
    public static class Greeter {
        public String hello(String who) {
            return "hi " + who;
        }

        public String hello() {
            return "hi";
        }
    }

    /** SimpleTag：int 属性（类型转换）+ String 属性。 */
    public static class NumberTag extends SimpleTagSupport {
        private int n;
        private String label = "";

        public void setN(int n) {
            this.n = n;
        }

        public void setLabel(String label) {
            this.label = label;
        }

        @Override
        public void doTag() throws JspException, IOException {
            getJspContext().getOut().write(label + "=" + (n * 2));
        }
    }
}
