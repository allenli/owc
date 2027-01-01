package com.openweb.owc.core.lifecycle;

/**
 * 统一生命周期接口。
 *
 * <p>所有运行时组件（Server/Service/Connector/Engine/Host/Context/Wrapper/Deployer 等）
 * 必须实现本接口并经由 {@link LifecycleBase} 获得状态机保护。</p>
 *
 * <p>事件常量语义（完整设计见 docs/design/lifecycle.md 第 2 节）：
 * BEFORE_X 在转换前、AFTER_X 在完成转换后触发；
 * START/STOP/DESTROY 事件由父组件在调用子组件对应方法前触发。</p>
 */
public interface Lifecycle {

    String BEFORE_INIT_EVENT = "before_init";
    String AFTER_INIT_EVENT = "after_init";
    String START_EVENT = "start";
    String BEFORE_START_EVENT = "before_start";
    String AFTER_START_EVENT = "after_start";
    String STOP_EVENT = "stop";
    String BEFORE_STOP_EVENT = "before_stop";
    String AFTER_STOP_EVENT = "after_stop";
    String BEFORE_DESTROY_EVENT = "before_destroy";
    String DESTROY_EVENT = "destroy";
    String AFTER_DESTROY_EVENT = "after_destroy";
    String PERIODIC_EVENT = "periodic";

    LifecycleState getState();

    void addLifecycleListener(LifecycleListener listener);

    void removeLifecycleListener(LifecycleListener listener);

    void init() throws LifecycleException;

    void start() throws LifecycleException;

    void stop() throws LifecycleException;

    void destroy() throws LifecycleException;
}
