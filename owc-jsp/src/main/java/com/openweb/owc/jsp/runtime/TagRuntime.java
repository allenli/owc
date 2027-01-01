package com.openweb.owc.jsp.runtime;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import jakarta.el.ExpressionFactory;
import jakarta.servlet.jsp.JspException;
import jakarta.servlet.jsp.JspWriter;
import jakarta.servlet.jsp.PageContext;
import jakarta.servlet.jsp.SkipPageException;
import jakarta.servlet.jsp.tagext.BodyTag;
import jakarta.servlet.jsp.tagext.DynamicAttributes;
import jakarta.servlet.jsp.tagext.IterationTag;
import jakarta.servlet.jsp.tagext.JspFragment;
import jakarta.servlet.jsp.tagext.JspTag;
import jakarta.servlet.jsp.tagext.SimpleTag;
import jakarta.servlet.jsp.tagext.Tag;

import com.openweb.owc.jsp.taglib.AttributeInfo;
import com.openweb.owc.jsp.taglib.TagInfo;
import com.openweb.owc.jsp.taglib.TagLibrary;
import com.openweb.owc.jsp.taglib.TaglibRegistry;
import com.openweb.owc.jsp.el.ElEngine;

/**
 * 自定义标签运行时：统一执行 {@code Tag} / {@code BodyTag} / {@code SimpleTag}，以及 tag 文件生成的
 * {@code SimpleTag} 处理器。
 *
 * <p>由生成代码调用：
 * {@code if (TagRuntime.execute(pageContext, uri, tagName, attrNames, attrValues, body)) return;}</p>
 *
 * <p>安全：tag 类只由 webapp 类加载器加载（{@link PageContextImpl#webappClassLoader()}）；属性经 TLD 元数据
 * 校验（未知属性报错，除非 {@code dynamic-attributes}）；body 缓冲受 {@code max-body-bytes} 限额；
 * 父子栈在 finally 中弹出。</p>
 *
 * <p>实例生命周期（P2-7 tag pool）：classic {@code Tag}/{@code BodyTag}/{@code IterationTag} 实例由
 * {@link TagPool} 按 {@code (class, 属性名集合)} 复用（每 {@link com.openweb.owc.jsp.JspServlet} 一份；
 * {@code SimpleTag} 按 Jakarta Pages 3.0 §7.1.5 不缓存，每次新建）；每次调用结束（成功或异常）仍调用
 * {@code release()} 恰好一次。只有成功、未用动态属性且 {@code release()} 未抛异常的实例才归还；
 * 异常/脏实例丢弃（先尽力 release，不放回池）。池的清理见 {@code JspServlet.destroy()}。</p>
 *
 * <p>异常：标签/属性/片段错误统一以 {@link JspException} 抛出（生成的页面与 tag 文件都声明了它；
 * {@code HttpJspBase} 在 Servlet 边界包装为 {@code ServletException} → 500）。</p>
 */
public final class TagRuntime {

    /**
     * EL 5.0 强制转换单一来源（Expressly 实现）；R5.1 起与 ElEngine 共用同一固定工厂，
     * 不再走 {@code ExpressionFactory.newInstance()} 的 TCCL/ServiceLoader 发现链。
     */
    private static final ExpressionFactory EL_FACTORY = ElEngine.expressionFactory();

    private TagRuntime() {
    }

    /**
     * 执行一个自定义标签。返回 true 表示 {@code doEndTag()} 返回 {@code SKIP_PAGE}（或 SimpleTag 抛出
     * {@code SkipPageException}），生成代码应 {@code return;}。
     */
    public static boolean execute(PageContext pageContext, String taglibUri, String tagName,
                                  String[] attributeNames, Object[] attributeValues, TagBody body)
            throws JspException, IOException {
        return execute(pageContext, taglibUri, tagName, attributeNames, attributeValues, body, null);
    }

