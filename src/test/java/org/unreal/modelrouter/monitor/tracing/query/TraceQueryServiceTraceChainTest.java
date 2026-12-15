package org.unreal.modelrouter.monitor.tracing.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.monitor.tracing.exporter.TraceExporter;
import org.unreal.modelrouter.monitor.tracing.memory.TracingMemoryManager;
import org.unreal.modelrouter.monitor.tracing.memory.model.CachedTraceData;
import org.unreal.modelrouter.monitor.tracing.metrics.TraceMetricsRecorder;
import org.unreal.modelrouter.monitor.tracing.statistics.TraceStatisticsCalculator;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * getTraceChain 在事件循环订阅下走缓存/归档回退路径的行为验证（#1908）：
 * getCachedTraceData 返回带 subscribeOn 的 Mono，body 内 block 会触发非阻塞线程检查。
 */
class TraceQueryServiceTraceChainTest {

    private TracingMemoryManager memoryManager;
    private TraceArchiveService traceArchiveService;
    private TraceQueryService service;

    @BeforeEach
    void setUp() {
        memoryManager = mock(TracingMemoryManager.class);
        traceArchiveService = mock(TraceArchiveService.class);
        service = new TraceQueryService(memoryManager, mock(TraceStatisticsCalculator.class),
            mock(TraceExporter.class), traceArchiveService, mock(TraceMetricsRecorder.class));
    }

    @Test
    @DisplayName("非阻塞线程查询未知链路时缓存回退不抛异常且返回空")
    void unknownTraceOnNonBlockingThreadReturnsNull() {
        when(memoryManager.getCachedTraceData("missing-trace"))
            .thenReturn(Mono.<CachedTraceData>fromCallable(() -> null).subscribeOn(Schedulers.boundedElastic()));
        when(traceArchiveService.loadArchivedChain("missing-trace")).thenReturn(Optional.empty());

        TraceQueryService.TraceChain chain = service.getTraceChain("missing-trace")
            .subscribeOn(Schedulers.parallel())
            .block(Duration.ofSeconds(5));

        assertThat(chain).isNull();
    }

    @Test
    @DisplayName("非阻塞线程查询已归档链路时返回归档链路")
    void archivedTraceOnNonBlockingThreadReturnsArchivedChain() {
        TraceQueryService.TraceChain archived = new TraceQueryService.TraceChain(
            "archived-trace", "gateway", List.of(), null, Instant.now());
        when(memoryManager.getCachedTraceData("archived-trace"))
            .thenReturn(Mono.<CachedTraceData>fromCallable(() -> null).subscribeOn(Schedulers.boundedElastic()));
        when(traceArchiveService.loadArchivedChain("archived-trace")).thenReturn(Optional.of(archived));

        TraceQueryService.TraceChain chain = service.getTraceChain("archived-trace")
            .subscribeOn(Schedulers.parallel())
            .block(Duration.ofSeconds(5));

        assertThat(chain).isNotNull();
        assertThat(chain.getTraceId()).isEqualTo("archived-trace");
    }
}
