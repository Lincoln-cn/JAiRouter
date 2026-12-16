package org.unreal.modelrouter.monitor.tracing.wrapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.monitor.tracing.logger.StructuredLogger;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancer;
import org.unreal.modelrouter.router.model.ModelRouterProperties;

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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * LoadBalancerTracingWrapper 并发统计测试（#1921）。
 */
@ExtendWith(MockitoExtension.class)
class LoadBalancerTracingWrapperTest {

    @Mock
    private LoadBalancer delegate;

    @Mock
    private StructuredLogger structuredLogger;

    private LoadBalancerTracingWrapper wrapper;

    @BeforeEach
    void setUp() {
        wrapper = new LoadBalancerTracingWrapper(delegate, structuredLogger);
    }

    private ModelRouterProperties.ModelInstance instance(String name) {
        ModelRouterProperties.ModelInstance instance = new ModelRouterProperties.ModelInstance();
        instance.setName(name);
        instance.setBaseUrl("http://" + name + ":8080");
        return instance;
    }

    @Test
    @SuppressWarnings("unchecked")
    void concurrentSelectAndCallResultsKeepAllInstanceCounts() throws Exception {
        when(delegate.selectInstance(anyList(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    List<ModelRouterProperties.ModelInstance> instances = invocation.getArgument(0);
                    return instances.isEmpty() ? null : instances.get(0);
                });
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
                        ModelRouterProperties.ModelInstance instance = instance("inst-" + (base + i));
                        wrapper.selectInstance(List.of(instance), "ip", "chat");
                        wrapper.recordCallComplete(instance);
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
        assertEquals((long) threads * perThread, stats.get("total_selections"));
        Map<String, Object> instanceStats = (Map<String, Object>) stats.get("instance_statistics");
        assertEquals(threads * perThread, instanceStats.size());
    }
}