    /** 带 jsp:id 的标签执行：实现 {@code JspIdConsumer} 的处理器在属性设置/doTag 之前收到稳定 id。 */
    public static boolean execute(PageContext pageContext, String taglibUri, String tagName,
                                  String[] attributeNames, Object[] attributeValues, TagBody body,
                                  String jspId)
            throws JspException, IOException {
        if (!(pageContext instanceof PageContextImpl pc)) {
            throw new JspException("OWC taglib runtime requires OWC PageContextImpl");
        }
        TaglibRegistry registry = pc.registry();
        if (registry == null) {
            throw new JspException("JSP taglib runtime is not initialized (TLD registry missing)");
        }
        TagLibrary lib = registry.resolve(taglibUri);
        if (lib == null) {
            throw new JspException("Taglib [" + taglibUri + "] is not registered");
        }
        TagInfo info = lib.tag(tagName);
        if (info == null) {
            throw new JspException("Tag [" + tagName + "] not found in taglib [" + taglibUri + "]");
        }
        if (info.isTagFile()) {
            throw new JspException("Tag [" + tagName + "] is a tag file; use executeTagFile(...)");
        }

        // tag pool（P2-7）：只池化 classic Tag（Tag/BodyTag/IterationTag）。SimpleTag 按 Jakarta Pages
        // 3.0 §7.1.5 不得缓存复用 → 每次新建（tag 文件生成的 SimpleTag 处理器同理，不经过池）。
        TagPool pool = pc.tagPool();
        TagPool effectivePool = pool != null && pool.enabled() ? pool : null;

        Class<?> cls;
        Object tag;
        boolean classic;
        String signature = null;
        try {
            ClassLoader cl = pc.webappClassLoader();
            if (cl == null) {
                cl = Thread.currentThread().getContextClassLoader();
            }
            cls = Class.forName(info.tagClass(), true, cl);
            if (!(Tag.class.isAssignableFrom(cls) || SimpleTag.class.isAssignableFrom(cls))) {
                throw new JspException("Tag class [" + info.tagClass()
                        + "] does not implement Tag/BodyTag/SimpleTag");
            }
            classic = Tag.class.isAssignableFrom(cls) && !SimpleTag.class.isAssignableFrom(cls);
            if (classic && effectivePool != null) {
                // 复用键 = (class, 属性名集合)：属性集合不同的调用不共享实例（避免可选属性残留）
                signature = TagPool.signature(attributeNames);
                tag = effectivePool.acquire(cls.asSubclass(Tag.class), signature);
            } else {
                tag = cls.getDeclaredConstructor().newInstance();
            }
        } catch (JspException e) {
            throw e;
        } catch (Exception e) {
            throw new JspException("Cannot instantiate tag class [" + info.tagClass() + "] for tag ["
                    + tagName + "]: " + e, e);
        }

        boolean dynamicUsed = false;
        boolean ok = false;
        try {
            // JSP 规范：setPageContext/setJspContext 先于 setDynamicAttribute/setter 调用（标签可在
            // setDynamicAttribute 中访问 pageContext）。runTag 内会再次设置（幂等）。
            if (tag instanceof Tag t) {
                t.setPageContext(pc);
            } else if (tag instanceof SimpleTag st) {
                st.setJspContext(pc);
            }
            if (tag instanceof jakarta.servlet.jsp.tagext.JspIdConsumer consumer && jspId != null) {
                consumer.setJspId(jspId);
            }
            dynamicUsed = applyAttributes(pc, info, taglibUri, tag, attributeNames, attributeValues);
            boolean result = runTag(pc, tag, tagName, body);
            ok = true;
            return result;
        } catch (SkipPageException skip) {
            // 嵌套在标签体（匿名 TagBody）中的标签返回 SKIP_PAGE / 抛出 SkipPageException：
            // 传播到这里后转为布尔返回，由外层生成代码继续向上传递 SKIP_PAGE。
            ok = true;
            return true;
        } finally {
            if (tag instanceof Tag t && !(tag instanceof SimpleTag)) {
                // classic Tag：与既有语义一致，每次调用结束都 release() 一次（无论成功/异常）。
                if (effectivePool != null) {
                    // 只有「执行成功 + 未用动态属性 + release 未抛异常」的实例才可复用；
                    // 异常/脏实例一律丢弃（先 release 尽力清理，不放回池）。
                    boolean reusable = ok && !dynamicUsed;
                    try {
                        t.release();
                    } catch (RuntimeException e) {
                        reusable = false;
                    }
                    if (reusable) {
                        effectivePool.recycle(cls.asSubclass(Tag.class), signature, t);
                    } else {
                        effectivePool.discard();
                    }
                } else {
                    try {
                        t.release();
                    } catch (RuntimeException ignored) {
                        // best effort（既有行为）
                    }
                }
            }
        }
    }

