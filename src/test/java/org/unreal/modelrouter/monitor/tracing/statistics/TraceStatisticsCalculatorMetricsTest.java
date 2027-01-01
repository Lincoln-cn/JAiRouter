package org.unreal.modelrouter.monitor.tracing.statistics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;
import org.unreal.modelrouter.monitor.tracing.query.TraceQueryService.SpanRecord;
import org.unreal.modelrouter.monitor.tracing.query.TraceQueryService.TraceRecord;
import org.unreal.modelrouter.monitor.tracing.query.TraceQueryService.TraceStatistics;

@DisplayName("#2139 统计计算器分析指标接线")
class TraceStatisticsCalculatorMetricsTest {

    @Test
    void recordsAnalysisMetricWithZeroSpansForEmptyWindow() {
        TraceStatisticsCalculator calculator = new TraceStatisticsCalculator();
        MetricsCollector metricsCollector = mock(MetricsCollector.class);
        ReflectionTestUtils.setField(calculator, "metricsCollector", metricsCollector);

        TraceStatistics stats = calculator.getTraceStatistics(Map.of(), 0L, 1000L);

        assertEquals(0, stats.getTotalTraces());
        verify(metricsCollector).recordTraceAnalysis(eq("trace-statistics"), eq(0), anyLong(), eq(true));
    }

    @Test
    void recordsAnalyzedSpanCountAndSuccess() {
        TraceStatisticsCalculator calculator = new TraceStatisticsCalculator();
        MetricsCollector metricsCollector = mock(MetricsCollector.class);
        ReflectionTestUtils.setField(calculator, "metricsCollector", metricsCollector);
        long now = System.currentTimeMillis();
        Instant createdAt = Instant.ofEpochMilli(now);
        SpanRecord first = new SpanRecord("s1", "t1", "op-1", createdAt, createdAt, 10.0, false, null,
            new HashMap<>());
        SpanRecord second = new SpanRecord("s2", "t1", "op-2", createdAt, createdAt, 5.0, false, null,
            new HashMap<>());
        TraceRecord trace = new TraceRecord("t1", "gateway", List.of(first, second), 15.0, createdAt);

        TraceStatistics stats = calculator.getTraceStatistics(Map.of("t1", trace), now - 1000, now + 1000);

        assertEquals(2, stats.getTotalSpans());
        verify(metricsCollector).recordTraceAnalysis(eq("trace-statistics"), eq(2), anyLong(), eq(true));
    }
}
