package owctest.tags;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import jakarta.servlet.jsp.JspException;
import jakarta.servlet.jsp.PageContext;
import jakarta.servlet.jsp.tagext.JspFragment;
import jakarta.servlet.jsp.tagext.PageData;
import jakarta.servlet.jsp.tagext.TagData;
import jakarta.servlet.jsp.tagext.TagExtraInfo;
import jakarta.servlet.jsp.tagext.TagLibraryValidator;
import jakarta.servlet.jsp.tagext.TagSupport;
import jakarta.servlet.jsp.tagext.ValidationMessage;
import jakarta.servlet.jsp.tagext.VariableInfo;

/**
 * JSP P2 第二批（2026-12-26）测试夹具：
 * TLD {@code <variable>} / TEI（TagExtraInfo）/ TagLibraryValidator / 经典 Tag body 内 {@code <jsp:doBody>}。
 */
public final class P2ExtraTags {

    private P2ExtraTags() {
    }

    /**
     * 经典 Tag：doStartTag 把 value 设置到 name 指定的 page/request/session/application 属性
     * （用于验证 TLD {@code <variable>} 的 name-given / name-from-attribute / scope / variable-class）。
     */
    public static class VarTag extends TagSupport {
        private String name;
        private String value = "";
        private String scope = "page";

        public void setName(String name) {
            this.name = name;
        }

        public void setValue(String value) {
            this.value = value;
        }

        public void setScope(String scope) {
            this.scope = scope;
        }

        @Override
        public int doStartTag() throws JspException {
            int s = switch (scope == null ? "page" : scope) {
                case "request" -> PageContext.REQUEST_SCOPE;
                case "session" -> PageContext.SESSION_SCOPE;
                case "application" -> PageContext.APPLICATION_SCOPE;
                default -> PageContext.PAGE_SCOPE;
            };
            pageContext.setAttribute(name, value, s);
            return EVAL_BODY_INCLUDE;
        }
    }

    /** 经典 Tag + TEI：doStartTag 设 teiBegin，doEndTag 设 teiVar。 */
    public static class TeiVarTag extends TagSupport {
        private String label = "";

        public void setLabel(String label) {
            this.label = label;
        }

        @Override
        public int doStartTag() {
            pageContext.setAttribute("teiBegin", "B:" + label);
            return EVAL_BODY_INCLUDE;
        }

        @Override
        public int doEndTag() {
            pageContext.setAttribute("teiVar", "E:" + label);
            return EVAL_PAGE;
        }
    }

    /**
     * TEI：声明 AT_END {@code teiVar} 与 AT_BEGIN {@code teiBegin}（String, declare=true）；
     * label=bad → isValid false（验证 TagInfo 已注入 + 拒绝 → 500）。
     */
    public static class VarTei extends TagExtraInfo {
        @Override
        public boolean isValid(TagData data) {
            if (getTagInfo() == null) {
                return false;
            }
            String label = data.getAttributeString("label");
            return !"bad".equals(label);
        }

        @Override
        public VariableInfo[] getVariableInfo(TagData data) {
            return new VariableInfo[] {
                    new VariableInfo("teiVar", "java.lang.String", true, VariableInfo.AT_END),
                    new VariableInfo("teiBegin", "java.lang.String", true, VariableInfo.AT_BEGIN)
            };
        }
    }

    /** 经典 Tag：fragment 属性 + 让容器执行 body（<jsp:invoke> 在经典 Tag 体内按 fragment 作用域查找）。 */
    public static class ClassicBodyFragTag extends TagSupport {
        private JspFragment frag;

        public void setFrag(JspFragment frag) {
            this.frag = frag;
        }

        @Override
        public int doStartTag() {
            return EVAL_BODY_INCLUDE;
        }
    }

    /**
     * TagLibraryValidator：页面内容包含 forbidden（init-param，默认 BAD）→ 返回 ValidationMessage。
     * 记录最近一次 init-param 便于测试断言。
     */
    public static class ForbidBadValidator extends TagLibraryValidator {
        public static volatile String lastForbidden;
        private String forbidden = "BAD";

        @Override
        public void setInitParameters(Map<String, Object> map) {
            super.setInitParameters(map);
            Object v = map == null ? null : map.get("forbidden");
            if (v != null) {
                this.forbidden = String.valueOf(v);
                lastForbidden = this.forbidden;
            }
        }

        @Override
        public ValidationMessage[] validate(String uri, String prefix, PageData page) {
            try (InputStream in = page.getInputStream()) {
                String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                if (content.contains(forbidden)) {
                    return new ValidationMessage[] {
                            new ValidationMessage("forbid", "page contains forbidden token: " + forbidden)};
                }
                return null;
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
    }
}
