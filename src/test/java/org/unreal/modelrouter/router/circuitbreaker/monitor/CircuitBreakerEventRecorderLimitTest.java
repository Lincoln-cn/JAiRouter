package org.unreal.modelrouter.router.circuitbreaker.monitor;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * issue #1926：负数 limit 不得让历史查询/导出抛越界异常。
 */
class CircuitBreakerEventRecorderLimitTest {

    private CircuitBreakerEventRecorder newRecorder() {
        CircuitBreakerMonitorConfig config = new CircuitBreakerMonitorConfig();
        config.setSampleRate(1.0);
        return new CircuitBreakerEventRecorder(config);
    }

    private CircuitBreakerEvent sampleEvent(String instanceId) {
        return CircuitBreakerEvent.stateChange(
                instanceId, "实例", "chat", "CLOSED", "OPEN", 5, 0, "unit-test");
    }

    @Test
    void negativeAndZeroLimitReturnEmpty() {
        CircuitBreakerEventRecorder recorder = newRecorder();
        assertThat(recorder.record(sampleEvent("inst-1"))).isTrue();
        assertThat(recorder.record(sampleEvent("inst-1"))).isTrue();

        assertThat(recorder.getHistory("inst-1", -1)).isEmpty();
        assertThat(recorder.getHistory("inst-1", 0)).isEmpty();
        assertThat(recorder.getAllHistory(-1).get("inst-1")).isEmpty();
    }

    @Test
    void positiveLimitStillApplies() {
        CircuitBreakerEventRecorder recorder = newRecorder();
        CircuitBreakerEvent first = sampleEvent("inst-1");
        CircuitBreakerEvent second = CircuitBreakerEvent.stateChange(
                "inst-1", "实例", "chat", "OPEN", "HALF_OPEN", 1, 2, "second");
        assertThat(recorder.record(first)).isTrue();
        assertThat(recorder.record(second)).isTrue();

        assertThat(recorder.getHistory("inst-1", 1)).hasSize(1);
        assertThat(recorder.getHistory("inst-1", 5)).containsExactly(second, first);
    }

    @Test
    void exportWithNegativeLimitReturnsValidEmptyExport() {
        CircuitBreakerEventRecorder recorder = newRecorder();
        assertThat(recorder.record(sampleEvent("inst-1"))).isTrue();

        String json = recorder.exportAsJson(-1);
        assertThat(json).contains("\"history\"").doesNotContain("export-failed");

        String csv = recorder.exportAsCsv(-1);
        assertThat(csv).startsWith("timestamp,");
        assertThat(csv.trim().split("\n")).hasSize(1);
    }
}
