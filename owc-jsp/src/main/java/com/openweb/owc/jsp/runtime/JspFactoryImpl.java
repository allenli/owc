package com.openweb.owc.jsp.runtime;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import jakarta.el.ELContextListener;
import jakarta.el.ELResolver;
import jakarta.el.ExpressionFactory;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.jsp.JspApplicationContext;
import jakarta.servlet.jsp.JspEngineInfo;
import jakarta.servlet.jsp.JspFactory;
import jakarta.servlet.jsp.PageContext;

import com.openweb.owc.jsp.el.ElEngine;

/**
 * {@link JspFactory} 的最小实现（库代码通过 {@code JspFactory.getDefaultFactory()} 取 PageContext 时用）。
 *
 * <p>2026-12-27：先于任何 ServletContextListener 安装（HostDeployer 在 context.start() 之前安装默认工厂），
 * 因此 {@code contextInitialized} 阶段即可调用 {@code getJspApplicationContext(context).addELResolver(...)}
 * （TCK jsp_compelresolver_web / jsp_jspapplicationcontext_web）。每 ServletContext 一个
 * {@link JspApplicationContext} 实例，保存在 ServletContext 属性中：</p>
 * <ul>
 *   <li>{@code addELResolver} 在应用收到首个请求前登记 resolver；首个请求之后调用 → {@link IllegalStateException}
 *       （JSP 3.1 JspApplicationContext Javadoc / TCK invokeIllegalStateExceptionTest）；</li>
 *   <li>登记的 resolver 由 {@code JspElContext} 并入 EL resolver 链（TCK addELResolverTest / compositeElResolverTest）。</li>
 * </ul>
 */
public final class JspFactoryImpl extends JspFactory {

    /** ServletContext 属性：本 context 共享的 JspApplicationContext 实现。 */
    public static final String APP_CONTEXT_ATTRIBUTE = "com.openweb.owc.jsp.JspApplicationContext";

    @Override
    public PageContext getPageContext(Servlet servlet, ServletRequest request, ServletResponse response,
                                      String errorPageURL, boolean needsSession, int bufferSize, boolean autoFlush) {
        if (servlet == null || request == null || response == null) {
            return null;
        }
        jakarta.servlet.http.HttpServletRequest httpReq =
                (jakarta.servlet.http.HttpServletRequest) request;
        jakarta.servlet.http.HttpServletResponse httpResp =
                (jakarta.servlet.http.HttpServletResponse) response;
        jakarta.servlet.http.HttpSession session = httpReq.getSession(needsSession);
        try {
            return PageContextImpl.create(servlet, httpReq, httpResp, session);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Cannot create PageContext: " + e.getMessage(), e);
        }
    }

    @Override
    public void releasePageContext(PageContext pc) {
        if (pc != null) {
            pc.release();
        }
    }

    @Override
    public JspEngineInfo getEngineInfo() {
        return new JspEngineInfo() {
            @Override
            public String getSpecificationVersion() {
                return "3.1";
            }
        };
    }

    @Override
    public JspApplicationContext getJspApplicationContext(ServletContext context) {
        if (context == null) {
            throw new IllegalArgumentException("ServletContext is null");
        }
        Object existing = context.getAttribute(APP_CONTEXT_ATTRIBUTE);
        if (existing instanceof JspApplicationContextImpl impl) {
            return impl;
        }
        synchronized (context) {
            existing = context.getAttribute(APP_CONTEXT_ATTRIBUTE);
            if (existing instanceof JspApplicationContextImpl impl) {
                return impl;
            }
            // R5.1：与 ElEngine 共用固定 Expressly 工厂（不走 newInstance()/TCCL/ServiceLoader）。
            JspApplicationContextImpl created = new JspApplicationContextImpl(ElEngine.expressionFactory());
            context.setAttribute(APP_CONTEXT_ATTRIBUTE, created);
            return created;
        }
    }

    /**
     * 标记该 ServletContext 已经处理过请求：此后 {@code JspApplicationContext.addELResolver} 按规范抛
     * {@link IllegalStateException}（由 JspServlet.service 在首个请求路径调用）。
     */
    public static void markApplicationContextInitialized(ServletContext context) {
        if (context == null) {
            return;
        }
        try {
            Object existing = context.getAttribute(APP_CONTEXT_ATTRIBUTE);
            if (existing instanceof JspApplicationContextImpl impl) {
                impl.markInitialized();
                return;
            }
            if (existing != null) {
                return;
            }
            // 首个请求前应用从未调用 getJspApplicationContext() 时属性尚不存在：在此创建并立即标记，
            // 否则请求开始后再调 getJspApplicationContext().addELResolver(...) 会得到未标记的新实例而
            // 不抛 IllegalStateException（JSP 3.1 JspApplicationContext.addELResolver：首个请求后非法）。
            synchronized (context) {
                existing = context.getAttribute(APP_CONTEXT_ATTRIBUTE);
                if (existing instanceof JspApplicationContextImpl impl) {
                    impl.markInitialized();
                } else if (existing == null) {
                    JspApplicationContextImpl created =
                            new JspApplicationContextImpl(ElEngine.expressionFactory());
                    created.markInitialized();
                    context.setAttribute(APP_CONTEXT_ATTRIBUTE, created);
                }
            }
        } catch (RuntimeException ignored) {
            // context 不可用（已卸载）时忽略
        }
    }

    /** 本 context 已登记的应用级 ELResolver（未登记 → 空列表）；供 JspElContext 并入 EL resolver 链。 */
    public static List<ELResolver> applicationResolvers(ServletContext context) {
        if (context == null) {
            return List.of();
        }
        try {
            Object existing = context.getAttribute(APP_CONTEXT_ATTRIBUTE);
            if (existing instanceof JspApplicationContextImpl impl) {
                return impl.resolvers();
            }
        } catch (RuntimeException ignored) {
            // context 不可用时按无应用级 resolver 处理
        }
        return List.of();
    }

    /** ServletContext 作用域的 JspApplicationContext 实现（EL resolver 注册 + 请求后冻结）。 */
    static final class JspApplicationContextImpl implements JspApplicationContext {
        private final ExpressionFactory expressionFactory;
        private final List<ELResolver> resolvers = new CopyOnWriteArrayList<>();
        private final List<ELContextListener> listeners = new CopyOnWriteArrayList<>();
        private volatile boolean initialized;

        JspApplicationContextImpl(ExpressionFactory expressionFactory) {
            this.expressionFactory = expressionFactory;
        }

        void markInitialized() {
            this.initialized = true;
        }

        List<ELResolver> resolvers() {
            return List.copyOf(resolvers);
        }

        @Override
        public void addELResolver(ELResolver resolver) {
            if (resolver == null) {
                throw new IllegalArgumentException("ELResolver is null");
            }
            if (initialized) {
                throw new IllegalStateException(
                        "JspApplicationContext.addELResolver() cannot be called after a request has been received");
            }
            resolvers.add(resolver);
        }

        @Override
        public ExpressionFactory getExpressionFactory() {
            return expressionFactory;
        }

        @Override
        public void addELContextListener(ELContextListener listener) {
            if (listener != null) {
                listeners.add(listener);
            }
        }
    }
}
