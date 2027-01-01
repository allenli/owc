package owctest.tags;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.jsp.JspException;
import jakarta.servlet.jsp.tagext.BodyTagSupport;
import jakarta.servlet.jsp.tagext.DynamicAttributes;
import jakarta.servlet.jsp.tagext.SimpleTagSupport;
import jakarta.servlet.jsp.tagext.TagSupport;

/**
 * JSP tag pool 集成测试用自定义标签（TLD {@code /pooltags} 指向本类的嵌套类）。
 *
 * <p>每个 classic tag 都带实例编号（静态 {@code CREATED} 递增）与 {@code doStartTag}/{@code doEndTag}/
 * {@code release} 计数：测试据此验证「同键复用同一实例、每次调用 release 一次、属性/循环状态不串、
 * 异常实例不归还」。{@link SimpleCountTag} 是 SimpleTag，用于验证按 Jakarta Pages 3.0 §7.1.5 不缓存复用
 * （每次新建）。</p>
 */
public final class PoolTags {

    private PoolTags() {
    }

    /** classic Tag：输出 {@code [value#instanceId]}。 */
    public static class EchoTag extends TagSupport {
        static final AtomicInteger CREATED = new AtomicInteger();
        static final AtomicInteger STARTS = new AtomicInteger();
        static final AtomicInteger ENDS = new AtomicInteger();
        static final AtomicInteger RELEASES = new AtomicInteger();
        private final int instanceId = CREATED.incrementAndGet();
        private String value;

        public void setValue(String value) {
            this.value = value;
        }

        @Override
        public int doStartTag() throws JspException {
            STARTS.incrementAndGet();
            try {
                pageContext.getOut().write("[" + value + "#" + instanceId + "]");
            } catch (IOException e) {
                throw new JspException(e);
            }
            return SKIP_BODY;
        }

        @Override
        public int doEndTag() {
            ENDS.incrementAndGet();
            return EVAL_PAGE;
        }

        @Override
        public void release() {
            RELEASES.incrementAndGet();
            super.release();
        }

        public static void reset() {
            CREATED.set(0);
            STARTS.set(0);
            ENDS.set(0);
            RELEASES.set(0);
        }

        public static int created() {
            return CREATED.get();
        }

        public static int starts() {
            return STARTS.get();
        }

        public static int ends() {
            return ENDS.get();
        }

        public static int releases() {
            return RELEASES.get();
        }
    }

    /** classic Tag：先写自身 value 再 sleep（制造并发窗口），输出 {@code slow=[value#id]}；记录并发峰值。 */
    public static class SlowEchoTag extends TagSupport {
        static final AtomicInteger CREATED = new AtomicInteger();
        static final AtomicInteger ACTIVE = new AtomicInteger();
        static final AtomicInteger PEAK = new AtomicInteger();
        private final int instanceId = CREATED.incrementAndGet();
        private String value;

        public void setValue(String value) {
            this.value = value;
        }

        @Override
        public int doStartTag() throws JspException {
            int now = ACTIVE.incrementAndGet();
            PEAK.accumulateAndGet(now, Math::max);
            try {
                Thread.sleep(80L);
                pageContext.getOut().write("slow=[" + value + "#" + instanceId + "]");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new JspException(e);
            } catch (IOException e) {
                throw new JspException(e);
            } finally {
                ACTIVE.decrementAndGet();
            }
            return SKIP_BODY;
        }

        public static void reset() {
            CREATED.set(0);
            ACTIVE.set(0);
            PEAK.set(0);
        }

        public static int created() {
            return CREATED.get();
        }

        public static int peak() {
            return PEAK.get();
        }
    }

    /**
     * BodyTag：缓冲 body 重复 count 次，再写 {@code |id:count|}。
     * 复用后 {@code remaining} 必须在 doStartTag 重新初始化（否则次数串）。
     */
    public static class RepeatTag extends BodyTagSupport {
        static final AtomicInteger CREATED = new AtomicInteger();
        static final AtomicInteger RELEASES = new AtomicInteger();
        private final int instanceId = CREATED.incrementAndGet();
        private int count;
        private int remaining;

        public void setCount(int count) {
            this.count = count;
        }

        @Override
        public int doStartTag() {
            remaining = count;
            return count <= 0 ? SKIP_BODY : EVAL_BODY_BUFFERED;
        }

        @Override
        public int doAfterBody() throws JspException {
            try {
                getBodyContent().writeOut(getPreviousOut());
            } catch (IOException e) {
                throw new JspException(e);
            }
            remaining--;
            return remaining > 0 ? EVAL_BODY_AGAIN : SKIP_BODY;
        }

        @Override
        public int doEndTag() throws JspException {
            try {
                pageContext.getOut().write("|" + instanceId + ":" + count + "|");
            } catch (IOException e) {
                throw new JspException(e);
            }
            return EVAL_PAGE;
        }

        @Override
        public void release() {
            RELEASES.incrementAndGet();
            super.release();
        }

        public static void reset() {
            CREATED.set(0);
            RELEASES.set(0);
        }

        public static int created() {
            return CREATED.get();
        }

        public static int releases() {
            return RELEASES.get();
        }
    }

