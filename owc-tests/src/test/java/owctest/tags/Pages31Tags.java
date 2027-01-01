package owctest.tags;

import java.util.ArrayList;
import java.util.List;

import java.io.IOException;

import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;
import jakarta.servlet.jsp.JspException;
import jakarta.servlet.jsp.JspWriter;
import jakarta.servlet.jsp.tagext.SimpleTagSupport;
import jakarta.servlet.jsp.tagext.BodyContent;
import jakarta.servlet.jsp.tagext.BodyTagSupport;
import jakarta.servlet.jsp.tagext.TagSupport;
import jakarta.servlet.jsp.tagext.TryCatchFinally;

/**
 * Pages 3.1 回归用标签处理器：
 * <ul>
 *   <li>{@link TcfTag} + {@link ThrowTag}：{@link TryCatchFinally} 生命周期（TCK tryCatchFinallyTest）；</li>
 *   <li>{@link BodyProbeTag}：BodyTag 的 setBodyContent/doInitBody/doAfterBody 调用序列（空/纯空白 body）；</li>
 *   <li>{@link TldSessionListener}：TLD {@code <listener>} 注册的 HttpSessionListener（TCK listenerTldTest）。</li>
 * </ul>
 */
public final class Pages31Tags {

    private Pages31Tags() {
    }

    @SuppressWarnings("unchecked")
    private static void add(Object holder, String key, String value) {
        List<String> list = holder instanceof jakarta.servlet.jsp.PageContext pc
                ? (List<String>) pc.getAttribute(key) : null;
        if (list == null) {
            list = new ArrayList<>();
            ((jakarta.servlet.jsp.PageContext) holder).setAttribute(key, list);
        }
        list.add(value);
    }

    public static class TcfTag extends BodyTagSupport implements TryCatchFinally {
        private static final long serialVersionUID = 1L;
        private String location = "body";

        public void setLocation(String location) throws JspException {
            this.location = location;
            if ("attribute".equals(location)) {
                this.location = "body";
                throw new JspException("attribute");
            }
        }

        @Override
        public int doStartTag() throws JspException {
            if ("doStartTag".equals(location)) {
                throw new JspException("doStartTag");
            }
            return EVAL_BODY_BUFFERED;
        }

        @Override
        public void doInitBody() throws JspException {
            if ("doInitBody".equals(location)) {
                throw new JspException("doInitBody");
            }
        }

        @Override
        public int doAfterBody() throws JspException {
            if ("doAfterBody".equals(location)) {
                throw new JspException("doAfterBody");
            }
            return SKIP_BODY;
        }

        @Override
        public int doEndTag() throws JspException {
            if ("doEndTag".equals(location)) {
                throw new JspException("doEndTag");
            }
            return EVAL_PAGE;
        }

        @Override
        public void doCatch(Throwable t) throws Throwable {
            add(pageContext, "tcfCatch", String.valueOf(t.getMessage()));
        }

        @Override
        public void doFinally() {
            add(pageContext, "tcfFinally", location);
            location = "body";
        }
    }

    public static class ThrowTag extends TagSupport {
        private static final long serialVersionUID = 1L;

        @Override
        public int doEndTag() throws JspException {
            throw new JspException("body");
        }
    }

    public static class BodyProbeTag extends BodyTagSupport {
        private static final long serialVersionUID = 1L;

        public void setX(String x) {
            // optional attribute used to exercise jsp:attribute-only bodies
        }

        @Override
        public int doStartTag() throws JspException {
            pageContext.setAttribute("probe", new ArrayList<String>());
            add(pageContext, "probe", "doStartTag");
            return EVAL_BODY_BUFFERED;
        }

        @Override
        public void setBodyContent(BodyContent b) {
            super.setBodyContent(b);
            add(pageContext, "probe", "setBodyContent");
        }

        @Override
        public void doInitBody() throws JspException {
            add(pageContext, "probe", "doInitBody");
        }

        @Override
        public int doAfterBody() throws JspException {
            add(pageContext, "probe", "doAfterBody");
            return SKIP_BODY;
        }

        @Override
        public int doEndTag() throws JspException {
            add(pageContext, "probe", "doEndTag");
            return EVAL_PAGE;
        }
    }

    /**
     * BodyTag：与 Struts ComponentTagSupport 同构——doStartTag 返回 EVAL_BODY_BUFFERED，
     * 在 doEndTag 中读取 getBodyContent().getString() 作为参数（不回写页面）。
     * 用于回归 &lt;s:include&gt;/&lt;s:param&gt; 的 body 文本泄露：容器不得在 doEndTag 前自动写回缓冲 body。
     */
    public static class BodySinkTag extends BodyTagSupport {
        private static final long serialVersionUID = 1L;

        @Override
        public int doStartTag() {
            return EVAL_BODY_BUFFERED;
        }

        @Override
        public int doEndTag() throws JspException {
            String body = getBodyContent() == null ? "" : getBodyContent().getString();
            pageContext.setAttribute("capturedBody", body.trim());
            return EVAL_PAGE;
        }
    }

    /** SimpleTag：执行 body（输出原文）并可选输出 value 属性；用于 XML 语法 tagdependent body 测试。 */
    public static class TagdepEchoTag extends SimpleTagSupport {
        private String value;

        public void setValue(String value) {
            this.value = value;
        }

        @Override
        public void doTag() throws JspException, IOException {
            JspWriter out = getJspContext().getOut();
            if (getJspBody() != null) {
                getJspBody().invoke(out);
            }
            if (value != null) {
                out.write("|ATTR=" + value);
            }
        }
    }

    public static class TldSessionListener implements HttpSessionListener {
        @Override
        public void sessionCreated(HttpSessionEvent event) {
            event.getSession().setAttribute("tld.session.created", "session created by TLD listener");
        }

        @Override
        public void sessionDestroyed(HttpSessionEvent event) {
            // no-op
        }
    }
}
