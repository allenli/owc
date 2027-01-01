package com.openweb.owc.jsp.runtime;

import java.lang.reflect.Method;

import jakarta.el.ELContext;
import jakarta.el.ELResolver;
import jakarta.el.ExpressionFactory;
import jakarta.el.FunctionMapper;
import jakarta.el.ValueExpression;
import jakarta.el.VariableMapper;
import jakarta.servlet.jsp.JspContext;
import jakarta.servlet.jsp.PageContext;
import jakarta.servlet.jsp.el.ExpressionEvaluator;
import jakarta.servlet.jsp.el.VariableResolver;

import com.openweb.owc.jsp.el.ElEngine;

/**
 * JSP 2.0 legacy EL API（{@code PageContext.getExpressionEvaluator()} /
 * {@code getVariableResolver()}，Jakarta Pages 3.1 仍保留的 deprecated API）的实现。
 *
 * <p>不另起 EL 引擎：表达式求值复用 {@link PageContext#getELContext()}（{@code JspElContext}）的
 * resolver / variable mapper，仅叠加旧 {@link jakarta.servlet.jsp.el.FunctionMapper} 到 EL 5.0
 * {@link FunctionMapper} 的适配；{@code VariableResolver} 走 {@code PageContext.findAttribute}。</p>
 */
final class LegacyElSupport {

    /** R5.1：与 ElEngine 共用固定 Expressly 工厂（JSP 2.0 legacy API 不再走 newInstance()）。 */
    private static final ExpressionFactory FACTORY = ElEngine.expressionFactory();

    private LegacyElSupport() {
    }

    static VariableResolver variableResolver(PageContext pageContext) {
        return name -> {
            try {
                return pageContext.findAttribute(name);
            } catch (RuntimeException e) {
                throw new jakarta.servlet.jsp.el.ELException("Unable to resolve variable [" + name + "]", e);
            }
        };
    }

    static ExpressionEvaluator evaluator(PageContext pageContext) {
        return new ExpressionEvaluator() {
            @Override
            public jakarta.servlet.jsp.el.Expression parseExpression(String expression, Class<?> expectedType,
                                                                     jakarta.servlet.jsp.el.FunctionMapper mapper)
                    throws jakarta.servlet.jsp.el.ELException {
                if (expression == null) {
                    throw new jakarta.servlet.jsp.el.ELException("expression is null");
                }
                String expr = expression.trim();
                if (!expr.startsWith("${") && !expr.startsWith("#{")) {
                    expr = "${" + expr + "}";
                }
                Class<?> type = expectedType == null ? Object.class : expectedType;
                ELContext context = new LegacyElContext(pageContext, mapper);
                try {
                    final ValueExpression ve = FACTORY.createValueExpression(context, expr, type);
                    return new jakarta.servlet.jsp.el.Expression() {
                        @Override
                        public Object evaluate(VariableResolver resolver)
                                throws jakarta.servlet.jsp.el.ELException {
                            return LegacyElSupport.evaluate(context, ve, resolver);
                        }
                    };
                } catch (jakarta.el.ELException e) {
                    throw toLegacy(expression, e);
                } catch (RuntimeException e) {
                    throw new jakarta.servlet.jsp.el.ELException(
                            "Failed to parse EL expression [" + expression + "]: " + e.getMessage(), e);
                }
            }

            @Override
            public Object evaluate(String expression, Class<?> expectedType, VariableResolver resolver,
                                   jakarta.servlet.jsp.el.FunctionMapper mapper)
                    throws jakarta.servlet.jsp.el.ELException {
                return parseExpression(expression, expectedType, mapper).evaluate(resolver);
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static Object evaluate(ELContext context, ValueExpression ve, VariableResolver resolver)
            throws jakarta.servlet.jsp.el.ELException {
        try {
            return ve.getValue(context);
        } catch (jakarta.el.ELException e) {
            throw toLegacy(String.valueOf(ve.getExpressionString()), e);
        } catch (RuntimeException e) {
            throw new jakarta.servlet.jsp.el.ELException("EL evaluation failed: " + e.getMessage(), e);
        }
    }

    private static jakarta.servlet.jsp.el.ELException toLegacy(String expression, Throwable e) {
        return new jakarta.servlet.jsp.el.ELException(
                "Failed to evaluate EL expression [" + expression + "]: " + e.getMessage(), e);
    }

    /** 在 {@code JspElContext} 的 resolver/variableMapper 之上叠加旧 FunctionMapper。 */
    private static final class LegacyElContext extends ELContext {
        private final PageContext pageContext;
        private final jakarta.servlet.jsp.el.FunctionMapper legacyMapper;
        private final ELContext base;

        LegacyElContext(PageContext pageContext, jakarta.servlet.jsp.el.FunctionMapper legacyMapper) {
            this.pageContext = pageContext;
            this.legacyMapper = legacyMapper;
            this.base = pageContext.getELContext();
            putContext(PageContext.class, pageContext);
            putContext(JspContext.class, pageContext);
        }

        @Override
        public ELResolver getELResolver() {
            return base.getELResolver();
        }

        @Override
        public FunctionMapper getFunctionMapper() {
            if (legacyMapper == null) {
                return base.getFunctionMapper();
            }
            return new FunctionMapper() {
                @Override
                public Method resolveFunction(String prefix, String localName) {
                    Method m = legacyMapper.resolveFunction(prefix, localName);
                    if (m == null) {
                        // 旧 mapper 未解析时回退到 TLD 函数映射（保持 JSP 3.1 函数可用）。
                        return base.getFunctionMapper() == null ? null
                                : base.getFunctionMapper().resolveFunction(prefix, localName);
                    }
                    return m;
                }
            };
        }

        @Override
        public VariableMapper getVariableMapper() {
            return base.getVariableMapper();
        }
    }
}
