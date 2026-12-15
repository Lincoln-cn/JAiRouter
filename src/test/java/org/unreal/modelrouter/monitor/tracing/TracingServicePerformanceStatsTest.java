package org.unreal.modelrouter.monitor.tracing;

import io.opentelemetry.api.trace.Tracer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.monitor.tracing.async.AsyncTracingProcessor;
import org.unreal.modelrouter.monitor.tracing.helper.ServiceNameResolver;
import org.unreal.modelrouter.monitor.tracing.helper.SpanAttributeHelper;
import org.unreal.modelrouter.monitor.tracing.memory.TracingMemoryManager;
import org.unreal.modelrouter.monitor.tracing.memory.model.MemoryPressureLevel;
import org.unreal.modelrouter.monitor.tracing.memory.model.MemoryStats;
import org.unreal.modelrouter.monitor.tracing.metrics.WebResourceMetrics;
import org.unreal.modelrouter.monitor.tracing.performance.TracingPerformanceMonitor;
import org.unreal.modelrouter.monitor.tracing.query.TraceQueryService;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 性能统计趋势取值测试（#1906）。
 *
 * <p>{@code getPerformanceStats()} 内部会对趋势点逐个读取追踪统计；订阅来自
 * WebFlux 非阻塞线程时必须把整段计算切到可阻塞调度器，测试用
 * {@link Schedulers#parallel()} 模拟非阻塞订阅线程并断言计算线程不是非阻塞线程。</p>
 */
class TracingServicePerformanceStatsTest {

    @Test
    @DisplayName("#1906 趋势统计计算不在非阻塞订阅线程上执行")
    void trendComputationRunsOffNonBlockingThread() {
        TraceQueryService traceQueryService = mock(TraceQueryService.class);
        AtomicBoolean ranOnNonBlockingThread = new AtomicBoolean(false);
        AtomicReference<String> threadName = new AtomicReference<>();
        when(traceQueryService.getTraceStatistics(anyLong(), anyLong()))
                .thenAnswer(invocation -> {
                    ranOnNonBlockingThread.set(Schedulers.isInNonBlockingThread());
                    threadName.set(Thread.currentThread().getName());
                    return Mono.fromCallable(() ->
                            new TraceQueryService.TraceStatistics(
                                    7L, 1L, 4L, 3L, 1.0, 2.0, 0.5,
                                    Map.of(), Map.of(), Map.of(), null, null));
                });

        AsyncTracingProcessor asyncTracingProcessor = mock(AsyncTracingProcessor.class);
        when(asyncTracingProcessor.getProcessingStats())
                .thenReturn(new AsyncTracingProcessor.ProcessingStats(1, 0, 1, 0, 0, true));

        TracingMemoryManager memoryManager = mock(TracingMemoryManager.class);
        when(memoryManager.getMemoryStats())
                .thenReturn(new MemoryStats(1, 2, 3, 4, 5, 6, 7, 8, 9, MemoryPressureLevel.LOW));

        TracingService service = new TracingService(
                mock(Tracer.class),
                asyncTracingProcessor,
                memoryManager,
                mock(TracingPerformanceMonitor.class),
                traceQueryService,
                mock(SpanAttributeHelper.class),
                mock(ServiceNameResolver.class),
                mock(WebResourceMetrics.class));

        Map<String, Object> stats = service.getPerformanceStats()
                .subscribeOn(Schedulers.parallel())
                .block(Duration.ofSeconds(5));

        assertNotNull(stats);
        assertFalse(ranOnNonBlockingThread.get(),
                "趋势统计查询不应在非阻塞线程执行，实际线程: " + threadName.get());
        assertEquals(7, firstTrendValue(stats.get("traceVolumeTrend")));
        assertEquals(3, firstTrendValue(stats.get("errorTrend")));
    }

    @SuppressWarnings("unchecked")
    private static int firstTrendValue(final Object trend) {
        List<Map<String, Object>> points = (List<Map<String, Object>>) trend;
        return (int) points.get(0).get("value");
    }
}
