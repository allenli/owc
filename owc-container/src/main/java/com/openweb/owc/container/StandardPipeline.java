package com.openweb.owc.container;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import com.openweb.owc.servlet.RequestImpl;
import com.openweb.owc.servlet.ResponseImpl;

/**
 * {@link Pipeline} 默认实现：扩展 Valve 按注册顺序串联，末端为 basic Valve。
 */
public final class StandardPipeline implements Pipeline {

    private final Container container;
    private final List<Valve> valves = new CopyOnWriteArrayList<>();
    private volatile Valve basic;

    public StandardPipeline(Container container) {
        this.container = container;
    }

    public Container container() {
        return container;
    }

    @Override
    public Valve basic() {
        return basic;
    }

    @Override
    public void setBasic(Valve valve) {
        this.basic = valve;
    }

    @Override
    public void addValve(Valve valve) {
        if (valve == null) {
            throw new IllegalArgumentException("valve must not be null");
        }
        valves.add(valve);
    }

    @Override
    public void removeValve(Valve valve) {
        valves.remove(valve);
    }

    @Override
    public Valve[] valves() {
        return valves.toArray(new Valve[0]);
    }

    @Override
    public void invoke(RequestImpl request, ResponseImpl response) throws Exception {
        Valve first;
        if (valves.isEmpty()) {
            first = basic;
        } else {
            Valve[] array = valves.toArray(new Valve[0]);
            for (int i = 0; i < array.length; i++) {
                array[i].setNext(i + 1 < array.length ? array[i + 1] : basic);
            }
            first = array[0];
        }
        if (first == null) {
            throw new IllegalStateException("Pipeline of [" + container.name() + "] has no valve");
        }
        first.invoke(request, response);
    }
}