    /**
     * classic Tag：可选属性 value（字段默认 {@code DEFAULT}）/ suffix（默认空）。
     * 属性集合不同 → 必须不共享实例，否则省略的可选属性会读到上一次的残留。
     */
    public static class AttrTag extends TagSupport {
        static final AtomicInteger CREATED = new AtomicInteger();
        private final int instanceId = CREATED.incrementAndGet();
        private String value = "DEFAULT";
        private String suffix = "";

        public void setValue(String value) {
            this.value = value;
        }

        public void setSuffix(String suffix) {
            this.suffix = suffix;
        }

        @Override
        public int doStartTag() throws JspException {
            try {
                pageContext.getOut().write("attr=" + value + suffix + "#" + instanceId + ";");
            } catch (IOException e) {
                throw new JspException(e);
            }
            return SKIP_BODY;
        }

        public static void reset() {
            CREATED.set(0);
        }

        public static int created() {
            return CREATED.get();
        }
    }

    /** classic Tag：fail=true 时 doStartTag 抛异常（脏实例）；否则输出 {@code ok#id}。 */
    public static class FailTag extends TagSupport {
        static final AtomicInteger CREATED = new AtomicInteger();
        static final AtomicInteger STARTS = new AtomicInteger();
        static final AtomicInteger RELEASES = new AtomicInteger();
        private final int instanceId = CREATED.incrementAndGet();
        private boolean fail;

        public void setFail(boolean fail) {
            this.fail = fail;
        }

        @Override
        public int doStartTag() throws JspException {
            STARTS.incrementAndGet();
            if (fail) {
                throw new JspException("planned tag failure #" + instanceId);
            }
            try {
                pageContext.getOut().write("ok#" + instanceId);
            } catch (IOException e) {
                throw new JspException(e);
            }
            return SKIP_BODY;
        }

        @Override
        public void release() {
            RELEASES.incrementAndGet();
            super.release();
        }

        public static void reset() {
            CREATED.set(0);
            STARTS.set(0);
            RELEASES.set(0);
        }

        public static int created() {
            return CREATED.get();
        }

        public static int starts() {
            return STARTS.get();
        }

        public static int releases() {
            return RELEASES.get();
        }
    }

    /** classic Tag：嵌套包裹；输出 {@code <nID>body</nID>}（嵌套同一类必须拿到不同实例）。 */
    public static class NestTag extends TagSupport {
        static final AtomicInteger CREATED = new AtomicInteger();
        private final int instanceId = CREATED.incrementAndGet();

        @Override
        public int doStartTag() throws JspException {
            try {
                pageContext.getOut().write("<n" + instanceId + ">");
            } catch (IOException e) {
                throw new JspException(e);
            }
            return EVAL_BODY_INCLUDE;
        }

        @Override
        public int doEndTag() throws JspException {
            try {
                pageContext.getOut().write("</n" + instanceId + ">");
            } catch (IOException e) {
                throw new JspException(e);
            }
            return EVAL_PAGE;
        }

        public static void reset() {
            CREATED.set(0);
        }

        public static int created() {
            return CREATED.get();
        }
    }

    /**
     * classic Tag + DynamicAttributes：把动态属性累积到实例字段。因为无法通用重置实现类自行累积的状态，
     * 使用动态属性的调用不归还池（每次拿到干净实例）；两次请求不应看到累积串状态。
     */
    public static class DynTag extends TagSupport implements DynamicAttributes {
        static final AtomicInteger CREATED = new AtomicInteger();
        static final AtomicInteger RELEASES = new AtomicInteger();
        private final int instanceId = CREATED.incrementAndGet();
        private final StringBuilder attrs = new StringBuilder();

        @Override
        public void setDynamicAttribute(String uri, String localName, Object value) {
            attrs.append(localName).append('=').append(value).append(';');
        }

        @Override
        public int doEndTag() throws JspException {
            try {
                pageContext.getOut().write("dyn#" + instanceId + ":" + attrs);
            } catch (IOException e) {
                throw new JspException(e);
            }
            return EVAL_PAGE;
        }

        @Override
        public void release() {
            RELEASES.incrementAndGet();
            super.release();
        }

        public static void reset() {
            CREATED.set(0);
            RELEASES.set(0);
        }

        public static int created() {
            return CREATED.get();
        }

        public static int releases() {
            return RELEASES.get();
        }
    }

    /** SimpleTag：按规范不得池化——每次调用都应新建实例。 */
    public static class SimpleCountTag extends SimpleTagSupport {
        static final AtomicInteger CREATED = new AtomicInteger();
        static final AtomicInteger TAGS = new AtomicInteger();
        private final int instanceId = CREATED.incrementAndGet();
        private String value;

        public void setValue(String value) {
            this.value = value;
        }

        @Override
        public void doTag() throws JspException, IOException {
            TAGS.incrementAndGet();
            getJspContext().getOut().write("simple[" + value + "#" + instanceId + "]");
        }

        public static void reset() {
            CREATED.set(0);
            TAGS.set(0);
        }

        public static int created() {
            return CREATED.get();
        }

        public static int tags() {
            return TAGS.get();
        }
    }
}
