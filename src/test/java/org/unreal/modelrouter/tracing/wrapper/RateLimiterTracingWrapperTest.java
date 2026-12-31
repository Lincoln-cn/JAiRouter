package org.unreal.modelrouter.monitor.tracing.wrapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.monitor.tracing.TracingContextHolder;
import org.unreal.modelrouter.monitor.tracing.logger.StructuredLogger;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.router.ratelimit.RateLimitConfig;
import org.unreal.modelrouter.router.ratelimit.RateLimitContext;
import org.unreal.modelrouter.router.ratelimit.RateLimiter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RateLimiterTracingWrapper 测试
 *
 * 验证监控指标委托转发：
 * - getRemainingCapacity 必须转发到底层限流器（而非返回接口默认值 -1）
 * - getUsageRatio 必须转发到底层限流器（而非返回接口默认值 -1）
 */
@ExtendWith(MockitoExtension.class)
class RateLimiterTracingWrapperTest {

    @Mock
    private RateLimiter delegate;

    @Mock
    private StructuredLogger structuredLogger;

    private RateLimiterTracingWrapper wrapper;

    @BeforeEach
    void setUp() {
        // 前序测试可能残留 mock 的 TracingContext；包装器在无请求上下文时不应读取它
        TracingContextHolder.clearCurrentContext();
        wrapper = new RateLimiterTracingWrapper(delegate, structuredLogger);
    }

    @AfterEach
    void tearDown() {
        TracingContextHolder.clearCurrentContext();
    }

    @Test
    void testGetRemainingCapacityDelegatesToUnderlyingRateLimiter() {
        // 底层限流器返回具体剩余容量
        when(delegate.getRemainingCapacity()).thenReturn(30L);

        long remaining = wrapper.getRemainingCapacity();

        assertEquals(30L, remaining);
        verify(delegate, times(1)).getRemainingCapacity();
    }

    @Test
    void testGetUsageRatioDelegatesToUnderlyingRateLimiter() {
        // 底层限流器返回具体使用率
        when(delegate.getUsageRatio()).thenReturn(0.4);

        double ratio = wrapper.getUsageRatio();

        assertEquals(0.4, ratio, 0.0001);
        verify(delegate, times(1)).getUsageRatio();
    }

    private RateLimitConfig config() {
        return RateLimitConfig.builder()
                .algorithm("token-bucket")
                .capacity(100L)
                .rate(10L)
                .scope("service")
                .build();
    }

    private RateLimitContext context(String clientIp) {
        return new RateLimitContext(ModelServiceRegistry.ServiceType.chat, "gpt-4o", clientIp, 1, null, null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void concurrentAcquireAndStatisticsReadsKeepAllClientIpCounts() throws Exception {
        when(delegate.getConfig()).thenReturn(config());
        when(delegate.tryAcquire(any(RateLimitContext.class))).thenReturn(true);
        int threads = 8;
        int perThread = 200;
        ExecutorService pool = Executors.newFixedThreadPool(threads + 1);
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int base = t * perThread;
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        wrapper.tryAcquire(context("ip-" + (base + i)));
                    }
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                }
                return null;
            }));
        }
        Future<?> reader = pool.submit(() -> {
            try {
                start.await();
                for (int i = 0; i < 2000; i++) {
                    wrapper.getStatistics();
                }
            } catch (Throwable e) {
                error.compareAndSet(null, e);
            }
            return null;
        });
        start.countDown();
        for (Future<?> f : futures) {
            f.get(30, TimeUnit.SECONDS);
        }
        reader.get(30, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertNull(error.get(), "并发调用不应抛出异常");
        Map<String, Object> stats = wrapper.getStatistics();
        assertEquals((long) threads * perThread, stats.get("allowed_requests"));
        Map<String, Object> clientStats = (Map<String, Object>) stats.get("client_statistics");
        assertEquals(threads * perThread, clientStats.size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void clientIpStatisticsAreBounded() {
        when(delegate.getConfig()).thenReturn(config());
        when(delegate.tryAcquire(any(RateLimitContext.class))).thenReturn(true);
        int total = RateLimiterTracingWrapper.MAX_TRACKED_CLIENT_IPS + 50;
        for (int i = 0; i < total; i++) {
            wrapper.tryAcquire(context("ip-" + i));
        }

        Map<String, Object> stats = wrapper.getStatistics();
        Map<String, Object> clientStats = (Map<String, Object>) stats.get("client_statistics");
        assertEquals(RateLimiterTracingWrapper.MAX_TRACKED_CLIENT_IPS, clientStats.size());
        assertFalse(clientStats.containsKey("ip-" + (total - 1)));
        assertEquals((long) total, stats.get("allowed_requests"));
    }
}
