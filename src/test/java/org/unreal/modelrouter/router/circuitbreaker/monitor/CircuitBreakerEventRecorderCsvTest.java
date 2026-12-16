package org.unreal.modelrouter.router.circuitbreaker.monitor;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * issue #1929：CSV 导出需处理引号/逗号/换行与表格公式前缀。
 */
class CircuitBreakerEventRecorderCsvTest {

    @Test
    void exportEscapesSpecialCharactersAndFormulaPrefix() {
        CircuitBreakerMonitorConfig config = new CircuitBreakerMonitorConfig();
        config.setSampleRate(1.0);
        CircuitBreakerEventRecorder recorder = new CircuitBreakerEventRecorder(config);
        recorder.record(CircuitBreakerEvent.stateChange(
            "=inst", "=name,\"inc", "chat", "CLOSED", "OPEN", 5, 0, "reason\"quoted"));

        String csv = recorder.exportAsCsv(10);

        assertThat(csv).contains("'=inst");
        assertThat(csv).contains("\"'=name,\"\"inc\"");
        assertThat(csv).contains("\"reason\"\"quoted\"");
    }
}