    /**
     * 执行 tag 文件生成的 {@code SimpleTag} 处理器（实例由生成代码创建，嵌套类）。
     *
     * @param tag    tag 文件生成的 SimpleTag 实例（含 setXxx 属性 setter / DynamicAttributes）
     * @param body   调用方 body 的 fragment（无 body 时为 null；tagdependent 已由生成代码按原文包装）
     */
    public static boolean executeTagFile(PageContext pageContext, Object tag, String[] attributeNames,
                                         Object[] attributeValues, JspFragment body)
            throws JspException, IOException {
        return executeTagFile(pageContext, tag, attributeNames, attributeValues, body,
                null, null, null);
    }

    /**
     * 执行 tag 文件处理器，并用独立 {@link TagFilePageContext}（JspContext Wrapper）作为其
     * {@code getJspContext()}；{@code varInternal}/{@code varCaller}/{@code varScopes} 为
     * {@code @variable} 的 tag 文件内名称 / 调用页 page 属性名 / 作用域（AT_BEGIN/NESTED/AT_END）。
     */
    public static boolean executeTagFile(PageContext pageContext, Object tag, String[] attributeNames,
                                         Object[] attributeValues, JspFragment body,
                                         String[] varInternal, String[] varCaller, int[] varScopes)
            throws JspException, IOException {
        if (!(pageContext instanceof PageContextImpl pc)) {
            throw new JspException("OWC taglib runtime requires OWC PageContextImpl");
        }
        if (!(tag instanceof SimpleTag st)) {
            throw new JspException("Generated tag file handler must implement SimpleTag");
        }
        String label = "tagFile:" + tag.getClass().getSimpleName();
        int maxDepth = pc.options().maxTagDepth();
        if (maxDepth > 0 && pc.tagDepth() >= maxDepth) {
            throw new JspException("Tag file recursion/nesting too deep (" + pc.tagDepth() + " >= " + maxDepth
                    + ") at [" + label + "]");
        }
        // JSP 3.1 §JSP.7.1：tag 文件运行在独立的 JspContext Wrapper 上（page scope 干净，
        // request/session/application 共享；PageContext 调用页时 wrapper 也是 PageContext）。
        TagFilePageContext tf = new TagFilePageContext(pc, varInternal, varCaller, varScopes);
        applyTagFileAttributes(tf, tag, label, attributeNames, attributeValues);

        JspTag parent = pc.currentParentTag();
        pc.pushTag((JspTag) tag);
        try {
            st.setJspContext(tf);
            if (parent != null) {
                st.setParent(parent);
            }
            if (body != null) {
                st.setJspBody(body);
            }
            st.doTag();
            return tf.consumeSkipPage();
        } catch (SkipPageException e) {
            return true;
        } catch (JspException | IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new JspException("Tag [" + label + "] failed: " + e, e);
        } finally {
            tf.finish();
            pc.popTag((JspTag) tag);
        }
    }

    // ------------------------------------------------------------------
    // 标签生命周期（Tag / BodyTag / SimpleTag）
    // ------------------------------------------------------------------

