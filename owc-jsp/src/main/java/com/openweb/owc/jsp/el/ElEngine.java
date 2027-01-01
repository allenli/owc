package com.openweb.owc.jsp.el;

import jakarta.el.ELContext;
import jakarta.el.ELException;
import jakarta.el.ExpressionFactory;
import jakarta.el.MethodExpression;
import jakarta.el.ValueExpression;
import jakarta.servlet.jsp.PageContext;

import org.glassfish.expressly.ExpressionFactoryImpl;

/**
 * EL 5.0 入口（Expressly 实现）：立即求值 + deferred 表达式构造。
 *
 * <ul>
 *   <li>{@link #evaluate}/{@link #value}：立即求值（{@code ${...}} 模板/非 deferred 属性等）；</li>
 *   <li>{@link #valueExpression}/{@link #methodExpression}/{@link #constantValueExpression}：构造真正的
 *       延迟 {@code ValueExpression}/{@code MethodExpression}（不在构造时求值，由标签在需要时调用
 *       {@code getValue}/{@code invoke}）；用于 TLD {@code <deferred-value>}/{@code <deferred-method>}
 *       与 tag 文件 deferred 属性——翻译器 {@code TaglibJspTranslator.deferredExpression} 生成，
 *       opt-in {@code jsp.el.deferred.enabled}，边界见 {@code docs/design/jsp-taglib-design.md} §18.1。</li>
 * </ul>
 *
 * <p>表达式来自 JSP 源（翻译期静态确定），<b>不</b>对请求参数/数据做二次求值。</p>
 *
 * <p>2026-12-26 集成审计：EL 求值/延迟表达式构造统一复用 {@code pageContext.getELContext()}
 * （{@link JspElContext}），使 JSTL {@code <c:set value="#{...}"/>} 写入的 {@code VariableMapper}
 * 与模板 {@code ${...}}/延迟表达式共享（此前每次 new JspElContext，变量映射不可见）。若传入的
 * TLD 函数表与缓存上下文不一致（直接调用 ElEngine 的场景），才回退到临时上下文；R5 起按<b>值</b>
 * 比较函数表（{@link JspFunctions#equals}），同值不同实例也复用缓存上下文，不丢 {@code VariableMapper}。</p>
 *
 * <p><b>ExpressionFactory 固定（R5 安全加固）：</b>EL 实现固定为容器自带的 Expressly
 * （{@link ExpressionFactoryImpl} 直接构造），<b>不走</b> {@code ExpressionFactory.newInstance()}
 * 的 {@code ServiceLoader}/{@code TCCL}/系统属性发现链。因此应用自带
 * {@code META-INF/services/jakarta.el.ExpressionFactory} 或设置
 * {@code jakarta.el.ExpressionFactory} 系统属性都不能替换 OWC 的 EL 实现；应用仍可自行调用
 * {@code ExpressionFactory.newInstance()} 使用自己的实现（如 {@code ELProcessor} 场景）。</p>
 *
 * <p><b>R5.1 全入口统一：</b>同一固定工厂也供 {@code TagRuntime}（TLD 属性强制转换）、
 * {@code JspFactoryImpl}（{@code JspApplicationContext.getExpressionFactory()}）与
 * {@code LegacyElSupport}（JSP 2.0 legacy EL API）复用；OWC 内部的 EL 入口不再走
 * {@code ExpressionFactory.newInstance()}。</p>
 */
public final class ElEngine {

    /**
     * 固定使用容器自带的 Expressly 实现（owc-jsp 直接依赖 expressly，模块白名单不变）。
     * 不调用 {@link ExpressionFactory#newInstance()}：其经 TCCL 的 ServiceLoader / 系统属性查找
     * 可被应用自带 EL 实现覆盖（R3/R5 审计风险）。
     */
    private static final ExpressionFactory FACTORY = new ExpressionFactoryImpl();

    private ElEngine() {
    }

    /** 求值（返回原始对象）。表达式可带或不带 {@code ${...}} 包裹。 */
    public static Object evaluate(String expression, PageContext pageContext, JspFunctions functions) {
        if (expression == null) {
            return null;
        }
        String expr = expression.trim();
        if (!expr.startsWith("${") && !expr.startsWith("#{")) {
            expr = "${" + expr + "}";
        }
        try {
            ELContext context = context(pageContext, functions);
            ValueExpression ve = FACTORY.createValueExpression(context, expr, Object.class);
            return ve.getValue(context);
        } catch (ELException e) {
            throw new IllegalStateException(failureMessage(expression, e), e);
        } catch (RuntimeException e) {
            if (e instanceof IllegalStateException ise) {
                throw ise;
            }
            throw new IllegalStateException(failureMessage(expression, e), e);
        }
    }

    /** 求值并转字符串（null → 空串；JSP 模板内 {@code ${...}} 语义）。 */
    public static String value(String expression, PageContext pageContext, JspFunctions functions) {
        Object result = evaluate(expression, pageContext, functions);
        return result == null ? "" : String.valueOf(result);
    }

