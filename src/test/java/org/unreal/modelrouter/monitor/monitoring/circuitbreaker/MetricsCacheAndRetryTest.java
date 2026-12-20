package org.unreal.modelrouter.monitor.monitoring.circuitbreaker;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * #2010：{@link MetricsCacheAndRetry} 的缓存读穿与真实重试队列。
 *
 * <p>旧实现里 retryQueue 从不入队（queuedRetries 恒 0），且没有任何生产调用方走 executeWithRetry；
 * 这里直接驱动真实队列，验证退避重试的尝试/成功/失败计数与排队可见性。</p>
 */
class MetricsCacheAndRetryTest {

    @Test
    void getOrComputeCachesUntilCleared() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MetricsCacheAndRetry cache = new MetricsCacheAndRetry(registry);
        try {
            AtomicInteger calls = new AtomicInteger();
            Supplier<String> supplier = () -> "v" + calls.incrementAndGet();

            assertEquals("v1", cache.getOrCompute("k1", String.class, supplier, Duration.ofSeconds(10)));
            assertEquals("v1", cache.getOrCompute("k1", String.class, supplier, Duration.ofSeconds(10)));

            assertEquals(1, calls.get());
            assertEquals(1.0, registry.get("jairouter.metrics.cache.misses").counter().count());
            assertEquals(1.0, registry.get("jairouter.metrics.cache.hits").counter().count());
            assertEquals(1.0, registry.get("jairouter.metrics.cache.size").gauge().value());
            assertEquals(1, cache.getCacheStats().getCurrentSize());

            cache.clearCache();
            assertEquals(0, cache.getCacheStats().getCurrentSize());

            assertEquals("v2", cache.getOrCompute("k1", String.class, supplier, Duration.ofSeconds(10)));
            assertEquals(2, calls.get());
            assertEquals(2.0, registry.get("jairouter.metrics.cache.misses").counter().count());
        } finally {
            cache.shutdown();
        }
    }

    @Test
    void expiredCacheEntryIsRecomputed() throws InterruptedException {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MetricsCacheAndRetry cache = new MetricsCacheAndRetry(registry);
        try {
            cache.cacheMetric("short", "old", Duration.ofMillis(25));
            Thread.sleep(80L);
            assertNull(cache.getCachedMetric("short", String.class));
            assertEquals(1.0, registry.get("jairouter.metrics.cache.misses").counter().count());
        } finally {
            cache.shutdown();
        }
    }

    @Test
    void retryIsObservableInQueueThenSucceeds() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MetricsCacheAndRetry cache = new MetricsCacheAndRetry(registry);
        try {
            AtomicInteger calls = new AtomicInteger();
            CompletableFuture<String> initial = cache.executeWithRetry("op-success", () -> {
                if (calls.incrementAndGet() == 1) {
                    throw new RuntimeException("first failure");
                }
                return "ok";
            });

            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> initial.get(2, TimeUnit.SECONDS));
            assertTrue(failure.getCause().getMessage().contains("已加入重试队列"));

            // 初始失败后任务进入等待队列（1 秒后才执行），排队与活跃数都应真实可见
            int observedQueued = 0;
            long queueDeadline = System.currentTimeMillis() + 900L;
            while (System.currentTimeMillis() < queueDeadline && observedQueued == 0) {
                observedQueued = cache.getCacheStats().getQueuedRetries();
                if (observedQueued == 0) {
                    Thread.sleep(5L);
                }
            }
            assertTrue(observedQueued >= 1, "失败任务没有出现在待重试队列中");
            assertEquals(1, cache.getCacheStats().getActiveRetries());

            awaitCounter(registry, "jairouter.metrics.retry.successes", 1.0, 5000L);
            awaitRetryDrained(cache, 2000L);

            assertEquals(1.0, registry.get("jairouter.metrics.retry.attempts").counter().count());
            assertEquals(1.0, registry.get("jairouter.metrics.retry.successes").counter().count());
            assertEquals(0.0, registry.get("jairouter.metrics.retry.failures").counter().count());
            assertEquals(2, calls.get());
            assertEquals(0, cache.getCacheStats().getActiveRetries());
            assertEquals(0, cache.getCacheStats().getQueuedRetries());
        } finally {
            cache.shutdown();
        }
    }

    @Test
    void retryGivesUpAfterThreeFailedAttempts() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MetricsCacheAndRetry cache = new MetricsCacheAndRetry(registry);
        try {
            AtomicInteger calls = new AtomicInteger();
            CompletableFuture<String> initial = cache.executeWithRetry("op-fail", () -> {
                calls.incrementAndGet();
                throw new RuntimeException("always failing");
            });
            assertThrows(ExecutionException.class, () -> initial.get(2, TimeUnit.SECONDS));

            // 三次重试按 1s/2s/4s 退避，全失败后 failures 记一次（总耗时约 7 秒）
            awaitCounter(registry, "jairouter.metrics.retry.failures", 1.0, 12000L);
            awaitRetryDrained(cache, 1000L);

            assertEquals(4, calls.get(), "初始一次 + 三次重试");
            assertEquals(3.0, registry.get("jairouter.metrics.retry.attempts").counter().count());
            assertEquals(0.0, registry.get("jairouter.metrics.retry.successes").counter().count());
            assertEquals(1.0, registry.get("jairouter.metrics.retry.failures").counter().count());
            assertEquals(0, cache.getCacheStats().getActiveRetries());
            assertEquals(0, cache.getCacheStats().getQueuedRetries());
        } finally {
            cache.shutdown();
        }
    }

    private static void awaitCounter(SimpleMeterRegistry registry, String name, double expected, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline
                && registry.get(name).counter().count() < expected) {
            Thread.sleep(20L);
        }
        if (registry.get(name).counter().count() < expected) {
            fail("等待计数 " + name + " 达到 " + expected + " 超时，当前=" + registry.get(name).counter().count());
        }
    }

    private static void awaitRetryDrained(MetricsCacheAndRetry cache, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline
                && (cache.getCacheStats().getActiveRetries() != 0
                    || cache.getCacheStats().getQueuedRetries() != 0)) {
            Thread.sleep(10L);
        }
        assertEquals(0, cache.getCacheStats().getActiveRetries(), "重试全部结束后 activeRetries 应归零");
        assertEquals(0, cache.getCacheStats().getQueuedRetries(), "重试全部结束后 queuedRetries 应归零");
    }
}