    /**
     * 经典标签生命周期 + {@link jakarta.servlet.jsp.tagext.TryCatchFinally}（JSP 3.1 §JSP.8.5）：
     * doStartTag / doInitBody / body / doAfterBody / doEndTag 抛出的 Throwable 先交 doCatch，
     * doCatch 正常返回则视为已处理；doFinally 在所有路径（含正常结束）调用。属性 setter 阶段在
     * {@link #execute} 中、进入本方法之前，其异常不触发 doCatch/doFinally。
     */
    private static boolean runTag(PageContextImpl pc, Object tag, String label, TagBody body)
            throws JspException, IOException {
        if (!(tag instanceof jakarta.servlet.jsp.tagext.TryCatchFinally tcf)) {
            return runTag0(pc, tag, label, body);
        }
        try {
            return runTag0(pc, tag, label, body);
        } catch (Throwable t) {
            try {
                tcf.doCatch(t);
            } catch (Throwable caught) {
                if (caught instanceof JspException je) {
                    throw je;
                }
                if (caught instanceof IOException ioe) {
                    throw ioe;
                }
                if (caught instanceof RuntimeException re) {
                    throw re;
                }
                if (caught instanceof Error err) {
                    throw err;
                }
                throw new JspException("Tag [" + label + "] doCatch failed: " + caught, caught);
            }
            return false;
        } finally {
            tcf.doFinally();
        }
    }

    private static boolean runTag0(PageContextImpl pc, Object tag, String label, TagBody body)
            throws JspException, IOException {
        JspTag parent = pc.currentParentTag();
        Tag classicParent = pc.currentParentClassicTag();
        pc.pushTag((JspTag) tag);
        try {
            if (tag instanceof SimpleTag st) {
                st.setJspContext(pc);
                if (parent != null) {
                    st.setParent(parent);
                }
                if (body != null) {
                    st.setJspBody(JspFragmentImpl.of(pc, body));
                }
                try {
                    st.doTag();
                } catch (SkipPageException e) {
                    return true;
                }
                return false;
            }
            if (tag instanceof BodyTag bt) {
                bt.setPageContext(pc);
                bt.setParent(classicParent);
                int rc = bt.doStartTag();
                if (rc == BodyTag.EVAL_BODY_BUFFERED) {
                    if (body == null) {
                        // 空 body（仅 <jsp:attribute> / <jsp:body/> / 空 <jsp:body>）：不创建 BodyContent，
                        // 处理器 getBodyContent() 保持 null（JSP 规范空 body 语义）。
                    } else {
                        BodyContentImpl bc = new BodyContentImpl(pc.getOut(), pc.options().maxBodyBytes());
                        bt.setBodyContent(bc);
                        bt.doInitBody();
                        // JSP 规范（Jasper 生成代码同构）：doInitBody/body/doAfterBody 期间
                        // pageContext.getOut() 是 BodyContent，doEndTag 前才 popBody 恢复 enclosing writer。
                        pc.pushOut(bc);
                        try {
                            while (true) {
                                invokeBody(body, bc);
                                rc = bt.doAfterBody();
                                if (rc != BodyTag.EVAL_BODY_AGAIN) {
                                    break;
                                }
                                bc.clearBody();
                            }
                        } finally {
                            pc.popOut();
                        }
                        // 2026-12-28（LegacyApp 8.5.7.2 适配）：EVAL_BODY_BUFFERED 的标签体必须由标签自己写出
                        // （getBodyContent().writeOut(...)），容器不能自动写回（JSP 3.1 §JSP.8.5 / Jasper 语义）。
                        // 此前“未消费兜底 writeOut”在 doEndTag 之前执行：Struts ComponentTagSupport 系标签
                        // （如 s:include / s:param）在 doEndTag 中才通过 getBodyContent().getString() 读取 body
                        // 作为参数，兜底先把 body 写进外层（页面或父标签 BodyContent），导致 <s:include> 的
                        // <s:param> 值（如 project / baseInfo / entity.id）漏到页面；移除后与 Tomcat 行为一致。
                    }
                } else if (rc == Tag.EVAL_BODY_INCLUDE && body != null) {
                    // EVAL_BODY_INCLUDE + IterationTag：body 可被 doAfterBody()==EVAL_BODY_AGAIN 重复求值
                    do {
                        invokeBody(body, pc.getOut());
                    } while (bt instanceof IterationTag it && it.doAfterBody() == IterationTag.EVAL_BODY_AGAIN);
                }
                return bt.doEndTag() == Tag.SKIP_PAGE;
            }
            Tag t = (Tag) tag;
            t.setPageContext(pc);
            t.setParent(classicParent);
            int rc = t.doStartTag();
            if (rc == Tag.EVAL_BODY_INCLUDE && body != null) {
                // IterationTag（如 JSTL c:forEach 的 LoopTagSupport extends TagSupport implements IterationTag）：
                // 首次 body 后循环 doAfterBody() 直到不再 EVAL_BODY_AGAIN（每次 body 直接写到当前 out）
                do {
                    invokeBody(body, pc.getOut());
                } while (t instanceof IterationTag it && it.doAfterBody() == IterationTag.EVAL_BODY_AGAIN);
            }
            return t.doEndTag() == Tag.SKIP_PAGE;
        } catch (JspException | IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new JspException("Tag [" + label + "] failed: " + e, e);
        } finally {
            // classic Tag 的 release()/归还由 execute(...) 的 finally 统一处理（池化决策在此之外）
            pc.popTag((JspTag) tag);
        }
    }

