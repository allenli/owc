package com.openweb.owc.container;

import com.openweb.owc.servlet.RequestImpl;
import com.openweb.owc.servlet.ResponseImpl;

/**
 * 标准 Wrapper Valve：构建 FilterChain 并调用目标 Servlet。
 */
final class StandardWrapperValve implements Valve {

    private final StandardContext context;
    private Valve next;

    StandardWrapperValve(StandardContext context) {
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
        Object attachment = request.containerAttachment();
        Wrapper wrapper = attachment instanceof MappingResult mapping ? mapping.wrapper() : null;
        if (!(wrapper instanceof StandardWrapper standardWrapper)) {
            response.sendError(404);
            return;
        }
        context.invokeWrapper(standardWrapper, request, response);
    }
}
