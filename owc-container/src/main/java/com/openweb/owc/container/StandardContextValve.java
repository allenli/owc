package com.openweb.owc.container;

import com.openweb.owc.servlet.RequestImpl;
import com.openweb.owc.servlet.ResponseImpl;

/**
 * 标准 Context Valve：确认 Wrapper 映射结果后继续到 Wrapper Valve；无匹配 → 404。
 */
final class StandardContextValve implements Valve {

    private final StandardContext context;
    private Valve next;

    StandardContextValve(StandardContext context) {
        this.context = context;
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
        String cp = context.path();
        // S-11：getRequestURI() 为原始编码 path；/ctx → /ctx/ 判定须用解码/规范化后的派发路径。
        String uri = request.decodedRequestURI();
        if (cp != null && !cp.isEmpty() && uri != null && uri.equals(cp)) {
            // Servlet 规范：/ctx（缺尾斜杠）→ 302 /ctx/（+query）。
            // 否则页面内相对链接会基于 / 解析而丢掉 context 前缀（如 /hello.jsp 而不是 /jsp-demo/hello.jsp）。
            String q = request.getQueryString();
            response.sendRedirectRelative(cp + "/" + (q == null || q.isEmpty() ? "" : "?" + q));
            return;
        }
        Object attachment = request.containerAttachment();
        Wrapper wrapper = attachment instanceof MappingResult mapping ? mapping.wrapper() : null;
        if (wrapper == null) {
            // 无 Servlet 匹配：仍按 URL 模式执行 Filter 链（Servlet 规范）；链末端 404。
            // 例：Struts2 的 /* Filter 需要接管未映射到 Servlet 的 /api/hello 等路径。
            context.invokeNoMatch(request, response);
            return;
        }
        if (next == null) {
            throw new IllegalStateException("No wrapper valve in context pipeline");
        }
        next.invoke(request, response);
    }

    StandardContext context() {
        return context;
    }
}