    private static void invokeBody(TagBody body, JspWriter out) throws JspException, IOException {
        try {
            body.invoke(out);
        } catch (JspException | IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new JspException(e);
        }
    }

    // ------------------------------------------------------------------
    // 属性设置 / 类型转换
    // ------------------------------------------------------------------

    private static boolean applyAttributes(PageContextImpl pc, TagInfo info, String uri, Object tag,
                                           String[] names, Object[] values) throws JspException {
        Set<String> provided = new HashSet<>();
        boolean dynamicUsed = false;
        if (names != null) {
            for (int i = 0; i < names.length; i++) {
                String name = names[i];
                Object raw = values != null && i < values.length ? values[i] : null;
                provided.add(name);
                AttributeInfo attr = info.attribute(name);
                if (attr != null) {
                    Method setter = findSetter(tag.getClass(), name);
                    if (setter == null) {
                        throw new JspException("Tag [" + info.name() + "] has no setter for attribute [" + name + "]");
                    }
                    try {
                        Object coerced = coerce(raw, setter.getParameterTypes()[0], name);
                        setter.invoke(tag, coerced);
                    } catch (JspException e) {
                        throw e;
                    } catch (Exception e) {
                        throw new JspException("Cannot set attribute [" + name + "] on tag [" + info.name()
                                + "]: " + e, e);
                    }
                } else if (info.dynamicAttributes() && tag instanceof DynamicAttributes da) {
                    dynamicUsed = true;
                    try {
                        da.setDynamicAttribute(uri, name, raw);
                    } catch (JspException e) {
                        throw e;
                    }
                } else {
                    throw new JspException("Unknown attribute [" + name + "] for tag [" + info.name()
                            + "] (declare it in TLD or enable dynamic-attributes)");
                }
            }
        }
        for (AttributeInfo attr : info.attributes().values()) {
            if (attr.required() && !provided.contains(attr.name())) {
                throw new JspException("Required attribute [" + attr.name() + "] missing for tag ["
                        + info.name() + "]");
            }
        }
        return dynamicUsed;
    }

    /** tag 文件生成的处理器：按生成 setter 的参数类型转换；额外属性走 DynamicAttributes（若声明）。 */
    private static void applyTagFileAttributes(PageContextImpl pc, Object tag, String label, String[] names,
                                               Object[] values) throws JspException {
        if (names == null) {
            return;
        }
        for (int i = 0; i < names.length; i++) {
            String name = names[i];
            Object raw = values != null && i < values.length ? values[i] : null;
            Method setter = findSetter(tag.getClass(), name);
            if (setter != null) {
                try {
                    Object coerced = coerce(raw, setter.getParameterTypes()[0], name);
                    setter.invoke(tag, coerced);
                } catch (JspException e) {
                    throw e;
                } catch (Exception e) {
                    throw new JspException("Cannot set attribute [" + name + "] on tag [" + label + "]: " + e, e);
                }
            } else if (tag instanceof DynamicAttributes da) {
                da.setDynamicAttribute("", name, raw);
            } else {
                throw new JspException("Unknown attribute [" + name + "] for tag [" + label + "]");
            }
        }
    }

