package owctest.tags;

import java.io.IOException;

import jakarta.servlet.jsp.JspException;
import jakarta.servlet.jsp.JspWriter;
import jakarta.servlet.jsp.tagext.BodyTagSupport;
import jakarta.servlet.jsp.tagext.DynamicAttributes;
import jakarta.servlet.jsp.tagext.SimpleTagSupport;
import jakarta.servlet.jsp.tagext.TagSupport;

/**
 * OWC JSP taglib 集成测试用的自定义标签（TLD 里 tag-class 指向 {@code owctest.tags.TestTags$Xxx}）。
 */
public final class TestTags {

    private TestTags() {
    }

    /** SimpleTag：把 value 原样写出。 */
    public static class EchoTag extends SimpleTagSupport {
        private String value;

        public void setValue(String value) {
            this.value = value;
        }

        @Override
        public void doTag() throws JspException, IOException {
            getJspContext().getOut().write(value == null ? "" : value);
        }
    }

    /** SimpleTag：包裹标签体（<b>body</b>）。 */
    public static class WrapTag extends SimpleTagSupport {
        @Override
        public void doTag() throws JspException, IOException {
            JspWriter out = getJspContext().getOut();
            out.write("<b>");
            if (getJspBody() != null) {
                getJspBody().invoke(out);
            }
            out.write("</b>");
        }
    }

    /** 经典 Tag：test=true → 输出标签体（EVAL_BODY_INCLUDE），否则跳过。 */
    public static class IfTag extends TagSupport {
        private boolean test;

        public void setTest(boolean test) {
            this.test = test;
        }

        @Override
        public int doStartTag() {
            return test ? EVAL_BODY_INCLUDE : SKIP_BODY;
        }
    }

    /** BodyTag：把标签体缓冲后重复 count 次（EVAL_BODY_BUFFERED / EVAL_BODY_AGAIN）。 */
    public static class RepeatTag extends BodyTagSupport {
        private int count;
        private int remaining;

        public void setCount(int count) {
            this.count = count;
        }

        @Override
        public int doStartTag() {
            remaining = count;
            return EVAL_BODY_BUFFERED;
        }

        @Override
        public int doAfterBody() throws JspException {
            if (remaining <= 0) {
                return SKIP_BODY;
            }
            try {
                getBodyContent().writeOut(getPreviousOut());
            } catch (IOException e) {
                throw new JspException(e);
            }
            remaining--;
            return remaining > 0 ? EVAL_BODY_AGAIN : EVAL_PAGE;
        }
    }

    /** 返回 SKIP_PAGE：页面剩余内容不再输出。 */
    public static class SkipPageTag extends TagSupport {
        @Override
        public int doEndTag() {
            return SKIP_PAGE;
        }
    }

    /** 动态属性：记录并通过 DynamicAttributes.setDynamicAttribute 收到的属性。 */
    public static class DynTag extends TagSupport implements DynamicAttributes {
        private final StringBuilder attrs = new StringBuilder();

        @Override
        public void setDynamicAttribute(String uri, String localName, Object value) {
            attrs.append(localName).append('=').append(value).append(';');
        }

        @Override
        public int doEndTag() throws JspException {
            try {
                pageContext.getOut().write("dyn:" + attrs);
            } catch (IOException e) {
                throw new JspException(e);
            }
            return EVAL_PAGE;
        }
    }

    /** 记录 parent 关系（验证 setParent 栈）。 */
    public static class ParentCheckTag extends SimpleTagSupport {
        @Override
        public void doTag() throws JspException, IOException {
            Object parent = getParent();
            getJspContext().getOut().write("parent=" + (parent == null ? "null" : parent.getClass().getSimpleName()));
        }
    }
}
