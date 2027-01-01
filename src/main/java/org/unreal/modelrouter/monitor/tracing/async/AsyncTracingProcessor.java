package org.unreal.modelrouter.monitor.tracing.async;

import io.opentelemetry.api.trace.SpanContext;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;
import org.unreal.modelrouter.monitor.tracing.config.TracingConfiguration;
import org.unreal.modelrouter.monitor.tracing.config.TracingPerformanceConfig;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 异步追踪数据处理器
 * 
 * 负责异步处理追踪数据，包括：
 * - 追踪数据的队列和缓冲机制
 * - 批量处理和导出功能
 * - 背压处理和流量控制
 * - 异步任务管理和监控
 * 
 * @author JAiRouter Team
 * @since 1.0.0
 */
@Slf4j
@Component
public final class AsyncTracingProcessor {

    private final TracingConfiguration tracingConfiguration;
    private final Scheduler processingScheduler;
    private final AtomicBoolean isRunning = new AtomicBoolean(false);

    /** 指标收集器（监控关闭时不存在） */
    @Autowired(required = false)
    private MetricsCollector metricsCollector;
    
    // 数据队列和缓冲
    private final ConcurrentLinkedQueue<TraceData> traceQueue = new ConcurrentLinkedQueue<>();
    private final Sinks.Many<TraceData> traceDataSink;
    
    // 统计信息
    private final AtomicLong processedCount = new AtomicLong(0);
    private final AtomicLong droppedCount = new AtomicLong(0);
    private final AtomicLong batchCount = new AtomicLong(0);
    private final AtomicLong failureCount = new AtomicLong(0);
    
    public AsyncTracingProcessor(final TracingConfiguration tracingConfiguration) {
        this.tracingConfiguration = tracingConfiguration;
        
        // 创建专用的处理调度器
        TracingPerformanceConfig.ThreadPoolConfig threadPoolConfig = 
                tracingConfiguration.getPerformance().getThreadPool();
        // keep-alive 接到 Reactor 的「空闲线程 TTL」上：boundedElastic 没有 core/max 之分，
        // 最接近 ThreadPoolExecutor.keepAlive 语义的就是它的 ttlSeconds。
        // issue #220 之前这个字段被绑定但**没有任何消费方**，运维调 thread-pool.keep-alive 静默无效；
        // 默认值 60s 正好等于 Reactor 自己的 BoundedElasticScheduler.DEFAULT_TTL_SECONDS，
        // 因此接上之后默认行为逐字不变。
        this.processingScheduler = Schedulers.newBoundedElastic(
                threadPoolConfig.getCoreSize(),
                threadPoolConfig.getQueueCapacity(),
                threadPoolConfig.getThreadNamePrefix() + "async-processor",
                ttlSeconds(threadPoolConfig.getKeepAlive())
        );
        
        // 创建响应式数据流
        this.traceDataSink = Sinks.many().multicast().onBackpressureBuffer(
                tracingConfiguration.getPerformance().getBuffer().getSize()
        );
    }

    /**
     * 空闲线程 TTL（秒）。
     *
     * <p>Reactor 对该参数要求**严格为正**，配成 0 或负数会让 {@code newBoundedElastic} 抛异常；
     * 这里夹到下限 1 秒 —— 配错值最多让线程回收变得更激进，不会让整个追踪处理器起不来。
     */
    static int ttlSeconds(final Duration keepAlive) {
        return (int) Math.max(1L, keepAlive.toSeconds());
    }

    @PostConstruct
    public void start() {
        if (isRunning.compareAndSet(false, true)) {
            log.info("启动异步追踪数据处理器");
            setupProcessingPipeline();
        }
    }

    @PreDestroy
    public void stop() {
        if (isRunning.compareAndSet(true, false)) {
            log.info("停止异步追踪数据处理器");
            processingScheduler.dispose();
            traceDataSink.tryEmitComplete();
        }
    }

