package com.openweb.owc.jsp;

import java.util.ArrayList;
import java.util.List;

/**
 * tag 文件（{@code .tag} / {@code .tagx}）生成的嵌套 {@code SimpleTag} 处理器源码：tag 文件公共 codegen 的
 * <b>唯一</b>实现（与 {@link JspCodegen} 的页面类头 / {@code _jspService} 骨架同属 JSP codegen 体系）。
 *
 * <p>本类只负责「给定 tag 文件策略结果 → 生成样板代码」：嵌套类头（含 {@code DynamicAttributes}）、
 * {@code serialVersionUID}、{@code <%! %>} 声明、{@code _fragments}/{@code _dynamicAttributes} 字段、
 * 属性 setter（普通 / fragment / deferredValue / deferredMethod）、{@code doTag} 隐式对象、
 * page scope 保存/恢复、{@code try/finally}、{@code errorOnELNotFound} 保存/恢复与行标记。
 * tag 文件指令解析（{@code <%@ tag %>}/{@code <%@ attribute %>}/{@code <%@ variable %>}）、tag 文件内容扫描、
 * TagLibraryValidator 与属性/变量绑定策略仍由 {@link TaglibJspTranslator} 负责，不在本类重复。</p>
 *
 * <p><b>PageLocalHoister 接入：</b>{@code doTag} 体内跨 {@code TagBody} 边界需要提升局部变量时，
 * 在 {@code try} 内生成 per-invocation 的局部持有类 {@link #HOLDER_CLASS}（结构由
 * {@link JspCodegen#wrapHoistedLocals(PageLocalHoister.Result, String, String)} 单点生成，与页面
 * {@code _jspService} 的 {@code _OwcPageLocals} 同构）；无需提升时 {@code doTag} 输出逐字节不变。</p>
 *
 * <p>兼容性：抽取自 {@link TaglibJspTranslator} 原有 tag 文件生成逻辑，生成源码的每一行（含缩进、
 * 行标记位置与顺序、page scope 恢复倒序）与抽取前逐字节一致，行为不变。</p>
 */
final class TagFileEmitter {

    /** 属性绑定（按 tag 文件声明顺序）：普通 / fragment / deferredValue / deferredMethod。 */
    record Attribute(String name, String type, boolean fragment, boolean deferredValue, boolean deferredMethod) {
    }

    /**
     * tag 文件类生成输入：tag 文件特有策略的结果，不含任何 codegen 样板。
     *
     * @param className       嵌套 SimpleTag 类名（{@code _OWC_TagFile_<n>}）
     * @param tagFilePath     tag 文件上下文路径（行标记映射文件）
     * @param declarations    tag 文件 {@code <%! %>} 声明（已按行标记标注；可为空）
     * @param attributes      属性绑定（声明顺序）
     * @param dynamicAttributes 是否实现 {@code DynamicAttributes}
     * @param dynamicMapName  动态属性 map 的 page scope 属性名
     * @param errorOnELNotFound tag 指令 {@code errorOnELNotFound="true"}
     * @param doTagBody       扫描 tag 文件体生成的 doTag 代码（含起止行标记）
     */
    record TagFileModel(String className, String tagFilePath, String declarations, List<Attribute> attributes,
                        boolean dynamicAttributes, String dynamicMapName, boolean errorOnELNotFound,
                        String doTagBody) {
    }

    private static final String RUNTIME = JspCodegen.RUNTIME_PREFIX;
    /** tag 文件 doTag 内局部持有类名（作用域限于 doTag 的 try 块，与页面 {@code _OwcPageLocals} 同构）。 */
    static final String HOLDER_CLASS = "_OwcTagFileLocals";
    /** 处理类置于页面类内一层缩进（4 空格）；doTag 内 try 块体缩进 12 空格，持有类再缩进 4。 */
    private static final String HOLDER_INDENT = "                ";

    private TagFileEmitter() {
    }

