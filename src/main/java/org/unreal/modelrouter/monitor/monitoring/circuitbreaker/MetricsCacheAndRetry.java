package org.unreal.modelrouter.monitor.monitoring.circuitbreaker;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 指标数据本地缓存和重试机制
 * 提供指标数据的本地缓存、批量处理和失败重试功能
 */
@Component
public final class MetricsCacheAndRetry {
    
    private static final Logger logger = LoggerFactory.getLogger(MetricsCacheAndRetry.class);
    
    private final MeterRegistry meterRegistry;
    private final Counter cacheHits;
    private final Counter cacheMisses;
    private final Counter retryAttempts;
    private final Counter retrySuccesses;
    private final Counter retryFailures;
    private final Timer cacheOperationTimer;
    
    // 缓存配置
    private static final int MAX_CACHE_SIZE = 10000;
    private static final Duration CACHE_TTL = Duration.ofMinutes(10);
    private static final int MAX_RETRY_ATTEMPTS = 3;
    private static final Duration INITIAL_RETRY_DELAY = Duration.ofSeconds(1);
    private static final double RETRY_BACKOFF_MULTIPLIER = 2.0;
    
    // 缓存存储
    private final ConcurrentHashMap<String, CachedMetric> metricsCache = new ConcurrentHashMap<>();
    // issue #2010: 待重试任务在排队期间可见（getCacheStats().getQueuedRetries()），出队发生在任务真正开始执行重试时
    private final BlockingQueue<RetryableMetric> retryQueue = new LinkedBlockingQueue<>();
    // issue #1381: daemon 线程 + @PreDestroy 双保险，避免容器关闭后线程池滞留
    private final ScheduledExecutorService retryExecutor = Executors.newScheduledThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "metrics-cache-retry");
        thread.setDaemon(true);
        return thread;
    });
    
    // 统计信息
    private final AtomicLong cacheSize = new AtomicLong(0);
    private final AtomicInteger activeRetries = new AtomicInteger(0);
    
    public MetricsCacheAndRetry(final MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
        this.cacheHits = Counter.builder("jairouter.metrics.cache.hits")
            .description("缓存命中次数")
            .register(meterRegistry);
        this.cacheMisses = Counter.builder("jairouter.metrics.cache.misses")
            .description("缓存未命中次数")
            .register(meterRegistry);
        this.retryAttempts = Counter.builder("jairouter.metrics.retry.attempts")
            .description("重试尝试次数")
            .register(meterRegistry);
        this.retrySuccesses = Counter.builder("jairouter.metrics.retry.successes")
            .description("重试成功次数")
            .register(meterRegistry);
        this.retryFailures = Counter.builder("jairouter.metrics.retry.failures")
            .description("重试失败次数")
            .register(meterRegistry);
        this.cacheOperationTimer = Timer.builder("jairouter.metrics.cache.operation_time")
            .description("缓存操作耗时")
            .register(meterRegistry);
        
        // 注册缓存大小指标
        Gauge.builder("jairouter.metrics.cache.size", cacheSize, AtomicLong::doubleValue)
            .description("缓存大小")
            .register(meterRegistry);
        
        Gauge.builder("jairouter.metrics.retry.active", activeRetries, AtomicInteger::doubleValue)
            .description("活跃重试任务数")
            .register(meterRegistry);
    }
    
    /**
     * 缓存指标数据
     */
    public void cacheMetric(final String key, final Object value, final Duration ttl) {
        Timer.Sample sample = Timer.start(meterRegistry);
        try {
            // 检查缓存大小限制
            if (metricsCache.size() >= MAX_CACHE_SIZE) {
                evictOldestEntries();
            }
            
            Instant expiryTime = Instant.now().plus(ttl != null ? ttl : CACHE_TTL);
            CachedMetric cachedMetric = new CachedMetric(value, expiryTime);
            
            metricsCache.put(key, cachedMetric);
            cacheSize.set(metricsCache.size());
            
            logger.debug("缓存指标数据: key={}, ttl={}ms", key, ttl != null ? ttl.toMillis() : CACHE_TTL.toMillis());
        } finally {
            sample.stop(cacheOperationTimer);
        }
    }
    
    /**
     * 从缓存获取指标数据
     */
    @SuppressWarnings("unchecked")
    public <T> T getCachedMetric(final String key, final Class<T> type) {
        Timer.Sample sample = Timer.start(meterRegistry);
        try {
            CachedMetric cached = metricsCache.get(key);
            
            if (cached == null) {
                cacheMisses.increment();
                return null;
            }
            
            if (cached.isExpired()) {
                metricsCache.remove(key);
                cacheSize.set(metricsCache.size());
                cacheMisses.increment();
                return null;
            }
            
            cacheHits.increment();
            return type.cast(cached.getValue());
        } finally {
            sample.stop(cacheOperationTimer);
        }
    }
    
    /**
     * 带缓存的指标获取
     */
    public <T> T getOrCompute(final String key, final Class<T> type, final Supplier<T> supplier, final Duration ttl) {
        T cached = getCachedMetric(key, type);
        if (cached != null) {
            return cached;
        }
        
        try {
            T computed = supplier.get();
            if (computed != null) {
                cacheMetric(key, computed, ttl);
            }
            return computed;
        } catch (Exception e) {
            logger.warn("计算指标数据失败: key={}, error={}", key, e.getMessage());
            return null;
        }
    }
    
    /**
     * 异步执行指标操作，失败时加入重试队列
     */
    public void executeWithRetry(final String operationId, final Runnable operation) {
        executeWithRetry(operationId, () -> {
            operation.run();
            return null;
        });
    }
    
    /**
     * 异步执行指标操作，失败时加入重试队列（带返回值）
     */
    public <T> CompletableFuture<T> executeWithRetry(final String operationId, final Supplier<T> operation) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return operation.get();
            } catch (Exception e) {
                logger.debug("指标操作失败，加入重试队列: operationId={}, error={}", operationId, e.getMessage());
                scheduleRetry(new RetryableMetric(operationId, operation, 0, e));
                throw new RuntimeException("操作失败，已加入重试队列", e);
            }
        });
    }
    
    /**
     * 调度重试任务
     */
    private void scheduleRetry(final RetryableMetric retryableMetric) {
        if (retryableMetric.getAttempts() >= MAX_RETRY_ATTEMPTS) {
            retryFailures.increment();
            logger.warn("指标操作重试次数超限: operationId={}, attempts={}", 
                       retryableMetric.getOperationId(), retryableMetric.getAttempts());
            return;
        }
        
        long delayMs = (long) (INITIAL_RETRY_DELAY.toMillis()
                              * Math.pow(RETRY_BACKOFF_MULTIPLIER, retryableMetric.getAttempts()));
        
        retryQueue.offer(retryableMetric);
        try {
            retryExecutor.schedule(() -> {
                executeRetry(retryableMetric);
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            // issue #2010: 执行器已关闭时调度被拒绝，该任务并未进入等待队列，需回收队列项并计入最终失败
            retryQueue.remove(retryableMetric);
            retryFailures.increment();
            logger.warn("指标操作重试调度被拒绝: operationId={}, attempts={}",
                       retryableMetric.getOperationId(), retryableMetric.getAttempts());
            return;
        }
        
        activeRetries.incrementAndGet();
    }
    
    /**
     * 执行重试
     */
    private void executeRetry(final RetryableMetric retryableMetric) {
        try {
            retryQueue.remove(retryableMetric);
            retryAttempts.increment();
            
            retryableMetric.getOperation().get();
            
            retrySuccesses.increment();
            logger.debug("指标操作重试成功: operationId={}, attempts={}", 
                        retryableMetric.getOperationId(), retryableMetric.getAttempts() + 1);
            
        } catch (Exception e) {
            logger.debug("指标操作重试失败: operationId={}, attempts={}, error={}", 
                        retryableMetric.getOperationId(), retryableMetric.getAttempts() + 1, e.getMessage());
            
            RetryableMetric nextRetry = new RetryableMetric(
                retryableMetric.getOperationId(),
                retryableMetric.getOperation(),
                retryableMetric.getAttempts() + 1,
                e
            );
            
            scheduleRetry(nextRetry);
        } finally {
            activeRetries.decrementAndGet();
        }
    }
    
    /**
     * 清理过期缓存条目
     */
    @Scheduled(fixedRate = 60000) // 每分钟执行一次
    public void cleanupExpiredCache() {
        int removedCount = 0;
        Instant now = Instant.now();
        
        for (var entry : metricsCache.entrySet()) {
            if (entry.getValue().isExpired(now)) {
                metricsCache.remove(entry.getKey());
                removedCount++;
            }
        }
        
        if (removedCount > 0) {
            cacheSize.set(metricsCache.size());
            logger.debug("清理过期缓存条目: count={}, remaining={}", removedCount, metricsCache.size());
        }
    }
    
    /**
     * 驱逐最旧的缓存条目
     */
    private void evictOldestEntries() {
        int evictCount = MAX_CACHE_SIZE / 10; // 驱逐10%的条目
        
        metricsCache.entrySet().stream()
            .sorted((e1, e2) -> e1.getValue().getCreatedAt().compareTo(e2.getValue().getCreatedAt()))
            .limit(evictCount)
            .forEach(entry -> metricsCache.remove(entry.getKey()));
        
        cacheSize.set(metricsCache.size());
        logger.debug("驱逐最旧缓存条目: count={}, remaining={}", evictCount, metricsCache.size());
    }
    
    /**
     * 获取缓存统计信息
     */
    public CacheStats getCacheStats() {
        return new CacheStats(
            metricsCache.size(),
            MAX_CACHE_SIZE,
            activeRetries.get(),
            retryQueue.size()
        );
    }

    /**
     * 缓存键快照（#1173：给「清缓存」的确认框展示影响面）。
     *
     * <p>只返回键名、不返回值 —— 指标缓存里的值是聚合数字，不是业务数据，但调用方只需要
     * 「清掉的是哪些指标」这一层信息，没必要把值也搬出去。</p>
     *
     * <p>按字典序取前 {@code limit} 个键，保证同一状态下多次预览结果稳定（{@link ConcurrentHashMap}
     * 的迭代顺序不保证），并按上限截断：缓存最多 {@value #MAX_CACHE_SIZE} 条，全量返回会让
     * 响应失去可读性。</p>
     *
     * @param limit 最多返回多少个键
     * @return 键名列表（可能为空）
     */
    public List<String> snapshotKeys(final int limit) {
        if (limit <= 0) {
            return List.of();
        }
        return metricsCache.keySet().stream()
            .sorted()
            .limit(limit)
            .toList();
    }
    
    /**
     * 清空缓存
     */
    public void clearCache() {
        metricsCache.clear();
        cacheSize.set(0);
        logger.info("清空指标缓存");
    }
    
    /**
     * 关闭重试执行器（issue #1381: 补 @PreDestroy，容器关闭时自动收口线程池）
     */
    @PreDestroy
    public void shutdown() {
        retryExecutor.shutdown();
        try {
            if (!retryExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                retryExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            retryExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
    

    
    /**
     * 缓存的指标数据
     */
    private static class CachedMetric {
        private final Object value;
        private final Instant expiryTime;
        private final Instant createdAt;
        
        CachedMetric(final Object value, final Instant expiryTime) {
            this.value = value;
            this.expiryTime = expiryTime;
            this.createdAt = Instant.now();
        }
        
        public Object getValue() {
            return value;
        }
        public Instant getExpiryTime() {
            return expiryTime;
        }
        public Instant getCreatedAt() {
            return createdAt;
        }
        
        public boolean isExpired() {
            return isExpired(Instant.now());
        }
        
        public boolean isExpired(final Instant now) {
            return now.isAfter(expiryTime);
        }
    }
    
    /**
     * 可重试的指标操作
     */
    private static class RetryableMetric {
        private final String operationId;
        private final Supplier<?> operation;
        private final int attempts;
        private final Exception lastError;
        
        RetryableMetric(
                final String operationId, final Supplier<?> operation,
                final int attempts, final Exception lastError) {
            this.operationId = operationId;
            this.operation = operation;
            this.attempts = attempts;
            this.lastError = lastError;
        }
        
        public String getOperationId() {
            return operationId;
        }
        public Supplier<?> getOperation() {
            return operation;
        }
        public int getAttempts() {
            return attempts;
        }
        public Exception getLastError() {
            return lastError;
        }
    }
    
    /**
     * 缓存统计信息
     */
    public static class CacheStats {
        private final int currentSize;
        private final int maxSize;
        private final int activeRetries;
        private final int queuedRetries;
        
        public CacheStats(final int currentSize, final int maxSize, final int activeRetries, final int queuedRetries) {
            this.currentSize = currentSize;
            this.maxSize = maxSize;
            this.activeRetries = activeRetries;
            this.queuedRetries = queuedRetries;
        }
        
        public int getCurrentSize() {
            return currentSize;
        }
        public int getMaxSize() {
            return maxSize;
        }
        public int getActiveRetries() {
            return activeRetries;
        }
        public int getQueuedRetries() {
            return queuedRetries;
        }
        public double getUsageRatio() {
            return (double) currentSize / maxSize;
        }
    }
}
