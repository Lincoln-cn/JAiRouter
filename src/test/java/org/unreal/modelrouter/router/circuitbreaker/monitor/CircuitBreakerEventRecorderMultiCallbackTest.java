package org.unreal.modelrouter.router.circuitbreaker.monitor;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * issue #1382：熔断事件回调必须支持多订阅者并存。
 * <p>
 * 原实现是单槽 {@code setEventCallback}，多个订阅者互相覆盖（后注册者踢掉先注册者），
 * 派发也没有异常隔离。A/B：把 addCallback 改回覆盖语义 / removeCallback 改 no-op /
 * 去掉派发处的 try-catch，对应断言分别转红。
 */
class CircuitBreakerEventRecorderMultiCallbackTest {

    private CircuitBreakerEventRecorder newRecorder() {
        return new CircuitBreakerEventRecorder(new CircuitBreakerMonitorConfig());
    }

    private CircuitBreakerEvent sampleEvent() {
        return CircuitBreakerEvent.stateChange(
                "inst-1", "实例一", "chat", "CLOSED", "OPEN", 5, 0, "unit-test");
    }

    @Test
    void twoCallbacks_bothReceiveEvent() {
        final CircuitBreakerEventRecorder recorder = newRecorder();
        final List<CircuitBreakerEvent> first = new ArrayList<>();
        final List<CircuitBreakerEvent> second = new ArrayList<>();
        recorder.addCallback(first::add);
        recorder.addCallback(second::add);

        assertThat(recorder.record(sampleEvent())).isTrue();

        assertThat(first).hasSize(1);
        assertThat(second).hasSize(1);
    }

    @Test
    void throwingCallback_doesNotBlockOthers() {
        final CircuitBreakerEventRecorder recorder = newRecorder();
        final List<CircuitBreakerEvent> first = new ArrayList<>();
        final List<CircuitBreakerEvent> second = new ArrayList<>();
        recorder.addCallback(event -> {
            throw new IllegalStateException("boom");
        });
        recorder.addCallback(first::add);
        recorder.addCallback(second::add);

        assertThat(recorder.record(sampleEvent())).isTrue();

        assertThat(first).hasSize(1);
        assertThat(second).hasSize(1);
    }

    @Test
    void removedCallback_noLongerReceives() {
        final CircuitBreakerEventRecorder recorder = newRecorder();
        final List<CircuitBreakerEvent> removed = new ArrayList<>();
        final List<CircuitBreakerEvent> kept = new ArrayList<>();
        final Consumer<CircuitBreakerEvent> removedCallback = removed::add;
        recorder.addCallback(removedCallback);
        recorder.addCallback(kept::add);
        recorder.removeCallback(removedCallback);

        assertThat(recorder.record(sampleEvent())).isTrue();

        assertThat(removed).isEmpty();
        assertThat(kept).hasSize(1);
    }

    @Test
    void setEventCallback_compatiblePathStillRegisters() {
        final CircuitBreakerEventRecorder recorder = newRecorder();
        final List<CircuitBreakerEvent> received = new ArrayList<>();
        recorder.setEventCallback(received::add);

        assertThat(recorder.record(sampleEvent())).isTrue();

        assertThat(received).hasSize(1);
    }
}
