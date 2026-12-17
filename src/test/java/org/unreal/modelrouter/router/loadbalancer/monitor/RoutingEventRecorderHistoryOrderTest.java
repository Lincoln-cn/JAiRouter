package org.unreal.modelrouter.router.loadbalancer.monitor;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * issue #1958：环形缓冲写满覆盖或缩容复制后，历史仍须按最新在前返回。
 */
class RoutingEventRecorderHistoryOrderTest {

    private RoutingEvent event(int seq) {
        return new RoutingEvent(
                Instant.ofEpochMilli(seq), "chat", null, "round-robin",
                "inst-" + seq, "http://inst/" + seq, "client-" + seq, 2, seq);
    }

    private RoutingEventRecorder recorder(int historySize) {
        RoutingMonitorConfig config = new RoutingMonitorConfig();
        config.setSampleRate(1.0);
        config.setHistorySize(historySize);
        config.setWebsocketEnabled(false);
        return new RoutingEventRecorder(config);
    }

    private List<Long> sequences(List<RoutingEvent> events) {
        return events.stream().map(RoutingEvent::selectionTimeMs).toList();
    }

    @Test
    void fullBufferWrappedHistoryIsNewestFirst() {
        RoutingEventRecorder recorder = recorder(100);
        for (int i = 0; i < 105; i++) {
            assertThat(recorder.record(event(i))).isTrue();
        }

        List<Long> expected = LongStream.rangeClosed(5, 104).boxed().sorted((a, b) -> Long.compare(b, a)).toList();
        assertThat(sequences(recorder.getHistory("chat", 100))).containsExactlyElementsOf(expected);
        assertThat(sequences(recorder.getAllHistory(100).get("chat"))).containsExactlyElementsOf(expected);
        assertThat(sequences(recorder.getHistory("chat", 3))).containsExactly(104L, 103L, 102L);
    }

    @Test
    void smallLimitReturnsNewestEventsBeforeBufferIsFull() {
        RoutingEventRecorder recorder = recorder(1000);
        for (int i = 0; i < 3; i++) {
            assertThat(recorder.record(event(i))).isTrue();
        }

        assertThat(sequences(recorder.getHistory("chat", 1))).containsExactly(2L);
        assertThat(sequences(recorder.getHistory("chat", 2))).containsExactly(2L, 1L);
    }

    @Test
    void shrinkingHistorySizeKeepsLatestEventsNewestFirst() {
        RoutingEventRecorder recorder = recorder(1000);
        for (int i = 0; i < 150; i++) {
            assertThat(recorder.record(event(i))).isTrue();
        }

        recorder.updateHistorySize(120);

        List<Long> expected = LongStream.rangeClosed(30, 149).boxed().sorted((a, b) -> Long.compare(b, a)).toList();
        assertThat(sequences(recorder.getHistory("chat", 120))).containsExactlyElementsOf(expected);
    }
}