    /**
     * 异步提交追踪数据
     */
    public Mono<Boolean> submitTraceData(final String traceId, final String spanId, final String operationName, 
                                        final long startTime, final long duration, final boolean success, 
                                        final SpanContext spanContext) {
        final boolean asyncProcessing = tracingConfiguration.getPerformance().isAsyncProcessing();
        Mono<Boolean> submission = Mono.fromCallable(() -> {
            if (!isRunning.get()) {
                log.warn("处理器未运行，丢弃追踪数据: traceId={}", traceId);
                droppedCount.incrementAndGet();
                return false;
            }

            TraceData traceData = new TraceData(
                    traceId, spanId, operationName, startTime, duration, success, spanContext, Instant.now()
            );

            // performance.async-processing=false：在当前调用线程同步处理，不走异步队列（issue #2139）
            if (!asyncProcessing) {
                return processSynchronously(traceData);
            }

            // 检查队列容量，实现背压控制
            int maxQueueSize = tracingConfiguration.getPerformance().getBuffer().getSize();
            if (traceQueue.size() >= maxQueueSize) {
                log.warn("追踪数据队列已满，丢弃数据: traceId={}, queueSize={}", traceId, traceQueue.size());
                droppedCount.incrementAndGet();
                return false;
            }

            // 提交到响应式流
            Sinks.EmitResult result = traceDataSink.tryEmitNext(traceData);
            if (result.isSuccess()) {
                traceQueue.offer(traceData);
                return true;
            } else {
                log.warn("提交追踪数据失败: traceId={}, result={}", traceId, result);
                droppedCount.incrementAndGet();
                return false;
            }
        });
        return asyncProcessing ? submission.subscribeOn(processingScheduler).onErrorReturn(false)
                               : submission.onErrorReturn(false);
    }

    /**
     * 同步处理单条追踪数据（{@code performance.async-processing=false}）。
     */
    private boolean processSynchronously(final TraceData traceData) {
        final long startTime = System.currentTimeMillis();
        try {
            processTraceData(traceData);
            processedCount.incrementAndGet();
            batchCount.incrementAndGet();
            handleBatchResult(new BatchResult(1, 0, System.currentTimeMillis() - startTime));
            return true;
        } catch (RuntimeException e) {
            log.error("同步处理追踪数据失败: traceId={}", traceData.getTraceId(), e);
            failureCount.incrementAndGet();
            batchCount.incrementAndGet();
            handleBatchResult(new BatchResult(0, 1, System.currentTimeMillis() - startTime));
            return false;
        }
    }


    /**
     * 设置处理管道
     */
    private void setupProcessingPipeline() {
        TracingPerformanceConfig.BatchConfig batchConfig = 
                tracingConfiguration.getPerformance().getBatch();
        TracingPerformanceConfig.BufferConfig bufferConfig = 
                tracingConfiguration.getPerformance().getBuffer();

        traceDataSink.asFlux()
                .subscribeOn(processingScheduler)
                .bufferTimeout(batchConfig.getSize(), batchConfig.getTimeout())
                .filter(batch -> !batch.isEmpty())
                .flatMap(this::processBatch, batchConfig.getMaxConcurrentBatches())
                .subscribe(
                        this::handleBatchResult,
                        error -> log.error("处理管道错误", error),
                        () -> log.info("处理管道完成")
                );

        // 定期清理过期数据
        Flux.interval(bufferConfig.getFlushInterval(), processingScheduler)
                .subscribe(tick -> cleanupExpiredData());
    }

    /**
     * 处理批次数据
     */
    private Mono<BatchResult> processBatch(final List<TraceData> batch) {
        return Mono.fromCallable(() -> {
            try {
                long startTime = System.currentTimeMillis();
                
                // 模拟批量处理逻辑
                int successCount = 0;
                int failureCount = 0;
                
                for (TraceData traceData : batch) {
                    try {
                        // 实际的处理逻辑（如导出到后端系统）
                        processTraceData(traceData);
                        successCount++;
                    } catch (Exception e) {
                        log.error("处理追踪数据失败: traceId={}", traceData.getTraceId(), e);
                        failureCount++;
                    }
                }
                
                long processingTime = System.currentTimeMillis() - startTime;
                processedCount.addAndGet(successCount);
                this.failureCount.addAndGet(failureCount);
                batchCount.incrementAndGet();
                
                return new BatchResult(successCount, failureCount, processingTime);
                
            } catch (Exception e) {
                log.error("批处理失败", e);
                failureCount.addAndGet(batch.size());
                return new BatchResult(0, batch.size(), 0);
            }
        }).subscribeOn(processingScheduler);
    }

