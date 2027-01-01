package com.openweb.owc.container;

import jakarta.servlet.Servlet;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletException;

import com.openweb.owc.servlet.ServletConfigImpl;
import com.openweb.owc.servlet.ServletRegistrationImpl;

/**
 * 默认 Wrapper 实现：单个 Servlet 的装载/初始化/销毁。
 */
public final class StandardWrapper extends ContainerBase implements Wrapper {

    private final ServletRegistrationImpl registration;
    private final StandardContext context;
    private volatile Servlet instance;
    private volatile boolean loaded;

    public StandardWrapper(String name, ServletRegistrationImpl registration, StandardContext context) {
        super(name);
        this.registration = registration;
        this.context = context;
    }

    @Override
    public String servletName() {
        return name();
    }

    @Override
    public int loadOnStartup() {
        return registration.loadOnStartup();
    }

    @Override
    public boolean asyncSupported() {
        return registration.asyncSupported();
    }

    @Override
    public Servlet servlet() throws ServletException {
        return load();
    }

    /** 实例化并 init（幂等）。 */
    public synchronized Servlet load() throws ServletException {
        if (loaded && instance != null) {
            return instance;
        }
        ClassLoader previousTccl = Thread.currentThread().getContextClassLoader();
        ClassLoader webappCl = context.servletContext().getClassLoader();
        try {
            if (webappCl != null) {
                Thread.currentThread().setContextClassLoader(webappCl);
            }
            if (registration.servletInstance() != null) {
                instance = registration.servletInstance();
            } else {
                instance = registration.servletClass().getDeclaredConstructor().newInstance();
            }
            ServletConfig config = new ServletConfigImpl(name(), registration.getInitParameters(),
                    context.servletContext());
            instance.init(config);
            loaded = true;
            return instance;
        } catch (ServletException e) {
            throw e;
        } catch (Exception e) {
            throw new ServletException("Failed to initialize servlet [" + name() + "]: " + e.getMessage(), e);
        } finally {
            Thread.currentThread().setContextClassLoader(previousTccl);
        }
    }

    /** 销毁 servlet 实例（Context 停止时调用，幂等）。 */
    public synchronized void destroyServlet() {
        if (loaded && instance != null) {
            ClassLoader previousTccl = Thread.currentThread().getContextClassLoader();
            ClassLoader webappCl = context.servletContext().getClassLoader();
            try {
                if (webappCl != null) {
                    Thread.currentThread().setContextClassLoader(webappCl);
                }
                instance.destroy();
            } catch (RuntimeException e) {
                // 销毁异常不阻断上下文停止
            } finally {
                Thread.currentThread().setContextClassLoader(previousTccl);
                loaded = false;
                instance = null;
            }
        }
    }

    public ServletRegistrationImpl registration() {
        return registration;
    }

    @Override
    public void backgroundProcess() {
        // 无周期任务
    }
}
