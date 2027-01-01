package com.openweb.owc.jsp.runtime;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.jsp.PageContext;
import jakarta.servlet.jsp.tagext.JspTag;
import jakarta.servlet.jsp.tagext.Tag;
import jakarta.servlet.jsp.tagext.VariableInfo;

/**
 * tag 文件专用的 {@link jakarta.servlet.jsp.JspContext} 包装器（JSP 3.1 §JSP.7.1）。
 *
 * <p>语义（对齐 TCK tagfiles/semantics 与 directives/variable）：</p>
 * <ul>
 *   <li>每个 tag 文件调用创建独立包装器：page scope 干净（不泄漏调用页 page 属性），
 *       request/session/application 与调用页共享；</li>
 *   <li>{@code @variable}：AT_BEGIN/NESTED 在 {@code <jsp:doBody>}/{@code <jsp:invoke>} 调用
 *       调用页 body 前同步到调用页，body 后回读；AT_END 仅在 tag 结束时同步；NESTED 在 tag
 *       结束时恢复调用页原值；tag 文件中 removeAttribute 的变量在调用页也被移除；</li>
 *   <li>调用页原来已有、但 tag 文件未触碰的变量保持原值。</li>
 * </ul>
 */
public final class TagFilePageContext extends PageContextImpl {

    private static final Object ABSENT = new Object();

    private final PageContextImpl invoking;
    private final String[] internalNames;
    private final String[] callerNames;
    private final int[] scopes;
    private final Map<String, Object> savedCaller = new LinkedHashMap<>();
    /** tag 文件内被 set 过的变量（区分「未触碰」与「set 后又 remove」）。 */
    private final Set<String> touched = new HashSet<>();
    private boolean skipPage;

    TagFilePageContext(PageContextImpl invoking, String[] internalNames, String[] callerNames, int[] scopes) {
        super(invoking);
        this.invoking = invoking;
        this.internalNames = internalNames == null ? new String[0] : internalNames;
        this.callerNames = callerNames == null ? new String[0] : callerNames;
        this.scopes = scopes == null ? new int[0] : scopes;
        for (int i = 0; i < this.internalNames.length; i++) {
            String caller = this.callerNames[i];
            if (caller == null) {
                continue;
            }
            Object v = invoking.getAttribute(caller, PageContext.PAGE_SCOPE);
            savedCaller.put(caller, v == null ? ABSENT : v);
        }
    }

    private int varCount() {
        return Math.min(internalNames.length, Math.min(callerNames.length, scopes.length));
    }

    // ---- page scope 变更追踪（只影响 PAGE_SCOPE） ----

    @Override
    public void setAttribute(String name, Object value) {
        if (value == null) {
            // JSP 3.1 JspContext.setAttribute(name, null) ≡ removeAttribute(name, PAGE_SCOPE)：只移除
            // tag 文件自己的 page scope；不能走 removeAttribute(name)（会连调用页共享的 request/session/
            // application 同名声明的属性一起删掉）。
            super.removeAttribute(name, PageContext.PAGE_SCOPE);
            if (name != null) {
                touched.add(name);
            }
        } else {
            super.setAttribute(name, value);
            if (name != null) {
                touched.add(name);
            }
        }
    }

    @Override
    public void setAttribute(String name, Object value, int scope) {
        if (scope == PageContext.PAGE_SCOPE) {
            if (value == null) {
                super.removeAttribute(name, scope);
                if (name != null) {
                    touched.add(name);
                }
            } else {
                super.setAttribute(name, value, scope);
                if (name != null) {
                    touched.add(name);
                }
            }
            return;
        }
        super.setAttribute(name, value, scope);
    }

    @Override
    public void removeAttribute(String name) {
        super.removeAttribute(name);
    }

    @Override
    public void removeAttribute(String name, int scope) {
        super.removeAttribute(name, scope);
    }

