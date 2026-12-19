package org.unreal.modelrouter.monitor.tracing.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.monitor.tracing.exporter.TraceExporter;
import org.unreal.modelrouter.monitor.tracing.memory.TracingMemoryManager;
import org.unreal.modelrouter.monitor.tracing.metrics.TraceMetricsRecorder;
import org.unreal.modelrouter.monitor.tracing.statistics.TraceStatisticsCalculator;

/**
 * 链搜索与最近列表/异常聚合同一口径：排除 /api/tracing/ 自观测链路（#1978）。
 */
class TraceQueryServiceSearchSelfObservationTest {

    private TraceQueryService service;

    @BeforeEach
    void setUp() {
        service = new TraceQueryService(
            mock(TracingMemoryManager.class),
            mock(TraceStatisticsCalculator.class),
            mock(TraceExporter.class),
            mock(TraceArchiveService.class),
            mock(TraceMetricsRecorder.class));
    }

    @Test
    @DisplayName("分页搜索的结果与 total/totalPages 均不包含自观测链路")
    void paginatedSearchExcludesSelfObservationFromRowsAndCounts() {
        recordBusinessTrace("biz-1");
        recordSelfTrace("self-1", "GET /api/tracing/query/services");
        recordBusinessTrace("biz-2");
        recordSelfTrace("self-2", "POST /api/tracing/query/search");

        TraceQueryService.TraceSearchCriteria criteria = new TraceQueryService.TraceSearchCriteria();
        criteria.setPage(1);
        criteria.setSize(1);
        Map<String, Object> firstPage = service.searchTracesWithPagination(criteria).block(Duration.ofSeconds(5));

        assertThat(firstPage).isNotNull();
        assertThat(firstPage.get("total")).isEqualTo(2);
        assertThat(firstPage.get("totalPages")).isEqualTo(2);
        List<TraceQueryService.TraceSummary> firstRows = pageRows(firstPage);
        assertThat(firstRows).hasSize(1);
        assertThat(firstRows.get(0).getTraceId()).startsWith("biz-");

        criteria.setPage(2);
        Map<String, Object> secondPage = service.searchTracesWithPagination(criteria).block(Duration.ofSeconds(5));
        assertThat(secondPage).isNotNull();
        List<TraceQueryService.TraceSummary> secondRows = pageRows(secondPage);
        assertThat(secondRows).hasSize(1);
        assertThat(secondRows.get(0).getTraceId()).startsWith("biz-")
            .isNotEqualTo(firstRows.get(0).getTraceId());
    }

    @Test
    @DisplayName("按自观测 operationName 显式搜索也返回空且不计入 total")
    void paginatedSearchDoesNotExposeSelfObservationEvenWhenCriteriaMatchIt() {
        recordBusinessTrace("biz-1");
        recordSelfTrace("self-1", "GET /api/tracing/query/services");

        TraceQueryService.TraceSearchCriteria criteria = new TraceQueryService.TraceSearchCriteria();
        criteria.setOperationName("GET /api/tracing/query/services");
        Map<String, Object> result = service.searchTracesWithPagination(criteria).block(Duration.ofSeconds(5));

        assertThat(result).isNotNull();
        assertThat(result.get("total")).isEqualTo(0);
        assertThat(result.get("totalPages")).isEqualTo(0);
        assertThat(pageRows(result)).isEmpty();
    }

    @Test
    @DisplayName("Flux 搜索同样不包含自观测链路且保留业务链路")
    void fluxSearchExcludesSelfObservationAndKeepsBusinessTraces() {
        recordBusinessTrace("biz-1");
        recordSelfTrace("self-1", "GET /api/tracing/query/services");
        recordBusinessTrace("biz-2");

        List<TraceQueryService.TraceSummary> traces = service.searchTraces(new TraceQueryService.TraceSearchCriteria())
            .collectList().block(Duration.ofSeconds(5));

        assertThat(traces).isNotNull();
        assertThat(traces).extracting(TraceQueryService.TraceSummary::getTraceId)
            .containsExactlyInAnyOrder("biz-1", "biz-2");
    }

    @Test
    @DisplayName("最近列表与异常聚合仍排除自观测链路")
    void recentAndErrorAnalysisKeepExcludingSelfObservation() {
        recordBusinessTrace("biz-1");
        recordBusinessTrace("biz-2");
        recordSelfTrace("self-1", "GET /api/tracing/query/services");

        List<TraceQueryService.TraceSummary> recent = service.getRecentTraces(10)
            .collectList().block(Duration.ofSeconds(5));
        assertThat(recent).isNotNull();
        assertThat(recent).extracting(TraceQueryService.TraceSummary::getTraceId)
            .containsExactlyInAnyOrder("biz-1", "biz-2");

        Map<String, Object> analysis = service.errorAnalysis(0L, Long.MAX_VALUE, 60_000L, null, null, null);
        assertThat(analysis.get("totalTraces")).isEqualTo(2);
    }

    private void recordBusinessTrace(String traceId) {
        recordTrace(traceId, "GET /v1/chat");
    }

    private void recordSelfTrace(String traceId, String operationName) {
        recordTrace(traceId, operationName);
    }

    private void recordTrace(String traceId, String operationName) {
        Instant start = Instant.now();
        TraceQueryService.SpanRecord span = new TraceQueryService.SpanRecord(
            "span-" + traceId, traceId, operationName, start, start.plusMillis(10), 10.0, false, "200",
            new HashMap<>());
        service.recordTraceSync(traceId, "gateway", List.of(span), 10.0);
    }

    @SuppressWarnings("unchecked")
    private static List<TraceQueryService.TraceSummary> pageRows(Map<String, Object> result) {
        return (List<TraceQueryService.TraceSummary>) result.get("traces");
    }
}