    /**
     * 生成嵌套 SimpleTag 处理器源码（以行标记开始/结束，直接追加进页面生成类）。
     */
    static String emit(TagFileModel model, JspLineMap.Builder lineMap) {
        String tagFilePath = model.tagFilePath();
        StringBuilder out = new StringBuilder();
        out.append(lineMap.regionMarker(tagFilePath, 1));
        out.append("    public static final class ").append(model.className())
                .append(" extends jakarta.servlet.jsp.tagext.SimpleTagSupport");
        if (model.dynamicAttributes()) {
            out.append(" implements jakarta.servlet.jsp.tagext.DynamicAttributes");
        }
        out.append(" {\n");
        out.append("        private static final long serialVersionUID = 1L;\n");
        String tagDecls = model.declarations() == null ? "" : model.declarations();
        if (!tagDecls.isEmpty()) {
            out.append(tagDecls);
            if (tagDecls.charAt(tagDecls.length() - 1) != '\n') {
                out.append('\n');
            }
        }
        out.append("        private final java.util.Map<String, jakarta.servlet.jsp.tagext.JspFragment> "
                + "_fragments = new java.util.LinkedHashMap<>();\n");
        if (model.dynamicAttributes()) {
            out.append("        private final java.util.Map<String, Object> _dynamicAttributes = "
                    + "new java.util.LinkedHashMap<>();\n");
        }
        List<String> pageAttrs = new ArrayList<>();
        for (Attribute a : model.attributes()) {
            if (a.fragment()) {
                out.append("        public void ").append(setterName(a.name()))
                        .append("(jakarta.servlet.jsp.tagext.JspFragment v) { _fragments.put(\"")
                        .append(JspCodegen.escapeJava(a.name())).append("\", v); }\n");
            } else if (a.deferredValue()) {
                // tag 文件 @attribute deferredValue：setter 收 ValueExpression（与 TLD 类标签一致）
                out.append("        private jakarta.el.ValueExpression _a_").append(a.name()).append(";\n");
                out.append("        public void ").append(setterName(a.name()))
                        .append("(jakarta.el.ValueExpression v) { _a_").append(a.name()).append(" = v; }\n");
                pageAttrs.add(a.name());
            } else if (a.deferredMethod()) {
                out.append("        private jakarta.el.MethodExpression _a_").append(a.name()).append(";\n");
                out.append("        public void ").append(setterName(a.name()))
                        .append("(jakarta.el.MethodExpression v) { _a_").append(a.name()).append(" = v; }\n");
                pageAttrs.add(a.name());
            } else {
                out.append("        private ").append(a.type()).append(" _a_").append(a.name()).append(";\n");
                out.append("        public void ").append(setterName(a.name())).append("(").append(a.type())
                        .append(" v) { _a_").append(a.name()).append(" = v; }\n");
                pageAttrs.add(a.name());
            }
        }
        if (model.dynamicAttributes()) {
            out.append("        @Override public void setDynamicAttribute(String uri, String localName, "
                    + "Object value) { _dynamicAttributes.put(localName, value); }\n");
        }
        out.append("        @Override public void doTag() throws jakarta.servlet.jsp.JspException, "
                + "java.io.IOException {\n");
        out.append("            ").append(RUNTIME).append("PageContextImpl pageContext = (").append(RUNTIME)
                .append("PageContextImpl) getJspContext();\n");
        // JSP 3.1：tag 指令 errorOnELNotFound="true" → tag 文件体中的未解析标识符抛 PropertyNotFoundException。
        if (model.errorOnELNotFound()) {
            out.append("            boolean _oldErrorOnELNotFound = pageContext.isErrorOnELNotFound();\n");
            out.append("            pageContext.setErrorOnELNotFound(true);\n");
        }
        // JSP 3.1 §JSP.7.1.2：tag 文件的隐式对象（jspContext 类型 JspContext；SimpleTagSupport 的
        // jspContext 字段是 private，不能直接引用继承字段）。
        out.append("            jakarta.servlet.jsp.JspContext jspContext = pageContext;\n");
        out.append("            jakarta.servlet.jsp.JspWriter out = pageContext.getOut();\n");
        out.append("            jakarta.servlet.http.HttpServletRequest request = pageContext.getRequest();\n");
        out.append("            jakarta.servlet.http.HttpServletResponse response = pageContext.getResponse();\n");
        out.append("            jakarta.servlet.http.HttpSession session = pageContext.getSession();\n");
        out.append("            jakarta.servlet.ServletContext application = pageContext.getServletContext();\n");
        out.append("            jakarta.servlet.ServletConfig config = pageContext.getServletConfig();\n");
        out.append("            jakarta.servlet.jsp.tagext.JspFragment _owcBody = getJspBody();\n");
        for (String an : pageAttrs) {
            Attribute attr = attribute(model, an);
            // JSP 3.1 §JSP.7.1.3：deferred 属性以 ValueExpression/MethodExpression 本身绑定到 tag 文件
            // page scope（TCK defaultDeferredValue1/Method1：jspContext.getAttribute(name) instanceof VE/ME）；
            // 不在此提前求值。deferredValue 同时写入 tag 文件 ELContext 的 VariableMapper（TCK
            // deferredValueTypeNotSpecified：resolveVariable(name)），供 ${name} / 显式 getValue 解析。
            out.append("            Object _old_").append(an).append(" = pageContext.getAttribute(\"")
                    .append(JspCodegen.escapeJava(an)).append("\", "
                            + "jakarta.servlet.jsp.PageContext.PAGE_SCOPE);\n");
            out.append("            pageContext.setAttribute(\"").append(JspCodegen.escapeJava(an))
                    .append("\", _a_").append(an)
                    .append(", jakarta.servlet.jsp.PageContext.PAGE_SCOPE);\n");
            if (attr != null && attr.deferredValue()) {
                out.append("            if (_a_").append(an)
                        .append(" != null) { pageContext.getELContext().getVariableMapper().setVariable(\"")
                        .append(JspCodegen.escapeJava(an)).append("\", _a_").append(an).append("); }\n");
            }
        }
        String dynOld = "_old__dynamicAttributes";
        if (model.dynamicAttributes()) {
            out.append("            Object ").append(dynOld).append(" = pageContext.getAttribute(\"")
                    .append(JspCodegen.escapeJava(model.dynamicMapName())).append("\", "
                            + "jakarta.servlet.jsp.PageContext.PAGE_SCOPE);\n");
            out.append("            pageContext.setAttribute(\"")
                    .append(JspCodegen.escapeJava(model.dynamicMapName()))
                    .append("\", _dynamicAttributes, jakarta.servlet.jsp.PageContext.PAGE_SCOPE);\n");
        }
        // tag 文件体同样可能含匿名 TagBody（自定义标签/片段）；跨 TagBody 捕获的局部变量按页面同构方式提升。
        String doTagBody = JspCodegen.wrapHoistedLocals(PageLocalHoister.hoistTagFile(model.doTagBody()),
                HOLDER_CLASS, HOLDER_INDENT);
        out.append("            try {\n");
        out.append(doTagBody);
        if (doTagBody.isEmpty() || doTagBody.charAt(doTagBody.length() - 1) != '\n') {
            out.append('\n');
        }
        out.append(lineMap.endMarker());
        out.append("            } finally {\n");
        if (model.dynamicAttributes()) {
            out.append("                if (").append(dynOld).append(" == null) { pageContext.removeAttribute(\"")
                    .append(JspCodegen.escapeJava(model.dynamicMapName()))
                    .append("\", jakarta.servlet.jsp.PageContext.PAGE_SCOPE); } else { pageContext.setAttribute(\"")
                    .append(JspCodegen.escapeJava(model.dynamicMapName())).append("\", ").append(dynOld)
                    .append(", jakarta.servlet.jsp.PageContext.PAGE_SCOPE); }\n");
        }
        for (int i = pageAttrs.size() - 1; i >= 0; i--) {
            String an = pageAttrs.get(i);
            out.append("                if (_old_").append(an).append(" == null) { pageContext.removeAttribute(\"")
                    .append(JspCodegen.escapeJava(an))
                    .append("\", jakarta.servlet.jsp.PageContext.PAGE_SCOPE); } else { pageContext.setAttribute(\"")
                    .append(JspCodegen.escapeJava(an)).append("\", _old_").append(an)
                    .append(", jakarta.servlet.jsp.PageContext.PAGE_SCOPE); }\n");
        }
        if (model.errorOnELNotFound()) {
            out.append("                pageContext.setErrorOnELNotFound(_oldErrorOnELNotFound);\n");
        }
        out.append("            }\n");
        out.append("        }\n");
        out.append("    }\n");
        out.append(lineMap.endMarker());
        return out.toString();
    }

    private static Attribute attribute(TagFileModel model, String name) {
        for (Attribute a : model.attributes()) {
            if (a.name().equals(name)) {
                return a;
            }
        }
        return null;
    }

    private static String setterName(String attrName) {
        return "set" + Character.toUpperCase(attrName.charAt(0)) + attrName.substring(1);
    }
}
