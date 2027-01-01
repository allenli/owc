package owctest.tags;

import java.io.IOException;

import jakarta.servlet.jsp.JspException;
import jakarta.servlet.jsp.tagext.SimpleTagSupport;

/** JspPrecompilerTest / JspLineMapTest 用的最小自定义标签（TLD 指向此类，验证 jspc 的 taglib 预编译）。 */
public class PrecompileEchoTag extends SimpleTagSupport {

    private String value;

    public void setValue(String value) {
        this.value = value;
    }

    @Override
    public void doTag() throws JspException, IOException {
        getJspContext().getOut().write("[" + (value == null ? "" : value) + "]");
    }
}