    /**
     * 处理单个追踪数据
     */
    private void processTraceData(final TraceData traceData) {
        // 实际的处理逻辑，例如：
        // 1. 序列化数据
        // 2. 应用过滤规则
        // 3. 导出到外部系统
        // 4. 记录处理日志
        
        log.debug("处理追踪数据: traceId={}, spanId={}, operation={}, duration={}ms", 
                traceData.getTraceId(), traceData.getSpanId(), 
                traceData.getOperationName(), traceData.getDuration());
    }

    /**
     * 处理批次结果
     */
    private void handleBatchResult(final BatchResult result) {
        log.debug("批处理完成: 成功={}, 失败={}, 处理时间={}ms", 
                result.getSuccessCount(), result.getFailureCount(), result.getProcessingTime());

        // issue #2139：处理指标接线到真实批处理完成点
        if (metricsCollector != null) {
            try {
                metricsCollector.recordTraceProcessing(
                        "async-batch", result.getProcessingTime(), result.getFailureCount() == 0);
            } catch (RuntimeException e) {
                log.debug("记录追踪处理指标失败", e);
            }
        }

        if (result.getFailureCount() > 0) {
            log.warn("批处理包含失败项: 失败数量={}", result.getFailureCount());
        }
    }

    /**
     * 清理影子队列中的过期条目。
     *
     * <p>{@link #traceQueue} 只用于容量判断与过期观测，真正被消费的是 {@link #traceDataSink}；
     * 从影子队列移除<b>不会</b>丢弃数据，因此这里不累加 {@code droppedCount}
     * （否则同一条数据会被计成「已处理」与「已丢弃」两次，见 issue #1083）。
     */
    private void cleanupExpiredData() {
        try {
            Duration maxAge = tracingConfiguration.getPerformance().getBuffer().getMaxWaitTime();
            Instant cutoff = Instant.now().minus(maxAge);
            
            int removedCount = 0;
            while (!traceQueue.isEmpty()) {
                TraceData data = traceQueue.peek();
                if (data != null && data.getTimestamp().isBefore(cutoff)) {
                    traceQueue.poll();
                    removedCount++;
                } else {
                    break;
                }
            }
            
            if (removedCount > 0) {
                // 这里清的是「影子队列」，sink 的缓冲里仍有同一批数据，随后会被
                // processBatch 正常处理并计入 processedCount（issue #1083）。
                // 若把移除数量累加进 droppedCount，同一条数据会同时被计成「已处理」和「已丢弃」，
                // dropRate 就会长期停在 50% 附近，让运维误判为「追踪数据丢了一半」。
                log.debug("清理影子队列中的过期条目: 数量={}", removedCount);
            }
        } catch (Exception e) {
            log.error("清理过期数据失败", e);
        }
    }

    /**
     * 获取处理统计信息
     */
    public ProcessingStats getProcessingStats() {
        return new ProcessingStats(
                processedCount.get(),
                droppedCount.get(),
                batchCount.get(),
                failureCount.get(),
                traceQueue.size(),
                isRunning.get()
        );
    }

    /**
     * 强制刷新缓冲区
     */
    public Mono<Void> flush() {
        return Mono.fromRunnable(() -> {
            log.info("强制刷新异步处理缓冲区");
            // 触发立即处理当前队列中的数据
        }).subscribeOn(processingScheduler).then();
    }

    /**
     * 追踪数据实体
     */
    @Data
    public static class TraceData {
        private final String traceId;
        private final String spanId;
        private final String operationName;
        private final long startTime;
        private final long duration;
        private final boolean success;
        private final SpanContext spanContext;
        private final Instant timestamp;
    }

    /**
     * 批处理结果
     */
    @Data
    public static class BatchResult {
        private final int successCount;
        private final int failureCount;
        private final long processingTime;
    }

    /**
     * 处理统计信息
     */
    @Data
    public static class ProcessingStats {
        private final long processedCount;
        private final long droppedCount;
        private final long batchCount;
        private final long failureCount;
        private final int queueSize;
        private final boolean isRunning;
        
        public double getSuccessRate() {
            long total = processedCount + failureCount;
            return total > 0 ? (double) processedCount / total : 0.0;
        }
        
        public double getDropRate() {
            long total = processedCount + droppedCount;
            return total > 0 ? (double) droppedCount / total : 0.0;
        }
    }
}
