package com.openweb.owc.servlet;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;

/**
 * 容器内部的派发回调（forward / include / error / async 统一入口）。
 *
 * <p>由 owc-container 的 StandardContext 实现；owc-servlet 不依赖 owc-container。</p>
 */
public interface DispatchSupport {

    /**
     * @param target 目标路径（相对 context root，以 "/" 开头）或 servlet 名（named=true）
     * @param type   派发类型
     * @param named  true 表示按 servlet 名派发（getNamedDispatcher）
     */
    void dispatch(RequestImpl request, ResponseImpl response, String target,
                  DispatcherType type, boolean named) throws ServletException, java.io.IOException;

    /**
     * 派发（forward/include）并把调用方传入的（可能已被 Filter 包装的）request/response 交给目标资源。
     * Servlet 规范要求 forward/include 沿用传入对象；容器不得剥离应用注册的包装器（否则如 gzip
     * 包装器会失效，目标 JSP 直接写底层 response → 包装器事后 getOutputStream() 抛 IllegalStateException）。
     */
    default void dispatch(RequestImpl request, ResponseImpl response,
                          ServletRequest dispatchRequest, ServletResponse dispatchResponse,
                          String target, DispatcherType type, boolean named)
            throws ServletException, java.io.IOException {
        dispatch(request, response, target, type, named);
    }

    /**
     * 异步超时/错误兜底：容器可选择直接完成响应。
     */
    default void asyncFallback(RequestImpl request, ResponseImpl response, int status) {
        response.setStatus(status);
    }

    /** 该请求的 ServletRequest/ServletResponse 包装器（异步事件使用）。 */
    default ServletRequest facadeRequest(RequestImpl request) {
        return request;
    }

    default ServletResponse facadeResponse(ResponseImpl response) {
        return response;
    }
}