    private static Method findSetter(Class<?> cls, String attrName) {
        if (attrName == null || attrName.isEmpty()) {
            return null;
        }
        String setter = "set" + Character.toUpperCase(attrName.charAt(0)) + attrName.substring(1);
        for (Method m : cls.getMethods()) {
            if (m.getName().equals(setter) && m.getParameterCount() == 1) {
                return m;
            }
        }
        for (Method m : cls.getMethods()) {
            if (m.getName().equalsIgnoreCase(setter) && m.getParameterCount() == 1) {
                return m;
            }
        }
        return null;
    }

    /** EL 强制转换：空字符串转数值 → 0（TCK EmptyStringToByte/Short/Int/...）；非空原样 trim。 */
    private static String emptyToZero(String raw) {
        String s = raw == null ? "" : raw.trim();
        return s.isEmpty() ? "0" : s;
    }

    /**
     * 属性/bean 类型转换：标准 EL 目标类型（String/Object、boolean/char、全部数值 primitive/wrapper、
     * BigInteger/BigDecimal）统一委托 Expressly {@link ExpressionFactory#coerceToType}（EL 5.0 §1.23
     * 强制转换矩阵的单一来源：空串→0/char 0/Boolean false、Number↔Character、Boolean→数值失败等）；
     * 非 EL 类型（enum、JavaBean/PropertyEditor 目标）走既有回退逻辑，其它类型原样返回（由调用方校验）。
     */
    public static Object coerce(Object value, Class<?> type, String attrName) throws JspException {
        if (value == null) {
            // 2026-12-28（LegacyApp 8.5.7.2 适配）：EL 5.0 §1.23 对 null 的目标类型强制转换统一委托
            // Expressly/ELSupport（与 Tomcat Jasper 的 proprietaryEvaluate(expr, expectedType) 一致）：
            // String → ""（Tomcat 对 tag 属性的 String 目标实际传入空串）、boolean → false、数值 → 0、
            // char → '\0'；wrapper（Boolean/Integer…）与 Object 仍为 null。
            // 典型场景：<e:category code="${item.checkStatus}"> 的 checkStatus 为 null —— Tomcat 传 ""，
            // CategoryDAO.convertVal("",...)、Writer.write("") 正常；此前 OWC 传 null 导致
            // Writer.write(null) NPE。JSTL c:if/c:when 的 boolean test 为 null 时同理应为 false。
            if (isElCoercionType(type)) {
                try {
                    return EL_FACTORY.coerceToType(null, type);
                } catch (RuntimeException e) {
                    throw new JspException("Cannot convert null to " + type.getSimpleName()
                            + " for attribute [" + attrName + "]", e);
                }
            }
            return null;
        }
        if (type.isInstance(value)) {
            return value;
        }
        if (isElCoercionType(type)) {
            try {
                return EL_FACTORY.coerceToType(value, type);
            } catch (RuntimeException e) {
                throw new JspException("Cannot convert value [" + value + "] to " + type.getSimpleName()
                        + " for attribute [" + attrName + "]", e);
            }
        }
        if (value instanceof String s && s.isEmpty()) {
            // 非 EL 标准目标类型：空 String → null（由调用方/PropertyEditor 处理）。
            if (type != String.class && type != Object.class && !type.isPrimitive()) {
                return null;
            }
        }
        try {
            if (type == String.class) {
                return String.valueOf(value);
            }
            if (type == boolean.class || type == Boolean.class) {
                if (value instanceof Boolean) {
                    return value;
                }
                if (value instanceof String s) {
                    return Boolean.valueOf(s.trim());
                }
                // EL 规范：Boolean 强制转换只接受 Boolean 或 String，其它对象（如 TypeBean）必须失败。
                throw new JspException("Cannot convert [" + value + "] ("
                        + value.getClass().getName() + ") to Boolean for attribute [" + attrName + "]");
            }
            if (type == int.class || type == Integer.class) {
                return value instanceof Number n ? n.intValue()
                        : Integer.valueOf(emptyToZero(String.valueOf(value)));
            }
            if (type == long.class || type == Long.class) {
                return value instanceof Number n ? n.longValue()
                        : Long.valueOf(emptyToZero(String.valueOf(value)));
            }
            if (type == short.class || type == Short.class) {
                return value instanceof Number n ? n.shortValue()
                        : Short.valueOf(emptyToZero(String.valueOf(value)));
            }
            if (type == byte.class || type == Byte.class) {
                return value instanceof Number n ? n.byteValue()
                        : Byte.valueOf(emptyToZero(String.valueOf(value)));
            }
            if (type == float.class || type == Float.class) {
                return value instanceof Number n ? n.floatValue()
                        : Float.valueOf(emptyToZero(String.valueOf(value)));
            }
            if (type == double.class || type == Double.class) {
                return value instanceof Number n ? n.doubleValue()
                        : Double.valueOf(emptyToZero(String.valueOf(value)));
            }
            if (type == char.class || type == Character.class) {
                // EL 5.0 §1.23：String→char：空串 → (char) 0；否则取首字符（TCK StringToChar: "strng" → 's'）
                String s = String.valueOf(value);
                return s.isEmpty() ? (char) 0 : s.charAt(0);
            }
            if (type == BigDecimal.class) {
                return value instanceof Number n ? new BigDecimal(n.toString())
                        : new BigDecimal(emptyToZero(String.valueOf(value)));
            }
            if (type == BigInteger.class) {
                return value instanceof Number n ? BigInteger.valueOf(n.longValue())
                        : new BigInteger(emptyToZero(String.valueOf(value)));
            }
            if (type.isEnum()) {
                String s = String.valueOf(value);
                for (Object c : type.getEnumConstants()) {
                    if (((Enum<?>) c).name().equals(s)) {
                        return c;
                    }
                }
                throw new JspException("Cannot convert [" + s + "] to enum " + type.getSimpleName()
                        + " for attribute [" + attrName + "]");
            }
        } catch (NumberFormatException e) {
            throw new JspException("Cannot convert value [" + value + "] to " + type.getSimpleName()
                    + " for attribute [" + attrName + "]", e);
        }
        return value;
    }

