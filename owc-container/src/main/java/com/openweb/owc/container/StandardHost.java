package com.openweb.owc.container;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 默认 Host 实现。
 */
public final class StandardHost extends ContainerBase implements Host {

    private final StandardEngine engine;
    private final Mapper mapper;
    private final Map<String, Context> contexts = new LinkedHashMap<>();
    /** m1（R6）：热部署 add/remove 与请求路由/管理面读取并发 → 锁 + 快照。 */
    private final Object contextsLock = new Object();

    public StandardHost(String name, StandardEngine engine, Mapper mapper) {
        super(name);
        this.engine = engine;
        this.mapper = mapper;
        pipeline().setBasic(new StandardHostValve(this));
    }

    public StandardEngine engine() {
        return engine;
    }

    public Mapper mapper() {
        return mapper;
    }

    @Override
    public Context addContext(String contextPath, Context context) {
        String cp = normalizeContextPath(contextPath);
        synchronized (contextsLock) {
            contexts.put(cp, context);
            mapper.addContext(name(), cp, context);
            try {
                addChild(context);
            } catch (ContainerException e) {
                throw new IllegalStateException(e);
            }
        }
        return context;
    }

    @Override
    public Context findContext(String contextPath) {
        synchronized (contextsLock) {
            return contexts.get(normalizeContextPath(contextPath));
        }
    }

    public Context removeContext(String contextPath) {
        String cp = normalizeContextPath(contextPath);
        synchronized (contextsLock) {
            Context removed = contexts.remove(cp);
            if (removed != null) {
                removeChild(removed);
            }
            return removed;
        }
    }

    @Override
    public Context[] contexts() {
        synchronized (contextsLock) {
            return contexts.values().toArray(new Context[0]);
        }
    }

    public Context defaultContext() {
        synchronized (contextsLock) {
            Context root = contexts.get("");
            if (root != null) {
                return root;
            }
            return contexts.isEmpty() ? null : contexts.values().iterator().next();
        }
    }

    static String normalizeContextPath(String path) {
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return "";
        }
        String p = path.startsWith("/") ? path : "/" + path;
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }
}
