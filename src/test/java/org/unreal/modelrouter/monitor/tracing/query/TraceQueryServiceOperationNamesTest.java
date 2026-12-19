package org.unreal.modelrouter.monitor.tracing.query;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.monitor.tracing.exporter.TraceExporter;
import org.unreal.modelrouter.monitor.tracing.memory.TracingMemoryManager;
import org.unreal.modelrouter.monitor.tracing.metrics.TraceMetricsRecorder;
import org.unreal.modelrouter.monitor.tracing.statistics.TraceStatisticsCalculator;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * #1986：操作列表必须来自真实可见追踪的入口 span operationName，而不是固定占位常量。
 */
class TraceQueryServiceOperationNamesTest {

    private TraceQueryService service;

    @BeforeEach
    void setUp() {
        final TracingMemoryManager memoryManager = mock(TracingMemoryManager.class);
        when(memoryManager.getCachedTraceData(anyString())).thenReturn(Mono.empty());
        final TraceStatisticsCalculator calculator = mock(TraceStatisticsCalculator.class);
        when(calculator.calculateChainStats(anyList()))
            .thenReturn(mock(TraceQueryService.TraceChainStats.class));
        service = new TraceQueryService(memoryManager, calculator, new TraceExporter(),
            mock(TraceArchiveService.class), mock(TraceMetricsRecorder.class));
    }

    @Test
    @DisplayName("记录自定义操作名后返回真实名称，不返回占位常量")
    void returnsRealOperations() {
        record("trace-orders-1", "orders", "orders.submit", "span-1", null, null);
        record("trace-orders-2", "orders", "orders.cancel", "span-2", null, null);
        record("trace-chat", "chat", "chat.completion", "span-3", null, null);

        assertThat(service.getOperationNames("orders").block())
            .containsExactly("orders.cancel", "orders.submit");
        assertThat(service.getOperationNames(null).block())
            .containsExactly("chat.completion", "orders.cancel", "orders.submit");
        // 绝不出现旧实现的占位项
        assertThat(service.getOperationNames("orders").block())
            .doesNotContain("orders.process", "orders.validate", "orders.transform");
        assertThat(service.getOperationNames(null).block())
            .doesNotContain("chat.process", "embedding.process", "rerank.process", "tts.process", "stt.process");
    }

    @Test
    @DisplayName("没有任何追踪时返回空列表")
    void emptyWhenNoTraces() {
        assertThat(service.getOperationNames(null).block()).isEmpty();
        assertThat(service.getOperationNames("orders").block()).isEmpty();
    }

    @Test
    @DisplayName("去重、排除自观测链路，并只取入口 span 的操作名")
    void deduplicatesExcludesSelfObservationAndUsesEntrySpan() {
        record("trace-a", "gateway", "POST /v1/chat/completions", "span-a", null, null);
        record("trace-a2", "gateway", "POST /v1/chat/completions", "span-a2", null, null);
        // 追踪查询接口自身产生的链路（任一 span 命中 /api/tracing/）不属于业务操作
        record("trace-self", "gateway", "/api/tracing/query/search", "span-self", null, null);
        // 带子 span 的链路：只取入口 span 的操作名
        record("trace-with-child", "gateway", "POST /v1/embeddings", "span-entry", null, "Adapter.Embed.chat");

        assertThat(service.getOperationNames("gateway").block())
            .containsExactly("POST /v1/chat/completions", "POST /v1/embeddings");
        assertThat(service.getOperationNames("gateway").block())
            .doesNotContain("/api/tracing/query/search", "Adapter.Embed.chat");
    }

    private void record(final String traceId, final String serviceName, final String operationName,
                        final String spanId, final String parentSpanId, final String childOperation) {
        final Instant start = Instant.now();
        final TraceQueryService.SpanRecord entry = new TraceQueryService.SpanRecord(
            spanId, traceId, operationName, start, start.plusMillis(5), 5.0, false, "200", Map.of());
        final List<TraceQueryService.SpanRecord> spans = childOperation == null
            ? List.of(entry)
            : List.of(entry, new TraceQueryService.SpanRecord(
                "span-child", traceId, childOperation, start, start.plusMillis(2), 2.0, false, "200",
                Map.of(), spanId));
        service.recordTraceSync(traceId, serviceName, spans, 5.0);
    }
}
