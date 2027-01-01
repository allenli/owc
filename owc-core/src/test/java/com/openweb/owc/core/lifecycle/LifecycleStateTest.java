package com.openweb.owc.core.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * 状态机转换矩阵全量测试（与 docs/design/lifecycle.md 第 3 节一致）。
 */
class LifecycleStateTest {

    @Test
    void newStateOnlyAllowsInitializing() {
        assertThat(LifecycleState.NEW.reachableStates())
                .containsExactly(LifecycleState.INITIALIZING);
        assertThat(LifecycleState.NEW.canTransitionTo(LifecycleState.INITIALIZING)).isTrue();
        assertThat(LifecycleState.NEW.canTransitionTo(LifecycleState.STARTING_PREP)).isFalse();
        assertThat(LifecycleState.NEW.canTransitionTo(LifecycleState.STARTED)).isFalse();
        assertThat(LifecycleState.NEW.canTransitionTo(LifecycleState.DESTROYING)).isFalse();
        assertThat(LifecycleState.NEW.canTransitionTo(LifecycleState.FAILED)).isFalse();
    }

    @Test
    void initializingAllowsInitializedOrFailed() {
        assertThat(LifecycleState.INITIALIZING.reachableStates())
                .containsExactlyInAnyOrder(LifecycleState.INITIALIZED, LifecycleState.FAILED);
    }

    @Test
    void initializedAllowsStartingPrepOrFailed() {
        assertThat(LifecycleState.INITIALIZED.reachableStates())
                .containsExactlyInAnyOrder(LifecycleState.STARTING_PREP, LifecycleState.DESTROYING,
                        LifecycleState.FAILED);
    }

    @Test
    void startingPrepAllowsStartingStoppingPrepOrFailed() {
        assertThat(LifecycleState.STARTING_PREP.reachableStates())
                .containsExactlyInAnyOrder(LifecycleState.STARTING, LifecycleState.STOPPING_PREP,
                        LifecycleState.FAILED);
    }

    @Test
    void startingAllowsStartedStoppingPrepOrFailed() {
        assertThat(LifecycleState.STARTING.reachableStates())
                .containsExactlyInAnyOrder(LifecycleState.STARTED, LifecycleState.STOPPING_PREP,
                        LifecycleState.FAILED);
    }

    @Test
    void startedAllowsStoppingPrepOrFailed() {
        assertThat(LifecycleState.STARTED.reachableStates())
                .containsExactlyInAnyOrder(LifecycleState.STOPPING_PREP, LifecycleState.FAILED);
    }

    @Test
    void stoppingPrepAllowsStoppingOrFailed() {
        assertThat(LifecycleState.STOPPING_PREP.reachableStates())
                .containsExactlyInAnyOrder(LifecycleState.STOPPING, LifecycleState.FAILED);
    }

    @Test
    void stoppingAllowsStoppedOrFailed() {
        assertThat(LifecycleState.STOPPING.reachableStates())
                .containsExactlyInAnyOrder(LifecycleState.STOPPED, LifecycleState.FAILED);
    }

    @Test
    void stoppedAllowsRestartOrDestroy() {
        assertThat(LifecycleState.STOPPED.reachableStates())
                .containsExactlyInAnyOrder(LifecycleState.STARTING_PREP, LifecycleState.DESTROYING);
    }

    @Test
    void destroyingAllowsDestroyedOrFailed() {
        assertThat(LifecycleState.DESTROYING.reachableStates())
                .containsExactlyInAnyOrder(LifecycleState.DESTROYED, LifecycleState.FAILED);
    }

    @Test
    void destroyedIsTerminal() {
        assertThat(LifecycleState.DESTROYED.reachableStates()).isEmpty();
        assertThat(LifecycleState.DESTROYED.canTransitionTo(LifecycleState.STARTING_PREP)).isFalse();
    }

    @Test
    void failedOnlyAllowsDestroying() {
        assertThat(LifecycleState.FAILED.reachableStates())
                .containsExactly(LifecycleState.DESTROYING);
        assertThat(LifecycleState.FAILED.canTransitionTo(LifecycleState.STARTING_PREP)).isFalse();
        assertThat(LifecycleState.FAILED.canTransitionTo(LifecycleState.INITIALIZED)).isFalse();
    }

    @Test
    void everyStateCanReachFailedThroughSomePath() {
        // 失败路径可用性抽查：所有活跃状态（除终态外）均可达 FAILED 或本身就是 FAILED
        for (LifecycleState state : LifecycleState.values()) {
            if (state == LifecycleState.FAILED || state == LifecycleState.DESTROYED
                    || state == LifecycleState.NEW || state == LifecycleState.STOPPED) {
                continue;
            }
            boolean canFail = state.canTransitionTo(LifecycleState.FAILED);
            assertThat(canFail)
                    .as("state %s must be able to fail (directly)", state)
                    .isTrue();
        }
    }
}
