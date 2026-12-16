package org.unreal.modelrouter.router.loadbalancer.monitor;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * issue #1929：CSV 导出需处理引号/逗号/换行与表格公式前缀。
 */
class RoutingEventRecorderCsvTest {

    @Test
    void exportEscapesSpecialCharactersAndFormulaPrefix() {
        RoutingMonitorConfig config = new RoutingMonitorConfig();
        config.setSampleRate(1.0);
        RoutingEventRecorder recorder = new RoutingEventRecorder(config);
        recorder.record(RoutingEvent.of(
            "chat", "=round-robin", "inst,x", "http://a?x=1,y=2", "client\"a", 2, 3));

        String csv = recorder.exportAsCsv("chat", 10);

        assertThat(csv).contains("'=round-robin");
        assertThat(csv).contains("\"inst,x\"");
        assertThat(csv).contains("\"http://a?x=1,y=2\"");
        assertThat(csv).contains("\"client\"\"a\"");
    }
}