    /** EL 5.0 标准强制转换矩阵覆盖的目标类型（其余类型交给既有回退，不改变 JavaBean 行为）。 */
    private static boolean isElCoercionType(Class<?> type) {
        return type == String.class || type == Object.class
                || type == boolean.class || type == Boolean.class
                || type == char.class || type == Character.class
                || type == byte.class || type == Byte.class
                || type == short.class || type == Short.class
                || type == int.class || type == Integer.class
                || type == long.class || type == Long.class
                || type == float.class || type == Float.class
                || type == double.class || type == Double.class
                || type == BigDecimal.class || type == BigInteger.class;
    }

    // ------------------------------------------------------------------
    // tag 文件：<jsp:doBody> / <jsp:invoke> / <jsp:attribute> 片段支持
    // ------------------------------------------------------------------

    /**
     * 执行 {@code <jsp:doBody>}：body 为当前 tag 文件的 body fragment（可为 null → 空内容）。
     *
     * @param var       结果变量名（null 表示不设置）
     * @param varReader 结果 Reader 变量名（null 表示不设置）
     * @param scope     {@link PageContext#PAGE_SCOPE} 等
     * @param output    是否把结果写入当前 out
     */
    public static void invokeBody(PageContext pageContext, JspFragment body, String var, String varReader,
                                  int scope, boolean output) throws JspException, IOException {
        if (body == null) {
            writeEmptyResult(pageContext, var, varReader, scope, output);
            return;
        }
        invokeFragment(pageContext, body, null, var, varReader, scope, output);
    }

