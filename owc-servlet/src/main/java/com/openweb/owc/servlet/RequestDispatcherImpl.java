package com.openweb.owc.servlet;

import java.io.IOException;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.ServletResponseWrapper;
import jakarta.servlet.http.HttpServletMapping;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import jakarta.servlet.http.MappingMatch;

/**
 * {@link RequestDispatcher} 实现：路径派发（forward/include）与命名派发。
 *
 * <p>语义要点：forward 前响应未提交检查、缓冲清理、forward 与 include 的属性、
 * 请求映射字段的保存与恢复、dispatcherType 切换。</p>
 */
public final class RequestDispatcherImpl implements RequestDispatcher {

    /**
     * forward 完成标记（请求属性）。JSP 运行时据此在页面收尾时丢弃调用页缓冲（含 forward 前已写、
     * 尚未 flush 的模板文本）：forward 已提交目标页面输出，调用页剩余内容不得追加。
     * 与 {@code com.openweb.owc.jsp.runtime.PageContextImpl.release()} 同名读取（owc-jsp 不依赖
     * owc-servlet，故以字符串常量共享；对齐 Tomcat ResponseFacade.finish 语义）。
     */
    public static final String FORWARD_COMPLETED_ATTRIBUTE = "com.openweb.owc.servlet.forwardCompleted";

    private final String target;
    private final boolean named;
    /** 创建该派发器的 ServletContext（跨 Context 派发时为目标 Context；null → 使用请求当前 Context）。 */
    private final ApplicationContextImpl context;

    RequestDispatcherImpl(String target, boolean named) {
        this(target, named, null);
    }

    RequestDispatcherImpl(String target, boolean named, ApplicationContextImpl context) {
        this.target = target;
        this.named = named;
        this.context = context;
    }

    @Override
    public void forward(ServletRequest servletRequest, ServletResponse servletResponse)
            throws ServletException, IOException {
        RequestImpl req = unwrapRequest(servletRequest);
        ResponseImpl res = unwrapResponse(servletResponse);
        if (res.isCommitted()) {
            throw new IllegalStateException("Cannot forward: response has already been committed");
        }
        servletResponse.resetBuffer(); // 清除未提交的输出（作用于调用方传入的 response，尊重包装器）
        req.flushWriterIfAny();

        State state = new State(req);
        int parameterDepth = req.dispatchParameterDepth();
        // Servlet 6.0 §8.4：jakarta.servlet.forward.* 仅对路径型 forward 设置；命名 forward（getNamedDispatcher）
        // 不设置（TCK getRequestAttributes5）。
        boolean setForwardAttributes = !named && req.getAttribute(FORWARD_REQUEST_URI) == null;
        if (setForwardAttributes) {
            req.setAttribute(FORWARD_REQUEST_URI, state.requestURI);
            req.setAttribute(FORWARD_CONTEXT_PATH, state.contextPath);
            req.setAttribute(FORWARD_SERVLET_PATH, state.servletPath);
            if (state.pathInfo != null) {
                req.setAttribute(FORWARD_PATH_INFO, state.pathInfo);
            }
            if (state.queryString != null) {
                req.setAttribute(FORWARD_QUERY_STRING, state.queryString);
            }
            req.setAttribute(FORWARD_MAPPING, state.mapping);
        }
        req.setDispatcherType(DispatcherType.FORWARD);
        ApplicationContextImpl originContext = req.servletContextImpl();
        DispatchSupport originSupport = req.dispatchSupport();
        boolean crossContext = context != null && context != originContext;
        DispatchSupport targetSupport = crossContext ? context.dispatchSupport() : originSupport;
        try {
            if (targetSupport == null) {
                throw new ServletException(crossContext
                        ? "Target context has no container dispatcher for cross-context forward"
                        : "No container dispatcher available for forward");
            }
            if (crossContext) {
                // 跨 Context 派发（OWC-DESIGN-017）：目标 Servlet 看到目标 Context 的 ServletContext / 映射字段
                req.setServletContext(context);
                req.setDispatchSupport(targetSupport);
            }
            // 保留调用方传入的 request/response（可能被 Filter 包装）：规范要求 forward 沿用它们，
            // 不得剥离包装器（否则 GZipFilter 等响应包装器失效）。
            targetSupport.dispatch(req, res, servletRequest, servletResponse, target, DispatcherType.FORWARD, named);
        } finally {
            if (crossContext) {
                req.setServletContext(originContext);
                req.setDispatchSupport(originSupport);
            }
            state.restore(req);
            req.restoreDispatchParameters(parameterDepth);
            if (setForwardAttributes) {
                req.removeAttribute(FORWARD_REQUEST_URI);
                req.removeAttribute(FORWARD_CONTEXT_PATH);
                req.removeAttribute(FORWARD_SERVLET_PATH);
                req.removeAttribute(FORWARD_PATH_INFO);
                req.removeAttribute(FORWARD_QUERY_STRING);
                req.removeAttribute(FORWARD_MAPPING);
            }
        }
        servletResponse.flushBuffer(); // forward 完成后提交（经传入的 response，尊重包装器）
        req.setAttribute(FORWARD_COMPLETED_ATTRIBUTE, Boolean.TRUE);
        // Servlet 6.0 §8.4：forward 返回后调用方不得再向响应追加输出（对齐 Tomcat
        // ResponseFacade.finish）。JSP 中直接调用 RequestDispatcher.forward 后页面剩余模板文本 /
        // 脚本输出必须丢弃（TCK implicitImportServletTest）。
        // 仅当 forward 直接面对容器原始 ResponseImpl 时关闭后续输出；Filter 响应包装器场景由包装器
        // 在链后写回底层响应（gzip/捕获式 Filter），不能封底层，否则包装器缓冲会被丢弃
        // （RequestDispatcherWrapperIntegrationTest.forwardKeepsFilterResponseWrapper）。
        if (servletResponse == res) {
            res.suspendOutput();
        }
    }

