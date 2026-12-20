package org.unreal.modelrouter.monitor.monitoring;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.config.core.MonitoringProperties;
import org.unreal.modelrouter.monitor.monitoring.config.MonitoringEnabledCondition;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.security.SecureRandom;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 指标内存管理器
 * 提供内存优化、LRU缓存和内存监控功能
 */
@Component
@Conditional(MonitoringEnabledCondition.class)
public class MetricsMemoryManager {

    private static final Logger logger = LoggerFactory.getLogger(MetricsMemoryManager.class);
    
    // 添加安全随机数生成器
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    
    // 内存阈值配置
    private static final double MEMORY_WARNING_THRESHOLD = 0.8;  // 80%内存使用率告警
    private static final double MEMORY_CRITICAL_THRESHOLD = 0.9; // 90%内存使用率紧急清理
    private static final long MAX_CACHE_SIZE = 10000;            // 最大缓存条目数
    private static final long CLEANUP_INTERVAL_SECONDS = 30;     // 清理间隔

    private final MonitoringProperties monitoringProperties;
    private final MemoryMXBean memoryMXBean;
    private final ScheduledExecutorService cleanupExecutor;
    
    // 缓存管理（#2011：改为 access-order LinkedHashMap，读写均在 cacheLock 保护下进行，
    // 淘汰顺序按最近访问时间而非写入顺序；原实现 getCacheEntry 只更新时间戳、并不调整淘汰顺序）
    private final Map<String, CacheEntry> metricsCache = new LinkedHashMap<>(16, 0.75f, true);
    private final ReentrantLock cacheLock = new ReentrantLock();
    
    // 统计信息
    private final AtomicLong cacheHits = new AtomicLong(0);
    private final AtomicLong cacheMisses = new AtomicLong(0);
    private final AtomicLong evictions = new AtomicLong(0);
    private final AtomicLong memoryCleanups = new AtomicLong(0);

    public MetricsMemoryManager(final MonitoringProperties monitoringProperties) {
        this.monitoringProperties = monitoringProperties;
        this.memoryMXBean = ManagementFactory.getMemoryMXBean();
        this.cleanupExecutor = Executors.newScheduledThreadPool(1, r -> {
            Thread t = new Thread(r, "metrics-memory-manager");
            t.setDaemon(true);
            return t;
        });
    }

    @PostConstruct
    public void initialize() {
        // 启动定期内存检查和清理
        cleanupExecutor.scheduleAtFixedRate(
            this::performMemoryCheck,
            CLEANUP_INTERVAL_SECONDS,
            CLEANUP_INTERVAL_SECONDS,
            TimeUnit.SECONDS
        );
        
        logger.info("MetricsMemoryManager initialized with max cache size: {}", MAX_CACHE_SIZE);
    }

    /**
     * 检查内存使用情况并执行必要的清理
     */
    public void performMemoryCheck() {
        try {
            double memoryUsage = getCurrentMemoryUsage();
            
            if (memoryUsage >= MEMORY_CRITICAL_THRESHOLD) {
                logger.warn("Critical memory usage detected: {:.2f}%, "
                        + "performing aggressive cleanup", memoryUsage * 100);
                performAggressiveCleanup();
                memoryCleanups.incrementAndGet();
            } else if (memoryUsage >= MEMORY_WARNING_THRESHOLD) {
                logger.info("High memory usage detected: {:.2f}%, performing gentle cleanup", memoryUsage * 100);
                performGentleCleanup();
            }
            
            // 检查缓存大小
            if (cacheSize() > MAX_CACHE_SIZE) {
                performLRUEviction();
            }
            
        } catch (Exception e) {
            logger.error("Error during memory check", e);
        }
    }

    /**
     * 获取当前内存使用率
     */
    private double getCurrentMemoryUsage() {
        MemoryUsage heapUsage = memoryMXBean.getHeapMemoryUsage();
        long used = heapUsage.getUsed();
        long max = heapUsage.getMax();
        
        if (max <= 0) {
            // 如果max为-1（未定义），使用committed作为参考
            max = heapUsage.getCommitted();
        }
        
        return max > 0 ? (double) used / max : 0.0;
    }

    /**
     * 执行温和清理
     */
    private void performGentleCleanup() {
        cacheLock.lock();
        try {
            // 清理25%的最旧条目
            int targetSize = (int) (metricsCache.size() * 0.75);
            evictToSize(targetSize);
        } finally {
            cacheLock.unlock();
        }
    }

    /**
     * 执行激进清理
     */
    private void performAggressiveCleanup() {
        cacheLock.lock();
        try {
            // 清理50%的最旧条目
            int targetSize = (int) (metricsCache.size() * 0.5);
            evictToSize(targetSize);
            // issue #1057：这里原来调 System.gc()。这个方法是定时任务（每 30s）触发的，
            // 堆长期高位时等于让 JVM 每 30 秒做一次全堆回收（STW），而被清理的缓存本身
            // 只保存少量指标实例引用（#2011 起计数器/计时器等实例也经由这里缓存）—— 代价远大于收益。
            // 需要主动回收应交给 JVM 的 GC 策略，或在运维侧显式触发。
        } finally {
            cacheLock.unlock();
        }
    }

    /**
     * 执行LRU淘汰
     */
    private void performLRUEviction() {
        cacheLock.lock();
        try {
            evictToSize((int) (MAX_CACHE_SIZE * 0.8)); // 淘汰到80%容量
        } finally {
            cacheLock.unlock();
        }
    }

    /**
     * 淘汰缓存条目到指定大小
     */
    private void evictToSize(final int targetSize) {
        // LinkedHashMap(accessOrder=true) 的迭代顺序即最近访问顺序，头部是最久未访问的条目
        Iterator<Map.Entry<String, CacheEntry>> iterator = metricsCache.entrySet().iterator();
        while (metricsCache.size() > targetSize && iterator.hasNext()) {
            iterator.next();
            iterator.remove();
            evictions.incrementAndGet();
        }
    }

