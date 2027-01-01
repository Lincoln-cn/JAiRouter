package org.unreal.modelrouter.monitor.tracing.async;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.opentelemetry.api.trace.SpanContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;
import org.unreal.modelrouter.monitor.tracing.config.TracingConfiguration;

@DisplayName("#2139 async-processing 开关与处理指标接线")
class AsyncTracingProcessorSyncModeTest {

    @Test
    void processesSynchronouslyAndRecordsMetricWhenAsyncDisabled() {
        TracingConfiguration config = new TracingConfiguration();
        config.getPerformance().setAsyncProcessing(false);
        AsyncTracingProcessor processor = new AsyncTracingProcessor(config);
        MetricsCollector metricsCollector = mock(MetricsCollector.class);
        ReflectionTestUtils.setField(processor, "metricsCollector", metricsCollector);
        processor.start();
        try {
            Boolean accepted = processor.submitTraceData("trace-sync", "span-sync", "op",
                1000L, 5L, true, mock(SpanContext.class)).block();

            assertTrue(Boolean.TRUE.equals(accepted));
            AsyncTracingProcessor.ProcessingStats stats = processor.getProcessingStats();
            assertEquals(1, stats.getProcessedCount());
            assertEquals(0, stats.getDroppedCount());
            verify(metricsCollector).recordTraceProcessing(eq("async-batch"), anyLong(), eq(true));
        } finally {
            processor.stop();
        }
    }
}
