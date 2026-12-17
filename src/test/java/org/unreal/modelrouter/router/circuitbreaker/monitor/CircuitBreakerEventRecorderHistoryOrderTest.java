package org.unreal.modelrouter.router.circuitbreaker.monitor;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * issue #1958：环形缓冲写满覆盖或缩容复制后，历史仍须按最新在前返回。
 */
class CircuitBreakerEventRecorderHistoryOrderTest {

    private CircuitBreakerEvent event(int seq) {
        return new CircuitBreakerEvent(
                Instant.ofEpochMilli(seq), "inst-1", "实例", "chat",
                CircuitBreakerEvent.EventType.STATE_CHANGE,
                "CLOSED", "OPEN", seq, 0, "event-" + seq);
    }

    private CircuitBreakerEventRecorder recorder(int historySize) {
        CircuitBreakerMonitorConfig config = new CircuitBreakerMonitorConfig();
        config.setSampleRate(1.0);
        config.setHistorySize(historySize);
        return new CircuitBreakerEventRecorder(config);
    }

    private List<Integer> sequences(List<CircuitBreakerEvent> events) {
        return events.stream().map(CircuitBreakerEvent::failureCount).toList();
    }

    @Test
    void fullBufferWrappedHistoryIsNewestFirst() {
        CircuitBreakerEventRecorder recorder = recorder(50);
        for (int i = 0; i < 55; i++) {
            assertThat(recorder.record(event(i))).isTrue();
        }

        List<Integer> expected = IntStream.rangeClosed(5, 54).boxed().sorted((a, b) -> b - a).toList();
        assertThat(sequences(recorder.getHistory("inst-1", 50))).containsExactlyElementsOf(expected);
        assertThat(sequences(recorder.getAllHistory(50).get("inst-1"))).containsExactlyElementsOf(expected);
        assertThat(sequences(recorder.getHistory("inst-1", 3))).containsExactly(54, 53, 52);
    }

    @Test
    void smallLimitReturnsNewestEventsBeforeBufferIsFull() {
        CircuitBreakerEventRecorder recorder = recorder(500);
        for (int i = 0; i < 3; i++) {
            assertThat(recorder.record(event(i))).isTrue();
        }

        assertThat(sequences(recorder.getHistory("inst-1", 1))).containsExactly(2);
        assertThat(sequences(recorder.getHistory("inst-1", 2))).containsExactly(2, 1);
    }

    @Test
    void shrinkingHistorySizeKeepsLatestEventsNewestFirst() {
        CircuitBreakerEventRecorder recorder = recorder(500);
        for (int i = 0; i < 130; i++) {
            assertThat(recorder.record(event(i))).isTrue();
        }

        recorder.updateHistorySize(60);

        List<Integer> expected = IntStream.rangeClosed(70, 129).boxed().sorted((a, b) -> b - a).toList();
        assertThat(sequences(recorder.getHistory("inst-1", 60))).containsExactlyElementsOf(expected);
    }
}