    @Override
    public void include(ServletRequest servletRequest, ServletResponse servletResponse)
            throws ServletException, IOException {
        RequestImpl req = unwrapRequest(servletRequest);
        ResponseImpl res = unwrapResponse(servletResponse);
        State state = new State(req);
        int parameterDepth = req.dispatchParameterDepth();
        req.setDispatcherType(DispatcherType.INCLUDE);
        // include 不改变调用方的 requestURI/queryString/getHttpServletMapping()（目标值经 include.* 属性暴露）。
        HttpServletMapping originalMapping = req.getHttpServletMapping();
        String originalURI = req.getRequestURI();
        String originalQuery = req.getQueryString();
        req.beginInclude(originalMapping, originalURI, originalQuery);
        if (named) {
            req.beginNamedInclude();
        }
        ApplicationContextImpl originContext = req.servletContextImpl();
        DispatchSupport originSupport = req.dispatchSupport();
        boolean crossContext = context != null && context != originContext;
        DispatchSupport targetSupport = crossContext ? context.dispatchSupport() : originSupport;
        try {
            if (targetSupport == null) {
                throw new ServletException(crossContext
                        ? "Target context has no container dispatcher for cross-context include"
                        : "No container dispatcher available for include");
            }
            if (crossContext) {
                req.setServletContext(context);
                req.setDispatchSupport(targetSupport);
            }
            // 保留调用方传入的 request/response 包装器（include 的输出同样必须写经包装器）
            targetSupport.dispatch(req, res, servletRequest, servletResponse, target, DispatcherType.INCLUDE, named);
        } finally {
            if (named) {
                req.endNamedInclude();
            }
            req.endInclude();
            if (crossContext) {
                req.setServletContext(originContext);
                req.setDispatchSupport(originSupport);
            }
            state.restore(req);
            req.restoreDispatchParameters(parameterDepth);
        }
    }

    static RequestImpl unwrapRequest(ServletRequest request) {
        // R2 async（TCK servletrequestwrapper30#getDispatcherTypeTestForward/Include）：包装器可能是
        // 泛型 ServletRequestWrapper（不实现 HttpServletRequest），不能只兼容 HttpServletRequestWrapper。
        // HttpServletRequestWrapper 继承自 ServletRequestWrapper，统一按基类逐层解包即可。
        ServletRequest current = request;
        while (current instanceof ServletRequestWrapper wrapper) {
            ServletRequest next = wrapper.getRequest();
            if (next == null || next == current) {
                break;
            }
            current = next;
        }
        if (current instanceof RequestImpl impl) {
            return impl;
        }
        throw new IllegalArgumentException("ServletRequest was not created by OWC");
    }

    static ResponseImpl unwrapResponse(ServletResponse response) {
        // 同上：兼容泛型 ServletResponseWrapper（HttpServletResponseWrapper 亦为其子类）。
        ServletResponse current = response;
        while (current instanceof ServletResponseWrapper wrapper) {
            ServletResponse next = wrapper.getResponse();
            if (next == null || next == current) {
                break;
            }
            current = next;
        }
        if (current instanceof ResponseImpl impl) {
            return impl;
        }
        throw new IllegalArgumentException("ServletResponse was not created by OWC");
    }

    /** forward/include 前后需要保存与恢复的请求状态。 */
    private static final class State {
        final String requestURI;
        final String decodedRequestURI;
        final String contextPath;
        final String servletPath;
        final String pathInfo;
        final String queryString;
        final String servletName;
        final String matchValue;
        final String pattern;
        final MappingMatch match;
        final DispatcherType dispatcherType;
        final HttpServletMapping mapping;
        /** R2 async：forward/include 期间 asyncSupported 会被按目标链 AND；返回时恢复调用前值。 */
        final boolean asyncSupported;

        State(RequestImpl req) {
            this.requestURI = req.getRequestURI();
            this.decodedRequestURI = req.decodedRequestURI();
            this.contextPath = req.getContextPath();
            this.servletPath = req.getServletPath();
            this.pathInfo = req.getPathInfo();
            this.queryString = req.getQueryString();
            this.dispatcherType = req.getDispatcherType();
            this.servletName = req.currentServletName();
            this.matchValue = req.matchValue();
            this.pattern = req.mappingPattern();
            this.match = req.mappingMatch();
            this.mapping = req.getHttpServletMapping();
            this.asyncSupported = req.isAsyncSupported();
        }

        void restore(RequestImpl req) {
            req.setRequestURI(requestURI);
            req.setDecodedRequestURI(decodedRequestURI);
            req.setMappingFields(contextPath, servletPath, pathInfo, servletName, matchValue, pattern, match);
            req.setQueryString(queryString);
            req.setDispatcherType(dispatcherType);
            req.setAsyncSupported(asyncSupported);
        }
    }
}
