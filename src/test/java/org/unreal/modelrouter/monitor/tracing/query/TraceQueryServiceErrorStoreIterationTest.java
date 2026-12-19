package org.unreal.modelrouter.monitor.tracing.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.monitor.tracing.exporter.TraceExporter;
import org.unreal.modelrouter.monitor.tracing.memory.TracingMemoryManager;
import org.unreal.modelrouter.monitor.tracing.metrics.TraceMetricsRecorder;
import org.unreal.modelrouter.monitor.tracing.statistics.TraceStatisticsCalculator;
import reactor.core.publisher.Mono;

/**
 * 异常链路保留区的查询遍历与并发写入（#1980）：
 * errorTraceStore 是 synchronizedMap 包装的 LinkedHashMap，遍历其 values() 时必须持有 map 的监视器。
 */
class TraceQueryServiceErrorStoreIterationTest {

    private TraceQueryService service;

    @BeforeEach
    void setUp() {
        final TracingMemoryManager memoryManager = mock(TracingMemoryManager.class);
        when(memoryManager.getCachedTraceData(anyString())).thenReturn(Mono.empty());
        final TraceStatisticsCalculator calculator = mock(TraceStatisticsCalculator.class);
        when(calculator.calculateChainStats(anyList()))
            .thenReturn(mock(TraceQueryService.TraceChainStats.class));
        service = new TraceQueryService(memoryManager, calculator, mock(TraceExporter.class),
            mock(TraceArchiveService.class), mock(TraceMetricsRecorder.class));
    }

    @Test
    @DisplayName("查询异常链路保留区期间发生并发写入时仍返回完整分页结果")
    void searchSurvivesConcurrentWriteIntoErrorTraceStore() throws Exception {
        final Instant now = Instant.now();
        final String existingId = "trace-error-existing";
        final String concurrentId = "trace-error-concurrent";
        final AtomicBoolean writeInjected = new AtomicBoolean(false);
        final TraceQueryService.TraceRecord existing =
            new TraceQueryService.TraceRecord(existingId, "gateway",
                new ArrayList<>(List.of(span(existingId, "span-existing", true, now))), 10.0, now) {
                @Override
                public String getTraceId() {
                    if (writeInjected.compareAndSet(false, true)) {
                        service.recordTraceSync(concurrentId, "gateway",
                            new ArrayList<>(List.of(span(concurrentId, "span-concurrent", true, now))), 5.0);
                    }
                    return super.getTraceId();
                }
            };

        // recordTraceSync 会把传入 span 重新包装成普通 TraceRecord，这里直接把可控 TraceRecord 放进
        // 异常保留区，模拟“遍历 errorTraceStore 期间另一个错误 trace 被写入”的交错时序。
        final Field field = TraceQueryService.class.getDeclaredField("errorTraceStore");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        final Map<String, TraceQueryService.TraceRecord> errorTraceStore =
            (Map<String, TraceQueryService.TraceRecord>) field.get(service);
        errorTraceStore.put(existingId, existing);
        // 再放一条普通异常链路，使迭代器在被注入写入时仍有后继元素可推进；
        // JDK LinkedHashMap 的迭代器只有继续 next() 时才检查 modCount，因此单元素场景不会触发 CME。
        final String otherId = "trace-error-other";
        errorTraceStore.put(otherId, new TraceQueryService.TraceRecord(otherId, "gateway",
            new ArrayList<>(List.of(span(otherId, "span-other", true, now.plusMillis(1)))), 4.0, now));

        final TraceQueryService.TraceSearchCriteria criteria = new TraceQueryService.TraceSearchCriteria();
        criteria.setPage(1);
        criteria.setSize(100);

        final Map<String, Object> result = service.searchTracesWithPagination(criteria).block();

        assertThat(writeInjected).isTrue();
        assertThat(result).isNotNull();
        assertThat(result.get("total")).isEqualTo(3);
        assertThat((List<?>) result.get("traces")).hasSize(3);
    }

    private static TraceQueryService.SpanRecord span(final String traceId, final String spanId,
                                                     final boolean error, final Instant start) {
        return new TraceQueryService.SpanRecord(
            spanId, traceId, "op-" + spanId, start, start.plusMillis(3), 3.0, error,
            error ? "500" : "200", Map.of());
    }
}
