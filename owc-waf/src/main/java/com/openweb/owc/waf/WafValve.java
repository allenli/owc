package com.openweb.owc.waf;

import com.openweb.owc.container.Valve;
import com.openweb.owc.servlet.RequestImpl;
import com.openweb.owc.servlet.ResponseImpl;

/**
 * 容器级 WAF 阀：位于 Engine pipeline 的 AccessLogValve 之后、StandardEngineValve 之前。
 *
 * <p>只读请求（不改请求对象）；命中 → 记事件/指标/响应头；block 模式下写出容器自有拦截响应并短路；
 * 未启用/关闭时（阀未注册或 {@code inspect} 立即 false）零额外工作。异常由 {@link WafManager} 按
 * {@code waf.failMode} 处理（open 放行 / closed 403）。</p>
 */
public final class WafValve implements Valve {

    private final WafManager manager;
    private volatile Valve next;

    public WafValve(WafManager manager) {
        this.manager = manager;
    }

    @Override
    public Valve next() {
        return next;
    }

    @Override
    public void setNext(Valve valve) {
        this.next = valve;
    }

    @Override
    public void invoke(RequestImpl request, ResponseImpl response) throws Exception {
        WafManager m = manager;
        if (m != null && m.inspect(request, response)) {
            return;
        }
        // 2026-12-26 R6 F3/L2：应用执行前完成响应侧前置（响应体扫描 → 禁 h2 应用流式以便整包扫描；CSP 提前设置）。
        if (m != null) {
            m.prepareResponse(request, response);
            // R9-D5-01：响应侧扫描不再只在同步 next() 返回后执行；注册到「最终提交前」钩子，覆盖 async 完成、
            // async dispatch、error-page/异常/默认错误体等全部路径（由 ContainerAdapter.commit 统一触发一次）。
            // 与有界缓冲边界扫描/封口幂等：边界已处理时 afterResponse 早退；响应只扫描一次。
            response.addBeforeCommitHook(() -> m.afterResponse(request, response));
        }
        Valve n = next;
        if (n != null) {
            n.invoke(request, response);
        }
    }
}
