package com.openweb.owc.container;

import com.openweb.owc.servlet.RequestImpl;
import com.openweb.owc.servlet.ResponseImpl;

/**
 * 标准 Host Valve：选择 Context 并进入 Context Pipeline。
 */
final class StandardHostValve implements Valve {

    private final StandardHost host;
    private Valve next;

    StandardHostValve(StandardHost host) {
        this.host = host;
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
        Context context = null;
        Object attachment = request.containerAttachment();
        if (attachment instanceof MappingResult mapping) {
            context = mapping.context();
        }
        if (context == null) {
            context = host.defaultContext();
        }
        if (context == null) {
            response.sendError(404);
            return;
        }
        context.pipeline().invoke(request, response);
    }
}
