package com.openweb.owc.container;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.core.exception.OwcException;
import com.openweb.owc.core.lifecycle.LifecycleBase;
import com.openweb.owc.core.lifecycle.LifecycleException;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * 容器基类：名称/父子关系/子容器集合/Pipeline/级联生命周期。
 */
public abstract class ContainerBase extends LifecycleBase implements Container {

    private static final Logger LOG = LoggerFactory.getLogger(ContainerBase.class);

    private final String name;
    private volatile Container parent;
    private final CopyOnWriteArrayList<Container> children = new CopyOnWriteArrayList<>();
    private final StandardPipeline pipeline = new StandardPipeline(this);

    protected ContainerBase(String name) {
        this.name = name;
    }

    @Override
    protected String componentName() {
        return getClass().getSimpleName() + "[" + name + "]";
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Container parent() {
        return parent;
    }

    @Override
    public void setParent(Container parent) {
        this.parent = parent;
    }

    @Override
    public Container[] children() {
        return children.toArray(new Container[0]);
    }

    @Override
    public void addChild(Container child) throws ContainerException {
        if (child == null) {
            throw new ContainerException("child must not be null");
        }
        if (child.parent() != null && child.parent() != this) {
            throw new ContainerException("Child [" + child.name() + "] already has a parent");
        }
        child.setParent(this);
        children.add(child);
    }

    @Override
    public void removeChild(Container child) {
        if (children.remove(child)) {
            child.setParent(null);
        }
    }

    @Override
    public Pipeline pipeline() {
        return pipeline;
    }

    @Override
    public void backgroundProcess() {
        for (Container child : children) {
            try {
                child.backgroundProcess();
            } catch (RuntimeException e) {
                LOG.debug("backgroundProcess failed for [{}]: {}", child.name(), e.toString());
            }
        }
    }

    @Override
    protected void initInternal() throws OwcException {
        for (Container child : children) {
            child.init();
        }
    }

    @Override
    protected void startInternal() throws OwcException {
        List<Container> started = new ArrayList<>();
        try {
            for (Container child : children) {
                child.start();
                started.add(child);
            }
        } catch (Throwable t) {
            // M5（R6）：任一子组件启动失败 → 逆序回滚已成功启动的兄弟（stop 释放资源），再向上抛出。
            for (int i = started.size() - 1; i >= 0; i--) {
                Container child = started.get(i);
                try {
                    if (child.getState() == LifecycleState.STARTED) {
                        child.stop();
                    }
                } catch (Throwable rollbackError) {
                    LOG.warn("Failed to roll back started child [{}]: {}",
                            child.name(), rollbackError.getMessage());
                }
            }
            if (t instanceof OwcException oe) {
                throw oe;
            }
            if (t instanceof Error err) {
                throw err;
            }
            if (t instanceof RuntimeException re) {
                throw re;
            }
            throw new LifecycleException("Container [" + name() + "] start failed: " + t, t);
        }
    }

    @Override
    protected void stopInternal() throws OwcException {
        List<Container> snapshot = new ArrayList<>(children);
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            try {
                snapshot.get(i).stop();
            } catch (LifecycleException e) {
                LOG.warn("Failed to stop child [{}]: {}", snapshot.get(i).name(), e.getMessage());
            }
        }
    }

    @Override
    protected void destroyInternal() throws OwcException {
        List<Container> snapshot = new ArrayList<>(children);
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            Container child = snapshot.get(i);
            try {
                // M5（R6）：对仍处于 STARTED 的子组件先 stop 再 destroy（否则 destroy 被状态机拒绝，
                // 导致父 DESTROYED 而子树仍 STARTED 的半销毁）。
                if (child.getState() == LifecycleState.STARTED) {
                    child.stop();
                }
            } catch (Throwable e) {
                LOG.warn("Failed to stop child [{}] before destroy: {}", child.name(), e.getMessage());
            }
            try {
                LifecycleState st = child.getState();
                if (st != LifecycleState.NEW && st != LifecycleState.DESTROYED) {
                    child.destroy();
                }
            } catch (LifecycleException e) {
                LOG.warn("Failed to destroy child [{}]: {}", child.name(), e.getMessage());
            }
        }
    }
}