    /** 按名执行 fragment（{@code <jsp:invoke fragment="...">} 在 JSP 页面/自定义标签体内使用）。 */
    public static void invokeNamed(PageContext pageContext, String name, String var, String varReader,
                                   int scope, boolean output) throws JspException, IOException {
        if (!(pageContext instanceof PageContextImpl pc)) {
            throw new JspException("OWC taglib runtime requires OWC PageContextImpl");
        }
        JspFragment fragment = pc.lookupFragment(name);
        // JSP 3.1 §JSP.5.9：fragment 为 null 时等同于传入一个不产生输出的 fragment（TCK jspFragmentNullTest）。
        invokeFragment(pageContext, fragment, name, var, varReader, scope, output);
    }

    /**
     * 执行一个 fragment（{@code <jsp:invoke>} / {@code <jsp:doBody>} 共用核心）：
     * output=true → 写当前 out；var/varReader → 捕获字符串并放入 pageContext 指定作用域。
     */
    public static void invokeFragment(PageContext pageContext, JspFragment fragment, String name,
                                      String var, String varReader, int scope, boolean output)
            throws JspException, IOException {
        // tag 文件内 <jsp:doBody>/<jsp:invoke>：调用调用页 body 前后按 @variable 作用域同步。
        TagFilePageContext tf = pageContext instanceof TagFilePageContext t ? t : null;
        if (tf != null) {
            tf.beginBody();
        }
        try {
            if (fragment == null) {
                // 名为 null 的 fragment：行为等同于不产生输出的 fragment（var/varReader 置空串）。
                writeEmptyResult(pageContext, var, varReader, scope, output);
                return;
            }
            if (var == null && varReader == null) {
                if (output) {
                    fragment.invoke(pageContext.getOut());
                } else {
                    // 不输出也不保存：仍需执行（保留副作用），结果丢弃
                    fragment.invoke(new StringWriter());
                }
                return;
            }
            StringWriter capture = new StringWriter();
            fragment.invoke(capture);
            String content = capture.toString();
            if (output) {
                pageContext.getOut().write(content);
            }
            if (var != null) {
                pageContext.setAttribute(var, content, scope);
            }
            if (varReader != null) {
                pageContext.setAttribute(varReader, new StringReader(content), scope);
            }
        } finally {
            if (tf != null) {
                tf.endBody();
            }
        }
    }

    private static void writeEmptyResult(PageContext pageContext, String var, String varReader, int scope,
                                         boolean output) {
        if (var != null) {
            pageContext.setAttribute(var, "", scope);
        }
        if (varReader != null) {
            pageContext.setAttribute(varReader, new StringReader(""), scope);
        }
    }

    /** 捕获 {@code <jsp:attribute>} 普通属性内容的输出为字符串（trim 后）。 */
    public static String capture(PageContext pageContext, TagBody body) throws JspException, IOException {
        if (body == null) {
            return "";
        }
        StringWriter sw = new StringWriter();
        JspFragmentImpl fragment = JspFragmentImpl.of(pageContext, body);
        fragment.invoke(sw);
        return sw.toString();
    }

    /** scope 字符串（page/request/session/application，缺省 page）→ PageContext 常量。 */
    public static int scope(String scope) throws JspException {
        String s = scope == null ? "" : scope.trim();
        return switch (s) {
            case "", "page" -> PageContext.PAGE_SCOPE;
            case "request" -> PageContext.REQUEST_SCOPE;
            case "session" -> PageContext.SESSION_SCOPE;
            case "application" -> PageContext.APPLICATION_SCOPE;
            default -> throw new JspException("Invalid scope [" + scope + "]");
        };
    }

    /** 对象 → 字符串（null → 空串；模板/元素属性语义）。 */
    public static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** XML 属性值转义（{@code <jsp:element>} 动态属性；避免属性值破坏标记/注入）。 */
    public static String escapeXmlAttr(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&#39;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 供测试/诊断：某个标签声明的属性名（排序）。 */
    public static String[] attributeNames(TagInfo info) {
        String[] names = info.attributes().keySet().toArray(new String[0]);
        Arrays.sort(names);
        return names;
    }
}