    /** {@code <jsp:doBody>}/{@code <jsp:invoke>} 调用调用页 body 前：AT_BEGIN/NESTED 同步到调用页。 */
    public void beginBody() {
        for (int i = 0; i < varCount(); i++) {
            int scope = scopes[i];
            if (scope != VariableInfo.AT_BEGIN && scope != VariableInfo.NESTED) {
                continue;
            }
            String caller = callerNames[i];
            Object local = super.getAttribute(internalNames[i], PageContext.PAGE_SCOPE);
            if (local == null && !internalNames[i].equals(caller)) {
                // 兼容 name-from-attribute 的两种写法：tag 文件内也常见以调用页变量名为键
                local = super.getAttribute(caller, PageContext.PAGE_SCOPE);
            }
            if (local != null) {
                invoking.setAttribute(caller, local, PageContext.PAGE_SCOPE);
            } else {
                invoking.removeAttribute(caller, PageContext.PAGE_SCOPE);
            }
        }
    }

    /** body 执行后：AT_BEGIN/NESTED 回读调用页；NESTED 恢复调用页原值。 */
    public void endBody() {
        for (int i = 0; i < varCount(); i++) {
            int scope = scopes[i];
            if (scope != VariableInfo.AT_BEGIN && scope != VariableInfo.NESTED) {
                continue;
            }
            String caller = callerNames[i];
            Object callerVal = invoking.getAttribute(caller, PageContext.PAGE_SCOPE);
            String key = super.getAttribute(internalNames[i], PageContext.PAGE_SCOPE) != null
                    || touched.contains(internalNames[i]) || internalNames[i].equals(caller)
                    ? internalNames[i] : caller;
            if (callerVal != null) {
                super.setAttribute(key, callerVal, PageContext.PAGE_SCOPE);
            } else {
                super.removeAttribute(key, PageContext.PAGE_SCOPE);
            }
            if (scope == VariableInfo.NESTED) {
                restoreCaller(caller);
            }
        }
    }

    /** tag 文件结束时同步变量到调用页并恢复 NESTED。 */
    public void finish() {
        for (int i = 0; i < varCount(); i++) {
            int scope = scopes[i];
            String caller = callerNames[i];
            if (caller == null) {
                continue;
            }
            if (scope == VariableInfo.NESTED) {
                restoreCaller(caller);
                continue;
            }
            Object local = super.getAttribute(internalNames[i], PageContext.PAGE_SCOPE);
            if (local == null && !internalNames[i].equals(caller)) {
                local = super.getAttribute(caller, PageContext.PAGE_SCOPE);
            }
            if (local != null) {
                invoking.setAttribute(caller, local, PageContext.PAGE_SCOPE);
            } else {
                // JSP 3.1 §JSP.7.1.3 tag→page：T（tag 文件内变量）不存在而 P（调用页 page 属性）存在时，
                // 必须把 P 从调用页 page scope 移除——即使 tag 文件从未 set/remove 过 T（不能依赖 touched）。
                invoking.removeAttribute(caller, PageContext.PAGE_SCOPE);
            }
        }
    }

    private void restoreCaller(String caller) {
        Object orig = savedCaller.get(caller);
        if (orig == null || orig == ABSENT) {
            invoking.removeAttribute(caller, PageContext.PAGE_SCOPE);
        } else {
            invoking.setAttribute(caller, orig, PageContext.PAGE_SCOPE);
        }
    }

    /** tag 文件内的 nested tag 返回 SKIP_PAGE 时，由 {@link TagRuntime#executeTagFile} 传播到调用页。 */
    public void markSkipPage() {
        skipPage = true;
    }

    public boolean consumeSkipPage() {
        boolean s = skipPage;
        skipPage = false;
        return s;
    }

    // ---- 标签父栈 / 深度委托给调用页（tag 文件处理器自身已在调用页栈上） ----

    @Override
    public JspTag currentParentTag() {
        return invoking.currentParentTag();
    }

    @Override
    public Tag currentParentClassicTag() {
        return invoking.currentParentClassicTag();
    }

    @Override
    public void pushTag(JspTag tag) {
        invoking.pushTag(tag);
    }

    @Override
    public void popTag(JspTag expected) {
        invoking.popTag(expected);
    }

    @Override
    public int tagDepth() {
        return invoking.tagDepth();
    }
}
