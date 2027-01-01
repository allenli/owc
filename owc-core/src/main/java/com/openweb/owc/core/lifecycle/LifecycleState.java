package com.openweb.owc.core.lifecycle;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 生命周期状态（12 态）。
 *
 * <p>转换矩阵为唯一权威（与 docs/design/lifecycle.md 第 3 节一致）：
 * 非法转换必须被 {@link LifecycleBase} 拒绝并抛 {@link LifecycleException}。</p>
 */
public enum LifecycleState {

    NEW,
    INITIALIZING,
    INITIALIZED,
    STARTING_PREP,
    STARTING,
    STARTED,
    STOPPING_PREP,
    STOPPING,
    STOPPED,
    DESTROYING,
    DESTROYED,
    FAILED;

    private static final Map<LifecycleState, Set<LifecycleState>> TRANSITIONS = buildTransitions();

    private static Map<LifecycleState, Set<LifecycleState>> buildTransitions() {
        Map<LifecycleState, Set<LifecycleState>> m = new EnumMap<>(LifecycleState.class);
        m.put(NEW, set(INITIALIZING));
        m.put(INITIALIZING, set(INITIALIZED, FAILED));
        // INITIALIZED 允许直接 destroy（已初始化未启动的组件可回收，如部署失败清理）
        m.put(INITIALIZED, set(STARTING_PREP, DESTROYING, FAILED));
        // start 与 stop 并发交错时允许转向停止路径
        m.put(STARTING_PREP, set(STARTING, STOPPING_PREP, FAILED));
        m.put(STARTING, set(STARTED, STOPPING_PREP, FAILED));
        m.put(STARTED, set(STOPPING_PREP, FAILED));
        m.put(STOPPING_PREP, set(STOPPING, FAILED));
        m.put(STOPPING, set(STOPPED, FAILED));
        // STOPPED 允许重启（重新进入启动序列）
        m.put(STOPPED, set(STARTING_PREP, DESTROYING));
        m.put(DESTROYING, set(DESTROYED, FAILED));
        m.put(DESTROYED, Collections.emptySet());
        // FAILED 为终止态，仅允许 destroy 回收资源
        m.put(FAILED, set(DESTROYING));
        return Collections.unmodifiableMap(m);
    }

    private static Set<LifecycleState> set(LifecycleState... states) {
        return Collections.unmodifiableSet(EnumSet.of(states[0], slice(states)));
    }

    private static LifecycleState[] slice(LifecycleState[] states) {
        LifecycleState[] rest = new LifecycleState[states.length - 1];
        System.arraycopy(states, 1, rest, 0, rest.length);
        return rest;
    }

    /**
     * 判断从当前状态到目标状态的转换是否合法。
     */
    public boolean canTransitionTo(LifecycleState next) {
        return TRANSITIONS.getOrDefault(this, Collections.emptySet()).contains(next);
    }

    /**
     * 从当前状态可以到达的全部合法目标状态（测试矩阵使用）。
     */
    public Set<LifecycleState> reachableStates() {
        return TRANSITIONS.getOrDefault(this, Collections.emptySet());
    }
}