    // ------------------------------------------------------------------
    // 真 deferred（2026-12-25）：ValueExpression / MethodExpression
    // ------------------------------------------------------------------

    /**
     * 创建 {@code ValueExpression}（真 deferred：不立即求值；由标签在需要时调用
     * {@code ve.getValue(pageContext.getELContext())}）。表达式为 {@code #{...}}（或裸表达式 → 包成 {@code #{...}}）。
     */
    public static ValueExpression valueExpression(String expression, PageContext pageContext,
                                                 JspFunctions functions, Class<?> expectedType) {
        String expr = asDeferred(expression);
        try {
            ELContext context = context(pageContext, functions);
            return FACTORY.createValueExpression(context, expr,
                    expectedType == null ? Object.class : expectedType);
        } catch (ELException e) {
            throw new IllegalStateException(failureMessage(expression, e), e);
        } catch (RuntimeException e) {
            if (e instanceof IllegalStateException ise) {
                throw ise;
            }
            throw new IllegalStateException(failureMessage(expression, e), e);
        }
    }

    /**
     * 创建 {@code MethodExpression}（真 deferred：标签调用 {@code me.invoke(pageContext.getELContext(), args)}）。
     *
     * @param returnType 方法签名返回类型（void → {@code Void.TYPE}）
     * @param paramTypes 方法签名参数类型（无参 → 空数组）
     */
    public static MethodExpression methodExpression(String expression, PageContext pageContext,
                                                    JspFunctions functions, Class<?> returnType,
                                                    Class<?>[] paramTypes) {
        // #{...} 方法表达式原样；字面量（如 "hello" / "496"）保持字面量交 Expressly 作为
        // literal method expression（invoke 返回按签名强转后的字面量；TCK LiteralExprAsMethodExpr）。
        String expr = expression == null ? "" : expression.trim();
        try {
            ELContext context = context(pageContext, functions);
            return FACTORY.createMethodExpression(context, expr,
                    returnType == null ? Object.class : returnType,
                    paramTypes == null ? new Class<?>[0] : paramTypes);
        } catch (ELException e) {
            throw new IllegalStateException(failureMessage(expression, e), e);
        } catch (RuntimeException e) {
            if (e instanceof IllegalStateException ise) {
                throw ise;
            }
            throw new IllegalStateException(failureMessage(expression, e), e);
        }
    }

    /**
     * 立即值 / 字面量 → 常量 {@code ValueExpression}（deferred-value 属性得到 {@code ${...}} 或字面量时，
     * 按 JSP 语义以「立即值」包装为 ValueExpression 交给标签）。
     */
    public static ValueExpression constantValueExpression(Object value, Class<?> expectedType) {
        try {
            return FACTORY.createValueExpression(value, expectedType == null ? Object.class : expectedType);
        } catch (ELException e) {
            throw new IllegalStateException("EL constant ValueExpression failed: " + e.getMessage(), e);
        }
    }

    /**
     * 取本次 EL 使用的上下文：优先复用 {@code pageContext.getELContext()}（同一页共享 VariableMapper/
     * FunctionMapper；JSTL deferred c:set 依赖此语义）。
     *
     * <p>R5（P2-4）：函数表按<b>值</b>比较（{@link JspFunctions#equals}，条目序列相等）而非引用相等——
     * 同值不同 {@code JspFunctions} 实例（如不同翻译单元/直接调用 ElEngine 的场景）也复用 PageContext
     * 缓存的 {@link JspElContext}，不会新建上下文而丢失已写入的 {@code VariableMapper} 绑定；仅当函数表
     * 值不同才回退临时上下文。</p>
     */
    private static ELContext context(PageContext pageContext, JspFunctions functions) {
        JspFunctions f = functions == null ? JspFunctions.EMPTY : functions;
        ELContext ctx = pageContext.getELContext();
        if (ctx instanceof JspElContext jc && jc.functions().equals(f)) {
            return ctx;
        }
        return new JspElContext(pageContext, f);
    }

    /**
     * 容器内统一使用的固定 Expressly 工厂（R5.1 起 {@code TagRuntime}/{@code JspFactoryImpl}/
     * {@code LegacyElSupport} 与测试共用）；不受 TCCL/ServiceLoader/系统属性影响。
     */
    public static ExpressionFactory expressionFactory() {
        return FACTORY;
    }

    /** {@code #{...}} / {@code ${...}} → 原样；裸表达式 → 包成 {@code #{...}}。 */
    private static String asDeferred(String expression) {
        String e = expression == null ? "" : expression.trim();
        if (!e.startsWith("${") && !e.startsWith("#{")) {
            e = "#{" + e + "}";
        }
        return e;
    }

    private static String failureMessage(String expression, RuntimeException e) {
        // 不把完整表达式/堆栈回显；只给截断摘要（日志侧仍保完整栈）
        String src = expression == null ? "" : expression.replaceAll("\\s+", " ").trim();
        if (src.length() > 80) {
            src = src.substring(0, 77) + "...";
        }
        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (msg.length() > 200) {
            msg = msg.substring(0, 200);
        }
        return "EL evaluation failed: " + msg + " [expr: " + src + "]";
    }
}
