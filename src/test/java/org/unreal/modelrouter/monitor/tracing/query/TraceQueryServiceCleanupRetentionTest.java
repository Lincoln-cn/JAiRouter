package org.unreal.modelrouter.monitor.tracing.query;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.monitor.tracing.exporter.TraceExporter;
import org.unreal.modelrouter.monitor.tracing.memory.TracingMemoryManager;
import org.unreal.modelrouter.monitor.tracing.metrics.TraceMetricsRecorder;
import org.unreal.modelrouter.monitor.tracing.statistics.TraceStatisticsCalculator;
import reactor.core.publisher.Mono;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * #1987：清理保留时长的边界语义——负值不得清空追踪，零值按“全部早于现在”正常清理。
 */
class TraceQueryServiceCleanupRetentionTest {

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
    @DisplayName("负的 maxAgeMillis 被拒绝，已有追踪与最近列表保持不变")
    void negativeRetentionRejectedAndDataKept() {
        record("trace-keep");

        assertThatThrownBy(() -> service.cleanupExpiredTraces(-1).block())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("不能为负数");
        assertThatThrownBy(() -> service.cleanupExpiredTraces(Long.MIN_VALUE).block())
            .isInstanceOf(IllegalArgumentException.class);

        assertThat(service.getTraceChain("trace-keep").block()).isNotNull();
        assertThat(service.getRecentTraces(10).collectList().block()).hasSize(1);
    }

    @Test
    @DisplayName("正数保留时长不会清掉刚记录的追踪")
    void positiveRetentionKeepsRecentTrace() {
        record("trace-keep");

        final Long removed = service.cleanupExpiredTraces(60L * 60 * 1000).block();

        assertThat(removed).isZero();
        assertThat(service.getTraceChain("trace-keep").block()).isNotNull();
        assertThat(service.getRecentTraces(10).collectList().block()).hasSize(1);
    }

    @Test
    @DisplayName("零保留时长清理全部已有追踪（截止时间等于现在）")
    void zeroRetentionRemovesExisting() throws Exception {
        // 用早于“现在”的 trace 固定时间差，避免依赖系统时钟粒度下 record 与 cleanup 之间的先后
        final Instant start = Instant.now().minusSeconds(60);
        final TraceQueryService.SpanRecord span = new TraceQueryService.SpanRecord(
            "span-old", "trace-old", "orders.submit", start, start.plusMillis(2), 2.0, false, "200", Map.of());
        final TraceQueryService.TraceRecord trace =
            new TraceQueryService.TraceRecord("trace-old", "orders", List.of(span), 2.0, start);
        final Field field = TraceQueryService.class.getDeclaredField("traceStore");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        final Map<String, TraceQueryService.TraceRecord> store =
            (Map<String, TraceQueryService.TraceRecord>) field.get(service);
        store.put("trace-old", trace);

        final Long removed = service.cleanupExpiredTraces(0).block();

        assertThat(removed).isEqualTo(1L);
        assertThat(service.getRecentTraces(10).collectList().block()).isEmpty();
    }

    @Test
    @DisplayName("上限保留时长（约 68 年）可用且不会清掉刚记录的追踪")
    void maxRetentionAccepted() {
        record("trace-keep");

        final Long removed = service.cleanupExpiredTraces((long) (Integer.MAX_VALUE / 3600) * 60 * 60 * 1000).block();

        assertThat(removed).isZero();
        assertThat(service.getTraceChain("trace-keep").block()).isNotNull();
    }

    private void record(final String traceId) {
        final Instant start = Instant.now();
        final TraceQueryService.SpanRecord span = new TraceQueryService.SpanRecord(
            "span-" + traceId, traceId, "orders.submit", start, start.plusMillis(2), 2.0, false, "200", Map.of());
        service.recordTraceSync(traceId, "orders", List.of(span), 2.0);
    }
}
