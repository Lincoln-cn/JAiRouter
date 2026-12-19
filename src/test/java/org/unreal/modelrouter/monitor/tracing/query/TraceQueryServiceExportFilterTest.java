package org.unreal.modelrouter.monitor.tracing.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.monitor.tracing.exporter.TraceExporter;
import org.unreal.modelrouter.monitor.tracing.memory.TracingMemoryManager;
import org.unreal.modelrouter.monitor.tracing.metrics.TraceMetricsRecorder;
import org.unreal.modelrouter.monitor.tracing.query.TraceQueryService.TraceExportRequest;
import org.unreal.modelrouter.monitor.tracing.statistics.TraceStatisticsCalculator;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #1984：列表导出必须沿用搜索页当前筛选条件，并与列表共用可见链路（普通区 + 异常保留区、排除自观测）。
 */
class TraceQueryServiceExportFilterTest {

    private final TraceExporter traceExporter = new TraceExporter();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private TraceQueryService service;

    @BeforeEach
    void setUp() {
        final TracingMemoryManager memoryManager = mock(TracingMemoryManager.class);
        when(memoryManager.getCachedTraceData(anyString())).thenReturn(Mono.empty());
        final TraceStatisticsCalculator calculator = mock(TraceStatisticsCalculator.class);
        when(calculator.calculateChainStats(anyList()))
            .thenReturn(mock(TraceQueryService.TraceChainStats.class));
        service = new TraceQueryService(memoryManager, calculator, traceExporter,
            mock(TraceArchiveService.class), mock(TraceMetricsRecorder.class));
    }

    @Test
    @DisplayName("服务、异常、traceId、操作、耗时筛选与列表口径一致，按发生时间倒序")
    void exportAppliesSearchFilters() throws Exception {
        record("trace-a", "gateway", "op-a", false, 10.0);
        Thread.sleep(2);
        record("trace-b", "gateway", "op-b", true, 50.0);
        Thread.sleep(2);
        record("trace-c", "service-x", "op-c", false, 100.0);

        assertThat(exportIds(new TraceExportRequest(null, null, "json", 100,
            "gateway", null, null, null, null, null)))
            .containsExactly("trace-b", "trace-a");
        assertThat(exportIds(new TraceExportRequest(null, null, "json", 100,
            null, null, null, null, null, true)))
            .containsExactly("trace-b");
        assertThat(exportIds(new TraceExportRequest(null, null, "json", 100,
            null, null, "trace-c", null, null, null)))
            .containsExactly("trace-c");
        assertThat(exportIds(new TraceExportRequest(null, null, "json", 100,
            null, "op-c", null, null, null, null)))
            .containsExactly("trace-c");
        assertThat(exportIds(new TraceExportRequest(null, null, "json", 100,
            null, null, null, 60.0, null, null)))
            .containsExactly("trace-c");
        assertThat(exportIds(new TraceExportRequest(null, null, "json", 100,
            null, null, null, null, 20.0, null)))
            .containsExactly("trace-a");
    }

    @Test
    @DisplayName("异常保留区独有链路仍包含在导出中")
    void exportIncludesErrorRetainedTraces() throws Exception {
        record("trace-error-only", "gateway", "op-error", true, 10.0);

        // 清理只移除普通区，异常保留区继续供详情查询；列表可见的链路导出也必须可见。
        service.cleanupExpiredTraces(0).block();
        assertThat(service.getTraceChain("trace-error-only").block()).isNotNull();

        assertThat(exportIds(new TraceExportRequest(null, null, "json", 100)))
            .containsExactly("trace-error-only");
    }

    @Test
    @DisplayName("导出不包含追踪查询接口自身的自观测链路")
    void exportExcludesSelfObservationTraces() throws Exception {
        record("trace-business", "gateway", "POST /v1/chat/completions", false, 10.0);
        record("trace-self", "gateway", "/api/tracing/query/search", false, 10.0);

        assertThat(exportIds(new TraceExportRequest(null, null, "json", 100)))
            .containsExactly("trace-business");
    }

    @Test
    @DisplayName("导出时间边界与列表搜索一致，包含上下界")
    void exportTimeBoundaryIsInclusive() {
        final Instant boundary = Instant.parse("2026-12-19T00:00:00Z");
        final TraceQueryService.SpanRecord span = new TraceQueryService.SpanRecord(
            "span-boundary", "trace-boundary", "op-boundary", boundary, boundary.plusMillis(1),
            1.0, false, "200", Map.of());
        final TraceQueryService.TraceRecord trace = new TraceQueryService.TraceRecord(
            "trace-boundary", "gateway", List.of(span), 1.0, boundary);

        final TraceQueryService.TraceExportResult result = traceExporter.exportTraces(
            List.of(trace), new TraceExportRequest(boundary, boundary, "json", 100));

        assertThat(result.getRecordCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("HTTP 请求 JSON 能绑定筛选字段")
    void exportRequestJsonBindsFilters() throws Exception {
        final String json = """
            {
              "startTime": null,
              "endTime": null,
              "format": "json",
              "maxRecords": 100,
              "serviceName": "gateway",
              "operationName": "GET /v1/models",
              "traceId": "trace-1",
              "minDuration": 1.5,
              "maxDuration": 99.5,
              "hasError": true
            }
            """;

        final TraceQueryService.TraceExportRequest request =
            objectMapper.readValue(json, TraceQueryService.TraceExportRequest.class);

        assertThat(request.getServiceName()).isEqualTo("gateway");
        assertThat(request.getOperationName()).isEqualTo("GET /v1/models");
        assertThat(request.getTraceId()).isEqualTo("trace-1");
        assertThat(request.getMinDuration()).isEqualTo(1.5);
        assertThat(request.getMaxDuration()).isEqualTo(99.5);
        assertThat(request.getHasError()).isTrue();
    }

    private void record(final String traceId, final String serviceName, final String operation,
                        final boolean error, final double duration) {
        final Instant start = Instant.now();
        final TraceQueryService.SpanRecord span = new TraceQueryService.SpanRecord(
            "span-" + traceId, traceId, operation, start, start.plusMillis(1),
            duration, error, error ? "500" : "200", Map.of());
        service.recordTraceSync(traceId, serviceName, List.of(span), duration);
    }

    private List<String> exportIds(final TraceQueryService.TraceExportRequest request) throws Exception {
        final TraceQueryService.TraceExportResult result = service.exportTraces(request).block();
        assertThat(result).isNotNull();
        final JsonNode traces = objectMapper.readTree(result.getData()).path("traces");
        final List<String> ids = new ArrayList<>();
        traces.forEach(node -> ids.add(node.path("traceId").asText()));
        assertThat(result.getRecordCount()).isEqualTo(ids.size());
        return ids;
    }
}
