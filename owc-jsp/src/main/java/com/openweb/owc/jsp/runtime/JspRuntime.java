package com.openweb.owc.jsp.runtime;

import jakarta.servlet.ServletContext;

import com.openweb.owc.jsp.JspOptions;
import com.openweb.owc.jsp.taglib.TaglibRegistry;

/**
 * JSP 运行时环境（每个 ServletContext 一份）：JspServlet 在初始化时放入 ServletContext 属性，
 * 由生成的 JSP 代码通过 {@link PageContextImpl#create} 读取。
 */
public final class JspRuntime {

    /** ServletContext 属性名：{@link Env}。 */
    public static final String ENV_ATTRIBUTE = "com.openweb.owc.jsp.runtime.Env";

    private JspRuntime() {
    }

    /**
     * 运行时环境：JSP 配置 + TLD 注册表 + webapp 类加载器 + tag handler 实例池。
     *
     * <p>{@code tagPool} 由 {@link com.openweb.owc.jsp.JspServlet} 持有并在 {@code destroy()} 时清空；
     * 生命周期与 Servlet 绑定（不是 static），卸载后不残留 ClassLoader 引用。旧的 3 参数构造器保留
     * 兼容（不池化：{@link TagPool#disabled()}）。</p>
     */
    public record Env(JspOptions options, TaglibRegistry registry, ClassLoader webappClassLoader, TagPool tagPool) {

        /** 兼容构造：不池化（等价于池化未启用）。 */
        public Env(JspOptions options, TaglibRegistry registry, ClassLoader webappClassLoader) {
            this(options, registry, webappClassLoader, TagPool.disabled());
        }
    }

    public static Env env(ServletContext servletContext) {
        Object v = servletContext == null ? null : servletContext.getAttribute(ENV_ATTRIBUTE);
        return v instanceof Env env ? env : null;
    }
}
