package com.openweb.owc.core.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.openweb.owc.core.exception.OwcException;

/**
 * 生命周期模板行为测试（docs/design/lifecycle.md 第 2、3、8 节）。
 */
class LifecycleBaseTest {

    @Test
    void happyPathEventSequence() throws Exception {
        TestComponent component = new TestComponent();
        component.init();
        component.start();
        component.stop();
        component.destroy();

        assertThat(component.events).containsExactly(
                Lifecycle.BEFORE_INIT_EVENT,
                Lifecycle.AFTER_INIT_EVENT,
                Lifecycle.BEFORE_START_EVENT,
                Lifecycle.AFTER_START_EVENT,
                Lifecycle.BEFORE_STOP_EVENT,
                Lifecycle.AFTER_STOP_EVENT,
                Lifecycle.BEFORE_DESTROY_EVENT,
                Lifecycle.AFTER_DESTROY_EVENT);
        assertThat(component.hooks).containsExactly("init", "start", "stop", "destroy");
        assertThat(component.getState()).isEqualTo(LifecycleState.DESTROYED);
    }

    @Test
    void startInNewStateImplicitlyInitializes() throws Exception {
        TestComponent component = new TestComponent();
        component.start();
        assertThat(component.events).contains(Lifecycle.BEFORE_INIT_EVENT, Lifecycle.AFTER_INIT_EVENT);
        assertThat(component.getState()).isEqualTo(LifecycleState.STARTED);
    }

    @Test
    void duplicateStartIsRejected() throws Exception {
        TestComponent component = new TestComponent();
        component.start();
        assertThatThrownBy(component::start)
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("already STARTED");
        assertThat(component.getState()).isEqualTo(LifecycleState.STARTED);
    }

    @Test
    void stopBeforeStartIsRejected() {
        TestComponent component = new TestComponent();
        assertThatThrownBy(component::stop)
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("not started");
        assertThat(component.getState()).isEqualTo(LifecycleState.NEW);
    }

    @Test
    void destroyFromNewIsRejected() {
        TestComponent component = new TestComponent();
        assertThatThrownBy(component::destroy)
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("from state NEW");
    }

    @Test
    void stoppedComponentCanRestart() throws Exception {
        TestComponent component = new TestComponent();
        component.init();
        component.start();
        component.stop();
        assertThat(component.getState()).isEqualTo(LifecycleState.STOPPED);
        component.start();
        assertThat(component.getState()).isEqualTo(LifecycleState.STARTED);
        component.stop();
        component.destroy();
    }

    @Test
    void stopAndDestroyAreIdempotent() throws Exception {
        TestComponent component = new TestComponent();
        component.start();
        component.stop();
        component.stop(); // 幂等 no-op
        component.destroy();
        component.destroy(); // 幂等 no-op
        assertThat(component.getState()).isEqualTo(LifecycleState.DESTROYED);
        assertThat(component.hooks).containsExactly("init", "start", "stop", "destroy");
    }

    @Test
    void initFailureMovesToFailedAndPreservesCause() {
        TestComponent component = new TestComponent();
        component.failInit = true;
        assertThatThrownBy(component::init)
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("failed during INITIALIZING")
                .hasCauseInstanceOf(LifecycleException.class);
        assertThat(component.getState()).isEqualTo(LifecycleState.FAILED);
    }

    @Test
    void startFailureMovesToFailed() {
        TestComponent component = new TestComponent();
        component.failStart = true;
        assertThatThrownBy(component::start)
                .isInstanceOf(LifecycleException.class)
                .hasMessageContaining("failed during STARTING");
        assertThat(component.getState()).isEqualTo(LifecycleState.FAILED);
        // FAILED 后禁止 start，仅可 destroy 回收（回收为合法路径，不抛异常）
        assertThatThrownBy(component::start).isInstanceOf(LifecycleException.class);
        org.assertj.core.api.Assertions.assertThatCode(component::destroy).doesNotThrowAnyException();
        assertThat(component.getState()).isEqualTo(LifecycleState.DESTROYED);
    }

    @Test
    void failedComponentCannotRestartWithoutDestroy() {
        TestComponent component = new TestComponent();
        component.failStop = true;
        assertThatThrownBy(() -> {
            component.start();
            component.stop();
        }).isInstanceOf(LifecycleException.class);
        assertThat(component.getState()).isEqualTo(LifecycleState.FAILED);
        assertThatThrownBy(component::init).isInstanceOf(LifecycleException.class);
    }

    @Test
    void listenerExceptionDoesNotBreakStateMachine() throws Exception {
        TestComponent component = new TestComponent();
        component.addLifecycleListener(event -> {
            throw new IllegalStateException("listener boom");
        });
        component.start();
        component.stop();
        component.destroy();
        assertThat(component.getState()).isEqualTo(LifecycleState.DESTROYED);
    }

    @Test
    void concurrentStartStopNeverProducesIllegalState() throws Exception {
        TestComponent component = new TestComponent();
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<Throwable> unexpected = new AtomicReference<>();
        Thread[] workers = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            workers[i] = new Thread(() -> {
                ready.countDown();
                try {
                    go.await();
                    for (int j = 0; j < 20; j++) {
                        try {
                            component.start();
                        } catch (LifecycleException ignored) {
                            // 并发交错下的合法拒绝（已启动/状态不符）
                        }
                        try {
                            component.stop();
                        } catch (LifecycleException ignored) {
                            // 未启动时停止被拒，合法
                        }
                    }
                } catch (Throwable t) {
                    unexpected.set(t);
                }
            }, "start-stop-" + i);
            workers[i].start();
        }
        ready.await();
        go.countDown();
        for (Thread worker : workers) {
            worker.join(10_000);
        }
        assertThat(unexpected.get()).as("no unexpected throwable").isNull();
        assertThat(component.getState()).isIn(LifecycleState.STARTED, LifecycleState.STOPPED,
                LifecycleState.FAILED, LifecycleState.NEW);
    }

    /** 记录事件与钩子调用的测试组件。 */
    private static final class TestComponent extends LifecycleBase {

        final List<String> events = new CopyOnWriteArrayList<>();
        final List<String> hooks = new CopyOnWriteArrayList<>();
        boolean failInit;
        boolean failStart;
        boolean failStop;
        boolean failDestroy;

        TestComponent() {
            addLifecycleListener(event -> events.add(event.type()));
        }

        @Override
        protected void initInternal() throws OwcException {
            hooks.add("init");
            if (failInit) {
                throw new LifecycleException("boom-init");
            }
        }

        @Override
        protected void startInternal() throws OwcException {
            hooks.add("start");
            if (failStart) {
                throw new LifecycleException("boom-start");
            }
        }

        @Override
        protected void stopInternal() throws OwcException {
            hooks.add("stop");
            if (failStop) {
                throw new LifecycleException("boom-stop");
            }
        }

        @Override
        protected void destroyInternal() throws OwcException {
            hooks.add("destroy");
            if (failDestroy) {
                throw new LifecycleException("boom-destroy");
            }
        }
    }
}
