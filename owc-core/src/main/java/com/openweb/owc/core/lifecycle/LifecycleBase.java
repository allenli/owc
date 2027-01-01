package com.openweb.owc.core.lifecycle;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.core.exception.OwcException;

/**
 * 生命周期模板基类（模板方法模式）。
 *
 * <p>约定（docs/design/lifecycle.md）：</p>
 * <ul>
 *   <li>init/start/stop/destroy 为 final 模板，子类只实现 {@code *Internal} 钩子；</li>
 *   <li>每次状态变更经 {@link LifecycleState} 转换矩阵白名单校验，非法转换抛异常；</li>
 *   <li>钩子抛出任何异常 → 组件转入 FAILED，原异常包装为 LifecycleException 重抛；
 *       致命 Error 原样抛出；</li>
 *   <li>start() 在 NEW 态时隐式先执行 init()；stop()/destroy() 幂等（安全侧），
 *       重复 start() 抛异常（严格侧）；</li>
 *   <li>状态与监听器均线程安全，并发调用不产生非法态。</li>
 * </ul>
 */
public abstract class LifecycleBase implements Lifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(LifecycleBase.class);

    private final Object stateLock = new Object();

    private volatile LifecycleState state = LifecycleState.NEW;

    private final List<LifecycleListener> listeners = new CopyOnWriteArrayList<>();

    /** 初始化内部资源。 */
    protected abstract void initInternal() throws OwcException;

    /** 启动内部资源。 */
    protected abstract void startInternal() throws OwcException;

    /** 停止内部资源。 */
    protected abstract void stopInternal() throws OwcException;

    /** 销毁并回收内部资源。 */
    protected abstract void destroyInternal() throws OwcException;

    /** 组件显示名（默认取类名），用于日志与异常信息。 */
    protected String componentName() {
        return getClass().getSimpleName();
    }

    @Override
    public LifecycleState getState() {
        return state;
    }

    @Override
    public void addLifecycleListener(LifecycleListener listener) {
        listeners.add(listener);
    }

    @Override
    public void removeLifecycleListener(LifecycleListener listener) {
        listeners.remove(listener);
    }

    @Override
    public final void init() throws LifecycleException {
        fireLifecycleEvent(BEFORE_INIT_EVENT);
        transition(LifecycleState.INITIALIZING, "init");
        try {
            initInternal();
        } catch (Throwable t) {
            fail(LifecycleState.INITIALIZING, t);
        }
        transition(LifecycleState.INITIALIZED, "init");
        fireLifecycleEvent(AFTER_INIT_EVENT);
    }

    @Override
    public final void start() throws LifecycleException {
        if (state == LifecycleState.NEW) {
            init();
        }
        if (state == LifecycleState.STARTED) {
            throw new LifecycleException(
                    "Component [" + componentName() + "] is already STARTED; duplicate start() is not allowed");
        }
        fireLifecycleEvent(BEFORE_START_EVENT);
        transition(LifecycleState.STARTING_PREP, "start");
        transition(LifecycleState.STARTING, "start");
        try {
            startInternal();
        } catch (Throwable t) {
            fail(LifecycleState.STARTING, t);
        }
        transition(LifecycleState.STARTED, "start");
        fireLifecycleEvent(AFTER_START_EVENT);
    }

    @Override
    public final void stop() throws LifecycleException {
        if (isStoppedOrStopping()) {
            return; // 幂等：重复/并发 stop 为 no-op
        }
        if (state == LifecycleState.NEW || state == LifecycleState.INITIALIZING
                || state == LifecycleState.INITIALIZED) {
            throw new LifecycleException(
                    "Component [" + componentName() + "] cannot stop from state " + state
                            + ": not started yet");
        }
        fireLifecycleEvent(BEFORE_STOP_EVENT);
        transition(LifecycleState.STOPPING_PREP, "stop");
        transition(LifecycleState.STOPPING, "stop");
        try {
            stopInternal();
        } catch (Throwable t) {
            fail(LifecycleState.STOPPING, t);
        }
        transition(LifecycleState.STOPPED, "stop");
        fireLifecycleEvent(AFTER_STOP_EVENT);
    }

    @Override
    public final void destroy() throws LifecycleException {
        if (state == LifecycleState.DESTROYED) {
            return; // 幂等
        }
        if (state == LifecycleState.NEW) {
            throw new LifecycleException(
                    "Component [" + componentName() + "] cannot destroy from state NEW: not initialized");
        }
        fireLifecycleEvent(BEFORE_DESTROY_EVENT);
        transition(LifecycleState.DESTROYING, "destroy");
        try {
            destroyInternal();
        } catch (Throwable t) {
            fail(LifecycleState.DESTROYING, t);
        }
        transition(LifecycleState.DESTROYED, "destroy");
        fireLifecycleEvent(AFTER_DESTROY_EVENT);
    }

    /**
     * 发布生命周期事件。监听器抛出的异常仅记录日志，不中断状态机。
     */
    public void fireLifecycleEvent(String type) {
        if (listeners.isEmpty()) {
            return;
        }
        LifecycleEvent event = new LifecycleEvent(this, type);
        for (LifecycleListener listener : listeners) {
            try {
                listener.lifecycleEvent(event);
            } catch (Throwable t) {
                LOG.error("Lifecycle listener failed on event [{}] of [{}]: {}", type, componentName(),
                        t.getMessage(), t);
            }
        }
    }

    private boolean isStoppedOrStopping() {
        return state == LifecycleState.STOPPED || state == LifecycleState.STOPPING
                || state == LifecycleState.STOPPING_PREP || state == LifecycleState.DESTROYING
                || state == LifecycleState.DESTROYED;
    }

    private void transition(LifecycleState target, String action) throws LifecycleException {
        synchronized (stateLock) {
            if (!state.canTransitionTo(target)) {
                throw new LifecycleException(
                        "Component [" + componentName() + "] illegal state transition " + state
                                + " -> " + target + " during " + action);
            }
            state = target;
        }
    }

    private void fail(LifecycleState phase, Throwable t) throws LifecycleException {
        if (t instanceof Error error) {
            throw error; // 致命错误（OOM/StackOverflow 等）不包装
        }
        synchronized (stateLock) {
            if (state.canTransitionTo(LifecycleState.FAILED)) {
                state = LifecycleState.FAILED;
            }
        }
        throw new LifecycleException(
                "Component [" + componentName() + "] failed during " + phase + ": " + t, t);
    }
}