    /**
     * 获取缓存条目
     */
    public CacheEntry getCacheEntry(final String key) {
        cacheLock.lock();
        try {
            CacheEntry entry = metricsCache.get(key);
            if (entry != null) {
                // 更新访问时间
                entry.updateAccessTime();
                cacheHits.incrementAndGet();
                return entry;
            } else {
                cacheMisses.incrementAndGet();
                return null;
            }
        } finally {
            cacheLock.unlock();
        }
    }

    /**
     * 放入缓存条目
     */
    public void putCacheEntry(final String key, final Object value) {
        cacheLock.lock();
        try {
            // 检查是否需要淘汰
            if (metricsCache.size() >= MAX_CACHE_SIZE) {
                performLRUEviction();
            }
            
            CacheEntry entry = new CacheEntry(value);
            metricsCache.put(key, entry);
            
        } finally {
            cacheLock.unlock();
        }
    }

    /**
     * 根据内存使用情况动态调整采样率
     */
    public boolean shouldSample(final double baseSamplingRate) {  // 改为public访问权限
        double memoryUsage = getCurrentMemoryUsage();
        
        if (memoryUsage >= MEMORY_CRITICAL_THRESHOLD) {
            // 内存紧张时，大幅降低采样率
            return SECURE_RANDOM.nextDouble() < (baseSamplingRate * 0.1);
        } else if (memoryUsage >= MEMORY_WARNING_THRESHOLD) {
            // 内存告警时，适度降低采样率
            return SECURE_RANDOM.nextDouble() < (baseSamplingRate * 0.5);
        } else {
            // 内存正常时，使用基础采样率
            return SECURE_RANDOM.nextDouble() < baseSamplingRate;
        }
    }

    /**
     * 获取内存统计信息
     */
    public MemoryStats getMemoryStats() {
        MemoryUsage heapUsage = memoryMXBean.getHeapMemoryUsage();
        final int currentCacheSize = cacheSize();
        
        return new MemoryStats(
            getCurrentMemoryUsage(),
            heapUsage.getUsed(),
            heapUsage.getMax(),
            currentCacheSize,
            cacheHits.get(),
            cacheMisses.get(),
            evictions.get(),
            memoryCleanups.get()
        );
    }

    /**
     * 清空所有缓存
     */
    public void clearCache() {
        cacheLock.lock();
        try {
            metricsCache.clear();
            logger.info("Metrics cache cleared");
        } finally {
            cacheLock.unlock();
        }
    }

    private int cacheSize() {
        cacheLock.lock();
        try {
            return metricsCache.size();
        } finally {
            cacheLock.unlock();
        }
    }

    /**
     * 关闭内存管理器（issue #1381: 补 @PreDestroy，容器关闭时自动收口线程池）
     */
    @PreDestroy
    public void shutdown() {
        cleanupExecutor.shutdown();
        try {
            if (!cleanupExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                cleanupExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            cleanupExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        clearCache();
        logger.info("MetricsMemoryManager shutdown completed");
    }

    /**
     * 缓存条目类
     */
    public static class CacheEntry {
        private final Object value;
        private volatile long lastAccessTime;
        private final long creationTime;

        public CacheEntry(final Object value) {
            this.value = value;
            this.creationTime = System.currentTimeMillis();
            this.lastAccessTime = creationTime;
        }

        public Object getValue() {
            return value;
        }

        public long getLastAccessTime() {
            return lastAccessTime;
        }

        public long getCreationTime() {
            return creationTime;
        }

        public void updateAccessTime() {
            this.lastAccessTime = System.currentTimeMillis();
        }

        public long getAge() {
            return System.currentTimeMillis() - creationTime;
        }
    }

    /**
     * 内存统计信息类
     */
    public static class MemoryStats {
        private final double memoryUsageRatio;
        private final long usedMemory;
        private final long maxMemory;
        private final int cacheSize;
        private final long cacheHits;
        private final long cacheMisses;
        private final long evictions;
        private final long memoryCleanups;

        public MemoryStats(final double memoryUsageRatio, final long usedMemory, final long maxMemory,
                          final int cacheSize, final long cacheHits, final long cacheMisses,
                          final long evictions, final long memoryCleanups) {
            this.memoryUsageRatio = memoryUsageRatio;
            this.usedMemory = usedMemory;
            this.maxMemory = maxMemory;
            this.cacheSize = cacheSize;
            this.cacheHits = cacheHits;
            this.cacheMisses = cacheMisses;
            this.evictions = evictions;
            this.memoryCleanups = memoryCleanups;
        }

        // Getters
        public double getMemoryUsageRatio() {
            return memoryUsageRatio;
        }

        public long getUsedMemory() {
            return usedMemory;
        }

        public long getMaxMemory() {
            return maxMemory;
        }

        public int getCacheSize() {
            return cacheSize;
        }

        public long getCacheHits() {
            return cacheHits;
        }

        public long getCacheMisses() {
            return cacheMisses;
        }

        public long getEvictions() {
            return evictions;
        }

        public long getMemoryCleanups() {
            return memoryCleanups;
        }

        public double getCacheHitRatio() {
            long total = cacheHits + cacheMisses;
            return total > 0 ? (double) cacheHits / total : 0.0;
        }

        @Override
        public String toString() {
            return String.format("MemoryStats{usage=%.2f%%, cache=%d, hitRatio=%.2f%%, evictions=%d, cleanups=%d}",
                               memoryUsageRatio * 100, cacheSize, getCacheHitRatio() * 100, evictions, memoryCleanups);
        }
    }
}
