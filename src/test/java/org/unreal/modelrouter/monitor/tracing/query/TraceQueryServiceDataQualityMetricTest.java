package org.unreal.modelrouter.monitor.tracing.query;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;
import org.unreal.modelrouter.monitor.tracing.exporter.TraceExporter;
import org.unreal.modelrouter.monitor.tracing.memory.TracingMemoryManager;
import org.unreal.modelrouter.monitor.tracing.metrics.TraceMetricsRecorder;
import org.unreal.modelrouter.monitor.tracing.statistics.TraceStatisticsCalculator;

@DisplayName("#2139 追踪数据质量指标接线")
class TraceQueryServiceDataQualityMetricTest {

    @Test
    void recordsSpanAttributeAndErrorCountsWhenTraceIsStored() {
        TraceQueryService service = new TraceQueryService(
            mock(TracingMemoryManager.class), mock(TraceStatisticsCalculator.class), new TraceExporter(),
            mock(TraceArchiveService.class), mock(TraceMetricsRecorder.class));
        MetricsCollector metricsCollector = mock(MetricsCollector.class);
        ReflectionTestUtils.setField(service, "metricsCollector", metricsCollector);
        Instant now = Instant.now();
        TraceQueryService.SpanRecord okSpan = new TraceQueryService.SpanRecord(
            "span-1", "trace-1", "op-ok", now.minusMillis(20), now, 20.0, false, null,
            Map.of("k1", "v1", "k2", 2));
        TraceQueryService.SpanRecord errorSpan = new TraceQueryService.SpanRecord(
            "span-2", "trace-1", "op-err", now.minusMillis(10), now, 10.0, true, "500", Map.of("k", "v"));

        service.recordTrace("trace-1", "gateway", List.of(okSpan, errorSpan), 25.0).block();

        verify(metricsCollector).recordTraceDataQuality("trace-1", 2, 3, 1);
    }
}
