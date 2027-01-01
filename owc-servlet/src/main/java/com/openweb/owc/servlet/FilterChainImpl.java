package com.openweb.owc.servlet;

import java.io.IOException;
import java.util.List;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.ServletResponse;

/**
 * {@link FilterChain} 实现：按注册顺序执行匹配的 Filter，末端调用目标 Servlet。
 *
 * <p>2026-12-26：支持目标 Servlet 的 {@code <run-as>} 身份切换——仅在末端 {@link Servlet#service} 调用期间生效
 * （Filter 仍见原始认证身份），并在返回后恢复（含嵌套 forward/include 的栈式恢复）。</p>
 */
public final class FilterChainImpl implements FilterChain {

    private final List<Filter> filters;
    private final Servlet servlet;
    /** 目标 Servlet 的 run-as 角色（null = 不覆盖；空串归一为 null）。 */
    private final String runAsRole;
    private int index;

    public FilterChainImpl(List<Filter> filters, Servlet servlet) {
        this(filters, servlet, null);
    }

    public FilterChainImpl(List<Filter> filters, Servlet servlet, String runAsRole) {
        this.filters = filters;
        this.servlet = servlet;
        this.runAsRole = runAsRole == null || runAsRole.isBlank() ? null : runAsRole.trim();
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response) throws IOException, ServletException {
        if (index < filters.size()) {
            Filter filter = filters.get(index++);
            filter.doFilter(request, response, this);
            return;
        }
        if (servlet != null) {
            RequestImpl impl = unwrap(request);
            if (impl == null) {
                servlet.service(request, response);
                return;
            }
            // 无条件 push/pop：嵌套 forward/include 到无 run-as 的 Servlet 时恢复原始身份，返回外层后还原。
            String previous = impl.beginRunAs(runAsRole);
            try {
                servlet.service(request, response);
            } finally {
                impl.endRunAs(previous);
            }
        }
    }

    /** 剥离应用/容器包装器找到底层 {@link RequestImpl}（最多 16 层；找不到 → null，退化为不切换身份）。 */
    private static RequestImpl unwrap(ServletRequest request) {
        ServletRequest current = request;
        for (int depth = 0; depth < 16; depth++) {
            if (!(current instanceof ServletRequestWrapper wrapper)) {
                break;
            }
            current = wrapper.getRequest();
        }
        return current instanceof RequestImpl impl ? impl : null;
    }
}
