package com.openweb.owc.container;

import com.openweb.owc.servlet.RequestImpl;
import com.openweb.owc.servlet.ResponseImpl;

/**
 * 标准 Engine Valve：按 Host 头选择虚拟主机并进入 Host Pipeline。
 */
final class StandardEngineValve implements Valve {

    private final StandardEngine engine;
    private Valve next;

    StandardEngineValve(StandardEngine engine) {
        this.engine = engine;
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
        Host host = null;
        Object attachment = request.containerAttachment();
        if (attachment instanceof MappingResult mapping) {
            host = mapping.host();
        }
        if (host == null) {
            host = engine.defaultHost();
        }
        if (host == null) {
            response.sendError(404);
            return;
        }
        host.pipeline().invoke(request, response);
    }
}
